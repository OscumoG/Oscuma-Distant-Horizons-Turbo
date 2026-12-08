#!/usr/bin/env python3
"""Create a test-only structure pack from the pinned Dungeons and Taverns archive.

Copies original NBT bytes into an isolated namespace, with no worldgen definitions,
functions or tags. The original archive is an external test input, never bundled
with the plugin. Decompressed sizes are counted through a bounded read buffer.
"""

import argparse
import gzip
import hashlib
import io
import json
from pathlib import Path
import re
import zipfile


EXPECTED_SHA256 = "eeaff932d07f32c957df0ee5e5ac6378c9361ce32366858872590abe22b90785"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, required=True)
    parser.add_argument("--runtime-jar", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if args.output.exists():
        raise SystemExit("Refusing to overwrite a fixture")
    with args.source.open("rb") as stream:
        source_hash = hashlib.file_digest(stream, "sha256").hexdigest()
    if source_hash != EXPECTED_SHA256:
        raise SystemExit("Expected the pinned Dungeons and Taverns v6.1.0 archive")
    with zipfile.ZipFile(args.runtime_jar) as runtime:
        version = json.loads(runtime.read("version.json"))["pack_version"]
    data_format = [version["data_major"], version["data_minor"]]
    args.output.parent.mkdir(parents=True, exist_ok=True)
    copied = []
    with zipfile.ZipFile(args.source) as source, zipfile.ZipFile(args.output, "x", zipfile.ZIP_DEFLATED) as target:
        target.writestr("pack.mcmeta", json.dumps({"pack": {"description": "Test-only large fingerprint fixture",
            "min_format": data_format, "max_format": data_format}}))
        for entry in sorted(source.infolist(), key=lambda item: item.filename):
            match = re.fullmatch(r"data/([a-z0-9_.-]+)/structure/([a-z0-9_./-]+)\.nbt", entry.filename)
            if not match:
                continue
            if any(part in ("", ".", "..") for part in match[2].split("/")):
                raise SystemExit("Unsafe input resource path")
            if entry.file_size > 16 * 1024 * 1024:
                raise SystemExit("Unexpectedly large compressed fixture template")
            payload = source.read(entry)
            size = 0
            with gzip.GzipFile(fileobj=io.BytesIO(payload)) as decoded:
                while block := decoded.read(65536):
                    size += len(block)
                    if size > 128 * 1024 * 1024:
                        raise SystemExit("Fixture template exceeds individual bound")
            name = f"data/oscuma_fingerprint_fixture/structure/{match[1]}/{match[2]}.nbt"
            target.writestr(name, payload)
            copied.append({"source": entry.filename, "target": name, "gzip_bytes": len(payload),
                           "raw_nbt_bytes": size, "sha256": hashlib.sha256(payload).hexdigest()})
    total = sum(item["raw_nbt_bytes"] for item in copied)
    if len(copied) != 5420 or total != 410090727:
        raise SystemExit("Pinned source did not produce the expected complete structure inventory")
    with args.output.open("rb") as stream:
        output_hash = hashlib.file_digest(stream, "sha256").hexdigest()
    report = {"source_sha256": source_hash, "fixture_sha256": output_hash, "data_pack_format": data_format,
              "templates": len(copied), "raw_nbt_bytes": total,
              "gzip_nbt_bytes": sum(item["gzip_bytes"] for item in copied),
              "maximum_single_raw_nbt_bytes": max(item["raw_nbt_bytes"] for item in copied),
              "worldgen_definitions": 0, "functions": 0, "original_nbt_bytes_preserved": True,
              "files": copied}
    args.output.with_suffix(".manifest.json").write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps({key: value for key, value in report.items() if key != "files"}, indent=2))


if __name__ == "__main__":
    main()
