#include "gc_match.h"
#include "profiler.h"

#include <algorithm>
#include <chrono>
#include <ctime>
#include <cstring>
#include <iterator>
#include <thread>

// `getpid` lives in different headers on Unix vs. Windows (`_getpid`).
#if defined(VLX_WINDOWS)
#include <process.h>
#else
#include <unistd.h>
#endif

#include "collectors.h"
#include "cpu_recording.h"
#include "live_channel.h"
#include "log.h"
#include "sampler.h"
#include "trigger_engine.h"

namespace vlx {
namespace {

std::unique_ptr<Sampler> g_sampler;
std::unique_ptr<TelemetryCollector> g_telemetry;
std::unique_ptr<TriggerEngine> g_triggers;
// Live connection to the analysis server. Null when `server=` is unset (no background threads spawned).
std::unique_ptr<LiveChannel> g_live;
std::thread g_control_thread;
bool g_control_thread_started = false;

// Periodic platform thread-state polling thread.
//
// Needed because JVMTI monitor callbacks only cover `synchronized` contention/waits, whereas
// `Thread.sleep`, `LockSupport.park`, and blocking socket/file I/O emit no JVMTI events.
// Polling all platform threads periodically (default 100 ms) and recording only state changes
// fills in waiting/I/O spans on the thread timeline.
std::thread g_state_thread;
std::atomic<bool> g_state_thread_running{false};

// Tracks whether the calling thread already holds `finalize_mutex_`.
//
// `Finalize` can fire `jvmExit` triggers whose actions invoke guarded heap-dump or snapshot-save
// entry points on the **same thread**. Because `std::timed_mutex` is non-recursive, re-locking it
// on the owning thread would stall for the 5-minute timeout and drop the snapshot. This
// thread-local flag permits same-thread re-entrancy while preserving full cross-thread mutual
// exclusion.
thread_local bool t_holds_finalize_lock = false;

class FinalizeGuard {
public:
    FinalizeGuard(std::timed_mutex* mutex, std::chrono::minutes timeout) : mutex_(mutex) {
        if (t_holds_finalize_lock) {
            reentrant_ = true;
            owns_ = true;
            return;
        }
        owns_ = mutex_->try_lock_for(timeout);
        if (owns_) t_holds_finalize_lock = true;
    }
    ~FinalizeGuard() {
        if (owns_ && !reentrant_) {
            t_holds_finalize_lock = false;
            mutex_->unlock();
        }
    }
    bool owns_lock() const { return owns_; }

    FinalizeGuard(const FinalizeGuard&) = delete;
    FinalizeGuard& operator=(const FinalizeGuard&) = delete;

private:
    std::timed_mutex* mutex_;
    bool owns_ = false;
    bool reentrant_ = false;
};

// True while the current thread is serializing a snapshot.
//
// Snapshot serialization holds `events_mutex_` and makes JNI calls (e.g., reading JVM system
// properties) that allocate Java strings. If JVMTI `SampledObjectAlloc` fires on one of those
// allocations on the **same thread**, `OnSampledObjectAlloc` would re-acquire `events_mutex_`
// and self-deadlock. Suppressing collection callbacks on the snapshot-writing thread prevents
// that deadlock and avoids attributing internal profiler allocations to the application.
thread_local bool t_writing_snapshot = false;
thread_local bool t_live_instrument_snapshot = false;

// Evict at least 1/4 of retained events per trim pass so subsequent events do not trigger a
// full-table scan on every insertion once the cap is reached.
constexpr int kTrimNumerator = 1;
constexpr int kTrimDenominator = 4;

// Removes events with `timestamp < cutoff` and returns the number of removed records.
// Uses `std::remove_if` rather than erasing a prefix because concurrent writers produce
// nearly-ordered rather than strictly monotonic timestamps.
template <typename T>
int64_t EraseOlderThan(std::vector<T>* events, int64_t cutoff) {
    if (events->empty()) return 0;
    auto keep_end = std::remove_if(events->begin(), events->end(),
                                   [cutoff](const T& e) { return e.timestamp < cutoff; });
    int64_t removed = static_cast<int64_t>(std::distance(keep_end, events->end()));
    events->erase(keep_end, events->end());
    return removed;
}

bool StartsWith(const char* text, const char* prefix) {
    while (*prefix != '\0') {
        if (*text != *prefix) return false;
        text++;
        prefix++;
    }
    return true;
}



std::string ReasonPrefix(const char* reason) {
    if (reason == nullptr || reason[0] == '\0') return std::string();
    std::string s(reason);
    if (s.back() != ' ') s.push_back(' ');
    return s;
}

// Releases a JVMTI-allocated `jthread` array along with its local JNI references.
void ReleaseThreadArray(jvmtiEnv* jvmti, JNIEnv* jni, jthread* threads, jint count) {
    if (threads == nullptr) return;
    if (jni != nullptr) {
        for (jint i = 0; i < count; i++) {
            if (threads[i] != nullptr) jni->DeleteLocalRef(threads[i]);
        }
    }
    jvmti->Deallocate(reinterpret_cast<unsigned char*>(threads));
}

// Maximum query latency (200 us) within which a `GetObjectMonitorUsage` owner reading is
// accepted as contemporaneous with contention start.
//
// `GetObjectMonitorUsage` triggers a global safepoint VM operation in HotSpot (measured up to
// 151 ms under heavy lock contention). When the query takes too long, the lock may have changed
// hands multiple times since `block_start_nanos`, and pairing stale owners across adjacent blocks
// creates false wait-for cycles. Stale readings are discarded (`owner = -1`); true deadlocks are
// resolved accurately at snapshot time by `ResolveStuckThreads`.
constexpr int64_t kOwnerFreshnessNanos = 200000;  // 200 us

// Direct self-timing counters for monitor callbacks and thread-state polling so overhead on
// application threads can be reported accurately independent of benchmark throughput noise.
std::atomic<int64_t> g_monitor_callback_count{0};
std::atomic<int64_t> g_monitor_callback_nanos{0};
std::atomic<int64_t> g_state_poll_count{0};
std::atomic<int64_t> g_state_poll_nanos{0};
// Count and cumulative duration of 1-frame stack peeks performed during polling to classify I/O.
std::atomic<int64_t> g_state_peek_count{0};
std::atomic<int64_t> g_state_peek_nanos{0};

// Virtual thread mount-tracking overhead counters (callbacks scale with park/unpark transitions).
std::atomic<int64_t> g_vt_mount_count{0};
std::atomic<int64_t> g_vt_unmount_count{0};
std::atomic<int64_t> g_vt_mount_nanos{0};
// Mount/unmount callbacks whose virtual thread had no registered TLS (expected only for virtual
// threads created before dynamic attach).
std::atomic<int64_t> g_vt_mount_orphan{0};
// Unmount callbacks where the underlying carrier thread had no registered TLS (possible after
// dynamic attach onto pre-existing carrier threads).
std::atomic<int64_t> g_vt_no_carrier{0};

// Latency and staleness counters for `GetObjectMonitorUsage` owner lookups.
std::atomic<int64_t> g_owner_query_count{0};
std::atomic<int64_t> g_owner_query_nanos{0};
std::atomic<int64_t> g_owner_query_max_nanos{0};
std::atomic<int64_t> g_owner_query_stale{0};

int32_t MonitorOwnerOf(jvmtiEnv* jvmti, JNIEnv* jni, jobject monitor, int64_t* elapsed_nanos) {
    *elapsed_nanos = 0;
    if (monitor == nullptr) return -1;
    int64_t begin = NanoTime();
    jvmtiMonitorUsage usage;
    std::memset(&usage, 0, sizeof(usage));
    jvmtiError err = jvmti->GetObjectMonitorUsage(monitor, &usage);
    int64_t elapsed = NanoTime() - begin;
    *elapsed_nanos = elapsed;
    g_owner_query_count.fetch_add(1, std::memory_order_relaxed);
    g_owner_query_nanos.fetch_add(elapsed, std::memory_order_relaxed);
    int64_t previous_max = g_owner_query_max_nanos.load(std::memory_order_relaxed);
    while (elapsed > previous_max &&
           !g_owner_query_max_nanos.compare_exchange_weak(previous_max, elapsed,
                                                          std::memory_order_relaxed)) {
    }
    if (err != JVMTI_ERROR_NONE) {
        return -1;
    }
    int32_t owner = ThreadIdOf(jvmti, usage.owner);
    if (usage.owner != nullptr && jni != nullptr) {
        jni->DeleteLocalRef(usage.owner);
    }
    // Always free JVMTI-allocated waiter arrays and local refs to prevent JNI local-ref leaks
    // under heavy contention.
    ReleaseThreadArray(jvmti, jni, usage.waiters, usage.waiter_count);
    ReleaseThreadArray(jvmti, jni, usage.notify_waiters, usage.notify_waiter_count);
    return owner;
}

// Fallback positional eviction removing the leading 1/4 of `events` when all timestamps cluster
// within an indivisible window.
template <typename T>
int64_t EraseOldestByPosition(std::vector<T>* events) {
    size_t count = events->size() * kTrimNumerator / kTrimDenominator;
    if (count == 0) return 0;
    events->erase(events->begin(), events->begin() + static_cast<ptrdiff_t>(count));
    return static_cast<int64_t>(count);
}

}  // namespace

// Translates JVMTI thread state flags into snapshot thread state codes.
//
// Must match `TranslateThreadState` in `sampler_jvmti.cpp`. Only distinguishes Runnable,
// Waiting, Blocked, and Inactive; network and file I/O appear as `RUNNABLE` to JVMTI while
// blocked in native syscalls and are refined via `RefineIoStateOfThread` when `IN_NATIVE` is set.
int32_t TranslateThreadState(jint jvmti_state) {
    if ((jvmti_state & JVMTI_THREAD_STATE_BLOCKED_ON_MONITOR_ENTER) != 0) {
        return kThreadStateBlocked;
    }
    if ((jvmti_state & JVMTI_THREAD_STATE_SLEEPING) != 0 ||
        (jvmti_state & JVMTI_THREAD_STATE_WAITING) != 0 ||
        (jvmti_state & JVMTI_THREAD_STATE_PARKED) != 0) {
        return kThreadStateWaiting;
    }
    if ((jvmti_state & JVMTI_THREAD_STATE_RUNNABLE) != 0) {
        return kThreadStateRunnable;
    }
    if ((jvmti_state & JVMTI_THREAD_STATE_ALIVE) == 0) {
        return kThreadStateInactive;
    }
    return kThreadStateRunnable;
}

// Returns our internal thread ID for `thread`, or -1 if unregistered.
int32_t ThreadIdOf(jvmtiEnv* jvmti, jthread thread) {
    if (thread == nullptr) return -1;
    void* raw = nullptr;
    if (jvmti->GetThreadLocalStorage(thread, &raw) != JVMTI_ERROR_NONE || raw == nullptr) {
        return -1;
    }
    return static_cast<ThreadLocalData*>(raw)->thread_id;
}

// Returns a stable identity hash for `monitor` within the current JVM run (`GetObjectHashCode`).
//
// Sufficient to group monitor contention events by lock instance and verify deadlock wait edges
// without pinning `jobject` global references (which would leak target objects until shutdown).
// **Not equal to heap snapshot object IDs**, which are assigned sequentially only during heap
// traversal. Stored in the `monitorObjectId` snapshot field (`docs/snapshot-format.md` 3.11).
int64_t MonitorIdentity(jvmtiEnv* jvmti, jobject monitor) {
    jint hash = 0;
    if (monitor == nullptr || jvmti->GetObjectHashCode(monitor, &hash) != JVMTI_ERROR_NONE) {
        return 0;
    }
    int64_t id = static_cast<int64_t>(static_cast<uint32_t>(hash));
    // 0 means "instance not recorded" in the snapshot format; remap a rare zero hash to 1.
    return id == 0 ? 1 : id;
}

int32_t ClassifyIoByClassName(const char* class_name) {
    if (class_name == nullptr) return -1;

    static const char* kNetPrefixes[] = {
        "java/net/", "sun/nio/ch/", "sun/net/", "io/netty/channel/",
    };
    for (const char* prefix : kNetPrefixes) {
        if (StartsWith(class_name, prefix)) return kThreadStateNetIo;
    }

    static const char* kFilePrefixes[] = {
        "java/io/FileInputStream", "java/io/FileOutputStream", "java/io/RandomAccessFile",
        "sun/nio/fs/",
    };
    for (const char* prefix : kFilePrefixes) {
        if (StartsWith(class_name, prefix)) return kThreadStateFileIo;
    }
    return -1;
}

// Single monotonic clock source across the entire native agent.
//
// Must use `clock_gettime(CLOCK_MONOTONIC)` on Unix rather than `std::chrono::steady_clock`
// because the signal handler must use async-signal-safe `clock_gettime(CLOCK_MONOTONIC)`, and
// on macOS `steady_clock` (`CLOCK_UPTIME_RAW`) has a different epoch (measured ~9.4 s apart),
// which would skew CPU sample timestamps relative to allocations/monitors and corrupt window
// trimming.
int64_t NanoTime() {
#if defined(VLX_UNIX)
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + ts.tv_nsec;
#else
    // Windows lacks `clock_gettime` and uses JVMTI sampling without POSIX signal handlers,
    // so `steady_clock` is consistent across all collectors on Windows.
    return std::chrono::duration_cast<std::chrono::nanoseconds>(
               std::chrono::steady_clock::now().time_since_epoch())
        .count();
#endif
}

int64_t VirtualMountCount() { return g_vt_mount_count.load(std::memory_order_relaxed); }
int64_t VirtualUnmountCount() { return g_vt_unmount_count.load(std::memory_order_relaxed); }
int64_t VirtualMountNanos() { return g_vt_mount_nanos.load(std::memory_order_relaxed); }
int64_t VirtualMountOrphanCount() { return g_vt_mount_orphan.load(std::memory_order_relaxed); }
int64_t VirtualNoCarrierCount() { return g_vt_no_carrier.load(std::memory_order_relaxed); }

int64_t WallMillis() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
               std::chrono::system_clock::now().time_since_epoch())
        .count();
}

