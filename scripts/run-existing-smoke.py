#!/usr/bin/env python3
"""Run one persistence/equivalence phase in an existing disposable Folia fixture.

Use only on a copy of the loopback oscuma-turbo-smoke world. This intentionally
does not create, migrate, or change the configured database before the JVM runs.
"""

import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import time


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--work", type=Path, required=True)
    parser.add_argument("--jdk", type=Path, required=True)
    parser.add_argument("--phase", choices=("sqlite-write", "sqlite-read", "mixed-write", "mixed-read", "fingerprint-read", "upgrade-read"), required=True)
    parser.add_argument("--baseline-jar", type=Path)
    parser.add_argument("--fingerprint-fixture", action="store_true")
    args = parser.parse_args()
    work = args.work.resolve()
    properties = dict(line.split("=", 1) for line in (work / "server.properties").read_text().splitlines()
                      if "=" in line and not line.startswith("#"))
    if properties.get("server-ip") != "127.0.0.1" or properties.get("level-name") != "oscuma-turbo-smoke":
        raise SystemExit("Refusing a server other than the explicit disposable loopback fixture")
    if not (work / "plugins/OscumaTurboSmoke.jar").is_file():
        raise SystemExit("Test-only probe is missing")
    kind, phase = args.phase.split("-")
    flag = "sqlite_phase" if kind == "sqlite" else "mixed_equivalence"
    if kind == "upgrade":
        flag, phase = "large_fingerprint", "upgrade"
    if kind == "fingerprint":
        if not args.baseline_jar or not args.baseline_jar.is_file():
            parser.error("Fingerprint comparison requires --baseline-jar")
        flag, phase = "fingerprint_baseline", str(args.baseline_jar.resolve())
    log = work / (args.phase + ".log")
    command = [str(args.jdk.resolve() / "bin/java"), "-Xms512M", "-Xmx2G", "-XX:ActiveProcessorCount=4",
               "-Doscuma.turbo.smoke=true", f"-Doscuma.turbo.{flag}={phase}",
               "-Doscuma.turbo.fingerprint_fixture="+str(args.fingerprint_fixture).lower(), "-jar", "folia.jar", "--nogui"]
    result = "TIMEOUT"
    with log.open("w") as output:
        process = subprocess.Popen(command, cwd=work, stdin=subprocess.PIPE, stdout=output,
                                   stderr=subprocess.STDOUT, text=True)
        try:
            deadline = time.monotonic() + 240
            while time.monotonic() < deadline:
                text = log.read_text(errors="replace")
                if "OSCUMA_TURBO_SMOKE_FAIL" in text or process.poll() is not None:
                    result = "FAIL"
                    break
                if "OSCUMA_TURBO_SMOKE_PASS" in text:
                    result = "PASS"
                    break
                time.sleep(.5)
        finally:
            if process.poll() is None:
                try:
                    process.stdin.write("stop\n")
                    process.stdin.flush()
                    process.wait(timeout=60)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()
                    result = "FAIL"
                except BrokenPipeError:
                    process.wait(timeout=10)
    record = {"phase": args.phase, "result": result, "exit": process.returncode, "command": command,
              "probe_sha256": hashlib.sha256((work / "plugins/OscumaTurboSmoke.jar").read_bytes()).hexdigest(),
              "log": str(log)}
    (work / (args.phase + "-receipt.json")).write_text(json.dumps(record, indent=2) + "\n")
    print(json.dumps(record))
    if result != "PASS" or process.returncode != 0:
        print("\n".join(log.read_text(errors="replace").splitlines()[-80:]))
        raise SystemExit(1)


if __name__ == "__main__":
    main()
