# Oscuma Distant Horizons Turbo

Server-side Distant Horizons support for **Minecraft 26.3** and **Java 25**. Version **v0.2.8** retains generated LODs in the configured **`data.sqlite`**, overlaps existing-chunk snapshot reads with a bounded concurrency limit, and lets admitted requests wait for generation capacity instead of repeatedly rejecting them while the adaptive limit is occupied.

The plugin keeps the Bukkit name **DHSupport**, existing world/server keys and the original `lods` table. It targets **DH 3.4.0 / protocol 17** with the unmodified DH client. LOD data is transmitted without deliberately transmitting the world seed. The fork combines DHS's GPL server integration with the attributed MIT detached-generation code from Pocky-l/dhturbo; see `LICENSE`, `licenses/`, and [the upstream DHS documentation](docs/upstream-dhs-readme.md).

For v0.2.8, local tests covered the compiled plugin and an actual **Folia 26.3** server reopened in a second JVM. The graphical DH client suite and production throughput have **not** been measured for this release. Prior client/Canvas evidence remains historical; the exact target-runtime distinctions are recorded in [compatibility-target.md](docs/compatibility-target.md).

## What changed in v0.2.8

- **Durable SQLite storage:** fully real detail-6 sections use the original `lods` table. Synthetic and mixed sections, including details 7/8, use `turbo_lods` in the same database file. Valid stored output survives RAM eviction and process restarts.
- **Bounded overlapping snapshots:** `turbo_snapshot_concurrency: 4` starts up to four existing-chunk reads per admitted section, replacing the previous sequence of sixteen separate waits. Snapshots are still captured on their owning regions with chunk generation disabled.
- **Waiting admission:** work accepted by the bounded queue waits interruptibly for an adaptive generation permit. Queue exhaustion, shutdown and invalidation retain controlled failure paths; overload and stale telemetry cannot be bypassed by a timeout.
- **Reuse before generation:** a valid SQLite prediction returns its encoded payload without snapshots, noise sampling, recompression or a generation permit, after checking identity and current source categories.
- **Preserved v0.2.7 behavior:** native Linux worker priority, protected/outdated-terrain handling, border rejection and client border-unit handling are retained.

These changes remove confirmed sources of repeated work and serialized waits. They are not a claim of a particular chunks/s rate or a 25–50× production speedup.

## Terrain and client behavior

| Input | Result |
| --- | --- |
| Existing complete chunks | Load with generation disabled, take snapshots on owning regions, build with the configured DHS builder and save a fully real leaf in `lods`. |
| Mixed section | Real snapshot columns take precedence. Remaining columns use detached prediction; the complete encoded section and source provenance are stored in `turbo_lods` when prediction persistence is available. |
| Entirely absent section | Sample noise, material rules and optional virtual features without creating playable Minecraft chunks. Save the visual result in `turbo_lods`. |
| Partial chunk | Predict its visual columns without loading, upgrading or completing the chunk. The visual LOD may be persisted, with source-state checks; this does not save or complete the Minecraft chunk. |
| Outdated/unknown chunk status | Return a controlled rejection. Refusals have a 30-second backoff bounded to 8192 sections and are invalidated by relevant changes/loads or world unload. Never upgrade, load or predict unknown/outdated saved terrain. |
| Real terrain appears later | Invalidate predicted leaf data and coarse ancestors, recheck source categories, and rebuild. A synthetic or mixed result cannot overwrite an authoritative historical `lods` row. |
| Client requests detail 7 or 8 | Sample a prediction-only 128×128 or 256×256 footprint into 4096 columns. Persist it under a key that includes detail. Completed/outdated terrain, authoritative stored LODs, exact feature replay or borders require child sections; larger detail levels also split. |

Overworld uses a height-field approximation. Nether and End use full vertical density profiles, including Nether cavities, fluid and ceiling, and End islands with air beneath them. Vertical range, default block/fluid, biomes and skylight come from the registered generator/dimension. The vanilla End skylight flag does not change its full-profile selection.

Worlds with a native `NoiseBasedChunkGenerator` can use Turbo, including datapack dimensions. Custom dimension keys select a full vertical profile to preserve caves, separate layers and voids. Worlds with a custom Bukkit generator remain outside the predictor's scope. Synthetic columns use the **SURFACE** generation step; real columns use the existing DHS generation steps. The Turbo client configuration requests DH 3.4's SURFACE_ONLY generation plan, including after dimension changes.

### Vegetation and structures

