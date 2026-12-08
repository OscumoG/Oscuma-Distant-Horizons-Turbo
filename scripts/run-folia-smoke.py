#!/usr/bin/env python3
"""Start a loopback-only disposable Folia instance; never point this at a production server."""
import argparse
import hashlib
import json
import os
import zipfile
import pathlib
import queue
import re
import shutil
import subprocess
import threading
import time

p = argparse.ArgumentParser()
p.add_argument("--server", required=True, type=pathlib.Path)
p.add_argument("--plugin", required=True, type=pathlib.Path)
p.add_argument("--probe", required=True, type=pathlib.Path)
p.add_argument("--config", required=True, type=pathlib.Path)
p.add_argument("--work", required=True, type=pathlib.Path)
p.add_argument("--vegetation", choices=["off","approximate","replay"],default="approximate")
p.add_argument("--structures",action="store_true")
p.add_argument("--dimensions",action="store_true")
p.add_argument("--extra-dimension", action="append", default=[], metavar="NAMESPACE:PATH",
               help="Include a named datapack dimension in the benchmark")
p.add_argument("--pressure",action="store_true")
p.add_argument("--prefetch",action="store_true",help="Verify bounded progressive preparation, durable reuse and foreground priority")
p.add_argument("--legacy",action="store_true",help="Verify mixed historical-row retention and atomic complete replacement")
p.add_argument("--cache",action="store_true",help="Verify SQLite restart reuse and same-pack content invalidation")
p.add_argument("--fingerprint",choices=["baseline","persistence"],
               help="Check the original large-resource failure or final hash/commit/restart with the pinned NBT fixture")
p.add_argument("--benchmark", choices=["legacy", "turbo"],
               help="Measure cold LOD requests through the selected production code path in a fresh world")
p.add_argument("--concurrency", type=int, choices=range(1, 129), default=4)
p.add_argument("--sections", type=int, choices=range(4, 129), default=16)
p.add_argument("--datapack", type=pathlib.Path, action="append", default=[],
               help="Copy a ZIP datapack into the disposable world, in the supplied load order")
p.add_argument("--worldgen-plugin", type=pathlib.Path, action="append", default=[],
               help="Copy a locally supplied world-generation plugin into the disposable server")
p.add_argument("--server-cache",type=pathlib.Path,help="Reuse checksum-verified Paperclip vanilla downloads")
p.add_argument("--server-runtime",type=pathlib.Path,
               help="Copy only libraries and versions from an existing test runtime for offline execution")
p.add_argument("--port",type=int,default=25581)
a = p.parse_args()
if a.benchmark and (a.pressure or a.prefetch or a.legacy or a.cache or a.fingerprint or a.structures or a.vegetation != "approximate"):
    p.error("Benchmark mode uses the same conservative settings in both runs")
if (a.datapack or a.worldgen_plugin) and not (a.benchmark or a.fingerprint):
    p.error("Custom resources require benchmark or fingerprint mode; other smoke fixtures use pinned vanilla terrain")
if a.fingerprint and (a.pressure or a.prefetch or a.legacy or a.cache or a.structures or a.worldgen_plugin or a.dimensions):
    p.error("Fingerprint mode uses the isolated structure-only datapack fixture")
if a.fingerprint and len(a.datapack)!=1:
    p.error("Fingerprint mode requires exactly one pinned structure-only fixture --datapack")
for dimension in a.extra_dimension:
    if (not a.benchmark or not re.fullmatch(r"[a-z0-9_.-]+:[a-z0-9_./-]+", dimension)
            or any(part in ("", ".", "..") for part in re.split(r"[:/]", dimension))):
        p.error("Use --extra-dimension with a valid namespaced key in benchmark mode")
if a.benchmark and a.sections < a.concurrency:
    p.error("Section count must be at least the concurrency")
for inputs, suffix in ((a.datapack, ".zip"), (a.worldgen_plugin, ".jar")):
    names = [file.name for file in inputs]
    if (len(set(names)) != len(names)
            or any(file.suffix != suffix or not file.is_file() or "," in file.name or "\n" in file.name
                   for file in inputs)):
        p.error("Use unique, existing " + suffix + " files with no commas or newlines in their names")
