#!/usr/bin/env bash
# Verify interoperability with the original DH release codecs, without a game/display.
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/common.sh"
mkdir -p "$CACHE_DIR"
download "$DH_URL" "$DH_JAR" sha512 "$DH_SHA512"
cd "$PROJECT_DIR"
exec bash gradlew test testDhProtocolInterop "-PdhClientJar=$DH_JAR"
