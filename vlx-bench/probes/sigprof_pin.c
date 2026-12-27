// Minimal reproduction of sampling signals getting pinned to a single thread.
//
// Question answered by this probe: does calling siglongjmp inside a SIGPROF handler cause
// all subsequent SIGPROF deliveries to be routed to that same thread?
//
// Background: CPU signal sampling uses setitimer(ITIMER_PROF) to deliver SIGPROF based on
// process CPU time; the kernel picks an active thread and normally distributes signals across
// busy threads. When stack unwinding hits an invalid address, the jump guard exits the handler
// via siglongjmp -- and whether siglongjmp restores the signal mask is controlled by the
// second argument to sigsetjmp: 1 restores it (invoking sigprocmask), 0 skips restoring it.
//
// Finding on macOS ARM64: **passing 1 pins all subsequent signals to a single thread;
// passing 0 does not.** The single sigprocmask call is the only difference. Once pinned,
// every sample lands on that one thread while all other busy threads receive none.
//
// Build and run:
//   cc -O2 -pthread -o sigprof_pin sigprof_pin.c
//   ./sigprof_pin savemask     restore signal mask on jump (legacy behavior)
//   ./sigprof_pin nomask       do not restore signal mask on jump
//   ./sigprof_pin nojump       never jump (control baseline)
//
// Check the summary table at the end: normally every worker thread receives roughly the same
// order of magnitude of signals; when pinned, one thread takes almost all of them and the rest
// drop near zero.

#include <pthread.h>
#include <setjmp.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/time.h>
#include <unistd.h>

#define WORKERS 8
#define RUN_SECONDS 6
// Jump out of the handler once every JUMP_EVERY signals to simulate a rescued unwind fault.
#define JUMP_EVERY 20

enum Mode { MODE_SAVEMASK, MODE_NOMASK, MODE_NOJUMP };
static enum Mode g_mode = MODE_SAVEMASK;

static volatile sig_atomic_t g_running = 1;
static _Atomic long g_total_signals = 0;
static _Atomic long g_jumps = 0;

// Per-worker signal hit counter.
static _Atomic long g_hits[WORKERS + 1];   // last slot counts main and any non-worker threads
static pthread_key_t g_slot_key;

// Thread-local jump buffer used inside the signal handler, pinned to initial-exec like the agent:
// dynamic TLS allocates via malloc on first access, which would deadlock if the signal interrupted malloc.
#define PROBE_TLS __thread __attribute__((tls_model("initial-exec")))
static PROBE_TLS sigjmp_buf tl_jump;
static PROBE_TLS volatile sig_atomic_t tl_in_window = 0;

static int slot_of_current(void) {
    void *raw = pthread_getspecific(g_slot_key);
    if (raw == NULL) return WORKERS;
    return (int)((long)raw - 1);
}

static void on_sigprof(int signum, siginfo_t *info, void *ucontext) {
    (void)signum;
    (void)info;
    (void)ucontext;
    int slot = slot_of_current();
    atomic_fetch_add(&g_hits[slot], 1);
    long n = atomic_fetch_add(&g_total_signals, 1);

    if (g_mode == MODE_NOJUMP) return;
    if (n % JUMP_EVERY != 0) return;

    // Simulate unwinding rescued mid-walk by the jump guard: enter the window and longjmp out.
    if (sigsetjmp(tl_jump, g_mode == MODE_SAVEMASK ? 1 : 0) != 0) {
        tl_in_window = 0;
        atomic_fetch_add(&g_jumps, 1);
        return;
    }
    tl_in_window = 1;
    siglongjmp(tl_jump, 1);
}

static void *worker(void *arg) {
    long index = (long)arg;
    pthread_setspecific(g_slot_key, (void *)(index + 1));
    char name[32];
    snprintf(name, sizeof(name), "worker-%ld", index);
    pthread_setname_np(name);

    volatile double acc = 1.0;
    while (g_running) {
        for (int i = 0; i < 200000; i++) {
            acc = acc * 1.0000001 + 0.5;
            if (acc > 1e30) acc = 1.0;
        }
    }
    return NULL;
}

int main(int argc, char **argv) {
    const char *mode_text = argc > 1 ? argv[1] : "savemask";
    if (strcmp(mode_text, "nomask") == 0) {
        g_mode = MODE_NOMASK;
    } else if (strcmp(mode_text, "nojump") == 0) {
        g_mode = MODE_NOJUMP;
    } else if (strcmp(mode_text, "savemask") != 0) {
        fprintf(stderr, "Usage: %s savemask|nomask|nojump\n", argv[0]);
        return 2;
    }

    printf("=== Mode: %s ===\n", mode_text);
    printf("Workers: %d, duration: %ds, jump every %d signals\n",
           WORKERS, RUN_SECONDS, JUMP_EVERY);

    pthread_key_create(&g_slot_key, NULL);

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = on_sigprof;
    sa.sa_flags = SA_SIGINFO | SA_RESTART;
    sigemptyset(&sa.sa_mask);
    if (sigaction(SIGPROF, &sa, NULL) != 0) {
        perror("sigaction");
        return 1;
    }

    pthread_t threads[WORKERS];
    for (long i = 0; i < WORKERS; i++) {
        pthread_create(&threads[i], NULL, worker, (void *)i);
    }

    struct itimerval timer;
    timer.it_interval.tv_sec = 0;
    timer.it_interval.tv_usec = 10000;   // 10 ms
    timer.it_value = timer.it_interval;
    if (setitimer(ITIMER_PROF, &timer, NULL) != 0) {
        perror("setitimer");
        return 1;
    }

    sleep(RUN_SECONDS);

    memset(&timer, 0, sizeof(timer));
    setitimer(ITIMER_PROF, &timer, NULL);
    g_running = 0;
    for (int i = 0; i < WORKERS; i++) {
        pthread_join(threads[i], NULL);
    }

    long total = atomic_load(&g_total_signals);
    printf("Total signals: %ld, jumps: %ld\n", total, atomic_load(&g_jumps));
    printf("%-12s %10s %8s\n", "Thread", "Signals", "Share");
    int busy = 0;
    for (int i = 0; i < WORKERS; i++) {
        long h = atomic_load(&g_hits[i]);
        if (h > 0) busy++;
        printf("worker-%-5d %10ld %7.1f%%\n", i, h,
               total > 0 ? 100.0 * (double)h / (double)total : 0.0);
    }
    long other = atomic_load(&g_hits[WORKERS]);
    printf("%-12s %10ld %7.1f%%\n", "other", other,
           total > 0 ? 100.0 * (double)other / (double)total : 0.0);
    printf("Workers receiving signals: %d / %d\n", busy, WORKERS);
    return 0;
}
