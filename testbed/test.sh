#!/usr/bin/env bash
# Runs a real server and client in a fresh world, and checks that:
#   1. Login: the client gets a level init with the expected level key.
#   2. LOD generation: the server sees the player using DH and generates LODs.
#   3. Custom biome: LODs from a datapack biome store its real key, not "minecraft:custom".
#   4. Dimension switch: moving to the nether gives a new level init, without errors.
# After each step, the server log is checked for exceptions, and the client chat for errors the
# plugin reports to the player.
#
# Needs a desktop session, as the client opens a window. Exits non-zero if any check fails.
#
# Environment:
#   LEVEL_NAME   Name of the main world. Defaults to "DH Test World".
#   SERVER_KEY   Server key in the plugin config. Defaults to an invalid one, which the plugin must not send.
#   SKIP_BUILD   Set to 1 to reuse the last built plugin jar.
#   PLUGIN_JAR   Test this plugin jar instead of building one.
#   KEEP_RUN     Set to 1 to keep testbed/run/test after a passing run. It is always kept after a failure.
#   TURBO_TEST   Set to 1 for Turbo, client-side persistence/biome checks, Nether and End.
#   CAPTURE_CLIENT Set to 1 to save a screenshot per dimension when ImageMagick is available.

set -uo pipefail

source "$(dirname "${BASH_SOURCE[0]}")/common.sh"

require_setup

export TURBO_TEST="${TURBO_TEST:-0}"
export RUN_DIR="$TESTBED_DIR/run/test"
if [[ "$TURBO_TEST" == "1" ]]; then export RUN_DIR="$TESTBED_DIR/run/test-turbo"; fi
export LEVEL_NAME="${LEVEL_NAME:-DH Test World}"
export SERVER_KEY="${SERVER_KEY:-DH testbed server!}"
export PLAYER_NAME
if [[ "$TURBO_TEST" == "1" ]]; then
    export SERVER_IP=127.0.0.1 SERVER_HOST=127.0.0.1
    export VIEW_DISTANCE=2 SIMULATION_DISTANCE=2
    export SERVER_MAX_HEAP="${SERVER_MAX_HEAP:-3G}" CLIENT_MAX_HEAP="${CLIENT_MAX_HEAP:-3G}"
fi

SERVER_DIR="$RUN_DIR/server"
CLIENT_DIR="$RUN_DIR/client"

SERVER_OUT="$RUN_DIR/server.out"
CLIENT_OUT="$RUN_DIR/client.out"
CONSOLE="$RUN_DIR/console"

# Expected level key for a world name, without a prefix. Mirrors AbstractWorldInterface.
expected_level_key()
{
    echo "$1" | sed 's/[^a-zA-Z0-9_-]//g'
}

# Expected server key sent to clients. Invalid keys are not sent, and the server logs a warning instead.
expected_server_key()
{
    if [[ -z "$1" || "$1" =~ ^[a-zA-Z0-9_-]{1,150}$ ]]; then
        echo "$1"
    fi
}

LEVEL_KEY="$(expected_level_key "$LEVEL_NAME")"
NETHER_LEVEL_KEY="$(expected_level_key "${LEVEL_NAME}_nether")"
END_LEVEL_KEY="$(expected_level_key "${LEVEL_NAME}_the_end")"
SERVER_KEY_EXPECTED="$(expected_server_key "$SERVER_KEY")"

# Datapack biome that replaces every biome in the overworld.
CUSTOM_BIOME="dhtest:test_biome"

SERVER_PID=""
CLIENT_PID=""
FAILURES=0

#===========#
# reporting #
#===========#

pass()
{
    echo "PASS  $1"
}

