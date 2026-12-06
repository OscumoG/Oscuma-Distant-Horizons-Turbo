package oscuma.dhturbo;

import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/**
 * Expected, non-retryable refusal of an outdated or unknown source.
 * Never make an unknown source eligible for prediction or chunk loading.
 * Stack traces are deliberately disabled for this narrow control-flow signal.
 */
public final class ProtectedChunkException extends RuntimeException {
    public ProtectedChunkException(String state) {
        super("Protected chunk state: "+state+"; no upgrade or generation allowed",null,false,false);
    }

    /** Async schedulers can wrap a controlled rejection/cancellation more than once. */
    public static Throwable unwrap(Throwable cause) {
        while ((cause instanceof CompletionException || cause instanceof ExecutionException)
                && cause.getCause()!=null) cause=cause.getCause();
        return cause;
    }
}
