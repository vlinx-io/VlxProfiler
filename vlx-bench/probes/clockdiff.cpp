// Check whether std::chrono::steady_clock and clock_gettime(CLOCK_MONOTONIC) share
// the same epoch. The NanoTime() comment in profiler.cpp notes a ~9.4 s offset on
// macOS while Linux had not been measured yet.
#include <time.h>

#include <chrono>
#include <cstdint>
#include <cstdio>

static int64_t mono_ns() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}
static int64_t steady_ns() {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(
               std::chrono::steady_clock::now().time_since_epoch())
        .count();
}
#ifdef CLOCK_MONOTONIC_RAW
static int64_t raw_ns() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC_RAW, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}
#endif

int main() {
    // Bracket steady_clock between two CLOCK_MONOTONIC reads across 3 rounds to check stability.
    for (int i = 0; i < 3; i++) {
        int64_t a = mono_ns();
        int64_t b = steady_ns();
        int64_t c = mono_ns();
        int64_t mid = (a + c) / 2;
        printf("Round %d CLOCK_MONOTONIC=%lld  steady_clock=%lld  diff=%.6f s\n", i + 1,
               (long long)mid, (long long)b, (double)(b - mid) / 1e9);
    }
#ifdef CLOCK_MONOTONIC_RAW
    printf("CLOCK_MONOTONIC vs CLOCK_MONOTONIC_RAW diff = %.6f s\n",
           (double)(raw_ns() - mono_ns()) / 1e9);
#endif
    // Reported clock resolution
    struct timespec res;
    clock_getres(CLOCK_MONOTONIC, &res);
    printf("clock_getres(CLOCK_MONOTONIC) = %lld s %ld ns\n", (long long)res.tv_sec,
           (long)res.tv_nsec);
    printf("steady_clock::is_steady=%d  period=%lld/%lld\n",
           (int)std::chrono::steady_clock::is_steady,
           (long long)std::chrono::steady_clock::period::num,
           (long long)std::chrono::steady_clock::period::den);

    // Sample 10,000 back-to-back timestamps to find the smallest non-zero increment
    // (the effective observable clock granularity).
    int64_t prev = mono_ns(), min_step = INT64_MAX;
    for (int i = 0; i < 10000; i++) {
        int64_t now = mono_ns();
        int64_t d = now - prev;
        if (d > 0 && d < min_step) min_step = d;
        prev = now;
    }
    printf("10000 consecutive clock_gettime calls, min non-zero step = %lld ns\n", (long long)min_step);
    return 0;
}
