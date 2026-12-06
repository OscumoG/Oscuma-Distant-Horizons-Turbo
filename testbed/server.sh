#!/usr/bin/env bash
# Builds the plugin and runs a Paper server with it in the foreground. Type "stop" to shut down.
#
# Environment:
#   LEVEL_NAME   Name of the main world. Defaults to a name with a space in it,
#                since world names like that have broken level key lookups before.
#   SKIP_BUILD   Set to 1 to reuse the last built plugin jar.
#   PLUGIN_JAR   Use this plugin jar instead of building one. Implies SKIP_BUILD.
#   PLAYER_NAME  Player to make operator, so /dhs works in game. Defaults to DhTester.
#   SERVER_KEY   Sets server_key in the plugin config when it is first created.
#   SERVER_JAR   Use a compatible Folia/Paper server JAR instead of the pinned Paper build.
#   TEST_JAVA    Java 25 executable, overriding the downloaded Mojang runtime.

set -euo pipefail

source "$(dirname "${BASH_SOURCE[0]}")/common.sh"

require_setup

LEVEL_NAME="${LEVEL_NAME:-DH Test World}"

if [[ -z "${PLUGIN_JAR:-}" ]]; then
    if [[ "${SKIP_BUILD:-0}" != "1" ]]; then
        (cd "$PROJECT_DIR" && bash gradlew --quiet build -x test)
    fi

    PLUGIN_JAR="$(ls -t "$PROJECT_DIR"/build/libs/"$MC_VERSION"/Oscuma-Distant-Horizons-Turbo-*.jar | head -n 1)"
fi

mkdir -p "$SERVER_DIR/plugins"

rm -f "$SERVER_DIR"/plugins/DistantHorizonsSupport-*.jar "$SERVER_DIR"/plugins/Oscuma-Distant-Horizons-Turbo-*.jar
cp "$PLUGIN_JAR" "$SERVER_DIR/plugins/"
if [[ -n "${LIVE_PROBE_JAR:-}" ]]; then
    [[ "${TURBO_TEST:-0}" == "1" && "${SERVER_IP:-127.0.0.1}" == "127.0.0.1" ]]
    cp "$LIVE_PROBE_JAR" "$SERVER_DIR/plugins/OscumaTurboSmoke.jar"
fi

# Start from the plugin's default config, so settings that aren't overridden keep their defaults.
if [[ ( -n "${SERVER_KEY:-}" || "${TURBO_TEST:-0}" == "1" ) && ! -f "$SERVER_DIR/plugins/DHSupport/config.yml" ]]; then
    mkdir -p "$SERVER_DIR/plugins/DHSupport"

    python3 -I - "$PLUGIN_JAR" "$SERVER_DIR/plugins/DHSupport/config.yml" "${SERVER_KEY:-}" "${TURBO_TEST:-0}" "${LIVE_PROBE_JAR:-}" <<'EOF'
import json, re, sys, zipfile

plugin_jar, config_path, server_key, turbo_test, live_probe = sys.argv[1:]

with zipfile.ZipFile(plugin_jar) as jar:
    config = jar.read('config.yml').decode()

overrides = {'server_key': server_key}
if turbo_test == '1':
    overrides.update(turbo_enabled=True, generate_new_chunks=False, generate_new_chunks_warning=False,
        turbo_workers=2, turbo_pending=8, turbo_load_guard=True, turbo_cpu_limit_percent=0,
        turbo_mspt_reduce=40, turbo_mspt_pause=50, turbo_structures=False,
        render_distance=32, client_lod_request_concurrency_limit=2, login_data_sync_rc_limit=2,
        real_time_updates_enabled=bool(live_probe), check_for_updates=False)
    if live_probe:
        overrides.update(debug=True, real_time_update_radius=128)
# Replace only root keys, retaining world overrides and avoiding duplicate YAML keys.
for key, value in overrides.items():
    line = key + ': ' + json.dumps(value)
    if re.search(r'^' + re.escape(key) + r':[^\n]*$', config, re.M):
        config = re.sub(r'^' + re.escape(key) + r':[^\n]*$', lambda ignored: line, config, flags=re.M)
    else:
        config += '\n' + line + '\n'
with open(config_path, 'w') as file:
    file.write(config.rstrip('\n') + '\n')
EOF
fi

echo "eula=true" > "$SERVER_DIR/eula.txt"

# Only written once, so manual changes to server.properties are kept between runs.
if [[ ! -f "$SERVER_DIR/server.properties" ]]; then
    # Non-ASCII characters are written as \uXXXX escapes, which Java's properties format always understands.
    ESCAPED_LEVEL_NAME="$(python3 -I -c 'import sys; print("".join(c if ord(c) < 128 else "\\u%04x" % ord(c) for c in sys.argv[1]))' "$LEVEL_NAME")"

    cat > "$SERVER_DIR/server.properties" <<EOF
level-name=$ESCAPED_LEVEL_NAME
server-ip=${SERVER_IP:-127.0.0.1}
server-port=${SERVER_PORT:-25565}
online-mode=false
white-list=false
motd=DH Support testbed
spawn-protection=0
view-distance=${VIEW_DISTANCE:-8}
simulation-distance=${SIMULATION_DISTANCE:-4}
EOF
fi

# Commands like /dhs need operator. In offline mode the UUID is derived from the name, like Java's UUID.nameUUIDFromBytes().
if [[ ! -f "$SERVER_DIR/ops.json" ]] || ! grep -q "\"$PLAYER_NAME\"" "$SERVER_DIR/ops.json"; then
    PLAYER_UUID="$(python3 -c '
import hashlib, sys, uuid
digest = bytearray(hashlib.md5(("OfflinePlayer:" + sys.argv[1]).encode()).digest())
digest[6] = digest[6] & 0x0f | 0x30
digest[8] = digest[8] & 0x3f | 0x80
print(uuid.UUID(bytes=bytes(digest)))
' "$PLAYER_NAME")"

    cat > "$SERVER_DIR/ops.json" <<EOF
[
  {
    "uuid": "$PLAYER_UUID",
    "name": "$PLAYER_NAME",
    "level": 4,
    "bypassesPlayerLimit": false
  }
]
EOF
fi

echo "Starting $(basename "$SERVER_JAR") with $(basename "$PLUGIN_JAR")..."

# Java encodes file paths using the locale. Without UTF-8, it can't create worlds with names like "世界".
export LC_ALL=C.UTF-8

cd "$SERVER_DIR"
live_flags=()
if [[ -n "${LIVE_PROBE_JAR:-}" ]]; then
    live_flags=(-Doscuma.turbo.live=true "-Doscuma.turbo.live_world=$LEVEL_NAME")
fi
exec "$JAVA" "-Xms${SERVER_MIN_HEAP:-1G}" "-Xmx${SERVER_MAX_HEAP:-3G}" "${live_flags[@]}" -jar "$SERVER_JAR" --nogui
