#!/usr/bin/env python3
"""Correlate original DH network logs with decoded/persisted client LOD rows."""
import argparse
import json
import lzma
import pathlib
import re
import sqlite3


def coordinates(packed):
    x = (packed >> 8) & 0xFFFFFFF
    z = (packed >> 36) & 0xFFFFFFF
    return packed & 0xFF, x - (0x10000000 if x & 0x8000000 else 0), z - (0x10000000 if z & 0x8000000 else 0)


def distance_from_section(detail, x, z, center_x, center_z):
    """Nearest horizontal distance from the camera to the entire section footprint."""
    span = 1 << detail
    px, pz = center_x * 64, center_z * 64
    dx = max(x * span - px, px - ((x + 1) * span - 1), 0)
    dz = max(z * span - pz, pz - ((z + 1) * span - 1), 0)
    return max(dx, dz)


def inspect(client_dir, log_path, level_key, biome, since_line, center_x, center_z):
    requests = {}
    received = set()
    splits = []
    child_retries = set()
    report = dict(requests=0, responses=0, split_rejections=0, split_child_requests=0,
                  matching_client_rows=0, far_rows=0, biome_matches=0, wrong_biome_matches=0,
                  received_detail_levels=[], validated_detail_levels=[], matching_sections=[],
                  database_errors=[], codec_errors=[])
    # Bash wc -l/tail index LF-delimited physical lines. PortableMC progress output
    # contains bare CR; read_text/splitlines would silently count extra phantom lines.
    text = log_path.read_bytes().decode("utf-8", errors="replace") if log_path.exists() else ""
    records = ((number, record) for number, line in enumerate(text.split("\n"), 1)
               for record in line.split("\r"))
    for line_no, line in records:
        if "Sending message:" in line and "FullDataSourceRequestMessage{" in line:
            match = re.search(r"futureId=(-?\d+).*?levelName=([^,}]+).*?sectionPos=(-?\d+)", line)
            if not match:
                continue
            tracker, level, packed = int(match[1]), match[2], int(match[3])
            if level != level_key:
                continue
            position = coordinates(packed)
            requests[tracker] = (position, line_no)
            if line_no >= since_line:
                report["requests"] += 1
            for parent, split_line in splits:
                parent_detail, px, pz = parent
                detail, x, z = position
                if line_no > split_line and detail < parent_detail:
                    scale = 1 << (parent_detail - detail)
                    if x // scale == px and z // scale == pz:
                        child_retries.add((parent, split_line))
        elif "Received message:" in line and "ExceptionMessage{" in line and "SectionRequiresSplittingException" in line:
            match = re.search(r"futureId=(-?\d+)", line)
            if match and int(match[1]) in requests:
                position, requested_at = requests[int(match[1])]
                if position[0] > 6 and requested_at >= since_line:
                    splits.append((position, line_no))
        elif "Received message:" in line and "FullDataSourceResponseMessage{" in line and "payload=FullDataPayload{" in line:
            match = re.search(r"futureId=(-?\d+)", line)
            if match and int(match[1]) in requests and line_no >= since_line:
                position, requested_at = requests[int(match[1])]
                if requested_at >= since_line:
                    report["responses"] += 1
                    received.add(position)
        if line_no >= since_line and re.search(
            r"while fetching full data source|Failed to handle the message|DataCorruptedException|Unable to get a complete buffer|"
            r"Failed to (?:decompress|deserialize|decode)|IndexOutOfBoundsException.*(?:ByteBuf|decode)", line
        ):
            report["codec_errors"].append(line[-600:])

    report["split_rejections"] = len(splits)
    report["split_child_requests"] = len(child_retries)
    report["received_detail_levels"] = sorted({position[0] for position in received})
    validated_details = set()
    expected_biome = biome.encode()
    wrong_biome = b"minecraft:custom"
    for database in client_dir.rglob("DistantHorizons.sqlite"):
        if database.parent.name != level_key.replace(":", "@@"):
            continue
        try:
            with sqlite3.connect(database.as_uri() + "?mode=ro", uri=True, timeout=3) as connection:
                for detail, x, z in received:
                    if detail not in (6, 7, 8):
                        continue
                    row = connection.execute(
                        "SELECT CompressionMode, Mapping FROM FullData WHERE DetailLevel = ? AND PosX = ? AND PosZ = ?",
                        (detail - 6, x, z),
                    ).fetchone()
                    if not row:
                        continue
                    report["matching_client_rows"] += 1
                    # Even the closest point of a coarse section must be outside vanilla chunks.
                    if distance_from_section(detail, x, z, center_x, center_z) < 128:
                        continue
                    report["far_rows"] += 1
                    compression, mapping = row
                    if compression == 3:
                        raw = lzma.decompress(mapping)
                    elif compression == 0:
                        raw = bytes(mapping)
                    else:
                        raise ValueError(f"Expected test client LZMA2 (3), found compression {compression}")
                    report["biome_matches"] += raw.count(expected_biome)
                    report["wrong_biome_matches"] += raw.count(wrong_biome)
                    if expected_biome in raw and wrong_biome not in raw:
                        validated_details.add(detail)
                        report["matching_sections"].append(dict(detail=detail, x=x, z=z))
        except (sqlite3.Error, lzma.LZMAError, ValueError) as error:
            report["database_errors"].append(f"{database.name}: {error}")
    report["validated_detail_levels"] = sorted(validated_details)
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--client-dir", required=True, type=pathlib.Path)
    parser.add_argument("--log", required=True, type=pathlib.Path)
    parser.add_argument("--level-key", required=True)
    parser.add_argument("--biome", default="minecraft:")
    parser.add_argument("--since-line", type=int, default=1)
    parser.add_argument("--center-section-x", type=int, default=0)
    parser.add_argument("--center-section-z", type=int, default=0)
    args = parser.parse_args()
    report = inspect(args.client_dir.resolve(), args.log, args.level_key, args.biome,
                     args.since_line, args.center_section_x, args.center_section_z)
    print(json.dumps(report, sort_keys=True))
    valid = (report["responses"] > 0 and report["far_rows"] > 0 and report["biome_matches"] > 0
             and report["wrong_biome_matches"] == 0 and not report["database_errors"] and not report["codec_errors"])
    raise SystemExit(0 if valid else 1)


if __name__ == "__main__":
    main()
