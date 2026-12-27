// macOS-only: Mach exception port guard for stack unwinding.
//
// Compiled only on macOS. Linux and Windows do not need this layer because invalid memory
// accesses directly deliver signals there, so sigsetjmp / siglongjmp in `sampler_signal.cpp`
// is sufficient.
//
// ## Why a BSD signal handler alone is not enough on macOS
//
// On macOS, the kernel first turns a memory access fault into a Mach exception and queries
// ports in the order "thread port -> task port -> host port", converting it to a BSD signal
// only if all of them decline. In a JVM process the task-level exception port is already
// claimed by HotSpot, so our SIGSEGV / SIGBUS handler is never reached and the faulting
// thread hangs in the kernel waiting for a reply.
//
// The fix is to install a **thread-level** exception port, which receives faults before the
// task port. Upon receiving an exception there are two paths:
//
// - Fault occurred inside our unwind window: reply with a modified thread state whose PC
//   points to the recovery trampoline, which performs a siglongjmp back out.
// - Fault is not ours: return KERN_FAILURE so the kernel continues down the chain and
//   delivers it to HotSpot as usual. Benchmarks confirm this path dispatches only once
//   without retries.
//
// ## Identifying whether a fault belongs to our unwind
//
// Ownership is determined by which thread stack contains the faulting stack pointer. Entering
// the unwind window records both the stack pointer at entry and the bottom of the current
// thread's stack in a global table; the Mach exception message carries the faulting SP, and
// we claim the fault only if it falls within that range. Two live threads cannot have
// overlapping stacks, so this check never misidentifies another thread.
//
// The bounds must come from the thread's actual stack allocation, never from a heuristic such
// as "within 1 MB of SP". An early prototype used such an estimate and crashed the JVM
// immediately: macOS allocates adjacent thread stacks back-to-back, and a typical thread stack
// is 512 KB to 1 MB, so a neighboring thread's normal SP fell right inside that 1 MB window.
//
// This check is the most critical invariant of the guard: misclaiming a fault steals HotSpot's
// implicit null checks, safepoint polls, and stack yellow/red zone traps, corrupting the JVM
// immediately. False negatives (falling back to default behavior) are acceptable; false
// positives are fatal.

#pragma once

#if defined(VLX_MACOS)

#include <cstdint>
#include <string>

namespace vlx {

// Recovery trampoline signature. The kernel rewrites the faulting thread's PC directly to
// this function, so it never returns normally and must exit via siglongjmp.
using MachGuardRecoveryFn = void (*)();

struct MachGuardStats {
    // Total exceptions delivered to thread-level ports. This count represents the fixed
    // overhead of the guard: each delivery is one round-trip to the exception server thread.
    int64_t exceptions_received;
    // Faults recognized as our unwind and redirected to the recovery PC.
    int64_t redirected;
    // Faults not belonging to us and returned via KERN_FAILURE to HotSpot.
    int64_t forwarded;
    // Number of threads currently armed with our thread-level exception port.
    int64_t armed_threads;
    // Cumulative calls and time spent arming thread ports, used to measure overhead.
    int64_t arm_calls;
    int64_t arm_nanos;
    // Cumulative thread-scan rounds and total nanoseconds spent scanning.
    int64_t scan_rounds;
    int64_t scan_nanos;
    // Unwind window entries skipped because the slot table was full (fell back to unguarded).
    int64_t window_overflow;
    // Threads skipped because another handler already occupied their thread exception port.
    int64_t skipped_taken;
    // Fault address and program counter of the most recently intercepted unwind fault.
    uintptr_t last_fault_addr;
    uintptr_t last_fault_pc;
};

// Starts the Mach exception server thread and allocates the port. `recovery` is the trampoline
// PC to which faulting unwind threads are redirected. On failure, writes a reason into `error`
// and returns false; callers should continue running without the Mach guard.
bool MachGuardStart(MachGuardRecoveryFn recovery, std::string* error);

// Restores all armed thread ports and stops the exception server thread.
void MachGuardStop();

// Returns true if the Mach exception guard is currently active.
bool MachGuardActive();

// Scans all threads in the process, arming newly created threads and cleaning up terminated
// ones. Called periodically by the drain thread; must NOT be called inside a signal handler.
void MachGuardScanThreads();

// ---- The following two functions run inside a signal handler and must be async-signal-safe ----

// Enters an unwind window: registers the calling thread's stack range and returns a slot index,
// or -1 if not registered.
//
// `sp_high` is the stack pointer upon entering the window, and `sp_low` is the lowest address
// of this thread's stack. The exception server thread compares the faulting SP against this
// interval before claiming the fault. **Must be the exact stack bounds of this thread**, never
// an estimated offset from SP -- adjacent thread stacks sit back-to-back, so overestimating
// would hijack normal faults on neighboring threads. Pass `sp_low == 0` when bounds are unknown
// to skip registration.
int MachGuardEnterWindow(uintptr_t sp_high, uintptr_t sp_low);

// Leaves the unwind window. `slot` is the value returned by EnterWindow; -1 is ignored.
void MachGuardLeaveWindow(int slot);

// Reads the recorded fault address for `slot` from the recovery trampoline, or 0 if none.
uintptr_t MachGuardFaultAddress(int slot);

void MachGuardFillStats(MachGuardStats* out);

// Logs the current task-level and thread-level Mach exception port state for diagnostics.
void MachGuardDumpPorts(const char* tag);

}  // namespace vlx

#endif  // VLX_MACOS
