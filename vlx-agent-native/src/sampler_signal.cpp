#if defined(VLX_UNIX)

#include <dirent.h>
#include <dlfcn.h>
#include <pthread.h>
#include <setjmp.h>
#include <signal.h>
#include <sys/time.h>
#include <time.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdlib>
#include <cstring>
#include <thread>
#include <vector>

#include "log.h"
#include "profiler.h"
#include "sampler.h"

#if defined(VLX_MACOS)
#include <mach/mach.h>
#include "mach_exception_guard.h"
#else
#include <sys/syscall.h>
#include <unistd.h>
#endif

namespace vlx {
namespace {

// AsyncGetCallTrace ABI structures. Exported by HotSpot without a public header and resolved
// at runtime via dlsym so Java stacks can be walked asynchronously inside a signal handler
// without stopping threads at safepoints (eliminating safepoint bias).
struct AsgctCallFrame {
    jint bci;
    jmethodID method_id;
};

struct AsgctCallTrace {
    JNIEnv* env_id;
    jint num_frames;  // Negative values indicate HotSpot ticks_* error codes (see AsgctErrorText)
    AsgctCallFrame* frames;
};

using AsyncGetCallTraceFn = void (*)(AsgctCallTrace*, jint, void*);
AsyncGetCallTraceFn g_asgct = nullptr;

// Human-readable descriptions for HotSpot forte.cpp ticks_* error codes written to num_frames.
const char* AsgctErrorText(jint code) {
    switch (code) {
        case 0: return "no Java frames";
        // Returned immediately without walking the stack if no JVMTI agent enabled ClassLoad events.
        case -1: return "no ClassLoad event subscriber";
        case -2: return "GC active";
        case -3: return "unknown, not Java";
        case -4: return "not walkable, not Java";
        case -5: return "unknown Java state";
        case -6: return "not walkable Java";
        case -7: return "unknown transition state";
        case -8: return "thread exiting";
        case -9: return "deoptimizing";
        case -10: return "safepoint";
        default: return "unknown error";
    }
}

// ---- Stack Unwind Failure Taxonomy ----
//
// Inside a signal handler we can only record an integer reason code; the drain thread later
// materializes it as a visible synthetic pseudo-frame in the Flame Graph / Call Tree so lost
// Java stacks (e.g. continuation boundaries or unreadable compiled frames) are accounted for.
enum WalkFailure : int32_t {
    kWalkOk = 0,
    // Faults intercepted by our crash guard, classified by faulting address:
    kWalkStackBounds,     // Faulting address near the current thread stack (walked past stack bounds)
    kWalkNullFrame,       // Faulting address in low pages (< 64 KB, null compiled-frame metadata dereference)
    kWalkForeignAddress,  // Faulting address neither near stack nor null (often heap continuation stack)
    kWalkMisaligned,      // Misaligned frame pointer address
    kWalkUnknownFault,    // Fault intercepted without a valid faulting address
    // Java-frame walk failures reported directly by AsyncGetCallTrace:
    kWalkGcActive,
    kWalkUnknownJava,
    kWalkNotWalkable,
    kWalkDeopt,
    kWalkSafepoint,
    kWalkFailureCount
};

// Canonical synthetic pseudo-frame names under class "vlx.Unwind".
struct PseudoFrameName {
    const char* class_name;
    const char* method_name;
};

const PseudoFrameName kPseudoFrameNames[kWalkFailureCount] = {
    {"", ""},
    {"vlx.Unwind", "stackOutOfBounds"},
    {"vlx.Unwind", "unreadableCompiledFrame"},
    {"vlx.Unwind", "continuationBoundary"},
    {"vlx.Unwind", "misalignedFrame"},
    {"vlx.Unwind", "unknownFault"},
    {"vlx.Unwind", "gcActive"},
    {"vlx.Unwind", "unknownJavaState"},
    {"vlx.Unwind", "notWalkableJava"},
    {"vlx.Unwind", "deoptimizing"},
    {"vlx.Unwind", "safepoint"},
};

// Signal used for CPU-time profiling (SIGPROF paired with ITIMER_PROF).
// Named once so both timer installation and crash-guard sa_mask stay synchronized.
constexpr int kSamplingSignal = SIGPROF;

// Maximum frames captured inside the signal handler (128 rather than 256 to keep stack frame
// usage small when running on signal stacks).
constexpr int kMaxSignalFrames = 128;
constexpr int kSlotCount = 2048;

enum SlotState : uint32_t {
    kSlotEmpty = 0,
    kSlotWriting = 1,
    kSlotReady = 2,
};

// Lock-free handoff slot between the async signal handler and the background drain thread.
// Signal handlers cannot acquire mutexes or call malloc, so they write into preallocated slots
// coordinated via an atomic state word.
struct SampleSlot {
    std::atomic<uint32_t> state;
    int64_t timestamp;
    int32_t thread_id;
    int32_t num_frames;
    // Non-zero (WalkFailure) indicates stack unwind failed and the drain thread should emit a pseudo-frame.
    int32_t failure;
    AsgctCallFrame frames[kMaxSignalFrames];
};

SampleSlot* g_slots = nullptr;
std::atomic<uint32_t> g_write_hint{0};
std::atomic<bool> g_signal_enabled{false};
std::atomic<int64_t> g_dropped{0};
Profiler* g_profiler = nullptr;

// Cached JavaVM pointer for resolving JNIEnv on pre-existing threads in dynamic-attach sessions
// that never ran a ThreadStart callback.
JavaVM* g_vm = nullptr;

// Sorted kernel thread IDs of threads that already existed at dynamic attach time.
//
// ONLY pre-attach threads may call GetEnv inside the signal handler. Calling GetEnv on a newly
// spawning thread can touch libjvm dynamic TLS (__tls_get_addr -> malloc) while that thread is
// already inside malloc (e.g. pthread_getattr_np), deadlocking on the allocator lock while its
// parent holds Threads_lock and stalling JVM safepoints (reproduced on a Linux test host on
// 2026-10-18; see docs/zero-allocation-audit.md Section 4.7). Pre-attach threads have already
// initialized libjvm TLS storage, so GetEnv is a pure lookup.
constexpr int kMaxPreAttachThreads = 16384;
int64_t g_pre_attach_tids[kMaxPreAttachThreads];
std::atomic<int> g_pre_attach_count{0};

int64_t CurrentKernelThreadId() {
#if defined(VLX_MACOS)
    uint64_t id = 0;
    pthread_threadid_np(nullptr, &id);
    return static_cast<int64_t>(id);
#else
    return static_cast<int64_t>(syscall(SYS_gettid));
#endif
}

// Async-signal-safe lock-free binary search over g_pre_attach_tids.
bool ExistedBeforeAttach() {
    int high = g_pre_attach_count.load(std::memory_order_acquire) - 1;
    if (high < 0) return false;
    int64_t tid = CurrentKernelThreadId();
    int low = 0;
    while (low <= high) {
        int middle = low + (high - low) / 2;
        if (g_pre_attach_tids[middle] == tid) return true;
        if (g_pre_attach_tids[middle] < tid) {
            low = middle + 1;
        } else {
            high = middle - 1;
        }
    }
    return false;
}

// Post-mortem diagnostic counters for signal-handler execution (where logging is forbidden).
std::atomic<int64_t> g_stat_signals{0};
std::atomic<int64_t> g_stat_no_tls{0};
std::atomic<int64_t> g_stat_asgct_fail{0};
std::atomic<int64_t> g_stat_recorded{0};
std::atomic<int32_t> g_stat_last_asgct_code{0};
// Count of invalid memory accesses intercepted by sigsetjmp/Mach crash guard that would otherwise crash the JVM.
std::atomic<int64_t> g_stat_rescued{0};
// Rescued faults indexed by WalkFailure (distinct from g_stat_pseudo_emitted if ring buffer slots overflow).
std::atomic<int64_t> g_stat_guarded_by_reason[kWalkFailureCount];
// Cumulative dropped samples retained for snapshot META even after Stop() drains g_dropped into Profiler.
std::atomic<int64_t> g_stat_dropped_total{0};
// Number of threads currently inside SignalHandler; Stop() waits for this to reach 0 before removing crash guards.
std::atomic<int32_t> g_handlers_running{0};
// Per-code histogram of AsyncGetCallTrace failures indexed by -code (0..10).
constexpr int kAsgctCodeCount = 11;
std::atomic<int64_t> g_stat_asgct_code[kAsgctCodeCount];
// Count of synthetic pseudo-frames actually interned and emitted by the drain thread.
std::atomic<int64_t> g_stat_pseudo_emitted[kWalkFailureCount];

// ---- Per-Thread Unwind Window State ----
//
// Uses raw __thread POD variables rather than C++ thread_local (whose lazy init guards are not
// async-signal-safe), combined with initial-exec TLS on ELF platforms so accesses compile to
// fixed thread-pointer offsets instead of calling __tls_get_addr -> malloc inside dlopen'd libraries.
//
// On macOS Mach-O, initial-exec is ignored and __thread variables dispatch through dyld's
// _tlv_get_addr descriptor, which allocates via malloc on a thread's first touch (see
// docs/zero-allocation-audit.md Section 5). PrimeSignalHandlerThreadLocals() eagerly initializes
// this storage during normal thread registration so signal handlers always hit the fast path.
#define VLX_SIGNAL_TLS __thread __attribute__((tls_model("initial-exec")))

VLX_SIGNAL_TLS sigjmp_buf tl_walk_jump;
// Non-zero only while the current thread is inside the AsyncGetCallTrace unwind window.
// Only SIGSEGV/SIGBUS faults arriving while tl_walk_active == 1 are intercepted; all other
// faults are chained unchanged to HotSpot's own signal handlers.
VLX_SIGNAL_TLS volatile sig_atomic_t tl_walk_active = 0;
VLX_SIGNAL_TLS volatile int32_t tl_walk_failure = kWalkOk;
// Stack pointer captured upon entering the unwind window, used to classify stack-adjacent faults.
VLX_SIGNAL_TLS volatile uintptr_t tl_walk_sp = 0;
#if defined(VLX_MACOS)
// Active slot index in the Mach exception guard table, or -1 when unregistered.
VLX_SIGNAL_TLS volatile int tl_mach_slot = -1;
#endif

// Saved previous SIGSEGV and SIGBUS handlers (HotSpot relies on SIGSEGV for implicit null checks,
// safepoint polling, and stack overflow detection, so non-profiler faults must be chained faithfully).
struct sigaction g_prev_sigsegv;
struct sigaction g_prev_sigbus;
std::atomic<bool> g_crash_guard_installed{false};

// Optional fault injection for crash-guard testing (enabled only when VLX_STACKWALK_FAULT_INJECT=N > 0).
std::atomic<int64_t> g_fault_inject_every{0};
std::atomic<int64_t> g_walk_counter{0};
#if defined(VLX_MACOS)
// When true, fault injection targets the thread's own stack guard page to exercise the Mach exception guard.
std::atomic<bool> g_inject_guard_page{false};
// Byte offset from the low end of the thread stack (-4096 targets the pthread guard page below the stack).
std::atomic<int64_t> g_inject_guard_offset{-4096};
#endif

// Linearly probe up to 16 ring-buffer slots; drop the sample rather than blocking the application thread.
SampleSlot* AcquireSlot() {
    uint32_t start = g_write_hint.fetch_add(1, std::memory_order_relaxed);
    for (int attempt = 0; attempt < 16; attempt++) {
        SampleSlot* slot = &g_slots[(start + attempt) % kSlotCount];
        uint32_t expected = kSlotEmpty;
        if (slot->state.compare_exchange_strong(expected, kSlotWriting,
                                                std::memory_order_acq_rel,
                                                std::memory_order_relaxed)) {
            return slot;
        }
    }
    return nullptr;
}

// Heuristic classification of a faulting memory address (shared by POSIX siginfo and Mach exception paths).
int32_t ClassifyFaultAddress(uintptr_t addr) {
    // Classify by address range before checking si_code because macOS sets BUS_ADRALN on SIGBUS
    // even for page-aligned permission faults on stack guard pages.
    // Addresses below 64 KB indicate a null pointer plus field offset in compiled-frame metadata.
    if (addr < 64 * 1024) return kWalkNullFrame;

    uintptr_t sp = tl_walk_sp;
    if (sp != 0) {
        uintptr_t distance = addr > sp ? addr - sp : sp - addr;
        // Within 16 MB of the thread stack pointer (2x typical 8 MB main-thread stack) indicates stack bounds overrun.
        if (distance < 16u * 1024 * 1024) return kWalkStackBounds;
    }
    return kWalkForeignAddress;
}

int32_t ClassifyFault(int signum, siginfo_t* info) {
    if (info == nullptr) return kWalkUnknownFault;
    uintptr_t addr = reinterpret_cast<uintptr_t>(info->si_addr);

    int32_t reason = ClassifyFaultAddress(addr);
    if (reason != kWalkForeignAddress) return reason;
#if defined(BUS_ADRALN)
    // Require an actually unaligned address in addition to BUS_ADRALN before reporting misalignment.
    if (signum == SIGBUS && info->si_code == BUS_ADRALN && (addr & 7u) != 0) {
        return kWalkMisaligned;
    }
#endif
    return kWalkForeignAddress;
}

#if defined(VLX_MACOS)
// Landing pad jumped to when the Mach exception server redirects a faulting thread's PC and SP.
// Executes on the faulting thread itself (never called normally and never returns; exits via siglongjmp).
void MachRecoveryEntry() {
    tl_walk_active = 0;
    int slot = tl_mach_slot;
    uintptr_t addr = MachGuardFaultAddress(slot);
    MachGuardLeaveWindow(slot);
    tl_mach_slot = -1;

    int32_t reason = addr != 0 ? ClassifyFaultAddress(addr) : kWalkUnknownFault;
    if (reason == kWalkOk) reason = kWalkUnknownFault;
    g_stat_rescued.fetch_add(1, std::memory_order_relaxed);
    g_stat_guarded_by_reason[reason].fetch_add(1, std::memory_order_relaxed);
    siglongjmp(tl_walk_jump, reason);  // Does not return
}
#endif

// Forward a non-profiler fault to the previously installed handler (SA_SIGINFO, 1-arg handler, SIG_IGN, or SIG_DFL).
void ChainToPrevious(int signum, siginfo_t* info, void* ucontext) {
    const struct sigaction& prev = (signum == SIGBUS) ? g_prev_sigbus : g_prev_sigsegv;

    if ((prev.sa_flags & SA_SIGINFO) != 0 && prev.sa_sigaction != nullptr) {
        prev.sa_sigaction(signum, info, ucontext);
        return;
    }
    // sa_handler and sa_sigaction share a union on most platforms.
    void (*handler)(int) = prev.sa_handler;
    if (handler == SIG_IGN) return;
    if (handler == SIG_DFL || handler == nullptr) {
        // Restore default disposition and return so the faulting instruction re-executes and dumps an untainted core.
        sigaction(signum, &prev, nullptr);
        return;
    }
    handler(signum);
}

// SIGSEGV / SIGBUS crash guard handler.
//
// Intercepts faults ONLY when tl_walk_active != 0 (strictly scoping recovery to the AsyncGetCallTrace
// call) and chains all other faults to HotSpot's signal handlers.
void CrashHandler(int signum, siginfo_t* info, void* ucontext) {
    if (tl_walk_active != 0) {
        // Disarm the window before jumping to prevent infinite recursion if longjmp itself faults.
        tl_walk_active = 0;
        int32_t reason = ClassifyFault(signum, info);
        if (reason == kWalkOk) reason = kWalkUnknownFault;
        g_stat_rescued.fetch_add(1, std::memory_order_relaxed);
        g_stat_guarded_by_reason[reason].fetch_add(1, std::memory_order_relaxed);
        siglongjmp(tl_walk_jump, reason);  // Does not return
    }
    ChainToPrevious(signum, info, ucontext);
}

// Trigger an intentional bad memory read every N walks when fault injection is enabled.
//
// Alternates between a near-null offset and an unmapped high address; stack guard-page faults on
// macOS require VLX_STACKWALK_FAULT_GUARDPAGE=1 because Mach task/thread exception ports intercept
// guard-page faults before BSD signal conversion (see docs/platform-notes.md Section 9).
void MaybeInjectFault() {
    int64_t every = g_fault_inject_every.load(std::memory_order_relaxed);
    if (every <= 0) return;
    int64_t n = g_walk_counter.fetch_add(1, std::memory_order_relaxed);
    if (n % every != 0) return;

    // Alternate fault addresses to exercise both null-frame and foreign-address classifications.
    volatile char* target;
    if ((n / every) % 2 == 0) {
        // Null pointer + field offset simulating unreadable compiled-frame metadata
        target = reinterpret_cast<volatile char*>(0x18);
    } else {
        // Unmapped high address simulating a frame pointer outside the thread stack
        target = reinterpret_cast<volatile char*>(0x5a5a5a5a0000ULL);
    }

#if defined(VLX_MACOS)
    // Target the thread's stack guard page only when explicitly requested via VLX_STACKWALK_FAULT_GUARDPAGE=1.
    if (g_inject_guard_page.load(std::memory_order_relaxed)) {
        pthread_t self = pthread_self();
        char* base = static_cast<char*>(pthread_get_stackaddr_np(self));
        size_t size = pthread_get_stacksize_np(self);
        if (base != nullptr && size > 0) {
            // Offset from the low end of the stack: negative hits the pthread guard page below the
            // stack; positive hits HotSpot's yellow/red stack-overflow guard zones.
            target = reinterpret_cast<volatile char*>(
                base - size + g_inject_guard_offset.load(std::memory_order_relaxed));
        }
    }
#endif

    volatile char sink = *target;
    (void)sink;
}

// Clear SS_ONSTACK if a kernel leaves the alternate signal stack flag set after siglongjmp
// bypasses sigreturn (no-op fast return on Linux x86_64 and macOS ARM64 where SS_ONSTACK is
// derived from the current SP).
void RearmAltStack() {
    stack_t current;
    std::memset(&current, 0, sizeof(current));
    if (sigaltstack(nullptr, &current) != 0) return;
    if ((current.ss_flags & SS_ONSTACK) == 0) return;
    current.ss_flags = 0;
    sigaltstack(&current, nullptr);
}

// Invoke AsyncGetCallTrace inside the sigsetjmp/Mach crash guard window.
// Returns the frame count from AsyncGetCallTrace, or 0 with tl_walk_failure set on rescued faults.
int ProtectedCallTrace(JNIEnv* env, AsgctCallFrame* frames, void* ucontext) {
    AsgctCallTrace trace;
    trace.env_id = env;
    trace.num_frames = 0;
    trace.frames = frames;

    tl_walk_failure = kWalkOk;
    int marker = 0;
    tl_walk_sp = reinterpret_cast<uintptr_t>(&marker);

    // Platform difference in sigsetjmp's savemask argument (0 on macOS vs 1 on Linux):
    //
    // ProtectedCallTrace is ONLY called inside the SIGPROF handler, whose normal return restores
    // the thread's signal mask via sigreturn. On macOS, passing savemask = 1 causes the kernel to
    // pin all subsequent process-wide ITIMER_PROF signals onto a single thread after the first
    // siglongjmp (reproduced standalone in vlx-bench/probes/sigprof_pin.c: 1/8 threads with
    // savemask=1 vs 8/8 threads with savemask=0). Keep savemask = 0 on macOS and 1 on Linux.
    //
    // Precondition: ProtectedCallTrace must NEVER be called outside a signal handler.
#if defined(VLX_MACOS)
    int reason = sigsetjmp(tl_walk_jump, 0);
#else
    int reason = sigsetjmp(tl_walk_jump, 1);
#endif
    if (reason != 0) {
        tl_walk_active = 0;
#if defined(VLX_MACOS)
        // Release the Mach guard slot when recovering via POSIX signals (idempotent if already released).
        MachGuardLeaveWindow(tl_mach_slot);
        tl_mach_slot = -1;
#endif
        tl_walk_failure = reason;
        RearmAltStack();
        return 0;
    }

    // Keep the guarded window as narrow as possible around the AsyncGetCallTrace call.
#if defined(VLX_MACOS)
    // Register the current thread's exact [stack_low, tl_walk_sp] bounds in the Mach guard table
    // using lock-free pthread struct reads so adjacent thread stacks cannot be misidentified.
    {
        pthread_t self = pthread_self();
        char* stack_top = static_cast<char*>(pthread_get_stackaddr_np(self));
        size_t stack_size = pthread_get_stacksize_np(self);
        uintptr_t stack_low =
            (stack_top != nullptr && stack_size > 0)
                ? reinterpret_cast<uintptr_t>(stack_top) - stack_size
                : 0;
        // SIGPROF runs without SA_ONSTACK on the thread's normal stack; skip registration if SP lies outside.
        if (tl_walk_sp <= reinterpret_cast<uintptr_t>(stack_top) && tl_walk_sp > stack_low) {
            tl_mach_slot = MachGuardEnterWindow(tl_walk_sp, stack_low);
        } else {
            tl_mach_slot = -1;
        }
    }
#endif
    tl_walk_active = 1;
    MaybeInjectFault();
    g_asgct(&trace, kMaxSignalFrames, ucontext);
    tl_walk_active = 0;
#if defined(VLX_MACOS)
    MachGuardLeaveWindow(tl_mach_slot);
    tl_mach_slot = -1;
#endif

    return trace.num_frames;
}

// Map AsyncGetCallTrace error codes to WalkFailure pseudo-frames only when the thread was running
// Java code and stack walking failed (-2, -5, -6, -9, -10). Non-Java thread states (0, -1, -3, -4,
// -7, -8) from GC or JIT compiler threads are normal and excluded to avoid flooding Flame Graphs.
int32_t ClassifyAsgctCode(int code) {
    switch (code) {
        case -2: return kWalkGcActive;
        case -5: return kWalkUnknownJava;
        case -6: return kWalkNotWalkable;
        case -9: return kWalkDeopt;
        case -10: return kWalkSafepoint;
        default: return kWalkOk;
    }
}

// Core async-signal-safe SIGPROF sampling handler.
//
// Every call reachable from here is audited for zero heap allocation and lock safety in
// docs/zero-allocation-audit.md Section 4 and verified on compiled binaries by tools/signal_path_scan.py.
void SampleCurrentThread(int signum, siginfo_t* info, void* ucontext) {
    if (!g_signal_enabled.load(std::memory_order_acquire)) return;

    // Ignore ticks while collection is paused or still within an initial delay= window,
    // before incrementing g_stat_signals so pre-collection ticks do not skew coverage denominators.
    if (g_profiler == nullptr || !g_profiler->IsCollecting()) return;

    g_stat_signals.fetch_add(1, std::memory_order_relaxed);

    ThreadLocalData* tls = ThreadRegistry::CurrentUnsafe();
    JNIEnv* env = tls != nullptr ? static_cast<JNIEnv*>(tls->jni_env) : nullptr;

    if (env == nullptr) {
        // Either a non-Java thread (GC/JIT), a newly spawned thread that has not yet reached
        // ThreadStart, or a pre-existing thread from before dynamic attach. Only pre-attach
        // threads may safely query GetEnv here (see g_pre_attach_tids comment).
        if (g_vm == nullptr || !ExistedBeforeAttach() ||
            g_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK ||
            env == nullptr) {
            g_stat_no_tls.fetch_add(1, std::memory_order_relaxed);
            return;
        }
    }

    SampleSlot* slot = AcquireSlot();
    if (slot == nullptr) {
        g_dropped.fetch_add(1, std::memory_order_relaxed);
        return;
    }

    int num_frames = ProtectedCallTrace(env, slot->frames, ucontext);
    int32_t failure = tl_walk_failure;

    if (failure == kWalkOk && num_frames <= 0) {
        // Record ASGCT failure histogram; emit a pseudo-frame only if a Java thread's stack could not be walked.
        g_stat_asgct_fail.fetch_add(1, std::memory_order_relaxed);
        g_stat_last_asgct_code.store(num_frames, std::memory_order_relaxed);
        if (num_frames > -kAsgctCodeCount) {
            g_stat_asgct_code[-num_frames].fetch_add(1, std::memory_order_relaxed);
        }
        failure = ClassifyAsgctCode(num_frames);
        if (failure == kWalkOk) {
            slot->state.store(kSlotEmpty, std::memory_order_release);
            return;
        }
    }

    if (failure != kWalkOk) {
        // Discard any partial frames written before a rescued fault and emit a single pseudo-frame.
        num_frames = 0;
    } else {
        g_stat_recorded.fetch_add(1, std::memory_order_relaxed);
    }

    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    slot->timestamp = static_cast<int64_t>(ts.tv_sec) * 1000000000LL + ts.tv_nsec;
    // Use thread_id = -1 when unregistered (pre-attach fallback) so hotspot samples are still preserved.
    slot->thread_id = tls != nullptr ? tls->thread_id : -1;
    slot->num_frames = num_frames;
    slot->failure = failure;
    slot->state.store(kSlotReady, std::memory_order_release);
}

// Install our SIGSEGV / SIGBUS crash guard handler and save the previous disposition.
// Both signals are required because macOS raises SIGBUS on protected pages (such as stack guard pages)
// and SIGSEGV on unmapped addresses.
bool InstallFaultHandler(int signum, struct sigaction* saved, std::string* error) {
    struct sigaction current;
    std::memset(&current, 0, sizeof(current));
    if (sigaction(signum, nullptr, &current) != 0) {
        *error = "Failed to query current signal handler";
        return false;
    }

    struct sigaction sa;
    std::memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = CrashHandler;
    // Run on HotSpot's per-thread alternate signal stack (SA_ONSTACK) so chained stack-overflow
    // SIGSEGVs still execute on the alternate stack when the normal stack is exhausted.
    // Verified on macOS ARM64 and Linux x86_64 via vlx-bench/probes/altstack_probe.c.
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK | SA_RESTART;
    // Mask kSamplingSignal (SIGPROF) while CrashHandler (or chained HotSpot stack-overflow handling)
    // is running. Otherwise SIGPROF could interrupt HotSpot while SIGSEGV is blocked by the kernel,
    // and any synchronous fault inside AsyncGetCallTrace would force default SIGSEGV termination (exit 139).
    sigemptyset(&sa.sa_mask);
    sigaddset(&sa.sa_mask, kSamplingSignal);
    if (sigaction(signum, &sa, nullptr) != 0) {
        *error = "Failed to install signal handler";
        return false;
    }
    *saved = current;
    return true;
}

bool InstallCrashGuard(std::string* error) {
    if (g_crash_guard_installed.load(std::memory_order_acquire)) return true;
    if (!InstallFaultHandler(SIGSEGV, &g_prev_sigsegv, error)) return false;
    if (!InstallFaultHandler(SIGBUS, &g_prev_sigbus, error)) {
        sigaction(SIGSEGV, &g_prev_sigsegv, nullptr);
        return false;
    }
    g_crash_guard_installed.store(true, std::memory_order_release);
    return true;
}

void RemoveCrashGuard() {
    if (!g_crash_guard_installed.exchange(false)) return;
    sigaction(SIGSEGV, &g_prev_sigsegv, nullptr);
    sigaction(SIGBUS, &g_prev_sigbus, nullptr);
}

// Outer wrapper tracking active handlers so Stop() can wait for all in-flight handlers to exit.
void SignalHandler(int signum, siginfo_t* info, void* ucontext) {
    g_handlers_running.fetch_add(1, std::memory_order_acquire);
    SampleCurrentThread(signum, info, ucontext);
    g_handlers_running.fetch_sub(1, std::memory_order_release);
}

// Populate snapshot sampling quality metrics from file-scope atomic counters (safe even after Stop()).
void FillSignalSamplingStats(SamplingStats* out) {
    out->signals_received = g_stat_signals.load(std::memory_order_relaxed);
    out->samples_recorded = g_stat_recorded.load(std::memory_order_relaxed);
    // Sum both accumulated historical drops and any undrained current drops.
    out->samples_dropped_buffer = g_stat_dropped_total.load(std::memory_order_relaxed) +
                                  g_dropped.load(std::memory_order_relaxed);
    out->no_thread_identity = g_stat_no_tls.load(std::memory_order_relaxed);
    out->trace_failed = g_stat_asgct_fail.load(std::memory_order_relaxed);

    // Codes 0, -3, and -4 indicate the thread was not executing Java frames and are excluded
    // from the effective coverage denominator (whereas -5 and -6 are genuine Java unwind losses).
    for (int i = 0; i < kAsgctCodeCount; i++) {
        int64_t count = g_stat_asgct_code[i].load(std::memory_order_relaxed);
        if (count == 0) continue;
        out->trace_failed_by_code.emplace_back(-i, count);
        if (i == 0 || i == 3 || i == 4) out->no_java_code_running += count;
    }

    out->has_backtrace_guard = true;
    out->backtrace_guarded = g_stat_rescued.load(std::memory_order_relaxed);
    for (int i = 1; i < kWalkFailureCount; i++) {
        int64_t count = g_stat_guarded_by_reason[i].load(std::memory_order_relaxed);
        if (count == 0) continue;
        out->backtrace_guarded_by_reason.emplace_back(kPseudoFrameNames[i].method_name, count);
    }

    // Signal sampling interrupts threads asynchronously without safepoint bias, and coverage ratios apply.
    out->safepoint_bias = false;
    out->coverage_meaningful = true;
}

class SignalSampler : public Sampler {
public:
    explicit SignalSampler(Profiler* profiler) : profiler_(profiler) {}

