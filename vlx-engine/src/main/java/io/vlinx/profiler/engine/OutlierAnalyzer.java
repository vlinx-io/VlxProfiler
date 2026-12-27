package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.CpuSampleCursor;
import io.vlinx.profiler.snapshot.MethodTable;
import io.vlinx.profiler.snapshot.StackTree;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Outliers analyzer: estimates per-method episode duration distributions from CPU samples and ranks
 * methods by {@code (max - mean) / mean}.
 *
 * <p>Surfaces methods that are fast on average and therefore rank low in Hot Spots, yet experience
 * occasional long stalls that cause tail-latency timeouts.
 *
 * <h2>Episode Reconstruction from Samples</h2>
 *
 * <p>Within a single thread's sample stream, consecutive samples containing a method on the stack
 * form one continuous <b>episode</b> whose duration is the sum of those samples' weights; once the
 * method disappears from the stack and reappears later, a new episode begins:
 *
 * <pre>
 *   Thread A samples (letters indicate methods on stack):
 *     t1: a b c   t2: a b c   t3: a b     t4: a b c
 *          ^ c in 2 adjacent ticks = 1 episode ^ c reappears = 2nd episode
 * </pre>
 *
 * <p>Two boundary conditions are handled explicitly:
 *
 * <ul>
 *   <li><b>Sampling gaps:</b> thread descheduling or dropped samples can leave long gaps between
 *       adjacent records. Any gap exceeding {@code 8x} the median sampling interval breaks open
 *       episodes rather than bridging unrelated intervals.</li>
 *   <li><b>Concurrent execution across threads:</b> samples are partitioned by thread first so
 *       interleaved records from different threads never merge into a single episode.</li>
 * </ul>
 */
public final class OutlierAnalyzer {

    /** Number of histogram buckets; bucket {@code i} covers {@code [2^i * interval, 2^(i+1) * interval)}. */
    public static final int BUCKETS = 16;

    /** Adjacent samples separated by more than {@code GAP_FACTOR * interval} break active episodes. */
    private static final int GAP_FACTOR = 8;

    /** Maximum number of samples inspected when estimating the median sampling interval. */
    private static final int INTERVAL_SAMPLE_CAP = 100_000;

    private final MethodTable methods;
    private final StackTree stacks;

    public OutlierAnalyzer(MethodTable methods, StackTree stacks) {
        this.methods = methods;
        this.stacks = stacks;
    }

    /**
     * Result of an outlier analysis run.
     *
     * @param intervalNanos estimated median sampling interval (minimum duration resolution)
     * @param gapNanos      inter-sample gap threshold above which episodes are broken
     * @param totalEpisodes total episodes recorded across all keys
     * @param methods       method outlier records sorted by {@link MethodOutlier#outlierFactor()} descending
     */
    public record Report(long intervalNanos, long gapNanos, long totalEpisodes,
                         List<MethodOutlier> methods) {
    }

    /**
     * @param options thread, thread-state, aggregation-level, and method-filter options shared with Call Tree
     * @param limit   maximum entries to return ({@code <= 0} returns all)
     */
    public Report analyze(CpuSampleCursor samples, CallTreeOptions options, int limit) {
        return analyze(samples, options, limit, ViewFilter.none());
    }

