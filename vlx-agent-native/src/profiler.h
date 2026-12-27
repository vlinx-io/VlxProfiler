#ifndef VLX_PROFILER_H
#define VLX_PROFILER_H

#include <jvmti.h>

#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

#include "dictionary.h"
#include "heap_spill.h"
#include "options.h"
#include "thread_registry.h"

namespace vlx {

// Monotonic clock in nanoseconds. Wall-clock time must not be used for durations because NTP
// adjustments can step system time backward and produce negative intervals.
int64_t NanoTime();

// Wall-clock timestamp in milliseconds since Unix epoch, used only for snapshot creation time.
int64_t WallMillis();

struct CpuSample {
    int64_t timestamp;
    int32_t thread_id;
    int32_t stack_id;
    int32_t thread_state;
    int64_t weight;
};

struct AllocSample {
    int64_t timestamp;
    int32_t thread_id;
    int32_t stack_id;
    int32_t class_id;
    int64_t size;
    int64_t scale;
    int32_t flags;
};

struct MonitorEvent {
    int64_t timestamp;
    int32_t event_type;
    int32_t thread_id;
    int32_t owner_thread_id;
    int32_t monitor_class_id;
    // Identity hash of the monitor instance (0 = unrecorded). **Not a heap snapshot object ID**
    // -- those two ID spaces do not match; see `MonitorIdentity` in `profiler.cpp`. Named
    // `monitor_object_id` here solely to mirror `monitorObjectId` in the binary wire format.
    int64_t monitor_object_id;
    int64_t duration_nanos;
    int32_t stack_id;
};

struct GcEvent {
    int64_t timestamp;
    int64_t duration_nanos;
    int32_t collector_name_idx;
    int32_t cause_idx;
    int64_t heap_used_before;
    int64_t heap_used_after;
    int32_t flags;
};

// An aggregated exception throw site: an exception class thrown at a specific bytecode location.
//
// Aggregated rather than stored per throw (see `VlxFormat.SECTION_EXCEPTIONS`) because frameworks
// that use exceptions for control flow can otherwise inflate snapshots by orders of magnitude.
struct ExceptionSite {
    int32_t class_id;          // Thrown exception class ID
    int32_t method_idx;        // Throwing method index
    int32_t location;          // Bytecode index within the throwing method
    int32_t stack_id;          // Call stack captured on first sight (-1 if unavailable)
    int64_t count;             // Total throws observed at this site
    int64_t first_nanos;       // First and last timestamps on the recording timeline
    int64_t last_nanos;
    int64_t uncaught_count;    // Throws with no matching catch handler in the throwing frame/stack
};

// Detailed GC cycle metadata decoded on the Java side from JMX GC notifications.
//
// Distinct from `GcEvent` (which is recorded by JVMTI pause callbacks at nanosecond precision);
// `GcDetail` supplies collector name, GC cause, and before/after heap occupancy that JVMTI
// callbacks cannot query. Matched to `GcEvent` entries by timestamp when writing snapshots.
struct GcDetail {
    int64_t start_nanos;       // Converted onto the native recording timeline
    int64_t duration_nanos;    // Collector-reported duration (millisecond resolution)
    int64_t heap_used_before;
    int64_t heap_used_after;
    int32_t collector_name_idx;
    int32_t cause_idx;
    bool full;
    bool matched;              // Whether paired with a JVMTI `GcEvent`
};

struct TelemetryPoint {
    int64_t timestamp;
    int64_t value;
};

struct ThreadStateChange {
    int64_t timestamp;
    int32_t thread_id;
    int32_t new_state;
};

// Thread state codes. Must stay 1-to-1 with `VlxFormat.THREAD_STATE_*` and consistent with
// `TranslateThreadState` in `sampler_jvmti.cpp` so thread timelines and CPU views agree.
constexpr int32_t kThreadStateRunnable = 0;
constexpr int32_t kThreadStateWaiting = 1;
constexpr int32_t kThreadStateBlocked = 2;
constexpr int32_t kThreadStateNetIo = 3;
constexpr int32_t kThreadStateFileIo = 4;
constexpr int32_t kThreadStateInactive = 5;

// Classifies whether a top-of-stack native method belongs to network I/O or file I/O based on
// its declaring class prefix. Returns -1 when unrecognized ("not I/O; keep current state").
//
// Intentionally narrow prefix list: false negatives leave a thread as Runnable, whereas false
// positives would misclassify active CPU work as I/O wait. Must stay aligned with `RefineIoState`
// in `sampler_jvmti.cpp`.
//
// Signal sampling always marks its samples Runnable because CPU-time timers only fire on threads
// actively executing on a CPU; threads blocked in kernel I/O receive no CPU signals and appear
// only on the polled thread-state timeline.
int32_t ClassifyIoByClassName(const char* class_name);

// Maps JVMTI thread state bitmasks to `kThreadState*` codes. Shared between thread-state polling
// and trigger thread dumps so both views report identical states.
int32_t TranslateThreadState(jint jvmti_state);

// Returns our internal thread ID for `thread`, or -1 if unregistered.
int32_t ThreadIdOf(jvmtiEnv* jvmti, jthread thread);

// Computes the monitor identity hash for `monitor` (see `MonitorEvent::monitor_object_id`).
// Shared between monitor events and thread dumps so the same lock instance gets the same ID.
int64_t MonitorIdentity(jvmtiEnv* jvmti, jobject monitor);

// A high-level operation intercepted by a Java probe (e.g., a JDBC query or HTTP request).
// Recorded by Java bytecode instrumentation and delivered over JNI.
struct ProbeEvent {
    int64_t timestamp;
    int32_t probe_id;
    int32_t thread_id;
    int32_t stack_id;
    int64_t duration_nanos;
    // String pool index of the operation payload (e.g., SQL text), or 0 if none.
    int32_t payload_idx;
    // Associated long-lived control object ID (e.g., JDBC connection or socket), or 0 if none.
    int64_t control_object_id;
    // String pool index of the enclosing split context (e.g., HTTP endpoint template), or 0 if
    // not under any split. Written into parallel section 19 alongside section 16.
    int32_t split_idx;
    // Bitmask flags; see `kProbeFlag*` constants below.
    int32_t flags;
};

// Bit layout for `ProbeEvent::flags`.
//
// Bits 0..7 encode the probe-specific operation subtype (e.g., JDBC query vs. update vs. batch).
constexpr int32_t kProbeEventTypeMask = 0xFF;
// Set when the intercepted call exited by throwing an exception.
constexpr int32_t kProbeFlagThrew = 1 << 8;
// Set when no call stack was captured (`probestack=0` or stack capture failed), preventing
// `stack_id == 0` from being misinterpreted as stack-tree node 0.
constexpr int32_t kProbeFlagNoStack = 1 << 9;

// A long-lived **Control Object** (such as a JDBC connection or socket) whose open/close
// lifecycle is tracked to detect resource leaks (objects with `close_nanos == 0` at snapshot end).
struct ControlObject {
    int64_t id;
    int32_t probe_id;
    // Description string index (e.g., JDBC URL).
    int32_t name_idx;
    int64_t open_nanos;
    // Close timestamp, or 0 if still open at snapshot completion (indicating a potential leak).
    int64_t close_nanos;
    // Call stack and thread that opened this object, used to pinpoint leak origins.
    int32_t open_stack_id;
    int32_t thread_id;
};

// Probe registration metadata written to META so UI views can label `probeId` values (e.g., "JDBC").
struct ProbeInfo {
    std::string name;
    std::string display_name;
    // Whether this probe defines a split context under which downstream probe events are grouped.
    bool is_split = false;
};

// Aggregated call-path entry recorded in instrumentation mode (`mode=instrument`).
//
// Represents cumulative invocation count and duration for `(thread_id, stack_id)` rather than
// individual calls, keeping memory bounded even when millions of method calls execute per second.
struct InstrumentCall {
    // Node ID in the shared `StackTree` (same tree used by CPU sampling so Call Tree views
    // work uniformly across both modes).
    int32_t stack_id = -1;
    int32_t thread_id = -1;
    int64_t invocations = 0;
    int64_t total_nanos = 0;
};

// A distributed **Request Tracing** span representing a unit of work in this process.
//
// Carries W3C Trace Context identifiers (128-bit trace ID + 64-bit span ID) so snapshots from
// multiple services participating in the same request can be correlated. Stored in its own
// snapshot section to preserve backward compatibility with `PROBE_EVENTS` and avoid overhead
// on inner probe calls.
struct TraceSpan {
    int64_t timestamp = 0;
    // 128-bit W3C trace ID split into high and low 64-bit words.
    int64_t trace_hi = 0;
    int64_t trace_lo = 0;
    // Span ID and parent span ID (`parent_span_id == 0` marks a root span in this trace).
    int64_t span_id = 0;
    int64_t parent_span_id = 0;
    int64_t duration_nanos = 0;
    // Portion of `duration_nanos` spent waiting rather than executing on CPU (e.g., coroutine
    // suspension, `Future.get`, or lock wait). 0 when unmeasured or zero wait.
    int64_t wait_nanos = 0;
    int32_t thread_id = -1;
    // Span name index in the string pool (typically an endpoint route or downstream target).
    int32_t name_idx = 0;
    // W3C trace-flags byte (bit 0 = sampled).
    int32_t flags = 0;
    // Span side: server or client (`kTraceKind*`).
    int32_t kind = 0;
};

// Span direction constants used to pair outbound client spans with inbound server spans across
// process snapshots.
constexpr int32_t kTraceKindServer = 1;
constexpr int32_t kTraceKindClient = 2;

struct Bookmark {
    int64_t timestamp;
    int32_t name_idx;
    int32_t color;
    int32_t flags;
};

// Point-in-time snapshot of a single thread inside a Thread Dump: stack, state, and monitors.
struct ThreadDumpEntry {
    int32_t thread_id = -1;
    // StackTree node ID, or -1 if the thread had no Java frames (e.g., pure native thread).
    int32_t stack_id = -1;
    // One of the `kThreadState*` constants above.
    int32_t state = 0;
    // Bit 0: daemon thread; bit 1: virtual thread.
    int32_t flags = 0;
    // Identity hash of the monitor this thread is contended/waiting on (0 = none).
    int64_t wait_object = 0;
    int32_t wait_class = -1;
    // Current owner thread ID of `wait_object`, or -1 if unknown.
    int32_t wait_owner = -1;
    // Monitors currently owned by this thread as `(monitor_identity, class_id)` pairs.
    std::vector<std::pair<int64_t, int32_t>> held;
};

// Bit 0: thread dump includes monitor ownership/contention info (JVMTI monitor capability held).
constexpr int32_t kThreadDumpFlagHasLocks = 1;

struct ThreadDump {
    int64_t timestamp = 0;
    // String pool index of the dump label (e.g., trigger name or manual capture label).
    int32_t label_idx = 0;
    int32_t flags = 0;
    // Count of live virtual threads at capture time.
    //
    // Recorded explicitly because JVMTI `GetAllStackTraces` omits virtual threads; surfacing
    // this count prevents a dump missing hundreds of thousands of virtual threads from looking
    // like an idle 30-thread process.
    int64_t live_virtual_threads = 0;
    std::vector<ThreadDumpEntry> entries;
};

// Per-thread in-flight monitor contention/wait state plus last recorded thread state.
//
// Needed for two reasons:
// 1. JVMTI emits separate `Enter` / `Entered` (and `Wait` / `Waited`) callbacks, so start state
//    must be stashed to compute wait duration upon completion.
// 2. Truly deadlocked threads never reach `Entered`; scanning remaining in-flight blocks when
//    writing a snapshot exposes active deadlocks.
//
// Contended enter (`blocked`) and `Object.wait` (`waiting`) use separate fields because waking
// from `Object.wait` immediately re-contends for the monitor before `Waited` finishes, nesting
// the two intervals in time.
struct PendingMonitor {
    bool blocked = false;
    int32_t block_monitor_class = -1;
    int32_t block_owner = -1;
    int32_t block_stack = -1;
    // Monitor identity hash (see `MonitorEvent::monitor_object_id`).
    int64_t block_monitor_object = 0;
    int64_t block_start_nanos = 0;
    // Timestamp at which another contending thread observed this thread already holding the
    // monitor (0 = not observed).
    //
    // Closes the microsecond gap between actual lock acquisition and delivery of `Entered`: if
    // another thread already sees us as the owner, our block ended by that moment, avoiding
    // spurious two-thread wait cycles and improving duration accuracy.
    int64_t block_acquired_nanos = 0;
    // Snapshot generation that last flushed this in-flight block, preventing duplicate entries
    // within the same snapshot write.
    int64_t block_flushed_generation = -1;

