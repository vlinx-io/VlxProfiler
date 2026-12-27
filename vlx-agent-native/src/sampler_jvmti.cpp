#include <atomic>
#include <chrono>
#include <cstring>
#include <thread>

#include "log.h"
#include "profiler.h"
#include "sampler.h"

namespace vlx {
namespace {

// Sampling quality counters. Semantics align with the signal sampler, except for units:
// here one "round" is a full sweep across platform threads and may collect stacks from
// multiple threads, so rounds and samples are not 1:1 and signal-style coverage does not apply.
std::atomic<int64_t> g_stat_rounds{0};
std::atomic<int64_t> g_stat_recorded{0};
std::atomic<int64_t> g_stat_no_identity{0};
std::atomic<int64_t> g_stat_trace_failed{0};

// Translate a JVMTI thread state bitmask into our profiler thread state taxonomy.
int32_t TranslateThreadState(jint jvmti_state) {
    if ((jvmti_state & JVMTI_THREAD_STATE_BLOCKED_ON_MONITOR_ENTER) != 0) {
        return 2;  // Blocked entering a synchronized monitor held by another thread
    }
    if ((jvmti_state & JVMTI_THREAD_STATE_SLEEPING) != 0 ||
        (jvmti_state & JVMTI_THREAD_STATE_WAITING) != 0 ||
        (jvmti_state & JVMTI_THREAD_STATE_PARKED) != 0) {
        return 1;  // Waiting / parked / sleeping
    }
    if ((jvmti_state & JVMTI_THREAD_STATE_RUNNABLE) != 0) {
        return 0;
    }
    if ((jvmti_state & JVMTI_THREAD_STATE_ALIVE) == 0) {
        return 5;  // Not yet started or already terminated
    }
    return 0;
}

// Check whether the top stack frame is blocked inside network or file I/O.
//
// When a thread waits on a socket or disk read, HotSpot still reports its JVMTI state as
// RUNNABLE because the Java thread is not parked on a JVM monitor; it is blocked inside a
// native syscall. Without reclassifying well-known I/O native frames, idle I/O wait time
// would inflate CPU Hot Spots.
int32_t RefineNativeState(Profiler* profiler, int32_t top_method_idx) {
    if (top_method_idx < 0) return -1;

    const auto& methods = profiler->methods().All();
    if (static_cast<size_t>(top_method_idx) >= methods.size()) return -1;
    const MethodInfo& info = methods[top_method_idx];

    // Only native methods can block inside an OS kernel syscall.
    if ((info.flags & 1) == 0) return -1;

    const auto& strings = profiler->strings().All();
    if (static_cast<size_t>(info.class_name_idx) >= strings.size()) return -1;
    const std::string& class_name = strings[info.class_name_idx];

    // HotSpot reports Reference.waitForReferencePendingList as RUNNABLE while waiting for
    // newly discovered references. Keep it classified as waiting so its wall-clock idle time
    // is not counted as CPU execution.
    if (class_name == "java/lang/ref/Reference" &&
        static_cast<size_t>(info.method_name_idx) < strings.size() &&
        strings[info.method_name_idx] == "waitForReferencePendingList") {
        return 1;
    }

    static const char* kNetPrefixes[] = {
        "java/net/", "sun/nio/ch/", "sun/net/", "io/netty/channel/",
    };
    for (const char* prefix : kNetPrefixes) {
        if (class_name.rfind(prefix, 0) == 0) return 3;  // Net I/O
    }

    static const char* kFilePrefixes[] = {
        "java/io/FileInputStream", "java/io/FileOutputStream", "java/io/RandomAccessFile",
        "sun/nio/fs/",
    };
    for (const char* prefix : kFilePrefixes) {
        if (class_name.rfind(prefix, 0) == 0) return 4;  // File I/O
    }
    return -1;
}

// Populate snapshot sampling statistics from JVMTI sampler counters.
//
// Only raw counts are populated; both coverage ratios are omitted because one JVMTI round
// inspects all threads at once, making (samples / rounds) the average active thread count
// per sweep rather than sampling coverage.
//
// JVMTI stack traces are only captured at safepoints, so counted loops or safepoint-free
// regions cannot be observed directly and exhibit safepoint bias (safepointBias = possible).
void FillJvmtiSamplingStats(SamplingStats* out) {
    out->signals_received = g_stat_rounds.load(std::memory_order_relaxed);
    out->samples_recorded = g_stat_recorded.load(std::memory_order_relaxed);
    out->no_thread_identity = g_stat_no_identity.load(std::memory_order_relaxed);
    out->trace_failed = g_stat_trace_failed.load(std::memory_order_relaxed);
    out->safepoint_bias = true;
    out->coverage_meaningful = false;
}

class JvmtiSampler : public Sampler {
public:
    explicit JvmtiSampler(Profiler* profiler) : profiler_(profiler) {}

