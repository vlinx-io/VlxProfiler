/*
 * Test whether the kernel's SS_ONSTACK ("currently on alternate signal stack") flag
 * remains set after siglongjmp out of a signal handler, and whether subsequent signals
 * still switch onto the alternate stack. Corresponds to RearmAltStack() in sampler_signal.cpp.
 *
 * Build: gcc -O0 -g -o altstack_probe altstack_probe.c -lpthread
 * Usage: ./altstack_probe [rearm|norearm]
 */
#define _GNU_SOURCE
#include <errno.h>
#include <pthread.h>
#include <setjmp.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#ifdef __GLIBC__
#include <gnu/libc-version.h>
#define LIBC_VERSION gnu_get_libc_version()
#else
#define LIBC_VERSION "non-glibc"
#endif

static int do_rearm = 1;

static __thread sigjmp_buf jb;
static __thread volatile sig_atomic_t active = 0;
static __thread uintptr_t alt_lo = 0, alt_hi = 0;
static __thread const char *who = "main";

/* Observations captured inside the signal handler */
static __thread volatile int h_ss_flags;
static __thread volatile int h_on_alt_by_sp;

static const char *flags_str(int f, char *buf, size_t n) {
    if (f == -999) { snprintf(buf, n, "read_failed"); return buf; }
    snprintf(buf, n, "%d(%s%s%s)", f,
             (f & SS_ONSTACK) ? "SS_ONSTACK" : "",
             (f & SS_DISABLE) ? "SS_DISABLE" : "",
             (f & (SS_ONSTACK | SS_DISABLE)) ? "" : "clear");
    return buf;
}

static void handler(int sig, siginfo_t *info, void *uc) {
    (void)sig; (void)info; (void)uc;
    int local;
    uintptr_t sp = (uintptr_t)&local;
    h_on_alt_by_sp = (sp >= alt_lo && sp < alt_hi);

    stack_t cur;
    memset(&cur, 0, sizeof(cur));
    if (sigaltstack(NULL, &cur) == 0) h_ss_flags = cur.ss_flags;
    else h_ss_flags = -999;

    if (active) {
        active = 0;
        siglongjmp(jb, 1);
    }
    _exit(97);
}

/* Replicate RearmAltStack() from sampler_signal.cpp, recording errno as well */
static void rearm_altstack(int *out_rc, int *out_errno, int *out_flags_before) {
    stack_t cur;
    memset(&cur, 0, sizeof(cur));
    *out_rc = -1; *out_errno = 0; *out_flags_before = -999;
    if (sigaltstack(NULL, &cur) != 0) return;
    *out_flags_before = cur.ss_flags;
    if ((cur.ss_flags & SS_ONSTACK) == 0) { *out_rc = 1; return; } /* 1 = early return, no rearm needed */
    cur.ss_flags = 0;
    errno = 0;
    *out_rc = sigaltstack(&cur, NULL);
    *out_errno = errno;
}

static void run_rounds(int rounds) {
    char b1[64], b2[64], b3[64];
    for (int i = 1; i <= rounds; i++) {
        int reason = sigsetjmp(jb, 1);
        if (reason == 0) {
            active = 1;
            volatile char *p = (volatile char *)0x18;
            volatile char sink = *p;   /* Deliberate invalid pointer dereference */
            (void)sink;
            active = 0;
            printf("[%s] round %d: SIGSEGV was not triggered?\n", who, i);
            continue;
        }
        active = 0;
        stack_t after;
        memset(&after, 0, sizeof(after));
        int after_flags = (sigaltstack(NULL, &after) == 0) ? after.ss_flags : -999;

        printf("[%-6s] round %d | in handler: ss_flags=%-20s sp_on_altstack=%d | after siglongjmp: ss_flags=%-20s",
               who, i, flags_str(h_ss_flags, b1, sizeof b1), h_on_alt_by_sp,
               flags_str(after_flags, b2, sizeof b2));

        if (do_rearm) {
            int rc, err, fb;
            rearm_altstack(&rc, &err, &fb);
            printf(" | rearm: before=%s rc=%d errno=%d(%s)",
                   flags_str(fb, b3, sizeof b3), rc, err, err ? strerror(err) : "-");
        }
        printf("\n");
        fflush(stdout);
    }
}

static void setup_thread(const char *name) {
    who = name;
    size_t sz = (size_t)SIGSTKSZ * 4;
    char *altmem = malloc(sz);
    stack_t ss;
    ss.ss_sp = altmem;
    ss.ss_size = sz;
    ss.ss_flags = 0;
    if (sigaltstack(&ss, NULL) != 0) { perror("sigaltstack"); exit(1); }
    alt_lo = (uintptr_t)altmem;
    alt_hi = alt_lo + sz;
    printf("[%-6s] altstack range [%p, %p) size %zu\n", name, (void*)alt_lo, (void*)alt_hi, sz);
}

static void *thread_main(void *arg) {
    (void)arg;
    setup_thread("worker");
    run_rounds(5);
    return NULL;
}

int main(int argc, char **argv) {
    if (argc > 1 && strcmp(argv[1], "norearm") == 0) do_rearm = 0;
    printf("=== libc %s | mode: %s ===\n", LIBC_VERSION,
           do_rearm ? "with RearmAltStack" : "no rearm");

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = handler;
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK | SA_RESTART;
    sigemptyset(&sa.sa_mask);
    if (sigaction(SIGSEGV, &sa, NULL) != 0) { perror("sigaction"); return 1; }
    if (sigaction(SIGBUS, &sa, NULL) != 0) { perror("sigaction"); return 1; }

    setup_thread("main");
    run_rounds(5);

    pthread_t t;
    pthread_create(&t, NULL, thread_main, NULL);
    pthread_join(t, NULL);
    printf("=== done ===\n");
    return 0;
}