if any(file.name in ("OscumaTurbo.jar", "OscumaTurboSmoke.jar") for file in a.worldgen_plugin):
    p.error("A world-generation plugin would overwrite a test JAR")
if a.server_runtime and any(not (a.server_runtime / name).is_dir() for name in ("libraries", "versions")):
    p.error("--server-runtime must contain libraries and versions directories")


def set_root_setting(config, key, value):
    line = f"{key}: {value}"
    pattern = rf"^{re.escape(key)}:[^\n]*$"
    if re.search(pattern, config, re.MULTILINE):
        return re.sub(pattern, lambda _: line, config, flags=re.MULTILINE)
    return config.rstrip("\n") + "\n" + line + "\n"


def properties_value(value):
    # Java properties accept Unicode escapes for each UTF-16 code unit.
    encoded = value.encode("utf-16-be")
    units = (int.from_bytes(encoded[i:i+2], "big") for i in range(0, len(encoded), 2))
    return "".join(chr(unit) if 32 <= unit <= 126 and unit != 92 else f"\\u{unit:04x}" for unit in units)


work = a.work.resolve()
if work.exists():
    raise SystemExit("Refusing to use an existing server directory")
work.mkdir(parents=True)
if a.server_cache:
    shutil.copytree(a.server_cache.resolve(),work / "cache")
if a.server_runtime:
    for name in ("libraries", "versions"):
        shutil.copytree(a.server_runtime.resolve() / name, work / name)
plugins = work / "plugins"
(plugins / "DHSupport").mkdir(parents=True)
shutil.copy2(a.plugin.resolve(), plugins / "OscumaTurbo.jar")
shutil.copy2(a.probe.resolve(), plugins / "OscumaTurboSmoke.jar")
config = a.config.read_text(encoding="utf-8")
config = set_root_setting(config, "turbo_enabled", str(a.benchmark != "legacy").lower())
config = set_root_setting(config, "lod_refresh_interval", "3600")
# Controlled benchmark: avoid CI runner CPU contention influencing admission.
# Guard transitions are tested separately; the production default remains enabled.
config = set_root_setting(config, "turbo_load_guard", str(a.pressure).lower())
if a.pressure:
    config = set_root_setting(config, "turbo_cpu_limit_percent", "0")
config = set_root_setting(config, "turbo_vegetation", a.vegetation)
config = set_root_setting(config, "turbo_structures", str(a.structures).lower())
config = set_root_setting(config, "turbo_persist_lods", "true")
config = set_root_setting(config, "generate_new_chunks", str(a.benchmark == "legacy").lower())
config = set_root_setting(config, "check_for_updates", "false")
config = set_root_setting(config, "database_path", '"{datadir}/data.sqlite"')
(plugins / "DHSupport" / "config.yml").write_text(config, encoding="utf-8")
(work / "eula.txt").write_text("eula=true\n")
world = work / "oscuma-turbo-smoke"
if a.datapack:
    packs = world / "datapacks"
    packs.mkdir(parents=True)
    for pack in a.datapack:
        shutil.copy2(pack, packs / pack.name)
for plugin in a.worldgen_plugin:
    shutil.copy2(plugin, plugins / plugin.name)
