#!/usr/bin/env python3
"""Start a loopback-only disposable Folia instance; never point this at a production server."""
import argparse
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
a = p.parse_args()
work = a.work.resolve()
if work.exists():
    raise SystemExit("Refusing to use an existing server directory")
work.mkdir(parents=True)
plugins = work / "plugins"
(plugins / "DHSupport").mkdir(parents=True)
shutil.copy2(a.plugin.resolve(), plugins / "OscumaTurbo.jar")
shutil.copy2(a.probe.resolve(), plugins / "OscumaTurboSmoke.jar")
config = a.config.read_text(encoding="utf-8")
config = config.replace("turbo_enabled: false", "turbo_enabled: true").replace("lod_refresh_interval: 15", "lod_refresh_interval: 3600")
# Controlled benchmark: avoid CI runner CPU contention influencing admission.
# Guard transitions are tested separately; the production default remains enabled.
config = config.replace("turbo_load_guard: true", "turbo_load_guard: false")
config = config.replace("turbo_vegetation: approximate", "turbo_vegetation: "+a.vegetation)
if a.structures: config=config.replace("turbo_structures: false","turbo_structures: true")
config += "\ngenerate_new_chunks: false\ncheck_for_updates: false\n"
(plugins / "DHSupport" / "config.yml").write_text(config, encoding="utf-8")
(work / "eula.txt").write_text("eula=true\n")
(work / "server.properties").write_text(
    "server-ip=127.0.0.1\nserver-port=25581\nenable-status=false\nonline-mode=true\n"
    "level-name=oscuma-turbo-smoke\nlevel-seed=9172317\nview-distance=2\nsimulation-distance=2\n"
    "spawn-protection=0\nallow-nether=false\nmax-players=1\n"
)
log = work / "smoke-console.log"
proc = subprocess.Popen(["java", "-Xms1G", "-Xmx3G", "-Doscuma.turbo.smoke=true", "-jar", str(a.server.resolve()), "nogui"],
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
    raise SystemExit("Folia smoke failed or timed out; see smoke-console.log")
# The second section was never deliberately generated. Check disk after clean shutdown too.
world = work / "oscuma-turbo-smoke"
if any(f.parent.name == "region" for f in world.rglob("r.-512.512.mca")):
    raise SystemExit("Unexplored region was saved on disk")
print("SMOKE_DISK_AFTER_SHUTDOWN unexplored_region_absent=true", flush=True)