    ~SignalSampler() override { Stop(); }

    bool Start(std::string* error) override {
        // Recommend -XX:+DebugNonSafepoints at startup so HotSpot emits PcDesc debug info outside
        // safepoints (preserving inlined frames and accurate line numbers without JDK-8173361 caveats).
        static bool hinted = false;
        if (!hinted) {
            hinted = true;
            VLX_DEBUG("For accurate inlined frames and line numbers, start the JVM with "
                      "-XX:+UnlockDiagnosticVMOptions -XX:+DebugNonSafepoints");
        }

        if (g_asgct == nullptr) {
            // Look up AsyncGetCallTrace across loaded libraries (libjvm).
            g_asgct = reinterpret_cast<AsyncGetCallTraceFn>(
                dlsym(RTLD_DEFAULT, "AsyncGetCallTrace"));
            if (g_asgct == nullptr) {
                *error = "Current JVM does not export AsyncGetCallTrace";
                return false;
            }
        }

        g_profiler = profiler_;
        g_vm = profiler_->vm();
        if (g_slots == nullptr) {
            g_slots = new SampleSlot[kSlotCount];
            for (int i = 0; i < kSlotCount; i++) {
                g_slots[i].state.store(kSlotEmpty, std::memory_order_relaxed);
                g_slots[i].failure = kWalkOk;
            }
        }

        // Fault injection is controlled solely via an internal test environment variable.
        const char* inject = std::getenv("VLX_STACKWALK_FAULT_INJECT");
        if (inject != nullptr && *inject != '\0') {
            int64_t every = std::strtoll(inject, nullptr, 10);
            if (every > 0) {
                g_fault_inject_every.store(every, std::memory_order_relaxed);
                VLX_WARN("Stack-walk fault injection enabled: intentionally faulting once every "
                         "%lld walks. Use only when verifying crash guards.",
                         static_cast<long long>(every));
            }
        }

#if defined(VLX_MACOS)
        if (inject != nullptr && *inject != '\0') {
            const char* guard_page = std::getenv("VLX_STACKWALK_FAULT_GUARDPAGE");
            if (guard_page != nullptr && *guard_page == '1') {
                g_inject_guard_page.store(true, std::memory_order_relaxed);
                const char* offset = std::getenv("VLX_STACKWALK_FAULT_GUARDPAGE_OFFSET");
                if (offset != nullptr && *offset != '\0') {
                    g_inject_guard_offset.store(std::strtoll(offset, nullptr, 10),
                                                std::memory_order_relaxed);
                }
                VLX_WARN("Fault injection targeting thread stack guard page (%lld-byte offset "
                         "from stack low end) to verify Mach exception guard",
                         static_cast<long long>(
                             g_inject_guard_offset.load(std::memory_order_relaxed)));
            }
        }
#endif

        // Install crash guards before starting the timer so the very first signal is protected.
        if (!InstallCrashGuard(error)) return false;

#if defined(VLX_MACOS)
        // Optional thread-level Mach exception guard on macOS (opt-in via VLX_MACH_GUARD=1).
        //
        // Needed only when an external crash reporter or debugger claims the task-level Mach
        // exception port and returns KERN_SUCCESS without advancing PC, which would otherwise
        // loop forever before BSD signal conversion. Disabled by default to avoid ~10 us
        // forwarding overhead on HotSpot's own implicit null-check faults in clean JVMs.
        const char* mach_guard = std::getenv("VLX_MACH_GUARD");
        if (mach_guard == nullptr || *mach_guard != '1') {
            VLX_DEBUG("Mach exception guard is disabled by default; set VLX_MACH_GUARD=1 when a "
                      "crash reporter or debugger is attached to the target process");
        } else {
            std::string mach_error;
            if (MachGuardStart(&MachRecoveryEntry, &mach_error)) {
                MachGuardScanThreads();
                MachGuardStats stats;
                MachGuardFillStats(&stats);
                VLX_INFO("Mach exception guard enabled: armed thread-level exception ports on "
                         "%lld threads in initial pass (avg %lld ns/thread)",
                         static_cast<long long>(stats.armed_threads),
                         static_cast<long long>(stats.arm_calls > 0
                                                    ? stats.arm_nanos / stats.arm_calls
                                                    : 0));
                if (GetLogLevel() <= LogLevel::kDebug) MachGuardDumpPorts("Mach guard");
            } else {
                VLX_WARN("Failed to enable Mach exception guard (%s); hitting a thread stack "
                         "guard page during stack walk may still hang",
                         mach_error.c_str());
            }
        }
#endif

        struct sigaction sa;
        std::memset(&sa, 0, sizeof(sa));
        sa.sa_sigaction = SignalHandler;
        // SA_RESTART automatically restarts interrupted syscalls so profiling does not inject spurious EINTRs.
        sa.sa_flags = SA_SIGINFO | SA_RESTART;
        sigemptyset(&sa.sa_mask);
        if (sigaction(SIGPROF, &sa, &old_action_) != 0) {
            *error = "Failed to install SIGPROF handler";
            RemoveCrashGuard();
#if defined(VLX_MACOS)
            MachGuardStop();
#endif
            return false;
        }
        action_installed_ = true;

        int64_t interval = profiler_->options().sample_interval_nanos;
        struct itimerval timer;
        timer.it_interval.tv_sec = static_cast<time_t>(interval / 1000000000LL);
        timer.it_interval.tv_usec = static_cast<suseconds_t>((interval % 1000000000LL) / 1000);
        timer.it_value = timer.it_interval;
        // ITIMER_PROF ticks in process CPU time (user + system) rather than wall-clock time.
        if (setitimer(ITIMER_PROF, &timer, nullptr) != 0) {
            *error = "Failed to start ITIMER_PROF timer";
            sigaction(SIGPROF, &old_action_, nullptr);
            action_installed_ = false;
            RemoveCrashGuard();
#if defined(VLX_MACOS)
            MachGuardStop();
#endif
            return false;
        }
        timer_started_ = true;

        running_.store(true, std::memory_order_release);
        g_signal_enabled.store(true, std::memory_order_release);
        // Register the stats provider last so any earlier fallback to JVMTI sampling does not leave a stale provider.
        SetSamplingStatsProvider(&FillSignalSamplingStats);
        drain_thread_ = std::thread([this]() { DrainLoop(); });
        return true;
    }

