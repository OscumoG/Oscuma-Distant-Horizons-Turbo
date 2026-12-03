#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
if [[ $# != 1 ]]; then echo "Usage: bash scripts/test-core.sh /absolute/path/to/DistantHorizonsSupport-0.15.0-SNAPSHOT.jar" >&2; exit 2; fi
jar_path=$(realpath "$1")
expected=8c7a3b8c2bff77acd7e80bf22d868eb485cf6c05c48bbd84feb9bff28e5f367c
actual=$(sha256sum "$jar_path" | cut -d ' ' -f 1)
[[ "$actual" == "$expected" ]] || { echo "Different DHS snapshot; revalidate ABI first" >&2; exit 1; }
build=$(mktemp -d)
trap 'rm -rf "$build"' EXIT
mapfile -t sources < <(find src/main/java src/test/java -name '*.java' | sort)
javac --release 21 -cp "$jar_path" -d "$build" "${sources[@]}"
java -cp "$build:$jar_path" oscuma.dhturbo.HybridLodBuilderTest