Profiler& Profiler::Instance() {
    static Profiler instance;
    return instance;
}

bool Profiler::Init(JavaVM* vm, jvmtiEnv* jvmti, const Options& options, std::string* error) {
    vm_ = vm;
    jvmti_ = jvmti;
    options_ = options;
    base_nanos_ = NanoTime();
    start_wall_millis_ = WallMillis();

    telemetry_.assign(14, {});  // Must match `VlxFormat.TELEMETRY_CHANNEL_COUNT`
    threads_.SetMaxVirtualThreads(options_.max_virtual_threads);

    // Initialize per-category recording gates from startup options. Categories disabled at
    // startup cannot be enabled later by triggers because their JVMTI callbacks are only
    // subscribed during `Agent_OnLoad`.
    record_cpu_.store(options_.sample_cpu, std::memory_order_release);
    record_alloc_.store(options_.sample_alloc, std::memory_order_release);
    record_monitors_.store(options_.record_monitors, std::memory_order_release);
    record_probes_.store(options_.record_probes, std::memory_order_release);
    record_telemetry_.store(options_.record_telemetry, std::memory_order_release);
    record_thread_states_.store(options_.record_thread_states, std::memory_order_release);

    if (!options_.triggers.empty() || !options_.server_host.empty()) {
        g_triggers = std::make_unique<TriggerEngine>(this, options_.triggers);
        // Certain JVMTI capabilities (such as `ResourceExhausted`) can only be requested during
        // `Agent_OnLoad`, before `VMInit`.
        g_triggers->PrepareEarly(vm);
    }

    running_.store(true, std::memory_order_release);
    // Keep `collecting_` false until `StartCollectors`: direct JVMTI callbacks (allocations,
    // monitors) check this flag before collectors are ready.
    collecting_.store(false, std::memory_order_release);
    return true;
}

std::vector<ProbeInfo> Profiler::ProbeSnapshot() const {
    std::lock_guard<std::mutex> lock(probes_mutex_);
    return probes_;
}

bool Profiler::TakeThreadDumpNow(const std::string& path, const std::string& label,
                                 std::string* error) {
    if (!g_triggers) {
        *error = "Thread dump engine is not initialized; enable live server connection or thread "
                 "dump triggers at attach time";
        return false;
    }
    return g_triggers->TakeThreadDumpNow(path, label, error);
}

bool Profiler::RunGcNow(std::string* error) {
    if (jvmti_ == nullptr) {
        *error = "JVMTI environment is not available";
        return false;
    }
    // Use JVMTI `ForceGarbageCollection` rather than `System.gc()`, which silently becomes a
    // no-op when `-XX:+DisableExplicitGC` is set.
    jvmtiError err = jvmti_->ForceGarbageCollection();
    if (err != JVMTI_ERROR_NONE) {
        *error = "ForceGarbageCollection failed with JVMTI error " + std::to_string(err);
        return false;
    }
    return true;
}

LiveHelloInfo Profiler::BuildHelloInfo() {
    LiveHelloInfo info;
    info.agent_version = "1.0.0";
#if defined(VLX_WINDOWS)
    info.pid = static_cast<int64_t>(::_getpid());
#else
    info.pid = static_cast<int64_t>(::getpid());
#endif
    unsigned cpus = std::thread::hardware_concurrency();
    info.cpu_count = static_cast<int32_t>(cpus == 0 ? 1u : cpus);
    // Convert monotonic `base_nanos_` into epoch milliseconds by subtracting elapsed monotonic time.
    info.start_millis = static_cast<int64_t>(std::chrono::duration_cast<std::chrono::milliseconds>(
                                                 std::chrono::system_clock::now().time_since_epoch())
                                                 .count()) -
                        (NanoTime() - base_nanos_) / 1000000;

    if (options_.sample_cpu) info.enabled_recordings |= 1;
    if (options_.sample_alloc) info.enabled_recordings |= 1 << 1;
    if (options_.record_monitors) info.enabled_recordings |= 1 << 2;
    if (options_.record_probes) info.enabled_recordings |= 1 << 3;
    if (options_.record_telemetry) info.enabled_recordings |= 1 << 4;

    JNIEnv* jni = nullptr;
    if (vm_ == nullptr ||
        vm_->GetEnv(reinterpret_cast<void**>(&jni), JNI_VERSION_1_8) != JNI_OK || jni == nullptr) {
        // Leave JVM system properties blank rather than aborting the live session if JNI is unavailable.
        return info;
    }
    jclass system = jni->FindClass("java/lang/System");
    jmethodID get_property =
        system == nullptr ? nullptr
                          : jni->GetStaticMethodID(system, "getProperty",
                                                   "(Ljava/lang/String;)Ljava/lang/String;");
    auto read = [&](const char* name) -> std::string {
        if (get_property == nullptr) return std::string();
        jstring key = jni->NewStringUTF(name);
        auto value = reinterpret_cast<jstring>(
            jni->CallStaticObjectMethod(system, get_property, key));
        std::string out;
        if (jni->ExceptionCheck()) {
            jni->ExceptionClear();
        } else if (value != nullptr) {
            const char* chars = jni->GetStringUTFChars(value, nullptr);
            if (chars != nullptr) {
                out = chars;
                jni->ReleaseStringUTFChars(value, chars);
            }
        }
        if (value != nullptr) jni->DeleteLocalRef(value);
        if (key != nullptr) jni->DeleteLocalRef(key);
        return out;
    };
    info.jvm_version = read("java.version");
    info.jvm_vendor = read("java.vm.vendor");
    info.os_name = read("os.name");
    info.os_arch = read("os.arch");
    info.process_name = read("sun.java.command");
    if (system != nullptr) jni->DeleteLocalRef(system);
    return info;
}

bool Profiler::StartCollectors(std::string* error) {
    if (!running_.load(std::memory_order_acquire)) {
        *error = "Cannot start collectors before Profiler::Init";
        return false;
    }

    // Defer collection until the control timer fires if `delay=` was configured.
    collecting_.store(options_.delay_nanos == 0, std::memory_order_release);

    if (options_.sample_cpu) {
#if defined(VLX_UNIX)
        if (options_.sampler == SamplerKind::kSignal) {
            g_sampler = CreateSignalSampler(this);
        } else {
            g_sampler = CreateJvmtiSampler(this);
        }
#else
        g_sampler = CreateJvmtiSampler(this);
#endif
        std::string sampler_error;
        if (!g_sampler->Start(&sampler_error)) {
            VLX_WARN("%s sampler failed to start (%s); falling back to JVMTI sampling",
                     g_sampler->Name(), sampler_error.c_str());
            g_sampler.reset();
            g_sampler = CreateJvmtiSampler(this);
            if (!g_sampler->Start(&sampler_error)) {
                *error = "Failed to start sampler: " + sampler_error;
                return false;
            }
        }
        VLX_INFO("CPU sampling started (sampler: %s)", g_sampler->Name());
    }

    if (options_.record_telemetry) {
        g_telemetry = std::make_unique<TelemetryCollector>(this);
        std::string telemetry_error;
        if (!g_telemetry->Start(&telemetry_error)) {
            VLX_WARN("Failed to start telemetry collector (%s); other collectors are unaffected",
                     telemetry_error.c_str());
            g_telemetry.reset();
        }
    }

    if (options_.record_thread_states && options_.thread_state_interval_nanos > 0) {
        // Escape hatch via environment variable to disable 1-frame I/O stack peeks during polling
        // without rebuilding the agent if stack peeking ever proves costly in a specific runtime.
        const char* io_switch = std::getenv("VLX_THREAD_STATE_IO");
        if (io_switch != nullptr && std::string(io_switch) == "off") {
            refine_io_state_ = false;
            VLX_INFO("Thread state I/O classification disabled; network and file waits will "
                     "appear as Runnable on the timeline");
        }
        g_state_thread_running.store(true, std::memory_order_release);
        g_state_thread = std::thread([this]() {
            JNIEnv* jni = nullptr;
            // Attach as a daemon thread so JVMTI thread queries work without blocking JVM exit.
            if (vm_->AttachCurrentThreadAsDaemon(reinterpret_cast<void**>(&jni), nullptr) !=
                JNI_OK) {
                VLX_WARN("Failed to attach thread state polling thread to JVM; timeline will only "
                         "show monitor-driven state changes");
                return;
            }
            const int64_t interval = options_.thread_state_interval_nanos;
            auto next_tick = std::chrono::steady_clock::now();
            while (g_state_thread_running.load(std::memory_order_acquire)) {
                next_tick += std::chrono::nanoseconds(interval);
                PollThreadStates(jni);
                auto now = std::chrono::steady_clock::now();
                if (next_tick > now) {
                    std::this_thread::sleep_until(next_tick);
                } else {
                    next_tick = now;
                }
            }
            vm_->DetachCurrentThread();
        });
        VLX_INFO("Thread state polling started (interval: %lld ms)",
                 static_cast<long long>(options_.thread_state_interval_nanos / 1000000));
    }

    // Live channel: gather JNI handshake properties here while on an attached JVM thread.
    // Connection failures are non-fatal; the live worker reconnects with backoff while local
    // recording and exit snapshots continue normally.
    if (!options_.server_host.empty()) {
        g_live = std::make_unique<LiveChannel>(this);
        g_live->Start(options_.server_host, options_.server_port, options_.server_token,
                      BuildHelloInfo());
        VLX_INFO("Live channel started (target: %s:%d); connection failures do not affect local "
                 "recording",
                 options_.server_host.c_str(), options_.server_port);
        if (options_.mbean_read_only) {
            SetMBeanReadOnly(this, true);
            VLX_INFO("%s", "MBean browser set to read-only; attribute writes and operation "
                           "invocations are disabled");
        }
    }

    StartDelayTimerIfNeeded();

    // Start triggers last (its polling thread also attaches to the JVM and requires `VMInit`).
    if (g_triggers) {
        std::string trigger_error;
        if (!g_triggers->Start(&trigger_error)) {
            VLX_WARN("Failed to start trigger engine (%s); profiling continues unaffected",
                     trigger_error.c_str());
        } else {
            g_triggers->FireJvmStart();
        }
    }
    return true;
}

void Profiler::StartDelayTimerIfNeeded() {
    if (options_.delay_nanos == 0 && options_.duration_nanos == 0) {
        return;
    }

    g_control_thread_started = true;
    g_control_thread = std::thread([this]() {
        JNIEnv* jni = nullptr;
        // Attach as a daemon thread so JVMTI snapshot writes work without preventing JVM exit.
        if (vm_->AttachCurrentThreadAsDaemon(reinterpret_cast<void**>(&jni), nullptr) != JNI_OK) {
            VLX_ERROR("Failed to attach control thread to JVM; startup delay and recording "
                      "duration will not take effect");
            return;
        }

        if (options_.delay_nanos > 0) {
            std::this_thread::sleep_for(std::chrono::nanoseconds(options_.delay_nanos));
            if (!running_.load(std::memory_order_acquire)) {
                vm_->DetachCurrentThread();
                return;
            }
            collecting_.store(true, std::memory_order_release);
            VLX_INFO("Startup delay elapsed; recording started");
        }

        if (options_.duration_nanos > 0) {
            std::this_thread::sleep_for(std::chrono::nanoseconds(options_.duration_nanos));
            if (!running_.load(std::memory_order_acquire)) {
                vm_->DetachCurrentThread();
                return;
            }
            collecting_.store(false, std::memory_order_release);
            Finalize("Recording duration elapsed");
        }
        vm_->DetachCurrentThread();
    });
}