    ~JvmtiSampler() override { Stop(); }

    bool Start(std::string* error) override {
        running_.store(true, std::memory_order_release);
        SetSamplingStatsProvider(&FillJvmtiSamplingStats);
        thread_ = std::thread([this]() { Run(); });
        return true;
    }

    void Stop() override {
        if (!running_.exchange(false)) return;
        if (thread_.joinable()) {
            thread_.join();
        }
    }

    const char* Name() const override { return "JVMTI"; }

private:
    void Run() {
        JavaVM* vm = profiler_->vm();
        JNIEnv* jni = nullptr;
        if (vm->AttachCurrentThreadAsDaemon(reinterpret_cast<void**>(&jni), nullptr) != JNI_OK) {
            VLX_ERROR("Failed to attach sampler thread to JVM; CPU sampling will collect no data");
            return;
        }

        // Record the sampler thread's own ID and skip it during sweeps so the sampler
        // does not pollute profiles with its own stack frames.
        ThreadLocalData* self = ThreadRegistry::CurrentUnsafe();
        int32_t self_thread_id = self != nullptr ? self->thread_id : -1;

        jvmtiEnv* jvmti = profiler_->jvmti();
        FindVirtualThreadFunctions(jvmti);
        const int max_depth = profiler_->options().max_stack_depth;
        const int64_t interval = profiler_->options().sample_interval_nanos;

        auto next_tick = std::chrono::steady_clock::now();
        while (running_.load(std::memory_order_acquire)) {
            next_tick += std::chrono::nanoseconds(interval);

            if (profiler_->IsCollecting()) {
                SampleOnce(jvmti, jni, max_depth, self_thread_id);
            }

            // Sleep until an absolute deadline rather than for a fixed duration so per-sweep
            // execution time does not accumulate into frequency drift over long sessions.
            auto now = std::chrono::steady_clock::now();
            if (next_tick > now) {
                std::this_thread::sleep_until(next_tick);
            } else {
                // Sampling fell behind schedule; reset deadline to now to avoid burst catch-up sweeps.
                next_tick = now;
            }
        }
        vm->DetachCurrentThread();
    }

    void FindVirtualThreadFunctions(jvmtiEnv* jvmti) {
        jint count = 0;
        jvmtiExtensionFunctionInfo* functions = nullptr;
        if (jvmti->GetExtensionFunctions(&count, &functions) != JVMTI_ERROR_NONE) return;
        for (jint i = 0; i < count; i++) {
            const auto& function = functions[i];
            if (std::strcmp(function.id, "com.sun.hotspot.functions.GetVirtualThread") == 0) {
                get_virtual_thread_ = function.func;
            } else if (std::strcmp(function.id, "com.sun.hotspot.functions.GetCarrierThread") == 0) {
                get_carrier_thread_ = function.func;
            }
            jvmti->Deallocate(reinterpret_cast<unsigned char*>(function.id));
            jvmti->Deallocate(reinterpret_cast<unsigned char*>(function.short_description));
            for (jint p = 0; p < function.param_count; p++) {
                jvmti->Deallocate(reinterpret_cast<unsigned char*>(function.params[p].name));
            }
            jvmti->Deallocate(reinterpret_cast<unsigned char*>(function.params));
            jvmti->Deallocate(reinterpret_cast<unsigned char*>(function.errors));
        }
        jvmti->Deallocate(reinterpret_cast<unsigned char*>(functions));
        if (profiler_->VirtualMountTrackingActive() &&
            (get_virtual_thread_ == nullptr || get_carrier_thread_ == nullptr)) {
            VLX_WARN("JVMTI virtual thread/carrier query extensions unavailable; mount ledger "
                     "remains active, but virtual thread CPU stacks are unavailable");
        }
    }

