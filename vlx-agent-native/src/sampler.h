#ifndef VLX_SAMPLER_H
#define VLX_SAMPLER_H

#include <cstdint>
#include <memory>
#include <string>
#include <utility>
#include <vector>

namespace vlx {

class Profiler;

class Sampler {
public:
    virtual ~Sampler() = default;
    virtual bool Start(std::string* error) = 0;
    virtual void Stop() = 0;
    virtual const char* Name() const = 0;
};

// Sampling quality statistics quantifying lost or failed samples during a recording.
//
// Written into the snapshot META section so the UI can report sampling coverage and failure
// breakdowns alongside Flame Graph and Call Tree views. Fields correspond 1-to-1 with the keys
// defined in `docs/snapshot-format.md` section 3.1.
struct SamplingStats {
    // Total sampling signals delivered (or timer rounds executed for the JVMTI sampler).
    int64_t signals_received = 0;
    // Samples successfully recorded into the snapshot/stream.
    int64_t samples_recorded = 0;
    // Samples dropped because the handoff ring buffer was full.
    int64_t samples_dropped_buffer = 0;
    // Signals skipped because the target thread identity could not be resolved.
    int64_t no_thread_identity = 0;
    // Total stack-trace capture failures.
    int64_t trace_failed = 0;
    // Breakdown by AsyncGetCallTrace error code (`first` = error code, `second` = count).
    // Codes are 0 or negative -- 0 means "no Java stack frames currently on thread".
    std::vector<std::pair<int32_t, int64_t>> trace_failed_by_code;
    // Whether this sampler installs a crash/jump guard around stack unwinding. True only for
    // signal sampling. When false, `backtraceGuarded` is omitted from META so "armed with 0
    // faults" is not conflated with "no guard layer present".
    bool has_backtrace_guard = false;
    // Unwinds intercepted by the fault recovery guard (each would otherwise crash the JVM).
    int64_t backtrace_guarded = 0;
    // Breakdown by unwind fault reason (`first` = pseudo-frame method name).
    std::vector<std::pair<const char*, int64_t>> backtrace_guarded_by_reason;
    // Sum of AsyncGetCallTrace codes 0, -3, and -4 ("thread was not executing Java code",
    // e.g., GC or JIT compiler threads). Excluded from the coverage denominator, whereas -5
    // and -6 ("running Java code, but stack was unwalkable") remain in the denominator as true
    // sampling losses.
    int64_t no_java_code_running = 0;
    // Whether samples are subject to safepoint bias (true for JVMTI, false for signal).
    bool safepoint_bias = false;
    // Whether `samples_recorded / eligible_signals` is a meaningful coverage ratio. False for
    // JVMTI `GetAllStackTraces` rounds, where one round captures multiple threads at once.
    bool coverage_meaningful = false;
};

// Registers a callback used by snapshot writing to retrieve sampling quality counters.
//
// Decoupled from `Sampler` instance lifetime because snapshot finalization on JVM exit can run
// after the sampler has stopped or been destroyed, while the underlying atomic counters remain
// valid for the lifetime of the process.
using SamplingStatsProvider = void (*)(SamplingStats*);
void SetSamplingStatsProvider(SamplingStatsProvider provider);

// Fills `out` with sampling quality statistics for the active/completed run, or returns false
// if no sampler has been started.
bool GetSamplingStats(SamplingStats* out);

// Creates a sampler backed by a periodic background thread calling JVMTI `GetAllStackTraces`.
//
// Available on all platforms, but subject to safepoint bias: threads without safepoints (such
// as counted loops without calls) cannot be observed until the next safepoint, shifting hot
// spots.
std::unique_ptr<Sampler> CreateJvmtiSampler(Profiler* profiler);

#if defined(VLX_UNIX)
// Creates a timer-signal sampler that calls HotSpot `AsyncGetCallTrace` inside the signal
// handler. Free of safepoint bias with lower overhead, Unix-only; falls back to JVMTI sampling
// if `AsyncGetCallTrace` cannot be resolved via `dlsym`.
std::unique_ptr<Sampler> CreateSignalSampler(Profiler* profiler);

// Eagerly touches all `__thread` variables used by the signal handler from normal execution
// context on the **calling thread**.
//
// Required on macOS because Darwin allocates `__thread` storage lazily: the first access on a
// thread enters dyld `_tlv_get_addr` -> `ThreadLocalVariables::instantiateVariable`, which
// calls `malloc`. Because signal-handler TLS variables (`tl_walk_active`, etc.) are otherwise
// touched only inside `SIGPROF`, the very first signal arriving on a thread inside `malloc`
// would deadlock on the allocator lock (`tls_model("initial-exec")` prevents this on Linux
// ELF, but Darwin ignores that attribute; see `docs/zero-allocation-audit.md` section 5).
//
// Priming TLS during `ThreadStart` pre-allocates the block so subsequent signal-handler
// accesses take the lock-free `_tlv_get_addr` fast path.
void PrimeSignalHandlerThreadLocals();

// Records threads that already exist prior to collector startup in dynamic attach mode.
// The signal handler queries `GetEnv` on the fly only for those pre-existing threads and skips
// any newer thread lacking a cached `JNIEnv` (calling `GetEnv` on an unprimed thread can
// allocate and deadlock). Unused when loaded at JVM startup via `Agent_OnLoad`.
void RecordPreAttachThreads();
#endif

}  // namespace vlx

#endif  // VLX_SAMPLER_H
