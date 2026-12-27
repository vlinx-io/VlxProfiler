#ifndef VLX_LIVE_CHANNEL_H
#define VLX_LIVE_CHANNEL_H

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "profiler.h"

namespace vlx {

// Live streaming and control channel from the native agent to the analysis server.
//
// Framing follows WireProtocol and LiveFrames in vlx-protocol: a 5-byte frame header (1-byte type +
// 4-byte big-endian length) followed by a varint-encoded payload. Any layout change here must be
// updated in lockstep with vlx-protocol.
//
// ## Core Invariants
//
// Because this channel runs inside the profiled JVM process, protecting the target application
// takes strict precedence over completeness of live stream delivery:
//
// 1. **Connection failures never affect the target process.** Connecting, serializing, and socket
//    writes happen exclusively on the dedicated channel thread. If the server is unreachable or
//    disconnects mid-run, local collection and exit snapshot writing continue normally.
//
// 2. **Drop rather than block.** Outbound queues are bounded and evict the oldest entries when full.
//    Socket writes enforce SO_SNDTIMEO so a stalled receiver drops batches rather than blocking
//    memory or application threads.
//
// 3. **Always report dropped counts.** Cumulative drop counts piggyback on every heartbeat frame
//    so the UI explicitly indicates whenever live data was shed under backpressure.
class LiveChannel {
public:
    explicit LiveChannel(Profiler* profiler) : profiler_(profiler) {}
    ~LiveChannel();

    // Spawns the background live-channel thread. Reconnects with exponential backoff if the server
    // is unavailable while local profiling continues unaffected.
    void Start(const std::string& host, int port, const std::string& token,
               const LiveHelloInfo& hello);
    void Stop();

    bool IsConnected() const { return connected_.load(std::memory_order_acquire); }

    // ---- Non-blocking event ingestion called by Profiler collectors ----
    //
    // Called while Profiler holds `events_mutex_`. These methods only acquire `out_mutex_` and never
    // call back into `events_mutex_`, preserving a strict `events_mutex_ -> out_mutex_` lock order.
    void OfferInstrumentCall(const InstrumentCall& call);
    void OfferTraceSpan(const TraceSpan& span, const std::string& name);
    void OfferCpuSample(const CpuSample& sample);
    void OfferAllocSample(const AllocSample& sample);
    void OfferGcEvent(const GcEvent& event);
    // Enqueues a GC detail record with resolved collector/cause strings (string pool indices are local to each side).
    void OfferGcDetail(const GcDetail& detail, const std::string& collector,
                       const std::string& cause);
    void OfferMonitorEvent(const MonitorEvent& event);
    void OfferThreadStateChange(const ThreadStateChange& change);
    // Enqueues a probe event with resolved payload and split strings rather than local StringTable indices.
    void OfferProbeEvent(const ProbeEvent& event, const std::string& payload,
                         const std::string& split);
    // Notifies the channel that a new probe was registered dynamically after handshake.
    void OfferProbeRegistered();
    // Enqueues a thread dump with its resolved label string.
    void OfferThreadDump(const ThreadDump& dump, const std::string& label);

    /**
     * Streams a newly captured heap snapshot to the analysis server.
     *
     * <p><b>Runs synchronously on the caller's thread</b> (trigger thread or live command thread,
     * never an application thread) rather than buffering in an outbound queue, avoiding duplicating
     * hundreds of megabytes of heap data in process memory. Aborts only the live transfer on socket
     * failure without affecting the local snapshot data.
     */
    void SendHeapSnapshot(const HeapSnapshotData& heap);
    void OfferTelemetry(int channel, int64_t timestamp, int64_t value);
    void OfferBookmark(int64_t timestamp, const std::string& name, int32_t color, int32_t flags);
    // Forwards an internal agent log line to the live session UI.
    void OfferLog(int level, const std::string& text);

    // Total events dropped due to full outbound queues, reported in heartbeat frames.
    int64_t Dropped() const { return dropped_.load(std::memory_order_relaxed); }

private:
    // Outbound queue capacities, sized to absorb several 200 ms flush cycles without growing unboundedly.
    static constexpr size_t kMaxQueued = 20000;
    static constexpr size_t kMaxQueuedTelemetry = 5000;
    static constexpr int kSendTimeoutMillis = 2000;
    static constexpr int kFlushIntervalMillis = 200;
    static constexpr int kHeartbeatIntervalMillis = 2000;

