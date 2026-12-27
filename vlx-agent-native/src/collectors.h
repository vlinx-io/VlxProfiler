#ifndef VLX_COLLECTORS_H
#define VLX_COLLECTORS_H

#include <jvmti.h>

#include <atomic>
#include <string>
#include <thread>

namespace vlx {

class Profiler;
struct HeapSnapshotData;

// Periodically samples JVM-wide telemetry metrics (heap usage, thread counts, loaded classes,
// CPU load) via JVMTI, JNI, and OS APIs. Overhead is negligible, so it runs by default.
class TelemetryCollector {
public:
    explicit TelemetryCollector(Profiler* profiler) : profiler_(profiler) {}
    ~TelemetryCollector() { Stop(); }

    bool Start(std::string* error);
    void Stop();

private:
    void Run();
    void CollectOnce(JNIEnv* jni, int64_t now);
    // Cache java.lang.Runtime method IDs on first collection for reuse on subsequent ticks.
    bool ResolveRuntimeMethods(JNIEnv* jni);

    Profiler* profiler_;
    std::atomic<bool> running_{false};
    std::thread thread_;

    jobject runtime_obj_ = nullptr;
    jmethodID total_memory_method_ = nullptr;
    jmethodID free_memory_method_ = nullptr;
    jmethodID max_memory_method_ = nullptr;
    bool runtime_resolved_ = false;

    int64_t last_cpu_nanos_ = -1;
    int64_t last_wall_nanos_ = -1;
};

// Walks the entire heap and exports the object reference graph via JVMTI FollowReferences.
//
// The target JVM is paused at a safepoint for the duration of FollowReferences; multi-GB heaps
// typically pause for several to tens of seconds, making this the heaviest collection action.
bool DumpHeap(Profiler* profiler, HeapSnapshotData* out, std::string* error);

// Writes all collected profiling data to a snapshot file per docs/snapshot-format.md.
bool WriteSnapshotFile(Profiler* profiler, const std::string& path, std::string* error);

// MBean browser: forwards a JSON request to the Java-side MBeanBridge and returns a JSON response.
// Returns a descriptive JSON error object if the Java bridge is unavailable rather than throwing.
std::string HandleMBeanRequest(Profiler* profiler, const std::string& request);

// Toggles read-only mode on the Java-side MBeanBridge (used by mbeanreadonly=true).
void SetMBeanReadOnly(Profiler* profiler, bool read_only);

}  // namespace vlx

#endif  // VLX_COLLECTORS_H
