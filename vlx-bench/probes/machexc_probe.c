// Probe: redirect a faulting thread's PC to a recovery trampoline via a thread-level Mach
// exception port on macOS to test whether the kernel adopts the reply state, what happens when
// a task-level exception port is already occupied in the process, and how much overhead this
// layer adds.
//
// macOS only. Messages are dispatched through MIG-generated mach_exc_server rather than
// hand-rolled message layouts.
//
// Build (generate mach_exc server stubs with mig first):
//   SDK=$(xcrun --show-sdk-path)
//   mig -user mach_excUser.c -server mach_excServer.c \\
//       -header mach_exc.h -sheader mach_excServer.h $SDK/usr/include/mach/mach_exc.defs
//   cc -O0 -g -I. -o machexc_probe machexc_probe.c mach_excServer.c -lpthread
//
// Usage: machexc_probe <guard|null|wild|bench> [fail]
//   guard -- read the guard page below the current thread's stack
//   null  -- read 0x18, simulating dereferencing null compiled-frame metadata
//   wild  -- read an unmapped high address
//   bench -- repeatedly fault on 0x18 and recover, measuring microseconds per fault
//            (set iteration count via VLX_BENCH_ITERS)
//   fail  -- make the thread-level exception handler always return KERN_FAILURE to observe
//            how non-owned faults propagate
//
// Environment variables:
//   VLX_NOMACH=1        skip installing the thread-level port; keep only the BSD signal handler
//                       as a baseline comparison
//   VLX_ONMAIN=1        trigger the fault on the main thread (default runs on a pthread,
//                       matching Java threads)
//   VLX_BENCH_ITERS=N   number of iterations in bench mode (default 20000)
//   VLX_TASK_HANDLER=   also install a task-level EXC_BAD_ACCESS port to simulate an existing
//                       debugger, crash reporter, or another agent in the process:
//                         claim   -- reply KERN_SUCCESS ("handled")
//                         decline -- reply KERN_FAILURE ("not mine")
//   VLX_PERTURB=...     deliberately corrupt one field of the reply message to identify which
//                       fields determine whether the kernel adopts the state:
//                       ndr / bits / local / id / noflavor

#include <mach/mach.h>
#include <mach/mach_init.h>
#include <mach/mach_port.h>
#include <mach/task.h>
#include <mach/thread_act.h>
#include <mach/thread_status.h>
#include <mach/exception_types.h>
#include <pthread.h>
#include <setjmp.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <time.h>

#include "mach_exc.h"
#include "mach_excServer.h"

#define TLS __attribute__((tls_model("initial-exec"))) __thread

static TLS sigjmp_buf tl_jump;
static TLS volatile int tl_active;
static TLS volatile uintptr_t tl_safe_sp;
static TLS volatile int tl_reason;

static mach_port_t g_exc_port = MACH_PORT_NULL;
static volatile int g_catch_calls = 0;
static int g_force_fail = 0;  // 1 = always return KERN_FAILURE in catch to test non-owned fault propagation
static int g_in_bench = 0;    // 1 = running BenchLoop (disable 200-call retry abort)
static volatile int g_bsd_hits = 0;

// ---- Task-level exception port. Simulates another party in the process (debugger, crash
//      reporter, or another agent) already holding EXC_BAD_ACCESS, to observe its interaction
//      with our thread-level exception port. ----
static mach_port_t g_task_port = MACH_PORT_NULL;
static const char* g_task_mode = NULL;   // "claim" returns KERN_SUCCESS, "decline" returns KERN_FAILURE
static volatile int g_task_hits = 0;
static volatile uint64_t g_last_pc = 0;
static volatile uint64_t g_last_addr = 0;

// Recovery entry point. The exception handler redirects PC here; it runs on the faulting thread and jumps out via TLS jmp_buf.
__attribute__((noinline)) static void RecoveryTrampoline(void) {
    tl_active = 0;
    siglongjmp(tl_jump, tl_reason ? tl_reason : 1);
}

