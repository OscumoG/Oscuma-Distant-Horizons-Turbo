# Oscuma Distant Horizons Turbo

Server-side Distant Horizons support for **Minecraft 26.3**, with detached terrain generation for distant, unexplored sections. Version **v0.2.6** targets **DH 3.4.0 / protocol 17** and is tested against the checksum-pinned **Folia 26.3 build 30** distribution. The exact Canvas revision observed on OscumaCraft is tracked separately in [compatibility-target.md](docs/compatibility-target.md). The CI also attempts official build 1045 through Canvas's documented API; if unavailable it reconstructs commit `8f1bc5c1636ddb048b36061ff4a83759256bd1e2` and clearly labels the result. The same smoke and original-client suites run against that runtime.

The plugin keeps the Bukkit name **DHSupport**, existing world/server keys and the original SQLite layout. The normal client is the unmodified DH release; it receives LOD data, not the world seed. This fork combines DHS's GPL server integration with the attributed MIT detached-generation code from Pocky-l/dhturbo. See `LICENSE`, `licenses/`, and [the upstream DHS documentation](docs/upstream-dhs-readme.md).

## Terrain and client behavior

| Input | Result |
|---|---|
| Existing complete chunks | Load with generation disabled, take snapshots on the owning region, and use the normal DHS builder. |
| Mixed section | Real snapshot columns take precedence; only absent columns use detached terrain. |
| Entirely absent section | Sample noise, material rules and optional virtual features without creating Minecraft chunks. |
| Partial chunk | Predict only its visual columns, without loading or completing it; never write this prediction to disk or SQLite. |
| Outdated/unknown chunk status | Return a controlled protocol rejection without stack traces. Cache the refusal for 30 seconds (at most 8192 sections); invalidate it when terrain changes/loads or worlds unload. Never upgrade, load or predict unknown/outdated saved terrain. Counters are aggregated in `/dhs status`. |
| Real terrain appears later | Revalidate all source categories after encoding. Invalidate predicted chunks on both new and existing full chunk loads, without cancelling a worker's own complete-chunk snapshot reads; rebuild and check freshness before delivery. |
| Client requests detail 7 or 8 | Directly sample a 128×128 or 256×256 prediction-only footprint into 4096 columns. If completed/outdated chunks, stored LODs, exact feature replay or borders are involved, request child sections instead. Larger details always split. |

Overworld uses a height-field approximation. Nether and End use full vertical density profiles, including Nether cavities, fluid and ceiling, and End islands with air beneath them. The vertical range, default block/fluid, biomes and skylight flag come from the registered generator/dimension. In 26.3 the vanilla End has `has_skylight: true`; this does not change its full-profile selection.

Worlds with a native `NoiseBasedChunkGenerator` can use Turbo, including datapack dimensions. Turbo reads their noise and materials from the active registries and uses a full vertical profile for custom dimension keys to preserve caves, separated layers, and voids. Worlds with a custom Bukkit generator remain outside this predictor's scope. Synthetic columns use the **SURFACE** generation step, and real columns use the existing DHS generation steps. The client receives DH 3.4's SURFACE_ONLY generation plan for a Turbo-enabled world, including after dimension changes.

### Vegetation and structures

`turbo_vegetation: approximate` is the conservative default: deterministic biome-shaped trees and ground cover. `replay` executes the vanilla vegetation features on a bounded virtual level, with native decoration seeds; a feature that requires unsupported live-world access causes that tile to use the approximate mode. `off` omits vegetation.

`turbo_structures: true` enables detached structure-piece replay, including terrain adaptation. The regression fixtures cover plains villages, warm ocean ruins, Nether bastions/fortresses and End cities. Piece writes, footprints, caches and work are bounded. Unsupported calls skip that structure rather than access a live world. These visual approximations do not claim that every custom datapack, server fork hook or structure will match later real generation block for block.

## Configuration

Turbo remains opt-in. Merge settings into the existing YAML; do not create duplicate `worlds` keys. For example:

```yaml
turbo_enabled: false
turbo_coarse_lods: true
turbo_workers: 16
turbo_initial_workers: 4
turbo_pending: 32
turbo_vegetation: approximate
turbo_structures: false

turbo_load_guard: true
turbo_cpu_limit_percent: 90
turbo_mspt_reduce: 40
turbo_mspt_pause: 50

turbo_disk_cache: false
turbo_disk_cache_entries: 4096
turbo_disk_cache_mib: 128
turbo_disk_cache_hours: 24

worlds:
  world:
    turbo_enabled: true
  world_nether:
    turbo_enabled: true
  world_the_end:
    turbo_enabled: true
```

Use the actual world names. Existing `render_distance` configuration remains in effect; its supplied default is 1024. The example does not enable real chunk generation for Turbo requests.

`/dhs reload` refreshes Turbo workers, captured settings and contexts and retires old requests/caches. Resource/datapack reload also refreshes the contexts. Existing level/server identifiers are preserved; changing those identifiers still requires the appropriate client reconnection/restart workflow. Worker and persistent-cache bounds are global; generation settings can be overridden per world.

### Load protection

The monitor runs every ten global ticks. It reads Folia's actual five-second average tick duration on the global scheduler and on a rotating sample of up to eight player entity schedulers. The largest recent measurement is used; player measurements expire after three seconds. This is a bounded sample of active player regions, not a simultaneous measurement of every region.

With defaults, measured MSPT at 40 reduces new-work concurrency and at 50 pauses it. CPU at 90% or scheduler delay at 150 ms also reduces concurrency; delay at 300 ms pauses it. Three healthy samples restore one worker at a time. A monitor heartbeat older than three seconds fails closed. In-flight jobs can finish and memory-cache hits remain available. Rejected work uses DH's rate-limit response so the client can retry. `/dhs status` reports the measured pressure and admission limit. CPU threshold `0` disables only the CPU signal.