fail()
{
    echo "FAIL  $1"
    [[ $# -gt 1 ]] && echo "      $2"
    FAILURES=$((FAILURES + 1))
}

abort()
{
    fail "$@"
    if [[ -n "$CLIENT_PID" && "${CAPTURE_CLIENT:-0}" == "1" ]]; then capture_client "failure"; fi
    exit 1
}

#=========#
# helpers #
#=========#

# Log text without ANSI colour codes, from an optional line number onwards.
log_text()
{
    local file="$1" from="${2:-1}"

    tail -n "+$from" "$file" 2>/dev/null | sed 's/\x1b\[[0-9;]*m//g'
}

line_count()
{
    wc -l < "$1" 2>/dev/null || echo 0
}

# wait_for <file> <regex> <timeout seconds> [from line]
wait_for()
{
    local file="$1" pattern="$2" timeout="$3" from="${4:-1}"
    local deadline=$((SECONDS + timeout))

    while ((SECONDS < deadline)); do
        # With pipefail, grep -q may close the pipe before tail/sed finish, turning a
        # valid match into SIGPIPE. Consume the complete stream for log assertions.
        if log_text "$file" "$from" | grep -E "$pattern" > /dev/null; then
            return 0
        fi

        if [[ -n "$SERVER_PID" ]] && ! kill -0 "$SERVER_PID" 2>/dev/null; then
            abort "Server exited unexpectedly" "See $SERVER_OUT"
        fi

        if [[ -n "$CLIENT_PID" ]] && ! kill -0 "$CLIENT_PID" 2>/dev/null; then
            abort "Client exited unexpectedly" "See $CLIENT_OUT"
        fi
        # Minecraft 26.3 can leave a modal error window open after both GPU backends fail.
        # The process then stays alive, but waiting for a login cannot make progress.
        if [[ -n "$CLIENT_PID" ]] && grep -aq 'BackendCreationException:.*OpenGL' "$CLIENT_OUT" \
            && grep -aq 'BackendCreationException: Vulkan is not supported' "$CLIENT_OUT"; then
            abort "Client could not create an OpenGL or Vulkan window" "See the backend errors in $CLIENT_OUT"
        fi

        sleep 1
    done

    return 1
}

console()
{
    echo "$1" >&3
}

# Fails the given check if the server has logged exceptions or errors since the given line.
check_server_errors()
{
    local check="$1" from="$2"
    local errors

    if ! errors="$(python3 -I "$TESTBED_DIR/server_log_probe.py" "$SERVER_OUT" "$from")"; then
        fail "$check: server log could not be checked"
        return 1
    fi

    if [[ -n "$errors" ]]; then
        fail "$check: server logged errors" "$(echo "$errors" | head -n 1)"
        return 1
    fi

    return 0
}

# Fails the given check if the plugin has sent the player error messages since the given line.
# PluginMessageProxy catches exceptions from message handlers and sends them to the player's chat,
# so they never reach the server log. DH's own client messages have a colour code and don't match.
check_client_errors()
{
    local check="$1" from="$2"
    local errors

    errors="$(log_text "$CLIENT_OUT" "$from" | grep -aE "\[CHAT\] (§c)?Distant Horizons: |while fetching full data source|Failed to handle the message|DataCorruptedException|Unable to get a complete buffer|Failed to (decompress|deserialize|decode)" | head -n 5)"

    if [[ -n "$errors" ]]; then
        fail "$check: client or plugin reported errors" "$(echo "$errors" | head -n 1 | sed -E 's/.*\[CHAT\] //')"
        return 1
    fi

    return 0
}

# Writes a datapack that makes $CUSTOM_BIOME, a copy of vanilla plains, the only overworld biome.
# The biome definition and data pack format come from the client jar, so they match the game version.
create_biome_datapack()
{
    local pack="$SERVER_DIR/$LEVEL_NAME/datapacks/dhtest"
    local client_jar

    client_jar="$(ls "$MC_MAIN_DIR"/versions/fabric-"$MC_VERSION"-*/fabric-"$MC_VERSION"-*.jar | head -n 1)"

    mkdir -p "$pack/data/dhtest/worldgen/biome" "$pack/data/minecraft/dimension"

    python3 -I - "$client_jar" "$pack" <<'EOF'
import json, sys, zipfile

client_jar, pack = sys.argv[1], sys.argv[2]

with zipfile.ZipFile(client_jar) as jar:
    pack_format = json.loads(jar.read('version.json'))['pack_version']['data_major']
    plains = jar.read('data/minecraft/worldgen/biome/plains.json')

with open(pack + '/pack.mcmeta', 'w') as file:
    json.dump({'pack': {
        'description': 'DH Support testbed biome',
        'pack_format': pack_format,
        'min_format': pack_format,
        'max_format': pack_format,
    }}, file)

with open(pack + '/data/dhtest/worldgen/biome/test_biome.json', 'wb') as file:
    file.write(plains)

with open(pack + '/data/minecraft/dimension/overworld.json', 'w') as file:
    json.dump({
        'type': 'minecraft:overworld',
        'generator': {
            'type': 'minecraft:noise',
            'settings': 'minecraft:overworld',
            'biome_source': {'type': 'minecraft:fixed', 'biome': 'dhtest:test_biome'},
        },
    }, file)
EOF
}

# Prints how often each given biome key appears in the plugin's stored LODs, one count per line.
# LOD data holds several XZ-compressed sections, so every XZ stream in each row is decompressed.
count_lod_biomes()
{
    python3 -I - "$SERVER_DIR/plugins/DHSupport/data.sqlite" "$@" <<'EOF'
import lzma, sqlite3, sys

database, keys = sys.argv[1], [key.encode() for key in sys.argv[2:]]
counts = [0] * len(keys)

try:
    connection = sqlite3.connect('file:' + database + '?mode=ro', uri=True, timeout=10)
    rows = connection.execute('SELECT data FROM lods').fetchall()
except sqlite3.Error:
    rows = []

for (data,) in rows:
    start = 0

    while (start := data.find(b'\xfd7zXZ\x00', start)) >= 0:
        try:
            raw = lzma.LZMADecompressor(format=lzma.FORMAT_XZ).decompress(data[start:])
            counts = [count + raw.count(key) for count, key in zip(counts, keys)]
        except lzma.LZMAError:
            pass

        start += 6

print('\n'.join(str(count) for count in counts))
EOF
}

prepare_turbo_client()
{
    mkdir -p "$CLIENT_DIR/config"
    # Only the isolated test instance is configured; the release mod remains unmodified.
    cat > "$CLIENT_DIR/config/DistantHorizons.toml" <<'EOF'
_version = 6
[common.logging]
globalFileMaxLevel = "DEBUG"
logNetworkEventToFile = "DEBUG"
[common.logging.warning]
showLowMemoryWarningOnStartup = false
[common.lodBuilding]
dataCompression = "LZMA2"
[common.multiThreading]
numberOfThreads = 2
threadRunTimeRatio = 0.5
[client.advanced.graphics.quality]
lodChunkRenderDistanceRadius = 32
EOF
    cat > "$CLIENT_DIR/options.txt" <<'EOF'
onboardAccessibility:false
pauseOnLostFocus:false
skipMultiplayerWarning:true
joinedFirstServer:true
renderDistance:2
simulationDistance:5
maxFps:15
enableVsync:false
graphicsMode:0
particles:2
soundCategory_master:0.0
overrideWidth:854
overrideHeight:480
EOF
}

# Requires a genuine network response and the same distant section persisted by the client.
# Vanilla near-chunk LODs alone cannot satisfy this check.
check_turbo_delivery()
{
    local label="$1" level="$2" biome="$3" from="$4" center_x="${5:-0}"
    local report="$RUN_DIR/client-${label}.json" deadline=$((SECONDS + 180))
    while ((SECONDS < deadline)); do
        if python3 -I "$TESTBED_DIR/client_probe.py" --client-dir "$CLIENT_DIR" --log "$CLIENT_OUT" \
            --level-key "$level" --biome "$biome" --since-line "$from" --center-section-x "$center_x" > "$report"; then
            pass "$label: server LOD responses decoded and persisted by the original client, including distant biome mappings"
            cat "$report"
            return 0
        fi
        if ! kill -0 "$CLIENT_PID" 2>/dev/null || ! kill -0 "$SERVER_PID" 2>/dev/null; then
            fail "$label: client or server exited before LOD validation"
            return 1
        fi
        sleep 5
    done
    fail "$label: no correlated distant LOD row with expected biome after 180 seconds" "$(cat "$report")"
    return 1
}

check_turbo_live_update()
{
    local target x z from server_from deadline
    target=$(python3 -I - "$RUN_DIR/client-overworld.json" <<'EOF'
import json, pathlib, sys
report=json.loads(pathlib.Path(sys.argv[1]).read_text())
# Only a previously received and persisted leaf outside vanilla view can be the marker fixture.
for row in report["matching_sections"]:
    if row["detail"] == 6 and max(abs(row["x"]),abs(row["z"])) <= 64:
        print(row["x"], row["z"])
        break
EOF
)
    if [[ -z "$target" ]]; then fail "Live update: no previously received distant leaf"; return 1; fi
    read -r x z <<< "$target"
    local isolate_from=$(( $(line_count "$SERVER_OUT") + 1 ))
    console "oscumaturbolive isolate $PLAYER_NAME"
    if ! wait_for "$SERVER_OUT" "SMOKE_LIVE_ISOLATED player=$PLAYER_NAME requests=0 sync=0 realtime=true" 45 "$isolate_from"; then
        fail "Live update: could not isolate ordinary requests"; return 1
    fi
    local probe=(python3 -I "$TESTBED_DIR/marker_probe.py" --client-dir "$CLIENT_DIR" --level "$LEVEL_KEY" --x "$x" --z "$z")
    if ! "${probe[@]}" > "$RUN_DIR/live-before.json"; then
        fail "Live update: missing clean baseline" "$(cat "$RUN_DIR/live-before.json")"
        return 1
    fi
    from=$(( $(line_count "$CLIENT_OUT") + 1 ))
    server_from=$(( $(line_count "$SERVER_OUT") + 1 ))
    console "oscumaturbolive $x $z"
    if ! wait_for "$SERVER_OUT" "SMOKE_LIVE_MARKER level=$LEVEL_KEY x=$x z=$z" 90 "$server_from"; then
        fail "Live update: server did not place marker"; return 1
    fi
    deadline=$((SECONDS + 150))
    while ((SECONDS < deadline)); do
        if "${probe[@]}" --baseline "$RUN_DIR/live-before.json" --client-log "$CLIENT_OUT" --server-log "$SERVER_OUT" \
            --since-line "$from" --server-since-line "$server_from" > "$RUN_DIR/live-after.json"; then
            pass "Live update: original client stored a changed distant row with the real marker after a correlated server push"
            cat "$RUN_DIR/live-after.json"
            check_server_errors "Live update" "$server_from"
            check_client_errors "Live update" "$from"
            return 0
        fi
        if log_text "$SERVER_OUT" "$server_from" | grep "SMOKE_LIVE_FAIL" > /dev/null; then
            fail "Live update: disposable fixture failed"; return 1
        fi
        if ! kill -0 "$CLIENT_PID" 2>/dev/null || ! kill -0 "$SERVER_PID" 2>/dev/null; then
            fail "Live update: client or server exited"; return 1
        fi
        sleep 3
    done
    fail "Live update: no correlated marker replacement" "$(cat "$RUN_DIR/live-after.json")"
    return 1
}

capture_client()
{
    local label="$1"
    if [[ "${CAPTURE_CLIENT:-0}" != "1" ]]; then return; fi
    if ! command -v import > /dev/null 2>&1; then
        echo "NOTE  Screenshot skipped for $label: ImageMagick import is unavailable"
        return
    fi
    # Capture the original client's X display as evidence; do not post-process the image.
    sleep 3
    if timeout 20s import -window root "$RUN_DIR/client-${label}.png"; then
        echo "CAPTURE  $RUN_DIR/client-${label}.png"
    else
        echo "NOTE  Screenshot failed for $label; network/database checks retain their own result"
    fi
}

check_turbo_dimension()
{
    local dimension="$1" key="$2" label="$3" x="$4"
    local server_mark client_mark actual
    server_mark=$(line_count "$SERVER_OUT")
    client_mark=$(line_count "$CLIENT_OUT")
    console "execute in $dimension run tp $PLAYER_NAME $x 100 0"
    if ! wait_for "$CLIENT_OUT" "Level init received for \[$dimension\]" 90 "$client_mark"; then
        fail "$label: no level init within 90 seconds"
        return
    fi
    actual="$(log_text "$CLIENT_OUT" "$client_mark" | grep -F "Level init received for [$dimension]" | tail -n 1 | sed -E 's/.*level key \[([^]]*)\].*/\1/')"
    if [[ "$actual" != "$key" ]]; then
        fail "$label: wrong level key" "Expected $key, got $actual"
        return
    fi
    pass "$label: dimension key is $key"
    check_turbo_delivery "$label" "$key" "minecraft:" "$client_mark" "$((x / 64))"
    check_server_errors "$label" "$server_mark"
    check_client_errors "$label" "$client_mark"
    capture_client "$label"
}

stop_all()
{
    if [[ -n "$CLIENT_PID" ]] && kill -0 "$CLIENT_PID" 2>/dev/null; then
        kill -- "-$CLIENT_PID" 2>/dev/null
    fi

    if [[ -n "$SERVER_PID" ]] && kill -0 "$SERVER_PID" 2>/dev/null; then
        console "stop" 2>/dev/null

        for _ in $(seq 1 60); do
            kill -0 "$SERVER_PID" 2>/dev/null || break
            sleep 1
        done

        kill -- "-$SERVER_PID" 2>/dev/null
    fi

    exec 3>&- 2>/dev/null

    if ((FAILURES == 0)) && [[ "${KEEP_RUN:-0}" != "1" ]]; then
        rm -rf "$RUN_DIR"
    else
        echo "Logs kept in $RUN_DIR"
    fi
}

#=======#
# setup #
#=======#

rm -rf "$RUN_DIR"
mkdir -p "$RUN_DIR"
mkfifo "$CONSOLE"

if [[ "${GRAPHICS_PROBE:-0}" == "1" ]]; then
    timeout 30s python3 -I "$TESTBED_DIR/graphics_probe.py" --mc-main-dir "$MC_MAIN_DIR" \
        --output "$RUN_DIR/graphics.json" || abort "Original SDL3 graphics preflight failed" "See $RUN_DIR/graphics.json"
fi

create_biome_datapack || abort "Unable to prepare custom-biome datapack"
if [[ "$TURBO_TEST" == "1" ]]; then prepare_turbo_client; fi

trap stop_all EXIT
trap 'exit 130' INT TERM

echo "Starting server with world \"$LEVEL_NAME\" (expected level key: $LEVEL_KEY) and server key \"$SERVER_KEY\" (expected: $SERVER_KEY_EXPECTED)..."

# setsid puts each side in its own process group, so cleanup can stop everything they started.
setsid bash "$TESTBED_DIR/server.sh" < "$CONSOLE" > "$SERVER_OUT" 2>&1 &
SERVER_PID=$!

# Hold the console pipe open for the whole run. Closing it would end the server's input.
exec 3> "$CONSOLE"

wait_for "$SERVER_OUT" 'Done \(' 300 || abort "Server did not start within 300 seconds" "See $SERVER_OUT"
check_server_errors "Server startup" 1 || exit 1

#==========#
# 1. login #
#==========#

echo "Starting client..."

SERVER_MARK=$(line_count "$SERVER_OUT")

setsid bash "$TESTBED_DIR/client.sh" > "$CLIENT_OUT" 2>&1 &
CLIENT_PID=$!

if ! wait_for "$SERVER_OUT" "$PLAYER_NAME.*joined the game" 300 "$SERVER_MARK"; then
    abort "Login: client did not join within 300 seconds" "$(log_text "$SERVER_OUT" "$SERVER_MARK" | grep -E "lost connection" | head -n 1)"
fi

if ! wait_for "$CLIENT_OUT" "Level init received for \[minecraft:overworld\]" 60; then
    abort "Login: client got no level init for the overworld within 60 seconds" "$(log_text "$CLIENT_OUT" | grep -oE "Server sent invalid (level|server) key" | head -n 1)"
fi

# Give the client time to send its first LOD requests.
if [[ "$TURBO_TEST" == "1" ]]; then
    console "gamemode creative $PLAYER_NAME"
    console "tp $PLAYER_NAME 0 100 0"
fi
sleep 10

LEVEL_INIT="$(log_text "$CLIENT_OUT" | grep -oE "Level init received for \[minecraft:overworld\]: server key \[[^]]*\], level key \[[^]]*\]" | tail -n 1)"
ACTUAL_KEY="$(echo "$LEVEL_INIT" | sed -E 's/.*level key \[([^]]*)\]/\1/')"
ACTUAL_SERVER_KEY="$(echo "$LEVEL_INIT" | sed -E 's/.*server key \[([^]]*)\].*/\1/')"