// ---- Three catch_ callbacks required by MIG ----

kern_return_t catch_mach_exception_raise(mach_port_t exception_port, mach_port_t thread,
                                         mach_port_t task, exception_type_t exception,
                                         mach_exception_data_t code,
                                         mach_msg_type_number_t codeCnt) {
    (void)exception_port; (void)thread; (void)task; (void)exception; (void)code; (void)codeCnt;
    fprintf(stderr, "[server] received raise (unexpected path)\n");
    return KERN_FAILURE;
}

kern_return_t catch_mach_exception_raise_state(mach_port_t exception_port,
                                               exception_type_t exception,
                                               const mach_exception_data_t code,
                                               mach_msg_type_number_t codeCnt, int* flavor,
                                               const thread_state_t old_state,
                                               mach_msg_type_number_t old_stateCnt,
                                               thread_state_t new_state,
                                               mach_msg_type_number_t* new_stateCnt) {
    (void)exception_port; (void)exception; (void)code; (void)codeCnt; (void)flavor;
    (void)old_state; (void)old_stateCnt; (void)new_state; (void)new_stateCnt;
    fprintf(stderr, "[server] received raise_state (unexpected path)\n");
    return KERN_FAILURE;
}

kern_return_t catch_mach_exception_raise_state_identity(
    mach_port_t exception_port, mach_port_t thread, mach_port_t task,
    exception_type_t exception, mach_exception_data_t code, mach_msg_type_number_t codeCnt,
    int* flavor, thread_state_t old_state, mach_msg_type_number_t old_stateCnt,
    thread_state_t new_state, mach_msg_type_number_t* new_stateCnt) {
    (void)exception_port; (void)task;

    g_catch_calls++;

    if (g_force_fail) {
        if (g_catch_calls <= 3) {
            fprintf(stderr, "[server] call #%d | deliberately returning KERN_FAILURE\n", g_catch_calls);
        }
        if (g_catch_calls == 200 && !g_in_bench) {
            fprintf(stderr, "[server] delivered 200 times; detected infinite retry\n");
            fprintf(stderr, "Result: KERN_FAILURE causes infinite retry\n");
            _exit(3);
        }
        mach_port_deallocate(mach_task_self(), thread);
        return KERN_FAILURE;
    }

    if (*flavor != ARM_THREAD_STATE64 || old_stateCnt != ARM_THREAD_STATE64_COUNT) {
        fprintf(stderr, "[server] flavor=%d cnt=%u is not ARM_THREAD_STATE64, aborting\n", *flavor,
                old_stateCnt);
        // MIG acquired a send right for thread when receiving the message; deallocate it to avoid leaking
        mach_port_deallocate(mach_task_self(), thread);
        return KERN_FAILURE;
    }

    arm_thread_state64_t* os = (arm_thread_state64_t*)old_state;
    arm_thread_state64_t* ns = (arm_thread_state64_t*)new_state;
    memcpy(ns, os, sizeof(*os));

    uint64_t pc = (uint64_t)arm_thread_state64_get_pc(*os);
    uint64_t sp = (uint64_t)arm_thread_state64_get_sp(*os);
    g_last_pc = pc;
    g_last_addr = codeCnt >= 2 ? (uint64_t)code[1] : 0;

    fprintf(stderr,
            "[server] call #%d | exception=%d codeCnt=%u code0=%lld code1=0x%llx | pc=0x%llx "
            "sp=0x%llx\n",
            g_catch_calls, exception, codeCnt, (long long)code[0],
            (unsigned long long)g_last_addr, (unsigned long long)pc, (unsigned long long)sp);

    // Redirect PC to the recovery trampoline. When guarding stack overflow into a guard page,
    // SP can also be positioned 512 bytes below the saved pre-call SP so the trampoline has stack space.
    arm_thread_state64_set_pc_fptr(*ns, RecoveryTrampoline);
    *new_stateCnt = ARM_THREAD_STATE64_COUNT;
    *flavor = ARM_THREAD_STATE64;

    mach_port_deallocate(mach_task_self(), thread);
    return KERN_SUCCESS;
}