    bool waiting = false;
    int32_t wait_monitor_class = -1;
    int32_t wait_stack = -1;
    int64_t wait_monitor_object = 0;
    int64_t wait_start_nanos = 0;
    int64_t wait_flushed_generation = -1;

    // Last emitted `THREAD_STATES` value for deduplicating consecutive identical states (-1 = none).
    int32_t last_state = -1;
};

// Captured heap graph data: flat object and reference arrays mapping directly to snapshot sections.
struct HeapSnapshotData {
    struct ObjectRecord {
        uint32_t class_id;
        uint32_t shallow_size;
        uint64_t ref_start;
        uint32_t ref_count;
        uint32_t flags;
    };
    struct RefRecord {
        uint32_t target_id;
        // Low 8 bits: reference kind; high 24 bits: field-name string pool index (see
        // `docs/snapshot-format.md` 3.13). During raw traversal the high 24 bits temporarily hold
        // the JVMTI field index before the merge pass resolves string pool indices.
        uint32_t kind_and_name;
    };
    struct RootRecord {
        uint32_t object_id;
        uint32_t root_type;
        int32_t thread_id;
        int32_t stack_id;
    };
    // Optional primitive summary for an object (`value` = array length, String char length, or
    // known collection size; `hash` = String content hash). Sorted by `object_id` ascending.
    struct PrimitiveRecord {
        uint32_t object_id;
        uint32_t value;
        uint64_t hash;
    };