### Caches and existing data

Memory caching is bounded to 256 sections, 32 MiB and five minutes, with deduplication and a bounded pending queue. Cache keys include detail; a leaf change invalidates its detail-7 and detail-8 ancestors. Coarse predictions are memory-only and never enter the original database. Recently served sections are tracked separately for bounded live refreshes.

Optional disk caching is stored in `plugins/DHSupport/turbo-cache`, **separate from `data.sqlite`**. Only entirely absent sections are eligible. Before and after a disk hit, all sixteen chunks must still be `NOT_GENERATED`. Checksummed files are written by atomic rename, bounded by entries, bytes and TTL, and keyed by world/coordinates plus a conservative generation fingerprint. That fingerprint includes active registries and tags, concrete world-generation/data-resource stacks in pack order, effective templates, settings/salts, seed, dimension, materials and plugin/server code. Fingerprinting and filesystem work run on workers. An unavailable identity or cache falls back to memory.

Fingerprinting is memoized until context reload. Plugins that mutate registries or templates in memory without a resource-reload event are outside this contract; refresh Turbo after such an integration changes generation inputs.

Invalidation, status and close do not wait for disk I/O on a region thread. File deletion is deferred; it is not a durable invalidation journal. Correctness after restart comes from revalidating both the generator identity and current chunk states, not from assuming that a previous shutdown completed deletion. Corrupt, expired or mismatched cache entries are disposable.

Existing DHS SQLite rows remain readable; Turbo synthetic/mixed results are not inserted into that authoritative database. Refreshes retain historical rows if any source is incomplete or a rebuild fails. Only a complete real snapshot can atomically replace an existing row; no destructive delete is used to force a Turbo rebuild. No database migration or clearing is required for protocol 17. DH 3.4 accepts the existing V1/XZ payload, but deliberately changes legacy FEATURES/LIGHT/FULL steps to SURFACE internally to rebuild newer models. The official-codec test documents and checks that behavior without falsely labeling V1 data as V3.

## Build and verification

Use Java 25 and the supplied Gradle wrapper:

```sh
base64 -d gradle/wrapper/gradle-wrapper.jar.b64 > gradle/wrapper/gradle-wrapper.jar
bash gradlew --no-daemon buildJar_26_3 test testTurboCore buildSmokePlugin
bash testbed/protocol.sh
```

The candidate is under `build/libs/26.3/`. The smoke probe under `build/smoke/` is exclusively for the disposable test server and is not bundled with the plugin.

[The CI workflow](.github/workflows/port-build.yml) includes:

- JUnit, merge/bounds/queue tests, measured-load admission and persistent-cache race/size/TTL/corruption tests.
- Original DH 3.4.0 JAR codecs: messages in both directions and all 4096 columns through its actual V1/XZ reader.
- Folia terrain/real-replacement probes in three dimensions; focal native-tree and structure regressions.
- Measured server tick overload, cached delivery, cold rejection and recovery.
- Historical SQLite fixture retention through a mixed refresh, then replacement by fully real chunks.
- Persistent cache reuse across actual server processes, followed by invalidation, changed settings and a same-pack content change.
- A real unmodified Fabric/DH client under Xvfb/Mesa, correlating network responses with the same distant sections in the client's SQLite database in Overworld, Nether and End. Captures and logs are retained; a populated database alone does not establish visual fidelity of every model. The live probe also deliberately completes one previously served distant chunk in the disposable world and correlates a server push with a changed client database row containing the real marker, without teleporting the player to that section. The disposable probe negotiates temporary generation/sync isolation and drains ordinary requests while preserving real-time updates, so an unrelated normal response cannot satisfy the marker assertion; the normal configuration is restored before dimension checks.

See [the testbed instructions](testbed/README.md), [protocol evidence](testbed/PROTOCOL-3.4.md) and [the historical validation record](docs/validation-history-0.1.md). Local/CI throughput numbers describe their specific fixtures and hardware; they are not a controlled production speedup claim.

## Installation

RC.3 fixes two false-negative client-suite diagnostics and reports unexpected LOD refresh failures at SEVERE instead of hiding them behind debug. See [the RC.3 production gate](docs/production-gate-rc3.md) before deployment. RC.2 validation evidence is historical; the RC.3 artifact must pass its own CI.

Use one DHSupport implementation at a time. Replace the previous plugin JAR while the server is stopped, retaining the existing `plugins/DHSupport` directory, configuration and database. Start with the existing conservative defaults and explicitly enable the worlds/features required. The code keeps compatibility guards for unsupported worlds; a successful Folia probe does not certify an untested server fork or every third-party world-generation plugin.

### v0.2.6 protected-terrain and adaptive admission

Protected states are never guessed or upgraded. Partial/absent chunks still produce temporary visual predictions; completed chunks retain priority, as do existing SQLite LOD rows. Expected refusals have a bounded 30-second negative cache and no stack traces. A world unload or chunk change/full-load invalidates the cache. Status counters and at most one nonempty minute summary replace per-request warnings. Unexpected failures still retain their diagnostic stack traces.

Worker admission starts at four (clamped to the configured ceiling), grows one slot after three healthy samples, halves under persistent pressure, pauses at the critical MSPT/scheduler threshold, and recovers gradually. The default ceiling is 16, configurable up to 32, with a minimum-priority Java worker pool. Existing configuration keys `turbo_workers` and `turbo_pending` remain compatible; `turbo_initial_workers` defaults to four. The previous deployed RC.5 binary's local source was not available in the repository; this restores the documented behavior using the reviewed branch rather than claiming a byte-identical port.
