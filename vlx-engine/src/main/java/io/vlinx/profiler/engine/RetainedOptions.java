package io.vlinx.profiler.engine;

import io.vlinx.profiler.protocol.VlxFormat;

/**
 * Configures which Java reference strengths count toward Retained Size and Dominator Tree
 * reachability.
 *
 * <h2>Reference Strengths</h2>
 *
 * <p>Java distinguishes five reference strengths: strong, soft, weak, phantom, and finalizer. Only
 * strong references unconditionally prevent garbage collection; soft references are cleared under
 * memory pressure, weak references on the next GC cycle, and phantom/finalizer references are
 * already enqueued for reclamation.
 *
 * <p>Treating non-strong references as retaining edges attributes large {@code SoftReference}
 * caches to their holders as false leak suspects. Matching JProfiler's
 * {@code retainsoft/retainweak/retainphantom/retainfinalizer} options, {@link #STRONG_ONLY} is the
 * default: objects reachable solely via non-strong references become unreachable in the dominator
 * tree with a retained size of 0. Use {@link #ALL} to inspect worst-case memory retention across
 * all reference strengths.
 *
 * <h2>Legacy Snapshots</h2>
 *
 * <p>Reference strength is stored in the upper 3 bits of the reference-edge byte, which are 0 in
 * older snapshots ({@link VlxFormat#REF_STRENGTH_STRONG}), preserving backward compatibility.
 */
public final class RetainedOptions {

    /** Bit {@code i} corresponds to {@code VlxFormat.REF_STRENGTH_*} constant {@code i}. */
    private static final int SOFT_BIT = 1 << VlxFormat.REF_STRENGTH_SOFT;
    private static final int WEAK_BIT = 1 << VlxFormat.REF_STRENGTH_WEAK;
    private static final int PHANTOM_BIT = 1 << VlxFormat.REF_STRENGTH_PHANTOM;
    private static final int FINALIZER_BIT = 1 << VlxFormat.REF_STRENGTH_FINALIZER;

    /** Strong references are always retained; bit 0 is permanently set. */
    private static final int STRONG_BIT = 1 << VlxFormat.REF_STRENGTH_STRONG;

    private static final int ALL_BITS = STRONG_BIT | SOFT_BIT | WEAK_BIT | PHANTOM_BIT
            | FINALIZER_BIT;

    /** Retains strong references only (default, matching JProfiler). */
    public static final RetainedOptions STRONG_ONLY = new RetainedOptions(STRONG_BIT);

    /** Retains all five reference strengths. */
    public static final RetainedOptions ALL = new RetainedOptions(ALL_BITS);

    private final int mask;

    private RetainedOptions(int mask) {
        this.mask = mask | STRONG_BIT;
    }

    /**
     * Reconstructs options from a bitmask (used in dominator-tree cache headers). Strong references
     * remain enabled regardless of bit 0.
     */
    public static RetainedOptions ofMask(int mask) {
        return new RetainedOptions(mask & ALL_BITS);
    }

    public RetainedOptions withSoft(boolean on) {
        return toggle(SOFT_BIT, on);
    }

    public RetainedOptions withWeak(boolean on) {
        return toggle(WEAK_BIT, on);
    }

    public RetainedOptions withPhantom(boolean on) {
        return toggle(PHANTOM_BIT, on);
    }

    public RetainedOptions withFinalizer(boolean on) {
        return toggle(FINALIZER_BIT, on);
    }

    private RetainedOptions toggle(int bit, boolean on) {
        return new RetainedOptions(on ? mask | bit : mask & ~bit);
    }

    public boolean soft() {
        return (mask & SOFT_BIT) != 0;
    }

    public boolean weak() {
        return (mask & WEAK_BIT) != 0;
    }

    public boolean phantom() {
        return (mask & PHANTOM_BIT) != 0;
    }

    public boolean finalizer() {
        return (mask & FINALIZER_BIT) != 0;
    }

    /**
     * Returns {@code true} if an edge of {@code strength} counts as retaining. Unknown future
     * strength codes conservatively default to {@code true} so real leaks are never hidden.
     */
    public boolean retains(int strength) {
        if (strength < 0 || strength > VlxFormat.REF_STRENGTH_FINALIZER) {
            return true;
        }
        return (mask & (1 << strength)) != 0;
    }

    /** Returns {@code true} when all five strengths are retained, allowing edge-strength reads to be skipped. */
    public boolean retainsAll() {
        return mask == ALL_BITS;
    }

    /** Bitmask persisted in dominator cache headers and filenames. */
    public int mask() {
        return mask;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof RetainedOptions other && other.mask == mask;
    }

    @Override
    public int hashCode() {
        return mask;
    }

    @Override
    public String toString() {
        if (mask == STRONG_BIT) {
            return "strong-only";
        }
        StringBuilder sb = new StringBuilder("strong");
        if (soft()) {
            sb.append("+soft");
        }
        if (weak()) {
            sb.append("+weak");
        }
        if (phantom()) {
            sb.append("+phantom");
        }
        if (finalizer()) {
            sb.append("+finalizer");
        }
        return sb.toString();
    }
}