    // Disk-backed spill vectors keep resident memory small inside the target JVM when traversing
    // multi-hundred-MB object graphs.
    SpillVector<ObjectRecord> objects;
    SpillVector<RefRecord> refs;
    std::vector<RootRecord> roots;
    // Populated only when `heap.primitives=true`.
    SpillVector<PrimitiveRecord> primitives;
    // True if captured after `MarkHeap`; objects without `FLAG_OLD` were allocated after the mark.
    bool marked = false;
    // Count of objects allocated since the mark (`0` when `marked == false`).
    uint64_t new_since_mark = 0;
    // Whether field names on reference edges were resolved.
    bool ref_field_names = false;
    // Sampled String content (`hash -> UTF-8 text`) for duplicate-string Inspections.
    std::unordered_map<uint64_t, std::string> string_samples;
    bool valid = false;
};

class Profiler;
class LiveChannel;

// Handshake metadata sent to the analysis server when establishing a Live Session.
// Defined here rather than in `live_channel.h` to avoid circular header inclusion.
struct LiveHelloInfo {
    std::string agent_version;
    int64_t pid = 0;
    std::string process_name;
    std::string jvm_version;
    std::string jvm_vendor;
    std::string os_name;
    std::string os_arch;
    int32_t cpu_count = 1;
    // Recording start wall-clock time in epoch milliseconds, used to map relative ns to wall time.
    int64_t start_millis = 0;
    // Bitmask of recording categories enabled at startup (controls which UI toggles are available).
    int32_t enabled_recordings = 0;
};


// Declared as standalone functions (and friends of `Profiler`) so snapshot serialization and
// heap traversal remain isolated in their own translation units.
struct SamplingStats;
void AppendSamplingQuality(const SamplingStats& stats,
                           std::vector<std::pair<std::string, std::string>>* meta);
bool WriteSnapshotFile(Profiler* profiler, const std::string& path, std::string* error);
bool DumpHeap(Profiler* profiler, HeapSnapshotData* out, std::string* error);

// Marks every currently live object on the heap (after forcing a full GC) so subsequent heap
// snapshots can distinguish newly allocated objects from pre-existing ones.
//
// Cheaper than a full heap dump because it visits objects without traversing reference edges, at
// the cost of JVMTI tag table memory (~64 bytes per tagged object) until `UnmarkHeap` or exit.
// Sets `*marked_objects` to the number of tagged objects.
bool MarkHeap(Profiler* profiler, uint64_t* marked_objects, std::string* error);

// Clears all JVMTI heap tags set by `MarkHeap`, returning the heap to an unmarked state and
// releasing per-object tag entries. Sets `*cleared_objects` to the number of untagged objects.
bool UnmarkHeap(Profiler* profiler, uint64_t* cleared_objects, std::string* error);

// Virtual thread mount-tracking counters written to snapshot META and shutdown logs so users can
// evaluate mount/unmount callback overhead on their workload.
int64_t VirtualMountCount();
int64_t VirtualUnmountCount();
int64_t VirtualMountNanos();
int64_t VirtualMountOrphanCount();
int64_t VirtualNoCarrierCount();

// Process-wide singleton coordinator for the native profiler agent.
//
// Aggregates data from all collectors and serializes snapshots on trigger or shutdown; all
// post-processing and analysis happen in the analysis engine/server.
class Profiler {
public:
    friend class LiveChannel;
    friend bool WriteSnapshotFile(Profiler* profiler, const std::string& path, std::string* error);
    friend bool DumpHeap(Profiler* profiler, HeapSnapshotData* out, std::string* error);

