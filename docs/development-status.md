# Development status — v0.1.0-dev

## Implemented

- `src/main/java/oscuma/dhturbo/HybridLodBuilder.java`: standalone section assembly targeting the actual DHS 0.15.0-SNAPSHOT ABI, 64x64 columns, X-major ordering. Confirmed absent chunks use a synthetic tile, present chunks take precedence, unknown states fail closed. Layers are validated and converted from relative bottom-to-top runs to DHS top-to-bottom DataPoints. Separate LIGHT and SURFACE steps per column. The HybridLod override finalizes all XZ streams before returning bytes.
- `src/test/java/oscuma/dhturbo/HybridLodBuilderTest.java`: local Java 21 test against the supplied JAR. Passed merge, no unnecessary Turbo invocation for all-real tiles, negative section coordinates, vertical bounds, rejection of unknown/incomplete data, XZ round trip, and defensive generation-step copy.
- `integration/turbo-26.3/oscuma/dhturbo/TurboColumnSampler.java`: adapter based on the actual upstream ColumnBuilder.build overload and Layer record. Uses the preview path and copies its mutable column lists. It is **not yet compiled against NMS/Turbo** and is excluded from standalone tests.
- `scripts/test-core.sh`: repeatable local verification; the supplied DHS JAR is deliberately not committed.

Run:
```sh
bash scripts/test-core.sh /path/to/DistantHorizonsSupport-0.15.0-SNAPSHOT.jar
```

Observed output:
```text
PASS: real/synthetic merge, negative coordinates, vertical runs, unknown rejection, complete XZ stream, no redundant sampling.
```

The local test uses real DHS DataPoint, IdMapping, Lod and shaded XZ classes. Its terrain fixture is synthetic test data, not actual Minecraft noise generation. Full Lod.encode / client protocol round trip still requires the server dependencies (including Guava) and an actual DH client.

## Target and immediate integration tasks

- Minecraft/Folia 26.3 confirmed from server telemetry. Target Turbo branch 26.3; pin an immutable commit before vendoring or building.
- The container could not resolve GitHub or GitLab hostnames to clone upstream sources. The GitHub connector was used to inspect the upstream Turbo 26.3 source, but DHS's exact source revision corresponding to the supplied snapshot remains unidentified.
- Obtain DHS matching sources from [GitLab](https://gitlab.com/distant-horizons-team/distant-horizons-server-plugin) and verify against JAR bytecode and configuration. Do not silently replace it with the older 0.14 release.
- Turbo's 26.3 Config.java imports NeoForge ModConfigSpec. Replace the configuration/platform boundary with plain Java/Bukkit configuration before compiling the common surface engine. In the initial safe profile: use vanilla surface rules; disable tree replay, structure replay, exact chunk generation, seed sharing, and background refining. Audit the preview path itself for feature replay or mutable-world access before enabling it. Preserve upstream MIT notices and GPL notices when integrating DHS.
- Set up the matching 26.3 Paper/Folia development bundle and JDK. Compile against NMS mappings for the exact server version. Supply immutable per-world noise context and registry resolvers; don't read live mutable world state on workers.
- Wire HybridLodBuilder into DhSupport.generateLod before loadOrGenerateChunkAsync. Snapshot existing chunks using owner-region scheduling and no-generation loads. The ChunkReader contract is synchronous over already-acquired immutable snapshots, not a permission to load chunks from a worker. Check border and chunk state before publishing; a stale synthetic tile must never replace real data.
- Add bounded request queue, revisions, cache invalidation on exploration, worker shutdown, and opt-in config. Do not enable the new path by default before actual integration tests.
- Validate against real DH clients, especially SURFACE -> LIGHT updates, existing SQLite compatibility, material maps and XZ sections. Measure height accuracy, LOD throughput, MSPT and .mca growth in an isolated staging world. No speedup measurement yet.

**Not an installable plugin or server deployment.** No production config, JAR or world files have been changed. The original DHS plugin remains in service.
