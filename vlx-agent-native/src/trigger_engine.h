#ifndef VLX_TRIGGER_ENGINE_H
#define VLX_TRIGGER_ENGINE_H

#include <jvmti.h>

#include <cstdio>

#include <atomic>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "triggers.h"

namespace vlx {

class Profiler;
struct ThreadDumpEntry;

// Runtime executor for configured triggers.
//
// Polled conditions (timer, heap usage, CPU load) are evaluated on an internal background thread;
// lifecycle conditions (JVM start, JVM exit) are invoked directly by Profiler; resource exhaustion
// arrives via the JVMTI ResourceExhausted callback; and method call triggers arrive from Java
// bytecode instrumentation. All paths funnel into RunActions.
class TriggerEngine {
public:
    /**
     * Capture a thread dump immediately without firing a configured trigger.
     *
     * <p>Used by live control commands (e.g. the UI "Trigger Thread Dump" action). Reuses the
     * trigger engine's implementation and auxiliary JVMTI monitor capabilities acquired at startup.
     *
     * @param label label stored in the snapshot section and printed at the top of the text file
     */
    bool TakeThreadDumpNow(const std::string& path, const std::string& label, std::string* error);

    TriggerEngine(Profiler* profiler, TriggerConfig config);
    ~TriggerEngine();

    // Early setup during Agent_OnLoad: request JVMTI capabilities for resource exhaustion and
    // monitor inspection before VMInit (many JVMs reject capability requests after VMInit).
    void PrepareEarly(JavaVM* vm);

    // Start the polling thread. Must be called after VMInit so the thread can attach to the JVM.
    bool Start(std::string* error);
    void Stop();

    // Lifecycle and JVMTI event entry points invoked by Profiler / callbacks.
    void FireJvmStart();
    void FireJvmExit();
    // JVMTI ResourceExhausted notification; flags is a bitmask of JVMTI_RESOURCE_EXHAUSTED_*.
    void FireResourceExhausted(jint flags, const char* description);

    // ---- Method Call Triggers (instrumented on the Java side, executed natively) ----
    //
    // Unlike polled conditions evaluated natively, method invocation triggers require bytecode
    // instrumentation on the Java side, which calls back into FireMethodCall when hit.

    // Number of enabled methodCall triggers; the Java agent skips class transformation when 0.
    int MethodTriggerCount() const;
    // Target method pattern for the i-th methodCall trigger (e.g. "com.example.Foo.bar"), or "" if out of range.
    std::string MethodTriggerMethod(int index) const;
    // Whether the i-th methodCall trigger needs boxed argument capture (enabled only when printMethodCall is present).
    bool MethodTriggerWantsArgs(int index) const;
    // Whether the i-th methodCall trigger logs String argument values in addition to lengths.
    bool MethodTriggerWantsArgValues(int index) const;
    // Callback from Java instrumentation reporting a hit; description contains method, thread, and arguments.
    void FireMethodCall(int index, const std::string& description);

    bool HasCondition(TriggerConditionKind kind) const;
    bool HasAction(TriggerActionKind kind) const;

private:
    // Mutable runtime state per trigger, kept separate from the read-only TriggerConfig.
    struct TriggerState {
        int64_t fire_count = 0;
        int64_t last_fire_nanos = 0;
        // Next scheduled evaluation timestamp (used by polled conditions only).
        int64_t next_poll_nanos = 0;
        // Threshold conditions are edge-triggered: fire once upon crossing the threshold, and
        // re-arm only after dropping back below it to avoid filling disk under sustained load.
        bool armed = true;
    };

    void Run();
    // Check whether a polled condition currently holds.
    bool EvaluatePolled(const TriggerDefinition& trigger, TriggerState* state, int64_t now,
                        JNIEnv* jni, std::string* why);
    // Check firing limit and cooldown, then execute configured actions.
    void Fire(size_t index, const std::string& why);
    void RunActions(const TriggerDefinition& trigger, int64_t fire_index, const std::string& why);
    void RunOneAction(const TriggerDefinition& trigger, const TriggerAction& action,
                      int64_t fire_index);

    // Map a 0-based method trigger ordinal back to its index in config_.triggers, or -1 if out of range.
    int MethodTriggerIndexOf(int index) const;

    // Expand {n}, {name}, {time}, and {pid} placeholders and apply default directory/extension.
    std::string ResolvePath(const std::string& raw, const TriggerDefinition& trigger,
                            int64_t fire_index, const char* default_prefix, const char* suffix);

    bool WriteThreadDump(const std::string& path, const TriggerDefinition& trigger,
                         std::string* error);
    // Intern a thread's frames into the shared stack tree, or return -1 when no Java frames exist.
    int32_t InternDumpStack(jvmtiEnv* jvmti, const jvmtiFrameInfo* frames, jint count);
    // Populate contended and owned monitor info into entry, optionally echoing text lines to out.
    void CollectThreadLocks(jvmtiEnv* lock_env, JNIEnv* jni, jthread thread,
                            ThreadDumpEntry* entry, FILE* out);
    bool WriteMonitorDump(const std::string& path, const TriggerDefinition& trigger,
                          std::string* error);

    // Read heap usage percentage (used / max), or -1 on failure.
    int ReadHeapUsagePercent(JNIEnv* jni);
    // Read process CPU load percentage (100% = all logical cores saturated), or -1 on failure.
    int ReadCpuLoadPercent(int64_t now);
    bool ResolveRuntimeMethods(JNIEnv* jni);

    Profiler* profiler_;
    TriggerConfig config_;
    std::vector<TriggerState> states_;

    std::atomic<bool> running_{false};
    std::atomic<bool> finished_{false};
    std::thread thread_;
    // Serialize side-effecting actions (file writes, heap walks) across the polling thread,
    // VM shutdown thread, OOM thread, and instrumented application threads.
    std::recursive_mutex action_mutex_;
    // Monotonic global firing counter shared across all triggers so generated filenames sort chronologically.
    std::atomic<int64_t> fire_sequence_{0};

    // Dedicated auxiliary JVMTI environment for ResourceExhausted callbacks and monitor queries,
    // keeping the primary profiler JVMTI environment's callback table isolated.
    jvmtiEnv* aux_jvmti_ = nullptr;
    // True when the JVM granted monitor inspection capabilities on aux_jvmti_.
    bool aux_monitor_caps_ = false;
    std::atomic<bool> oom_handled_{false};

    // Indices into config_.triggers for enabled methodCall triggers, in configuration order,
    // giving the Java agent dense 0-based trigger ordinals to embed in instrumented bytecode.
    std::vector<size_t> method_triggers_;
    // Call context string from the active FireMethodCall invocation, read by kPrintMethodCall
    // under action_mutex_ serialization.
    std::string last_method_call_;

    JavaVM* vm_ = nullptr;
    jobject runtime_obj_ = nullptr;
    jmethodID total_memory_method_ = nullptr;
    jmethodID free_memory_method_ = nullptr;
    jmethodID max_memory_method_ = nullptr;
    bool runtime_resolved_ = false;

    int64_t last_cpu_nanos_ = -1;
    int64_t last_wall_nanos_ = -1;
};

// Return the process-wide TriggerEngine instance, or nullptr if not initialized.
// Used by C-style JVMTI and JNI callbacks that lack an explicit engine pointer.
TriggerEngine* CurrentTriggerEngine();


}  // namespace vlx

#endif  // VLX_TRIGGER_ENGINE_H
