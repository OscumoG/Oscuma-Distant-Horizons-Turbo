#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
if [[ $# == 1 && ${1:-} == --async-batch ]]; then
    batch_build=$(mktemp -d)
    trap 'rm -rf "$batch_build"' EXIT
    javac --release 21 -d "$batch_build" \
        src/main/java/oscuma/dhturbo/AsyncBatch.java \
        src/standaloneTest/java/oscuma/dhturbo/AsyncBatchTest.java
    java -Xverify:all -cp "$batch_build" oscuma.dhturbo.AsyncBatchTest
    exit
fi
[[ $# == 1 ]] || { echo "Usage: bash scripts/test-core.sh /path/to/original/DistantHorizonsSupport-0.15.0-SNAPSHOT.jar" >&2; exit 2; }
jar_path=$(realpath "$1")
expected=8c7a3b8c2bff77acd7e80bf22d868eb485cf6c05c48bbd84feb9bff28e5f367c
[[ $(sha256sum "$jar_path" | cut -d ' ' -f1) == "$expected" ]] || { echo "Unexpected original DHS JAR" >&2; exit 1; }
build=$(mktemp -d)
trap 'rm -rf "$build"' EXIT
# The original snapshot uses shaded XZ. Only relocate imports in temporary sources for the ABI test.
for f in src/main/java/oscuma/dhturbo/{HybridLodBuilder,SectionWorkQueue,AsyncBatch}.java src/standaloneTest/java/oscuma/dhturbo/*.java; do
    sed 's/org\.tukaani\.xz/no.jckf.dhsupport.xz/g' "$f" > "$build/$(basename "$f")"
done
javac --release 21 -cp "$jar_path" -d "$build" "$build"/*.java
java -cp "$build:$jar_path" oscuma.dhturbo.HybridLodBuilderTest
java -cp "$build:$jar_path" oscuma.dhturbo.SectionWorkQueueTest
java -cp "$build:$jar_path" oscuma.dhturbo.AsyncBatchTest
