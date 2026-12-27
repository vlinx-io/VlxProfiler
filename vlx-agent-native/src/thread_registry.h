#ifndef VLX_THREAD_REGISTRY_H
#define VLX_THREAD_REGISTRY_H

#include <jvmti.h>

#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

namespace vlx {

class StringTable;

struct ThreadInfo {
    int32_t name_idx = 0;
    int32_t group_idx = 0;
    // OS-level thread identifier used to correlate snapshot threads with top -H, Task Manager,
    // or native debuggers. Set to -1 in three cases: virtual threads (no fixed carrier thread),
    // the virtual thread overflow bucket, and pre-existing threads registered on behalf of
    // another thread during startup or dynamic attach.
    int64_t os_thread_id = -1;
    int64_t start_time_nanos = 0;
    // Bit 0: daemon thread; Bit 1: virtual thread; Bit 2: existed before collection started;
    // Bit 3: aggregated overflow bucket for virtual threads exceeding the configured limit.
    int32_t flags = 0;
    int32_t last_state = -1;
};

// Lifetime mount ledger for a virtual thread: total mounted time, unmounted time, and mount count.
//
// "Mounted" means the virtual thread is actively executing on a platform carrier thread;
// "Unmounted" means it yielded its carrier with its continuation stack frozen on the Java heap
// (e.g. Thread.sleep, LockSupport.park, java.util.concurrent locks, or blocking I/O).
//
// Updated exclusively by the virtual thread itself inside mount/unmount callbacks (at most one
// carrier thread at any instant, so no mutex is needed). Snapshot writers read these fields from
// another thread, so relaxed atomics prevent torn reads while compiling down to plain loads/stores.
struct VirtualThreadLedger {
    std::atomic<int64_t> mounted_nanos{0};
    std::atomic<int64_t> unmounted_nanos{0};
    // Timestamp of the most recent state transition; the open interval since then is settled at snapshot write time.
    std::atomic<int64_t> last_transition_nanos{0};
    std::atomic<int32_t> mount_count{0};
    // 0: inactive (mount tracking disabled, or not a virtual thread)
    // 1: mounted  2: unmounted  3: thread ended, ledger settled
    std::atomic<int32_t> state{0};
};

// Four states stored in VirtualThreadLedger::state.
constexpr int32_t kVtLedgerOff = 0;
constexpr int32_t kVtLedgerMounted = 1;
constexpr int32_t kVtLedgerUnmounted = 2;
constexpr int32_t kVtLedgerEnded = 3;

// Per-thread profiling state. Read inside async signal handlers, so all members must remain
// trivially constructible/destructible.
struct ThreadLocalData {
    int32_t thread_id = -1;
    // Bytes allocated since the last recorded allocation sample for this thread.
    int64_t alloc_bytes_accumulated = 0;
    // Timestamp of the last CPU sample recorded for this thread, used to compute sample weight.
    int64_t last_sample_nanos = 0;
    // Thread's JNIEnv pointer. AsyncGetCallTrace requires it, and calling GetEnv inside a
    // signal handler is unsafe in general, so it is cached when the thread starts.
    //
    // For virtual threads this pointer must be refreshed on every mount: JNIEnv belongs to the
    // platform carrier thread, so migrating carriers changes the active JNIEnv.
    void* jni_env = nullptr;
    // Mount ledger (used only for virtual threads).
    VirtualThreadLedger ledger;
};

// Exported virtual thread mount ledger row; thread_id indexes into the thread table.
struct VirtualThreadLedgerRow {
    int32_t thread_id = -1;
    int64_t mounted_nanos = 0;
    int64_t unmounted_nanos = 0;
    int32_t mount_count = 0;
};

// Dense 0-based thread ID allocator and thread metadata registry.
//
// We assign contiguous 0-based IDs in registration order instead of using JVM thread IDs
// because virtual thread creation can make JVM thread IDs sparse, wasting memory in flat
// lookup tables on the analysis side.
class ThreadRegistry {
public:
    // Maximum number of virtual threads registered individually (0 = unlimited).
    // Must be configured before collection starts.
    //
    // Virtual threads are cheap enough to spawn millions in minutes, which would otherwise
    // bloat the thread table to hundreds of megabytes.
    void SetMaxVirtualThreads(int64_t max_virtual_threads);

    // Number of virtual threads merged into the overflow bucket after hitting the limit.
    // Recorded in snapshot META so users know how many threads were aggregated.
    int64_t VirtualOverflowCount() const;

    // Number of currently live virtual threads (including those merged into the overflow bucket).
    //
    // Reported in thread dumps because JVMTI GetAllStackTraces omits virtual threads; recording
    // the live virtual thread count prevents dumps from appearing to have only platform threads.
    int64_t LiveVirtualCount() const;

    // Called from ThreadStart or VirtualThreadStart to register metadata and allocate an ID.
    //
    // Callers pass is_virtual explicitly because JVMTI does not expose a predicate on jthread;
    // platform threads arrive via ThreadStart and virtual threads via VirtualThreadStart
    // (when can_support_virtual_threads is enabled).
    int32_t Register(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread, StringTable* strings,
                     int64_t now_nanos, bool pre_existing, bool is_virtual);