    void Record(jvmtiEnv* jvmti, const jvmtiStackInfo& info, ThreadLocalData* tls,
                int64_t now) {
        if (info.frame_count <= 0) {
            g_stat_trace_failed.fetch_add(1, std::memory_order_relaxed);
            return;
        }
        jmethodID method_buf[2048];
        jint bci_buf[2048];
        int frame_count = info.frame_count > 2048 ? 2048 : info.frame_count;
        for (int f = 0; f < frame_count; f++) {
            method_buf[f] = info.frame_buffer[f].method;
            bci_buf[f] = static_cast<jint>(info.frame_buffer[f].location);
        }
        int32_t stack_id = profiler_->InternStackFromFrames(method_buf, bci_buf, frame_count);
        if (stack_id < 0) {
            g_stat_trace_failed.fetch_add(1, std::memory_order_relaxed);
            return;
        }
        int32_t state = TranslateThreadState(info.state);
        if (state == 0) {
            int32_t top_method_idx =
                profiler_->methods().Intern(jvmti, method_buf[0], &profiler_->strings());
            int32_t native_state = RefineNativeState(profiler_, top_method_idx);
            if (native_state >= 0) state = native_state;
        }
        CpuSample sample;
        sample.timestamp = now - profiler_->base_nanos();
        sample.thread_id = tls->thread_id;
        sample.stack_id = stack_id;
        sample.thread_state = state;
        int64_t elapsed = tls->last_sample_nanos > 0 ? now - tls->last_sample_nanos
                                                    : profiler_->options().sample_interval_nanos;
        int64_t cap = profiler_->options().sample_interval_nanos * 4;
        sample.weight = elapsed > cap ? cap : elapsed;
        tls->last_sample_nanos = now;
        profiler_->AddCpuSample(sample);
        g_stat_recorded.fetch_add(1, std::memory_order_relaxed);
    }

    void SampleOnce(jvmtiEnv* jvmti, JNIEnv* jni, int max_depth, int32_t self_thread_id) {
        // GetAllStackTraces and extension queries allocate JNI local references. Because the
        // sampler thread runs for the lifetime of the JVM, pop a local frame every round.
        if (jni->PushLocalFrame(64) != JNI_OK) {
            jni->ExceptionClear();
            g_stat_trace_failed.fetch_add(1, std::memory_order_relaxed);
            return;
        }
        struct LocalFrame {
            JNIEnv* jni;
            ~LocalFrame() { jni->PopLocalFrame(nullptr); }
        } local_frame{jni};
        if (get_virtual_thread_ != nullptr && get_carrier_thread_ != nullptr) {
            SampleMountedThreads(jvmti, jni, max_depth, self_thread_id);
            return;
        }

        jvmtiStackInfo* stack_infos = nullptr;
        jint thread_count = 0;
        jvmtiError err = jvmti->GetAllStackTraces(max_depth, &stack_infos, &thread_count);
        g_stat_rounds.fetch_add(1, std::memory_order_relaxed);
        if (err != JVMTI_ERROR_NONE) {
            g_stat_trace_failed.fetch_add(1, std::memory_order_relaxed);
            return;
        }
        int64_t now = NanoTime();
        for (jint i = 0; i < thread_count; i++) {
            const auto& info = stack_infos[i];
            void* raw = nullptr;
            if (jvmti->GetThreadLocalStorage(info.thread, &raw) != JVMTI_ERROR_NONE ||
                raw == nullptr) {
                g_stat_no_identity.fetch_add(1, std::memory_order_relaxed);
                continue;
            }
            auto* tls = static_cast<ThreadLocalData*>(raw);
            if (tls->thread_id != self_thread_id) Record(jvmti, info, tls, now);
        }
        jvmti->Deallocate(reinterpret_cast<unsigned char*>(stack_infos));
    }