    static Profiler& Instance();

    // Stores options and early state without starting collector threads.
    //
    // Split from `StartCollectors` because `Agent_OnLoad` runs before the JVM is initialized:
    // attaching native threads or delivering profiling signals while thread/TLAB structures are
    // still being bootstrapped would crash the VM.
    bool Init(JavaVM* vm, jvmtiEnv* jvmti, const Options& options, std::string* error);

    // Starts active collector threads. Must be called after `VMInit` (or immediately on dynamic
    // `Agent_OnAttach`, when the VM is already running).
    bool StartCollectors(std::string* error);

    void Stop();
    bool IsRunning() const { return running_.load(std::memory_order_acquire); }
    // True once active collection has started (after `delay=`, if configured).
    bool IsCollecting() const { return collecting_.load(std::memory_order_acquire); }

    const Options& options() const { return options_; }
    jvmtiEnv* jvmti() const { return jvmti_; }
    JavaVM* vm() const { return vm_; }
    int64_t base_nanos() const { return base_nanos_; }

    StringTable& strings() { return strings_; }
    MethodTable& methods() { return methods_; }
    ClassTable& classes() { return classes_; }
    StackTree& stacks() { return stacks_; }
    ThreadRegistry& threads() { return threads_; }

    // ---- Event ingestion (called by collectors) ----
    void AddCpuSample(const CpuSample& sample);
    void AddAllocSample(const AllocSample& sample);
    void AddMonitorEvent(const MonitorEvent& event);
    void AddProbeEvent(const ProbeEvent& event);
    void AddGcEvent(const GcEvent& event);
    void AddTelemetry(int channel, int64_t timestamp, int64_t value);
    void AddThreadStateChange(const ThreadStateChange& change);
    void AddBookmark(const std::string& name, int32_t color);
    // Appends a captured Thread Dump into the snapshot (cold path, invoked by triggers/live commands).
    void AddThreadDump(ThreadDump dump);
    void NoteDroppedEvents(int64_t count);

