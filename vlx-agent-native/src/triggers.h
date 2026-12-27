#ifndef VLX_TRIGGERS_H
#define VLX_TRIGGERS_H

#include <cstdint>
#include <string>
#include <vector>

namespace vlx {

// Triggers decouple "when to fire" (TriggerCondition) from "what to do" (TriggerAction).
// One trigger = one condition + an ordered list of actions, enabling unattended capture
// in production (e.g., capture a heap dump and save a snapshot when heap usage exceeds 80%).

enum class TriggerConditionKind {
    // Fires once when the JVM starts and collectors initialize.
    kJvmStart,
    // Fires once when the JVM begins shutting down.
    kJvmExit,
    // Fires periodically at a fixed interval, optionally after an initial delay.
    kTimer,
    // Fires when heap usage (used / max) exceeds the configured percentage threshold.
    kHeapUsage,
    // Fires when process CPU load exceeds the configured percentage threshold (100% = all cores saturated).
    kCpuLoad,
    // Fires when the JVM reports JVMTI ResourceExhausted (Java heap or thread creation failure).
    kOutOfMemory,
    // Fires when a target Java method is invoked.
    //
    // Unlike polled or JVMTI-event conditions evaluated natively, method invocation triggers
    // rely on Java bytecode instrumentation inserting a hook into matching methods that calls
    // back into the native trigger engine.
    kMethodCall,
};

enum class TriggerActionKind {
    kStartRecording,
    kStopRecording,
    kSaveSnapshot,
    kHeapDump,
    // Mark all currently live heap objects so subsequent heap dumps can distinguish newly
    // allocated objects since the mark point. Typically paired with a later kHeapDump.
    kMarkHeap,
    // Clear JVMTI object tags placed by kMarkHeap and return the heap to an unmarked state,
    // reclaiming the native memory used by HotSpot's JVMTI tag entries.
    kUnmarkHeap,
    kThreadDump,
    kMonitorDump,
    kBookmark,
    kSleep,
    kPrint,
    // Log details of the triggering method invocation (method, thread, and arguments).
    // Valid only with kMethodCall conditions; rejected during config validation otherwise.
    kPrintMethodCall,
};

// Recording subsystem targeted by startRecording / stopRecording actions.
enum class RecordingTarget { kAll, kCpu, kAlloc, kMonitors, kProbes, kTelemetry };

struct TriggerAction {
    TriggerActionKind kind = TriggerActionKind::kPrint;
    // Action argument: file path, bookmark label, or log message depending on kind.
    std::string text;
    // Sleep duration in nanoseconds for kSleep.
    int64_t nanos = 0;
    RecordingTarget target = RecordingTarget::kAll;
    // Whether kPrintMethodCall logs String argument contents rather than only their lengths.
    // Disabled by default to avoid logging sensitive user payloads (SQL parameters, tokens, PII)
    // unless printMethodCall(values) is explicitly configured.
    bool print_arg_values = false;
};

struct TriggerCondition {
    TriggerConditionKind kind = TriggerConditionKind::kJvmStart;
    // Firing period for kTimer, or polling interval for threshold conditions.
    int64_t interval_nanos = 0;
    // Initial delay before the first check or timer firing.
    int64_t delay_nanos = 0;
    // Percentage threshold (1..100) for kHeapUsage and kCpuLoad.
    int threshold_percent = 0;
    // Target method pattern ("fully.qualified.ClassName.methodName", or "*" for all methods in the class)
    // used by kMethodCall.
    std::string method;
};

struct TriggerDefinition {
    std::string name;
    std::string description;
    bool enabled = true;
    TriggerCondition condition;
    std::vector<TriggerAction> actions;
    // Maximum number of times this trigger may fire (0 = unlimited).
    int64_t limit = 0;
    // Minimum cooldown duration between consecutive firings (0 = none).
    int64_t cooldown_nanos = 0;
};

struct TriggerConfig {
    std::vector<TriggerDefinition> triggers;

    bool empty() const { return triggers.empty(); }
    // Return true if any enabled trigger contains a saveSnapshot action, allowing trigger-only
    // sessions without an explicit output= option.
    bool HasSnapshotAction() const;
};

// Parse an inline trigger specification from the agent option `trigger=...`.
//
// Fields are separated by semicolons and actions by pipes (commas cannot be used because
// top-level agent options are comma-delimited):
//   name=high-heap;on=heapUsage>80%;interval=2s;limit=1;do=heapDump|saveSnapshot(captures/a.vlxsnap)
bool ParseInlineTrigger(const std::string& spec, TriggerDefinition* out, std::string* error);

// Load triggers from a YAML configuration file. Supports block mappings/sequences, single-line
// scalars, and `#` comments (flow collections, multi-line scalars, and anchors are not supported).
bool LoadTriggerConfigFile(const std::string& path, TriggerConfig* out, std::string* error);

// Validate semantic consistency of a parsed trigger configuration (e.g. missing thresholds or actions).
bool ValidateTriggerConfig(const TriggerConfig& config, std::string* error);

// Format a concise single-line summary of a trigger for startup logging.
std::string DescribeTrigger(const TriggerDefinition& trigger);

// Human-readable condition and action names for logs and error messages.
const char* TriggerConditionName(TriggerConditionKind kind);
const char* TriggerActionName(TriggerActionKind kind);

}  // namespace vlx

#endif  // VLX_TRIGGERS_H