void Profiler::Stop() {
    if (!running_.exchange(false)) {
        return;
    }
    collecting_.store(false, std::memory_order_release);

    // Stop the live channel first so its socket closes and unblocks `recv` immediately without
    // queuing shutdown noise.
    if (g_live) {
        g_live->Stop();
        g_live.reset();
    }

    // Stop triggers before tearing down collectors while the JVM is still live.
    if (g_triggers) {
        g_triggers->Stop();
        g_triggers.reset();
    }
    if (g_sampler) {
        g_sampler->Stop();
        g_sampler.reset();
    }
    if (g_telemetry) {
        g_telemetry->Stop();
        g_telemetry.reset();
    }
    if (g_state_thread_running.exchange(false) && g_state_thread.joinable()) {
        // Join before returning so the attached polling thread detaches cleanly before VM teardown.
        g_state_thread.join();
    }
    if (g_control_thread_started && g_control_thread.joinable()) {
        g_control_thread.detach();
        g_control_thread_started = false;
    }

    int64_t dropped = dropped_events_.load(std::memory_order_relaxed);
    if (dropped > 0) {
        VLX_WARN("Dropped %lld events during recording due to insufficient buffer capacity",
                 static_cast<long long>(dropped));
    }

    // Report retention-cap evictions separately from ring-buffer drops since their causes and
    // tuning knobs (`maxevents` / `maxeventbytes` vs. `buffer`) differ.
    int64_t trimmed = 0;
    int64_t trims = 0;
    {
        std::lock_guard<std::mutex> lock(events_mutex_);
        trimmed = events_dropped_by_limit_;
        trims = event_trim_count_;
    }
    if (trimmed > 0) {
        VLX_INFO("Event limit reached %lld times, dropping %lld oldest events; "
                 "increase maxevents / maxeventbytes to retain a longer window",
                 static_cast<long long>(trims), static_cast<long long>(trimmed));
    }
    // Report monitor-callback self-overhead relative to wall recording elapsed time.
    int64_t callbacks = g_monitor_callback_count.load(std::memory_order_relaxed);
    int64_t elapsed = NanoTime() - base_nanos_;
    if (callbacks > 0 && elapsed > 0) {
        int64_t spent = g_monitor_callback_nanos.load(std::memory_order_relaxed);
        VLX_INFO("Monitor callbacks: %lld calls, %lld ms total, %lld us avg; "
                 "recording elapsed %lld s (%.2f%% of one thread)",
                 static_cast<long long>(callbacks), static_cast<long long>(spent / 1000000),
                 static_cast<long long>(spent / callbacks / 1000),
                 static_cast<long long>(elapsed / 1000000000),
                 static_cast<double>(spent) * 100.0 / static_cast<double>(elapsed));
    }
    int64_t polls = g_state_poll_count.load(std::memory_order_relaxed);
    if (polls > 0 && elapsed > 0) {
        int64_t spent = g_state_poll_nanos.load(std::memory_order_relaxed);
        VLX_INFO("Thread state polling: %lld rounds, %lld ms total, %lld us avg "
                 "(%.2f%% of one thread)",
                 static_cast<long long>(polls), static_cast<long long>(spent / 1000000),
                 static_cast<long long>(spent / polls / 1000),
                 static_cast<double>(spent) * 100.0 / static_cast<double>(elapsed));
        int64_t peeks = g_state_peek_count.load(std::memory_order_relaxed);
        if (peeks > 0) {
            int64_t peek_spent = g_state_peek_nanos.load(std::memory_order_relaxed);
            VLX_INFO("  I/O stack peeks: %lld calls (%.1f per round), "
                     "%lld us total (%.1f%% of polling time)",
                     static_cast<long long>(peeks),
                     static_cast<double>(peeks) / static_cast<double>(polls),
                     static_cast<long long>(peek_spent / 1000),
                     static_cast<double>(peek_spent) * 100.0 / static_cast<double>(spent));
        }
    }

    int64_t owner_queries = g_owner_query_count.load(std::memory_order_relaxed);
    if (owner_queries > 0) {
        VLX_INFO("Monitor owner queries: %lld calls, %lld ms total, %lld us max, "
                 "%lld discarded as stale",
                 static_cast<long long>(owner_queries),
                 static_cast<long long>(g_owner_query_nanos.load(std::memory_order_relaxed) /
                                        1000000),
                 static_cast<long long>(g_owner_query_max_nanos.load(std::memory_order_relaxed) /
                                        1000),
                 static_cast<long long>(g_owner_query_stale.load(std::memory_order_relaxed)));
    }
    int64_t overflow = threads_.VirtualOverflowCount();
    if (overflow > 0) {
        VLX_INFO("%lld virtual threads exceeded the registration limit and were merged into an "
                 "aggregated bucket; increase maxvthreads to track them individually",
                 static_cast<long long>(overflow));
    }

    // Virtual thread mount-tracking overhead summary.
    int64_t mounts = g_vt_mount_count.load(std::memory_order_relaxed);
    if (mounts > 0 && elapsed > 0) {
        int64_t spent = g_vt_mount_nanos.load(std::memory_order_relaxed);
        VLX_INFO("Virtual thread mount tracking: %lld mounts, %lld unmounts, %lld ms callback "
                 "time, %lld ns avg (%.2f%% of one thread)",
                 static_cast<long long>(mounts),
                 static_cast<long long>(g_vt_unmount_count.load(std::memory_order_relaxed)),
                 static_cast<long long>(spent / 1000000),
                 static_cast<long long>(spent / mounts),
                 static_cast<double>(spent) * 100.0 / static_cast<double>(elapsed));
        int64_t orphans = g_vt_mount_orphan.load(std::memory_order_relaxed);
        if (orphans > 0) {
            VLX_INFO("  %lld mount/unmount events had no matching virtual thread record and were "
                     "skipped",
                     static_cast<long long>(orphans));
        }
        int64_t no_carrier = g_vt_no_carrier.load(std::memory_order_relaxed);
        if (no_carrier > 0) {
            VLX_INFO("  %lld unmounts could not resolve the carrier thread TLS; subsequent samples "
                     "on that OS thread may be misattributed",
                     static_cast<long long>(no_carrier));
        }
    }
}

// ---------------- Event ingestion ----------------

void Profiler::AddCpuSample(const CpuSample& sample) {
    if (t_writing_snapshot) return;
    if (!record_cpu_.load(std::memory_order_acquire)) return;
    std::lock_guard<std::mutex> lock(events_mutex_);
    cpu_samples_.push_back(sample);
    // Non-blocking offer to the live channel's bounded queue (evicts oldest on overflow so slow
    // or disconnected live consumers never stall target threads).
    if (g_live) g_live->OfferCpuSample(sample);
    AfterEventAddedLocked(sizeof(CpuSample));
}

void Profiler::AddAllocSample(const AllocSample& sample) {
    if (t_writing_snapshot) return;
    if (!record_alloc_.load(std::memory_order_acquire)) return;
    std::lock_guard<std::mutex> lock(events_mutex_);
    alloc_samples_.push_back(sample);
    if (g_live) g_live->OfferAllocSample(sample);
    AfterEventAddedLocked(sizeof(AllocSample));
}

void Profiler::AddMonitorEvent(const MonitorEvent& event) {
    if (t_writing_snapshot) return;
    if (!record_monitors_.load(std::memory_order_acquire)) return;
    std::lock_guard<std::mutex> lock(events_mutex_);
    monitor_events_.push_back(event);
    if (g_live) g_live->OfferMonitorEvent(event);
    AfterEventAddedLocked(sizeof(MonitorEvent));
}

void Profiler::AddProbeEvent(const ProbeEvent& event) {
    if (t_writing_snapshot) return;
    if (!record_probes_.load(std::memory_order_acquire)) return;
    // Resolve payload and split strings **before** locking `events_mutex_` so `events_mutex_`
    // never nests over `strings_` mutex (maintaining consistent lock ordering with `AddBookmark`
    // and `NoteTemplateSample`).
    std::string live_payload;
    std::string live_split;
    const bool to_live = g_live != nullptr;
    if (to_live) {
        if (event.payload_idx > 0) live_payload = strings_.Get(event.payload_idx);
        if (event.split_idx > 0) live_split = strings_.Get(event.split_idx);
    }

    std::lock_guard<std::mutex> lock(events_mutex_);
    probe_events_.push_back(event);
    if (to_live && g_live) {
        g_live->OfferProbeEvent(event, live_payload, live_split);
    }
    AfterEventAddedLocked(sizeof(ProbeEvent));
}

void Profiler::NoteTemplateSample(int32_t template_id, const std::string& raw_example) {
    if (template_id <= 0 || raw_example.empty()) return;
    std::lock_guard<std::mutex> lock(probes_mutex_);
    if (template_samples_.size() >= kMaxTemplateSamples) return;
    if (template_samples_.count(template_id) != 0) return;
    // `probes_mutex_` -> `strings_` lock ordering is confined to this cold path.
    template_samples_[template_id] = strings_.Intern(raw_example);
}

void Profiler::NoteProbeThrottled(int32_t probe_id, int64_t count) {
    if (probe_id < 0 || count <= 0) return;
    std::lock_guard<std::mutex> lock(probes_mutex_);
    probe_throttled_[probe_id] = count;
}

// ---------------- Instrumentation mode ----------------
//
// All JNI entry points here sit on cold paths: methods are interned once at class-load time,
// and call-tree nodes plus aggregated counts are drained only when writing/streaming snapshots.
// The per-call hot path stays entirely in Java without crossing JNI.

int32_t Profiler::InternInstrumentMethod(const std::string& class_name,
                                         const std::string& method_name,
                                         const std::string& signature) {
    return methods_.InternNamed(class_name, method_name, signature, &strings_);
}

int32_t Profiler::InternInstrumentNode(int32_t parent_node, int32_t method_idx) {
    if (!options_.instrument_mode || method_idx < 0) return -1;
    return stacks_.InternChild(parent_node, method_idx);
}

void Profiler::AddInstrumentCall(int32_t stack_id, int32_t thread_id, int64_t invocations,
                                 int64_t total_nanos) {
    if (!options_.instrument_mode || stack_id < 0 || invocations <= 0) return;
    InstrumentCall call;
    call.stack_id = stack_id;
    call.thread_id = thread_id;
    call.invocations = invocations;
    call.total_nanos = total_nanos < 0 ? 0 : total_nanos;
    if (t_live_instrument_snapshot) {
        if (g_live) g_live->OfferInstrumentCall(call);
        return;
    }
    std::lock_guard<std::mutex> lock(instrument_mutex_);
    instrument_calls_.push_back(call);
}

void Profiler::NoteInstrumentStat(const std::string& key, const std::string& value) {
    if (key.empty()) return;
    std::lock_guard<std::mutex> lock(instrument_mutex_);
    // Overwrite duplicate keys in place (handful of entries; linear scan avoids hash-map overhead).
    for (auto& entry : instrument_stats_) {
        if (entry.first == key) {
            entry.second = value;
            return;
        }
    }
    instrument_stats_.emplace_back(key, value);
}

void Profiler::ArmInstrumentDrain(JNIEnv* jni) {
    if (jni == nullptr) return;
    std::lock_guard<std::mutex> lock(instrument_mutex_);
    if (instrument_drain_method_ != nullptr) return;
    // Must be called from a Java thread during agent initialization so `FindClass` uses the
    // Java agent's class loader context rather than failing from a native thread without Java frames.
    jclass local = jni->FindClass("io/vlinx/profiler/agent/instrument/InstrumentRuntime");
    if (local == nullptr) {
        jni->ExceptionClear();
        VLX_WARN("%s", "Instrumentation mode could not find Java-side InstrumentRuntime; "
                       "no instrumentation data will be written to snapshots");
        return;
    }
    jmethodID drain = jni->GetStaticMethodID(local, "drainToNative", "()I");
    if (drain == nullptr) {
        jni->ExceptionClear();
        jni->DeleteLocalRef(local);
        VLX_WARN("%s", "Instrumentation mode could not find drainToNative; "
                       "no instrumentation data will be written to snapshots");
        return;
    }
    instrument_runtime_class_ = static_cast<jclass>(jni->NewGlobalRef(local));
    instrument_drain_method_ = drain;
    instrument_live_method_ = jni->GetStaticMethodID(local, "snapshotToLiveNative", "()I");
    if (jni->ExceptionCheck()) jni->ExceptionClear();
    jni->DeleteLocalRef(local);
}

int32_t Profiler::DrainInstrumentation(JNIEnv* jni) {
    jclass klass;
    jmethodID method;
    {
        std::lock_guard<std::mutex> lock(instrument_mutex_);
        klass = instrument_runtime_class_;
        method = instrument_drain_method_;
        // Clear previous snapshot buffer before draining a fresh full snapshot from Java.
        instrument_calls_.clear();
    }
    if (jni == nullptr || klass == nullptr || method == nullptr) {
        return 0;
    }
    jint reported = jni->CallStaticIntMethod(klass, method);
    if (jni->ExceptionCheck()) {
        // Clear and log any Java exception so the rest of the snapshot can still be written.
        jni->ExceptionDescribe();
        jni->ExceptionClear();
        VLX_WARN("%s", "Error draining instrumentation data from Java; instrumentation section "
                       "in this snapshot may be incomplete");
    }
    return static_cast<int32_t>(reported);
}

void Profiler::SnapshotLiveInstrumentation(JNIEnv* jni) {
    jclass klass;
    jmethodID method;
    {
        std::lock_guard<std::mutex> lock(instrument_mutex_);
        klass = instrument_runtime_class_;
        method = instrument_live_method_;
    }
    if (jni == nullptr || klass == nullptr || method == nullptr) return;
    t_live_instrument_snapshot = true;
    jni->CallStaticIntMethod(klass, method);
    t_live_instrument_snapshot = false;
    if (jni->ExceptionCheck()) {
        jni->ExceptionClear();
        VLX_WARN("%s", "Failed to read live instrumentation counters; offline recording is unaffected");
    }
}

