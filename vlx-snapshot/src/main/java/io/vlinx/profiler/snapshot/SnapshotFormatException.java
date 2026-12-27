package io.vlinx.profiler.snapshot;

/**
 * Thrown when a snapshot file has an invalid, incompatible, or corrupted binary layout.
 *
 * <p>Unchecked because decoding happens inside tight inner loops (such as varint decoding) where
 * checked exceptions would pollute every accessor signature while callers handle format errors
 * uniformly at the snapshot-open boundary.
 */
public class SnapshotFormatException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public SnapshotFormatException(String message) {
        super(message);
    }

    public SnapshotFormatException(String message, Throwable cause) {
        super(message, cause);
    }
}