    void SampleMountedThreads(jvmtiEnv* jvmti, JNIEnv* jni, int max_depth,
                              int32_t self_thread_id) {
        jint thread_count = 0;
        jthread* threads = nullptr;
        jvmtiError err = jvmti->GetAllThreads(&thread_count, &threads);
        g_stat_rounds.fetch_add(1, std::memory_order_relaxed);
        if (err != JVMTI_ERROR_NONE) {
            g_stat_trace_failed.fetch_add(1, std::memory_order_relaxed);
            return;
        }
        for (jint i = 0; i < thread_count; i++) {
            void* raw = nullptr;
            if (jvmti->GetThreadLocalStorage(threads[i], &raw) != JVMTI_ERROR_NONE ||
                raw == nullptr) {
                g_stat_no_identity.fetch_add(1, std::memory_order_relaxed);
                continue;
            }
            auto* owner = static_cast<ThreadLocalData*>(raw);
            if (owner->thread_id == self_thread_id) continue;

            // GetAllThreads enumerates platform threads only. When a virtual thread is
            // currently mounted on a carrier, sample the virtual thread's stack; unmounted
            // virtual threads are never enumerated for CPU sampling.
            jthread virtual_thread = nullptr;
            bool mounted = get_virtual_thread_(jvmti, threads[i], &virtual_thread) ==
                               JVMTI_ERROR_NONE && virtual_thread != nullptr;
            int32_t mount_count = 0;
            if (mounted && profiler_->VirtualMountTrackingActive()) {
                raw = nullptr;
                if (jvmti->GetThreadLocalStorage(virtual_thread, &raw) != JVMTI_ERROR_NONE ||
                    raw == nullptr) {
                    g_stat_no_identity.fetch_add(1, std::memory_order_relaxed);
                    continue;
                }
                owner = static_cast<ThreadLocalData*>(raw);
                // The unmount callback fires before carrierThread is cleared. Checking carrier
                // identity alone would misattribute unmount transitions as active execution;
                // cross-check the mount ledger to confirm the same active mount spans the trace.
                if (owner->ledger.state.load(std::memory_order_acquire) != kVtLedgerMounted) {
                    continue;
                }
                mount_count = owner->ledger.mount_count.load(std::memory_order_relaxed);
            }
            jthread target = mounted ? virtual_thread : threads[i];
            jvmtiStackInfo* info = nullptr;
            // In HotSpot, a single-thread GetThreadListStackTraces uses a targeted thread-local
            // handshake whereas multi-thread lists force a global safepoint. Two global
            // safepoints per round would bias samples toward mount/unpark transitions and
            // starve pure compute loops.
            err = jvmti->GetThreadListStackTraces(1, &target, max_depth, &info);
            if (err != JVMTI_ERROR_NONE) {
                g_stat_trace_failed.fetch_add(1, std::memory_order_relaxed);
                continue;
            }
            if (mounted) {
                jthread carrier = nullptr;
                // The virtual thread may unmount or migrate during stack capture; only record
                // CPU samples if it is still runnable on the same carrier thread.
                if (get_carrier_thread_(jvmti, virtual_thread, &carrier) != JVMTI_ERROR_NONE ||
                    carrier == nullptr || jni->IsSameObject(carrier, threads[i]) != JNI_TRUE ||
                    TranslateThreadState(info->state) != 0) {
                    jvmti->Deallocate(reinterpret_cast<unsigned char*>(info));
                    continue;
                }
                if (profiler_->VirtualMountTrackingActive() &&
                    (owner->ledger.state.load(std::memory_order_acquire) != kVtLedgerMounted ||
                     owner->ledger.mount_count.load(std::memory_order_relaxed) != mount_count)) {
                    jvmti->Deallocate(reinterpret_cast<unsigned char*>(info));
                    continue;
                }
            }
            Record(jvmti, *info, owner, NanoTime());
            jvmti->Deallocate(reinterpret_cast<unsigned char*>(info));
        }
        jvmti->Deallocate(reinterpret_cast<unsigned char*>(threads));
    }

    Profiler* profiler_;
    std::atomic<bool> running_{false};
    std::thread thread_;
    jvmtiExtensionFunction get_virtual_thread_ = nullptr;
    jvmtiExtensionFunction get_carrier_thread_ = nullptr;
};

}  // namespace

std::unique_ptr<Sampler> CreateJvmtiSampler(Profiler* profiler) {
    return std::make_unique<JvmtiSampler>(profiler);
}

}  // namespace vlx