if [[ "$ACTUAL_KEY" != "$LEVEL_KEY" ]]; then
    fail "Login: wrong level key" "Expected $LEVEL_KEY, got $ACTUAL_KEY"
elif [[ "$ACTUAL_SERVER_KEY" != "$SERVER_KEY_EXPECTED" ]]; then
    fail "Login: wrong server key" "Expected $SERVER_KEY_EXPECTED, got $ACTUAL_SERVER_KEY"
elif [[ "$SERVER_KEY_EXPECTED" != "$SERVER_KEY" ]] && ! log_text "$SERVER_OUT" | grep "has the server key" > /dev/null; then
    fail "Login: server did not warn about the invalid server key"
elif log_text "$CLIENT_OUT" | grep -E "invalid (level|server) key" > /dev/null; then
    fail "Login: client rejected a key" "$(log_text "$CLIENT_OUT" | grep -oE "Server sent invalid (level|server) key" | head -n 1)"
elif check_server_errors "Login" "$SERVER_MARK" && check_client_errors "Login" 1; then
    pass "Login: level key is $ACTUAL_KEY, server key is \"$ACTUAL_SERVER_KEY\""
fi

#===================#
# 2. LOD generation #
#===================#

echo "Waiting for LOD generation..."

SERVER_MARK=$(line_count "$SERVER_OUT")
CLIENT_MARK=$(line_count "$CLIENT_OUT")
if [[ "$TURBO_TEST" == "1" ]]; then
    console "dhs status"
    console "dhs status $PLAYER_NAME"
    TURBO_OVERWORLD_OK=0
    if check_turbo_delivery "overworld" "$LEVEL_KEY" "$CUSTOM_BIOME" 1; then TURBO_OVERWORLD_OK=1; fi
    check_server_errors "Turbo LOD generation" "$SERVER_MARK"
    check_client_errors "Turbo LOD generation" 1
    capture_client "overworld"
