#!/usr/bin/env python3
"""Compile all plugin sources against an existing, real Folia 26.3 runtime.

This fallback uses the checksum-pinned v0.2.7 distribution solely as a source of
its already-shaded third-party dependencies. No old plugin classes are used as
compile input or copied into the result. Gradle remains the normal build path.
"""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import zipfile


PINNED_BASE = "58e85fce27210e7af63438d9a9d823f86ad97c9bc7be48f94438b6ec90123c20"
RELOCATIONS = {
    "org.bstats": "no.jckf.dhsupport.bstats",
    "org.json": "no.jckf.dhsupport.json",
    "org.tukaani.xz": "no.jckf.dhsupport.xz",
    "com.tcoded.folialib": "no.jckf.dhsupport.folialib",
}
SHADED_PREFIXES = tuple(value.replace(".", "/") + "/" for value in RELOCATIONS.values())


def digest(path):
    with open(path, "rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def third_party(name):
    if name.startswith(SHADED_PREFIXES):
        return True
    match = re.match(r"META-INF/versions/\d+/(.*)", name)
    return bool(match and match.group(1).startswith(SHADED_PREFIXES))


def relocate(source):
    for original, shaded in RELOCATIONS.items():
        source = source.replace(original, shaded)
    return source


def write_entry(archive, name, data):
    entry = zipfile.ZipInfo(name, (2026, 12, 8, 0, 0, 0))
    entry.compress_type = zipfile.ZIP_DEFLATED
    entry.external_attr = 0o644 << 16
    archive.writestr(entry, data)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-jar", required=True, type=Path)
    parser.add_argument("--server-dir", required=True, type=Path)
    parser.add_argument("--jdk", required=True, type=Path)
    parser.add_argument("--annotations-jar", required=True, type=Path,
                        help="Real JetBrains/Checker Framework annotation classes (compile-only)")
    parser.add_argument("--version")
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    repo = Path(__file__).resolve().parents[1]
    args.base_jar = args.base_jar.resolve()
    args.server_dir = args.server_dir.resolve()
    args.jdk = args.jdk.resolve()
    if digest(args.base_jar) != PINNED_BASE:
        raise SystemExit("The baseline is not the verified v0.2.7 dependency distribution")
    version = args.version or re.search(r"^version\s*=\s*'([^']+)'", (repo / "build.gradle").read_text(), re.M)[1]
    if not re.fullmatch(r"v?[0-9]+\.[0-9]+\.[0-9]+(?:[-.][A-Za-z0-9]+)*", version):
        raise SystemExit("Invalid version")
    build = repo / "build" / "offline"
    source = build / "src"
    classes = build / "classes"
    for path in (source, classes):
        if path.exists():
            shutil.rmtree(path)
        path.mkdir(parents=True)
    dependencies = build / "shaded-dependencies.jar"
    with zipfile.ZipFile(args.base_jar) as old, zipfile.ZipFile(dependencies, "w") as deps:
        write_entry(deps, "META-INF/MANIFEST.MF", b"Manifest-Version: 1.0\r\nMulti-Release: true\r\n\r\n")
        for name in sorted(old.namelist()):
            if not name.endswith("/") and third_party(name):
                write_entry(deps, name, old.read(name))
    source_files = []
    for original in sorted((repo / "src/main/java").rglob("*.java")):
        target = source / original.relative_to(repo / "src/main/java")
        target.parent.mkdir(parents=True, exist_ok=True)
        # Legacy JSR-305 nullability is compile-only; the matching JetBrains
        # annotation is already required by this source and by Paper's API.
        target.write_text(relocate(original.read_text()).replace(
            "javax.annotation.Nullable", "org.jetbrains.annotations.Nullable"))
        source_files.append(target)
    runtime = sorted((args.server_dir / "libraries").rglob("*.jar"))
    servers = sorted((args.server_dir / "versions" / "26.3").glob("*.jar"))
    if len(servers) != 1 or not runtime:
        raise SystemExit("Expected one unpacked Folia 26.3 server and its libraries")
    classpath = os.pathsep.join(str(path) for path in [dependencies, args.annotations_jar.resolve(), *servers, *runtime])
    (build / "compile-classpath.txt").write_text(classpath)
    argument_file = build / "sources.args"
    argument_file.write_text("\n".join('"' + str(path).replace('\\', '\\\\').replace('"', '\\"') + '"' for path in source_files) + "\n")
    command = [str(args.jdk / "bin/javac"), "--release", "25", "-encoding", "UTF-8", "-g",
               "-proc:none", "-cp", classpath, "-d", str(classes), "@" + str(argument_file)]
    completed = subprocess.run(command)
    if completed.returncode:
        raise SystemExit("Full source compilation failed; see javac diagnostics above")
    output = (args.output or repo / "build/libs/26.3" / ("Oscuma-Distant-Horizons-Turbo-" + version + ".jar")).resolve()
    output.parent.mkdir(parents=True, exist_ok=True)
    entries = {"META-INF/MANIFEST.MF": b"Manifest-Version: 1.0\r\nMulti-Release: true\r\n\r\n"}
    with zipfile.ZipFile(dependencies) as deps:
        for name in deps.namelist():
            if name != "META-INF/MANIFEST.MF":
                entries[name] = deps.read(name)
    for path in sorted(classes.rglob("*.class")):
        entries[path.relative_to(classes).as_posix()] = path.read_bytes()
    replacements = {"version": version, "mainClass": "no.jckf.dhsupport.bukkit.DhSupportBukkitPlugin", "mcApiVersion": "26.3"}
    for path in sorted((repo / "src/main/resources").rglob("*")):
        if path.is_file():
            content = path.read_bytes()
            if path.suffix in (".yml", ".yaml"):
                text = content.decode()
                for key, value in replacements.items():
                    text = text.replace("${" + key + "}", value)
                content = text.encode()
            entries[path.relative_to(repo / "src/main/resources").as_posix()] = content
    entries["licenses/DHS-GPL.txt"] = (repo / "LICENSE").read_bytes()
    for path in sorted((repo / "licenses").rglob("*")):
        if path.is_file():
            entries["licenses/" + path.relative_to(repo / "licenses").as_posix()] = path.read_bytes()
    with zipfile.ZipFile(output, "w") as jar:
        for name, data in sorted(entries.items()):
            write_entry(jar, name, data)
    result = {"version": version, "source_files": len(source_files), "compiled_classes": len(list(classes.rglob("*.class"))),
              "base_sha256": PINNED_BASE, "server_sha256": digest(servers[0]),
              "annotations_sha256": digest(args.annotations_jar),
              "artifact": str(output), "sha256": digest(output), "size_bytes": output.stat().st_size}
    (build / "build-receipt.json").write_text(json.dumps(result, indent=2) + "\n")
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