// ---- Request Tracing ----

void Profiler::RecordTraceSpan(int64_t trace_hi, int64_t trace_lo, int64_t span_id,
                               int64_t parent_span_id, int32_t flags, int32_t kind,
                               int32_t name_idx, int64_t duration_nanos,
                               int64_t wait_nanos) {
    if (!IsCollecting()) return;
    if (t_writing_snapshot) return;

    TraceSpan span;
    int64_t now = NanoTime() - base_nanos_;
    // Record span **start** timestamp (matching probe events) so timeline bars align accurately.
    span.timestamp = now - (duration_nanos < 0 ? 0 : duration_nanos);
    if (span.timestamp < 0) span.timestamp = 0;
    span.trace_hi = trace_hi;
    span.trace_lo = trace_lo;
    span.span_id = span_id;
    span.parent_span_id = parent_span_id;
    span.duration_nanos = duration_nanos < 0 ? 0 : duration_nanos;
    // Clamp `wait_nanos` into `[0, duration_nanos]` so downstream readers never see invalid wait > total.
    span.wait_nanos = wait_nanos < 0 ? 0 : (wait_nanos > span.duration_nanos
                                                ? span.duration_nanos : wait_nanos);
    span.flags = flags;
    span.kind = kind;
    span.name_idx = name_idx < 0 ? 0 : name_idx;

    ThreadLocalData* tls = ThreadRegistry::CurrentUnsafe();
    span.thread_id = tls != nullptr ? tls->thread_id : -1;

    std::lock_guard<std::mutex> lock(trace_mutex_);
    trace_spans_.push_back(span);
    if (g_live) g_live->OfferTraceSpan(span, strings_.Get(span.name_idx));
}

void Profiler::NoteTraceStat(const std::string& key, const std::string& value) {
    if (key.empty()) return;
    std::lock_guard<std::mutex> lock(trace_mutex_);
    for (auto& entry : trace_stats_) {
        if (entry.first == key) {
            entry.second = value;
            return;
        }
    }
    trace_stats_.emplace_back(key, value);
}

size_t Profiler::TraceSpanCount() const {
    std::lock_guard<std::mutex> lock(trace_mutex_);
    return trace_spans_.size();
}

void Profiler::NoteProbeStat(int32_t probe_id, const std::string& key, const std::string& value) {
    if (probe_id < 0 || key.empty()) return;
    std::lock_guard<std::mutex> lock(probes_mutex_);
    // Overwrite duplicate `(probe_id, key)` entries in place.
    for (auto& entry : probe_stats_) {
        if (entry.first.first == probe_id && entry.first.second == key) {
            entry.second = value;
            return;
        }
    }
    probe_stats_.emplace_back(std::make_pair(probe_id, key), value);
}

int64_t Profiler::OpenControlObject(int32_t probe_id, int32_t name_idx, JNIEnv* jni) {
    if (!IsCollecting()) return 0;
    if (!record_probes_.load(std::memory_order_acquire)) return 0;
    if (t_writing_snapshot) return 0;

    ControlObject object;
    std::memset(&object, 0, sizeof(object));
    object.id = next_control_id_.fetch_add(1, std::memory_order_relaxed);
    object.probe_id = probe_id;
    object.name_idx = name_idx < 0 ? 0 : name_idx;
    object.open_nanos = NanoTime() - base_nanos_;
    object.close_nanos = 0;
    object.open_stack_id = -1;

    ThreadLocalData* tls = ThreadRegistry::CurrentUnsafe();
    object.thread_id = tls != nullptr ? tls->thread_id : -1;

    // Opening a connection or socket takes milliseconds, so always capture up to 64 stack frames
    // to pinpoint leak allocation sites.
    if (jvmti_ != nullptr) {
        jvmtiFrameInfo frames[256];
        jint count = 0;
        int skip = probe_skip_depth_.load(std::memory_order_acquire);
        if (skip < 0) skip = 0;
        if (jvmti_->GetStackTrace(nullptr, skip, 64, frames, &count) == JVMTI_ERROR_NONE &&
            count > 0) {
            jmethodID methods[256];
            jint bcis[256];
            for (jint i = 0; i < count; i++) {
                methods[i] = frames[i].method;
                bcis[i] = static_cast<jint>(frames[i].location);
            }
            object.open_stack_id = InternStackFromFrames(methods, bcis, count);
        }
    }

    std::lock_guard<std::mutex> lock(control_mutex_);
    if (control_objects_.size() >= kMaxControlObjects) {
        return 0;   // Capacity reached; return 0 so Java skips tracking this handle too.
    }
    control_index_[object.id] = control_objects_.size();
    control_objects_.push_back(object);
    return object.id;
}

void Profiler::CloseControlObject(int64_t id) {
    if (id <= 0) return;
    std::lock_guard<std::mutex> lock(control_mutex_);
    auto it = control_index_.find(id);
    if (it == control_index_.end()) return;
    ControlObject& object = control_objects_[it->second];
    if (object.close_nanos != 0) return;   // Ignore duplicate `close()` calls.
    int64_t now = NanoTime() - base_nanos_;
    // Ensure `close_nanos > 0` because `0` is reserved to mean "still open / leaked".
    object.close_nanos = now > 0 ? now : 1;
}

void Profiler::RegisterProbe(int32_t probe_id, const std::string& name,
                             const std::string& display_name, bool is_split) {
    if (probe_id < 0 || probe_id > 4095) return;
    {
        std::lock_guard<std::mutex> lock(probes_mutex_);
        if (static_cast<size_t>(probe_id) >= probes_.size()) {
            probes_.resize(static_cast<size_t>(probe_id) + 1);
        }
        probes_[probe_id].name = name;
        probes_[probe_id].display_name = display_name;
        probes_[probe_id].is_split = is_split;
    }
    // Notify the live channel outside `probes_mutex_` to prevent any lock-ordering coupling.
    if (g_live) g_live->OfferProbeRegistered();
}

// Fast pointer check against learned internal profiler probe frames (avoiding per-event JVMTI
// class-signature queries).
bool Profiler::IsOwnProbeFrame(jmethodID method) const {
    for (int i = 0; i < kMaxOwnProbeFrames; i++) {
        jmethodID known = own_probe_frames_[i].load(std::memory_order_acquire);
        if (known == nullptr) return false;   // Table is filled sequentially.
        if (known == method) return true;
    }
    return false;
}

// Checks whether `method` belongs to `io/vlinx/profiler/` and caches it in `own_probe_frames_`.
// Invoked only while learning the skip depth on the first captured probe stack.
bool Profiler::LearnOwnProbeFrame(jmethodID method) {
    if (IsOwnProbeFrame(method)) return true;
    if (jvmti_ == nullptr) return false;

    jclass declaring = nullptr;
    if (jvmti_->GetMethodDeclaringClass(method, &declaring) != JVMTI_ERROR_NONE ||
        declaring == nullptr) {
        return false;
    }
    char* signature = nullptr;
    bool own = false;
    if (jvmti_->GetClassSignature(declaring, &signature, nullptr) == JVMTI_ERROR_NONE &&
        signature != nullptr) {
        own = std::strncmp(signature, "Lio/vlinx/profiler/", 19) == 0;
        jvmti_->Deallocate(reinterpret_cast<unsigned char*>(signature));
    }
    if (!own) return false;

    for (int i = 0; i < kMaxOwnProbeFrames; i++) {
        jmethodID expected = nullptr;
        if (own_probe_frames_[i].compare_exchange_strong(expected, method,
                                                         std::memory_order_acq_rel)) {
            return true;
        }
        if (expected == method) return true;
    }
    return true;  // Still treat as internal frame even if cache table is full.
}

// Hot-path entry point recording a completed probe invocation from an application thread.
// Stack capture (`probestack=`) is the dominant cost and can be set to 0 for high-rate calls.
void Profiler::RecordProbeEvent(int32_t probe_id, int32_t flags, int32_t payload_idx,
                                int32_t split_idx, int64_t duration_nanos,
                                int64_t control_object_id, JNIEnv* jni) {
    if (!IsCollecting()) return;
    if (!record_probes_.load(std::memory_order_acquire)) return;
    if (t_writing_snapshot) return;

    ProbeEvent event;
    std::memset(&event, 0, sizeof(event));
    int64_t now = NanoTime() - base_nanos_;
    // Record call **start** timestamp so timeline intervals begin where execution started.
    event.timestamp = now - (duration_nanos < 0 ? 0 : duration_nanos);
    if (event.timestamp < 0) event.timestamp = 0;
    event.probe_id = probe_id;
    event.duration_nanos = duration_nanos < 0 ? 0 : duration_nanos;
    event.payload_idx = payload_idx < 0 ? 0 : payload_idx;
    event.split_idx = split_idx < 0 ? 0 : split_idx;
    event.control_object_id = control_object_id;
    event.flags = flags;
    event.stack_id = -1;

    ThreadLocalData* tls = ThreadRegistry::CurrentUnsafe();
    event.thread_id = tls != nullptr ? tls->thread_id : -1;

    int depth = options_.probe_stack_depth;
    if (depth > 0 && jvmti_ != nullptr) {
        if (depth > 256) depth = 256;
        jvmtiFrameInfo frames[256];
        jint count = 0;
        // Dynamically learn and skip internal profiler frames (`onExit -> record -> nativeRecord`)
        // at the top of the stack via `GetStackTrace`'s `start_depth` parameter so the top frame
        // shown in the UI is the user's caller, adapting automatically if JIT inlining shifts depth.
        int skip = probe_skip_depth_.load(std::memory_order_acquire);
        bool learning = skip < 0;
        if (learning) skip = 0;
        // Passing `nullptr` for `thread` walks the calling thread without halting other threads.
        if (jvmti_->GetStackTrace(nullptr, skip, depth, frames, &count) == JVMTI_ERROR_NONE &&
            count > 0) {
            jint first = 0;
            if (learning) {
                while (first < count && LearnOwnProbeFrame(frames[first].method)) {
                    first++;
                }
                probe_skip_depth_.store(first, std::memory_order_release);
            } else if (IsOwnProbeFrame(frames[0].method)) {
                // Skip depth was too shallow; re-learn on the next event.
                probe_skip_depth_.store(-1, std::memory_order_release);
            }
            jint kept = count - first;
            if (kept > 0) {
                jmethodID methods[256];
                jint bcis[256];
                for (jint i = 0; i < kept; i++) {
                    methods[i] = frames[first + i].method;
                    bcis[i] = static_cast<jint>(frames[first + i].location);
                }
                event.stack_id = InternStackFromFrames(methods, bcis, kept);
            }
        }
    }
    if (event.stack_id < 0) {
        event.flags |= kProbeFlagNoStack;
    }

    AddProbeEvent(event);
}

void Profiler::AddGcEvent(const GcEvent& event) {
    if (t_writing_snapshot) return;
    std::lock_guard<std::mutex> lock(events_mutex_);
    gc_events_.push_back(event);
    if (g_live) g_live->OfferGcEvent(event);
}

void Profiler::AddTelemetry(int channel, int64_t timestamp, int64_t value) {
    if (channel < 0 || static_cast<size_t>(channel) >= telemetry_.size()) return;
    if (!record_telemetry_.load(std::memory_order_acquire)) return;
    std::lock_guard<std::mutex> lock(events_mutex_);
    telemetry_[channel].push_back({timestamp, value});
    if (g_live) g_live->OfferTelemetry(channel, timestamp, value);
}

void Profiler::AddThreadStateChange(const ThreadStateChange& change) {
    if (t_writing_snapshot) return;
    if (!record_thread_states_.load(std::memory_order_acquire)) return;
    std::lock_guard<std::mutex> lock(events_mutex_);
    thread_states_.push_back(change);
    if (g_live) g_live->OfferThreadStateChange(change);
    AfterEventAddedLocked(sizeof(ThreadStateChange));
}

void Profiler::RecountEventsLocked() {
    event_count_ = static_cast<int64_t>(cpu_samples_.size() + alloc_samples_.size() +
                                        monitor_events_.size() + probe_events_.size() +
                                        thread_states_.size());
    event_bytes_ = static_cast<int64_t>(cpu_samples_.size() * sizeof(CpuSample) +
                                        alloc_samples_.size() * sizeof(AllocSample) +
                                        monitor_events_.size() * sizeof(MonitorEvent) +
                                        probe_events_.size() * sizeof(ProbeEvent) +
                                        thread_states_.size() * sizeof(ThreadStateChange));
}

void Profiler::AfterEventAddedLocked(size_t record_bytes) {
    event_count_++;
    event_bytes_ += static_cast<int64_t>(record_bytes);

    const int64_t max_events = options_.max_events;
    const int64_t max_bytes = options_.max_event_bytes;
    if ((max_events > 0 && event_count_ > max_events) ||
        (max_bytes > 0 && event_bytes_ > max_bytes)) {
        TrimOldestEventsLocked();
    }
}