else
LOD_OK=0
DEADLINE=$((SECONDS + 120))

while ((SECONDS < DEADLINE)); do
    STATUS_MARK=$(line_count "$SERVER_OUT")
    console "dhs status"
    sleep 5

    STATUS="$(log_text "$SERVER_OUT" "$((STATUS_MARK + 1))")"
    SPEED="$(echo "$STATUS" | grep -oE "Current generation speed: [0-9.]+" | tail -n 1 | grep -oE "[0-9.]+$")"

    if echo "$STATUS" | grep -E "using Distant Horizons: .*$PLAYER_NAME" > /dev/null \
        && [[ -n "$SPEED" ]] && awk "BEGIN { exit !($SPEED > 0) }"; then
        LOD_OK=1
        break
    fi
done

if ((LOD_OK)); then
    check_server_errors "LOD generation" "$SERVER_MARK" \
        && check_client_errors "LOD generation" "$CLIENT_MARK" \
        && pass "LOD generation: $SPEED chunks per second"
else
    fail "LOD generation: no generation for $PLAYER_NAME within 120 seconds" "Last speed: ${SPEED:-none}"
    check_client_errors "LOD generation" "$CLIENT_MARK"
fi

fi

#=================#
# 3. custom biome #
#=================#

echo "Checking custom biome in LODs..."

