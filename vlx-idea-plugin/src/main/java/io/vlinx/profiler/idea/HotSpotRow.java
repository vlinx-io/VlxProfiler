package io.vlinx.profiler.idea;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * A single row in the Hot Spots table.
 *
 * <p>Fields map directly to the columns of {@code vlx export --view hotspots --format csv}:
 * {@code rank,method,self_time_ns,total_time_ns,sample_count,self_percent,total_percent}.
 *
 * @param rank        1-based rank
 * @param method      fully qualified method label, e.g. {@code com.example.Foo.bar()}
 * @param selfNanos   self time in nanoseconds
 * @param totalNanos  total time in nanoseconds
 * @param samples     number of sampled stacks containing this method
 * @param selfPercent self time percentage (already scaled to 0..100)
 */
public record HotSpotRow(int rank, @NotNull String method, long selfNanos, long totalNanos,
                         long samples, double selfPercent) {

    /** Declaring class name such as {@code com.example.Foo}, or {@code null} if unrecognized. */
    public @Nullable String className() {
        int paren = method.indexOf('(');
        String head = paren < 0 ? method : method.substring(0, paren);
        int dot = head.lastIndexOf('.');
        return dot <= 0 ? null : head.substring(0, dot);
    }

    /** Method name such as {@code bar} (or {@code <init>} for constructors), or {@code null} if unrecognized. */
    public @Nullable String methodName() {
        int paren = method.indexOf('(');
        String head = paren < 0 ? method : method.substring(0, paren);
        int dot = head.lastIndexOf('.');
        return dot < 0 || dot + 1 >= head.length() ? null : head.substring(dot + 1);
    }

    /** Human-readable self time string. */
    public @NotNull String selfTimeText() {
        return humanNanos(selfNanos);
    }

    static String humanNanos(long nanos) {
        if (nanos < 1000) {
            return nanos + " ns";
        }
        if (nanos < 1000_000) {
            return String.format("%.1f µs", nanos / 1000.0);
        }
        if (nanos < 1000_000_000L) {
            return String.format("%.1f ms", nanos / 1000_000.0);
        }
        return String.format("%.2f s", nanos / 1000_000_000.0);
    }
}
