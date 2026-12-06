# Historical 0.1 development record

This is the previous README preserved for traceability. Its pending-work statements describe the earlier prototype; see the current README for 0.2.

# Oscuma Distant Horizons Turbo — 0.1.0-dev

Experimental source port for Minecraft **26.3** (Paper/Folia), based on Distant Horizons Support 0.15.0-SNAPSHOT (Jim C K Flaten) and Turbo for Distant Horizons 1.6.1 (Pocky). Not a production release. Client DH remains unmodified; no additional client mod and no seed-sharing protocol are introduced.

## What is implemented in source

- Real Turbo SurfaceSampler, SurfaceTile, CaveStripper and VanillaSurface are included from the supplied 26.3 source. Removed the mod-specific entry point and noise binding; no Fabric/NeoForge dependency. The initial engine samples noise and surface rules without real chunk generation, plants or structure replay.
- DHSupport.generateLod routes opted-in worlds to TurboSectionService **before** the original load/generate-chunk path. 16 chunk statuses per 64x64 tile are queried asynchronously: only GENERATED chunks get a no-generation load and an owner-region snapshot; NOT_GENERATED chunks get synthetic columns. PARTIAL/OUTDATED/error states reject the request instead of completing generation or overwriting data.
- A snapshot-only guard prevents the existing DHS reader from lazily loading absent chunks. Fully real tiles use the normal DHS builder; mixed tiles use HybridLodBuilder with real columns preferred and distinct LIGHT/SURFACE steps. XZ streams are finalized. The cache and in-flight requests are invalidated on relevant terrain events and new chunk loads; absent states are rechecked before delivery.
- The first prototype caches new tiles in memory (256 entries / 32 MiB / five minutes); it does **not** add synthetic records to the original SQLite database. Existing DHS records remain readable. Recently served tiles are tracked for up to one hour (16,384 keys), even after cache eviction. Refreshes are bounded to 16 in flight and pushes run on player entity schedulers, with a stale-value guard. Persistent synthetic cache remains pending. Client-side merging and live pushes still require in-game testing. Previously cached dummy rows can mask new generation; benchmark in a separate database.
- Two workers and 16 pending sections by default, deduplication, bounded work and cache, shutdown on disable. An adaptive guard samples CPU and global/player-region scheduler delay; it is not an actual regional MSPT measurement. Rejected/backpressured requests use the existing DHS error handling. No new chunk fallback on enabled worlds.

## Build from source

Requires JDK 25, network access to Gradle, Paper and Maven repositories, and a compatible 26.3 development bundle. Gradle 9.7.1, Paperweight userdev 2.0.0-beta.24, Paper bundle 26.3.build.258-stable (override via `-PpaperBundle=...` if necessary). Compile/runtime ABI on the target Folia 26.3-1045-8f1bc5c build must still be tested.

Windows PowerShell:

```powershell
if (!(Test-Path gradle/wrapper/gradle-wrapper.jar)) { [IO.File]::WriteAllBytes((Join-Path (Get-Location) 'gradle/wrapper/gradle-wrapper.jar'), [Convert]::FromBase64String((Get-Content gradle/wrapper/gradle-wrapper.jar.b64 -Raw))) }
.\gradlew.bat --no-daemon buildJar_26_3 testTurboCore
```

Linux/macOS:

```sh
if [ ! -f gradle/wrapper/gradle-wrapper.jar ]; then base64 -d gradle/wrapper/gradle-wrapper.jar.b64 > gradle/wrapper/gradle-wrapper.jar; fi
bash gradlew --no-daemon buildJar_26_3 testTurboCore
```

Candidate artifact: `build/libs/26.3/Oscuma-Distant-Horizons-Turbo-0.1.0-dev.jar`. Do not install on production until staging verifies startup, DH clients, real chunk replacement and .mca stability.

## Enable only on a staging Overworld

Default `turbo_enabled: false`. Keep the existing plugin name `DHSupport` and level keys. Never load both original and fork simultaneously. Back up existing data/config; use a fresh staging database. Stop the test server before replacing its JAR, then restart; hot reload is not supported in this prototype.