if [[ "$TURBO_TEST" == "1" ]]; then
    # The delivery probe already decoded the mapping from the matching client SQLite row.
    if ((TURBO_OVERWORLD_OK)); then
        echo "Custom biome validated in the client database; Turbo synthetic tiles use memory cache on the server."
        if [[ -n "${LIVE_PROBE_JAR:-}" ]]; then
            check_turbo_live_update
            resume_from=$(( $(line_count "$SERVER_OUT") + 1 ))
            console "oscumaturbolive resume $PLAYER_NAME"
            wait_for "$SERVER_OUT" "SMOKE_LIVE_RESUMED player=$PLAYER_NAME" 30 "$resume_from" ||
                fail "Live update: could not restore ordinary generation for later dimension checks"
        fi
    fi
else
BIOME_OK=0
DEADLINE=$((SECONDS + 60))

while ((SECONDS < DEADLINE)); do
    mapfile -t BIOME_COUNTS < <(count_lod_biomes "$CUSTOM_BIOME" "minecraft:custom")

    if ((${BIOME_COUNTS[0]:-0} > 0)); then
        BIOME_OK=1
        break
    fi

    sleep 5
done

if log_text "$SERVER_OUT" | grep "Custom biomes are not supported" > /dev/null; then
    fail "Custom biome: server warned that custom biomes are not supported"
