# Oscuma Distant Horizons Turbo

Server-side Distant Horizons support for **Minecraft 26.3** and **Java 25**. Version **v0.2.10** fixes repeated coarse requests around protected terrain and restores persistent prediction support for large structure packs. It retains the asynchronous pipeline, grouped SQLite operations and progressive warmup introduced in v0.2.9. Generated LODs remain in the configured **`data.sqlite`**.

The plugin keeps the Bukkit name **DHSupport**, existing world/server keys and the original `lods` table. It targets **DH 3.4.0 / protocol 17** with the unmodified DH client. LOD data is transmitted without deliberately transmitting the world seed. The fork combines DHS's GPL server integration with the attributed MIT detached-generation code from Pocky-l/dhturbo; see `LICENSE`, `licenses/`, and [the upstream DHS documentation](docs/upstream-dhs-readme.md).

The target runtime is **Folia 26.3** with **DH 3.4.0 / protocol 17**. The v0.2.10 incident and correction are recorded in [diagnostico-0.2.10.md](docs/diagnostico-0.2.10.md), with final-artifact gates in [validacion-0.2.10.md](docs/validacion-0.2.10.md). The earlier v0.2.9 throughput measurements remain in [performance-0.2.9.md](docs/performance-0.2.9.md); they are not new v0.2.10 measurements. Server sections/s and the DH client's estimated chunks/s counter are different measurements.

## Fixes in v0.2.10

- **Split protected coarse requests:** details 7/8 containing completed, outdated or unknown chunks now request child sections. The client can advance through healthy children instead of repeatedly requesting the same rejected parent. Detail-6 leaves retain their existing protections and never load or upgrade unsupported chunks.
- **Bounded fingerprints for large packs:** source bytes are hashed through a small buffer with separate finite limits for total work and retained NBT. Uncached structure templates are loaded temporarily, one at a time, without filling Minecraft's structure repository. Effective resources and in-memory overrides remain part of the identity.
- **Preserve existing SQLite results:** exact compatibility identities recognize both delivered v0.2.8 and v0.2.9 JARs when their world, generation resources and source categories match. No database reset is needed.
- **Visible persistence state:** `/dhs status` now identifies prediction persistence as pending, active, configured off or unavailable for each world, including the failure reason. Zero SQL errors alone no longer hides a fingerprint failure.

## What changed in v0.2.9

- **Asynchronous pipeline:** generation workers run sampling/encoding, then become available while source checks, region snapshots, admission or SQLite are pending. Generation permits are released before the final provenance check and durable COMMIT. The total number of pipelines remains bounded.
- **Foreground priority:** live requests pass queued background work. A live request joining an anticipated section promotes the shared work. World unload, invalidation and shutdown cancel obsolete admission waiters.
- **Batched SQLite:** contiguous compatible reads share a SELECT; prediction writes commit in groups of up to 32 rows / 4 MiB (a single larger payload is isolated). Invalidation and operation ordering remain barriers. Fully real writes retain their individual rollback checks. Durability is still WAL plus `synchronous=FULL`.
- **Less CPU and allocation:** packed-column encoding, immutable material metadata and cached pure biome zoom offsets preserve decoded output. Mixed sections omit predicted column assembly where real snapshots exist. Lossless XZ preset 1 reduces compression work at the cost of larger payloads than preset 3.
- **Anticipation and progressive warmup:** movement samples prepare a bounded corridor ahead of DH players. `/dhs turbo pregen` prepares detail 8, then 7, then 6, with coarse phases completed before finer work starts. Both use spare capacity, store results in SQLite and avoid playable chunk generation.
- **Upgrade reuse:** an explicit compatibility fingerprint recognizes the exact delivered v0.2.8 JAR while checking the same world, generator, resources, options and source categories. The canonical identity also ignores source-less, exactly empty template fallbacks created temporarily by Minecraft. Two exact legacy identities cover the observed vanilla 26.3 missing-template fallback without relaxing resource or provenance checks. New writes keep the current code identity. Arbitrary older builds are not trusted.
- **Diagnostics:** `/dhs status` shows server sections/s, pending/background work, detail counts, mean stage times and grouped SQLite operations. Configured borders can be checked without a tick handoff; live vanilla borders continue to use their owning scheduler.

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