    struct TelemetryItem {
        int channel;
        int64_t timestamp;
        int64_t value;
    };
    struct BookmarkItem {
        int64_t timestamp;
        std::string name;
        int32_t color;
        int32_t flags;
    };
    struct LogItem {
        int level;
        int64_t timestamp;
        std::string text;
    };
    // Stores resolved probe text alongside the event so delayed flushes do not depend on StringTable timing.
    struct ProbeItem {
        ProbeEvent event;
        std::string payload;
        std::string split;
    };
    struct DumpItem {
        ThreadDump dump;
        std::string label;
    };
    struct TraceItem { TraceSpan span; std::string name; };
    struct GcDetailItem {
        GcDetail detail;
        std::string collector;
        std::string cause;
    };

    void Run();
    // Sleeps up to `millis` unless woken immediately by Stop(), preventing JVM exit from stalling
    // inside a 30-second reconnect backoff sleep.
    void SleepInterruptible(int millis);
    // Attempts one TCP connection + Hello/Welcome handshake; caller backs off on false.
    bool ConnectOnce();
    void Disconnect(const char* reason);
    bool SendHello();
    // Flushes dictionary deltas and queued events once; returns false on socket error to trigger reconnect.
    bool FlushOnce();
    bool SendDictionary();
    bool SendHeartbeat();
    // Polls and dispatches inbound server commands; returns immediately when no bytes are readable.
    bool PumpCommands();
    void HandleCommand(int64_t id, int32_t cmd, const std::string& arg);
    bool SendFrame(int type, const std::vector<uint8_t>& payload);
    bool SendAll(const uint8_t* data, size_t length);
    // Reads `length` bytes within `timeout_millis`; returns false on timeout or EOF.
    bool ReadExact(uint8_t* out, size_t length, int timeout_millis);

    // Appends `item` to `queue`, evicting the oldest entry and incrementing `dropped_` if at capacity. Requires `out_mutex_`.
    template <typename T>
    void PushBoundedLocked(std::vector<T>* queue, T item, size_t capacity);

    Profiler* profiler_;
    std::string host_;
    int port_ = 0;
    std::string token_;
    LiveHelloInfo hello_;

    std::thread thread_;
    std::atomic<bool> running_{false};
    // Dedicated mutex/condvar for interruptible backoff sleep, kept separate from out_mutex_.
    std::mutex wait_mutex_;
    std::condition_variable wait_cv_;
    std::atomic<bool> connected_{false};
    std::atomic<int64_t> dropped_{0};
    intptr_t socket_fd_ = -1;

    std::recursive_mutex send_mutex_;
    std::mutex out_mutex_;
    std::vector<InstrumentCall> out_instrument_;
    std::vector<TraceItem> out_traces_;
    std::vector<CpuSample> out_cpu_;
    std::vector<AllocSample> out_alloc_;
    std::vector<GcEvent> out_gc_;
    std::vector<MonitorEvent> out_monitor_;
    std::vector<ThreadStateChange> out_thread_states_;
    std::vector<ProbeItem> out_probes_;
    std::vector<DumpItem> out_dumps_;
    std::vector<GcDetailItem> out_gc_details_;
    std::vector<TelemetryItem> out_telemetry_;
    std::vector<BookmarkItem> out_bookmarks_;
    std::vector<LogItem> out_logs_;

    // Incremental watermarks into append-only dictionary tables.
    size_t sent_strings_ = 0;
    size_t sent_methods_ = 0;
    size_t sent_classes_ = 0;
    size_t sent_threads_ = 0;
    size_t sent_stack_nodes_ = 0;
    size_t sent_probes_ = 0;

    // Monotonic sequence ID distinguishing multiple heap transfers within a single live session.
    int64_t heap_transfer_seq_ = 0;
    int64_t last_heartbeat_millis_ = 0;
    int64_t last_aux_millis_ = 0;
    int64_t cpu_samples_total_ = 0;
    int64_t alloc_samples_total_ = 0;
};

}  // namespace vlx

#endif  // VLX_LIVE_CHANNEL_H