elif ((!BIOME_OK)); then
    fail "Custom biome: $CUSTOM_BIOME not found in stored LODs within 60 seconds" "minecraft:custom found ${BIOME_COUNTS[1]:-0} times"
elif ((${BIOME_COUNTS[1]:-0} > 0)); then
    fail "Custom biome: stored LODs also contain minecraft:custom" "${BIOME_COUNTS[1]} times"
else
    pass "Custom biome: $CUSTOM_BIOME found ${BIOME_COUNTS[0]} times in stored LODs"
fi

fi

#=====================#
# 4. dimension switch #
#=====================#

echo "Switching to the nether..."

if [[ "$TURBO_TEST" == "1" ]]; then
    check_turbo_dimension "minecraft:the_nether" "$NETHER_LEVEL_KEY" "nether" 0
    check_turbo_dimension "minecraft:the_end" "$END_LEVEL_KEY" "end" 1024
    # Report the observed split/retry behavior; do not manufacture a client request.
    python3 -I - "$RUN_DIR" <<'EOF'
import json, pathlib, sys
reports = [json.loads(path.read_text()) for path in pathlib.Path(sys.argv[1]).glob('client-*.json')]
splits = sum(report['split_rejections'] for report in reports)
children = sum(report['split_child_requests'] for report in reports)
if splits and children:
    print(f'PASS  Real client split fallback: {splits} larger-section rejections, {children} retried as child sections')
