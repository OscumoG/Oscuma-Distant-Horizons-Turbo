#!/usr/bin/env python3
"""Require a Canvas startup banner matching the pinned distribution identity."""
import json
import pathlib
import re
import sys

REVISION = "8f1bc5c1636ddb048b36061ff4a83759256bd1e2"
ANSI = re.compile(r"\x1b\[[0-9;]*m")
BANNER = re.compile(
    r"^\[\d{2}:\d{2}:\d{2} INFO\]: "
    r"(?:\[bootstrap\] Loading Canvas |This server is running Canvas version )(\S+)(?:\s|$)"
)


def validate_runtime(identity, logs):
    source = identity["source"]
    expected = identity["expected_runtime"]
    canonical = {"official": "26.3-1045-8f1bc5c", "reconstructed": "26.3-DEV-8f1bc5c"}
    if (source not in canonical or expected != canonical[source]
            or identity.get("revision") != REVISION or identity.get("channel") != "26.3"
            or identity.get("official_build") != (1045 if source == "official" else None)
            or not re.fullmatch(r"[0-9a-f]{64}", identity.get("sha256", ""))):
        raise ValueError("Invalid pinned Canvas distribution identity")
    allowed = {expected}
    # CI builds a detached checkout: Canvas 26.3 can print HEAD@ before the short SHA.
    # This spelling is only allowed for the explicitly reconstructed distribution.
    if source == "reconstructed":
        allowed.add("26.3-DEV-HEAD@8f1bc5c")
    versions = []
    for raw in logs.splitlines():
        match = BANNER.match(ANSI.sub("", raw))
        if match:
            versions.append(match.group(1))
    if not versions or any(version not in allowed for version in versions):
        raise ValueError(f"expected running Canvas {expected}; startup banners: {versions!r}")
    return versions


def main():
    if len(sys.argv) < 3:
        raise SystemExit("No server runtime logs supplied")
    identity = json.loads(pathlib.Path(sys.argv[1]).read_text())
    for name in sys.argv[2:]:
        try:
            versions = validate_runtime(identity, pathlib.Path(name).read_text(errors="replace"))
        except ValueError as error:
            raise SystemExit(f"{name}: {error}") from error
        print(f"PASS Canvas runtime {versions[0]} ({identity['source']}) sha256={identity['sha256']}")


if __name__ == "__main__":
    main()