    public Report analyze(CpuSampleCursor samples, CallTreeOptions options, int limit,
                          ViewFilter viewFilter) {
        int n = samples.size();
        CallTreeBuilder.KeyMapper keys = new CallTreeBuilder.KeyMapper(methods, options.level());
        int keySpace = keys.keySpace();
        if (n == 0 || keySpace == 0) {
            return new Report(0, 0, 0, List.of());
        }
        byte[] verdict = options.methodFilter().isActive() ? options.methodFilter().resolve(methods) : null;

        long interval = estimateInterval(samples, options);
        long gapLimit = interval > 0 ? interval * GAP_FACTOR : Long.MAX_VALUE;

        // Partition sample indices by thread while preserving chronological order within each thread.
        int[][] groups = groupByThread(samples, options, n);

        Stats stats = new Stats(keySpace, interval);
        int maxFrames = Math.max(1, stacks.maxDepth());
        int[] frames = new int[maxFrames];
        int[] filtered = new int[maxFrames];

        // Per-key open episode state: lastTick is the last tick where key appeared; openWeight is accumulated duration.
        int[] lastTick = new int[keySpace];
        long[] openWeight = new long[keySpace];
        int[] touched = new int[Math.min(keySpace, 1024)];
        int touchedCount = 0;

        long totalEpisodes = 0;
        for (int[] group : groups) {
            if (group == null || group.length == 0) {
                continue;
            }
            // Start tick at 2 because lastTick initializes to 0, preventing tick - 1 from matching 0.
            int tick = 2;
            long prevTime = Long.MIN_VALUE;
            for (int idx : group) {
                long time = samples.timeAt(idx);
                long delta = prevTime == Long.MIN_VALUE ? 0 : time - prevTime;
                // Advance tick by 2 on sampling gap or clock regression to break all open episodes.
                tick += (prevTime != Long.MIN_VALUE && (delta < 0 || delta > gapLimit)) ? 2 : 1;
                prevTime = time;

                int depth = stacks.walkInto(samples.stackIdAt(idx), frames);
                if (depth <= 0) {
                    continue;
                }
                if (depth > frames.length) {
                    depth = frames.length;
                }
                int length;
                int[] path;
                if (verdict == null) {
                    path = frames;
                    length = depth;
                } else {
                    length = MethodFilter.applyToStack(verdict, frames, depth, filtered);
                    path = filtered;
                    if (length == 0) {
                        continue;
                    }
                }
                long weight = samples.weightAt(idx);
                for (int f = 0; f < length; f++) {
                    int k = keys.keyOf(path[f]);
                    if (lastTick[k] == tick) {
                        continue;   // Recursive frame on the same sample stack: count once per tick.
                    }
                    if (lastTick[k] == tick - 1) {
                        openWeight[k] += weight;   // Continues the active episode from the previous tick.
                    } else {
                        if (lastTick[k] != 0) {
                            stats.record(k, openWeight[k]);
                            totalEpisodes++;
                        } else {
                            if (touchedCount == touched.length) {
                                touched = Arrays.copyOf(touched, touched.length * 2);
                            }
                            touched[touchedCount++] = k;
                        }
                        openWeight[k] = weight;    // Starts a new episode.
                    }
                    lastTick[k] = tick;
                    stats.countSample(k);
                }
            }
            // Flush open episodes for this thread and reset only touched keys for the next thread.
            for (int i = 0; i < touchedCount; i++) {
                int k = touched[i];
                stats.record(k, openWeight[k]);
                totalEpisodes++;
                lastTick[k] = 0;
                openWeight[k] = 0;
            }
            touchedCount = 0;
        }

        List<MethodOutlier> result = stats.finish(keys, methods, viewFilter);
        result.sort((a, b) -> {
            int cmp = Double.compare(b.outlierFactor(), a.outlierFactor());
            if (cmp != 0) {
                return cmp;
            }
            cmp = Long.compare(b.maxNanos(), a.maxNanos());
            return cmp != 0 ? cmp : Integer.compare(a.key(), b.key());
        });
        if (limit > 0 && result.size() > limit) {
            result = new ArrayList<>(result.subList(0, limit));
        }
        return new Report(interval, interval > 0 ? gapLimit : 0, totalEpisodes, result);
    }

    /**
     * Estimates the typical sampling interval as the median of positive sample weights, remaining
     * robust against large initial or post-pause weights that would skew a mean.
     */
    private long estimateInterval(CpuSampleCursor samples, CallTreeOptions options) {
        int n = samples.size();
        int stride = Math.max(1, n / INTERVAL_SAMPLE_CAP);
        long[] buf = new long[(n + stride - 1) / stride];
        int count = 0;
        for (int i = 0; i < n; i += stride) {
            if (!options.acceptsThread(samples.threadIdAt(i))
                    || !options.acceptsState(samples.threadStateAt(i))) {
                continue;
            }
            long w = samples.weightAt(i);
            if (w > 0) {
                buf[count++] = w;
            }
        }
        if (count == 0) {
            return 0;
        }
        Arrays.sort(buf, 0, count);
        return buf[count / 2];
    }

