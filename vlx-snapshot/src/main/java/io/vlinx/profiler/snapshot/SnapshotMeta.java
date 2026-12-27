package io.vlinx.profiler.snapshot;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Snapshot metadata combining fixed file-header fields with key-value entries from the {@code META} section.
 *
 * <p>Storing extensible metadata as key-value strings lets the native agent introduce new
 * diagnostic properties without changing the binary format. Typed accessors are provided for
 * common keys; any additional key can be queried via {@link #get(String)}.
 */
public final class SnapshotMeta {

    private final int versionMajor;
    private final int versionMinor;
    private final int flags;
    private final long createdAtMillis;
    private final long baseNanos;
    private final Map<String, String> entries;

    public SnapshotMeta(int versionMajor, int versionMinor, int flags,
                        long createdAtMillis, long baseNanos, Map<String, String> entries) {
        this.versionMajor = versionMajor;
        this.versionMinor = versionMinor;
        this.flags = flags;
        this.createdAtMillis = createdAtMillis;
        this.baseNanos = baseNanos;
        this.entries = Collections.unmodifiableMap(new LinkedHashMap<>(entries));
    }

    public int versionMajor() {
        return versionMajor;
    }

    public int versionMinor() {
        return versionMinor;
    }

    public int flags() {
        return flags;
    }

    /** Whether this snapshot contains heap dump sections (used by the UI to show or hide Heap Walker views). */
    public boolean hasHeap() {
        return VlxHeaderFlags.hasHeap(flags);
    }

    /** Whether events or samples were dropped during recording due to buffer pressure. */
    public boolean hasDataLoss() {
        return VlxHeaderFlags.hasDataLoss(flags);
    }

    public long createdAtMillis() {
        return createdAtMillis;
    }

    /** Monotonic timestamp baseline; event timestamps are nanosecond offsets relative to this value. */
    public long baseNanos() {
        return baseNanos;
    }

    public Map<String, String> entries() {
        return entries;
    }

    public String get(String key) {
        return entries.getOrDefault(key, "");
    }

    public long getLong(String key, long defaultValue) {
        String v = entries.get(key);
        if (v == null || v.isEmpty()) {
            return defaultValue;
        }
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /**
     * Reads a floating-point metadata entry, returning {@code defaultValue} if absent or malformed.
     *
     * <p>Sampling quality ratios are stored as decimal strings formatted to four fractional digits.
     */
    public double getDouble(String key, double defaultValue) {
        String v = entries.get(key);
        if (v == null || v.isEmpty()) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(v.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /**
     * Adjusted signal sampling coverage ratio after excluding non-Java threads.
     *
     * <p>Healthy recordings approach {@code 1.0}; noticeably lower values indicate dropped stack
     * traces (typically on stub-heavy or tiny-method workloads). Returns {@link Double#NaN} when
     * absent (for example, JVMTI safepoint sampling does not emit this metric).
     */
    public double samplingCoverage() {
        return getDouble("sampling.coverage", Double.NaN);
    }

    /**
     * Unadjusted signal sampling ratio: recorded samples divided by total signals delivered.
     *
     * <p>Because OS process timers deliver signals across all native and JVM housekeeping threads
     * that have no Java stack, raw coverage is often around {@code 0.5} even in healthy runs and
     * is intended for expanded diagnostics rather than primary health badges.
     */
    public double samplingCoverageRaw() {
        return getDouble("sampling.coverageRaw", Double.NaN);
    }

    /**
     * Returns true if the CPU sampler used for this recording is subject to safepoint bias.
     *
     * <p>True for JVMTI safepoint sampling (counted loops without safepoints cannot be sampled);
     * false for async signal sampling ({@code AsyncGetCallTrace}).
     */
    public boolean safepointBiasPossible() {
        return "possible".equals(get("sampling.safepointBias"));
    }

    /**
     * Returns true if a heap mark baseline was taken before capturing this snapshot's heap dump.
     *
     * <p>Legacy snapshots without {@code heap.marked} return false, matching unmarked snapshots.
     */
    public boolean heapMarked() {
        return "true".equals(get("heap.marked"));
    }

    /** Number of live objects recorded when the heap mark baseline was taken (0 if unmarked). */
    public long heapMarkedObjects() {
        return getLong("heap.markedObjects", 0);
    }

    /**
     * Returns whether outgoing heap reference edges carry string-pool field name indices.
     *
     * <p>Early native agent builds wrote raw JVMTI field ordinals into the upper 24 bits without
     * resolving them into the string pool; indexing the string pool with those ordinals yields
     * unrelated strings. When {@code heap.refFieldNames} is absent:
     * <ul>
     *   <li>Native agent snapshots (having {@code agent.version}) default to {@code false};</li>
     *   <li>Imported dumps (HPROF/PHD, lacking {@code agent.version}) default to {@code true}.</li>
     * </ul>
     */
    public boolean heapRefFieldNames() {
        String explicit = get("heap.refFieldNames");
        if (!explicit.isEmpty()) {
            return "true".equals(explicit);
        }
        return get("agent.version").isEmpty();
    }

    public String jvmVersion() {
        return get("jvm.version");
    }

    public String processName() {
        return get("process.name");
    }

    public long pid() {
        return getLong("process.pid", -1);
    }

    /** Total recording duration in nanoseconds. */
    public long durationNanos() {
        return getLong("recording.durationNanos", 0);
    }

    /** Nominal CPU sampling interval in nanoseconds. */
    public long samplingIntervalNanos() {
        return getLong("sampling.intervalNanos", 0);
    }
}
