#!/usr/bin/env python3
"""Read-only proof of a real-time update to an already-received distant client LOD."""
import argparse
import hashlib
import json
import lzma
import pathlib
import re
import sqlite3

MARKER = b"minecraft:diamond_block"


def row(client_dir, level, x, z):
    matches = []
    for db in client_dir.rglob("DistantHorizons.sqlite"):
        if db.parent.name != level.replace(":", "@@"):
            continue
        with sqlite3.connect(db.resolve().as_uri() + "?mode=ro", uri=True, timeout=3) as conn:
            item = conn.execute(
                "SELECT CompressionMode, Mapping, Data FROM FullData WHERE DetailLevel=0 AND PosX=? AND PosZ=?",
                (x, z)).fetchone()
            if item:
                compression, mapping, data = item
                if compression == 3:
                    mapping, data = lzma.decompress(mapping), lzma.decompress(data)
                elif compression != 0:
                    raise ValueError(f"Unexpected LOD compression {compression}")
                matches.append(dict(marker=MARKER in mapping,
                                    data_sha256=hashlib.sha256(data).hexdigest(),
                                    mapping_sha256=hashlib.sha256(mapping).hexdigest()))
    if len(matches) != 1:
        raise ValueError(f"Expected one existing distant leaf, found {len(matches)}")
    return matches[0]


def proof(client_text, server_text, level, x, z, since_line, server_since_line):
    ids = set()
    # Match the LF-based cutoffs written by Bash; CR progress records share their
    # physical line index. Do not use universal-newline translation or splitlines().
    server_records = (record for line in server_text.split("\n")[max(0, server_since_line - 1):]
                      for record in line.split("\r"))
    for line in server_records:
        match = re.search(r"TURBO_LIVE_UPDATE level=(\S+) detail=6 x=(-?\d+) z=(-?\d+) buffer=(-?\d+)", line)
        if match and match[1] == level and int(match[2]) == x and int(match[3]) == z:
            ids.add(int(match[4]))
    received = set()
    ordinary = 0
    requests = {}
    records = ((number, record) for number, line in enumerate(client_text.split("\n"), 1)
               for record in line.split("\r"))
    for number, line in records:
        if "Sending message:" in line and "FullDataSourceRequestMessage{" in line:
            match = re.search(r"futureId=(-?\d+).*?levelName=([^,}]+).*?sectionPos=(-?\d+)", line)
            if match:
                packed = int(match[3])
                sx, sz = (packed >> 8) & 0xFFFFFFF, (packed >> 36) & 0xFFFFFFF
                sx -= 0x10000000 if sx & 0x8000000 else 0
                sz -= 0x10000000 if sz & 0x8000000 else 0
                requests[int(match[1])] = (match[2], packed & 255, sx, sz)
        if number < since_line or "Received message:" not in line:
            continue
        if "FullDataPartialUpdateMessage{" in line:
            match = re.search(r"dtoBufferId=(-?\d+)", line)
            if match and int(match[1]) in ids:
                received.add(int(match[1]))
        elif "FullDataSourceResponseMessage{" in line and "payload=FullDataPayload{" in line:
            match = re.search(r"futureId=(-?\d+)", line)
            if match and requests.get(int(match[1])) == (level, 6, x, z):
                ordinary += 1
    return dict(pushed_buffers=sorted(ids), received_pushes=sorted(received),
                ordinary_target_responses=ordinary)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--client-dir", type=pathlib.Path, required=True)
    p.add_argument("--level", required=True)
    p.add_argument("--x", type=int, required=True)
    p.add_argument("--z", type=int, required=True)
    p.add_argument("--baseline", type=pathlib.Path)
    p.add_argument("--client-log", type=pathlib.Path)
    p.add_argument("--server-log", type=pathlib.Path)
    p.add_argument("--since-line", type=int, default=1)
    p.add_argument("--server-since-line", type=int, default=1)
    a = p.parse_args()
    report = dict(level=a.level, x=a.x, z=a.z, valid=False,
                  since_line=a.since_line, server_since_line=a.server_since_line)
    try:
        report.update(row(a.client_dir, a.level, a.x, a.z))
        if a.baseline is None:
            report["valid"] = not report["marker"]
        else:
            before = json.loads(a.baseline.read_text())
            if not before.get("valid") or before.get("marker") or any(before.get(k) != report[k] for k in ("level", "x", "z")):
                raise ValueError("Wrong or contaminated baseline")
            report.update(proof(a.client_log.read_bytes().decode("utf-8", errors="replace"),
                                a.server_log.read_bytes().decode("utf-8", errors="replace"),
                                a.level, a.x, a.z, a.since_line, a.server_since_line))
            report["changed_data"] = before["data_sha256"] != report["data_sha256"]
            report["changed_mapping"] = before["mapping_sha256"] != report["mapping_sha256"]
            report["valid"] = bool(report["marker"] and report["changed_data"] and report["changed_mapping"]
                                   and report["received_pushes"] and not report["ordinary_target_responses"])
    except (OSError, sqlite3.Error, ValueError, lzma.LZMAError) as error:
        report["error"] = str(error)
    print(json.dumps(report, sort_keys=True))
    raise SystemExit(0 if report["valid"] else 1)


if __name__ == "__main__":
    main()