    // ---- Probes (invoked from Java over JNI) ----
    //
    // Probe IDs are assigned on the Java side and stored by ID here so both sides never drift.
    void RegisterProbe(int32_t probe_id, const std::string& name, const std::string& display_name,
                       bool is_split);
    // Records a probe event (`duration_nanos` is subtracted from current relative time for start timestamp).
    void RecordProbeEvent(int32_t probe_id, int32_t flags, int32_t payload_idx, int32_t split_idx,
                          int64_t duration_nanos, int64_t control_object_id, JNIEnv* jni);
    // Records per-probe rate-limit drop counts reported by Java at finalization for META.
    void NoteProbeThrottled(int32_t probe_id, int64_t count);
    // Records an auxiliary key/value diagnostic entry for `probe.<probe_id>.<key>` in META
    // (e.g., custom probe flags and payload-extraction overhead).
    void NoteProbeStat(int32_t probe_id, const std::string& key, const std::string& value);

    // Records the first raw statement example for a normalized template ID; duplicates are ignored.
    void NoteTemplateSample(int32_t template_id, const std::string& raw_example);

    // ---- Instrumentation mode (invoked from Java over JNI) ----
    //
    // Kept completely separate from the probe event pipeline and its rate limiters because
    // instrumentation aggregates millions of call counts in a call tree rather than emitting
    // per-call stack events.
    bool InstrumentEnabled() const { return options_.instrument_mode; }
    const std::string& InstrumentFilterText() const { return options_.instrument_filter; }
    // Interns an instrumented method by `(class_name, method_name, signature)` at class-load time.
    int32_t InternInstrumentMethod(const std::string& class_name, const std::string& method_name,
                                   const std::string& signature);
    // Finds or creates a child node in the shared `StackTree` (`parent_node == -1` for root frame).
    int32_t InternInstrumentNode(int32_t parent_node, int32_t method_idx);
    // Appends a drained call-tree summary record during snapshot serialization.
    void AddInstrumentCall(int32_t stack_id, int32_t thread_id, int64_t invocations,
                           int64_t total_nanos);
    // Records an instrumentation diagnostic entry under `instrument.<key>` in META.
    void NoteInstrumentStat(const std::string& key, const std::string& value);
    // Caches the Java-side `InstrumentRuntime.drainToNative` callback handle at agent startup.
    void ArmInstrumentDrain(JNIEnv* jni);
    // Triggers Java-side instrumentation trees to flush into native tables before snapshot write.
    int32_t DrainInstrumentation(JNIEnv* jni);
    void SnapshotLiveInstrumentation(JNIEnv* jni);

    // ---- Request Tracing (invoked from Java over JNI) ----
    //
    // Separate from probe events: trace spans are created only at request boundaries (a few spans
    // per request), so a plain mutex suffices.
    void RecordTraceSpan(int64_t trace_hi, int64_t trace_lo, int64_t span_id,
                         int64_t parent_span_id, int32_t flags, int32_t kind,
                         int32_t name_idx, int64_t duration_nanos, int64_t wait_nanos);
    // Records a request-tracing diagnostic entry under `trace.<key>` in META.
    void NoteTraceStat(const std::string& key, const std::string& value);
    size_t TraceSpanCount() const;

    // ---- Control Objects ----
    //
    // Registers a newly opened control object and returns its tracking ID (cached by Java until close).
    int64_t OpenControlObject(int32_t probe_id, int32_t name_idx, JNIEnv* jni);
    // Marks a control object closed (no-op if `id` is unknown or was dropped due to capacity limits).
    void CloseControlObject(int64_t id);
    bool ProbesEnabled() const { return options_.record_probes; }
    // Returns true if `method` is one of the profiler's own top-of-stack probe bridge frames.
    bool IsOwnProbeFrame(jmethodID method) const;
    // Configured stack capture depth for probe events (0 = disabled).
    int ProbeStackDepth() const { return options_.probe_stack_depth; }

    // ---- JVMTI event callbacks ----
    void OnThreadStart(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread, bool is_virtual);
    void OnThreadEnd(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread);
    // HotSpot JVMTI extension callbacks (`com.sun.hotspot.events.VirtualThreadMount` / `Unmount`),
    // enabled only when `vthreadmount=true`. Invoked on the carrier thread with `GetCurrentThread`
    // identifying the virtual thread.
    void OnVirtualThreadMount(jvmtiEnv* jvmti, JNIEnv* jni);
    void OnVirtualThreadUnmount(jvmtiEnv* jvmti, JNIEnv* jni);
    void OnSampledObjectAlloc(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread, jobject object,
                              jclass object_class, jlong size);
    // Fired when a thread begins contending for a monitor held by another thread -- essential for
    // deadlock visibility because deadlocked threads block here and never reach `Entered`.
    void OnMonitorContendedEnter(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread, jobject monitor);
    void OnMonitorContendedEntered(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread, jobject monitor);
    void OnMonitorWait(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread, jobject monitor,
                       jlong timeout);
    void OnMonitorWaited(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread, jobject monitor,
                         jlong timeout);
    // Current relative timestamp in nanoseconds since recording base (`base_nanos_`).
    int64_t RelativeNow() const;