Turbo remains opt-in, either globally or per world. This example enables it only for the listed worlds. Merge these entries into the existing YAML without duplicating `worlds`:

```yaml
database_path: "{datadir}/data.sqlite"
generate_new_chunks: false

turbo_enabled: false
turbo_coarse_lods: true
turbo_workers: 16
turbo_initial_workers: 8
turbo_pending: 128
turbo_compression_preset: 1
turbo_snapshot_concurrency: 4
turbo_persist_lods: true

turbo_load_guard: true
turbo_cpu_limit_percent: 90
turbo_mspt_reduce: 40
turbo_mspt_pause: 50

turbo_vegetation: approximate
turbo_structures: false

turbo_prefetch_enabled: true
turbo_prefetch_lookahead_seconds: 12
turbo_prefetch_max_chunks: 64
turbo_prefetch_interval_ticks: 20

worlds:
  world:
    turbo_enabled: true
  world_nether:
    turbo_enabled: true
  world_the_end:
    turbo_enabled: true
```

Use the actual world names and retain existing render distances, request limits and identifiers. The worker ceiling is clamped to 1–32. Configure `turbo_snapshot_concurrency` at the YAML root; its value is clamped to 1–16 and limits concurrent snapshot reads **per admitted section**, so several admitted sections may have reads in progress at once. `turbo_persist_lods` defaults to `true` and may be overridden per world. Setting it to `false` disables prediction persistence for that world; fully real leaves still use the original SQLite storage.

The old `turbo_disk_cache*` options no longer control the production persistence path. Existing `.tdc` files under `turbo-cache` are not imported into SQLite or used as its backing store. They need not be deleted to upgrade. Previously generated work that existed only in v0.2.7's RAM cache has no durable record to recover; it will be generated and saved when requested again.

`/dhs reload` refreshes workers, captured settings and contexts and retires old requests. Resource/datapack reload also refreshes contexts. A JAR replacement uses a clean server stop/start. Existing level/server identifiers are preserved; changing identifiers has its own client reconnection workflow and is unnecessary for this upgrade.

### Load protection

The monitor runs every ten global ticks. It reads Folia's five-second average tick duration on the global scheduler and on a rotating sample of up to eight player entity schedulers. The largest recent measurement is used; player measurements expire after three seconds. This is a bounded sample, not a simultaneous measurement of all regions.

Defaults reduce generation concurrency at **40 MSPT** and pause new generation at **50 MSPT**. CPU at 90% or scheduler delay at 150 ms also reduces concurrency; delay at 300 ms pauses it. Three healthy samples restore one worker at a time. A monitor heartbeat older than three seconds fails closed. CPU threshold `0` disables only that signal.

Already admitted generation may finish. Accepted queued work waits without occupying a CPU worker until capacity returns, or is cancelled on shutdown/invalidation. RAM hits and validated SQLite payloads avoid new terrain generation. `/dhs status` reports measured pressure, admission limits, protected-terrain counters and a **Turbo SQLite** line showing reused reads, saves and errors since startup. The reused-read counter covers `turbo_lods`; ordinary historical/fully real `lods` reads are separate.

## Persistent data and invalidation

| Storage | Contents and lifetime |
| --- | --- |
| `data.sqlite` → `lods` | Original DHS rows and newly built fully real detail-6 sections. Existing layout and historical data are retained. |
| `data.sqlite` → `turbo_lods` | Synthetic/mixed detail-6 and prediction-only detail-7/8 payloads, keyed by world, detail and coordinates, with generation identity, source mask, version and timestamp. No age-based expiry. |
| RAM cache | Up to 256 sections, 32 MiB and five minutes. Deduplicates repeated work; eviction does not erase SQLite output. |

