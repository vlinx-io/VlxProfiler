package com.example.shop;

/**
 * CPU hot spot for this fixture.
 *
 * <p>Periodically performs orders of magnitude more work than a typical call.
 * This is designed for the Outliers view: its average duration is fast and its
 * total time does not rank near the top of Hot Spots, yet the slowest invocation
 * is orders of magnitude slower than normal—the classic "fast on average,
 * occasionally stalls" pattern that sampling profilers most easily miss.
 */
public final class PriceCalculator {

    private long calls;

    public long compute(long request) {
        calls++;
        // One in every 4,000 invocations runs 40,000 rounds (~60 ms).
        // This large multiplier is intentional: with millisecond-scale sampling intervals,
        // a call that is only tens of microseconds slower will not show up in samples.
        // It must span several sampling periods for the Outliers view to capture it,
        // illustrating a core sampling limitation: calls shorter than the sampling interval
        // are rarely captured.
        boolean slow = calls % 4000 == 0;
        int rounds = slow ? 40000 : 1;
        long total = 0;
        for (int r = 0; r < rounds; r++) {
            total += fib(18);
        }
        return total;
    }

    /** Recursive Fibonacci. The call depth is sufficient to produce a self-loop in the Call Graph. */
    private long fib(int n) {
        return n < 2 ? n : fib(n - 1) + fib(n - 2);
    }
}