    void OnGarbageCollectionStart();
    void OnGarbageCollectionFinish();
    // Receives JMX GC notification details from the Java notification thread.
    void NoteGcDetail(const std::string& collector_name, const std::string& cause,
                      int64_t start_nanos, int64_t duration_nanos, int64_t heap_used_before,
                      int64_t heap_used_after, bool full);
    // JVMTI Exception callback (subscribed only when `exceptions=true`).
    void OnException(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread, jmethodID method,
                     jlocation location, jobject exception, jmethodID catch_method);
    void OnVMDeath(jvmtiEnv* jvmti, JNIEnv* jni);

    // Captures a full heap snapshot (forces a full GC and traverses the entire object graph,
    // pausing the target application for the duration).
    bool TakeHeapSnapshot(std::string* error);

    bool WriteSnapshot(const std::string& path, std::string* error);

    // ---- Guarded entry points for trigger and live-session actions ----
    //
    // Serialized through `finalize_mutex_` so trigger-driven actions cannot race against
    // duration expiry or JVM shutdown over `heap_` or output files.
    bool TakeHeapSnapshotGuarded(const char* reason, std::string* error);
    bool SaveSnapshotGuarded(const std::string& path, const char* reason, std::string* error);
    // Tags all currently live heap objects so subsequent heap dumps flag newly allocated objects.
    bool MarkHeapGuarded(const char* reason, std::string* error);
    // Clears all heap tags, returning subsequent heap dumps to an unmarked state.
    bool UnmarkHeapGuarded(const char* reason, std::string* error);

    // Whether the heap currently holds active mark tags.
    bool heap_marked() const { return heap_marked_.load(std::memory_order_acquire); }
    // Number of live objects tagged at the last `MarkHeap` call.
    uint64_t heap_marked_objects() const {
        return heap_marked_objects_.load(std::memory_order_relaxed);
    }
    // Relative timestamp of the active heap mark, or -1 if unmarked.
    int64_t heap_mark_nanos() const { return heap_mark_nanos_.load(std::memory_order_relaxed); }
    // Dynamically enables or disables a recording category (enabling any category also turns on
    // overall collection).
    void SetRecording(RecordingTarget target, bool on);

    // Builds handshake metadata for the live channel. Calls JNI and must run on an attached thread.
    LiveHelloInfo BuildHelloInfo();

    // Returns a thread-safe copy of registered probe metadata for live-stream synchronization.
    std::vector<ProbeInfo> ProbeSnapshot() const;

    // Captures an immediate Thread Dump (reusing the trigger engine implementation).
    bool TakeThreadDumpNow(const std::string& path, const std::string& label, std::string* error);

    // Forces an immediate full garbage collection via JVMTI.
    bool RunGcNow(std::string* error);

    // Runs finalization once (optional exit heap dump + snapshot file write), serializing
    // concurrent callers from the duration timer thread and `VMDeath`.
    void Finalize(const char* reason);

    // Interns an array of `jmethodID` frames into `StackTree`. Calls JVMTI method queries and
    // must NEVER be called inside a signal handler.
    int32_t InternStackFromFrames(const jmethodID* methods, const jint* bcis, int count);

    // Polls all platform threads and emits `ThreadStateChange` records for any changed states.
    void PollThreadStates(JNIEnv* jni);

    // Emits a thread state transition if `state` differs from the thread's last recorded state.
    void NoteThreadState(int32_t thread_id, int32_t state, int64_t now);

    // Refines a `RUNNABLE` + `JVMTI_THREAD_STATE_IN_NATIVE` thread into network or file I/O by
    // peeking its top frame and caching the classification by `jmethodID`. Returns -1 if not I/O.
    int32_t RefineIoStateOfThread(jthread thread);

    // Whether JVMTI granted `can_get_monitor_info` for resolving monitor owners.
    bool CanResolveMonitorOwner() const { return monitor_owner_available_; }
    void SetMonitorOwnerAvailable(bool available) { monitor_owner_available_ = available; }

    // Whether HotSpot `VirtualThreadMount` / `Unmount` extension events were actually subscribed
    // (options may request `vthreadmount=true` on a JVM without those extension events).
    bool VirtualMountTrackingActive() const {
        return virtual_mount_tracking_.load(std::memory_order_acquire);
    }
    void SetVirtualMountTrackingActive(bool active) {
        virtual_mount_tracking_.store(active, std::memory_order_release);
    }
    // Whether `GetCurrentContendedMonitor` is available for snapshot-time deadlock resolution.
    void SetStuckMonitorAvailable(bool available) { stuck_monitor_available_ = available; }

private:
    Profiler() = default;

