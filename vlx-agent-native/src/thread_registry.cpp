#include "thread_registry.h"

#include <mutex>

#include <cstring>

#include "dictionary.h"
#include "log.h"

// Platform-specific headers for querying the current OS thread ID.
#if defined(_WIN32)
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#elif defined(__APPLE__)
#include <pthread.h>
#elif defined(__linux__)
#include <sys/syscall.h>
#include <unistd.h>
#endif

// MSVC spells raw POD thread-local storage as __declspec(thread) rather than __thread.
#if defined(_MSC_VER)
#define VLX_RAW_THREAD_LOCAL __declspec(thread)
#else
#define VLX_RAW_THREAD_LOCAL __thread
#endif

namespace vlx {
namespace {

// Current thread's profiling data stored in an OS thread-specific data slot (do NOT use __thread).
//
// While __thread avoids C++ thread_local constructor guards (__cxa_thread_atexit), the agent is
// loaded via dlopen as a shared library where default dynamic-TLS __thread accesses call
// __tls_get_addr (or _tlv_get_addr on macOS), which allocates via malloc on first touch.
// If SIGPROF interrupts a thread while it already holds the non-reentrant allocator lock,
// calling __tls_get_addr inside the signal handler deadlocks the thread and stalls JVM safepoints.
//
// Using pthread_getspecific (or TlsGetValue on Windows) allocates the key once at agent startup;
// reads perform a lock-free, allocation-free TCB table lookup, and writes happen only in normal
// thread registration / mount callbacks outside signal handlers.
#if defined(_WIN32)
DWORD g_tls_slot = TLS_OUT_OF_INDEXES;
#else
pthread_key_t g_tls_key;
#endif
std::once_flag g_tls_once;

void EnsureTlsSlot() {
    std::call_once(g_tls_once, []() {
#if defined(_WIN32)
        g_tls_slot = TlsAlloc();
#else
        pthread_key_create(&g_tls_key, nullptr);
#endif
    });
}

inline ThreadLocalData* LoadCurrent() {
#if defined(_WIN32)
    if (g_tls_slot == TLS_OUT_OF_INDEXES) return nullptr;
    return static_cast<ThreadLocalData*>(TlsGetValue(g_tls_slot));
#else
    return static_cast<ThreadLocalData*>(pthread_getspecific(g_tls_key));
#endif
}

inline void StoreCurrent(ThreadLocalData* data) {
    EnsureTlsSlot();
#if defined(_WIN32)
    if (g_tls_slot != TLS_OUT_OF_INDEXES) TlsSetValue(g_tls_slot, data);
#else
    pthread_setspecific(g_tls_key, data);
#endif
}

// Dedicated slot for the platform carrier thread's own ThreadLocalData.
//
// Because g_tls_key is overwritten whenever a virtual thread mounts or unmounts, we keep the
// carrier thread's own block here (written once at platform thread registration) so unmount
// callbacks can reliably restore carrier attribution. Also uses pthread/Win32 TLS rather than __thread.
#if defined(_WIN32)
DWORD g_carrier_slot = TLS_OUT_OF_INDEXES;
#else
pthread_key_t g_carrier_key;
#endif
std::once_flag g_carrier_once;

void EnsureCarrierSlot() {
    std::call_once(g_carrier_once, []() {
#if defined(_WIN32)
        g_carrier_slot = TlsAlloc();
#else
        pthread_key_create(&g_carrier_key, nullptr);
#endif
    });
}

inline ThreadLocalData* LoadCarrier() {
    // Read only inside mount/unmount callbacks (never inside signal handlers), so lazy init is safe.
    EnsureCarrierSlot();
#if defined(_WIN32)
    if (g_carrier_slot == TLS_OUT_OF_INDEXES) return nullptr;
    return static_cast<ThreadLocalData*>(TlsGetValue(g_carrier_slot));
#else
    return static_cast<ThreadLocalData*>(pthread_getspecific(g_carrier_key));
#endif
}

inline void StoreCarrier(ThreadLocalData* data) {
    EnsureCarrierSlot();
#if defined(_WIN32)
    if (g_carrier_slot != TLS_OUT_OF_INDEXES) TlsSetValue(g_carrier_slot, data);
#else
    pthread_setspecific(g_carrier_key, data);
#endif
}

// Shared TLS block for virtual threads exceeding the limit, allocated once per carrier thread.
//
// A single global block would cause data races across carrier threads updating allocation sample
// accumulators, whereas one block per virtual thread would consume hundreds of megabytes under
// millions of virtual threads. Partitioning per carrier thread bounds allocation by ForkJoinPool
// parallelism while keeping per-carrier updates contention-free.
#if defined(_WIN32)
DWORD g_overflow_slot = TLS_OUT_OF_INDEXES;
#else
pthread_key_t g_overflow_key;
#endif
std::once_flag g_overflow_once;

void EnsureOverflowSlot() {
    std::call_once(g_overflow_once, []() {
#if defined(_WIN32)
        g_overflow_slot = TlsAlloc();
#else
        pthread_key_create(&g_overflow_key, nullptr);
#endif
    });
}

inline ThreadLocalData* LoadOverflowBlock() {
    EnsureOverflowSlot();
#if defined(_WIN32)
    if (g_overflow_slot == TLS_OUT_OF_INDEXES) return nullptr;
    return static_cast<ThreadLocalData*>(TlsGetValue(g_overflow_slot));
#else
    return static_cast<ThreadLocalData*>(pthread_getspecific(g_overflow_key));
#endif
}

inline void StoreOverflowBlock(ThreadLocalData* data) {
    EnsureOverflowSlot();
#if defined(_WIN32)
    if (g_overflow_slot != TLS_OUT_OF_INDEXES) TlsSetValue(g_overflow_slot, data);
#else
    pthread_setspecific(g_overflow_key, data);
#endif
}

// Display name for the aggregated virtual thread overflow entry in thread tables.
constexpr char kOverflowBucketName[] = "Virtual threads over limit (aggregated)";

// Query the OS-visible ID of the calling thread, or -1 if unavailable.
//
// Used to correlate snapshot Java threads with OS diagnostic tools:
//   - Linux: kernel TID from gettid(), matching `top -H` and `/proc/<pid>/task/<tid>`
//   - macOS: 64-bit Mach thread ID from pthread_threadid_np(), matching `sample` reports
//   - Windows: Win32 thread ID from GetCurrentThreadId(), matching `jstack` nid and Task Manager
int64_t CurrentOsThreadId() {
#if defined(_WIN32)
    return static_cast<int64_t>(::GetCurrentThreadId());
#elif defined(__APPLE__)
    uint64_t tid = 0;
    // Passing nullptr queries the calling thread.
    if (::pthread_threadid_np(nullptr, &tid) != 0) return -1;
    return static_cast<int64_t>(tid);
#elif defined(__linux__)
    // glibc added the gettid() wrapper in 2.30; fall back to raw syscall on older toolchains.
#if defined(__GLIBC__) && (__GLIBC__ > 2 || (__GLIBC__ == 2 && __GLIBC_MINOR__ >= 30))
    return static_cast<int64_t>(::gettid());
#else
    return static_cast<int64_t>(::syscall(SYS_gettid));
#endif
#else
    return -1;
#endif
}

// Return true if `thread` is the thread currently executing this registration call.
//
// CurrentOsThreadId() always inspects the calling OS thread. That matches during ThreadStart,
// whereas VMInit and dynamic attach enumerate pre-existing threads from a single thread and
// must not stamp the enumerator's own OS TID onto other threads.
bool IsCurrentThread(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread) {
    if (jni == nullptr || thread == nullptr) return false;
    jthread self = nullptr;
    if (jvmti->GetCurrentThread(&self) != JVMTI_ERROR_NONE || self == nullptr) return false;
    bool same = jni->IsSameObject(self, thread) == JNI_TRUE;
    jni->DeleteLocalRef(self);
    return same;
}

}  // namespace

ThreadLocalData* ThreadRegistry::CurrentUnsafe() { return LoadCurrent(); }

void ThreadRegistry::BindCurrent(ThreadLocalData* data) { StoreCurrent(data); }

ThreadLocalData* ThreadRegistry::CarrierUnsafe() { return LoadCarrier(); }

void ThreadRegistry::BindCarrier(ThreadLocalData* data) { StoreCarrier(data); }

void ThreadRegistry::SetMaxVirtualThreads(int64_t max_virtual_threads) {
    std::lock_guard<std::mutex> lock(mutex_);
    max_virtual_threads_ = max_virtual_threads < 0 ? 0 : max_virtual_threads;
}

int64_t ThreadRegistry::VirtualOverflowCount() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return virtual_overflow_count_;
}