// Evicts the oldest time slice across all rolling event tables once capacity is exceeded.
//
// Evicts the oldest window rather than stopping collection so recent anomalies remain visible,
// and trims all tables to a shared time cutoff so CPU, allocation, monitor, probe, and thread
// timeline views always cover the same retained time range.
void Profiler::TrimOldestEventsLocked() {
    int64_t oldest = INT64_MAX;
    int64_t newest = INT64_MIN;
    // Estimate span from front/back entries without scanning entire vectors.
    auto note_span = [&](int64_t front, int64_t back) {
        oldest = std::min(oldest, front);
        newest = std::max(newest, back);
    };
    if (!cpu_samples_.empty()) {
        note_span(cpu_samples_.front().timestamp, cpu_samples_.back().timestamp);
    }
    if (!alloc_samples_.empty()) {
        note_span(alloc_samples_.front().timestamp, alloc_samples_.back().timestamp);
    }
    if (!monitor_events_.empty()) {
        note_span(monitor_events_.front().timestamp, monitor_events_.back().timestamp);
    }
    if (!probe_events_.empty()) {
        note_span(probe_events_.front().timestamp, probe_events_.back().timestamp);
    }
    if (!thread_states_.empty()) {
        note_span(thread_states_.front().timestamp, thread_states_.back().timestamp);
    }
    if (oldest > newest) return;  // No events present.

    const int64_t target = event_count_ * kTrimNumerator / kTrimDenominator;
    int64_t removed = 0;
    // Advance cutoff by 1/4-window steps until at least `target` events are evicted.
    for (int step = 1; step <= kTrimDenominator - 1 && removed < target; step++) {
        int64_t cutoff = oldest + (newest - oldest) * step / kTrimDenominator;
        removed += EraseOlderThan(&cpu_samples_, cutoff);
        removed += EraseOlderThan(&alloc_samples_, cutoff);
        removed += EraseOlderThan(&monitor_events_, cutoff);
        removed += EraseOlderThan(&probe_events_, cutoff);
        removed += EraseOlderThan(&thread_states_, cutoff);
    }
    if (removed < target) {
        // Fallback when events cluster into a narrow burst: evict leading elements by position.
        removed += EraseOldestByPosition(&cpu_samples_);
        removed += EraseOldestByPosition(&alloc_samples_);
        removed += EraseOldestByPosition(&monitor_events_);
        removed += EraseOldestByPosition(&probe_events_);
        removed += EraseOldestByPosition(&thread_states_);
    }

    // Record the earliest remaining event timestamp so the UI knows where retained data begins.
    int64_t retained = INT64_MAX;
    if (!cpu_samples_.empty()) retained = std::min(retained, cpu_samples_.front().timestamp);
    if (!alloc_samples_.empty()) retained = std::min(retained, alloc_samples_.front().timestamp);
    if (!monitor_events_.empty()) retained = std::min(retained, monitor_events_.front().timestamp);
    if (!probe_events_.empty()) retained = std::min(retained, probe_events_.front().timestamp);
    if (!thread_states_.empty()) retained = std::min(retained, thread_states_.front().timestamp);
    if (retained != INT64_MAX) {
        retained_from_nanos_ = retained;
    }

    RecountEventsLocked();
    events_dropped_by_limit_ += removed;
    event_trim_count_++;

    // Log the first trim and every 100th trim thereafter to avoid stderr contention while
    // holding `events_mutex_` (full totals are logged at shutdown and written to META).
    if (event_trim_count_ == 1 || event_trim_count_ % 100 == 0) {
        VLX_WARN("Event limit reached: dropped %lld oldest events (trim #%lld, %lld dropped "
                 "total); earliest retained event is now at %lld ms",
                 static_cast<long long>(removed), static_cast<long long>(event_trim_count_),
                 static_cast<long long>(events_dropped_by_limit_),
                 static_cast<long long>(retained_from_nanos_ / 1000000));
    }
}

void Profiler::AddBookmark(const std::string& name, int32_t color) {
    int32_t name_idx = strings_.Intern(name);
    int64_t now = NanoTime() - base_nanos_;
    std::lock_guard<std::mutex> lock(events_mutex_);
    bookmarks_.push_back({now, name_idx, color, 0});
    if (g_live) g_live->OfferBookmark(now, name, color, 0);
}

void Profiler::AddThreadDump(ThreadDump dump) {
    // Thread dumps are excluded from rolling event eviction (trigger max-fire caps bound volume).
    // Resolve the label string before acquiring `events_mutex_` (same lock-order rule as `AddProbeEvent`).
    std::string live_label;
    const bool to_live = g_live != nullptr;
    if (to_live && dump.label_idx > 0) {
        live_label = strings_.Get(dump.label_idx);
    }
    if (to_live && g_live) {
        g_live->OfferThreadDump(dump, live_label);
    }

    std::lock_guard<std::mutex> lock(events_mutex_);
    thread_dumps_.push_back(std::move(dump));
}

void Profiler::NoteDroppedEvents(int64_t count) {
    dropped_events_.fetch_add(count, std::memory_order_relaxed);
}

int32_t Profiler::InternStackFromFrames(const jmethodID* methods, const jint* bcis, int count) {
    if (count <= 0) return -1;
    if (count > options_.max_stack_depth) {
        count = options_.max_stack_depth;
    }

    // Fixed stack buffers avoid per-sample heap allocations (max_stack_depth <= 2048).
    int32_t method_indices[2048];
    int32_t line_numbers[2048];
    int32_t bci_values[2048];

    for (int i = 0; i < count; i++) {
        method_indices[i] = methods_.Intern(jvmti_, methods[i], &strings_);
        bci_values[i] = bcis != nullptr ? static_cast<int32_t>(bcis[i]) : 0;
        // Leave line number unset (-1); BCI-to-line resolution is deferred if needed.
        line_numbers[i] = -1;
    }
    return stacks_.InternStack(method_indices, line_numbers, bci_values, count);
}

// ---------------- JVMTI callbacks ----------------

void Profiler::OnThreadStart(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread, bool is_virtual) {
    if (!running_.load(std::memory_order_acquire)) return;
    int64_t now = NanoTime() - base_nanos_;
    int32_t id = threads_.Register(jvmti, jni, thread, &strings_, now, false, is_virtual);

#if defined(VLX_UNIX)
    // Pre-fault signal-handler TLS blocks before the thread starts running application code so
    // the first `SIGPROF` on macOS never calls `malloc` inside the signal handler.
    PrimeSignalHandlerThreadLocals();
#endif

    // Store `ThreadLocalData*` in JVMTI thread-local storage for O(1) `jthread -> thread_id`
    // lookup and cache `JNIEnv*` for async-signal-safe `AsyncGetCallTrace` calls.
    ThreadLocalData* tls = ThreadRegistry::CurrentUnsafe();
    if (tls != nullptr) {
        tls->jni_env = jni;
        jvmti->SetThreadLocalStorage(thread, tls);
        // A newly started virtual thread is already mounted on its carrier thread when this
        // callback runs; initialize its mount ledger now (idempotent if `VirtualThreadMount`
        // follows immediately).
        if (is_virtual && VirtualMountTrackingActive()) {
            VirtualLedgerStart(tls, now);
        }
    }
    // Emit initial Runnable state so the timeline begins at thread start rather than remaining
    // blank until the first contention/poll event.
    if (IsCollecting()) {
        NoteThreadState(id, kThreadStateRunnable, now);
    }
}

void Profiler::OnThreadEnd(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread) {
    if (!running_.load(std::memory_order_acquire)) return;
    void* raw = nullptr;
    if (jvmti->GetThreadLocalStorage(thread, &raw) == JVMTI_ERROR_NONE && raw != nullptr) {
        auto* tls = static_cast<ThreadLocalData*>(raw);
        int64_t now = NanoTime() - base_nanos_;
        // Record Inactive transition so the thread's final timeline state does not stretch to
        // the end of the snapshot.
        if (IsCollecting()) {
            NoteThreadState(tls->thread_id, kThreadStateInactive, now);
        }
        threads_.MarkEnded(tls->thread_id, now);
        VirtualLedgerEnd(tls, now);

        // Restore OS-thread TLS binding back to the carrier thread when a virtual thread ends so
        // subsequent samples on the carrier are not misattributed to a terminated virtual thread.
        ThreadLocalData* carrier = ThreadRegistry::CarrierUnsafe();
        if (carrier != nullptr && ThreadRegistry::CurrentUnsafe() == tls) {
            ThreadRegistry::BindCurrent(carrier);
        }
    }
}

// Virtual thread mounted onto a carrier thread.
//
// Uses `GetThreadLocalStorage(nullptr, ...)` ("current thread") rather than resolving a `jthread`
// handle: both return the mounted virtual thread's TLS, and `nullptr` avoids HotSpot's expensive
// `JvmtiVTMSTransitionDisabler` (~32 ns vs. ~3,141 ns).
void Profiler::OnVirtualThreadMount(jvmtiEnv* jvmti, JNIEnv* jni) {
    if (!running_.load(std::memory_order_acquire)) return;
    int64_t begin = NanoTime();
    g_vt_mount_count.fetch_add(1, std::memory_order_relaxed);

    void* raw = nullptr;
    if (jvmti->GetThreadLocalStorage(nullptr, &raw) != JVMTI_ERROR_NONE || raw == nullptr) {
        g_vt_mount_orphan.fetch_add(1, std::memory_order_relaxed);
        return;
    }
    auto* tls = static_cast<ThreadLocalData*>(raw);
    // Update `jni_env` to the current carrier thread's `JNIEnv` **before** switching the TLS
    // binding so a concurrent `SIGPROF` always observes a consistent `(thread_id, jni_env)` pair.
    tls->jni_env = jni;
    VirtualLedgerMount(tls, begin - base_nanos_);
    ThreadRegistry::BindCurrent(tls);
    g_vt_mount_nanos.fetch_add(NanoTime() - begin, std::memory_order_relaxed);
}

// Virtual thread unmounted from its carrier thread: finalize mounted interval and restore carrier TLS.
void Profiler::OnVirtualThreadUnmount(jvmtiEnv* jvmti, JNIEnv* jni) {
    if (!running_.load(std::memory_order_acquire)) return;
    int64_t begin = NanoTime();
    g_vt_unmount_count.fetch_add(1, std::memory_order_relaxed);

    void* raw = nullptr;
    if (jvmti->GetThreadLocalStorage(nullptr, &raw) == JVMTI_ERROR_NONE && raw != nullptr) {
        VirtualLedgerUnmount(static_cast<ThreadLocalData*>(raw), begin - base_nanos_);
    } else {
        g_vt_mount_orphan.fetch_add(1, std::memory_order_relaxed);
    }
    ThreadLocalData* carrier = ThreadRegistry::CarrierUnsafe();
    if (carrier != nullptr) {
        ThreadRegistry::BindCurrent(carrier);
    } else {
        g_vt_no_carrier.fetch_add(1, std::memory_order_relaxed);
    }
    g_vt_mount_nanos.fetch_add(NanoTime() - begin, std::memory_order_relaxed);
}

void Profiler::OnSampledObjectAlloc(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread, jobject object,
                                    jclass object_class, jlong size) {
    if (!IsCollecting()) return;
    // Ignore allocations triggered by snapshot serialization on the current thread (see `t_writing_snapshot`).
    if (t_writing_snapshot) return;

    void* raw = nullptr;
    int32_t thread_id = -1;
    if (jvmti->GetThreadLocalStorage(thread, &raw) == JVMTI_ERROR_NONE && raw != nullptr) {
        thread_id = static_cast<ThreadLocalData*>(raw)->thread_id;
    }

    // `SampledObjectAlloc` runs at a safepoint-safe JVMTI callback site, so `GetStackTrace` is safe.
    jvmtiFrameInfo frames[256];
    jint frame_count = 0;
    jmethodID method_buf[256];
    jint bci_buf[256];
    int32_t stack_id = -1;
    if (jvmti->GetStackTrace(thread, 0, 256, frames, &frame_count) == JVMTI_ERROR_NONE &&
        frame_count > 0) {
        for (jint i = 0; i < frame_count; i++) {
            method_buf[i] = frames[i].method;
            bci_buf[i] = static_cast<jint>(frames[i].location);
        }
        stack_id = InternStackFromFrames(method_buf, bci_buf, frame_count);
    }

    int32_t class_id = classes_.Intern(jvmti, jni, object_class, &strings_);

    AllocSample sample;
    sample.timestamp = NanoTime() - base_nanos_;
    sample.thread_id = thread_id;
    sample.stack_id = stack_id;
    sample.class_id = class_id;
    sample.size = size;
    // Estimate represented allocation count from the sampling byte interval and object size.
    sample.scale = size > 0 ? (options_.alloc_sampling_bytes + size - 1) / size : 1;
    if (sample.scale < 1) sample.scale = 1;
    sample.flags = 0;
    AddAllocSample(sample);
}

// RAII timer accumulating monitor-callback overhead across all exit paths.
class MonitorCallbackTimer {
public:
    // Reuses the relative timestamp already read at callback entry to avoid an extra clock syscall.
    MonitorCallbackTimer(int64_t begin_relative, int64_t base_nanos)
        : begin_(begin_relative + base_nanos) {}
    ~MonitorCallbackTimer() {
        g_monitor_callback_count.fetch_add(1, std::memory_order_relaxed);
        g_monitor_callback_nanos.fetch_add(NanoTime() - begin_, std::memory_order_relaxed);
    }
    MonitorCallbackTimer(const MonitorCallbackTimer&) = delete;
    MonitorCallbackTimer& operator=(const MonitorCallbackTimer&) = delete;

private:
    int64_t begin_;
};