`turbo_vegetation: approximate` is the default: deterministic biome-shaped trees and ground cover. `replay` executes vegetation features on a bounded virtual level with native decoration seeds; unsupported live-world access falls back to approximation. `off` omits vegetation.

`turbo_structures: true` enables detached structure-piece replay, including terrain adaptation. Existing regression fixtures cover villages, ocean ruins, Nether bastions/fortresses and End cities. Piece writes, footprints, caches and work are bounded. Unsupported calls skip the structure. These visual approximations do not promise block-for-block agreement with every custom datapack, server fork hook or later real generation.

## Configuration

Turbo remains opt-in per world. Merge these entries into the existing YAML without duplicating `worlds`:

```yaml
database_path: "{datadir}/data.sqlite"
generate_new_chunks: false

turbo_enabled: false
turbo_coarse_lods: true
turbo_workers: 16
turbo_initial_workers: 4
turbo_pending: 32
turbo_snapshot_concurrency: 4
turbo_persist_lods: true

turbo_load_guard: true
turbo_cpu_limit_percent: 90
turbo_mspt_reduce: 40
turbo_mspt_pause: 50

turbo_vegetation: approximate
turbo_structures: false

worlds:
  world:
    turbo_enabled: true
  world_nether:
    turbo_enabled: true
  world_the_end:
    turbo_enabled: true
```

Use the actual world names and retain existing render distances, request limits and identifiers. The worker ceiling is clamped to 1–32; snapshot concurrency is clamped to 1–16 **per admitted section**. `turbo_snapshot_concurrency` is global. `turbo_persist_lods` defaults to `true` and may be overridden per world. Setting it to `false` disables prediction persistence for that world; fully real leaves still use the original SQLite storage.

The old `turbo_disk_cache*` options no longer control the production persistence path. Existing `.tdc` files under `turbo-cache` are not imported into SQLite or used as its backing store. They need not be deleted to upgrade. Previously generated work that existed only in v0.2.7's RAM cache has no durable record to recover; it will be generated and saved when requested again.

`/dhs reload` refreshes workers, captured settings and contexts and retires old requests. Resource/datapack reload also refreshes contexts. A JAR replacement uses a clean server stop/start. Existing level/server identifiers are preserved; changing identifiers has its own client reconnection workflow and is unnecessary for this upgrade.

### Load protection

The monitor runs every ten global ticks. It reads Folia's five-second average tick duration on the global scheduler and on a rotating sample of up to eight player entity schedulers. The largest recent measurement is used; player measurements expire after three seconds. This is a bounded sample, not a simultaneous measurement of all regions.

Defaults reduce generation concurrency at **40 MSPT** and pause new generation at **50 MSPT**. CPU at 90% or scheduler delay at 150 ms also reduces concurrency; delay at 300 ms pauses it. Three healthy samples restore one worker at a time. A monitor heartbeat older than three seconds fails closed. CPU threshold `0` disables only that signal.

Already admitted generation may finish. Accepted queued work waits without spinning until capacity returns, or is cancelled on shutdown/interruption. RAM hits and validated SQLite payloads avoid new terrain generation. `/dhs status` reports measured pressure, admission limits, protected-terrain counters and a **Turbo SQLite** line showing reused reads, saves and errors since startup. The reused-read counter covers `turbo_lods`; ordinary historical/fully real `lods` reads are separate.

## Persistent data and invalidation

| Storage | Contents and lifetime |
| --- | --- |
| `data.sqlite` → `lods` | Original DHS rows and newly built fully real detail-6 sections. Existing layout and historical data are retained. |
| `data.sqlite` → `turbo_lods` | Synthetic/mixed detail-6 and prediction-only detail-7/8 payloads, keyed by world, detail and coordinates, with generation identity, source mask, version and timestamp. No age-based expiry. |
| RAM cache | Up to 256 sections, 32 MiB and five minutes. Deduplicates repeated work; eviction does not erase SQLite output. |

`database_path` remains authoritative, including a custom path. The additional table is created automatically; no database reset or manual schema conversion is needed. Storage grows with the valid LODs generated. There is no automatic TTL that discards persisted predictions merely because time passed or the process restarted.

Reuse verifies the generation fingerprint and current chunk source categories. The fingerprint covers registries/tags, ordered generation resources, effective templates, settings/salts, seed, dimension, materials and plugin/server code. It is memoized until context reload. A generation change or source mismatch prevents reuse; normal terrain changes invalidate the affected leaf and its coarse ancestors. In-flight revision checks stop stale builds from committing after invalidation. Real historical rows always take precedence.

