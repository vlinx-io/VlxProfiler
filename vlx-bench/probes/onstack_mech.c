/*
 * Distinguish between two possible kernel implementations of SS_ONSTACK: does the kernel
 * set a sticky flag upon entering a signal handler, or does it compare the current stack
 * pointer against the alternate signal stack range on demand?
 * Install a handler without SA_ONSTACK -- it executes inside a signal handler, but on the
 * normal thread stack. If ss_flags reports 0 there, SS_ONSTACK is computed from SP.
 */
#define _GNU_SOURCE
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static uintptr_t alt_lo, alt_hi;
static volatile int flags_no_onstack = -1, on_alt_no_onstack = -1;
static volatile int flags_with_onstack = -1, on_alt_with_onstack = -1;

static void h_plain(int s, siginfo_t *i, void *u) {
    (void)s; (void)i; (void)u;
    int local; uintptr_t sp = (uintptr_t)&local;
    on_alt_no_onstack = (sp >= alt_lo && sp < alt_hi);
    stack_t c; memset(&c, 0, sizeof c);
    sigaltstack(NULL, &c);
    flags_no_onstack = c.ss_flags;
}
static void h_onstack(int s, siginfo_t *i, void *u) {
    (void)s; (void)i; (void)u;
    int local; uintptr_t sp = (uintptr_t)&local;
    on_alt_with_onstack = (sp >= alt_lo && sp < alt_hi);
    stack_t c; memset(&c, 0, sizeof c);
    sigaltstack(NULL, &c);
    flags_with_onstack = c.ss_flags;
}

int main(void) {
    size_t sz = 64 * 1024;
    char *m = malloc(sz);
    stack_t ss = { .ss_sp = m, .ss_size = sz, .ss_flags = 0 };
    sigaltstack(&ss, NULL);
    alt_lo = (uintptr_t)m; alt_hi = alt_lo + sz;

    struct sigaction sa;
    memset(&sa, 0, sizeof sa);
    sigemptyset(&sa.sa_mask);

    sa.sa_sigaction = h_plain; sa.sa_flags = SA_SIGINFO;           /* without SA_ONSTACK */
    sigaction(SIGUSR1, &sa, NULL);
    sa.sa_sigaction = h_onstack; sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
    sigaction(SIGUSR2, &sa, NULL);

    raise(SIGUSR1);
    raise(SIGUSR2);

    printf("Inside handler without SA_ONSTACK: ss_flags=%d  sp_in_altstack=%d\n",
           flags_no_onstack, on_alt_no_onstack);
    printf("Inside handler with    SA_ONSTACK: ss_flags=%d  sp_in_altstack=%d\n",
           flags_with_onstack, on_alt_with_onstack);
    printf("Conclusion: %s\n",
           (flags_no_onstack == 0 && flags_with_onstack == SS_ONSTACK)
             ? "SS_ONSTACK is computed from current SP, not a sticky handler-entry flag"
             : "appears to be a sticky flag");
    return 0;
}