    void Stop() override {
        if (!running_.exchange(false)) return;
        g_signal_enabled.store(false, std::memory_order_release);

        // Ignore SIGPROF BEFORE disarming ITIMER_PROF so any in-flight pending SIGPROF is dropped
        // harmlessly instead of hitting SIG_DFL and terminating the process.
        if (action_installed_) {
            struct sigaction ignore;
            std::memset(&ignore, 0, sizeof(ignore));
            ignore.sa_handler = SIG_IGN;
            sigemptyset(&ignore.sa_mask);
            sigaction(SIGPROF, &ignore, nullptr);
        }

        if (timer_started_) {
            struct itimerval timer;
            std::memset(&timer, 0, sizeof(timer));
            setitimer(ITIMER_PROF, &timer, nullptr);
            timer_started_ = false;
        }

        // Wait up to 200 ms for any threads currently executing SignalHandler to exit their unwind windows
        // before restoring SIGSEGV/SIGBUS handlers to HotSpot.
        for (int i = 0; i < 200 && g_handlers_running.load(std::memory_order_acquire) > 0; i++) {
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }

        if (action_installed_) {
            // Restore old_action_ only if a real handler existed previously; leave SIG_IGN in place
            // if the prior disposition was SIG_DFL so delayed signals cannot terminate the process.
            bool had_real_handler =
                (old_action_.sa_flags & SA_SIGINFO) != 0
                    ? old_action_.sa_sigaction != nullptr
                    : (old_action_.sa_handler != SIG_DFL && old_action_.sa_handler != SIG_IGN);
            if (had_real_handler) {
                sigaction(SIGPROF, &old_action_, nullptr);
            }
            action_installed_ = false;
        }

        if (drain_thread_.joinable()) {
            drain_thread_.join();
        }

        // Remove crash guards only after all signal handlers and the drain thread have finished.
        RemoveCrashGuard();

#if defined(VLX_MACOS)
        ReportMachGuard();
        // MachGuardStop restores per-thread exception ports before shutting down the Mach server thread.
        MachGuardStop();
#endif

        int64_t dropped = g_dropped.exchange(0, std::memory_order_relaxed);
        if (dropped > 0) {
            profiler_->NoteDroppedEvents(dropped);
            // Retain cumulative dropped count for snapshot META reporting.
            g_stat_dropped_total.fetch_add(dropped, std::memory_order_relaxed);
        }

        // Non-zero trace_failed is expected because process-wide signals also land on GC/JIT/VM threads.
        VLX_DEBUG("Signal sampling stats: signals=%lld, no_tls=%lld, trace_failed=%lld "
                  "(last='%s'), recorded=%lld, dropped_buffer=%lld",
                  static_cast<long long>(g_stat_signals.load()),
                  static_cast<long long>(g_stat_no_tls.load()),
                  static_cast<long long>(g_stat_asgct_fail.load()),
                  AsgctErrorText(g_stat_last_asgct_code.load()),
                  static_cast<long long>(g_stat_recorded.load()),
                  static_cast<long long>(dropped));

        for (int i = 0; i < kAsgctCodeCount; i++) {
            int64_t count = g_stat_asgct_code[i].load(std::memory_order_relaxed);
            if (count == 0) continue;
            VLX_DEBUG("  trace failure breakdown: %s = %lld", AsgctErrorText(-i),
                      static_cast<long long>(count));
        }

        ReportWalkFailures();
    }

#if defined(VLX_MACOS)
    // Log Mach exception guard summary (forwarded count reflects overhead added to HotSpot's own faults).
    void ReportMachGuard() {
        if (!MachGuardActive()) return;
        MachGuardStats stats;
        MachGuardFillStats(&stats);
        VLX_INFO("Mach exception guard: armed_threads=%lld (scan_rounds=%lld, %.1f ms total), "
                 "exceptions=%lld (redirected=%lld, forwarded_to_hotspot=%lld), "
                 "window_overflow=%lld, skipped_taken=%lld",
                 static_cast<long long>(stats.armed_threads),
                 static_cast<long long>(stats.scan_rounds), stats.scan_nanos / 1e6,
                 static_cast<long long>(stats.exceptions_received),
                 static_cast<long long>(stats.redirected),
                 static_cast<long long>(stats.forwarded),
                 static_cast<long long>(stats.window_overflow),
                 static_cast<long long>(stats.skipped_taken));
        if (stats.arm_calls > 0) {
            VLX_INFO("  port arming: calls=%lld, %.3f ms total, avg %lld ns/thread",
                     static_cast<long long>(stats.arm_calls), stats.arm_nanos / 1e6,
                     static_cast<long long>(stats.arm_nanos / stats.arm_calls));
        }
        if (stats.redirected > 0) {
            VLX_INFO("  last intercepted fault: addr=0x%llx, pc=0x%llx",
                     static_cast<unsigned long long>(stats.last_fault_addr),
                     static_cast<unsigned long long>(stats.last_fault_pc));
        }
    }
#endif

