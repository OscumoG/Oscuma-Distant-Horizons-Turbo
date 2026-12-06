# Testbed

A real Paper or Folia server running the plugin, and an unmodified Fabric client running Distant Horizons 3.4.0 on Minecraft 26.3, for manual and end-to-end testing.

Pinned versions live in `versions.env`.

## Usage

```sh
testbed/setup.sh    # Once, and after bumping versions.env. Downloads into testbed/.cache.
testbed/server.sh   # Builds the plugin and runs the server in the foreground. Type "stop" to quit.
testbed/client.sh   # In a second terminal. Opens a game window and joins the server.
```

The server runs in offline mode with the whitelist off, and the client logs in offline as `DhTester`, who is made operator so `/dhs` works in game. Set `PLAYER_NAME` for both scripts to use another name.

By default the main world is called `DH Test World`. The space in the name tests level key sanitizing. Set `LEVEL_NAME` before the first `server.sh` run to use another name. `server.properties` is only written when it doesn't exist, so to change it later, edit the file or delete `testbed/run`.

Set `SKIP_BUILD=1` to start the server without rebuilding the plugin.

Use `SERVER_JAR=/absolute/path/to/folia.jar` to test Folia instead of the pinned Paper build, and `TEST_JAVA=/absolute/path/to/java` to select Java 25 for the server. The client launcher installs its compatible Java runtime. Use a desktop session or an X server with OpenGL support for the client; a headless JVM alone cannot run Minecraft's renderer.

## Protocol interoperability without Minecraft

```sh
testbed/protocol.sh
# Or reuse the downloaded, original release:
./gradlew test testDhProtocolInterop -PdhClientJar=/absolute/path/to/DistantHorizons-3.4.0-26.3-fabric-neoforge.jar
```

The dedicated task verifies the release JAR's SHA-512 and loads its actual classes. It checks message IDs, level and server keys, all session configuration fields, request trackers and timestamps, split reassembly, responses, partial updates, beacons, cancellation, UTF-8 error messages, and the official V1/XZ DTO reader against all 4096 columns. Trackable message allocation bypasses its loaded-game constructor guard; its original codec methods run unchanged. This is a codec test and does not claim to exercise login, rendering, or database persistence inside Minecraft.

The protocol and data-format evidence is recorded in [PROTOCOL-3.4.md](PROTOCOL-3.4.md).

## Automated test

```sh
testbed/test.sh
```

Starts a server and client in a fresh world under `testbed/run/test`, runs four checks, shuts both down and exits non-zero if any check fails. A run takes about two minutes, and needs a desktop session since the client opens a window.

1. **Login**: the client gets a level init for the overworld with the expected level key.
2. **LOD generation**: `dhs status` shows the player using DH, with a generation speed above zero.
3. **Custom biome**: the world gets a datapack that makes `dhtest:test_biome`, a copy of plains, the only overworld biome. The plugin's stored LODs must contain that key and not `minecraft:custom`, and the server must not warn that custom biomes are unsupported.
4. **Dimension switch**: teleporting to the nether gives a level init with the nether's level key.

The plugin config gets the invalid server key `DH testbed server!`. The plugin must warn about it and send clients an empty server key instead. Set `SERVER_KEY` to test another one.

Each check also fails if the server logged exceptions, or if the plugin sent the player an error message in chat. Handler exceptions only show up in chat, not in the server log.

The run directory is deleted after a passing run, and kept after a failure for its `server.out` and `client.out` logs. Set `KEEP_RUN=1` to always keep it, and `PLUGIN_JAR` to test a prebuilt jar, such as an older version.

## Turbo client test

```sh
TURBO_TEST=1 KEEP_RUN=1 SERVER_JAR=/absolute/path/to/folia.jar \
    PLUGIN_JAR=/absolute/path/to/Oscuma-Distant-Horizons-Turbo-0.2.0-rc.1.jar \
    bash testbed/test.sh
# On a Linux CI host with Xvfb and Mesa OpenGL:
LIBGL_ALWAYS_SOFTWARE=1 SDL_VIDEO_DRIVER=x11 SDL_VIDEO_FORCE_EGL=1 \
    GRAPHICS_PROBE=1 TURBO_TEST=1 KEEP_RUN=1 SERVER_JAR=/absolute/path/to/folia.jar \
    xvfb-run -a bash testbed/test.sh
```