elif splits:
    print(f'NOTE  Observed {splits} larger-section rejections; no child retry captured in this run')
else:
    print('NOTE  Client requested leaf sections in this run; larger-section splitting is covered by codec fixtures, not claimed as observed')
EOF
else
SERVER_MARK=$(line_count "$SERVER_OUT")
CLIENT_MARK=$(line_count "$CLIENT_OUT")

# Creative, so the player can't suffocate if they land inside netherrack.
console "gamemode creative $PLAYER_NAME"
console "execute in minecraft:the_nether run tp $PLAYER_NAME 0 100 0"

if wait_for "$CLIENT_OUT" "Level init received for \[minecraft:the_nether\]" 60 "$CLIENT_MARK"; then
    NETHER_KEY="$(log_text "$CLIENT_OUT" "$CLIENT_MARK" | grep -oE "Level init received for \[minecraft:the_nether\]: .*level key \[[^]]*\]" | tail -n 1 | sed -E 's/.*level key \[([^]]*)\]/\1/')"

    # Give the client time to send LOD requests for the new level.
    sleep 20

    if [[ "$NETHER_KEY" != "$NETHER_LEVEL_KEY" ]]; then
        fail "Dimension switch: wrong nether level key" "Expected $NETHER_LEVEL_KEY, got $NETHER_KEY"
    elif log_text "$CLIENT_OUT" "$CLIENT_MARK" | grep "invalid level key" > /dev/null; then
        fail "Dimension switch: client rejected the level key"
    elif check_server_errors "Dimension switch" "$SERVER_MARK" && check_client_errors "Dimension switch" "$CLIENT_MARK"; then
        pass "Dimension switch: nether level key is $NETHER_KEY"
    fi
else
    fail "Dimension switch: client got no level init for the nether within 60 seconds"
fi

fi

#=========#
# summary #
#=========#

if ((FAILURES > 0)); then
    echo "$FAILURES check(s) failed."
    exit 1
fi

echo "All checks passed."