int32_t ThreadRegistry::EnsureOverflowBucketLocked(StringTable* strings, int64_t now_nanos) {
    if (overflow_bucket_id_ >= 0) {
        return overflow_bucket_id_;
    }
    ThreadInfo bucket;
    // Acquires StringTable's mutex while holding mutex_. Lock ordering is strictly one-way
    // (StringTable never calls back into ThreadRegistry) and runs only once when creating the bucket.
    bucket.name_idx = strings->Intern(kOverflowBucketName);
    bucket.os_thread_id = -1;
    bucket.start_time_nanos = now_nanos;
    bucket.flags = 2 | 8;  // Virtual thread + overflow bucket
    overflow_bucket_id_ = static_cast<int32_t>(threads_.size());
    threads_.push_back(bucket);
    // Keep tls_blocks_ aligned 1:1 with threads_ indices; the overflow bucket has no dedicated block.
    tls_blocks_.push_back(nullptr);
    return overflow_bucket_id_;
}

int32_t ThreadRegistry::Register(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread,
                                 StringTable* strings, int64_t now_nanos, bool pre_existing,
                                 bool is_virtual) {
    if (is_virtual) {
        // Enforce the virtual thread registration cap; merge excess virtual threads into the
        // shared overflow bucket so memory stays bounded while META records the exact overflow count.
        std::unique_lock<std::mutex> lock(mutex_);
        if (max_virtual_threads_ > 0 && virtual_count_ >= max_virtual_threads_) {
            virtual_overflow_count_++;
            virtual_live_++;
            int32_t bucket = EnsureOverflowBucketLocked(strings, now_nanos);
            lock.unlock();

            // Skip GetThreadInfo altogether for overflowed virtual threads to avoid JVMTI overhead
            // under high-rate virtual thread churn.
            ThreadLocalData* block = LoadOverflowBlock();
            if (block == nullptr) {
                block = new ThreadLocalData();
                block->last_sample_nanos = now_nanos;
                StoreOverflowBlock(block);
            }
            block->thread_id = bucket;
            BindCurrent(block);
            return bucket;
        }
        virtual_count_++;
        virtual_live_++;
    }

    ThreadInfo info;
    info.start_time_nanos = now_nanos;
    if (pre_existing) {
        info.flags |= 4;
    }
    if (is_virtual) {
        info.flags |= 2;
    }

    // Virtual threads have no fixed OS thread and migrate across carriers, so os_thread_id stays -1.
    const bool registering_self = !is_virtual && IsCurrentThread(jvmti, jni, thread);
    if (registering_self) {
        info.os_thread_id = CurrentOsThreadId();
    }

    jvmtiThreadInfo raw;
    std::memset(&raw, 0, sizeof(raw));
    if (jvmti->GetThreadInfo(thread, &raw) == JVMTI_ERROR_NONE) {
        info.name_idx = strings->Intern(raw.name != nullptr ? raw.name : "");
        if (raw.is_daemon) {
            info.flags |= 1;
        }
        if (raw.name != nullptr) {
            jvmti->Deallocate(reinterpret_cast<unsigned char*>(raw.name));
        }
        if (raw.thread_group != nullptr) {
            jvmtiThreadGroupInfo group;
            std::memset(&group, 0, sizeof(group));
            if (jvmti->GetThreadGroupInfo(raw.thread_group, &group) == JVMTI_ERROR_NONE) {
                info.group_idx = strings->Intern(group.name != nullptr ? group.name : "");
                if (group.name != nullptr) {
                    jvmti->Deallocate(reinterpret_cast<unsigned char*>(group.name));
                }
            }
            if (jni != nullptr) {
                jni->DeleteLocalRef(raw.thread_group);
            }
        }
        if (raw.context_class_loader != nullptr && jni != nullptr) {
            jni->DeleteLocalRef(raw.context_class_loader);
        }
    }

    auto* tls = new ThreadLocalData();
    tls->last_sample_nanos = now_nanos;

    int32_t id;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        id = static_cast<int32_t>(threads_.size());
        threads_.push_back(info);
        tls_blocks_.push_back(tls);
    }
    tls->thread_id = id;
    BindCurrent(tls);
    if (registering_self) {
        // Save the platform thread's own block in the carrier slot so virtual thread unmount
        // can restore carrier attribution. Only populate when registering on the thread itself
        // (never during VMInit/attach bulk registration from another thread).
        BindCarrier(tls);
    }
    return id;
}

