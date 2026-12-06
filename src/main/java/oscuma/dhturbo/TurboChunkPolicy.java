package oscuma.dhturbo;

import io.papermc.paper.world.chunk.ChunkGenerationState;

/** No prediction may complete, upgrade, or overwrite Minecraft chunk data. */
final class TurboChunkPolicy {
    private TurboChunkPolicy() {}

    static boolean canPredict(ChunkGenerationState state) {
        return state == ChunkGenerationState.NOT_GENERATED || state == ChunkGenerationState.PARTIAL;
    }

    static boolean diskEligible(ChunkGenerationState state) {
        return state == ChunkGenerationState.NOT_GENERATED;
    }

    /** Validate the exact source category, not just whether an absent column is still absent. */
    static boolean matchesSnapshot(ChunkGenerationState current, boolean real) {
        return real ? current == ChunkGenerationState.GENERATED : canPredict(current);
    }

    static void requireSupported(ChunkGenerationState state) {
        if (state != ChunkGenerationState.GENERATED && !canPredict(state))
            throw new IllegalStateException("Outdated/unknown chunk; no upgrade or generation allowed");
    }
}