    // Updates rolling event counters and trims the oldest window if caps are exceeded.
    // Caller must hold `events_mutex_`.
    void AfterEventAddedLocked(size_t record_bytes);
    // Evicts the oldest time slice across rolling event tables. Caller must hold `events_mutex_`.
    void TrimOldestEventsLocked();
    // Recomputes total event count and byte estimate after trimming. Caller must hold `events_mutex_`.
    void RecountEventsLocked();

    ~Profiler() = default;
    Profiler(const Profiler&) = delete;
    Profiler& operator=(const Profiler&) = delete;

    void StartDelayTimerIfNeeded();

    // Synthesizes monitor events for threads still blocked/waiting on a monitor at snapshot time
    // so active deadlocks appear in the snapshot.
    void FlushPendingMonitorBlocks();

    // Queries threads currently contended on a monitor twice back-to-back to confirm stable
    // deadlock wait edges before snapshot serialization.
    std::unordered_map<int32_t, MonitorEvent> ResolveStuckThreads();
    // Performs one pass querying each platform thread's current contended monitor and its owner.
    void ReadStuckThreadsOnce(JNIEnv* jni, std::unordered_map<int32_t, MonitorEvent>* out);

    // Sorts delta-timestamp-encoded event tables before snapshot serialization to repair minor
    // out-of-order arrivals from concurrent threads and flushed pending blocks.
    void SortEventsForWriteLocked();

    // Checks and caches whether `method` belongs to the `io.vlinx.profiler.` probe bridge prefix.
    bool LearnOwnProbeFrame(jmethodID method);

    // Returns (growing if needed) the `PendingMonitor` slot for `thread_id`. Caller holds `pending_mutex_`.
    PendingMonitor* PendingSlotLocked(int32_t thread_id);

    // Writes a snapshot file without setting `snapshot_written_` (used by triggers saving to
    // auxiliary paths without suppressing the final exit snapshot).
    bool WriteSnapshotUnguarded(const std::string& path, std::string* error);

    JavaVM* vm_ = nullptr;
    jvmtiEnv* jvmti_ = nullptr;
    Options options_;
    int64_t base_nanos_ = 0;
    int64_t start_wall_millis_ = 0;

    std::atomic<bool> running_{false};
    std::atomic<bool> collecting_{false};

    // Per-category recording gates toggled at runtime by triggers or live commands. Checked at
    // event ingestion so samplers remain decoupled from trigger state.
    std::atomic<bool> record_cpu_{true};
    std::atomic<bool> record_alloc_{true};
    std::atomic<bool> record_monitors_{true};
    std::atomic<bool> record_probes_{true};
    std::atomic<bool> record_telemetry_{true};
    std::atomic<bool> record_thread_states_{true};
    std::atomic<int64_t> dropped_events_{0};
    // Whether JVMTI granted `can_get_monitor_info`.
    bool monitor_owner_available_ = false;
    std::atomic<bool> virtual_mount_tracking_{false};
    bool stuck_monitor_available_ = false;

    // Whether thread-state polling classifies native frames into Net/File I/O (`VLX_THREAD_STATE_IO=off` disables).
    bool refine_io_state_ = true;
    // Cache mapping top-of-stack native `jmethodID` to I/O thread state (`kThreadStateNetIo` /
    // `kThreadStateFileIo` / `-1`).
    std::mutex io_cache_mutex_;
    std::unordered_map<jmethodID, int32_t> io_state_cache_;
    // Monotonic snapshot generation counter used to deduplicate flushed pending monitor blocks.
    std::atomic<int64_t> snapshot_generation_{0};
    // Guards against overwriting a duration-completed primary snapshot during subsequent `VMDeath`.
    std::atomic<bool> snapshot_written_{false};

    StringTable strings_;
    MethodTable methods_;
    ClassTable classes_;
    StackTree stacks_;
    ThreadRegistry threads_;

    // Serializes concurrent finalization and heap operations with a bounded wait so a stalled
    // dump cannot hang JVM shutdown indefinitely.
    std::timed_mutex finalize_mutex_;

    // Per-thread pending monitor contention/wait slots and last thread state, indexed by `thread_id`.
    // Kept out of signal-handler TLS so monitor bookkeeping remains isolated from async sampling.
    mutable std::mutex pending_mutex_;
    std::vector<PendingMonitor> pending_;

    std::mutex events_mutex_;
    std::vector<CpuSample> cpu_samples_;
    std::vector<AllocSample> alloc_samples_;
    std::vector<MonitorEvent> monitor_events_;
    std::vector<ProbeEvent> probe_events_;
    std::vector<GcEvent> gc_events_;
    std::vector<ThreadStateChange> thread_states_;
    std::vector<Bookmark> bookmarks_;
    // Captured Thread Dumps (excluded from rolling event trimming).
    std::vector<ThreadDump> thread_dumps_;
    std::vector<std::vector<TelemetryPoint>> telemetry_;

