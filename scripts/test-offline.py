#!/usr/bin/env python3
"""Run standalone regression tests against the full, compiled plugin JAR."""

import argparse
import importlib.util
import os
from pathlib import Path
import re
import shutil
import subprocess


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--artifact", type=Path, required=True)
    parser.add_argument("--jdk", type=Path, required=True)
    parser.add_argument("--dh-client-jar", type=Path)
    args = parser.parse_args()
    repo = Path(__file__).resolve().parents[1]
    module = importlib.util.spec_from_file_location("offline_build", Path(__file__).with_name("build-offline.py"))
    build_helper = importlib.util.module_from_spec(module)
    module.loader.exec_module(build_helper)
    build = repo / "build/offline"
    if not (build / "compile-classpath.txt").is_file():
        raise SystemExit("Run build-offline.py first to resolve the actual server dependencies")
    source = build / "test-src"
    classes = build / "test-classes"
    for directory in (source, classes):
        if directory.exists():
            shutil.rmtree(directory)
        directory.mkdir(parents=True)
    tests = []
    sources = []
    for original in sorted((repo / "src/standaloneTest/java").rglob("*.java")):
        target = source / original.relative_to(repo / "src/standaloneTest/java")
        target.parent.mkdir(parents=True, exist_ok=True)
        text = build_helper.relocate(original.read_text()).replace("javax.annotation.Nullable", "org.jetbrains.annotations.Nullable")
        target.write_text(text)
        sources.append(target)
        if re.search(r"public\s+static\s+void\s+main\s*\(", text):
            package = re.search(r"^package\s+([\w.]+);", text, re.M)[1]
            tests.append(package + "." + original.stem)
    artifact = args.artifact.resolve()
    cp = str(artifact) + os.pathsep + (build / "compile-classpath.txt").read_text().strip()
    if args.dh_client_jar:
        cp += os.pathsep + str(args.dh_client_jar.resolve())
    compiled = subprocess.run([str(args.jdk / "bin/javac"), "--release", "25", "-encoding", "UTF-8",
                               "-proc:none", "-cp", cp, "-d", str(classes), *map(str, sources)])
    if compiled.returncode:
        raise SystemExit("Standalone test compilation failed")
    cp = str(classes) + os.pathsep + cp
    for test in tests:
        if test.endswith(".DhProtocolInteropTest") and not args.dh_client_jar:
            print("SKIP: official DH client interoperability (pass --dh-client-jar)", flush=True)
            continue
        command = [str(args.jdk / "bin/java"), "-Xverify:all", "-ea", "-cp", cp, test]
        if test.endswith(".DhProtocolInteropTest"):
            command.append(str(args.dh_client_jar.resolve()))
        print("RUN: " + test, flush=True)
        result = subprocess.run(command)
        if result.returncode:
            raise SystemExit("FAILED: " + test)
    print("PASS: all available standalone regression suites", flush=True)


if __name__ == "__main__":
    main()
