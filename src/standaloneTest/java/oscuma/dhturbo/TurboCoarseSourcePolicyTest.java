package oscuma.dhturbo;

import io.papermc.paper.world.chunk.ChunkGenerationState;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;

/** A protected source must split a coarse request, while its detail-6 leaf remains protected. */
public final class TurboCoarseSourcePolicyTest {
    public static void main(String[] args) {
        var states = new ArrayList<>(java.util.List.of(ChunkGenerationState.values()));
        states.add(null); // Missing/unknown classification must also fail closed.
        int cases = 0;
        for (int detail : new int[]{7, 8}) {
            int chunkWidth = (1 << detail) / 16;
            int count = chunkWidth * chunkWidth;
            for (var state : states) {
                for (int position = 0; position < count; position++) {
                    var sources = new ArrayList<>(Collections.nCopies(count, ChunkGenerationState.NOT_GENERATED));
                    sources.set(position, state);
                    boolean split = false;
                    try { TurboSectionService.requirePredictableCoarseSources(sources); }
                    catch (TurboSectionService.SplitRequired expected) { split = true; }
                    // A ProtectedChunkException here deliberately escapes and fails this regression.
                    boolean predictionAllowed = state == ChunkGenerationState.NOT_GENERATED
                            || state == ChunkGenerationState.PARTIAL;
                    require(split != predictionAllowed, "detail " + detail + ", state " + state + ", position " + position);
                    cases++;
                }
            }
        }

        for (var state : states) {
            boolean protectedLeaf = false;
            try { TurboChunkPolicy.requireSupported(state); }
            catch (ProtectedChunkException expected) { protectedLeaf = true; }
            boolean supported = state == ChunkGenerationState.NOT_GENERATED
                    || state == ChunkGenerationState.PARTIAL || state == ChunkGenerationState.GENERATED;
            require(protectedLeaf != supported, "detail 6 must preserve source policy: " + state);
        }

        // A split must never enter the 30-second protected-source cache. Otherwise even a corrected
        // client retry could still receive RequestRejected for the coarse parent.
        AtomicInteger attempts = new AtomicInteger();
        try (var queue = new SectionWorkQueue<String, String>(1, 4, 2, 32, Duration.ofMinutes(1), String::length)) {
            for (int retry = 0; retry < 3; retry++) {
                try {
                    queue.submit("coarse-parent", () -> {
                        attempts.incrementAndGet();
                        TurboSectionService.requirePredictableCoarseSources(Collections.singletonList(ChunkGenerationState.OUTDATED));
                        return "must not generate";
                    }).join();
                    throw new AssertionError("protected coarse request unexpectedly succeeded");
                } catch (CompletionException expected) {
                    require(ProtectedChunkException.unwrap(expected) instanceof TurboSectionService.SplitRequired,
                            "coarse response must retain its split classification");
                }
            }
            require(attempts.get() == 3, "split must not become a cached protected rejection");
            var stats = queue.rejectionStats();
            require(stats.protectedSections() == 0 && stats.backoffHits() == 0 && stats.cachedRejections() == 0,
                    "split must not poison the protected-source cache");
        }
        System.out.println("PASS: " + cases + " coarse-source cases split safely; protected leaves and negative-cache isolation preserved");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
