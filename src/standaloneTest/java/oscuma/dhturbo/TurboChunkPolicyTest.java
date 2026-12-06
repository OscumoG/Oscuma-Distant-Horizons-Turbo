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
            catch (ProtectedChunkException expected) {
                supported = false;
                require(expected.getStackTrace().length==0,"Expected refusal must not allocate a stack trace");
            }
            require(supported == (expectedPrediction || state == ChunkGenerationState.GENERATED), "state support " + state);
        }
        for (var state : ChunkGenerationState.values()) {
            require(TurboChunkPolicy.matchesSnapshot(state,true)==(state==ChunkGenerationState.GENERATED),
                "real snapshot state "+state);
            require(TurboChunkPolicy.matchesSnapshot(state,false)==TurboChunkPolicy.canPredict(state),
                "predicted snapshot state "+state);
        }
        require(!TurboChunkPolicy.matchesSnapshot(null,true)&&!TurboChunkPolicy.matchesSnapshot(null,false),
            "unknown revalidation must fail closed");
        require(!TurboChunkPolicy.canPredict(null) && !TurboChunkPolicy.diskEligible(null), "unknown status must fail closed");
        try { TurboChunkPolicy.requireSupported(null); throw new AssertionError("unknown status accepted"); }
        catch (ProtectedChunkException expected) {require(expected.getMessage().contains("UNKNOWN"),"Unknown reason");}
        require(TurboChunkPolicy.canPredict(ChunkGenerationState.PARTIAL) &&
            !TurboChunkPolicy.canPredict(ChunkGenerationState.GENERATED),
            "partial-to-full transition invalidates a prediction");
        System.out.println("PASS: partial chunks are prediction-only, never persisted; completed chunks supersede predictions");
    }
}