// Captures `thread`'s current stack into `StackTree` (or -1 on failure). Captured once on
// `Enter` / `Wait` and reused on `Entered` / `Waited` since both share the exact same call site.
static int32_t CaptureStack(Profiler* profiler, jvmtiEnv* jvmti, jthread thread) {
    jvmtiFrameInfo frames[128];
    jint frame_count = 0;
    if (jvmti->GetStackTrace(thread, 0, 128, frames, &frame_count) != JVMTI_ERROR_NONE ||
        frame_count <= 0) {
        return -1;
    }
    jmethodID method_buf[128];
    jint bci_buf[128];
    for (jint i = 0; i < frame_count; i++) {
        method_buf[i] = frames[i].method;
        bci_buf[i] = static_cast<jint>(frames[i].location);
    }
    return profiler->InternStackFromFrames(method_buf, bci_buf, frame_count);
}

// Interns the runtime class of `monitor`.
static int32_t MonitorClassOf(Profiler* profiler, jvmtiEnv* jvmti, JNIEnv* jni, jobject monitor) {
    if (monitor == nullptr || jni == nullptr) return -1;
    jclass monitor_class = jni->GetObjectClass(monitor);
    if (monitor_class == nullptr) return -1;
    int32_t class_id = profiler->classes().Intern(jvmti, jni, monitor_class, &profiler->strings());
    jni->DeleteLocalRef(monitor_class);
    return class_id;
}

// Thread begins contending to enter a monitor held by another thread.
//
// Essential for deadlock detection because deadlocked threads block here and never reach
// `OnMonitorContendedEntered`. Records monitor class/identity, optional owner (if fresh), and
// stack trace into `pending_` for pairing on `Entered` or flushing at snapshot time.
void Profiler::OnMonitorContendedEnter(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread,
                                       jobject monitor) {
    if (!IsCollecting() || !options_.record_monitors) return;
    // Ignore contention incurred by the snapshot-writing thread itself (see `t_writing_snapshot`).
    if (t_writing_snapshot) return;

    int32_t thread_id = ThreadIdOf(jvmti, thread);
    if (thread_id < 0) return;

    int64_t now = NanoTime() - base_nanos_;
    MonitorCallbackTimer timer(now, base_nanos_);
    int32_t monitor_class = MonitorClassOf(this, jvmti, jni, monitor);
    int64_t monitor_object = MonitorIdentity(jvmti, monitor);
    int64_t owner_query_nanos = 0;
    int32_t owner = (options_.resolve_monitor_owner && monitor_owner_available_)
                        ? MonitorOwnerOf(jvmti, jni, monitor, &owner_query_nanos)
                        : -1;
    if (owner >= 0 && owner_query_nanos > kOwnerFreshnessNanos) {
        // Query took too long for `owner` to reliably reflect contention start (see `kOwnerFreshnessNanos`).
        g_owner_query_stale.fetch_add(1, std::memory_order_relaxed);
        owner = -1;
    }
    int32_t stack = CaptureStack(this, jvmti, thread);

    {
        std::lock_guard<std::mutex> lock(pending_mutex_);
        // Update the observed owner's slot **before** acquiring our own slot pointer, because
        // `PendingSlotLocked` may resize `pending_` and invalidate earlier pointers.
        //
        // If `owner` still has an unclosed `blocked` entry on this exact monitor (its `Entered`
        // callback has not arrived yet), stamp `block_acquired_nanos = now - 1` so the owner's
        // wait strictly precedes our wait and cannot form a spurious microsecond wait cycle.
        if (owner >= 0 && owner != thread_id) {
            PendingMonitor* owner_slot = PendingSlotLocked(owner);
            if (owner_slot != nullptr && owner_slot->blocked &&
                owner_slot->block_monitor_object == monitor_object &&
                owner_slot->block_acquired_nanos == 0) {
                int64_t acquired = now - 1;
                owner_slot->block_acquired_nanos =
                    acquired > owner_slot->block_start_nanos ? acquired
                                                             : owner_slot->block_start_nanos;
            }
        }

        // Stash our pending block state to pair with `Entered` (or flush at snapshot time).
        PendingMonitor* slot = PendingSlotLocked(thread_id);
        if (slot != nullptr) {
            slot->blocked = true;
            slot->block_monitor_class = monitor_class;
            slot->block_monitor_object = monitor_object;
            slot->block_owner = owner;
            slot->block_stack = stack;
            slot->block_start_nanos = now;
            slot->block_acquired_nanos = 0;
        }
    }
    NoteThreadState(thread_id, kThreadStateBlocked, now);
}

void Profiler::OnMonitorContendedEntered(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread,
                                         jobject monitor) {
    if (!IsCollecting() || !options_.record_monitors) return;
    if (t_writing_snapshot) return;

    int32_t thread_id = ThreadIdOf(jvmti, thread);
    if (thread_id < 0) return;
    int64_t now = NanoTime() - base_nanos_;
    MonitorCallbackTimer timer(now, base_nanos_);

    MonitorEvent event;
    std::memset(&event, 0, sizeof(event));
    event.timestamp = now;
    event.event_type = 0;  // Contended monitor enter (blocked)
    event.thread_id = thread_id;
    event.owner_thread_id = -1;
    event.monitor_class_id = -1;
    event.stack_id = -1;

    bool paired = false;
    {
        std::lock_guard<std::mutex> lock(pending_mutex_);
        PendingMonitor* slot = PendingSlotLocked(thread_id);
        if (slot != nullptr && slot->blocked) {
            // Anchor event timestamp at contention start (`block_start_nanos`).
            event.timestamp = slot->block_start_nanos;
            // Prefer `block_acquired_nanos` if another thread observed us holding the lock before
            // `Entered` was delivered.
            int64_t end = slot->block_acquired_nanos > 0 ? slot->block_acquired_nanos : now;
            event.duration_nanos = end > slot->block_start_nanos ? end - slot->block_start_nanos : 0;
            event.owner_thread_id = slot->block_owner;
            event.monitor_class_id = slot->block_monitor_class;
            event.monitor_object_id = slot->block_monitor_object;
            event.stack_id = slot->block_stack;
            slot->blocked = false;
            paired = true;
        }
    }

    if (!paired) {
        // Contention began before collection was enabled (e.g., during `delay=`); leave duration
        // as 0 rather than fabricating one, while still recording the monitor and call stack.
        event.monitor_class_id = MonitorClassOf(this, jvmti, jni, monitor);
        event.monitor_object_id = MonitorIdentity(jvmti, monitor);
        event.stack_id = CaptureStack(this, jvmti, thread);
    }
    AddMonitorEvent(event);
    NoteThreadState(thread_id, kThreadStateRunnable, now);
}

// Thread begins waiting on a monitor via `Object.wait`.
//
// Paired with `OnMonitorWaited` to measure actual elapsed wait time (`timeout` is only the
// requested bound and is 0 for unbounded `wait()`).
void Profiler::OnMonitorWait(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread, jobject monitor,
                             jlong timeout) {
    if (!IsCollecting() || !options_.record_monitors) return;
    if (t_writing_snapshot) return;

    int32_t thread_id = ThreadIdOf(jvmti, thread);
    if (thread_id < 0) return;

    int64_t now = NanoTime() - base_nanos_;
    MonitorCallbackTimer timer(now, base_nanos_);
    int32_t monitor_class = MonitorClassOf(this, jvmti, jni, monitor);
    int64_t monitor_object = MonitorIdentity(jvmti, monitor);
    int32_t stack = CaptureStack(this, jvmti, thread);

    {
        std::lock_guard<std::mutex> lock(pending_mutex_);
        PendingMonitor* slot = PendingSlotLocked(thread_id);
        if (slot != nullptr) {
            slot->waiting = true;
            slot->wait_monitor_class = monitor_class;
            slot->wait_monitor_object = monitor_object;
            slot->wait_stack = stack;
            slot->wait_start_nanos = now;
        }
    }
    NoteThreadState(thread_id, kThreadStateWaiting, now);
}

void Profiler::OnMonitorWaited(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread, jobject monitor,
                               jlong timeout) {
    if (!IsCollecting() || !options_.record_monitors) return;
    if (t_writing_snapshot) return;

    int32_t thread_id = ThreadIdOf(jvmti, thread);
    if (thread_id < 0) return;
    int64_t now = NanoTime() - base_nanos_;
    MonitorCallbackTimer timer(now, base_nanos_);

    MonitorEvent event;
    std::memset(&event, 0, sizeof(event));
    event.timestamp = now;
    event.event_type = 1;  // Object.wait on monitor
    event.thread_id = thread_id;
    // `Object.wait` releases the monitor while waiting, so there is no blocking owner (`-1`).
    event.owner_thread_id = -1;
    event.monitor_class_id = -1;
    event.stack_id = -1;

    bool paired = false;
    {
        std::lock_guard<std::mutex> lock(pending_mutex_);
        PendingMonitor* slot = PendingSlotLocked(thread_id);
        if (slot != nullptr && slot->waiting) {
            event.timestamp = slot->wait_start_nanos;
            event.duration_nanos = now - slot->wait_start_nanos;
            event.monitor_class_id = slot->wait_monitor_class;
            event.monitor_object_id = slot->wait_monitor_object;
            event.stack_id = slot->wait_stack;
            slot->waiting = false;
            paired = true;
        }
    }
    if (!paired) {
        event.monitor_class_id = MonitorClassOf(this, jvmti, jni, monitor);
        event.monitor_object_id = MonitorIdentity(jvmti, monitor);
    }
    AddMonitorEvent(event);
    // Transition back to Runnable (if re-acquiring the monitor contends, `MonitorContendedEnter`
    // has already transitioned or will immediately transition the state to Blocked).
    NoteThreadState(thread_id, kThreadStateRunnable, now);
}

// ---------------- Thread states ----------------

PendingMonitor* Profiler::PendingSlotLocked(int32_t thread_id) {
    if (thread_id < 0) return nullptr;
    // Thread IDs are dense 0-based integers bounded by `maxvthreads`.
    if (static_cast<size_t>(thread_id) >= pending_.size()) {
        pending_.resize(static_cast<size_t>(thread_id) + 1);
    }
    return &pending_[static_cast<size_t>(thread_id)];
}

void Profiler::NoteThreadState(int32_t thread_id, int32_t state, int64_t now) {
    if (thread_id < 0 || !record_thread_states_.load(std::memory_order_acquire)) return;
    {
        std::lock_guard<std::mutex> lock(pending_mutex_);
        PendingMonitor* slot = PendingSlotLocked(thread_id);
        if (slot == nullptr || slot->last_state == state) return;
        slot->last_state = state;
    }
    ThreadStateChange change;
    change.timestamp = now;
    change.thread_id = thread_id;
    change.new_state = state;
    AddThreadStateChange(change);
}

// Checks whether a `RUNNABLE` + `IN_NATIVE` thread is actually blocked in network or file I/O
// by peeking only its top stack frame (a single-thread handshake on JDK 21).
int32_t Profiler::RefineIoStateOfThread(jthread thread) {
    int64_t peek_begin = NanoTime();
    jvmtiFrameInfo top;
    jint frames = 0;
    jvmtiError err = jvmti_->GetStackTrace(thread, 0, 1, &top, &frames);
    g_state_peek_count.fetch_add(1, std::memory_order_relaxed);
    g_state_peek_nanos.fetch_add(NanoTime() - peek_begin, std::memory_order_relaxed);
    if (err != JVMTI_ERROR_NONE || frames < 1 || top.method == nullptr) return -1;

    {
        std::lock_guard<std::mutex> lock(io_cache_mutex_);
        auto it = io_state_cache_.find(top.method);
        if (it != io_state_cache_.end()) return it->second;
    }

    // Query declaring class signature directly without polluting the snapshot `MethodTable`.
    int32_t state = -1;
    jclass declaring = nullptr;
    if (jvmti_->GetMethodDeclaringClass(top.method, &declaring) == JVMTI_ERROR_NONE &&
        declaring != nullptr) {
        char* signature = nullptr;
        if (jvmti_->GetClassSignature(declaring, &signature, nullptr) == JVMTI_ERROR_NONE &&
            signature != nullptr) {
            // Strip leading 'L' and trailing ';' from JNI signature (e.g. "Lsun/nio/ch/SocketDispatcher;").
            if (signature[0] == 'L') {
                std::string class_name(signature + 1);
                if (!class_name.empty() && class_name.back() == ';') class_name.pop_back();
                state = ClassifyIoByClassName(class_name.c_str());
            }
            jvmti_->Deallocate(reinterpret_cast<unsigned char*>(signature));
        }
    }
    {
        std::lock_guard<std::mutex> lock(io_cache_mutex_);
        // Flush the cache if it ever grows unusually large so unloaded/reused `jmethodID` pointers
        // cannot accumulate stale classifications.
        if (io_state_cache_.size() >= 4096) io_state_cache_.clear();
        io_state_cache_[top.method] = state;
    }
    return state;
}

