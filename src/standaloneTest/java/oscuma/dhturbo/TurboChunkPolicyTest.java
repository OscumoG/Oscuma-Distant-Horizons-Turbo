package oscuma.dhturbo;

import io.papermc.paper.world.chunk.ChunkGenerationState;

public final class TurboChunkPolicyTest {
    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        for (var state : ChunkGenerationState.values()) {
            boolean expectedPrediction = state == ChunkGenerationState.NOT_GENERATED || state == ChunkGenerationState.PARTIAL;
            require(TurboChunkPolicy.canPredict(state) == expectedPrediction, "prediction eligibility " + state);
            require(TurboChunkPolicy.diskEligible(state) == (state == ChunkGenerationState.NOT_GENERATED), "disk eligibility " + state);
            boolean supported = true;
            try { TurboChunkPolicy.requireSupported(state); }
            catch (IllegalStateException expected) { supported = false; }
            require(supported == (expectedPrediction || state == ChunkGenerationState.GENERATED), "state support " + state);
        }
        require(!TurboChunkPolicy.canPredict(null) && !TurboChunkPolicy.diskEligible(null), "unknown status must fail closed");
        try { TurboChunkPolicy.requireSupported(null); throw new AssertionError("unknown status accepted"); }
        catch (IllegalStateException expected) {}
        require(TurboChunkPolicy.canPredict(ChunkGenerationState.PARTIAL) &&
            !TurboChunkPolicy.canPredict(ChunkGenerationState.GENERATED),
            "partial-to-full transition invalidates a prediction");
        System.out.println("PASS: partial chunks are prediction-only, never persisted; completed chunks supersede predictions");
    }
}