// ---- Exception server thread ----

typedef struct {
    mach_msg_header_t head;
    char data[2048];
    mach_msg_trailer_t trailer;
} ExcRequest;

typedef struct {
    mach_msg_header_t head;
    char data[6144];
} ExcReply;

static void* ServerLoop(void* arg) {
    (void)arg;
    for (;;) {
        ExcRequest req;
        ExcReply rep;
        memset(&req, 0, sizeof(req));
        kern_return_t kr = mach_msg(&req.head, MACH_RCV_MSG, 0, sizeof(req), g_exc_port,
                                    MACH_MSG_TIMEOUT_NONE, MACH_PORT_NULL);
        if (kr != KERN_SUCCESS) {
            fprintf(stderr, "[server] mach_msg receive failed kr=%d\n", kr);
            return NULL;
        }
        fprintf(stderr, "[server] received msg id=%d size=%u bits=0x%x\n", req.head.msgh_id,
                req.head.msgh_size, req.head.msgh_bits);

        memset(&rep, 0, sizeof(rep));
        boolean_t handled = mach_exc_server(&req.head, &rep.head);
        fprintf(stderr, "[server] mach_exc_server returned %d, reply id=%d size=%u RetCode=%d\n",
                handled, rep.head.msgh_id, rep.head.msgh_size,
                ((mig_reply_error_t*)&rep)->RetCode);

        const char* pert = getenv("VLX_PERTURB");
        if (pert) {
            if (strcmp(pert, "ndr") == 0) {
                memset((char*)&rep + sizeof(mach_msg_header_t), 0, sizeof(NDR_record_t));
                fprintf(stderr, "[server] perturb: zeroed NDR\n");
            } else if (strcmp(pert, "bits") == 0) {
                rep.head.msgh_bits = req.head.msgh_bits;
                fprintf(stderr, "[server] perturb: copied request msgh_bits 0x%x\n", rep.head.msgh_bits);
            } else if (strcmp(pert, "local") == 0) {
                rep.head.msgh_local_port = g_exc_port;
                fprintf(stderr, "[server] perturb: set msgh_local_port to exception port\n");
            } else if (strcmp(pert, "id") == 0) {
                rep.head.msgh_id = 2407;
                fprintf(stderr, "[server] perturb: kept msgh_id at 2407 without +100\n");
            } else if (strcmp(pert, "noflavor") == 0) {
                // Drop the flavor field by shifting everything after flavor back by 4 bytes
                char* base = (char*)&rep + sizeof(mach_msg_header_t) + sizeof(NDR_record_t) + 4;
                memmove(base, base + 4, rep.head.msgh_size - (base + 4 - (char*)&rep));
                rep.head.msgh_size -= 4;
                fprintf(stderr, "[server] perturb: omitted flavor field from reply, size=%u\n", rep.head.msgh_size);
            }
        }
        kr = mach_msg(&rep.head, MACH_SEND_MSG, rep.head.msgh_size, 0, MACH_PORT_NULL,
                      MACH_MSG_TIMEOUT_NONE, MACH_PORT_NULL);
        if (kr != KERN_SUCCESS) {
            fprintf(stderr, "[server] mach_msg send reply failed kr=%d\n", kr);
        }
    }
}

