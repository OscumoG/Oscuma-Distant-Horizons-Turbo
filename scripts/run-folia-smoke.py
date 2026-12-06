#!/usr/bin/env python3
"""Start a loopback-only disposable Folia instance; never point this at a production server."""
import argparse
import json
import zipfile
import pathlib
import queue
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
p.add_argument("--pressure",action="store_true")
p.add_argument("--legacy",action="store_true",help="Verify mixed historical-row retention and atomic complete replacement")
p.add_argument("--cache",action="store_true",help="Verify restart reuse and same-pack content invalidation")
p.add_argument("--server-cache",type=pathlib.Path,help="Reuse checksum-verified Paperclip vanilla downloads")
p.add_argument("--port",type=int,default=25581)
a = p.parse_args()
work = a.work.resolve()
if work.exists():
    raise SystemExit("Refusing to use an existing server directory")
work.mkdir(parents=True)
if a.server_cache:
    shutil.copytree(a.server_cache.resolve(),work / "cache")
plugins = work / "plugins"
(plugins / "DHSupport").mkdir(parents=True)
shutil.copy2(a.plugin.resolve(), plugins / "OscumaTurbo.jar")
shutil.copy2(a.probe.resolve(), plugins / "OscumaTurboSmoke.jar")
config = a.config.read_text(encoding="utf-8")
config = config.replace("turbo_enabled: false", "turbo_enabled: true").replace("lod_refresh_interval: 15", "lod_refresh_interval: 3600")
# Controlled benchmark: avoid CI runner CPU contention influencing admission.
# Guard transitions are tested separately; the production default remains enabled.
if not a.pressure:
    config = config.replace("turbo_load_guard: true", "turbo_load_guard: false")
else:
    config = config.replace("turbo_cpu_limit_percent: 90", "turbo_cpu_limit_percent: 0")
config = config.replace("turbo_vegetation: approximate", "turbo_vegetation: "+a.vegetation)
if a.structures: config=config.replace("turbo_structures: false","turbo_structures: true")
if a.cache: config=config.replace("turbo_disk_cache: false","turbo_disk_cache: true")
config += "\ngenerate_new_chunks: false\ncheck_for_updates: false\n"
(plugins / "DHSupport" / "config.yml").write_text(config, encoding="utf-8")
(work / "eula.txt").write_text("eula=true\n")
(work / "server.properties").write_text(
    "server-ip=127.0.0.1\nserver-port=" + str(a.port) + "\nenable-status=false\nonline-mode=true\n"
    "level-name=oscuma-turbo-smoke\nlevel-seed=9172317\nview-distance=2\nsimulation-distance=2\n"
    "spawn-protection=0\nallow-nether=" + str(a.dimensions).lower() + "\nmax-players=1\n"
)
def run(phase=None):
    log = work / ("smoke-"+phase+"-console.log" if phase else "smoke-console.log")
    flags = ["-Doscuma.turbo.smoke=true", "-Doscuma.turbo.dimensions="+str(a.dimensions).lower(),
             "-Doscuma.turbo.pressure="+str(a.pressure).lower(), "-Doscuma.turbo.legacy="+str(a.legacy).lower()]
    if phase: flags.append("-Doscuma.turbo.cache_phase="+phase)
    proc = subprocess.Popen(["java", "-Xms1G", "-Xmx3G", *flags, "-jar", str(a.server.resolve()), "nogui"],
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

if a.cache:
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
# The second section was never deliberately generated. Check disk after clean shutdown too.
world = work / "oscuma-turbo-smoke"
if any(f.parent.name == "region" for f in world.rglob("r.-512.512.mca")):
    raise SystemExit("Unexplored region was saved on disk")
print("SMOKE_DISK_AFTER_SHUTDOWN unexplored_region_absent=true", flush=True)
if a.cache:
    if any(f.parent.name == "region" for f in world.rglob("r.875.-875.mca")):
        raise SystemExit("Persistent synthetic cache generated a region file")
    print("SMOKE_CACHE_TWO_PROCESSES_PASS no_generated_region=true",flush=True)
    print("SMOKE_CACHE_DATAPACK_CONTENT_PASS same_pack_id=true",flush=True)
