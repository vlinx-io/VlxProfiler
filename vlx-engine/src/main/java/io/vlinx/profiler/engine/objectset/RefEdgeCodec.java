package io.vlinx.profiler.engine.objectset;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.HeapGraph;

/**
 * Decodes reference kind and field name from heap reference edges across current and legacy snapshots.
 *
 * <h2>Why Not Call {@code HeapGraph.refKindAt} Directly</h2>
 *
 * <p>The snapshot wire specification packs the reference kind into the low 8 bits and the string-pool
 * field name index into the high 24 bits of a 32-bit word (as written by {@code SnapshotWriter}).
 * However, early C++ native agents prior to 2026-08-25 packed them in reverse order (kind in the
 * high 8 bits, field ordinal in the low 24 bits).
 *
 * <p>Although current native agents write canonical bit order, historical snapshots remain in use,
 * so {@link #detect(HeapGraph)} probes the edge stream when opening a heap graph and adapts
 * transparently.
 *
 * <h2>Layout Detection</h2>
 *
 * <p>Uniformly samples up to {@link #SAMPLE_LIMIT} edges across the edge table and counts invalid
 * decodings under both layouts (reference kind exceeding {@link #MAX_KIND} or string index exceeding
 * the string pool size). Canonical layout wins ties; swapped layout is selected only when it yields
 * strictly fewer out-of-range values.
 *
 * <h2>Field Name Validation</h2>
 *
 * <p>{@link #nameAt(long)} returns a field name only when all four checks pass:
 * canonical bit order, {@code heap.refFieldNames} metadata present, edge kind is
 * {@code REF_FIELD} or {@code REF_STATIC_FIELD}, and string pool index is in bounds. Otherwise it
 * returns {@code ""} rather than displaying an unrelated string-pool entry caused by a raw JVMTI
 * field ordinal.
 */
public final class RefEdgeCodec {

    /** Maximum defined reference kind code; see {@code VlxFormat.REF_*}. */
    private static final int MAX_KIND = 9;

    /** Maximum number of uniformly strided edges sampled during layout detection. */
    private static final int SAMPLE_LIMIT = 200_000;

    private final HeapGraph graph;
    private final boolean swapped;

    private RefEdgeCodec(HeapGraph graph, boolean swapped) {
        this.graph = graph;
        this.swapped = swapped;
    }

    /** Detects whether {@code graph} uses canonical or legacy swapped reference edge packing. */
    public static RefEdgeCodec detect(HeapGraph graph) {
        long total = graph.refCount();
        if (total == 0) {
            return new RefEdgeCodec(graph, false);
        }
        int poolSize = graph.strings().size();
        long step = Math.max(1, total / SAMPLE_LIMIT);
        int canonicalBad = 0;
        int swappedBad = 0;
        for (long edge = 0; edge < total; edge += step) {
            int packed = packedAt(graph, edge);
            if ((packed & 0xFF) > MAX_KIND || (packed >>> 8) >= poolSize) {
                canonicalBad++;
            }
            if ((packed >>> 24) > MAX_KIND || (packed & 0xFFFFFF) >= poolSize) {
                swappedBad++;
            }
        }
        // Default to canonical layout unless swapped layout produces strictly fewer invalid values.
        return new RefEdgeCodec(graph, swappedBad < canonicalBad);
    }

    /** Returns {@code true} if legacy swapped bit order was detected (for diagnostics and testing). */
    public boolean swapped() {
        return swapped;
    }

    /** Decodes the reference kind at {@code edgeIndex}; see {@code VlxFormat.REF_*}. */
    public int kindAt(long edgeIndex) {
        int packed = packedAt(graph, edgeIndex);
        return swapped ? (packed >>> 24) : (packed & 0xFF);
    }

    /** Decodes the raw name index at {@code edgeIndex} (0 for array elements). */
    public int nameIndexAt(long edgeIndex) {
        int packed = packedAt(graph, edgeIndex);
        return swapped ? (packed & 0xFFFFFF) : (packed >>> 8);
    }

    /**
     * Returns the resolved field name for {@code edgeIndex}, or {@code ""} if unavailable.
     *
     * <p>Requires all four conditions:
     * <ol>
     *   <li>Canonical bit order (legacy swapped edges stored JVMTI field ordinals, not string IDs);
     *   <li>{@link HeapGraph#refFieldNamesPresent()} is {@code true} (early canonical agents still
     *       wrote raw JVMTI field ordinals before {@code heap.refFieldNames} was introduced);
     *   <li>Edge kind is {@code REF_FIELD} or {@code REF_STATIC_FIELD};
     *   <li>String-pool index is positive and within bounds.
     * </ol>
     */
    public String nameAt(long edgeIndex) {
        if (swapped || !graph.refFieldNamesPresent()) {
            return "";
        }
        int kind = kindAt(edgeIndex);
        if (kind != VlxFormat.REF_FIELD && kind != VlxFormat.REF_STATIC_FIELD) {
            return "";
        }
        int index = nameIndexAt(edgeIndex);
        return index > 0 && index < graph.strings().size() ? graph.strings().get(index) : "";
    }

    /**
     * Reconstructs the raw 32-bit packed attribute word losslessly from {@link HeapGraph}'s low-8
     * and high-24 bit accessors.
     */
    private static int packedAt(HeapGraph graph, long edgeIndex) {
        return (graph.refKindAt(edgeIndex) & 0xFF) | (graph.refNameIndexAt(edgeIndex) << 8);
    }
}