`database_path` remains authoritative, including a custom path. The additional table is created automatically; no database reset or manual schema conversion is needed. Storage grows with the valid LODs generated. There is no automatic TTL that discards persisted predictions merely because time passed or the process restarted.

Reuse verifies the generation fingerprint and current chunk source categories. The v0.2.8 compatibility identities reconstruct the exact known plugin-code digest and the two observed states of its empty vanilla template fallback; different resources, server code, world identifiers, seeds, options or source masks still prevent reuse. The fingerprint covers registries/tags, ordered generation resources, source-backed and nonempty in-memory templates, settings/salts, seed, dimension, materials and plugin/server code. It is memoized until context reload. A generation change or source mismatch prevents reuse; normal terrain changes invalidate the affected leaf and its coarse ancestors. In-flight revision checks prevent stale output from being published; ordered durable deletion retires writes that race an invalidation at COMMIT. Real historical rows always take precedence.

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

### Executed evidence and remaining validation

See [the v0.2.9 validation and measurements](docs/performance-0.2.9.md) for exact artifacts, test counts, representative timings and reproduction commands. Standalone tests cover grouped transaction visibility and rollback with real SQLite, pipeline priority/cancellation, exact biome selection, packed encoding, borders and the lazy progressive/directional planner. Disposable Folia tests cover synthetic/mixed/fully real terrain, invalidation, larger sections, a restart across the exact v0.2.8-to-v0.2.9 upgrade and manual background warmup. The official DH 3.4 client codec verifies the emitted payload format.

[The CI workflow](.github/workflows/port-build.yml), [testbed instructions](testbed/README.md), [protocol evidence](testbed/PROTOCOL-3.4.md), [RC.3 gate](docs/production-gate-rc3.md) and [older validation record](docs/validation-history-0.1.md) describe earlier campaigns. Those historical graphical client and Canvas runs are not v0.2.9 production benchmarks. The local server benchmark does not measure transport, client conversion, client CPU scheduling or final rendering.

## Preparing an area or flight path

Automatic movement anticipation is enabled when Turbo is available in a world. Locations are sampled on each player's Folia entity scheduler; movement deltas also cover vehicle plugins using repeated teleports. Long jumps are ignored. At most two background requests run while players are online; an empty server may use the current adaptive capacity. Foreground pending work stops new background admissions.

```text
/dhs turbo pregen world 0 0 1024 progressive
/dhs turbo status
/dhs turbo stop
/dhs turbo resume
```

The center is in **blocks** and the radius is in **chunks** (1–1024). The plan covers a square, visits nearby sections first at each level and stores at most a bounded set of active work rather than allocating the whole area. `progressive` means details 8 → 7 → 6; a final `6`, `7` or `8` selects one level. Detail 8 samples a 256×256 footprint; detail 6 covers 64×64. Coarse output is delivered only in response to a matching client request; prewarming does not send unsolicited parent data or force the client to render it.

`stop` prevents new automatic and manual work; accepted work may finish and commit. `resume` restores movement anticipation. A stopped/reloaded manual job is restarted by repeating `pregen`; its already committed LODs remain reusable. The plan cursor itself is not persisted. Use this Turbo-specific command for detached LOD warmup; the historical `/dhs pregen` has its original behavior.

## Installation

Follow [the v0.2.10 installation guide](docs/instalacion-0.2.md). Keep one DHSupport implementation, replace its JAR during a clean server stop, retain the configuration and complete `plugins/DHSupport` data, then start and check `/dhs status`.

The upgrade creates `turbo_lods` if it is absent and retains the table already used by v0.2.8, without clearing the original database. A rollback to a DHS implementation without Turbo persistence can keep the database and original `lods` rows; that implementation will ignore `turbo_lods`. Preserve the same world/server identifiers throughout.