```yaml
turbo_enabled: false
turbo_workers: 2
turbo_pending: 16
turbo_load_guard: true
turbo_cpu_limit_percent: 90
turbo_vegetation: approximate
generate_new_chunks: false
worlds:
  world:
    turbo_enabled: true
```

Merge the per-world setting into the existing `worlds.world` section; do not duplicate YAML keys. Only vanilla noise-based, sky-lit, non-ceiling Overworlds without a Bukkit custom chunk generator are registered. Other enabled worlds reject new requests. Nether, End, custom dimensions, real trees/structures and multiresolution scheduling remain pending.

## Verification on 2026-12-02

The standalone ABI/queue tests were run locally against the exact supplied DHS JAR, using its shaded XZ library; both passed. `bash scripts/test-core.sh /path/to/DistantHorizonsSupport-0.15.0-SNAPSHOT.jar` repeats these tests with Java 21+. They use fixtures, not actual NMS noise. GitHub Actions build [47012051019](https://github.com/OscumoG/Oscuma-Distant-Horizons-Turbo/actions/runs/47012051019) succeeded for commit `75344e65785dc987d6fed5e069487fd010bb79ed`, including both standalone test suites. The compiled development JAR SHA-256 is `e579a482fc7ce9db408344240fcae9cfaa28759eeb67dbe22ba9164163f73476`. The five upstream Fabric access wideners for material rules have been replaced by cached, version-specific method handles. Runtime linkage and actual terrain sampling were subsequently tested on Folia as described below; client merging and production throughput remain unvalidated. No production files were changed.

## Upstream sources and licenses

- DHS: https://gitlab.com/distant-horizons-team/distant-horizons-server-plugin — supplied 0.15.0-SNAPSHOT, GPL v3 or later in source notices; see `LICENSE` and `docs/upstream-dhs-readme.md`.
- Turbo: https://github.com/Pocky-l/dhturbo/tree/26.3 — supplied version 1.6.1, MIT, see `licenses/Turbo-MIT.txt`. The included subset is modified as described above; no proprietary Minecraft server code is redistributed.
- Input archive SHA-256: Turbo `f8efd5d42efddad6edb187f4da0f87d5d5c0f46d381a19e2aca2c7989fa9b922`, DHSupport `c9f69b2e312bd340bdd99a862cad91bffd98c20f5fbe7ced7b04b0a7aa6897d4`. ZIPs contain no Git metadata, so exact upstream commit IDs are not inferred.

## Actual Folia smoke test (CI)

A separate test-only plugin and runner now verify two far-away detail-6 sections on a disposable Folia 26.3 server. The probe validates the actual encoded XZ packets, checks all 32 chunk generation states before/after sampling and verifies that the target region files remain absent. It subsequently generates one section intentionally and checks real-data replacement with a marker block; the untouched section is checked again after shutdown. The probe is not included in the release JAR. Timings are diagnostic, not an end-to-end DH client benchmark. Client protocol integration still needs a real DH client. See the `folia-smoke` job for the result.

## Runtime validation — 2026-12-02/03

- [Run 47031819788](https://github.com/OscumoG/Oscuma-Distant-Horizons-Turbo/actions/runs/47031819788) booted Folia **26.3-30-4e39ccd** and loaded DHS, but the first surface-rule request failed on Paper's `OptionallyFlatBedrockCondition` because a virtual column has no live Level. Commit `c659e5b6a4f72627a04f590a999dadfe74be0223` fixes this by capturing the flat-bedrock configuration during registration and evaluating the detached condition with the same positional randomness. No live Level is passed to the sampling worker.
- [Run 47032141530](https://github.com/OscumoG/Oscuma-Distant-Horizons-Turbo/actions/runs/47032141530) validated two actual synthetic tiles (8,192 columns): 334.67 ms first tile, 201.48 ms second tile, 2.74 ms cached request, 6,166 encoded bytes combined. All 32 target chunks remained NOT_GENERATED, no new chunk events or region files appeared, and no synthetic SQLite rows were written. The real-terrain phase found an off-by-one top-air run in the original DHS builders.
- Commit `13d99c0f870a91b674f995f6cb4b0fb915a76f67` corrects the vertical bounds in FullBuilder and FastOverworldBuilder, including inconsistent heightmaps. [Run 47032230250](https://github.com/OscumoG/Oscuma-Distant-Horizons-Turbo/actions/runs/47032230250) compiled successfully and passed all three standalone suites. Development JAR SHA-256: `ba3bc3b103a2cc8048f1f60e34b0cf56fe366c2a5fa994811895cbbbe73548be`. The same run's Folia smoke job also PASSED on Folia 26.3-30-4e39ccd: first synthetic tile 469.46 ms, second 227.38 ms, cached 1.85 ms, 8,192 valid columns and all 32 chunks unchanged. Deliberate sequential generation of 16 real chunks then took 6,202.36 ms, and their real LOD took 3,506.12 ms. The marker block was recovered in the LIGHT LOD, proving real data replaced the synthetic cache. The server stopped cleanly and the untouched region file was still absent after shutdown. The sequential baseline is not an equivalent-concurrency speed benchmark.
- The server probe calls the actual DHS LOD service and validates the encoded packets; it is not a real DH client connection. These measurements are single-run diagnostics, not a benchmark against the original plugin under equal concurrency. The server build used in CI is not the exact OscumaCraft build; no production files were changed.

## Pressure control and concurrent integration test

The default guard samples every 10 global ticks. A bounded round-robin set of up to eight player entity-scheduler probes estimates region scheduling delay without reading live chunk or entity state on worker threads. CPU at/above 90% or observed scheduler delay >=150 ms halves the new-work limit; >=300 ms pauses new work. Three healthy samples restore one worker at a time. A missing heartbeat for >3 s fails closed for new work. Cache hits and in-flight jobs are not cancelled. The CPU threshold is configurable (0 disables CPU-only throttling), or the guard can be disabled entirely. Throttling and stale/cancelled requests now return the existing DHS RATE_LIMITED protocol type instead of printing errors or permanently rejecting the request. Actual client retry behavior still needs a real DH client test. Scheduler delay is a pressure proxy, not measured MSPT for every region.

The CI probe additionally requests eight cold sections, two at a time, decodes all 32,768 columns and verifies all 128 chunks remain absent without region files or SQLite rows. It then intentionally generates the first two sections using parallel chunk requests and constructs real LODs, for a paired coordinate comparison. This measures the fork's real generation plus conversion, not an independent unmodified DHS benchmark. Pressure control is disabled during the controlled benchmark and tested separately with deterministic input.

### Verified concurrent run

[GitHub Actions run 47032859661](https://github.com/OscumoG/Oscuma-Distant-Horizons-Turbo/actions/runs/47032859661), commit `f26849fd3da5c25d4d5d40b0114a3de0fe47a661`, Folia 26.3-30-4e39ccd: compile, all four standalone suites, and server-side smoke PASSED. First synthetic tile 307.79 ms; second 86.56 ms; warm cache 0.59 ms. Eight additional cold tiles, two requests in flight, took 353.63 ms of measured request-batch time (22.62 tiles/s, 88.34 ms p50, 98.44 ms p95). All 32,768 columns decoded successfully; all 128 chunks remained NOT_GENERATED, no target region files or synthetic DB rows. Combined encoded size: 28,716 bytes. Deliberately generating the first two of those eight tiles in parallel took 2,852.29 ms; real LOD conversion took 2,839.00 ms; total 5,691.29 ms. This is a diagnostic comparison of unequal sample counts and different output detail, not a controlled benchmark against unmodified DHS. The original real-marker replacement test and the clean-shutdown disk check also passed. Guard state transitions passed deterministic tests; the real server benchmark intentionally disables the guard, so the live pressure monitor and client retry behavior still need runtime validation. No real DH client, exact production server build, or OscumaCraft data was used.

Development JAR SHA-256: `835f59d86a3bca428434d032fb1d724b1d67d1605aaff910294149e3ff627034`. The JAR was recovered from artifact 15684890500 and its archive and contents were checked.

## Vegetation port (experimental)

Upstream Turbo 26.3 `RealTrees`, `VirtualLevel`, `FakeTrees`, `BiomeLook`, `ConventionTags`, and `GroundCover` were ported from Pocky-l/dhturbo under MIT. Default `turbo_vegetation: approximate` draws deterministic biome-specific crowns, trunks, grass and flowers using Turbo's hash-based generator on dry suitable soil. `replay` additionally attempts vanilla vegetation feature placement on an isolated, bounded virtual level using the same decoration/feature seeds; if any feature fails the entire tile falls back to approximate vegetation. No actual world/server/chunk/entity access is permitted by the virtual level. Virtual writes are bounded in area, height, count and interruption-aware. The replay mode is experimental; Folia-specific feature hooks may still prevent it. Vegetation is visual only, not an exact prediction, and remains marked SURFACE. Real snapshot columns always take precedence. `off` restores the surface-only generator. Restart required after changing mode. Structures and other dimensions remain pending.

Source blob IDs: RealTrees.java ab51773e18b1b1911e6e98618601c0fb0e916159; VirtualLevel.java b682218e579372df2ba8849983b40ff2ce802969; FakeTrees.java 03a23e14b5f4cff026844e55e169baa829cc79eb; BiomeLook.java f5616a57e8e11da39527885392e6d716bfa6a7cf; ConventionTags.java 85f132b91e3be48869f841d66ae21a9699316742; GroundCover.java 183f15ba6c3be21fea4a69dec8124e05d4eb864d. Runtime proof and throughput are recorded by the CI smoke job; no real DH client test yet.

### Vegetation validation

[Run 47034096801](https://github.com/OscumoG/Oscuma-Distant-Horizons-Turbo/actions/runs/47034096801), commit `88313f63a0da6aa2535e9f182dac43503595af7e`: full compile, four standalone suites, two independent Folia 26.3-30 integration runs, both successful. Approximate mode: eight concurrent-test sections at two requests in flight, 434.22 ms total, 18.42 sections/s, p50 88.39 ms, p95 152.23 ms; 22 tree and 30 plant mapping entries across those sections. Ten approximate tiles generated. Replay mode: 636.19 ms, 12.57 sections/s; **all ten attempted tiles fell back to approximate mode (zero successful replay tiles)**. Thus native vegetation replay is NOT validated; leave the default approximate mode enabled until individual failed feature calls can be diagnosed and adapted. Both modes preserved all 160 tested ungenerated chunk states before deliberate real generation, the existing terrain replacement test passed, and the untouched region remained absent after shutdown. Measurements are diagnostics on different CI runs, not controlled fidelity or performance comparisons. The pressure guard was disabled during these tests. No real client connection, exact production build, structures or production deployment yet.

Compiled vegetation JAR SHA-256: `b4a87bb79e69bad46b77dc11f36e9a18e5b8ea9448915207ddd9fc2ea8a58912`. Archive and expected class contents verified; smoke probe excluded from distribution. Artifact ID 15685147969. Earlier compilation failures were resolved by implementing Paper/CraftBukkit's virtual chunk/block/fluid/world hooks without exposing a real level or chunk.

## Experimental native structure port

Upstream Turbo 26.3 RealStructures (15bd12f750282394b17f03b6d85fed92db1fd5da), SampledHeightGenerator (4e18ad34ca85577fde00cd83b1f151a0fe055e1e), ProfileTerrain (b1a4b0b8faa9793f507176d37816dc9a6a012796) are ported with MIT attribution. The first implementation is limited to normal height-field worlds and random-spread vanilla structure sets. It uses the world's registry, seed and template manager captured on registration; never exposes a live level, chunk source or entities to piece replay. Structure generation is opt-in (`turbo_structures: false` by default), respects the world's generate-structures flag, and uses bounded caches and a maximum 256-block footprint. Unsupported virtual piece calls cause that structure to be skipped rather than generating actual chunks. Terrain adaptation uses detached beardifier density, and only synthetic columns receive structures. No promise of exact placement with Paper-specific salt overrides or custom datapacks. The smoke test now demands native tree columns and actual structure overlay columns; inspect the workflow results rather than treating a compile as runtime validation.

### Paper/Folia compatibility details

The stricter replay test in run [47038252471](https://github.com/OscumoG/Oscuma-Distant-Horizons-Turbo/actions/runs/47038252471) failed: all ten tiles still fell back. Its stack trace pinpointed Paper's patched PlacementContext constructor, which calls WorldGenLevel.getLevel() solely to pass the nullable Level to WorldGenerationContext. Commit 82692cb8d716ddc847b0a4e413b4e89faf84268d returns null only for that caller and still denies all other live-level access. Late NoEntities exceptions are tolerated only after virtual writes, and native tree/plant output is counted independently from approximate vegetation. The structure port initially failed to compile because NoiseBasedChunkGenerator is final and createForNormal requires SpigotWorldConfig. It now uses composition, the native generator for its pure height/column queries, and an isolated structure placement state constructed with the captured Spigot salt configuration. Structure replay remains optional and may skip unsupported pieces. Run [47038632761](https://github.com/OscumoG/Oscuma-Distant-Horizons-Turbo/actions/runs/47038632761) compiled successfully and passed all four standalone test suites; consult its separate Folia integration job for native replay and structure-overlay validation. No real DH client or production deployment has been performed.

### Native replay milestone and follow-up

[Run 47038632761](https://github.com/OscumoG/Oscuma-Distant-Horizons-Turbo/actions/runs/47038632761) passed on Folia 26.3-30. With replay+structures, 9/10 initial tiles replayed natively, 1 fell back; 9,612 native tree columns and 2,695 native plant columns were counted. Eight concurrent tiles ran at 4.58 tiles/s with both experimental features enabled. The structure scan found 87 visible overlay columns, 1 tile and 3 failures; all checked ungenerated chunks remained absent before deliberately creating the real test chunks, real-data replacement and clean shutdown passed. Logs identified a fallen-tree postprocessing chunk hook, a WrongMethodTypeException in the village Beardifier constructor, and CappedProcessor requiring a live Level in warm ocean ruins. The follow-up fixes the typed constructor invocation, permits only audited vanilla postprocessing callers to use a bounded, disposable ProtoChunk (never registered, persisted or used as terrain), and adds tests requiring actual village overlays, adapted terrain and deterministic repeat LOD assembly. Ocean ruins remain unsupported where the processor requires a real Level; no world access is granted. New runtime results remain subject to the stricter CI tests.

The detached template processor adapter addresses the warm-ocean-ruin failure without accessing a real world: for each detached TemplateStructurePiece, it temporarily replaces the capped processors with seed-only equivalents and disables template entity placement, restoring the settings immediately afterwards. The adapter preserves the deterministic positional random sequence, replacement budget and delegated block processing; no shared registry/template processor instances are changed or registered. Unsupported delegates still fail closed. The new CI probe requires a visible warm ocean ruin in addition to a terrain-adapting village, and deterministic repeated LOD assembly. Actual results pending CI.

### Results of the scratch-chunk / terrain-adaptation revision

[Run 47039494041](https://github.com/OscumoG/Oscuma-Distant-Horizons-Turbo/actions/runs/47039494041) compiled and passed all standalone suites. Vegetation replay now succeeded on **10/10** sampled tiles, with zero fallbacks, 9,891 native tree columns and 3,430 native plant columns. The stricter village integration test failed after successful terrain-adaptation linkage: both plains and savanna villages were rejected because a jigsaw template's late entity phase could run in a chunk where that piece wrote no blocks. A subsequent fix distinguishes exactly the confirmed StructureTemplate.createEntityIgnoreException caller as a post-block visual-only entity phase, without returning a Level or allowing entity creation. All other early/unknown world accesses remain rejected. The already validated ruined-portal overlay was still present (87 columns); ocean ruins require the capped-processor adapter. The combined village/ruin revision needs a new successful integration run before it is considered validated.