If a prediction fingerprint cannot be obtained, the affected context logs a warning and falls back to RAM for predictions. Fully real terrain can still be persisted. Plugins that mutate generation registries or templates in memory without a resource-reload event must also trigger a Turbo context reload.

SQLite uses **WAL**, **`synchronous=FULL`** and a **5000 ms busy timeout**. Writes finish before newly generated persisted output is returned, and the database queue is drained during orderly shutdown. A reported database failure is not presented as a successful durable save. WAL/SHM sidecars may exist while the server is running; retain the complete database state in backups and never delete a live WAL file.

The V1/XZ wire payload is retained. Prior official-codec tests documented that DH 3.4 accepts it while internally rebuilding newer models; this release does not label V1 output as V3. Reopening stored output preserves its bytes, beacon data and timestamp.

## Build and verification

Use Java 25 and the Gradle wrapper:

```sh
base64 -d gradle/wrapper/gradle-wrapper.jar.b64 > gradle/wrapper/gradle-wrapper.jar
bash gradlew --no-daemon buildJar_26_3 test testTurboCore buildSmokePlugin
```

The plugin is produced under `build/libs/26.3/`. `build/smoke/OscumaTurboSmoke.jar` is a disposable-server probe and is not bundled in the production plugin.

When network dependency resolution is unavailable, `scripts/build-offline.py --help` describes full source compilation against an existing Folia 26.3 runtime, using checksum-pinned v0.2.7 only for its shaded third-party dependencies. Old plugin classes are neither compile input nor copied into the rebuilt JAR. `scripts/test-offline.py --help` runs standalone regressions against that compiled artifact. The helper-only bounded asynchronous mapping test can also run with `bash scripts/test-core.sh --async-batch` on a JDK.

### Evidence executed for v0.2.8

- **Nine standalone suites passed** against the compiled plugin, covering assembly/bounds, queue behavior, admission, bounded asynchronous batches, protected states, border units, legacy disk-cache behavior and SQLite persistence. The SQLite suite contains **111 assertions against actual SQLite**, including reopen, data provenance, invalidation, authoritative-row protection and ordered shutdown.
- **Two real Folia 26.3 JVMs** used the same disposable world and database in separate write/read phases. Five sections covered a synthetic leaf, coarse details 7 and 8, a mixed leaf and a fully real leaf.
- After restart, **four prediction-store hits plus one original-table hit** returned identical payloads, beacons and timestamps. The read phase performed **zero resampling and zero new writes** for those unchanged requests.
- Invalidating the mixed fixture forced a new durable build while preserving the historical real section.
- Purely synthetic fixtures still had **zero playable chunks generated by their LOD requests**. Real chunk generation in the fixture setup was deliberate test preparation, not Turbo generation.

See [`TurboSqlitePersistenceTest`](src/standaloneTest/java/oscuma/dhturbo/TurboSqlitePersistenceTest.java) and [`TurboSqliteSmoke`](src/smokeTest/java/oscuma/dhturbo/smoke/TurboSqliteSmoke.java) for the exact assertions.

### Historical test infrastructure and remaining validation

[The CI workflow](.github/workflows/port-build.yml), [testbed instructions](testbed/README.md), [protocol evidence](testbed/PROTOCOL-3.4.md), [RC.3 gate](docs/production-gate-rc3.md) and [older validation record](docs/validation-history-0.1.md) describe earlier campaigns: official DH codecs, an unmodified Fabric/DH client under Xvfb/Mesa, multiple dimensions, terrain replacement, feature replay and separately identified Canvas runtimes. Those prior results are **not newly executed v0.2.8 results**.

A graphical DH 3.4 client was unavailable for this release's local run, so visual rendering and client database updates have not been revalidated for v0.2.8. No controlled production throughput measurement or full OscumaCraft plugin-stack certification is claimed. The restart tests demonstrate durable reuse and avoidable recomputation; they do not establish a production speed multiplier.

## Installation

Follow [the v0.2.8 installation guide](docs/instalacion-0.2.md). Keep one DHSupport implementation, replace its JAR during a clean server stop, retain the configuration and complete `plugins/DHSupport` data, then start and check `/dhs status`.

The upgrade adds `turbo_lods` without clearing the original database. A rollback to a previous DHS implementation can keep the database and original `lods` rows; the older implementation will not use the new prediction table. Preserve the same world/server identifiers throughout.
