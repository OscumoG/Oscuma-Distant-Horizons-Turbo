# RC.3 production gate — 2026-12-05

RC.3 is a candidate, not a certified production release. No production server changes are made by this commit.

## Evidence and changes

[RC.2 CI 47599061295](https://github.com/OscumoG/Oscuma-Distant-Horizons-Turbo/actions/runs/47599061295) passed the compile and ten runtime smoke jobs (Folia and reconstructed Canvas). Both original-client jobs observed Overworld, Nether and End rows with no codec/database errors. The distant live-update marker was persisted following correlated pushes, without a normal target response. The Folia client job failed only because the log check matched an expected controlled refresh cancellation. The Canvas client suite reported all checks passed, but its final runtime check did not accept the actual detached-checkout banner `26.3-DEV-HEAD@8f1bc5c`.

RC.3 narrows the exemption to the exact controlled DHS debug messages, keeps unexpected failures visible at SEVERE with their cause, verifies startup banners (not arbitrary log text), and regression-tests both diagnostics. The reconstructed identity is not accepted as an official build.

## Release gates

- Require the RC.3 compile, all ten smoke jobs and both client jobs to finish successfully for the same commit. Record candidate JAR SHA-256 from the matching CI artifact.
- Run the existing [production preflight](production-rollout-rc2.md) against the actual Canvas 1045 binary in an isolated environment. Its artifact filename/hash examples are specifically for RC.2; substitute the verified RC.3 artifact and hash, not the old ones. The official download previously returned HTTP 403; a source reconstruction does not establish binary equality.
- Validate the real world-generation inputs (Incendium, Nullscape, Stellarity and other relevant integrations) on a disposable staging copy, never by force-generating chunks in the production world. Keep unsupported/custom dimensions and experimental structure replay disabled until individually validated.
- Compare DHS and Turbo with the same server build, seed, datapacks and cold caches; measure LOD throughput, regional MSPT, CPU, memory, disk writes and client latency under representative concurrency. Record results rather than claim a speedup from incomparable tests.
- Preserve the existing DHSupport identity and database. Use the stop/backup/rollback procedure in the preflight, conservative load protection and opt-in Overworld rollout only after the above gates are satisfied.

Do not merge or tag as stable merely because an earlier candidate passed functional checks. The official runtime, real datapacks and representative staging load remain independent gates.
