package io.vlinx.profiler.protocol;

/**
 * Sub-frame payload kinds carried inside {@link WireProtocol#FRAME_HEAP_CHUNK}.
 *
 * <h2>Why Heap Snapshots Are Chunked</h2>
 *
 * <p>On a heap with tens of millions of objects, the object table and reference edge table
 * span hundreds of megabytes. Other live frames fit within tens of kilobytes and can be sent
 * in a single frame, whereas allocating a multi-hundred-megabyte contiguous buffer inside the
 * profiled process is unacceptable.
 *
 * <p>Instead, the agent streams the heap incrementally in batches from its disk-backed store,
 * holding only one batch in memory at a time.
 *
 * <h2>All-or-Nothing Commit</h2>
 *
 * <p>A truncated object graph <b>looks structurally valid</b>: the Dominator Tree and class
 * histogram still compute without error, producing silently wrong Retained Size and Shallow
 * Size numbers.
 *
 * <p>Heap transfers therefore follow a two-phase protocol: {@link #KIND_BEGIN} opens a transfer,
 * data batches follow, and {@link #KIND_END} commits it. The server publishes the heap snapshot
 * only after receiving {@link #KIND_END}; if the connection drops mid-transfer or
 * {@link #KIND_ABORT} arrives, the entire partial transfer is discarded.
 */
public final class HeapChunk {

    private HeapChunk() {
    }

    /**
     * Transfer header. Payload:
     * <pre>
     *   varint objectCount, varint refCount, varint rootCount, varint primitiveCount
     *   varint heapMarked (0/1), varint newObjectsSinceMark
     *   varint transferId      multiple heap captures may occur in one Live Session; newer replaces older
     * </pre>
     */
    public static final int KIND_BEGIN = 0;
    /**
     * Batch of heap objects. Payload:
     * <pre>
     *   varint startIndex, varint count
     *   each: varint classId, varint shallowSize, varint firstRefIndex, varint refCount, varint flags
     * </pre>
     */
    public static final int KIND_OBJECTS = 1;
    /**
     * Batch of reference edges. Payload:
     * <pre>
     *   varint startIndex, varint count
     *   each: varint targetObjectId, varint packedTypeAndField (legacy layout: high 8 bits kind/strength, low 24 bits string index)
     * </pre>
     */
    public static final int KIND_REFS = 2;
    /**
     * Batch of GC roots. Payload:
     * <pre>
     *   varint startIndex, varint count
     *   each: varint objectId, varint rootType, varint threadIdPlusOne, varint stackIdPlusOne
     * </pre>
     */
    public static final int KIND_ROOTS = 3;
    /**
     * Batch of primitive / summary records (present only when primitive collection is enabled). Payload:
     * <pre>
     *   varint startIndex, varint count
     *   each: varint objectId, varint value, varint contentHash
     * </pre>
     */
    public static final int KIND_PRIMITIVES = 4;
    /**
     * Transfer commit trailer. Payload:
     * <pre>
     *   varint transferId, varint objectCount
     * </pre>
     *
     * <p>{@code objectCount} is repeated for reconciliation; any mismatch against the header
     * discards the transfer.
     */
    public static final int KIND_END = 5;
    /**
     * Aborts the active heap transfer. Payload:
     * <pre>
     *   varint transferId, text reason
     * </pre>
     *
     * <p>Sent when the agent encounters an I/O error or when a newer heap traversal supersedes
     * an in-flight transfer so the server does not wait indefinitely for {@link #KIND_END}.
     */
    public static final int KIND_ABORT = 6;

    /** Extended {@link #KIND_BEGIN} layout appending {@code refFieldNames} (0/1), paired with {@link #KIND_REFS_NAMED}. */
    public static final int KIND_BEGIN_NAMED = 7;
    /** Start index and count, followed by {@code target}, low-8-bit kind/strength, and {@code text} field name per edge. */
    public static final int KIND_REFS_NAMED = 8;

    /** Count followed by content-hash {@code varint} and string value {@code text} per sampled string. */
    public static final int KIND_STRING_SAMPLES = 9;

    public static String kindName(int kind) {
        switch (kind) {
            case KIND_STRING_SAMPLES: return "STRING_SAMPLES";
            case KIND_BEGIN_NAMED: return "BEGIN_NAMED";
            case KIND_REFS_NAMED: return "REFS_NAMED";
            case KIND_BEGIN: return "BEGIN";
            case KIND_OBJECTS: return "OBJECTS";
            case KIND_REFS: return "REFS";
            case KIND_ROOTS: return "ROOTS";
            case KIND_PRIMITIVES: return "PRIMITIVES";
            case KIND_END: return "END";
            case KIND_ABORT: return "ABORT";
            default: return "UNKNOWN(" + kind + ")";
        }
    }
}
