#include <chrono>
#include <cstring>

#include "collectors.h"
#include "log.h"
#include "profiler.h"

#if defined(VLX_UNIX)
#include <sys/resource.h>
#include <unistd.h>
#elif defined(VLX_WINDOWS)
#define NOMINMAX
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#endif

namespace vlx {
namespace {

// Channel IDs must strictly match VlxFormat on the Java side.
constexpr int kChannelHeapUsed = 0;
constexpr int kChannelHeapCommitted = 1;
constexpr int kChannelHeapMax = 2;
constexpr int kChannelThreadCount = 5;
constexpr int kChannelClassCount = 8;
constexpr int kChannelCpuLoadProcess = 9;

// Read cumulative process CPU time (user + system) in nanoseconds.
int64_t ReadProcessCpuNanos() {
#if defined(VLX_UNIX)
    struct rusage usage;
    if (getrusage(RUSAGE_SELF, &usage) != 0) return -1;
    int64_t user = static_cast<int64_t>(usage.ru_utime.tv_sec) * 1000000000LL +
                   static_cast<int64_t>(usage.ru_utime.tv_usec) * 1000LL;
    int64_t sys = static_cast<int64_t>(usage.ru_stime.tv_sec) * 1000000000LL +
                  static_cast<int64_t>(usage.ru_stime.tv_usec) * 1000LL;
    return user + sys;
#elif defined(VLX_WINDOWS)
    // GetProcessTimes is the Windows equivalent of getrusage, reporting cumulative user
    // and kernel times in 100-nanosecond ticks.
    FILETIME creation, exit, kernel, user;
    if (!::GetProcessTimes(::GetCurrentProcess(), &creation, &exit, &kernel, &user)) return -1;
    auto to_nanos = [](const FILETIME& ft) {
        ULARGE_INTEGER v;
        v.LowPart = ft.dwLowDateTime;
        v.HighPart = ft.dwHighDateTime;
        return static_cast<int64_t>(v.QuadPart) * 100LL;
    };
    return to_nanos(user) + to_nanos(kernel);
#else
    return -1;
#endif
}

int CpuCount() {
#if defined(VLX_UNIX)
    long n = sysconf(_SC_NPROCESSORS_ONLN);
    return n > 0 ? static_cast<int>(n) : 1;
#elif defined(VLX_WINDOWS)
    SYSTEM_INFO info;
    ::GetSystemInfo(&info);
    return info.dwNumberOfProcessors > 0 ? static_cast<int>(info.dwNumberOfProcessors) : 1;
#else
    return 1;
#endif
}

}  // namespace

bool TelemetryCollector::Start(std::string* error) {
    running_.store(true, std::memory_order_release);
    thread_ = std::thread([this]() { Run(); });
    return true;
}

void TelemetryCollector::Stop() {
    if (!running_.exchange(false)) return;
    if (thread_.joinable()) {
        thread_.join();
    }
}

// JVMTI has no direct query for heap used/committed/max bytes, so we read them from
// java.lang.Runtime. Cache method IDs once so each tick performs only three lightweight JNI calls.
bool TelemetryCollector::ResolveRuntimeMethods(JNIEnv* jni) {
    if (runtime_resolved_) return runtime_obj_ != nullptr;
    runtime_resolved_ = true;

    jclass runtime_class = jni->FindClass("java/lang/Runtime");
    if (runtime_class == nullptr) {
        jni->ExceptionClear();
        return false;
    }
    jmethodID get_runtime =
        jni->GetStaticMethodID(runtime_class, "getRuntime", "()Ljava/lang/Runtime;");
    if (get_runtime == nullptr) {
        jni->ExceptionClear();
        jni->DeleteLocalRef(runtime_class);
        return false;
    }
    jobject runtime = jni->CallStaticObjectMethod(runtime_class, get_runtime);
    if (jni->ExceptionCheck()) {
        jni->ExceptionClear();
        jni->DeleteLocalRef(runtime_class);
        return false;
    }

    // Promote to a global reference so it survives across telemetry ticks.
    runtime_obj_ = jni->NewGlobalRef(runtime);
    total_memory_method_ = jni->GetMethodID(runtime_class, "totalMemory", "()J");
    free_memory_method_ = jni->GetMethodID(runtime_class, "freeMemory", "()J");
    max_memory_method_ = jni->GetMethodID(runtime_class, "maxMemory", "()J");

    jni->DeleteLocalRef(runtime);
    jni->DeleteLocalRef(runtime_class);

    return runtime_obj_ != nullptr && total_memory_method_ != nullptr &&
           free_memory_method_ != nullptr;
}

void TelemetryCollector::Run() {
    JavaVM* vm = profiler_->vm();
    JNIEnv* jni = nullptr;
    if (vm->AttachCurrentThreadAsDaemon(reinterpret_cast<void**>(&jni), nullptr) != JNI_OK) {
        VLX_ERROR("Failed to attach telemetry thread to JVM; telemetry channels will be empty");
        return;
    }

    const int64_t interval = profiler_->options().telemetry_interval_nanos;
    auto next_tick = std::chrono::steady_clock::now();

    while (running_.load(std::memory_order_acquire)) {
        next_tick += std::chrono::nanoseconds(interval);
        if (profiler_->IsCollecting()) {
            CollectOnce(jni, NanoTime() - profiler_->base_nanos());
        }
        auto now = std::chrono::steady_clock::now();
        if (next_tick > now) {
            std::this_thread::sleep_until(next_tick);
        } else {
            next_tick = now;
        }
    }

    if (runtime_obj_ != nullptr) {
        jni->DeleteGlobalRef(runtime_obj_);
        runtime_obj_ = nullptr;
    }
    vm->DetachCurrentThread();
}

void TelemetryCollector::CollectOnce(JNIEnv* jni, int64_t timestamp) {
    jvmtiEnv* jvmti = profiler_->jvmti();

    jint thread_count = 0;
    jthread* threads = nullptr;
    if (jvmti->GetAllThreads(&thread_count, &threads) == JVMTI_ERROR_NONE) {
        profiler_->AddTelemetry(kChannelThreadCount, timestamp, thread_count);
        if (threads != nullptr) {
            for (jint i = 0; i < thread_count; i++) {
                jni->DeleteLocalRef(threads[i]);
            }
            jvmti->Deallocate(reinterpret_cast<unsigned char*>(threads));
        }
    }

    jint class_count = 0;
    jclass* classes = nullptr;
    if (jvmti->GetLoadedClasses(&class_count, &classes) == JVMTI_ERROR_NONE) {
        profiler_->AddTelemetry(kChannelClassCount, timestamp, class_count);
        if (classes != nullptr) {
            // Each jclass is a JNI local reference; delete them to avoid overflowing the local ref table.
            for (jint i = 0; i < class_count; i++) {
                jni->DeleteLocalRef(classes[i]);
            }
            jvmti->Deallocate(reinterpret_cast<unsigned char*>(classes));
        }
    }

    if (ResolveRuntimeMethods(jni)) {
        jlong total = jni->CallLongMethod(runtime_obj_, total_memory_method_);
        jlong free = jni->CallLongMethod(runtime_obj_, free_memory_method_);
        if (!jni->ExceptionCheck()) {
            profiler_->AddTelemetry(kChannelHeapUsed, timestamp, total - free);
            profiler_->AddTelemetry(kChannelHeapCommitted, timestamp, total);
        } else {
            jni->ExceptionClear();
        }
        if (max_memory_method_ != nullptr) {
            jlong max = jni->CallLongMethod(runtime_obj_, max_memory_method_);
            if (!jni->ExceptionCheck()) {
                profiler_->AddTelemetry(kChannelHeapMax, timestamp, max);
            } else {
                jni->ExceptionClear();
            }
        }
    }

    int64_t cpu_nanos = ReadProcessCpuNanos();
    int64_t wall_nanos = NanoTime();
    if (cpu_nanos >= 0 && last_cpu_nanos_ >= 0 && wall_nanos > last_wall_nanos_) {
        int64_t cpu_delta = cpu_nanos - last_cpu_nanos_;
        int64_t wall_delta = wall_nanos - last_wall_nanos_;
        // Store CPU load as integer basis points (1/10000) to avoid floating-point values in snapshots.
        // Divide by logical CPU count so saturating 1 core on a 16-core host reports 6.25% rather than 100%.
        int64_t ratio = cpu_delta * 10000 / (wall_delta * CpuCount());
        profiler_->AddTelemetry(kChannelCpuLoadProcess, timestamp, ratio);
    }
    last_cpu_nanos_ = cpu_nanos;
    last_wall_nanos_ = wall_nanos;
}

}  // namespace vlx