    /** Buckets sample indices by thread ID via counting sort, preserving within-thread order. */
    private static int[][] groupByThread(CpuSampleCursor samples, CallTreeOptions options, int n) {
        int maxThread = -1;
        for (int i = 0; i < n; i++) {
            int t = samples.threadIdAt(i);
            if (t > maxThread) {
                maxThread = t;
            }
        }
        if (maxThread < 0) {
            return new int[0][];
        }
        int[] counts = new int[maxThread + 1];
        for (int i = 0; i < n; i++) {
            int t = samples.threadIdAt(i);
            if (t < 0 || !options.acceptsThread(t) || !options.acceptsState(samples.threadStateAt(i))) {
                continue;
            }
            counts[t]++;
        }
        int[][] groups = new int[maxThread + 1][];
        for (int t = 0; t <= maxThread; t++) {
            if (counts[t] > 0) {
                groups[t] = new int[counts[t]];
            }
        }
        int[] cursor = new int[maxThread + 1];
        for (int i = 0; i < n; i++) {
            int t = samples.threadIdAt(i);
            if (t < 0 || !options.acceptsThread(t) || !options.acceptsState(samples.threadStateAt(i))) {
                continue;
            }
            groups[t][cursor[t]++] = i;
        }
        return groups;
    }

    /**
     * Sparse per-key accumulator so only observed keys allocate stat slots and histogram buckets.
     */
    private static final class Stats {

        private final int[] indexOfKey;
        private final long interval;
        private int[] keys = new int[64];
        private long[] episodes = new long[64];
        private long[] samples = new long[64];
        private long[] total = new long[64];
        private long[] max = new long[64];
        private long[] min = new long[64];
        private long[] histogram = new long[64 * BUCKETS];
        private int count;

        Stats(int keySpace, long interval) {
            this.indexOfKey = new int[keySpace];
            Arrays.fill(this.indexOfKey, -1);
            this.interval = Math.max(1, interval);
        }

        private int slot(int key) {
            int i = indexOfKey[key];
            if (i >= 0) {
                return i;
            }
            if (count == keys.length) {
                int cap = keys.length * 2;
                keys = Arrays.copyOf(keys, cap);
                episodes = Arrays.copyOf(episodes, cap);
                samples = Arrays.copyOf(samples, cap);
                total = Arrays.copyOf(total, cap);
                max = Arrays.copyOf(max, cap);
                min = Arrays.copyOf(min, cap);
                histogram = Arrays.copyOf(histogram, cap * BUCKETS);
            }
            i = count++;
            indexOfKey[key] = i;
            keys[i] = key;
            min[i] = Long.MAX_VALUE;
            return i;
        }

        void countSample(int key) {
            // Resolve slot before indexing samples: Java evaluates the array reference before the
            // index expression, and slot(key) may reallocate samples when growing capacity.
            int i = slot(key);
            samples[i]++;
        }

        void record(int key, long duration) {
            int i = slot(key);
            episodes[i]++;
            total[i] += duration;
            if (duration > max[i]) {
                max[i] = duration;
            }
            if (duration < min[i]) {
                min[i] = duration;
            }
            histogram[i * BUCKETS + bucketOf(duration)]++;
        }

        /** Bucket {@code i} covers {@code [2^i * interval, 2^(i+1) * interval)}, clamped at last bucket. */
        private int bucketOf(long duration) {
            long ratio = Math.max(1, duration / interval);
            int b = 63 - Long.numberOfLeadingZeros(ratio);
            return Math.min(BUCKETS - 1, Math.max(0, b));
        }

        List<MethodOutlier> finish(CallTreeBuilder.KeyMapper keyMapper, MethodTable methodTable,
                                   ViewFilter viewFilter) {
            List<MethodOutlier> out = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                if (episodes[i] == 0) {
                    continue;
                }
                String label = keyMapper.labelOf(methodTable, keys[i]);
                if (!viewFilter.matches(label)) {
                    continue;
                }
                double mean = (double) total[i] / episodes[i];
                double factor = mean > 0 ? (max[i] - mean) / mean : 0;
                out.add(new MethodOutlier(keys[i], label, episodes[i], samples[i], total[i],
                        max[i], min[i] == Long.MAX_VALUE ? 0 : min[i], mean, factor,
                        Arrays.copyOfRange(histogram, i * BUCKETS, i * BUCKETS + BUCKETS)));
            }
            return out;
        }
    }
}