    // Running totals of rolling event tables for O(1) cap checks under `events_mutex_`.
    int64_t event_count_ = 0;
    int64_t event_bytes_ = 0;
    // Cumulative events evicted by retention caps and number of trim passes (reported in META).
    int64_t events_dropped_by_limit_ = 0;
    int64_t event_trim_count_ = 0;
    // Timestamp of the earliest retained event after trimming (reported in META).
    int64_t retained_from_nanos_ = 0;

    // Monotonic start timestamp of the active GC pause.
    std::atomic<int64_t> gc_start_nanos_{0};

    // Asynchronous JMX GC detail notifications buffered until snapshot-time matching against `gc_events_`.
    mutable std::mutex gc_details_mutex_;
    std::vector<GcDetail> gc_details_;

    // Count of `GcDetail` records left unmatched at last snapshot write (e.g., concurrent GC phases).
    int64_t gc_details_unmatched_ = 0;

    // Matches buffered JMX `GcDetail` records onto `gc_events_` prior to snapshot serialization
    // and returns the number of unmatched detail records.
    int64_t MatchGcDetailsLocked();

    // ---- Exceptions ----
    //
    // Key packs `(class_id: 22 bits, method_idx: 22 bits, location: 20 bits)` into a single
    // `uint64_t` for fast integer hashing under high exception rates.
    mutable std::mutex exceptions_mutex_;
    std::unordered_map<uint64_t, ExceptionSite> exception_sites_;
    // Counts of throws dropped by per-second rate limiting or distinct-site capacity limits.
    std::atomic<int64_t> exceptions_dropped_{0};
    std::atomic<int64_t> exceptions_over_capacity_{0};
    std::atomic<int64_t> exceptions_seen_{0};
    // Coarse 1-second tumbling window for exception rate limiting.
    std::atomic<int64_t> exception_window_start_{0};
    std::atomic<int64_t> exception_window_count_{0};

    // Registered probe table indexed by `probe_id`.
    mutable std::mutex probes_mutex_;
    std::vector<ProbeInfo> probes_;

    // Per-probe throttled event counts reported by Java at shutdown.
    std::unordered_map<int32_t, int64_t> probe_throttled_;

    // Auxiliary probe metadata `((probe_id, key), value)` written to META as `probe.<id>.<key>`.
    std::vector<std::pair<std::pair<int32_t, std::string>, std::string>> probe_stats_;

    // Normalized template string pool index -> raw sample statement string pool index.
    std::unordered_map<int32_t, int32_t> template_samples_;
    // Caps stored template samples to bound META size if statement normalization misses.
    static constexpr size_t kMaxTemplateSamples = 500;

    // Control objects in open order plus O(1) ID-to-index lookup for `CloseControlObject`.
    mutable std::mutex control_mutex_;
    std::vector<ControlObject> control_objects_;
    std::unordered_map<int64_t, size_t> control_index_;
    std::atomic<int64_t> next_control_id_{1};
    // Hard cap on tracked control objects to bound memory under severe connection leaks.
    static constexpr size_t kMaxControlObjects = 200000;

    // Number of internal profiler frames skipped at top of stack when capturing probe stacks (-1 = unlearned).
    std::atomic<int> probe_skip_depth_{-1};
    // Learned `jmethodID` handles belonging to profiler probe entry frames (`onExit`, `record`, `nativeRecord`).
    static constexpr int kMaxOwnProbeFrames = 8;
    std::atomic<jmethodID> own_probe_frames_[kMaxOwnProbeFrames] = {};

    // ---- Instrumentation mode ----
    //
    // Populated only when `mode=instrument` on cold paths (class loading and snapshot drain).
    mutable std::mutex instrument_mutex_;
    std::vector<InstrumentCall> instrument_calls_;
    std::vector<std::pair<std::string, std::string>> instrument_stats_;
    // Global ref and static method handles for draining Java-side `InstrumentRuntime`.
    jclass instrument_runtime_class_ = nullptr;
    jmethodID instrument_drain_method_ = nullptr;
    jmethodID instrument_live_method_ = nullptr;

    // ---- Request Tracing ----
    //
    // Populated only when Java-side request tracing (`trace=true`) is active.
    mutable std::mutex trace_mutex_;
    std::vector<TraceSpan> trace_spans_;
    std::vector<std::pair<std::string, std::string>> trace_stats_;

    HeapSnapshotData heap_;

    // ---- Heap mark state ----
    //
    // Object marks themselves live in JVMTI tags; these fields track whether a mark is active,
    // how many objects were tagged, and when the mark occurred for snapshot META reporting.
    std::atomic<bool> heap_marked_{false};
    std::atomic<uint64_t> heap_marked_objects_{0};
    std::atomic<int64_t> heap_mark_nanos_{-1};
};

}  // namespace vlx

#endif  // VLX_PROFILER_H