enabled_packs = ",".join(["vanilla", *("file/" + pack.name for pack in a.datapack)])
(work / "server.properties").write_text(
    "server-ip=127.0.0.1\nserver-port=" + str(a.port) + "\nenable-status=false\nonline-mode=true\n"
    "level-name=oscuma-turbo-smoke\nlevel-seed=9172317\nview-distance=2\nsimulation-distance=2\n"
    "spawn-protection=0\nallow-nether=" + str(a.dimensions).lower() + "\nmax-players=1\n"
    "initial-enabled-packs=" + properties_value(enabled_packs) + "\n", encoding="ascii"
)
def run(phase=None):
    log = work / ("smoke-"+phase+"-console.log" if phase else "smoke-console.log")
    flags = ["-Doscuma.turbo.smoke=true", "-Doscuma.turbo.dimensions="+str(a.dimensions).lower(),
             "-Doscuma.turbo.pressure="+str(a.pressure).lower(), "-Doscuma.turbo.legacy="+str(a.legacy).lower(),
             "-Doscuma.turbo.prefetch="+str(a.prefetch).lower()]
    if phase:
        flag="large_fingerprint" if a.fingerprint else "cache_phase"
        flags.append("-Doscuma.turbo."+flag+"="+phase)
    if a.benchmark:
        flags.extend([f"-Doscuma.turbo.benchmark={a.benchmark}",
                      f"-Doscuma.turbo.benchmark.sections={a.sections}",
                      f"-Doscuma.turbo.benchmark.concurrency={a.concurrency}",
                      "-Doscuma.turbo.extra_dimensions=" + ",".join(a.extra_dimension)])
    heap=["-Xms512M","-Xmx2G"] if a.fingerprint else ["-Xms1G","-Xmx3G"]
    proc = subprocess.Popen(["java", *heap, *flags, "-jar", str(a.server.resolve()), "nogui"],
                            cwd=work, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            text=True, encoding="utf-8", errors="replace", bufsize=1)
    lines = queue.Queue()
    def read():
        with log.open("w", encoding="utf-8") as out:
            for line in proc.stdout:
                out.write(line); out.flush()
                print(line, end="", flush=True)
                lines.put(line)
    thread = threading.Thread(target=read, daemon=True)
    thread.start()
    result = None
    deadline = time.monotonic() + 420
    try:
        while time.monotonic() < deadline:
            try:
                line = lines.get(timeout=1)
            except queue.Empty:
                if proc.poll() is not None: break
                continue
            if "OSCUMA_TURBO_SMOKE_FAIL" in line:
                result = False; break
            if "OSCUMA_TURBO_SMOKE_PASS" in line:
                result = True; break
    finally:
        if proc.poll() is None:
            try:
                proc.stdin.write("stop\n"); proc.stdin.flush()
            except BrokenPipeError: pass
            try: proc.wait(timeout=90)
            except subprocess.TimeoutExpired:
                proc.kill(); proc.wait(); result=False
        thread.join(timeout=10)
    if result is not True or proc.returncode != 0:
        raise SystemExit("Folia smoke failed or timed out; see "+str(log))

def datapack_format():
    # Use the running server's own version metadata from Paperclip's patched/vanilla jars.
    for archive in list((work / "versions").rglob("*.jar")) + list((work / "cache").glob("*.jar")):
        try:
            with zipfile.ZipFile(archive) as jar:
                metadata = json.loads(jar.read("version.json"))
                pack = metadata["pack_version"]
                if "data_major" in pack: return pack["data_major"]
                if "data" in pack: return pack["data"]
        except (OSError, KeyError, ValueError, zipfile.BadZipFile):
            continue
    raise SystemExit("Cannot read datapack format from the running server's version metadata")

if a.fingerprint:
    for phase in (["baseline"] if a.fingerprint=="baseline" else ["write","read"]):
        run(phase)
elif a.cache:
    run("write")
    run("read")
    pack = work / "oscuma-turbo-smoke" / "datapacks" / "oscuma-cache-identity"
    function = pack / "data" / "oscuma_probe" / "function" / "cache_identity.mcfunction"
    function.parent.mkdir(parents=True)
    version = datapack_format()
    (pack / "pack.mcmeta").write_text(json.dumps({"pack":{"description":"Turbo cache identity fixture",
        "pack_format":version,"min_format":version,"max_format":version}}),encoding="utf-8")
    function.write_text("say oscuma-cache-identity-A\n",encoding="utf-8")
    run("pack-write")
    function.write_text("say oscuma-cache-identity-B\n",encoding="utf-8")
    run("pack-change")
else:
    run()