    // Log stack unwind failure breakdown emitted as pseudo-frames.
    void ReportWalkFailures() {
        int64_t rescued = g_stat_rescued.load(std::memory_order_relaxed);
        int64_t total = 0;
        for (int i = 1; i < kWalkFailureCount; i++) {
            total += g_stat_pseudo_emitted[i].load(std::memory_order_relaxed);
        }
        if (total == 0 && rescued == 0) return;

        VLX_INFO("Stack unwind failures: %lld total emitted as pseudo-frames; %lld invalid memory "
                 "accesses rescued by crash guard (would otherwise have crashed the JVM %lld times)",
                 static_cast<long long>(total), static_cast<long long>(rescued),
                 static_cast<long long>(rescued));
        for (int i = 1; i < kWalkFailureCount; i++) {
            int64_t count = g_stat_pseudo_emitted[i].load(std::memory_order_relaxed);
            if (count == 0) continue;
            VLX_INFO("  %s.%s: %lld", kPseudoFrameNames[i].class_name,
                     kPseudoFrameNames[i].method_name, static_cast<long long>(count));
        }
    }

    const char* Name() const override { return "Signal"; }

private:
    // Drain raw frames from ring-buffer slots and intern them into the method and stack tables
    // on a normal JVM-attached thread where JVMTI queries and mutex locks are safe.
    void DrainLoop() {
        // Block SIGPROF on the drain thread so it never steals process-wide CPU timer signals from application threads.
        sigset_t block;
        sigemptyset(&block);
        sigaddset(&block, kSamplingSignal);
        pthread_sigmask(SIG_BLOCK, &block, nullptr);

        JavaVM* vm = profiler_->vm();
        JNIEnv* jni = nullptr;
        if (vm->AttachCurrentThreadAsDaemon(reinterpret_cast<void**>(&jni), nullptr) != JNI_OK) {
            VLX_ERROR("Failed to attach signal sample drain thread to JVM; signal samples cannot be collected");
            return;
        }

        jmethodID method_buf[kMaxSignalFrames];
        jint bci_buf[kMaxSignalFrames];

        // Lazily intern synthetic pseudo-frame method indices on this thread (never inside signal handlers).
        int32_t pseudo_method[kWalkFailureCount];
        for (int i = 0; i < kWalkFailureCount; i++) pseudo_method[i] = -1;

#if defined(VLX_MACOS)
        // Periodically scan task threads every 200 ms to arm Mach exception ports on newly created threads.
        auto last_scan = std::chrono::steady_clock::now();
        constexpr auto kScanInterval = std::chrono::milliseconds(200);
#endif

        while (running_.load(std::memory_order_acquire)) {
            int processed = 0;
#if defined(VLX_MACOS)
            auto now = std::chrono::steady_clock::now();
            if (now - last_scan >= kScanInterval) {
                last_scan = now;
                MachGuardScanThreads();
            }
#endif
            for (int i = 0; i < kSlotCount; i++) {
                SampleSlot* slot = &g_slots[i];
                if (slot->state.load(std::memory_order_acquire) != kSlotReady) continue;

                int count = slot->num_frames;
                if (count > kMaxSignalFrames) count = kMaxSignalFrames;
                for (int f = 0; f < count; f++) {
                    method_buf[f] = slot->frames[f].method_id;
                    bci_buf[f] = slot->frames[f].bci;
                }
                int64_t timestamp = slot->timestamp;
                int32_t thread_id = slot->thread_id;
                int32_t failure = slot->failure;

                // Release the slot immediately after copying so signal handlers can reuse it.
                slot->state.store(kSlotEmpty, std::memory_order_release);

                int32_t stack_id;
                if (failure != kWalkOk) {
                    int32_t method_idx = PseudoMethodIndex(failure, pseudo_method);
                    if (method_idx < 0) continue;
                    // Single-frame synthetic stack representing the failed stack walk.
                    stack_id = profiler_->stacks().InternStack(&method_idx, nullptr, nullptr, 1);
                    if (stack_id >= 0) {
                        g_stat_pseudo_emitted[failure].fetch_add(1, std::memory_order_relaxed);
                    }
                } else {
                    stack_id = profiler_->InternStackFromFrames(method_buf, bci_buf, count);
                }
                if (stack_id < 0) continue;

                CpuSample sample;
                sample.timestamp = timestamp - profiler_->base_nanos();
                sample.thread_id = thread_id;
                sample.stack_id = stack_id;
                // ITIMER_PROF fires on CPU time consumption, so the interrupted thread was actively running on CPU.
                sample.thread_state = 0;
                sample.weight = profiler_->options().sample_interval_nanos;
                profiler_->AddCpuSample(sample);
                processed++;
            }

            // Sleep briefly only when idle to avoid burning CPU.
            if (processed == 0) {
                std::this_thread::sleep_for(std::chrono::milliseconds(20));
            }
        }
        vm->DetachCurrentThread();
    }