// Task-level exception server thread. Uses EXCEPTION_DEFAULT (no state), request id 2405, reply id 2505.
static void* TaskServerLoop(void* arg) {
    (void)arg;
    for (;;) {
        ExcRequest req;
        memset(&req, 0, sizeof(req));
        kern_return_t kr = mach_msg(&req.head, MACH_RCV_MSG, 0, sizeof(req), g_task_port,
                                    MACH_MSG_TIMEOUT_NONE, MACH_PORT_NULL);
        if (kr != KERN_SUCCESS) return NULL;
        g_task_hits++;
        if (g_task_hits <= 3 || g_task_hits % 100000 == 0) {
            fprintf(stderr, "[task  ] hit #%d msg id=%d, replying with %s\n", g_task_hits,
                    req.head.msgh_id, g_task_mode);
        }
        if (g_task_hits == 300000) {
            fprintf(stderr, "[task  ] same faulting instruction redelivered 300,000 times; detected infinite retry\n");
            fprintf(stderr, "Result: returning KERN_SUCCESS from task-level port retries faulting instruction infinitely\n");
            _exit(4);
        }
        mig_reply_error_t rep;
        memset(&rep, 0, sizeof(rep));
        rep.Head.msgh_bits = MACH_MSGH_BITS(MACH_MSGH_BITS_REMOTE(req.head.msgh_bits), 0);
        rep.Head.msgh_remote_port = req.head.msgh_remote_port;
        rep.Head.msgh_local_port = MACH_PORT_NULL;
        rep.Head.msgh_size = sizeof(rep);
        rep.Head.msgh_id = req.head.msgh_id + 100;
        rep.NDR = NDR_record;
        rep.RetCode = (strcmp(g_task_mode, "claim") == 0) ? KERN_SUCCESS : KERN_FAILURE;
        mach_msg(&rep.Head, MACH_SEND_MSG, sizeof(rep), 0, MACH_PORT_NULL, MACH_MSG_TIMEOUT_NONE,
                 MACH_PORT_NULL);
    }
}

static int SetupTaskPort(const char* mode) {
    g_task_mode = mode;
    if (mach_port_allocate(mach_task_self(), MACH_PORT_RIGHT_RECEIVE, &g_task_port) !=
        KERN_SUCCESS) {
        return -1;
    }
    if (mach_port_insert_right(mach_task_self(), g_task_port, g_task_port,
                               MACH_MSG_TYPE_MAKE_SEND) != KERN_SUCCESS) {
        return -1;
    }
    pthread_t tid;
    pthread_create(&tid, NULL, TaskServerLoop, NULL);
    pthread_detach(tid);
    kern_return_t kr = task_set_exception_ports(
        mach_task_self(), EXC_MASK_BAD_ACCESS, g_task_port,
        (exception_behavior_t)(EXCEPTION_DEFAULT | MACH_EXCEPTION_CODES), THREAD_STATE_NONE);
    if (kr != KERN_SUCCESS) {
        fprintf(stderr, "task_set_exception_ports failed kr=%d\n", kr);
        return -1;
    }
    fprintf(stderr, "[main  ] installed task-level EXC_BAD_ACCESS port, mode=%s\n", mode);
    return 0;
}

// ---- Fallback BSD signal handler to verify whether BSD signals arrive after KERN_FAILURE ----

static void BsdHandler(int signum, siginfo_t* info, void* uctx) {
    (void)uctx;
    g_bsd_hits++;
    fprintf(stderr, "[bsd   ] received signal %d si_code=%d si_addr=%p\n", signum, info->si_code,
            info->si_addr);
    tl_active = 0;
    siglongjmp(tl_jump, 77);
}

static void InstallBsdHandler(void) {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = BsdHandler;
    sa.sa_flags = SA_SIGINFO;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGSEGV, &sa, NULL);
    sigaction(SIGBUS, &sa, NULL);
}

// ---- Port setup ----

static int SetupPort(void) {
    kern_return_t kr = mach_port_allocate(mach_task_self(), MACH_PORT_RIGHT_RECEIVE, &g_exc_port);
    if (kr != KERN_SUCCESS) {
        fprintf(stderr, "mach_port_allocate failed kr=%d\n", kr);
        return -1;
    }
    kr = mach_port_insert_right(mach_task_self(), g_exc_port, g_exc_port,
                                MACH_MSG_TYPE_MAKE_SEND);
    if (kr != KERN_SUCCESS) {
        fprintf(stderr, "mach_port_insert_right failed kr=%d\n", kr);
        return -1;
    }
    pthread_t tid;
    pthread_create(&tid, NULL, ServerLoop, NULL);
    pthread_detach(tid);
    return 0;
}

