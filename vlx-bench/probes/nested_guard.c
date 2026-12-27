/*
 * Standalone reproduction (no JVM needed) of a sampling signal arriving inside
 * another party's SIGSEGV handler.
 *
 * Scenario: HotSpot catches SIGSEGV for stack-overflow detection. When a stack
 * overflows, the thread enters HotSpot's SIGSEGV handler, during which the kernel
 * blocks SIGSEGV (unless SA_NODEFER is set). Meanwhile SIGPROF for CPU sampling is
 * not blocked and can still be delivered. If the sampler then unwinds the stack while
 * SIGSEGV is blocked and touches an invalid address, the resulting synchronous SIGSEGV
 * cannot be delivered to our fault handler: when a synchronous fault signal is blocked,
 * the kernel terminates the process immediately with the default action before even
 * writing an hs_err log.
 *
 * Corresponds to InstallFaultHandler() in vlx-agent-native/src/sampler_signal.cpp.
 *
 * Build: gcc -O0 -g -o nested_guard nested_guard.c -lpthread
 * Usage:
 *   ./nested_guard        unpatched: empty sa_mask on SIGSEGV handler -- crashes
 *   ./nested_guard fix    add SIGPROF to SIGSEGV handler's sa_mask -- survives
 */
#define _GNU_SOURCE
#include <pthread.h>
#include <setjmp.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static int use_fix = 0;

static sigjmp_buf walk_jb;                 /* sampler jump guard */
static sigjmp_buf host_jb;                 /* simulates HotSpot redirecting control flow */
static volatile sig_atomic_t walk_active = 0;
static volatile sig_atomic_t rescued = 0;
static volatile sig_atomic_t prof_entries = 0;

static void print_mask(const char *where) {
    sigset_t cur;
    pthread_sigmask(SIG_BLOCK, NULL, &cur);
    printf("  [%s] SIGSEGV %s, SIGPROF %s\n", where,
           sigismember(&cur, SIGSEGV) ? "blocked" : "unblocked",
           sigismember(&cur, SIGPROF) ? "blocked" : "unblocked");
    fflush(stdout);
}

/*
 * Act as the chained previous handler, simulating HotSpot handling a stack overflow:
 * it runs while SIGSEGV remains blocked by the kernel, then redirects execution elsewhere
 * (HotSpot rewrites ucontext PC to a StackOverflowError stub; here siglongjmp achieves
 * the same effect without re-executing the faulting instruction in an infinite loop).
 */
static void pretend_hotspot_handler(void) {
    print_mask("after chaining to previous handler");
    /* Sampling timer fires right inside this window */
    pthread_kill(pthread_self(), SIGPROF);
    siglongjmp(host_jb, 1);
}

static void segv_handler(int sig, siginfo_t *info, void *uc) {
    (void)sig; (void)info; (void)uc;
    if (walk_active) {
        walk_active = 0;
        rescued++;
        siglongjmp(walk_jb, 1);
    }
    pretend_hotspot_handler();
}

/* Sampling handler: mirrors the structure of ProtectedCallTrace */
static void prof_handler(int sig, siginfo_t *info, void *uc) {
    (void)sig; (void)info; (void)uc;
    prof_entries++;
    print_mask("on entering prof_handler");

    if (sigsetjmp(walk_jb, 1) != 0) {
        walk_active = 0;
        return;
    }
    walk_active = 1;
    volatile char *bad = (volatile char *)0x18;   /* deliberate bad read simulating fault during stack walk */
    volatile char sink = *bad;
    (void)sink;
    walk_active = 0;
}

int main(int argc, char **argv) {
    if (argc > 1 && strcmp(argv[1], "fix") == 0) use_fix = 1;
    printf("=== Mode: %s ===\n",
           use_fix ? "SIGPROF added to SIGSEGV handler sa_mask"
                   : "unpatched, empty sa_mask on SIGSEGV handler");

    size_t sz = (size_t)SIGSTKSZ * 4;
    stack_t ss;
    ss.ss_sp = malloc(sz);
    ss.ss_size = sz;
    ss.ss_flags = 0;
    sigaltstack(&ss, NULL);

    struct sigaction sa;
    memset(&sa, 0, sizeof sa);
    sa.sa_sigaction = segv_handler;
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK | SA_RESTART;
    sigemptyset(&sa.sa_mask);
    if (use_fix) sigaddset(&sa.sa_mask, SIGPROF);
    sigaction(SIGSEGV, &sa, NULL);

    memset(&sa, 0, sizeof sa);
    sa.sa_sigaction = prof_handler;
    sa.sa_flags = SA_SIGINFO | SA_RESTART;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGPROF, &sa, NULL);

    printf("1. Standalone sanity check: verify jump guard works on its own\n");
    prof_handler(SIGPROF, NULL, NULL);
    printf("  rescued %d time(s); jump guard works\n\n", (int)rescued);

    printf("2. Nested case: trigger a non-sampler SIGSEGV and deliver SIGPROF while chained\n");
    fflush(stdout);
    if (sigsetjmp(host_jb, 1) == 0) {
        walk_active = 0;                             /* this SIGSEGV does not belong to our stack walk */
        volatile char *p = (volatile char *)0x2000;
        volatile char sink = *p;
        (void)sink;
    }

    printf("\nSurvived: prof_handler entered %d time(s), total rescues %d\n",
           (int)prof_entries, (int)rescued);
    return 0;
}