void ThreadRegistry::MarkEnded(int32_t thread_id, int64_t now_nanos) {
    std::lock_guard<std::mutex> lock(mutex_);
    // Do not mark the shared overflow bucket itself as terminated when one constituent virtual
    // thread ends, though we still decrement the live virtual thread count.
    if (thread_id == overflow_bucket_id_) {
        if (virtual_live_ > 0) virtual_live_--;
        return;
    }
    if (thread_id >= 0 && static_cast<size_t>(thread_id) < threads_.size()) {
        // Guard against duplicate end events so virtual_live_ cannot underflow.
        if ((threads_[thread_id].flags & 2) != 0 && threads_[thread_id].last_state != -2
            && virtual_live_ > 0) {
            virtual_live_--;
        }
        threads_[thread_id].last_state = -2;
    }
}

int64_t ThreadRegistry::LiveVirtualCount() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return virtual_live_;
}

std::vector<ThreadInfo> ThreadRegistry::Snapshot() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return threads_;
}

std::vector<VirtualThreadLedgerRow> ThreadRegistry::VirtualLedger(int64_t now_nanos) const {
    std::vector<VirtualThreadLedgerRow> rows;
    std::lock_guard<std::mutex> lock(mutex_);
    rows.reserve(threads_.size());
    for (size_t i = 0; i < threads_.size() && i < tls_blocks_.size(); i++) {
        // Export ledger rows only for individually registered virtual threads, excluding the
        // aggregated overflow bucket whose per-carrier TLS blocks cannot be attributed to one thread.
        if ((threads_[i].flags & 2) == 0 || (threads_[i].flags & 8) != 0) continue;
        ThreadLocalData* tls = tls_blocks_[i];
        if (tls == nullptr) continue;
        int32_t state = tls->ledger.state.load(std::memory_order_relaxed);
        if (state == kVtLedgerOff) continue;

        VirtualThreadLedgerRow row;
        row.thread_id = static_cast<int32_t>(i);
        row.mounted_nanos = tls->ledger.mounted_nanos.load(std::memory_order_relaxed);
        row.unmounted_nanos = tls->ledger.unmounted_nanos.load(std::memory_order_relaxed);
        row.mount_count = tls->ledger.mount_count.load(std::memory_order_relaxed);
        // Settle the currently open interval up to now_nanos so a virtual thread parked for the
        // entire session reports its actual unmounted duration instead of 0.
        if (state == kVtLedgerMounted || state == kVtLedgerUnmounted) {
            int64_t last = tls->ledger.last_transition_nanos.load(std::memory_order_relaxed);
            int64_t open = now_nanos > last ? now_nanos - last : 0;
            if (state == kVtLedgerMounted) {
                row.mounted_nanos += open;
            } else {
                row.unmounted_nanos += open;
            }
        }
        rows.push_back(row);
    }
    return rows;
}

size_t ThreadRegistry::Size() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return threads_.size();
}

}  // namespace vlx