static int InstallOnCurrentThread(void) {
    mach_port_t self = mach_thread_self();
    kern_return_t kr = thread_set_exception_ports(
        self, EXC_MASK_BAD_ACCESS, g_exc_port,
        (exception_behavior_t)(EXCEPTION_STATE_IDENTITY | MACH_EXCEPTION_CODES),
        ARM_THREAD_STATE64);
    mach_port_deallocate(mach_task_self(), self);
    if (kr != KERN_SUCCESS) {
        fprintf(stderr, "thread_set_exception_ports failed kr=%d\n", kr);
        return -1;
    }
    return 0;
}

// ---- Fault trigger ----

static volatile char sink;

static void Touch(const char* mode) {
    if (strcmp(mode, "null") == 0) {
        sink = *(volatile char*)0x18;
    } else if (strcmp(mode, "wild") == 0) {
        sink = *(volatile char*)0x5a5a5a5a0000ULL;
    } else {
        pthread_t self = pthread_self();
        void* base = pthread_get_stackaddr_np(self);
        size_t size = pthread_get_stacksize_np(self);
        char* low = (char*)base - size;
        // Guard page sits immediately below the lowest address of the stack
        char* guard = low - 16384 / 2;
        fprintf(stderr, "[main  ] stack [%p, %p) size %zu, reading %p\n", low, base, size, guard);
        sink = *(volatile char*)guard;
    }
}

// Measure end-to-end fault-to-recovery latency. Installing a thread-level port adds an extra
// round-trip to the exception server thread; this mode measures the cost of that round-trip.
static void BenchLoop(long iters) {
    g_in_bench = 1;
    struct timespec t0, t1;
    clock_gettime(CLOCK_MONOTONIC, &t0);
    for (long i = 0; i < iters; i++) {
        tl_reason = 42;
        if (sigsetjmp(tl_jump, 1) == 0) {
            int marker = 0;
            tl_safe_sp = (uintptr_t)&marker;
            tl_active = 1;
            sink = *(volatile char*)0x18;
            tl_active = 0;
        }
    }
    clock_gettime(CLOCK_MONOTONIC, &t1);
    double ns = (t1.tv_sec - t0.tv_sec) * 1e9 + (t1.tv_nsec - t0.tv_nsec);
    fprintf(stderr, "[bench ] %ld faults in %.1f ms, avg %.2f us/fault (BSD signals: %d, "
                    "thread port: %d, task port: %d)\n",
            iters, ns / 1e6, ns / 1000.0 / iters, g_bsd_hits, g_catch_calls, g_task_hits);
}

static const char* g_mode = "guard";
static int g_nomach = 0;
static int g_result = 1;

