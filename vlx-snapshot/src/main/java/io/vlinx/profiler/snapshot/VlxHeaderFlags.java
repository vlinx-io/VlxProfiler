package io.vlinx.profiler.snapshot;

/** Bit definitions for the snapshot file header {@code flags} field. */
public final class VlxHeaderFlags {

    private VlxHeaderFlags() {
    }

    /** Bit 0: snapshot contains heap dump sections. */
    public static final int HAS_HEAP = 1;

    /** Bit 1: data loss occurred during recording, so analysis results are partial. */
    public static final int DATA_LOSS = 1 << 1;

    public static boolean hasHeap(int flags) {
        return (flags & HAS_HEAP) != 0;
    }

    public static boolean hasDataLoss(int flags) {
        return (flags & DATA_LOSS) != 0;
    }
}
