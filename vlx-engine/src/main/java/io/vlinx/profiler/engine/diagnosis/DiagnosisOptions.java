package io.vlinx.profiler.engine.diagnosis;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Configurable thresholds for the four timeline diagnostic analyzers.
 *
 * <h2>Why Every Threshold Documents Its Provenance</h2>
 *
 * <p>Questions such as "what GC pause ratio is excessive" have no universal answer: a batch job
 * spending 15% of wall-clock time in GC may be acceptable, while a latency-sensitive service with
 * a 50 ms SLA warrants investigation at 3%. Exposing an unexplained constant forces users to
 * blindly trust or ignore it rather than tuning it for their workload.
 *
 * <p>Every threshold therefore carries an explicit {@link Threshold#basis() provenance} surfaced
 * alongside conclusions, distinguishing two categories:
 *
 * <ul>
 *   <li><b>Externally grounded defaults</b>: e.g. GC pause share and single-pause targets derived
 *       from HotSpot's own {@code GCTimeRatio} and {@code MaxGCPauseMillis} defaults, cited so
 *       users can verify them directly.
 *   <li><b>Project-selected heuristics</b>: e.g. N+1 per-request repeat threshold, explicitly
 *       identified as project heuristics with their trade-offs explained rather than attributed to
 *       vague industry folklore.
 * </ul>
 *
 * <p>All thresholds can be overridden via {@code --set key=value} on the CLI or as query
 * parameters on the REST API using {@link Threshold#key()}.
 */
public final class DiagnosisOptions {

    /**
     * Metadata and current value of a single diagnostic threshold.
     *
     * @param key   configuration key used to override it, e.g. {@code lock.minBlockedShare}
     * @param value active numeric value
     * @param label one-line summary of what this threshold controls
     * @param basis provenance and rationale of the default value
     */
    public record Threshold(String key, double value, String label, String basis) {
    }

    // ---------------- Lock Contention ----------------

    /**
     * Minimum cumulative blocked thread time as a ratio of recording duration (default 5%).
     *
     * <p>This ratio can exceed 100%: ten threads simultaneously blocked on the same monitor for
     * one second accumulate ten thread-seconds of blocked time in one wall-clock second.
     */
    public static final double DEFAULT_LOCK_MIN_BLOCKED_SHARE = 0.05;

    /** Minimum blocked event count on a monitor before reporting (default 20). */
    public static final int DEFAULT_LOCK_MIN_EVENTS = 20;

    /** Maximum number of lock contention conclusions returned. */
    public static final int DEFAULT_LOCK_MAX_CONCLUSIONS = 10;

    // ---------------- GC Pressure ----------------

    /** Minimum GC pause time ratio relative to recording duration (default 7.7%; see {@link #thresholds()}). */
    public static final double DEFAULT_GC_MAX_PAUSE_SHARE = 0.077;

    /** Minimum single GC pause duration to report (default 200 ms). */
    public static final long DEFAULT_GC_MAX_SINGLE_PAUSE_NANOS = 200_000_000L;

    /** Minimum Full GC count to report (default 3). */
    public static final int DEFAULT_GC_MIN_FULL_COUNT = 3;

    /** GC event count below which pause-ratio confidence drops to {@link Confidence#LOW} (default 5). */
    public static final int DEFAULT_GC_MIN_EVENTS = 5;

    /** Minimum post-GC heap reduction ratio below which collection is considered ineffective (default 10%). */
    public static final double DEFAULT_GC_MIN_RECLAIM_SHARE = 0.10;

    // ---------------- N+1 Queries ----------------

    /** Minimum executions of the same SQL template within a single request to report (default 20). */
    public static final int DEFAULT_NPLUSONE_MIN_REPEATS = 20;

    /** Minimum number of requests exhibiting that repetition (default 1). */
    public static final int DEFAULT_NPLUSONE_MIN_REQUESTS = 1;

    /** Maximum number of N+1 conclusions returned. */
    public static final int DEFAULT_NPLUSONE_MAX_CONCLUSIONS = 10;

    // ---------------- Thread Pool Starvation ----------------

    /** Fraction of active workers at or above which a pool is considered saturated (default 100%). */
    public static final double DEFAULT_POOL_BUSY_RATIO = 1.0;

    /** Minimum stalled fraction among busy workers during saturated dumps to report starvation (default 50%). */
    public static final double DEFAULT_POOL_STALLED_RATIO = 0.5;

    /** Minimum worker thread count for a pool to be evaluated (default 2). */
    public static final int DEFAULT_POOL_MIN_WORKERS = 2;

    /** Minimum number of saturated thread dumps required to report (default 2). */
    public static final int DEFAULT_POOL_MIN_DUMPS = 2;

    // ---------------- Common ----------------

    /** Sample count required to assign {@link Confidence#HIGH} (default 200). */
    public static final int DEFAULT_HIGH_CONFIDENCE_SAMPLES = 200;

    private final double lockMinBlockedShare;
    private final int lockMinEvents;
    private final int lockMaxConclusions;
    private final double gcMaxPauseShare;
    private final long gcMaxSinglePauseNanos;
    private final int gcMinFullCount;
    private final int gcMinEvents;
    private final double gcMinReclaimShare;
    private final int nPlusOneMinRepeats;
    private final int nPlusOneMinRequests;
    private final int nPlusOneMaxConclusions;
    private final double poolBusyRatio;
    private final double poolStalledRatio;
    private final int poolMinWorkers;
    private final int poolMinDumps;
    private final int highConfidenceSamples;

    private DiagnosisOptions(double lockMinBlockedShare, int lockMinEvents, int lockMaxConclusions,
                             double gcMaxPauseShare, long gcMaxSinglePauseNanos, int gcMinFullCount,
                             int gcMinEvents, double gcMinReclaimShare,
                             int nPlusOneMinRepeats, int nPlusOneMinRequests,
                             int nPlusOneMaxConclusions, double poolBusyRatio,
                             double poolStalledRatio, int poolMinWorkers, int poolMinDumps,
                             int highConfidenceSamples) {
        this.lockMinBlockedShare = lockMinBlockedShare;
        this.lockMinEvents = lockMinEvents;
        this.lockMaxConclusions = lockMaxConclusions;
        this.gcMaxPauseShare = gcMaxPauseShare;
        this.gcMaxSinglePauseNanos = gcMaxSinglePauseNanos;
        this.gcMinFullCount = gcMinFullCount;
        this.gcMinEvents = gcMinEvents;
        this.gcMinReclaimShare = gcMinReclaimShare;
        this.nPlusOneMinRepeats = nPlusOneMinRepeats;
        this.nPlusOneMinRequests = nPlusOneMinRequests;
        this.nPlusOneMaxConclusions = nPlusOneMaxConclusions;
        this.poolBusyRatio = poolBusyRatio;
        this.poolStalledRatio = poolStalledRatio;
        this.poolMinWorkers = poolMinWorkers;
        this.poolMinDumps = poolMinDumps;
        this.highConfidenceSamples = highConfidenceSamples;
    }

    public static DiagnosisOptions defaults() {
        return new DiagnosisOptions(DEFAULT_LOCK_MIN_BLOCKED_SHARE, DEFAULT_LOCK_MIN_EVENTS,
                DEFAULT_LOCK_MAX_CONCLUSIONS, DEFAULT_GC_MAX_PAUSE_SHARE,
                DEFAULT_GC_MAX_SINGLE_PAUSE_NANOS, DEFAULT_GC_MIN_FULL_COUNT,
                DEFAULT_GC_MIN_EVENTS, DEFAULT_GC_MIN_RECLAIM_SHARE,
                DEFAULT_NPLUSONE_MIN_REPEATS, DEFAULT_NPLUSONE_MIN_REQUESTS,
                DEFAULT_NPLUSONE_MAX_CONCLUSIONS, DEFAULT_POOL_BUSY_RATIO,
                DEFAULT_POOL_STALLED_RATIO, DEFAULT_POOL_MIN_WORKERS, DEFAULT_POOL_MIN_DUMPS,
                DEFAULT_HIGH_CONFIDENCE_SAMPLES);
    }

    public double lockMinBlockedShare() {
        return lockMinBlockedShare;
    }

    public int lockMinEvents() {
        return lockMinEvents;
    }

    public int lockMaxConclusions() {
        return lockMaxConclusions;
    }

    public double gcMaxPauseShare() {
        return gcMaxPauseShare;
    }

    public long gcMaxSinglePauseNanos() {
        return gcMaxSinglePauseNanos;
    }

    public int gcMinFullCount() {
        return gcMinFullCount;
    }

    public int gcMinEvents() {
        return gcMinEvents;
    }

    public double gcMinReclaimShare() {
        return gcMinReclaimShare;
    }

    public int nPlusOneMinRepeats() {
        return nPlusOneMinRepeats;
    }

    public int nPlusOneMinRequests() {
        return nPlusOneMinRequests;
    }

    public int nPlusOneMaxConclusions() {
        return nPlusOneMaxConclusions;
    }

    public double poolBusyRatio() {
        return poolBusyRatio;
    }

    public double poolStalledRatio() {
        return poolStalledRatio;
    }

    public int poolMinWorkers() {
        return poolMinWorkers;
    }

    public int poolMinDumps() {
        return poolMinDumps;
    }

    public int highConfidenceSamples() {
        return highConfidenceSamples;
    }

    /**
     * Returns all configurable thresholds together with their provenance descriptions.
     *
     * <p>Exposed directly by {@code vlx diagnose --thresholds} and
     * {@code /api/sessions/{id}/diagnostics} so users can evaluate and tune the active rules.
     */
    public List<Threshold> thresholds() {
        List<Threshold> all = new ArrayList<>(16);
        all.add(new Threshold("lock.minBlockedShare", lockMinBlockedShare,
                "Minimum cumulative blocked thread time as a ratio of recording duration",
                "Project heuristic (5%): a monitor blocking thread time equal to at least 1/20 of "
                        + "recording duration sits on a hot path, whereas lower ratios are typically "
                        + "brief critical sections. Because blocked times across concurrent threads "
                        + "are summed, this ratio can exceed 100%."));
        all.add(new Threshold("lock.minEvents", lockMinEvents,
                "Minimum blocked event count on a monitor before reporting",
                "Project heuristic: suppresses noisy averages skewed by two or three isolated long "
                        + "blocks."));
        all.add(new Threshold("lock.maxConclusions", lockMaxConclusions,
                "Maximum lock contention conclusions returned",
                "Caps output to the top contended monitors so the primary bottlenecks stand out."));
        all.add(new Threshold("gc.maxPauseShare", gcMaxPauseShare,
                "Maximum GC pause time ratio relative to recording duration",
                "Derived from HotSpot GCTimeRatio (application-to-GC time ratio). G1 defaults to "
                        + "GCTimeRatio = 12 (verified on JDK 21 via java -XX:+PrintFlagsFinal -version), "
                        + "targeting GC overhead at or below 1/(1+12) ~= 7.7%. Exceeding this means the "
                        + "JVM missed its own default throughput goal. Batch workloads may raise it."));
        all.add(new Threshold("gc.maxSinglePauseNanos", gcMaxSinglePauseNanos,
                "Single GC pause duration threshold in nanoseconds",
                "Derived from HotSpot MaxGCPauseMillis, G1's pause target defaulting to 200 ms "
                        + "(verified on JDK 21 via java -XX:+PrintFlagsFinal -version). Note that "
                        + "Parallel GC leaves MaxGCPauseMillis unbounded by default; tune this "
                        + "threshold to match your service latency SLA."));
        all.add(new Threshold("gc.minFullCount", gcMinFullCount,
                "Minimum Full GC count before reporting",
                "Project heuristic: Full GCs stop all application threads; a single occurrence may "
                        + "stem from startup or an explicit call, whereas three or more suggest "
                        + "sustained heap pressure."));
        all.add(new Threshold("gc.minEvents", gcMinEvents,
                "GC event count below which pause-share confidence is lowered",
                "Project heuristic: pause ratios computed from fewer than 5 collections carry high "
                        + "variance and should not be cited as steady-state rates."));
        all.add(new Threshold("gc.minReclaimShare", gcMinReclaimShare,
                "Minimum heap reduction ratio after Full GC before flagging near-exhaustion",
                "Project heuristic: reclaiming less than 10% of pre-GC heap across Full GCs means "
                        + "almost all objects remain live, pointing to heap exhaustion or a leak "
                        + "rather than GC tuning."));
        all.add(new Threshold("nplusone.minRepeats", nPlusOneMinRepeats,
                "Minimum executions of the same SQL template in a single request",
                "Project heuristic: N+1 queries execute N times per request in proportion to row "
                        + "count, whereas issuing 5-6 fixed lookup queries in one endpoint is "
                        + "common intentional code. Setting the bar at 20 avoids false positives."));
        all.add(new Threshold("nplusone.minRequests", nPlusOneMinRequests,
                "Minimum requests exhibiting repeated SQL execution",
                "Project heuristic (default 1): dozens of repeats inside even a single request are "
                        + "worth inspecting, though single-request observations are capped at "
                        + "medium confidence."));
        all.add(new Threshold("nplusone.maxConclusions", nPlusOneMaxConclusions,
                "Maximum N+1 query conclusions returned",
                "Caps output to the highest-time-impact SQL templates."));
        all.add(new Threshold("pool.busyRatio", poolBusyRatio,
                "Active worker fraction at or above which a thread pool is considered saturated",
                "Project heuristic (default 1.0, i.e. zero idle workers waiting in getTask). Pools "
                        + "with spare idle workers can still accept incoming tasks without queuing."));
        all.add(new Threshold("pool.stalledRatio", poolStalledRatio,
                "Minimum non-RUNNABLE fraction among busy workers when saturated",
                "Project heuristic: when all workers are actively computing on CPU, the pool is "
                        + "CPU-saturated but making progress; starvation occurs when occupied "
                        + "workers are blocked on locks, I/O, or downstream tasks."));
        all.add(new Threshold("pool.minWorkers", poolMinWorkers,
                "Minimum worker count for a thread pool to be evaluated",
                "Project heuristic: single-thread executors serialize tasks by design and should "
                        + "not be flagged as starved."));
        all.add(new Threshold("pool.minDumps", poolMinDumps,
                "Minimum saturated thread dumps required before reporting starvation",
                "Project heuristic: a single thread dump is an instantaneous snapshot that can "
                        + "coincide with a brief spike; saturation across at least two dumps "
                        + "indicates persistence."));
        all.add(new Threshold("common.highConfidenceSamples", highConfidenceSamples,
                "Sample count required to assign high confidence",
                "Project heuristic: relative sampling error shrinks roughly with 1/sqrt(N); at "
                        + "200 samples, percentage-based conclusions stabilize enough to cite directly."));
        return all;
    }

    /**
     * Returns a copy with threshold {@code key} set to {@code value}. Throws on unrecognized keys
     * or non-finite values so typos never silently fall back to defaults.
     */
    public DiagnosisOptions with(String key, double value) {
        // Reject NaN and Infinity explicitly: Double.parseDouble("NaN") succeeds and bypasses
        // clamping (Math.max(1, NaN) == NaN, (int) NaN == 0, Math.min(NaN, 1) == NaN), silently
        // disabling or zeroing thresholds while leaving NaN in the reported threshold table.
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            throw new IllegalArgumentException(
                    "Value for " + key + " must be a finite number, got: " + value);
        }
        return switch (key) {
            case "lock.minBlockedShare" -> copy(b -> b.lockMinBlockedShare = clampRatio(value, 100));
            case "lock.minEvents" -> copy(b -> b.lockMinEvents = atLeast(value, 1));
            case "lock.maxConclusions" -> copy(b -> b.lockMaxConclusions = atLeast(value, 1));
            case "gc.maxPauseShare" -> copy(b -> b.gcMaxPauseShare = clampRatio(value, 1));
            case "gc.maxSinglePauseNanos" -> copy(b -> b.gcMaxSinglePauseNanos = (long) Math.max(1, value));
            case "gc.minFullCount" -> copy(b -> b.gcMinFullCount = atLeast(value, 1));
            case "gc.minEvents" -> copy(b -> b.gcMinEvents = atLeast(value, 1));
            case "gc.minReclaimShare" -> copy(b -> b.gcMinReclaimShare = clampRatio(value, 1));
            case "nplusone.minRepeats" -> copy(b -> b.nPlusOneMinRepeats = atLeast(value, 2));
            case "nplusone.minRequests" -> copy(b -> b.nPlusOneMinRequests = atLeast(value, 1));
            case "nplusone.maxConclusions" -> copy(b -> b.nPlusOneMaxConclusions = atLeast(value, 1));
            case "pool.busyRatio" -> copy(b -> b.poolBusyRatio = clampRatio(value, 1));
            case "pool.stalledRatio" -> copy(b -> b.poolStalledRatio = clampRatio(value, 1));
            case "pool.minWorkers" -> copy(b -> b.poolMinWorkers = atLeast(value, 1));
            case "pool.minDumps" -> copy(b -> b.poolMinDumps = atLeast(value, 1));
            case "common.highConfidenceSamples" -> copy(b -> b.highConfidenceSamples = atLeast(value, 1));
            default -> throw new IllegalArgumentException("Unknown threshold key: " + key
                    + ". Available keys: " + keys());
        };
    }

    /**
     * Applies comma-separated overrides formatted as {@code key=value,key=value}. Blank input
     * returns {@code this} unchanged.
     */
    public DiagnosisOptions withAll(String spec) {
        if (spec == null || spec.isBlank()) {
            return this;
        }
        DiagnosisOptions result = this;
        for (String item : spec.split(",")) {
            String entry = item.trim();
            if (entry.isEmpty()) {
                continue;
            }
            int eq = entry.indexOf('=');
            if (eq <= 0) {
                throw new IllegalArgumentException(
                        "Threshold override must be formatted as key=value, got: " + entry);
            }
            String key = entry.substring(0, eq).trim();
            String raw = entry.substring(eq + 1).trim();
            double value;
            try {
                value = Double.parseDouble(raw);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Value for " + key + " is not a number: " + raw);
            }
            result = result.with(key, value);
        }
        return result;
    }

    /** Returns all valid threshold keys joined by commas for error messages. */
    public String keys() {
        StringBuilder sb = new StringBuilder();
        for (Threshold t : thresholds()) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(t.key());
        }
        return sb.toString();
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        for (Threshold t : thresholds()) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(t.key()).append('=').append(format(t.value()));
        }
        return sb.toString();
    }

    /** Formats integers without decimals and fractional ratios to three decimal places. */
    public static String format(double value) {
        if (value == Math.rint(value) && Math.abs(value) < 1e15) {
            return String.format(Locale.ROOT, "%.0f", value);
        }
        return String.format(Locale.ROOT, "%.3f", value);
    }

    // ---------------- Copy-on-Write Helper ----------------

    private interface Mutation {
        void apply(Mutable b);
    }

    private static final class Mutable {
        double lockMinBlockedShare;
        int lockMinEvents;
        int lockMaxConclusions;
        double gcMaxPauseShare;
        long gcMaxSinglePauseNanos;
        int gcMinFullCount;
        int gcMinEvents;
        double gcMinReclaimShare;
        int nPlusOneMinRepeats;
        int nPlusOneMinRequests;
        int nPlusOneMaxConclusions;
        double poolBusyRatio;
        double poolStalledRatio;
        int poolMinWorkers;
        int poolMinDumps;
        int highConfidenceSamples;
    }

    private DiagnosisOptions copy(Mutation mutation) {
        Mutable b = new Mutable();
        b.lockMinBlockedShare = lockMinBlockedShare;
        b.lockMinEvents = lockMinEvents;
        b.lockMaxConclusions = lockMaxConclusions;
        b.gcMaxPauseShare = gcMaxPauseShare;
        b.gcMaxSinglePauseNanos = gcMaxSinglePauseNanos;
        b.gcMinFullCount = gcMinFullCount;
        b.gcMinEvents = gcMinEvents;
        b.gcMinReclaimShare = gcMinReclaimShare;
        b.nPlusOneMinRepeats = nPlusOneMinRepeats;
        b.nPlusOneMinRequests = nPlusOneMinRequests;
        b.nPlusOneMaxConclusions = nPlusOneMaxConclusions;
        b.poolBusyRatio = poolBusyRatio;
        b.poolStalledRatio = poolStalledRatio;
        b.poolMinWorkers = poolMinWorkers;
        b.poolMinDumps = poolMinDumps;
        b.highConfidenceSamples = highConfidenceSamples;
        mutation.apply(b);
        return new DiagnosisOptions(b.lockMinBlockedShare, b.lockMinEvents, b.lockMaxConclusions,
                b.gcMaxPauseShare, b.gcMaxSinglePauseNanos, b.gcMinFullCount, b.gcMinEvents,
                b.gcMinReclaimShare, b.nPlusOneMinRepeats, b.nPlusOneMinRequests,
                b.nPlusOneMaxConclusions, b.poolBusyRatio, b.poolStalledRatio, b.poolMinWorkers,
                b.poolMinDumps, b.highConfidenceSamples);
    }

    private static double clampRatio(double value, double max) {
        if (value < 0) {
            return 0;
        }
        return Math.min(value, max);
    }

    private static int atLeast(double value, int min) {
        return (int) Math.max(min, Math.rint(value));
    }
}