if a.fingerprint:
    phases=["baseline"] if a.fingerprint=="baseline" else ["write","read"]
    results=[]
    for phase in phases:
        text=(work/("smoke-"+phase+"-console.log")).read_text(errors="replace")
        rows=[json.loads(line.split("SMOKE_LARGE_FINGERPRINT ",1)[1]) for line in text.splitlines()
              if "SMOKE_LARGE_FINGERPRINT " in line]
        if len(rows)!=1: raise SystemExit("Missing large fingerprint result for "+phase)
        results.extend(rows)
    def sha(path):
        with path.open("rb") as stream:return hashlib.file_digest(stream,"sha256").hexdigest()
    record={"candidate_sha256":sha(a.plugin),"probe_sha256":sha(a.probe),"fixture_sha256":sha(a.datapack[0]),
            "server_sha256":sha(a.server),"java_tool_options":os.environ.get("JAVA_TOOL_OPTIONS",""),
            "results":results,"scope":"Large real NBT regression; no speed benchmark"}
    (work/"fingerprint.json").write_text(json.dumps(record,indent=2)+"\n")
    if any(path.parent.name=="region" for path in world.rglob("r.512.512.mca")):
        raise SystemExit("Fingerprint fixture generated a target region file")
    print("SMOKE_FINGERPRINT_PHASES_PASS no_generated_region=true",flush=True)
    raise SystemExit(0)
if a.benchmark:
    def digest(file):
        with file.open("rb") as stream:
            return hashlib.file_digest(stream, "sha256").hexdigest()

    log = (work / "smoke-console.log").read_text(encoding="utf-8", errors="replace")
    results = [json.loads(line.split("LOD_BENCHMARK ", 1)[1]) for line in log.splitlines()
               if "LOD_BENCHMARK " in line]
    dimensions = ["minecraft:overworld"]
    if a.dimensions:
        dimensions += ["minecraft:the_nether", "minecraft:the_end"]
    dimensions += a.extra_dimension
    if [result["dimension"] for result in results if result.get("phase", "cold") == "cold"] != dimensions:
        raise SystemExit(f"Benchmark results did not cover the requested dimensions: {dimensions}")
    for result in results:
        dimension = result["dimension"]
        namespace, name = dimension.split(":")
        region_dir = world / "dimensions" / namespace / name / "region"
        benchmark_regions = [region for z in (511, 512, 513) for region in region_dir.glob(f"r.*.{z}.mca")]
        result["target_region_file_bytes"] = sum(region.stat().st_size for region in benchmark_regions)
        if bool(benchmark_regions) != (a.benchmark == "legacy"):
            raise SystemExit(f"Unexpected region-file persistence for {a.benchmark} in {dimension}")
    database = plugins / "DHSupport" / "data.sqlite"
    report = {
        "mode": a.benchmark, "seed": 9172317, "server_sha256": digest(a.server),
        "candidate_sha256": digest(a.plugin), "probe_sha256": digest(a.probe), "results": results,
        "effective_config_sha256": digest(plugins / "DHSupport" / "config.yml"),
        "java_tool_options": os.environ.get("JAVA_TOOL_OPTIONS", ""),
        "measurement_scope": "Server request to completed LOD; no network or graphical client",
        "load_guard_enabled": a.pressure,
        "sections_per_phase": a.sections, "request_concurrency": a.concurrency,
        "datapacks": [{"name": p.name, "sha256": digest(p)} for p in a.datapack],
        "worldgen_plugins": [{"name": p.name, "sha256": digest(p)} for p in a.worldgen_plugin],
        "database_size_bytes": database.stat().st_size if database.is_file() else 0,
    }
    (work / "benchmark.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    raise SystemExit(0)
# The second section was never deliberately generated. Check disk after clean shutdown too.
if any(f.parent.name == "region" for f in world.rglob("r.-512.512.mca")):
    raise SystemExit("Unexplored region was saved on disk")
print("SMOKE_DISK_AFTER_SHUTDOWN unexplored_region_absent=true", flush=True)
if a.cache:
    if any(f.parent.name == "region" for f in world.rglob("r.875.-875.mca")):
        raise SystemExit("Persistent synthetic cache generated a region file")
    print("SMOKE_CACHE_TWO_PROCESSES_PASS no_generated_region=true",flush=True)
    print("SMOKE_CACHE_DATAPACK_CONTENT_PASS same_pack_id=true",flush=True)
