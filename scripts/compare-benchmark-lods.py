#!/usr/bin/env python3
"""Compare decoded V1 LOD content from two disposable benchmark databases.

The databases may use different compression presets and mapping IDs. This
compares every run's resolved biome/block/state, height and lighting, together
with the generation steps, world compression modes and beacons. Creation times
and the independent disposable worlds' UUIDs are intentionally excluded.
"""

import argparse
import hashlib
import json
import lzma
from pathlib import Path
import re
import sqlite3
import struct


class Reader:
    def __init__(self, data):
        self.data = data
        self.offset = 0

    def take(self, count):
        if count < 0 or self.offset + count > len(self.data):
            raise ValueError("Truncated LOD payload")
        value = self.data[self.offset:self.offset + count]
        self.offset += count
        return value

    def number(self, fmt):
        return struct.unpack(fmt, self.take(struct.calcsize(fmt)))[0]

    def stream(self):
        length = self.number(">i")
        return lzma.decompress(self.take(length)) if length else b""

    def complete(self):
        if self.offset != len(self.data):
            raise ValueError("Unexpected trailing data")


def mapping_key(serialized):
    base, separator, states = serialized.partition("_STATE_")
    if not separator:
        return base, ()
    pairs = re.findall(r"\{([^{}:]+):([^{}]+)\}", states)
    if "".join("{" + key + ":" + value + "}" for key, value in pairs) != states:
        raise ValueError("Unexpected mapping state encoding")
    return base, tuple(sorted(pairs))


def decode(blob, beacons):
    dto = Reader(blob)
    position = dto.number(">Q")
    dto.number(">i")  # Stored checksum is not terrain content.
    primary = Reader(dto.stream())
    adjacent = tuple(dto.stream() for _ in range(4))
    generation_steps = dto.stream()
    world_types = dto.stream()
    mappings = Reader(dto.stream())
    mapping_count = mappings.number(">i")
    resolved = [mapping_key(mappings.take(mappings.number(">H")).decode("utf-8"))
                for _ in range(mapping_count)]
    mappings.complete()
    if dto.number(">B") != 1 or dto.number(">B") != 3:
        raise ValueError("Expected V1/XZ benchmark payload")
    flags = dto.take(3)
    dto.take(16)  # Independent creation/update wall-clock timestamps.
    dto.complete()
    if len(generation_steps) != 4096 or len(world_types) != 4096:
        raise ValueError("Invalid section metadata size")
    columns = []
    for _ in range(4096):
        count = primary.number(">H")
        column = []
        for _ in range(count):
            packed = primary.number(">Q")
            mapping_id = packed & 0xffffffff
            column.append((resolved[mapping_id], packed >> 32))
        columns.append(tuple(column))
    primary.complete()
    return position, tuple(columns), adjacent, generation_steps, world_types, flags, beacons


def rows(path):
    with sqlite3.connect("file:" + str(path.resolve()) + "?mode=ro", uri=True) as db:
        records = db.execute("SELECT detail,x,z,data,beacons FROM turbo_lods ORDER BY detail,x,z").fetchall()
    result = {}
    for detail, x, z, data, beacons in records:
        key = detail, x, z
        if key in result:
            raise ValueError("Benchmark coordinates occur in more than one world")
        result[key] = decode(data, beacons)
    if not result:
        raise ValueError("No persisted predictions")
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("baseline", type=Path)
    parser.add_argument("candidate", type=Path)
    args = parser.parse_args()
    baseline, candidate = rows(args.baseline), rows(args.candidate)
    if baseline.keys() != candidate.keys():
        raise SystemExit("FAIL: benchmark coordinate sets differ")
    mismatches = [list(key) for key in baseline if baseline[key] != candidate[key]]
    if mismatches:
        report = []
        for key_list in mismatches:
            key = tuple(key_list)
            old, new = baseline[key], candidate[key]
            report.append({"position": key_list,
                           "different_columns": [i for i, pair in enumerate(zip(old[1], new[1]))
                                                 if pair[0] != pair[1]],
                           "other_content_changed": any(old[i] != new[i] for i in (0, 2, 3, 4, 5, 6))})
        print(json.dumps({"equal": False, "sections": len(baseline),
                          "mismatches": report}, indent=2))
        raise SystemExit(1)
    canonical = repr(sorted(baseline.items())).encode("utf-8")
    print(json.dumps({"equal": True, "sections": len(baseline),
                      "columns": len(baseline) * 4096,
                      "semantic_sha256": hashlib.sha256(canonical).hexdigest(),
                      "timestamps_compared": False, "compression_bytes_compared": False}, indent=2))


if __name__ == "__main__":
    main()