static void* WorkerMain(void* arg) {
    (void)arg;
    if (!g_nomach) {
        if (InstallOnCurrentThread() != 0) { g_result = 1; return NULL; }
        exception_mask_t masks[EXC_TYPES_COUNT];
        mach_port_t ports[EXC_TYPES_COUNT];
        exception_behavior_t behaviors[EXC_TYPES_COUNT];
        thread_state_flavor_t flavors[EXC_TYPES_COUNT];
        mach_msg_type_number_t count = EXC_TYPES_COUNT;
        mach_port_t self = mach_thread_self();
        thread_get_exception_ports(self, EXC_MASK_ALL, masks, &count, ports, behaviors, flavors);
        mach_port_deallocate(mach_task_self(), self);
        for (mach_msg_type_number_t i = 0; i < count; i++) {
            fprintf(stderr, "[worker] thread port #%u mask=0x%x port=%u behavior=0x%x flavor=%d\n",
                    i, masks[i], ports[i], behaviors[i], flavors[i]);
        }
    }
    if (strncmp(g_mode, "bench", 5) == 0) {
        const char* n = getenv("VLX_BENCH_ITERS");
        BenchLoop(n != NULL ? atol(n) : 20000);
        g_result = 0;
        return NULL;
    }
    tl_reason = 42;
    int r = sigsetjmp(tl_jump, 1);
    if (r == 0) {
        int marker = 0;
        tl_safe_sp = (uintptr_t)&marker;
        tl_active = 1;
        Touch(g_mode);
        tl_active = 0;
        fprintf(stderr, "[worker] did not fault? mode=%s\n", g_mode);
        fprintf(stderr, "Result: no fault occurred\n");
        g_result = 1;
        return NULL;
    }
    fprintf(stderr, "[worker] recovered from exception, reason=%d, catch calls=%d, BSD signals=%d\n",
            r, g_catch_calls, g_bsd_hits);
    fprintf(stderr, "[worker] task port hits=%d\n", g_task_hits);
    fprintf(stderr, r == 77 ? "Result: converted to BSD signal after KERN_FAILURE\n" : "Result: recovered via Mach port\n");
    g_result = 0;
    return NULL;
}

int main(int argc, char** argv) {
    const char* mode = argc > 1 ? argv[1] : "guard";
    g_force_fail = (argc > 2 && strcmp(argv[2], "fail") == 0);
    InstallBsdHandler();

    const char* task_mode = getenv("VLX_TASK_HANDLER");
    if (task_mode != NULL && *task_mode != '\0') {
        if (SetupTaskPort(task_mode) != 0) return 1;
    }
    int nomach = getenv("VLX_NOMACH") != NULL;
    g_nomach = nomach;
    g_mode = mode;
    if (!nomach) {
        if (SetupPort() != 0) return 1;
    }
    if (getenv("VLX_ONMAIN") == NULL) {
        pthread_t w;
        pthread_create(&w, NULL, WorkerMain, NULL);
        pthread_join(w, NULL);
        return g_result;
    }
    if (!nomach && InstallOnCurrentThread() != 0) return 1;

    // Verify that the thread-level port is installed
    exception_mask_t masks[EXC_TYPES_COUNT];
    mach_port_t ports[EXC_TYPES_COUNT];
    exception_behavior_t behaviors[EXC_TYPES_COUNT];
    thread_state_flavor_t flavors[EXC_TYPES_COUNT];
    mach_msg_type_number_t count = EXC_TYPES_COUNT;
    mach_port_t self = mach_thread_self();
    if (nomach) count = 0; else
    thread_get_exception_ports(self, EXC_MASK_ALL, masks, &count, ports, behaviors, flavors);
    mach_port_deallocate(mach_task_self(), self);
    for (mach_msg_type_number_t i = 0; i < count; i++) {
        fprintf(stderr, "[main  ] thread port #%u mask=0x%x port=%u behavior=0x%x flavor=%d\n", i,
                masks[i], ports[i], behaviors[i], flavors[i]);
    }

    tl_reason = 42;
    int r = sigsetjmp(tl_jump, 1);
    if (r == 0) {
        int marker = 0;
        tl_safe_sp = (uintptr_t)&marker;
        tl_active = 1;
        Touch(mode);
        tl_active = 0;
        fprintf(stderr, "[main  ] did not fault? mode=%s\n", mode);
    } else {
        fprintf(stderr, "[main  ] recovered from exception, reason=%d, catch calls=%d, BSD signals=%d\n",
                r, g_catch_calls, g_bsd_hits);
        fprintf(stderr, r == 77 ? "Result: converted to BSD signal after KERN_FAILURE\n"
                                : "Result: recovered via Mach port\n");
        return 0;
    }
    fprintf(stderr, "Result: no fault occurred\n");
    return 0;
}