    // Async-signal-safe accessor returning the ThreadLocalData currently attributed to this OS thread.
    //
    // When virtual thread mount tracking is active, mount callbacks swap in the virtual thread's
    // block and unmount callbacks restore the carrier thread's block, so signal samples are
    // attributed to the running virtual thread automatically. Returns nullptr if unregistered.
    static ThreadLocalData* CurrentUnsafe();

    // Bind TLS data to the current OS thread (set once on platform thread start, then swapped on mount/unmount).
    static void BindCurrent(ThreadLocalData* data);

    // Dedicated TLS slot holding the platform carrier thread's own block, written once on start.
    //
    // Needed on virtual thread unmount to restore carrier attribution without relying on a
    // saved-previous-pointer chain that could corrupt permanently if an event were ever missed.
    static ThreadLocalData* CarrierUnsafe();
    static void BindCarrier(ThreadLocalData* data);

    void MarkEnded(int32_t thread_id, int64_t now_nanos);

    std::vector<ThreadInfo> Snapshot() const;
    size_t Size() const;

    // Snapshot of the virtual thread mount ledger (one row per individually tracked virtual thread).
    //
    // now_nanos (relative to base_nanos) settles any currently open mounted or unmounted interval
    // so long-parked virtual threads do not report 0 unmounted time.
    std::vector<VirtualThreadLedgerRow> VirtualLedger(int64_t now_nanos) const;

private:
    // Lazily create and return the aggregated overflow bucket thread ID. Caller must hold mutex_.
    int32_t EnsureOverflowBucketLocked(StringTable* strings, int64_t now_nanos);

    mutable std::mutex mutex_;
    std::vector<ThreadInfo> threads_;
    std::vector<ThreadLocalData*> tls_blocks_;

    int64_t max_virtual_threads_ = 100000;
    int64_t virtual_count_ = 0;
    int64_t virtual_overflow_count_ = 0;
    // Registered virtual threads that have not yet received a VirtualThreadEnd event.
    int64_t virtual_live_ = 0;
    // Index of the overflow bucket in threads_, or -1 if not yet created.
    int32_t overflow_bucket_id_ = -1;
};

// ---- Idempotent Virtual Thread Ledger State Transitions ----
//
// Each transition is idempotent (e.g. a duplicate mount while already mounted is ignored)
// so accounting stays accurate across JDK versions even if JVMTI start/mount/unmount/end
// callback ordering varies (for example, on JDK 21 Start precedes the initial Mount and
// the final Unmount precedes End).

// A newly started virtual thread is already running on a carrier, so start in kVtLedgerMounted with mount_count = 1.
inline void VirtualLedgerStart(ThreadLocalData* tls, int64_t now_nanos) {
    if (tls == nullptr) return;
    tls->ledger.last_transition_nanos.store(now_nanos, std::memory_order_relaxed);
    tls->ledger.mount_count.store(1, std::memory_order_relaxed);
    tls->ledger.state.store(kVtLedgerMounted, std::memory_order_relaxed);
}

inline void VirtualLedgerMount(ThreadLocalData* tls, int64_t now_nanos) {
    if (tls == nullptr) return;
    int32_t state = tls->ledger.state.load(std::memory_order_relaxed);
    if (state != kVtLedgerUnmounted) return;
    int64_t last = tls->ledger.last_transition_nanos.load(std::memory_order_relaxed);
    if (now_nanos > last) {
        tls->ledger.unmounted_nanos.fetch_add(now_nanos - last, std::memory_order_relaxed);
    }
    tls->ledger.last_transition_nanos.store(now_nanos, std::memory_order_relaxed);
    tls->ledger.mount_count.fetch_add(1, std::memory_order_relaxed);
    tls->ledger.state.store(kVtLedgerMounted, std::memory_order_relaxed);
}

inline void VirtualLedgerUnmount(ThreadLocalData* tls, int64_t now_nanos) {
    if (tls == nullptr) return;
    int32_t state = tls->ledger.state.load(std::memory_order_relaxed);
    if (state != kVtLedgerMounted) return;
    int64_t last = tls->ledger.last_transition_nanos.load(std::memory_order_relaxed);
    if (now_nanos > last) {
        tls->ledger.mounted_nanos.fetch_add(now_nanos - last, std::memory_order_relaxed);
    }
    tls->ledger.last_transition_nanos.store(now_nanos, std::memory_order_relaxed);
    tls->ledger.state.store(kVtLedgerUnmounted, std::memory_order_relaxed);
}

// Settle the final open interval when the virtual thread terminates and pin state to kVtLedgerEnded.
inline void VirtualLedgerEnd(ThreadLocalData* tls, int64_t now_nanos) {
    if (tls == nullptr) return;
    int32_t state = tls->ledger.state.load(std::memory_order_relaxed);
    if (state != kVtLedgerMounted && state != kVtLedgerUnmounted) return;
    int64_t last = tls->ledger.last_transition_nanos.load(std::memory_order_relaxed);
    if (now_nanos > last) {
        if (state == kVtLedgerMounted) {
            tls->ledger.mounted_nanos.fetch_add(now_nanos - last, std::memory_order_relaxed);
        } else {
            tls->ledger.unmounted_nanos.fetch_add(now_nanos - last, std::memory_order_relaxed);
        }
    }
    tls->ledger.last_transition_nanos.store(now_nanos, std::memory_order_relaxed);
    tls->ledger.state.store(kVtLedgerEnded, std::memory_order_relaxed);
}

}  // namespace vlx

#endif  // VLX_THREAD_REGISTRY_H
