package io.vlinx.profiler.agent.probe;

/**
 * Nested split context composition: combines outer and inner split contexts into a single
 * hierarchical label when split probes nest inside one another.
 *
 * <pre>
 *   HTTP splits on GET /orders/{}
 *     JPA splits inside it on Order.findByCity
 *       Nested SQL records split context: GET /orders/{} › Order.findByCity
 * </pre>
 *
 * <p><b>Why compose rather than overwrite.</b> Keeping only the innermost split would merge calls
 * to the same JPA query across three different HTTP endpoints into one bucket, losing which
 * endpoint made that query slow; keeping only the outermost split would make the inner split probe
 * useless.
 *
 * <p><b>Why intern a combined string rather than store a parent chain.</b> Each probe event in the
 * snapshot format carries a single split index slot. Composing a combined template string preserves
 * full backward compatibility with snapshot readers, grouping, filtering, and drill-down views.
 *
 * <p><b>Zero hot-path allocation after warm-up.</b> String concatenation happens only on the first
 * occurrence of an {@code (outer, inner)} pair; subsequent calls hit the lock-free two-key cache.
 */
final class SplitContext {

    /** Delimiter between nested split levels, chosen not to collide with SQL or URL syntax. */
    private static final String SEPARATOR = " › ";

    /** Hash table slot count; easily covers thousands of (endpoint x operation) combinations. */
    private static final int SLOTS = 8192;
    private static final int MASK = SLOTS - 1;

    private static final Combo[] TABLE = new Combo[SLOTS];

    private SplitContext() {
    }

    /**
     * Enters a split level and returns the composed split context index.
     *
     * @param outer     active split context prior to entry ({@code 0} if not inside any split)
     * @param innerIdx  interned payload index of the newly entered split level
     * @param innerText unused raw payload (retained for call-site clarity; normalized text is
     *                  looked up from {@link ProbePayloadCache})
     * @return interned index of the resulting split context
     */
    static int enter(int outer, int innerIdx, String innerText) {
        if (innerIdx <= 0) {
            return outer;
        }
        if (outer <= 0) {
            return innerIdx;   // Outermost split level; no composition needed
        }

        int slot = mix(outer * 31 + innerIdx) & MASK;
        Combo hit = TABLE[slot];
        if (hit != null && hit.outer == outer && hit.inner == innerIdx) {
            return hit.combined;
        }

        // Compose from the NORMALIZED template strings stored in ProbePayloadCache rather than the
        // caller's raw string; otherwise "GET /orders/9 › ..." would bypass URL normalization.
        String outerText = ProbePayloadCache.textOf(outer);
        String tail = ProbePayloadCache.textOf(innerIdx);
        if (outerText == null || tail == null) {
            // Fall back to the inner split index if either template text cannot be resolved
            return innerIdx;
        }
        String combined = outerText + SEPARATOR + tail;
        // Register as KIND_RAW because both halves are already normalized; running URL
        // normalization again would treat the combined string as a single URL path and corrupt it.
        int combinedIdx = ProbePayloadCache.idOf(combined, ProbePayloadCache.KIND_RAW);
        TABLE[slot] = new Combo(outer, innerIdx, combinedIdx);
        return combinedIdx;
    }

    private static int mix(int h) {
        h *= 0x9E3779B1;
        return h ^ (h >>> 16);
    }

    /** Clears cached combinations; intended for tests only. */
    static void reset() {
        for (int i = 0; i < SLOTS; i++) {
            TABLE[i] = null;
        }
    }

    /** Immutable {@code (outer, inner) -> combined} cache entry safe for lock-free reads. */
    private static final class Combo {
        final int outer;
        final int inner;
        final int combined;

        Combo(int outer, int inner, int combined) {
            this.outer = outer;
            this.inner = inner;
            this.combined = combined;
        }
    }
}
