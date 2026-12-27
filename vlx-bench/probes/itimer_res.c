/*
 * Measure the effective sampling resolution achievable with ITIMER_PROF.
 * The agent's interval= option maps directly to setitimer, and the requested interval
 * is not necessarily what the kernel delivers -- CPU time accounting advances at the
 * kernel's own tick granularity.
 *
 * Approach: configure an interval, burn N full seconds of CPU time, and count how many
 * SIGPROF signals arrive. Ideal count = burned CPU seconds / interval.
 */
#define _GNU_SOURCE
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>

static volatile sig_atomic_t hits;
static void on_prof(int s) { (void)s; hits++; }

static double cpu_now(void) {
    struct timespec ts;
    clock_gettime(CLOCK_PROCESS_CPUTIME_ID, &ts);
    return ts.tv_sec + ts.tv_nsec / 1e9;
}

static void measure(long usec, double burn_seconds) {
    hits = 0;
    struct itimerval t;
    t.it_interval.tv_sec = usec / 1000000;
    t.it_interval.tv_usec = usec % 1000000;
    t.it_value = t.it_interval;
    if (setitimer(ITIMER_PROF, &t, NULL) != 0) { perror("setitimer"); return; }

    /* Read back the interval actually accepted by the kernel */
    struct itimerval got;
    memset(&got, 0, sizeof got);
    getitimer(ITIMER_PROF, &got);

    double start = cpu_now();
    volatile uint64_t x = 0;
    while (cpu_now() - start < burn_seconds) {
        for (int i = 0; i < 20000; i++) x += i * 3u + (x >> 3);
    }
    double burned = cpu_now() - start;

    memset(&t, 0, sizeof t);
    setitimer(ITIMER_PROF, &t, NULL);

    int n = hits;
    double ideal = burned / (usec / 1e6);
    printf("requested %7ld us | kernel %7ld us | burned %.2f CPU s | signals %5d | "
           "ideal %6.0f | actual/ideal %.2f | effective avg %7.0f us\n",
           usec, (long)(got.it_interval.tv_sec * 1000000 + got.it_interval.tv_usec),
           burned, n, ideal, n / ideal, n ? burned * 1e6 / n : 0.0);
    fflush(stdout);
}

int main(void) {
    struct sigaction sa;
    memset(&sa, 0, sizeof sa);
    sa.sa_handler = on_prof;
    sa.sa_flags = SA_RESTART;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGPROF, &sa, NULL);

    printf("CLK_TCK ticks per second = %ld\n", sysconf(_SC_CLK_TCK));
    measure(100, 3.0);    /* 0.1 ms */
    measure(1000, 3.0);   /* 1 ms */
    measure(4000, 3.0);   /* 4 ms */
    measure(10000, 3.0);  /* 10 ms, agent default */
    measure(20000, 3.0);  /* 20 ms */
    return 0;
}