// Polls all platform threads (`GetAllThreads` excludes virtual threads, keeping polling bounded).
void Profiler::PollThreadStates(JNIEnv* jni) {
    if (!IsCollecting() || !record_thread_states_.load(std::memory_order_acquire)) return;

    int64_t poll_begin = NanoTime();
    jint count = 0;
    jthread* threads = nullptr;
    if (jvmti_->GetAllThreads(&count, &threads) != JVMTI_ERROR_NONE || threads == nullptr) {
        return;
    }
    int64_t now = poll_begin - base_nanos_;
    for (jint i = 0; i < count; i++) {
        int32_t thread_id = ThreadIdOf(jvmti_, threads[i]);
        if (thread_id >= 0) {
            jint raw_state = 0;
            if (jvmti_->GetThreadState(threads[i], &raw_state) == JVMTI_ERROR_NONE) {
                int32_t state = TranslateThreadState(raw_state);
                // Peek top frame only for threads that report Runnable while executing a native method.
                if (state == kThreadStateRunnable && refine_io_state_ &&
                    (raw_state & JVMTI_THREAD_STATE_IN_NATIVE) != 0) {
                    int32_t io = RefineIoStateOfThread(threads[i]);
                    if (io >= 0) state = io;
                }
                NoteThreadState(thread_id, state, now);
            }
        }
        if (jni != nullptr) jni->DeleteLocalRef(threads[i]);
    }
    jvmti_->Deallocate(reinterpret_cast<unsigned char*>(threads));
    g_state_poll_count.fetch_add(1, std::memory_order_relaxed);
    g_state_poll_nanos.fetch_add(NanoTime() - poll_begin, std::memory_order_relaxed);
}

// Queries which monitor each currently blocked platform thread is waiting on and who holds it,
// double-checking across two back-to-back passes so transient contentions under safepoint jitter
// cannot fabricate false deadlock cycles (a genuine deadlock remains identical across both passes).
std::unordered_map<int32_t, MonitorEvent> Profiler::ResolveStuckThreads() {
    std::unordered_map<int32_t, MonitorEvent> resolved;
    if (!stuck_monitor_available_) return resolved;

    JNIEnv* jni = nullptr;
    if (vm_->GetEnv(reinterpret_cast<void**>(&jni), JNI_VERSION_1_6) != JNI_OK) {
        jni = nullptr;
    }

    ReadStuckThreadsOnce(jni, &resolved);
    if (resolved.empty()) return resolved;

    std::unordered_map<int32_t, MonitorEvent> again;
    ReadStuckThreadsOnce(jni, &again);
    for (auto& entry : resolved) {
        auto it = again.find(entry.first);
        // Clear `owner_thread_id` if the thread unblocked or switched monitor/owner between the
        // two passes so transient blocks are excluded from the wait-for deadlock graph.
        if (it == again.end() || it->second.monitor_object_id != entry.second.monitor_object_id ||
            it->second.owner_thread_id != entry.second.owner_thread_id) {
            entry.second.owner_thread_id = -1;
        }
    }
    return resolved;
}

// Single pass reading every platform thread's current contended monitor and its owner.
void Profiler::ReadStuckThreadsOnce(JNIEnv* jni,
                                    std::unordered_map<int32_t, MonitorEvent>* out) {
    jint count = 0;
    jthread* threads = nullptr;
    if (jvmti_->GetAllThreads(&count, &threads) != JVMTI_ERROR_NONE || threads == nullptr) {
        return;
    }
    for (jint i = 0; i < count; i++) {
        int32_t thread_id = ThreadIdOf(jvmti_, threads[i]);
        jobject monitor = nullptr;
        if (thread_id >= 0 &&
            jvmti_->GetCurrentContendedMonitor(threads[i], &monitor) == JVMTI_ERROR_NONE &&
            monitor != nullptr) {
            MonitorEvent info;
            std::memset(&info, 0, sizeof(info));
            info.monitor_object_id = MonitorIdentity(jvmti_, monitor);
            info.monitor_class_id = MonitorClassOf(this, jvmti_, jni, monitor);
            int64_t ignored = 0;
            info.owner_thread_id = MonitorOwnerOf(jvmti_, jni, monitor, &ignored);
            out->emplace(thread_id, info);
        }
        if (monitor != nullptr && jni != nullptr) jni->DeleteLocalRef(monitor);
        if (jni != nullptr) jni->DeleteLocalRef(threads[i]);
    }
    jvmti_->Deallocate(reinterpret_cast<unsigned char*>(threads));
}

void Profiler::FlushPendingMonitorBlocks() {
    if (!options_.record_monitors) return;

    // Resolve stuck monitors before acquiring `pending_mutex_` because JVMTI monitor queries
    // trigger safepoints and must not hold `pending_mutex_` against hot-path threads.
    std::unordered_map<int32_t, MonitorEvent> stuck = ResolveStuckThreads();

    int64_t generation = snapshot_generation_.fetch_add(1, std::memory_order_relaxed);
    int64_t now = NanoTime() - base_nanos_;
    std::vector<MonitorEvent> pending_events;
    {
        std::lock_guard<std::mutex> lock(pending_mutex_);
        for (size_t i = 0; i < pending_.size(); i++) {
            PendingMonitor& slot = pending_[i];
            if (slot.blocked && slot.block_flushed_generation != generation) {
                slot.block_flushed_generation = generation;
                MonitorEvent event;
                std::memset(&event, 0, sizeof(event));
                event.timestamp = slot.block_start_nanos;
                event.event_type = 0;
                event.thread_id = static_cast<int32_t>(i);
                event.owner_thread_id = slot.block_owner;
                event.monitor_class_id = slot.block_monitor_class;
                event.monitor_object_id = slot.block_monitor_object;
                int64_t end = slot.block_acquired_nanos > 0 ? slot.block_acquired_nanos : now;
                event.duration_nanos =
                    end > slot.block_start_nanos ? end - slot.block_start_nanos : 0;
                event.stack_id = slot.block_stack;
                // Prefer live double-checked owner/monitor info from `ResolveStuckThreads`.
                auto it = stuck.find(static_cast<int32_t>(i));
                if (it != stuck.end()) {
                    event.owner_thread_id = it->second.owner_thread_id;
                    if (it->second.monitor_object_id != 0) {
                        event.monitor_object_id = it->second.monitor_object_id;
                    }
                    if (it->second.monitor_class_id >= 0) {
                        event.monitor_class_id = it->second.monitor_class_id;
                    }
                }
                pending_events.push_back(event);
            }
            if (slot.waiting && slot.wait_flushed_generation != generation) {
                slot.wait_flushed_generation = generation;
                MonitorEvent event;
                std::memset(&event, 0, sizeof(event));
                event.timestamp = slot.wait_start_nanos;
                event.event_type = 1;
                event.thread_id = static_cast<int32_t>(i);
                event.owner_thread_id = -1;
                event.monitor_class_id = slot.wait_monitor_class;
                event.monitor_object_id = slot.wait_monitor_object;
                event.duration_nanos = now - slot.wait_start_nanos;
                event.stack_id = slot.wait_stack;
                pending_events.push_back(event);
            }
        }
    }
    // Append flushed events after releasing `pending_mutex_` so `pending_mutex_` and
    // `events_mutex_` are never nested.
    for (const MonitorEvent& event : pending_events) {
        AddMonitorEvent(event);
    }
    if (!pending_events.empty()) {
        VLX_INFO("Flushed %zu in-flight monitor waits/blocks as monitor events up to snapshot time",
                 pending_events.size());
    }
}

void Profiler::SortEventsForWriteLocked() {
    auto sort_by_time = [](auto* events) {
        // Fast O(N) check skips sorting in the common already-ordered case.
        if (std::is_sorted(events->begin(), events->end(),
                           [](const auto& a, const auto& b) { return a.timestamp < b.timestamp; })) {
            return;
        }
        std::stable_sort(events->begin(), events->end(),
                         [](const auto& a, const auto& b) { return a.timestamp < b.timestamp; });
    };
    sort_by_time(&monitor_events_);
    sort_by_time(&probe_events_);
    sort_by_time(&thread_states_);
}

// Packs `(class_id, method_idx, location)` into a 64-bit hash key (see `profiler.h`).
static inline uint64_t ExceptionKey(int32_t class_id, int32_t method_idx, int32_t location) {
    uint64_t c = static_cast<uint64_t>(class_id) & 0x3FFFFF;
    uint64_t m = static_cast<uint64_t>(method_idx) & 0x3FFFFF;
    uint64_t l = static_cast<uint64_t>(location) & 0xFFFFF;
    return (c << 42) | (m << 20) | l;
}

void Profiler::OnException(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread, jmethodID method,
                           jlocation location, jobject exception, jmethodID catch_method) {
    if (!IsCollecting() || t_writing_snapshot) return;
    if (exception == nullptr || method == nullptr) return;

    exceptions_seen_.fetch_add(1, std::memory_order_relaxed);

    // Rate-limit **before** any JNI or JVMTI calls so exception-heavy control flow pays near-zero
    // cost once throttled.
    int64_t limit = options_.max_exceptions_per_second;
    int64_t now = NanoTime();
    if (limit > 0) {
        int64_t window = exception_window_start_.load(std::memory_order_relaxed);
        if (now - window >= 1000LL * 1000 * 1000) {
            exception_window_start_.store(now, std::memory_order_relaxed);
            exception_window_count_.store(1, std::memory_order_relaxed);
        } else if (exception_window_count_.fetch_add(1, std::memory_order_relaxed) >= limit) {
            exceptions_dropped_.fetch_add(1, std::memory_order_relaxed);
            return;
        }
    }

    jclass exception_class = jni->GetObjectClass(exception);
    if (exception_class == nullptr) return;
    int32_t class_id = classes_.Intern(jvmti, jni, exception_class, &strings_);
    jni->DeleteLocalRef(exception_class);
    if (class_id < 0) return;

    int32_t method_idx = methods_.Intern(jvmti, method, &strings_);
    if (method_idx < 0) return;

    int32_t bci = location > 0x7FFFFFFF || location < 0 ? 0 : static_cast<int32_t>(location);
    uint64_t key = ExceptionKey(class_id, method_idx, bci);

    {
        std::lock_guard<std::mutex> lock(exceptions_mutex_);
        auto it = exception_sites_.find(key);
        if (it != exception_sites_.end()) {
            it->second.count++;
            it->second.last_nanos = now - base_nanos_;
            if (catch_method == nullptr) it->second.uncaught_count++;
            return;
        }
        // Enforce distinct throw-site cap to bound memory under dynamic bytecode generation.
        if (options_.max_exception_sites > 0 &&
            static_cast<int64_t>(exception_sites_.size()) >=
                options_.max_exception_sites) {
            exceptions_over_capacity_.fetch_add(1, std::memory_order_relaxed);
            return;
        }
    }

    // Capture a call stack only on the first observation of a throw site, and do so outside
    // `exceptions_mutex_` to avoid serializing concurrent throwing threads on `GetStackTrace`.
    int32_t stack_id = -1;
    if (options_.probe_stack_depth > 0) {
        int depth = options_.probe_stack_depth;
        if (depth > 256) depth = 256;
        jvmtiFrameInfo frames[256];
        jint frame_count = 0;
        if (jvmti->GetStackTrace(thread, 0, depth, frames, &frame_count) == JVMTI_ERROR_NONE &&
            frame_count > 0) {
            jmethodID method_buf[256];
            jint bci_buf[256];
            for (jint i = 0; i < frame_count; i++) {
                method_buf[i] = frames[i].method;
                bci_buf[i] = static_cast<jint>(frames[i].location);
            }
            stack_id = InternStackFromFrames(method_buf, bci_buf, frame_count);
        }
    }

    std::lock_guard<std::mutex> lock(exceptions_mutex_);
    // Re-check in case another thread inserted this site while we were capturing the stack.
    auto it = exception_sites_.find(key);
    if (it != exception_sites_.end()) {
        it->second.count++;
        it->second.last_nanos = now - base_nanos_;
        if (catch_method == nullptr) it->second.uncaught_count++;
        return;
    }
    ExceptionSite site;
    site.class_id = class_id;
    site.method_idx = method_idx;
    site.location = bci;
    site.stack_id = stack_id;
    site.count = 1;
    site.first_nanos = now - base_nanos_;
    site.last_nanos = site.first_nanos;
    site.uncaught_count = catch_method == nullptr ? 1 : 0;
    exception_sites_.emplace(key, site);
}

void Profiler::OnGarbageCollectionStart() {
    gc_start_nanos_.store(NanoTime(), std::memory_order_release);
}

void Profiler::OnGarbageCollectionFinish() {
    if (!IsCollecting()) return;
    int64_t start = gc_start_nanos_.exchange(0, std::memory_order_acq_rel);
    if (start == 0) return;

    int64_t end = NanoTime();
    GcEvent event;
    std::memset(&event, 0, sizeof(event));
    event.timestamp = start - base_nanos_;
    event.duration_nanos = end - start;
    // JVMTI GC callbacks allow only raw timing; collector name, cause, and heap sizes are
    // enriched asynchronously from JMX GC notifications via `NoteGcDetail`.
    AddGcEvent(event);
}

int64_t Profiler::RelativeNow() const {
    return NanoTime() - base_nanos_;
}