    // Lazily intern and cache the synthetic method index for a given WalkFailure reason.
    int32_t PseudoMethodIndex(int32_t failure, int32_t* cache) {
        if (failure <= kWalkOk || failure >= kWalkFailureCount) return -1;
        if (cache[failure] >= 0) return cache[failure];
        const PseudoFrameName& name = kPseudoFrameNames[failure];
        cache[failure] = profiler_->methods().InternSynthetic(name.class_name, name.method_name,
                                                             &profiler_->strings());
        return cache[failure];
    }

    Profiler* profiler_;
    std::atomic<bool> running_{false};
    std::thread drain_thread_;
    struct sigaction old_action_ {};
    bool action_installed_ = false;
    bool timer_started_ = false;
};

}  // namespace

std::unique_ptr<Sampler> CreateSignalSampler(Profiler* profiler) {
    return std::make_unique<SignalSampler>(profiler);
}

void RecordPreAttachThreads() {
    std::vector<int64_t> tids;
#if defined(VLX_MACOS)
    thread_act_array_t threads = nullptr;
    mach_msg_type_number_t count = 0;
    if (task_threads(mach_task_self(), &threads, &count) == KERN_SUCCESS) {
        for (mach_msg_type_number_t i = 0; i < count; i++) {
            thread_identifier_info_data_t info;
            mach_msg_type_number_t size = THREAD_IDENTIFIER_INFO_COUNT;
            // info.thread_id matches the 64-bit ID returned by pthread_threadid_np on the thread itself.
            if (thread_info(threads[i], THREAD_IDENTIFIER_INFO, reinterpret_cast<thread_info_t>(&info),
                            &size) == KERN_SUCCESS) {
                tids.push_back(static_cast<int64_t>(info.thread_id));
            }
            mach_port_deallocate(mach_task_self(), threads[i]);
        }
        vm_deallocate(mach_task_self(), reinterpret_cast<vm_address_t>(threads), count * sizeof(thread_act_t));
    }
#else
    if (DIR* dir = opendir("/proc/self/task")) {
        while (dirent* entry = readdir(dir)) {
            char* end = nullptr;
            long long tid = std::strtoll(entry->d_name, &end, 10);
            if (end != entry->d_name && *end == '\0') tids.push_back(tid);
        }
        closedir(dir);
    }
#endif
    std::sort(tids.begin(), tids.end());
    if (tids.size() > static_cast<size_t>(kMaxPreAttachThreads)) {
        VLX_WARN("Found %zu pre-existing threads on attach; recorded first %d (remaining threads "
                 "will receive CPU samples only after ThreadStart)",
                 tids.size(), kMaxPreAttachThreads);
        tids.resize(kMaxPreAttachThreads);
    }
    if (tids.empty()) {
        VLX_WARN("Failed to enumerate pre-existing threads on attach; pre-existing threads will not receive CPU samples");
    }
    std::copy(tids.begin(), tids.end(), g_pre_attach_tids);
    g_pre_attach_count.store(static_cast<int>(tids.size()), std::memory_order_release);
}

// Eagerly materialize TLS backing storage for signal-handler thread-local variables in normal
// thread context while blocking SIGPROF so dyld's _tlv_get_addr allocation cannot race with a signal.
void PrimeSignalHandlerThreadLocals() {
    sigset_t block;
    sigset_t previous;
    sigemptyset(&block);
    sigaddset(&block, kSamplingSignal);
    pthread_sigmask(SIG_BLOCK, &block, &previous);

    tl_walk_active = 0;
    tl_walk_failure = kWalkOk;
    tl_walk_sp = 0;
    std::memset(&tl_walk_jump, 0, sizeof(tl_walk_jump));
#if defined(VLX_MACOS)
    tl_mach_slot = -1;
#endif

    pthread_sigmask(SIG_SETMASK, &previous, nullptr);
}

}  // namespace vlx

#endif  // VLX_UNIX