Minecraft 26.3 uses SDL3/RenderPearl. On the CI Xvfb display its GLX path rejected the requested sRGB visual, so CI selects SDL3's documented [`SDL_VIDEO_FORCE_EGL`](https://wiki.libsdl.org/SDL3/SDL_HINT_VIDEO_FORCE_EGL) route. `GRAPHICS_PROBE=1` loads the original SDL3 native library from the launcher cache, creates the same OpenGL 3.3 core/sRGB context, and checks the `glGetError` function identity that RenderPearl requires. It saves the actual renderer, OpenGL version and result in `graphics.json`; failure stops the run before starting Minecraft. The probe does not change the Minecraft or DH JARs.

This separate scenario uses `testbed/run/test-turbo`, enables Turbo, disables new Minecraft chunk generation for LOD requests, and keeps the MSPT guard active. The CPU admission threshold is disabled for reproducible shared CI scheduling; this run is not a CPU-pressure test. The server binds only to `127.0.0.1`, uses view distance 2 and at most 3 GB heap. The original client uses a small window, view distance 2 and a 32-chunk DH radius. `versions.env` also pins the Folia 26.3 build 30 artifact and hash for CI.

Turbo synthetic tiles stay in server memory, so checking only the server SQLite database would miss them. `client_probe.py` correlates the real client's outgoing request tracker and packed section position with its incoming nonempty response, then requires that same distant section to exist in the **client's** `FullData` table. It matches details 6–8 to database details 0–2 and reports the received and validated detail levels separately. The nearest edge of the entire section must be at least 128 blocks from the stationary camera, including coarse sections. It decompresses that row's biome mapping and verifies the custom biome key in the overworld. The isolated test config selects XZ for the client database so this inspection needs only Python's standard library.

The scenario repeats network-response and persisted-row checks in the Nether and End, checks level keys and codec errors, and reports larger-section rejection followed by child requests if the original client actually exercises that path. Unobserved splitting is explicitly reported as unobserved. A populated client database proves received data was decoded and persisted; visual correctness of every rendered block/model still requires inspecting the running client or captured images. Set `CAPTURE_CLIENT=1` to save an unaltered screenshot from the X display for each dimension using ImageMagick's `import`; unavailable screenshot support is reported separately from the network checks. Logs, per-dimension JSON reports and captures are kept with `KEEP_RUN=1`.

Run `python3 -I testbed/test_client_probe.py` to verify that unrelated responses, missing rows and codec errors cannot produce a passing evidence report.

## Files

- `testbed/.cache`: launcher, game files, Java runtime, Paper and DH jars. Shared between runs.
- `testbed/run/server`, `testbed/run/client`: server and client game directories, including worlds, configs and logs.

Both are gitignored. Delete `testbed/run` for a fresh world and fresh configs.

## Useful log lines

- Client, `testbed/run/client/logs/latest.log`: `Level init received for [...]: server key [...], level key [...]`
- Server console: `dhs status` shows DH players and generation speed.

## Cold LOD comparison

The smoke runner can exercise both the legacy DHS workflow and Turbo through
the same request entry point. Run the two modes sequentially with the same
Java settings, candidate, bootstrap server and disposable world inputs:

```bash
for mode in legacy turbo; do
  python3 scripts/run-folia-smoke.py --server "$SERVER_JAR" --plugin "$PLUGIN_JAR" \
    --probe "$PROBE_JAR" --config src/main/resources/config.yml --work "$WORK/$mode" \
    --benchmark "$mode" --concurrency 4 --sections 16
done
```

Add `--dimensions` to measure each standard dimension or repeat `--datapack`
with ZIPs in load order and `--worldgen-plugin` with JAR copies to exercise
staging world generation. Repeat `--extra-dimension namespace:path` to include
dimensions supplied by those packs. Supply the same inputs to both runs. The benchmark
uses a fresh seed-9172317 loopback world, one untimed warm-up section per
dimension, and distinct cold sections for the timed requests. Legacy mode
generates real chunks in that disposable world. Turbo checks that the
requested chunks remain absent and that their LODs stay out of the
authoritative SQLite table.

Each `benchmark.json` records the input hashes, request throughput and
latency, process CPU time, sampled heap, sampled global MSPT, LOD payload
sizes and the persisted area of interest after shutdown. The controlled
comparison disables Turbo admission limits. Use the separate `--pressure`
probe to exercise pause and recovery, and measure player-region MSPT and
network latency separately with clients connected to a staging server.