void Profiler::NoteGcDetail(const std::string& collector_name, const std::string& cause,
                            int64_t start_nanos, int64_t duration_nanos,
                            int64_t heap_used_before, int64_t heap_used_after, bool full) {
    if (!IsCollecting()) return;

    GcDetail detail;
    detail.start_nanos = start_nanos;
    detail.duration_nanos = duration_nanos;
    detail.heap_used_before = heap_used_before;
    detail.heap_used_after = heap_used_after;
    // Intern collector and cause names immediately on this cold JMX notification path.
    detail.collector_name_idx = strings_.Intern(collector_name);
    detail.cause_idx = strings_.Intern(cause);
    detail.full = full;
    detail.matched = false;

    // Stream GC detail to the live server so Live Session GC views can pair collector names and
    // heap deltas with JVMTI pause events.
    if (g_live) g_live->OfferGcDetail(detail, collector_name, cause);

    std::lock_guard<std::mutex> lock(gc_details_mutex_);
    // Bound buffered details during multi-day runs.
    if (gc_details_.size() >= 100000) {
        return;
    }
    gc_details_.push_back(detail);
}

// Fallback timestamp matching tolerance (50 ms) between JMX millisecond-uptime GC notifications
// and JVMTI monotonic GC pause events when clock offset estimation cannot find an anchor.
static constexpr int64_t kGcMatchWindowNanos = 50LL * 1000 * 1000;

// Parameters for estimating the fixed clock offset between JMX uptime and native monotonic time
// (`gc_match.h`): 5 ms alignment tolerance during offset search, 8 ms pairing window once aligned.
static constexpr int64_t kGcAlignedToleranceNanos = 5LL * 1000 * 1000;
static constexpr int64_t kGcAlignedWindowNanos = 8LL * 1000 * 1000;
static constexpr int64_t kGcAlignSearchNanos = 2000LL * 1000 * 1000;
static constexpr size_t kGcAlignSample = 256;

int64_t Profiler::MatchGcDetailsLocked() {
    std::vector<GcDetail> details;
    {
        std::lock_guard<std::mutex> lock(gc_details_mutex_);
        details = gc_details_;
    }
    if (details.empty()) return 0;

    std::sort(details.begin(), details.end(),
              [](const GcDetail& a, const GcDetail& b) { return a.start_nanos < b.start_nanos; });

    std::vector<int64_t> detail_starts, event_starts;
    detail_starts.reserve(details.size());
    event_starts.reserve(gc_events_.size());
    for (const GcDetail& detail : details) detail_starts.push_back(detail.start_nanos);
    for (const GcEvent& event : gc_events_) event_starts.push_back(event.timestamp);
    const int64_t offset = vlx::EstimateGcDetailOffset(detail_starts, event_starts,
                                                       kGcAlignedToleranceNanos,
                                                       kGcAlignSearchNanos, kGcAlignSample);
    // Fall back to the wider 50 ms window if no offset could be estimated.
    const int64_t window = offset != 0 ? kGcAlignedWindowNanos : kGcMatchWindowNanos;
    if (offset != 0) {
        for (GcDetail& detail : details) detail.start_nanos += offset;
    }

    // Merge two time-sorted lists in a single pass.
    size_t d = 0;
    for (GcEvent& event : gc_events_) {
        // Skip events already enriched on an earlier snapshot write.
        if (event.collector_name_idx != 0) continue;
        while (d < details.size() &&
               details[d].start_nanos < event.timestamp - window) {
            d++;
        }
        if (d >= details.size()) break;
        if (details[d].start_nanos > event.timestamp + window) {
            // No matching detail for this pause; advance to the next pause without advancing `d`.
            continue;
        }
        event.collector_name_idx = details[d].collector_name_idx;
        event.cause_idx = details[d].cause_idx;
        event.heap_used_before = details[d].heap_used_before;
        event.heap_used_after = details[d].heap_used_after;
        if (details[d].full) event.flags |= 1;   // Bit 0: Full GC
        details[d].matched = true;
        d++;
    }

    int64_t unmatched = 0;
    for (const GcDetail& detail : details) {
        if (!detail.matched) unmatched++;
    }
    return unmatched;
}

void Profiler::Finalize(const char* reason) {
    // Serialize concurrent finalization callers (duration timer vs. `VMDeath`) with a 5-minute
    // bound: long enough for multi-GB heap dumps, while ensuring a wedged dump never hangs exit
    // forever.
    FinalizeGuard lock(&finalize_mutex_, std::chrono::minutes(5));
    if (!lock.owns_lock()) {
        VLX_ERROR("%s: previous finalization did not complete within 5 minutes; aborting, "
                  "snapshot may be incomplete",
                  reason);
        return;
    }
    if (snapshot_written_.load(std::memory_order_acquire)) {
        // Primary snapshot was already written by an earlier finalization path; do not overwrite.
        return;
    }

    VLX_INFO("%s; starting finalization", reason);
    // Fire `jvmExit` triggers before writing the snapshot so actions like exit heap dumps are
    // included in the final snapshot file.
    if (g_triggers) {
        g_triggers->FireJvmExit();
    }
    if (options_.dump_heap_on_exit) {
        std::string heap_error;
        if (!TakeHeapSnapshot(&heap_error)) {
            VLX_WARN("Failed to capture heap snapshot: %s", heap_error.c_str());
        }
    }
    if (!options_.snapshot_path.empty()) {
        std::string write_error;
        if (WriteSnapshot(options_.snapshot_path, &write_error)) {
            VLX_INFO("Snapshot written to %s", options_.snapshot_path.c_str());
        } else {
            VLX_ERROR("Failed to write snapshot: %s", write_error.c_str());
        }
    }
}

void Profiler::OnVMDeath(jvmtiEnv* jvmti, JNIEnv* jni) {
    if (!running_.load(std::memory_order_acquire)) return;
    Finalize("JVM is exiting");
    Stop();
}

bool Profiler::TakeHeapSnapshot(std::string* error) {
    int64_t begin = NanoTime();
    bool ok = DumpHeap(this, &heap_, error);
    if (ok) {
        VLX_INFO("Heap snapshot completed: %zu objects, %zu references in %lld ms",
                 heap_.objects.size(), heap_.refs.size(),
                 static_cast<long long>((NanoTime() - begin) / 1000000));
        // Stream synchronously to the live server rather than copying a multi-hundred-MB heap
        // buffer into an in-memory queue inside the target JVM.
        if (g_live) g_live->SendHeapSnapshot(heap_);
    }
    return ok;
}

bool Profiler::WriteSnapshotUnguarded(const std::string& path, std::string* error) {
    // Flush pending monitor blocks before setting `t_writing_snapshot` (which suppresses normal
    // event ingestion) and before locking `events_mutex_`.
    FlushPendingMonitorBlocks();
    {
        std::lock_guard<std::mutex> lock(events_mutex_);
        SortEventsForWriteLocked();
        // Match GC details after sorting events by timestamp.
        gc_details_unmatched_ = MatchGcDetailsLocked();
    }

    // Save/restore `t_writing_snapshot` so nested trigger snapshot writes preserve outer state.
    bool previous = t_writing_snapshot;
    t_writing_snapshot = true;
    bool ok = WriteSnapshotFile(this, path, error);
    t_writing_snapshot = previous;
    return ok;
}

bool Profiler::WriteSnapshot(const std::string& path, std::string* error) {
    bool ok = WriteSnapshotUnguarded(path, error);
    if (ok) {
        snapshot_written_.store(true, std::memory_order_release);
    }
    return ok;
}

bool Profiler::TakeHeapSnapshotGuarded(const char* reason, std::string* error) {
    // Shares `heap_` with finalization; serialize under `finalize_mutex_`.
    FinalizeGuard lock(&finalize_mutex_, std::chrono::minutes(5));
    if (!lock.owns_lock()) {
        *error = "Another finalization or heap traversal has been running for over 5 minutes; "
                 "skipping";
        return false;
    }
    VLX_INFO("%sStarting heap dump", ReasonPrefix(reason).c_str());
    return TakeHeapSnapshot(error);
}

bool Profiler::MarkHeapGuarded(const char* reason, std::string* error) {
    // Heap marking mutates the same JVMTI object tags used by heap traversal; serialize under `finalize_mutex_`.
    FinalizeGuard lock(&finalize_mutex_, std::chrono::minutes(5));
    if (!lock.owns_lock()) {
        *error = "Another finalization or heap traversal has been running for over 5 minutes; "
                 "skipping";
        return false;
    }
    VLX_INFO("%sStarting heap mark", ReasonPrefix(reason).c_str());
    uint64_t marked = 0;
    if (!MarkHeap(this, &marked, error)) return false;
    heap_marked_objects_.store(marked, std::memory_order_relaxed);
    heap_mark_nanos_.store(RelativeNow(), std::memory_order_relaxed);
    // Publish `heap_marked_ = true` last with release semantics so readers see consistent counts.
    heap_marked_.store(true, std::memory_order_release);
    return true;
}

bool Profiler::UnmarkHeapGuarded(const char* reason, std::string* error) {
    // Mutates global JVMTI heap tags; serialize under `finalize_mutex_`.
    FinalizeGuard lock(&finalize_mutex_, std::chrono::minutes(5));
    if (!lock.owns_lock()) {
        *error = "Another finalization or heap traversal has been running for over 5 minutes; "
                 "skipping";
        return false;
    }
    if (!heap_marked_.load(std::memory_order_acquire)) {
        VLX_INFO("%sHeap is not marked; skipping unmark", ReasonPrefix(reason).c_str());
        return true;
    }
    VLX_INFO("%sClearing heap mark", ReasonPrefix(reason).c_str());
    // Clear `heap_marked_` before untagging so a partial failure never leaves the heap marked
    // with partially cleared tags.
    heap_marked_.store(false, std::memory_order_release);
    heap_marked_objects_.store(0, std::memory_order_relaxed);
    heap_mark_nanos_.store(-1, std::memory_order_relaxed);
    uint64_t cleared = 0;
    return UnmarkHeap(this, &cleared, error);
}

bool Profiler::SaveSnapshotGuarded(const std::string& path, const char* reason,
                                   std::string* error) {
    FinalizeGuard lock(&finalize_mutex_, std::chrono::minutes(5));
    if (!lock.owns_lock()) {
        *error = "Another finalization or heap traversal has been running for over 5 minutes; "
                 "skipping";
        return false;
    }
    VLX_INFO("%sSaving snapshot to %s", ReasonPrefix(reason).c_str(), path.c_str());
    bool ok = WriteSnapshotUnguarded(path, error);
    // Mark `snapshot_written_` only if the saved path matches the primary `output=` path so
    // auxiliary trigger snapshots do not suppress the exit snapshot.
    if (ok && path == options_.snapshot_path) {
        snapshot_written_.store(true, std::memory_order_release);
    }
    return ok;
}

void Profiler::SetRecording(RecordingTarget target, bool on) {
    auto apply = [&](std::atomic<bool>* flag, bool enabled_at_startup, const char* what) {
        if (on && !enabled_at_startup) {
            // Categories not enabled at startup lack JVMTI subscriptions and cannot produce events.
            VLX_WARN("%s recording was not enabled at startup and cannot be turned on now; "
                     "enable the corresponding startup option to control it via triggers",
                     what);
            return;
        }
        flag->store(on, std::memory_order_release);
    };

    switch (target) {
        case RecordingTarget::kCpu:
            apply(&record_cpu_, options_.sample_cpu, "CPU");
            break;
        case RecordingTarget::kAlloc:
            apply(&record_alloc_, options_.sample_alloc, "Allocation");
            break;
        case RecordingTarget::kMonitors:
            apply(&record_monitors_, options_.record_monitors, "Monitor");
            break;
        case RecordingTarget::kProbes:
            apply(&record_probes_, options_.record_probes, "Probe");
            break;
        case RecordingTarget::kTelemetry:
            apply(&record_telemetry_, options_.record_telemetry, "Telemetry");
            break;
        case RecordingTarget::kAll:
            apply(&record_cpu_, options_.sample_cpu, "CPU");
            apply(&record_alloc_, options_.sample_alloc, "Allocation");
            apply(&record_monitors_, options_.record_monitors, "Monitor");
            apply(&record_probes_, options_.record_probes, "Probe");
            apply(&record_telemetry_, options_.record_telemetry, "Telemetry");
            break;
    }
    if (target == RecordingTarget::kProbes || target == RecordingTarget::kAll) {
        CpuRecordingSetGlobalProbe(vm_, record_probes_.load(std::memory_order_acquire));
    }
    // Keep `collecting_` synchronized: turning on any category activates collection; disabling all
    // categories pauses collection.
    if (on) {
        collecting_.store(true, std::memory_order_release);
    } else if (target == RecordingTarget::kAll) {
        collecting_.store(false, std::memory_order_release);
    }
    VLX_INFO("Recording %s (target: %s)", on ? "enabled" : "disabled",
             target == RecordingTarget::kAll       ? "all"
             : target == RecordingTarget::kCpu     ? "cpu"
             : target == RecordingTarget::kAlloc   ? "alloc"
             : target == RecordingTarget::kMonitors ? "monitors"
             : target == RecordingTarget::kProbes   ? "probes"
                                                    : "telemetry");
}

}  // namespace vlx
