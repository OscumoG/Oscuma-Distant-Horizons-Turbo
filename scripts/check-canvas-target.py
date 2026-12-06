#!/usr/bin/env python3
"""Require the actual started Canvas runtime to match the recorded distribution identity."""
import json
import pathlib
import sys

identity = json.loads(pathlib.Path(sys.argv[1]).read_text())
expected = identity["expected_runtime"]
if len(sys.argv) < 3:
    raise SystemExit("No server runtime logs supplied")
for name in sys.argv[2:]:
    log = pathlib.Path(name).read_text(errors="replace")
    if expected not in log:
        raise SystemExit(f"{name}: expected running Canvas {expected} not observed")
print(f"PASS Canvas runtime {expected} ({identity['source']}) sha256={identity['sha256']}")
