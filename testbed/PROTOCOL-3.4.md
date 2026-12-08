# Distant Horizons 3.4.0 protocol compatibility

## Pinned upstream

- [Official DH 3.4.0 release](https://gitlab.com/distant-horizons-team/distant-horizons/-/releases/3.4.0).
- The main repository's `3.4.0` tag pins `coreSubProjects` to `121e6ca29bd771fe03a603d120b74b68c3f20ba9` in [`jeseibel/distant-horizons-core`](https://gitlab.com/jeseibel/distant-horizons-core/-/tree/121e6ca29bd771fe03a603d120b74b68c3f20ba9).
- [`ModInfo.PROTOCOL_VERSION`](https://gitlab.com/jeseibel/distant-horizons-core/-/blob/121e6ca29bd771fe03a603d120b74b68c3f20ba9/api/src/main/java/com/seibel/distanthorizons/coreapi/ModInfo.java) is **17**, and `VERSION` is `3.4.0`.
- The original Fabric/NeoForge 26.3 distribution is pinned by URL and SHA-512 in `versions.env`, matching [Modrinth version 76CRwgQe](https://modrinth.com/mod/distanthorizons/version/76CRwgQe). The interoperability test independently checks that hash and that the loaded `ModInfo` comes from that exact JAR.

## Wire contract

The plugin channel is `distant_horizons:msg`. Frames use a big-endian 16-bit protocol version, a 16-bit message type, and the message payload. Trackable messages carry a 32-bit tracker before their payload. DH exposes a 64-bit `futureId` internally, but its upper session-ID bits are explicitly excluded from transmission.

| ID | DH 3.4.0 message | Plugin message |
| --- | --- | --- |
| 1 | CloseReasonMessage | CloseReasonMessage |
| 2 | LevelInitMessage | LevelInitMessage |
| 3 | RequestLevelInitMessage | LevelInitRequestMessage |
| 4 | SessionConfigMessage | RemotePlayerConfigMessage |
| 5 | CancelMessage | CancelMessage |
| 6 | ExceptionMessage | ExceptionMessage |
| 7 | FullDataSourceRequestMessage | FullDataSourceRequestMessage |
| 8 | FullDataSourceResponseMessage | FullDataSourceResponseMessage |
| 9 | FullDataPartialUpdateMessage | FullDataPartialUpdateMessage |
| 10 | FullDataSplitMessage | FullDataChunkMessage |

The message registry, session configuration layout, and split-message format match the official codecs. Network strings use an **unsigned short UTF-8 byte length**, not Java's character count. This also applies to the close-reason message: the original-codec test exposed and corrected its previous 32-bit length prefix. Protocol 16 clients receive an explicit outdated-client response and may reconnect after updating.

Primary code: [MessageRegistry](https://gitlab.com/jeseibel/distant-horizons-core/-/blob/121e6ca29bd771fe03a603d120b74b68c3f20ba9/core/src/main/java/com/seibel/distanthorizons/core/network/messages/MessageRegistry.java), [AbstractTrackableMessage](https://gitlab.com/jeseibel/distant-horizons-core/-/blob/121e6ca29bd771fe03a603d120b74b68c3f20ba9/core/src/main/java/com/seibel/distanthorizons/core/network/messages/AbstractTrackableMessage.java), [INetworkObject](https://gitlab.com/jeseibel/distant-horizons-core/-/blob/121e6ca29bd771fe03a603d120b74b68c3f20ba9/core/src/main/java/com/seibel/distanthorizons/core/network/INetworkObject.java), [SessionConfig](https://gitlab.com/jeseibel/distant-horizons-core/-/blob/121e6ca29bd771fe03a603d120b74b68c3f20ba9/core/src/main/java/com/seibel/distanthorizons/core/multiplayer/config/SessionConfig.java).

Split-payload IDs come from one atomic allocator in `PluginMessageHandler`, shared by requested downloads and real-time updates. DH's [ClientNetworkState](https://gitlab.com/jeseibel/distant-horizons-core/-/blob/121e6ca29bd771fe03a603d120b74b68c3f20ba9/core/src/main/java/com/seibel/distanthorizons/core/multiplayer/client/ClientNetworkState.java) has one payload receiver across dimensions, and upstream's [FullDataPayload](https://gitlab.com/jeseibel/distant-horizons-core/-/blob/121e6ca29bd771fe03a603d120b74b68c3f20ba9/core/src/main/java/com/seibel/distanthorizons/core/multiplayer/fullData/FullDataPayload.java) also allocates IDs atomically across payloads. Per-world configuration counters remain sent-LOD metrics; replacing a session configuration must not reuse wire IDs while earlier transfers are in flight. `BufferIdAllocationTest` covers concurrent transfers across configuration replacement and dimension changes, including byte-exact fragment reassembly.

## Existing database and data format

The persisted plugin LOD format remains V1 with XZ/LZMA2 compression. Server keys, level keys, coordinates, payload bytes, SQLite schema, and database version are unchanged by the protocol update. The official 3.4.0 `FullDataSourceV2DTO` explicitly accepts formats 1, 2 and 3 and retains its V1 decoder.

DH 3.4.0 adds **data format V3 for block-model generation**. When reading older formats, its `convertOldGenerationSteps` changes FEATURES-or-later columns to SURFACE so that model generation can run again. The plugin preserves this upstream behavior. It does not mark old V1 bytes as V3, which would select a different data encoding and misrepresent their generation state. Compatibility with the V1 reader does not by itself prove visual parity for every new block model or the absence of repeated generation requests; those require a running client.

Primary code: [FullDataSourceV2DTO](https://gitlab.com/jeseibel/distant-horizons-core/-/blob/121e6ca29bd771fe03a603d120b74b68c3f20ba9/core/src/main/java/com/seibel/distanthorizons/core/sql/dto/FullDataSourceV2DTO.java).

The plugin serves detail 6 and can directly sample details 7–8 when the entire footprint is prediction-only. For existing terrain, stored leaf data, exact feature replay, border crossings or other details it responds with `SectionRequiresSplittingException`. DH's [AbstractFullDataNetworkRequestQueue](https://gitlab.com/jeseibel/distant-horizons-core/-/blob/121e6ca29bd771fe03a603d120b74b68c3f20ba9/core/src/main/java/com/seibel/distanthorizons/core/multiplayer/client/AbstractFullDataNetworkRequestQueue.java) handles this response by splitting the request. Direct delivery uses the same V1 reader with a wider packed section position; the original-codec test covers 4096 columns at each supported detail. Multiresolution delivery is an optimization, not a prerequisite of protocol 17.

## Progressive surface requests and client configuration

The pinned 3.4.0 release uses `EDhApiGeneratorPlan`; old instructions mentioning
`enableNSizedGeneration` or `upsampleLowerDetailLodsToFillHoles` do not describe this
release's configuration. The wire ordinals are `SURFACE_THEN_CHUNKS = 0`,
`SURFACE_ONLY = 1`, `CHUNKS_ONLY = 2` and `DISABLED = 3`. Both surface plans enable
coarse surface requests. In multiplayer, `RemoteFullDataSourceProvider` uses the
server session's plan.

Turbo advertises `SURFACE_ONLY`. This is significant for the legacy V1 payload:
the official reader converts its generation steps to `SURFACE`, while
`SURFACE_THEN_CHUNKS` requires `FEATURES` at detail 6. Advertising that second
pass could cause the client to request the same surface again. With
`SURFACE_ONLY`, the required generation step is `SURFACE` and upstream's
`WorldGenUtil.regenAllowed` returns false. This does not disable ordinary
real-time updates or prevent authoritative chunks from replacing predictions.

For a requested coarse response, `AbstractFullDataNetworkRequestQueue` enables
`applyToChildren` when the returned section detail is above 6 and
`applyToParent` below 18. The unsolicited `FullDataPartialUpdateMessage` handler
does not add those flags. Therefore this implementation answers the requested
position and prewarms matching coarse positions; it does not assume that an
unsolicited parent section is equivalent to a requested child or that it can
satisfy that child's request.

These behaviors were checked in the unmodified, hash-pinned 3.4.0 release's
`EDhApiGeneratorPlan`, `RemoteFullDataSourceProvider`,
`GeneratedFullDataSourceProvider`, `WorldGenUtil`,
`AbstractFullDataNetworkRequestQueue`, and `DhClientLevel` classes. The codec
suite also round-trips all four plan ordinals through that release.

### Throughput units

At detail 6, one LOD section has 4,096 columns over 64 × 64 blocks, a footprint
of 16 Minecraft chunks. Details 7 and 8 retain 4,096 columns and cover 64 and
256 chunks respectively, at wider sample spacing. They are not 64 or 256
fully generated playable chunks.

The official client's `RemoteWorldRetrievalQueue` calculates each successful
request's elapsed time divided by the requested section's chunk footprint.
That measurement includes its queue, transport and processing. The server
benchmark reports sections per second, elapsed time, process CPU time and
request latency separately. Neither server section throughput nor a simple
footprint conversion is a measurement of the client's displayed chunks per
second or its renderer's progress.

## Verification boundaries

`testbed/protocol.sh` runs the fixed wire fixtures and original release codecs. The DTO test uses upstream's `createUnitTestDataSource`: it decompresses and validates every data point and generation step but deliberately does not resolve Minecraft block/biome wrappers. `testbed/test.sh` runs the real client and server for login, LOD generation, custom biome keys and dimension changes. Neither script's existence is a record of a completed run; preserve execution logs when reporting a result.
