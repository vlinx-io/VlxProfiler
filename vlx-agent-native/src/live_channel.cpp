#include "cpu_recording.h"
#include "live_channel.h"

#include <algorithm>
#include <chrono>
#include <cstring>

#include "collectors.h"
#include "sampler.h"
#include "log.h"

#if defined(VLX_WINDOWS)
#define NOMINMAX
#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <ws2tcpip.h>
using socket_t = SOCKET;
#define VLX_INVALID_SOCKET INVALID_SOCKET
#define VLX_CLOSE_SOCKET closesocket
#else
#include <arpa/inet.h>
#include <fcntl.h>
#include <netdb.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <sys/socket.h>
#include <unistd.h>
using socket_t = int;
#define VLX_INVALID_SOCKET (-1)
#define VLX_CLOSE_SOCKET ::close
#endif

namespace vlx {
namespace {

// Must stay strictly in sync with WireProtocol in vlx-protocol.
constexpr int kProtocolVersion = 1;
constexpr int kFrameHeaderSize = 5;

constexpr int kFrameHello = 1;
constexpr int kFrameHeartbeat = 2;
constexpr int kFrameCpuSamples = 3;
constexpr int kFrameAllocSamples = 4;
constexpr int kFrameTelemetry = 5;
constexpr int kFrameDictionary = 6;
constexpr int kFrameThreadStates = 7;
constexpr int kFrameMonitorEvents = 8;
constexpr int kFrameGcEvents = 9;
constexpr int kFrameProbeEvents = 10;
constexpr int kFrameCommandReply = 12;
constexpr int kFrameLog = 13;
constexpr int kFrameThreadDump = 14;
constexpr int kFrameGcDetails = 15;
constexpr int kFrameExceptionSites = 16;
constexpr int kFrameControlObjects = 17;
constexpr int kFrameInstrumentCalls = 18;
constexpr int kFrameTraceSpans = 19;
constexpr int kFrameMeta = 20;
constexpr int kFrameBookmarks = 21;

constexpr int kFrameHeapChunk = 11;

// Heap chunk sub-types matching HeapChunk in vlx-protocol.
constexpr int kHeapObjects = 1;
constexpr int kHeapRoots = 3;
constexpr int kHeapPrimitives = 4;
constexpr int kHeapEnd = 5;
constexpr int kHeapAbort = 6;
constexpr int kHeapBeginNamed = 7;
constexpr int kHeapRefsNamed = 8;

// Records per heap chunk, sized so each frame stays around tens of kilobytes - amortizing header
// and syscall overhead without allocating large buffers right after a heap traversal.
constexpr size_t kHeapObjectsPerChunk = 4000;
constexpr size_t kHeapRefsPerChunk = 8000;
constexpr size_t kHeapRootsPerChunk = 4000;
constexpr size_t kHeapPrimitivesPerChunk = 4000;
constexpr int kFrameWelcome = 64;
constexpr int kFrameCommand = 65;
constexpr int kFrameDetach = 66;

constexpr int kCmdStartCpuSampling = 1;
constexpr int kCmdStopCpuSampling = 2;
constexpr int kCmdStartAllocSampling = 3;
constexpr int kCmdStopAllocSampling = 4;
constexpr int kCmdStartMonitorRecording = 5;
constexpr int kCmdStopMonitorRecording = 6;
constexpr int kCmdTakeHeapSnapshot = 7;
constexpr int kCmdTakeThreadDump = 8;
constexpr int kCmdSaveSnapshot = 9;
constexpr int kCmdRunGc = 10;
constexpr int kCmdMarkHeap = 11;
constexpr int kCmdSetSamplingInterval = 12;
constexpr int kCmdStartProbe = 13;
constexpr int kCmdStopProbe = 14;
constexpr int kCmdAddBookmark = 15;
constexpr int kCmdMBeanList = 16;
constexpr int kCmdMBeanInfo = 17;
constexpr int kCmdMBeanRead = 18;
constexpr int kCmdMBeanWrite = 19;
constexpr int kCmdMBeanInvoke = 20;
constexpr int kCmdMBeanSubscribe = 21;
constexpr int kCmdMBeanUnsubscribe = 22;
constexpr int kCmdMBeanNotifications = 23;

// Dictionary frame sub-types matching LiveDictionary constants.
constexpr int kDictMethod = 1;
constexpr int kDictClass = 2;
constexpr int kDictThread = 3;
constexpr int kDictStackNode = 4;
constexpr int kDictProbe = 5;

// Enabled recording bitmask matching LiveFrames constants.
[[maybe_unused]] constexpr int kRecordCpu = 1;
[[maybe_unused]] constexpr int kRecordAlloc = 1 << 1;
[[maybe_unused]] constexpr int kRecordMonitors = 1 << 2;
[[maybe_unused]] constexpr int kRecordProbes = 1 << 3;
[[maybe_unused]] constexpr int kRecordTelemetry = 1 << 4;

int64_t NowMillis() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
               std::chrono::steady_clock::now().time_since_epoch())
        .count();
}

// ---- Payload encoding ----
//
// Uses the same unsigned/zigzag varint encoding as snapshot sections.

void PutVarint(std::vector<uint8_t>* out, uint64_t value) {
    while (value >= 0x80) {
        out->push_back(static_cast<uint8_t>((value & 0x7F) | 0x80));
        value >>= 7;
    }
    out->push_back(static_cast<uint8_t>(value));
}

// ZigZag-encodes signed integers so negative values do not expand to 10-byte two's-complement varints.
void PutSVarint(std::vector<uint8_t>* out, int64_t value) {
    uint64_t zigzag = (static_cast<uint64_t>(value) << 1) ^ static_cast<uint64_t>(value >> 63);
    PutVarint(out, zigzag);
}

void PutText(std::vector<uint8_t>* out, const std::string& value) {
    PutVarint(out, value.size());
    out->insert(out->end(), value.begin(), value.end());
}

// Encodes non-negative counts/timestamps as varints, clamping negative clock-jitter values to 0.
void PutCount(std::vector<uint8_t>* out, int64_t value) {
    PutVarint(out, static_cast<uint64_t>(value < 0 ? 0 : value));
}

class Cursor {
public:
    Cursor(const uint8_t* data, size_t length) : data_(data), length_(length) {}

    uint64_t Varint() {
        uint64_t result = 0;
        int shift = 0;
        while (pos_ < length_ && shift < 64) {
            uint8_t b = data_[pos_++];
            result |= static_cast<uint64_t>(b & 0x7F) << shift;
            if ((b & 0x80) == 0) return result;
            shift += 7;
        }
        overflow_ = true;
        return 0;
    }

    std::string Text() {
        uint64_t n = Varint();
        if (overflow_ || pos_ + n > length_) {
            overflow_ = true;
            return std::string();
        }
        std::string s(reinterpret_cast<const char*>(data_ + pos_), static_cast<size_t>(n));
        pos_ += static_cast<size_t>(n);
        return s;
    }

    bool overflow() const { return overflow_; }

private:
    const uint8_t* data_;
    size_t length_;
    size_t pos_ = 0;
    bool overflow_ = false;
};

}  // namespace

LiveChannel::~LiveChannel() { Stop(); }

void LiveChannel::Start(const std::string& host, int port, const std::string& token,
                        const LiveHelloInfo& hello) {
    if (host.empty()) return;
    host_ = host;
    port_ = port;
    token_ = token;
    hello_ = hello;
    running_.store(true, std::memory_order_release);
    thread_ = std::thread([this]() { Run(); });
}

void LiveChannel::Stop() {
    if (!running_.exchange(false, std::memory_order_acq_rel)) return;
    // Close the socket first to wake any blocking recv immediately instead of waiting for SO_RCVTIMEO.
    Disconnect("agent shutting down");
    // Wake any backoff sleep so target JVM shutdown never stalls up to 30s waiting for reconnect backoff.
    wait_cv_.notify_all();
    if (thread_.joinable()) thread_.join();
}

void LiveChannel::SleepInterruptible(int millis) {
    std::unique_lock<std::mutex> lock(wait_mutex_);
    wait_cv_.wait_for(lock, std::chrono::milliseconds(millis),
                      [this]() { return !running_.load(std::memory_order_acquire); });
}

void LiveChannel::Run() {
    // Attach the live-channel thread to the JVM as a daemon thread.
    //
    // Several live control commands invoke JVMTI (thread dumps, ForceGarbageCollection) or JNI
    // (MBean queries); calling JVMTI from an unattached native thread fails with
    // JVMTI_ERROR_WRONG_PHASE (115). If attaching fails, live telemetry streaming continues and
    // only JVM-dependent commands report errors.
    JNIEnv* jni = nullptr;
    bool attached = false;
    JavaVM* vm = profiler_->vm();
    if (vm != nullptr &&
        vm->AttachCurrentThreadAsDaemon(reinterpret_cast<void**>(&jni), nullptr) == JNI_OK) {
        attached = true;
    } else {
        VLX_WARN("%s", "Failed to attach live-channel thread to JVM; thread dump and GC commands "
                       "will be unavailable, while live data streaming continues normally");
    }

    // Exponential backoff on reconnect so an unstarted server does not flood application logs.
    int backoff_millis = 500;
    bool warned_not_connected = false;
    while (running_.load(std::memory_order_acquire)) {
        if (!ConnectOnce()) {
            if (!warned_not_connected) {
                // Log once per disconnected stretch to avoid spamming target process logs when the
                // analysis server is not running yet.
                warned_not_connected = true;
                VLX_INFO("Cannot connect to analysis server at %s:%d yet; retrying in background. "
                         "Local profiling and exit snapshot writing continue normally",
                         host_.c_str(), port_);
            }
            SleepInterruptible(backoff_millis);
            backoff_millis = std::min(backoff_millis * 2, 30000);
            continue;
        }
        warned_not_connected = false;
        backoff_millis = 500;
        VLX_INFO("Connected to analysis server at %s:%d", host_.c_str(), port_);

        while (running_.load(std::memory_order_acquire)) {
            if (!PumpCommands()) break;
            if (NowMillis() - last_aux_millis_ >= 2000) {
                profiler_->SnapshotLiveInstrumentation(jni);
                bool extension_sent = true;
                for (int lane = 1; lane <= 3; ++lane) {
                    auto payload = CpuRecordingSnapshot(jni, lane);
                    if (!payload.empty() && !SendFrame(21 + lane, payload)) { extension_sent = false; break; }
                }
                if (!extension_sent) break;
            }
            if (!FlushOnce()) break;
            if (!SendHeartbeat()) break;
            SleepInterruptible(kFlushIntervalMillis);
        }
        Disconnect("connection lost");
        if (running_.load(std::memory_order_acquire)) {
            VLX_INFO("Disconnected from analysis server; reconnecting in %d ms. Local profiling continues unaffected",
                     backoff_millis);
        }
    }

    if (attached && vm != nullptr) {
        vm->DetachCurrentThread();
    }
}

bool LiveChannel::ConnectOnce() {
    std::lock_guard<std::recursive_mutex> send_lock(send_mutex_);
#if defined(VLX_WINDOWS)
    // Initialize Winsock once (WSAStartup is reference-counted if called elsewhere).
    static bool winsock_ready = []() {
        WSADATA data;
        return ::WSAStartup(MAKEWORD(2, 2), &data) == 0;
    }();
    if (!winsock_ready) return false;
#endif

    struct addrinfo hints;
    std::memset(&hints, 0, sizeof(hints));
    // Use IPv4 only; dual-stack resolution often returns an unreachable IPv6 loopback/address first.
    hints.ai_family = AF_INET;
    hints.ai_socktype = SOCK_STREAM;

    struct addrinfo* result = nullptr;
    std::string port_text = std::to_string(port_);
    if (::getaddrinfo(host_.c_str(), port_text.c_str(), &hints, &result) != 0 ||
        result == nullptr) {
        return false;
    }

    socket_t fd = ::socket(result->ai_family, result->ai_socktype, result->ai_protocol);
    if (fd == VLX_INVALID_SOCKET) {
        ::freeaddrinfo(result);
        return false;
    }
    bool ok = ::connect(fd, result->ai_addr, static_cast<int>(result->ai_addrlen)) == 0;
    ::freeaddrinfo(result);
    if (!ok) {
        VLX_CLOSE_SOCKET(fd);
        return false;
    }

    // Disable Nagle's algorithm to prioritize low latency on live frames.
    int one = 1;
    ::setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<const char*>(&one), sizeof(one));
    // Bound send blocking time so a stalled server cannot hang the channel thread indefinitely.
#if defined(VLX_WINDOWS)
    DWORD timeout = kSendTimeoutMillis;
    ::setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, reinterpret_cast<const char*>(&timeout),
                 sizeof(timeout));
#else
    struct timeval timeout;
    timeout.tv_sec = kSendTimeoutMillis / 1000;
    timeout.tv_usec = (kSendTimeoutMillis % 1000) * 1000;
    ::setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout));
#endif

    socket_fd_ = static_cast<intptr_t>(fd);
    if (!SendHello()) {
        Disconnect("handshake failed");
        return false;
    }
    connected_.store(true, std::memory_order_release);
    // Reset dictionary watermarks on reconnect because the server opens a fresh session state.
    std::lock_guard<std::mutex> lock(out_mutex_);
    sent_strings_ = 0;
    sent_methods_ = 0;
    sent_classes_ = 0;
    sent_threads_ = 0;
    sent_stack_nodes_ = 0;
    return true;
}

void LiveChannel::Disconnect(const char* reason) {
    std::lock_guard<std::recursive_mutex> send_lock(send_mutex_);
    (void)reason;
    connected_.store(false, std::memory_order_release);
    socket_t fd = static_cast<socket_t>(socket_fd_);
    socket_fd_ = -1;
    if (fd != VLX_INVALID_SOCKET) {
        VLX_CLOSE_SOCKET(fd);
    }
}

bool LiveChannel::SendHello() {
    std::vector<uint8_t> payload;
    PutVarint(&payload, kProtocolVersion);
    PutText(&payload, hello_.agent_version);
    PutText(&payload, token_);
    PutCount(&payload, hello_.pid);
    PutText(&payload, hello_.process_name);
    PutText(&payload, hello_.jvm_version);
    PutText(&payload, hello_.jvm_vendor);
    PutText(&payload, hello_.os_name);
    PutText(&payload, hello_.os_arch);
    PutCount(&payload, hello_.cpu_count);
    PutCount(&payload, hello_.start_millis);
    PutCount(&payload, hello_.enabled_recordings);
    if (!SendFrame(kFrameHello, payload)) return false;

    // Read the server's Welcome reply and log the rejection reason if the token or protocol version was rejected.
    uint8_t header[kFrameHeaderSize];
    if (!ReadExact(header, sizeof(header), 5000)) return false;
    int type = header[0];
    uint32_t length = (static_cast<uint32_t>(header[1]) << 24) |
                      (static_cast<uint32_t>(header[2]) << 16) |
                      (static_cast<uint32_t>(header[3]) << 8) | header[4];
    if (type != kFrameWelcome || length > (1u << 20)) return false;
    std::vector<uint8_t> body(length);
    if (length > 0 && !ReadExact(body.data(), length, 5000)) return false;

    Cursor cursor(body.data(), body.size());
    bool accepted = cursor.Varint() != 0;
    std::string text = cursor.Text();
    if (!accepted) {
        VLX_WARN("Analysis server rejected live connection: %s", text.c_str());
        return false;
    }
    VLX_INFO("Live session accepted by analysis server (session %s)", text.c_str());
    return true;
}

bool LiveChannel::SendFrame(int type, const std::vector<uint8_t>& payload) {
    std::lock_guard<std::recursive_mutex> lock(send_mutex_);
    if (socket_fd_ < 0) return false;
    uint8_t header[kFrameHeaderSize];
    header[0] = static_cast<uint8_t>(type);
    uint32_t length = static_cast<uint32_t>(payload.size());
    header[1] = static_cast<uint8_t>(length >> 24);
    header[2] = static_cast<uint8_t>(length >> 16);
    header[3] = static_cast<uint8_t>(length >> 8);
    header[4] = static_cast<uint8_t>(length);
    if (!SendAll(header, sizeof(header))) return false;
    return payload.empty() || SendAll(payload.data(), payload.size());
}

bool LiveChannel::SendAll(const uint8_t* data, size_t length) {
    size_t sent = 0;
    while (sent < length) {
        if (socket_fd_ < 0) return false;
#if defined(VLX_WINDOWS)
        int n = ::send(static_cast<socket_t>(socket_fd_),
                       reinterpret_cast<const char*>(data + sent),
                       static_cast<int>(length - sent), 0);
#else
        // Pass MSG_NOSIGNAL where available so writing to a closed peer does not terminate the target JVM with SIGPIPE.
        ssize_t n = ::send(static_cast<socket_t>(socket_fd_), data + sent, length - sent,
#if defined(MSG_NOSIGNAL)
                           MSG_NOSIGNAL
#else
                           0
#endif
        );
#endif
        if (n <= 0) return false;
        sent += static_cast<size_t>(n);
    }
    return true;
}

bool LiveChannel::ReadExact(uint8_t* out, size_t length, int timeout_millis) {
    size_t read = 0;
    while (read < length) {
        if (socket_fd_ < 0) return false;
#if defined(VLX_WINDOWS)
        DWORD timeout = static_cast<DWORD>(timeout_millis);
        ::setsockopt(static_cast<socket_t>(socket_fd_), SOL_SOCKET, SO_RCVTIMEO,
                     reinterpret_cast<const char*>(&timeout), sizeof(timeout));
        int n = ::recv(static_cast<socket_t>(socket_fd_), reinterpret_cast<char*>(out + read),
                       static_cast<int>(length - read), 0);
#else
        struct timeval timeout;
        timeout.tv_sec = timeout_millis / 1000;
        timeout.tv_usec = (timeout_millis % 1000) * 1000;
        ::setsockopt(static_cast<socket_t>(socket_fd_), SOL_SOCKET, SO_RCVTIMEO, &timeout,
                     sizeof(timeout));
        ssize_t n = ::recv(static_cast<socket_t>(socket_fd_), out + read, length - read, 0);
#endif
        if (n <= 0) return false;
        read += static_cast<size_t>(n);
    }
    return true;
}

bool LiveChannel::PumpCommands() {
    if (socket_fd_ < 0) return false;
    // Poll non-blockingly first so command checks never stall outbound frame flushing.
    for (int guard = 0; guard < 32; guard++) {
#if defined(VLX_WINDOWS)
        WSAPOLLFD pfd;
        pfd.fd = static_cast<socket_t>(socket_fd_);
        pfd.events = POLLRDNORM;
        pfd.revents = 0;
        int ready = ::WSAPoll(&pfd, 1, 0);
#else
        struct pollfd pfd;
        pfd.fd = socket_fd_;
        pfd.events = POLLIN;
        pfd.revents = 0;
        int ready = ::poll(&pfd, 1, 0);
#endif
        if (ready < 0) return false;
        if (ready == 0) return true;      // No pending commands this cycle

        uint8_t header[kFrameHeaderSize];
        if (!ReadExact(header, sizeof(header), 2000)) return false;
        int type = header[0];
        uint32_t length = (static_cast<uint32_t>(header[1]) << 24) |
                          (static_cast<uint32_t>(header[2]) << 16) |
                          (static_cast<uint32_t>(header[3]) << 8) | header[4];
        if (length > (1u << 20)) return false;     // Reject oversized inbound frames
        std::vector<uint8_t> body(length);
        if (length > 0 && !ReadExact(body.data(), length, 2000)) return false;

        if (type == kFrameDetach) {
            VLX_INFO("Analysis server requested live channel detach");
            return false;
        }
        if (type != kFrameCommand) continue;    // Ignore unrecognized inbound frame types

        Cursor cursor(body.data(), body.size());
        int64_t id = static_cast<int64_t>(cursor.Varint());
        int32_t cmd = static_cast<int32_t>(cursor.Varint());
        std::string arg = cursor.Text();
        if (cursor.overflow()) continue;
        HandleCommand(id, cmd, arg);
    }
    return true;
}

void LiveChannel::HandleCommand(int64_t id, int32_t cmd, const std::string& arg) {
    bool ok = true;
    std::string text;
    std::string error;

    if (cmd >= 24 && cmd <= 35) {
        JNIEnv* jni = nullptr;
        profiler_->vm()->GetEnv(reinterpret_cast<void**>(&jni), JNI_VERSION_1_6);
        ok = CpuRecordingControl(jni, cmd, arg, &text);
    } else switch (cmd) {
        case kCmdStartCpuSampling:
            profiler_->SetRecording(RecordingTarget::kCpu, true);
            text = "CPU sampling started";
            break;
        case kCmdStopCpuSampling:
            profiler_->SetRecording(RecordingTarget::kCpu, false);
            text = "CPU sampling stopped";
            break;
        case kCmdStartAllocSampling:
            profiler_->SetRecording(RecordingTarget::kAlloc, true);
            text = "Allocation sampling started";
            break;
        case kCmdStopAllocSampling:
            profiler_->SetRecording(RecordingTarget::kAlloc, false);
            text = "Allocation sampling stopped";
            break;
        case kCmdStartMonitorRecording:
            profiler_->SetRecording(RecordingTarget::kMonitors, true);
            text = "Monitor contention recording started";
            break;
        case kCmdStopMonitorRecording:
            profiler_->SetRecording(RecordingTarget::kMonitors, false);
            text = "Monitor contention recording stopped";
            break;
        case kCmdStartProbe:
            profiler_->SetRecording(RecordingTarget::kProbes, true);
            text = "Probe recording started";
            break;
        case kCmdStopProbe:
            profiler_->SetRecording(RecordingTarget::kProbes, false);
            text = "Probe recording stopped";
            break;
        case kCmdTakeHeapSnapshot:
            ok = profiler_->TakeHeapSnapshotGuarded("live control command", &error);
            text = ok ? "Heap snapshot captured; it will be included when saving a snapshot" : error;
            break;
        case kCmdMarkHeap:
            ok = profiler_->MarkHeapGuarded("live control command", &error);
            text = ok ? "Heap marked; subsequent heap snapshots will identify newly allocated objects" : error;
            break;
        case kCmdSaveSnapshot: {
            std::string path = arg.empty() ? profiler_->options().snapshot_path : arg;
            if (path.empty()) {
                ok = false;
                text = "No output path specified and agent was not started with output=";
            } else {
                ok = profiler_->SaveSnapshotGuarded(path, "live control command", &error);
                text = ok ? ("Snapshot saved to " + path) : error;
            }
            break;
        }
        case kCmdAddBookmark:
            profiler_->AddBookmark(arg.empty() ? "Bookmark" : arg, 0x59a5e0);
            text = "Bookmark recorded";
            break;
        case kCmdSetSamplingInterval:
            // Sampling interval is fixed when the sampler starts; report clearly rather than pretending it changed.
            ok = false;
            text = "Sampling interval can only be set via interval= at startup/attach and cannot be changed at runtime";
            break;
        case kCmdTakeThreadDump: {
            // Generate a timestamped filename on the target host if none was supplied; the dump is also streamed to the live session.
            std::string path = arg.empty()
                                   ? ("vlx-threaddump-" + std::to_string(NowMillis()) + ".txt")
                                   : arg;
            ok = profiler_->TakeThreadDumpNow(path, "live control command", &error);
            text = ok ? ("Thread dump written to " + path
                         + " on the target host and added to Thread Dumps in this session")
                      : error;
            break;
        }
        case kCmdMBeanList:
        case kCmdMBeanInfo:
        case kCmdMBeanRead:
        case kCmdMBeanWrite:
        case kCmdMBeanInvoke:
        case kCmdMBeanSubscribe:
        case kCmdMBeanUnsubscribe:
        case kCmdMBeanNotifications: {
            // Request and reply payloads are JSON; always set ok = true at the frame envelope level
            // because operation success/failure is encoded inside the JSON `ok` field.
            text = HandleMBeanRequest(profiler_, arg);
            ok = true;
            break;
        }
        case kCmdRunGc:
            ok = profiler_->RunGcNow(&error);
            text = ok ? "Requested full GC on target JVM" : error;
            break;
        default:
            ok = false;
            text = "Unrecognized command ID " + std::to_string(cmd);
            break;
    }

    std::vector<uint8_t> payload;
    PutCount(&payload, id);
    PutVarint(&payload, ok ? 1 : 0);
    PutText(&payload, text);
    SendFrame(kFrameCommandReply, payload);
}

template <typename T>
void LiveChannel::PushBoundedLocked(std::vector<T>* queue, T item, size_t capacity) {
    if (queue->size() >= capacity) {
        // Evict the oldest item on overflow so live views always reflect the most recent activity.
        queue->erase(queue->begin());
        dropped_.fetch_add(1, std::memory_order_relaxed);
    }
    queue->push_back(std::move(item));
}

void LiveChannel::OfferCpuSample(const CpuSample& sample) {
    if (!connected_.load(std::memory_order_acquire)) return;
    std::lock_guard<std::mutex> lock(out_mutex_);
    PushBoundedLocked(&out_cpu_, sample, kMaxQueued);
}

void LiveChannel::OfferAllocSample(const AllocSample& sample) {
    if (!connected_.load(std::memory_order_acquire)) return;
    std::lock_guard<std::mutex> lock(out_mutex_);
    PushBoundedLocked(&out_alloc_, sample, kMaxQueued);
}

void LiveChannel::OfferGcEvent(const GcEvent& event) {
    if (!connected_.load(std::memory_order_acquire)) return;
    std::lock_guard<std::mutex> lock(out_mutex_);
    PushBoundedLocked(&out_gc_, event, kMaxQueued);
}

void LiveChannel::OfferMonitorEvent(const MonitorEvent& event) {
    if (!connected_.load(std::memory_order_acquire)) return;
    std::lock_guard<std::mutex> lock(out_mutex_);
    PushBoundedLocked(&out_monitor_, event, kMaxQueued);
}

void LiveChannel::OfferThreadStateChange(const ThreadStateChange& change) {
    if (!connected_.load(std::memory_order_acquire)) return;
    std::lock_guard<std::mutex> lock(out_mutex_);
    PushBoundedLocked(&out_thread_states_, change, kMaxQueued);
}

void LiveChannel::OfferProbeEvent(const ProbeEvent& event, const std::string& payload,
                                  const std::string& split) {
    if (!connected_.load(std::memory_order_acquire)) return;
    std::lock_guard<std::mutex> lock(out_mutex_);
    PushBoundedLocked(&out_probes_, ProbeItem{event, payload, split}, kMaxQueued);
}

void LiveChannel::OfferThreadDump(const ThreadDump& dump, const std::string& label) {
    if (!connected_.load(std::memory_order_acquire)) return;
    std::lock_guard<std::mutex> lock(out_mutex_);
    // Keep at most 50 queued thread dumps since each dump spans hundreds of threads.
    PushBoundedLocked(&out_dumps_, DumpItem{dump, label}, 50);
}

void LiveChannel::OfferProbeRegistered() {
    // Reset the probe dictionary watermark so newly registered probes are sent on the next flush.
    std::lock_guard<std::mutex> lock(out_mutex_);
    sent_probes_ = 0;
}

void LiveChannel::OfferGcDetail(const GcDetail& detail, const std::string& collector,
                                const std::string& cause) {
    if (!connected_.load(std::memory_order_acquire)) return;
    std::lock_guard<std::mutex> lock(out_mutex_);
    PushBoundedLocked(&out_gc_details_, GcDetailItem{detail, collector, cause}, kMaxQueued);
}

void LiveChannel::OfferTelemetry(int channel, int64_t timestamp, int64_t value) {
    if (!connected_.load(std::memory_order_acquire)) return;
    std::lock_guard<std::mutex> lock(out_mutex_);
    PushBoundedLocked(&out_telemetry_, TelemetryItem{channel, timestamp, value},
                      kMaxQueuedTelemetry);
}

void LiveChannel::OfferBookmark(int64_t timestamp, const std::string& name, int32_t color,
                                int32_t flags) {
    if (!connected_.load(std::memory_order_acquire)) return;
    std::lock_guard<std::mutex> lock(out_mutex_);
    PushBoundedLocked(&out_bookmarks_, BookmarkItem{timestamp, name, color, flags}, 1000);
}

void LiveChannel::OfferLog(int level, const std::string& text) {
    if (!connected_.load(std::memory_order_acquire)) return;
    std::lock_guard<std::mutex> lock(out_mutex_);
    PushBoundedLocked(&out_logs_, LogItem{level, NowMillis(), text}, 500);
}

bool LiveChannel::SendDictionary() {
    std::lock_guard<std::recursive_mutex> send_lock(send_mutex_);
    // Flush dictionary deltas before events so every index referenced by an event is already known to the server.
    std::vector<MethodInfo> methods;
    size_t method_from;
    std::vector<StackTree::Node> nodes;
    size_t node_from;
    std::vector<ClassInfo> classes;
    size_t class_from;
    {
        std::lock_guard<std::mutex> lock(out_mutex_);
        method_from = sent_methods_;
        node_from = sent_stack_nodes_;
        class_from = sent_classes_;
    }
    profiler_->methods().CopyFrom(method_from, &methods);
    profiler_->stacks().CopyFrom(node_from, &nodes);
    profiler_->classes().CopyFrom(class_from, &classes);

    StringTable& strings = profiler_->strings();

    if (!methods.empty()) {
        std::vector<uint8_t> payload;
        PutVarint(&payload, kDictMethod);
        PutVarint(&payload, method_from);
        PutVarint(&payload, methods.size());
        for (const MethodInfo& m : methods) {
            PutText(&payload, strings.Get(m.class_name_idx));
            PutText(&payload, strings.Get(m.method_name_idx));
            PutText(&payload, strings.Get(m.signature_idx));
            PutText(&payload, strings.Get(m.source_file_idx));
            PutCount(&payload, 0);      // Line numbers live on StackTree nodes, not MethodTable entries
        }
        if (!SendFrame(kFrameDictionary, payload)) return false;
        std::lock_guard<std::mutex> lock(out_mutex_);
        sent_methods_ = method_from + methods.size();
    }

    if (!classes.empty()) {
        std::vector<uint8_t> payload;
        PutVarint(&payload, kDictClass);
        PutVarint(&payload, class_from);
        PutVarint(&payload, classes.size());
        for (const ClassInfo& c : classes) {
            PutText(&payload, strings.Get(c.name_idx));
            PutText(&payload, strings.Get(c.loader_idx));
            PutCount(&payload, c.instance_size);
            PutCount(&payload, c.super_class_id + 1);   // +1 encoding: 0 denotes no superclass
            PutCount(&payload, c.flags);
        }
        if (!SendFrame(kFrameDictionary, payload)) return false;
        std::lock_guard<std::mutex> lock(out_mutex_);
        sent_classes_ = class_from + classes.size();
    }

    // ThreadRegistry returns a full snapshot; slice entries after sent_threads_.
    std::vector<vlx::ThreadInfo> all_threads = profiler_->threads().Snapshot();
    size_t thread_from;
    {
        std::lock_guard<std::mutex> lock(out_mutex_);
        thread_from = sent_threads_;
    }
    if (all_threads.size() > thread_from) {
        std::vector<uint8_t> payload;
        PutVarint(&payload, kDictThread);
        PutVarint(&payload, thread_from);
        PutVarint(&payload, all_threads.size() - thread_from);
        for (size_t i = thread_from; i < all_threads.size(); i++) {
            const vlx::ThreadInfo& t = all_threads[i];
            PutText(&payload, strings.Get(t.name_idx));
            PutText(&payload, strings.Get(t.group_idx));
            // Write os_thread_id + 1 so -1 (unknown OS tid for virtual or pre-existing threads)
            // encodes as 0 rather than clamping to a plausible tid 0.
            PutCount(&payload, t.os_thread_id + 1);
            PutCount(&payload, t.start_time_nanos);
            PutCount(&payload, t.flags);
        }
        if (!SendFrame(kFrameDictionary, payload)) return false;
        std::lock_guard<std::mutex> lock(out_mutex_);
        sent_threads_ = all_threads.size();
    }

    // Probe table holds only a few dozen entries registered lazily by the Java agent; send any entries past sent_probes_.
    std::vector<ProbeInfo> all_probes = profiler_->ProbeSnapshot();
    size_t probe_from;
    {
        std::lock_guard<std::mutex> lock(out_mutex_);
        probe_from = sent_probes_;
    }
    if (all_probes.size() > probe_from) {
        std::vector<uint8_t> payload;
        PutVarint(&payload, kDictProbe);
        PutVarint(&payload, probe_from);
        PutVarint(&payload, all_probes.size() - probe_from);
        for (size_t i = probe_from; i < all_probes.size(); i++) {
            PutText(&payload, all_probes[i].name);
            PutText(&payload, all_probes[i].display_name);
            PutVarint(&payload, all_probes[i].is_split ? 1 : 0);
        }
        if (!SendFrame(kFrameDictionary, payload)) return false;
        std::lock_guard<std::mutex> lock(out_mutex_);
        sent_probes_ = all_probes.size();
    }

    if (!nodes.empty()) {
        std::vector<uint8_t> payload;
        PutVarint(&payload, kDictStackNode);
        PutVarint(&payload, node_from);
        PutVarint(&payload, nodes.size());
        for (const StackTree::Node& n : nodes) {
            PutCount(&payload, n.parent + 1);   // +1 encoding: 0 denotes root frame
            PutCount(&payload, n.method_idx);
            // Encode line_number + 1 so -1 (unknown line, e.g. method-entry instrumentation) encodes as 0 rather than line 0.
            PutCount(&payload, n.line_number + 1);
            PutCount(&payload, n.bci);
        }
        if (!SendFrame(kFrameDictionary, payload)) return false;
        std::lock_guard<std::mutex> lock(out_mutex_);
        sent_stack_nodes_ = node_from + nodes.size();
    }
    return true;
}

void LiveChannel::OfferInstrumentCall(const InstrumentCall& call) {
    std::lock_guard<std::mutex> lock(out_mutex_);
    PushBoundedLocked(&out_instrument_, call, kMaxQueued);
}

void LiveChannel::OfferTraceSpan(const TraceSpan& span, const std::string& name) {
    std::lock_guard<std::mutex> lock(out_mutex_);
    PushBoundedLocked(&out_traces_, TraceItem{span, name}, kMaxQueued);
}

bool LiveChannel::FlushOnce() {
    std::lock_guard<std::recursive_mutex> send_lock(send_mutex_);
    std::vector<ExceptionSite> exceptions;
    std::vector<ControlObject> controls;
    std::vector<std::pair<std::string, std::string>> meta;
    if (NowMillis() - last_aux_millis_ >= 2000) {
        last_aux_millis_ = NowMillis();
        {
            std::lock_guard<std::mutex> lock(profiler_->exceptions_mutex_);
            for (const auto& entry : profiler_->exception_sites_) exceptions.push_back(entry.second);
        }
        {
            std::lock_guard<std::mutex> lock(profiler_->control_mutex_);
            controls = profiler_->control_objects_;
        }
        {
            std::lock_guard<std::mutex> lock(profiler_->instrument_mutex_);
            if (profiler_->options_.instrument_mode) meta.emplace_back("instrument.mode", "true");
            for (const auto& entry : profiler_->instrument_stats_)
                meta.emplace_back("instrument." + entry.first, entry.second);
        }
        {
            std::lock_guard<std::mutex> lock(profiler_->trace_mutex_);
            if (!profiler_->trace_spans_.empty()) meta.emplace_back("trace.enabled", "true");
            for (const auto& entry : profiler_->trace_stats_)
                meta.emplace_back("trace." + entry.first, entry.second);
        }
        {
            std::lock_guard<std::mutex> lock(profiler_->probes_mutex_);
            for (const auto& entry : profiler_->probe_stats_)
                meta.emplace_back("probe." + std::to_string(entry.first.first) + "." + entry.first.second, entry.second);
        }
        meta.emplace_back("exceptions.enabled", profiler_->options_.record_exceptions ? "true" : "false");
        SamplingStats stats;
        if (GetSamplingStats(&stats)) AppendSamplingQuality(stats, &meta);
        meta.emplace_back("exceptions.maxPerSecond", std::to_string(profiler_->options_.max_exceptions_per_second));
        meta.emplace_back("exceptions.seen", std::to_string(profiler_->exceptions_seen_.load()));
        meta.emplace_back("exceptions.dropped", std::to_string(profiler_->exceptions_dropped_.load()));
        meta.emplace_back("exceptions.overCapacity", std::to_string(profiler_->exceptions_over_capacity_.load()));
        meta.emplace_back("sampling.intervalNanos", std::to_string(profiler_->options_.sample_interval_nanos));
    }
    std::vector<InstrumentCall> instrument;
    std::vector<TraceItem> traces;

    std::vector<CpuSample> cpu;
    std::vector<AllocSample> alloc;
    std::vector<GcEvent> gc;
    std::vector<TelemetryItem> telemetry;
    std::vector<BookmarkItem> bookmarks;
    std::vector<LogItem> logs;
    std::vector<MonitorEvent> monitors;
    std::vector<ThreadStateChange> states;
    std::vector<ProbeItem> probes;
    std::vector<DumpItem> dumps;
    std::vector<GcDetailItem> gc_details;
    {
        std::lock_guard<std::mutex> lock(out_mutex_);
        instrument.swap(out_instrument_);
        traces.swap(out_traces_);
        cpu.swap(out_cpu_);
        alloc.swap(out_alloc_);
        gc.swap(out_gc_);
        telemetry.swap(out_telemetry_);
        bookmarks.swap(out_bookmarks_);
        logs.swap(out_logs_);
        monitors.swap(out_monitor_);
        states.swap(out_thread_states_);
        probes.swap(out_probes_);
        dumps.swap(out_dumps_);
        gc_details.swap(out_gc_details_);
    }

    struct PendingEvents {
        std::atomic<int64_t>& dropped;
        int64_t count;
        ~PendingEvents() { if (count > 0) dropped.fetch_add(count, std::memory_order_relaxed); }
    } pending{dropped_, static_cast<int64_t>(cpu.size() + alloc.size() + gc.size()
              + telemetry.size() + bookmarks.size() + logs.size() + monitors.size()
              + states.size() + probes.size() + dumps.size() + gc_details.size()
              + traces.size() + instrument.size())};
    if (!SendDictionary()) return false;

    // Send aggregated updates in batches of up to 1024 records per frame to bound per-frame memory.
    auto batches = [&](int type, const auto& items, const auto& encode) {
        for (size_t at = 0; at < items.size(); at += 1024) {
            std::vector<uint8_t> payload;
            size_t n = std::min<size_t>(1024, items.size() - at);
            PutVarint(&payload, n);
            for (size_t i = at; i < at + n; ++i) encode(&payload, items[i]);
            if (!SendFrame(type, payload)) return false;
            if (type == kFrameTraceSpans || type == kFrameInstrumentCalls || type == kFrameBookmarks)
                pending.count -= n;
        }
        return true;
    };
    if (!batches(kFrameExceptionSites, exceptions, [](auto* p, const ExceptionSite& e) {
        PutCount(p, e.class_id); PutCount(p, e.method_idx); PutCount(p, e.location + 1LL);
        PutCount(p, e.stack_id + 1); PutCount(p, e.count); PutCount(p, e.first_nanos);
        PutCount(p, e.last_nanos); PutCount(p, e.uncaught_count);
    })) return false;
    if (!batches(kFrameControlObjects, controls, [&](auto* p, const ControlObject& e) {
        PutCount(p, e.id); PutCount(p, e.probe_id); PutCount(p, e.open_nanos);
        PutCount(p, e.close_nanos); PutCount(p, e.open_stack_id + 1); PutCount(p, e.thread_id + 1);
        PutText(p, profiler_->strings().Get(e.name_idx));
    })) return false;
    if (!batches(kFrameInstrumentCalls, instrument, [](auto* p, const InstrumentCall& e) {
        PutCount(p, e.stack_id + 1); PutCount(p, e.thread_id + 1);
        PutCount(p, e.invocations); PutCount(p, e.total_nanos);
    })) return false;
    if (!batches(kFrameTraceSpans, traces, [](auto* p, const TraceItem& e) {
        const TraceSpan& s = e.span;
        PutCount(p, s.timestamp); PutVarint(p, static_cast<uint64_t>(s.trace_hi));
        PutVarint(p, static_cast<uint64_t>(s.trace_lo)); PutVarint(p, static_cast<uint64_t>(s.span_id));
        PutVarint(p, static_cast<uint64_t>(s.parent_span_id)); PutCount(p, s.duration_nanos);
        PutCount(p, s.wait_nanos); PutCount(p, s.thread_id + 1); PutCount(p, s.kind);
        PutCount(p, s.flags); PutText(p, e.name);
    })) return false;
    if (!batches(kFrameMeta, meta, [](auto* p, const auto& e) {
        PutText(p, e.first); PutText(p, e.second);
    })) return false;
    if (!batches(kFrameBookmarks, bookmarks, [](auto* p, const BookmarkItem& e) {
        PutCount(p, e.timestamp); PutCount(p, e.color); PutCount(p, e.flags); PutText(p, e.name);
    })) return false;

    if (!cpu.empty()) {
        std::vector<uint8_t> payload;
        PutVarint(&payload, cpu.size());
        int64_t last = 0;
        for (const CpuSample& s : cpu) {
            PutCount(&payload, s.timestamp - last);
            if (s.timestamp > last) last = s.timestamp;
            PutCount(&payload, s.thread_id);
            PutCount(&payload, s.stack_id + 1);   // +1 encoding: 0 denotes missing stack
            PutCount(&payload, s.thread_state);
            PutCount(&payload, s.weight);
        }
        if (!SendFrame(kFrameCpuSamples, payload)) return false;
        pending.count -= cpu.size();
        cpu_samples_total_ += static_cast<int64_t>(cpu.size());
    }

    if (!alloc.empty()) {
        std::vector<uint8_t> payload;
        PutVarint(&payload, alloc.size());
        int64_t last = 0;
        for (const AllocSample& s : alloc) {
            PutCount(&payload, s.timestamp - last);
            if (s.timestamp > last) last = s.timestamp;
            PutCount(&payload, s.thread_id);
            PutCount(&payload, s.stack_id + 1);
            PutCount(&payload, s.class_id);
            PutCount(&payload, s.size);
            PutCount(&payload, s.scale);
            PutCount(&payload, s.flags);
        }
        if (!SendFrame(kFrameAllocSamples, payload)) return false;
        pending.count -= alloc.size();
        alloc_samples_total_ += static_cast<int64_t>(alloc.size());
    }

    if (!gc.empty()) {
        std::vector<uint8_t> payload;
        PutVarint(&payload, gc.size());
        int64_t last = 0;
        for (const GcEvent& e : gc) {
            PutCount(&payload, e.timestamp - last);
            if (e.timestamp > last) last = e.timestamp;
            PutCount(&payload, e.duration_nanos);
            // Collector name and cause arrive asynchronously from Java GC notifications; empty string renders as unknown on the server.
            PutText(&payload, profiler_->strings().Get(e.collector_name_idx));
            PutText(&payload, profiler_->strings().Get(e.cause_idx));
            PutCount(&payload, e.heap_used_before);
            PutCount(&payload, e.heap_used_after);
            PutCount(&payload, e.flags);
        }
        if (!SendFrame(kFrameGcEvents, payload)) return false;
        pending.count -= gc.size();
    }

    if (!telemetry.empty()) {
        std::vector<uint8_t> payload;
        PutVarint(&payload, telemetry.size());
        for (const TelemetryItem& t : telemetry) {
            PutCount(&payload, t.channel);
            PutCount(&payload, t.timestamp);
            PutSVarint(&payload, t.value);
        }
        if (!SendFrame(kFrameTelemetry, payload)) return false;
        pending.count -= telemetry.size();
    }

    if (!monitors.empty()) {
        std::vector<uint8_t> payload;
        PutVarint(&payload, monitors.size());
        int64_t last = 0;
        for (const MonitorEvent& e : monitors) {
            PutCount(&payload, e.timestamp - last);
            if (e.timestamp > last) last = e.timestamp;
            PutCount(&payload, e.event_type);
            PutCount(&payload, e.thread_id);
            PutCount(&payload, e.owner_thread_id + 1);   // +1 encoding: 0 denotes unknown owner
            PutCount(&payload, e.monitor_class_id);
            PutCount(&payload, e.monitor_object_id);
            PutCount(&payload, e.duration_nanos);
            PutCount(&payload, e.stack_id + 1);          // +1 encoding: 0 denotes missing stack
        }
        if (!SendFrame(kFrameMonitorEvents, payload)) return false;
        pending.count -= monitors.size();
    }

    if (!states.empty()) {
        std::vector<uint8_t> payload;
        PutVarint(&payload, states.size());
        int64_t last = 0;
        for (const ThreadStateChange& c : states) {
            PutCount(&payload, c.timestamp - last);
            if (c.timestamp > last) last = c.timestamp;
            PutCount(&payload, c.thread_id);
            PutCount(&payload, c.new_state);
        }
        if (!SendFrame(kFrameThreadStates, payload)) return false;
        pending.count -= states.size();
    }

    if (!probes.empty()) {
        std::vector<uint8_t> payload;
        PutVarint(&payload, probes.size());
        int64_t last = 0;
        for (const ProbeItem& item : probes) {
            const ProbeEvent& e = item.event;
            PutCount(&payload, e.timestamp - last);
            if (e.timestamp > last) last = e.timestamp;
            PutCount(&payload, e.probe_id);
            PutCount(&payload, e.thread_id);
            PutCount(&payload, e.stack_id + 1);
            PutCount(&payload, e.duration_nanos);
            PutText(&payload, item.payload);
            PutText(&payload, item.split);
            PutCount(&payload, e.control_object_id + 1);  // +1 encoding: 0 denotes no associated control object
            PutCount(&payload, e.flags);
        }
        if (!SendFrame(kFrameProbeEvents, payload)) return false;
        pending.count -= probes.size();
    }

    if (!gc_details.empty()) {
        std::vector<uint8_t> payload;
        PutVarint(&payload, gc_details.size());
        for (const GcDetailItem& item : gc_details) {
            PutCount(&payload, item.detail.start_nanos);
            PutCount(&payload, item.detail.duration_nanos);
            PutText(&payload, item.collector);
            PutText(&payload, item.cause);
            PutCount(&payload, item.detail.heap_used_before);
            PutCount(&payload, item.detail.heap_used_after);
            PutVarint(&payload, item.detail.full ? 1 : 0);
        }
        if (!SendFrame(kFrameGcDetails, payload)) return false;
        pending.count -= gc_details.size();
    }

    // Send one thread dump per frame to keep nested per-thread monitor lock lists self-contained.
    for (const DumpItem& item : dumps) {
        const ThreadDump& d = item.dump;
        std::vector<uint8_t> payload;
        PutCount(&payload, d.timestamp);
        PutText(&payload, item.label);
        PutCount(&payload, d.flags);
        PutCount(&payload, d.live_virtual_threads);
        PutVarint(&payload, d.entries.size());
        for (const ThreadDumpEntry& e : d.entries) {
            // +1 encoding on optional IDs: 0 denotes absent or unknown
            PutCount(&payload, e.thread_id + 1);
            PutCount(&payload, e.stack_id + 1);
            PutCount(&payload, e.state);
            PutCount(&payload, e.flags);
            PutCount(&payload, e.wait_object);
            PutCount(&payload, e.wait_class + 1);
            PutCount(&payload, e.wait_owner + 1);
            PutVarint(&payload, e.held.size());
            for (const auto& held : e.held) {
                PutCount(&payload, held.first);
                PutCount(&payload, held.second + 1);
            }
        }
        if (!SendFrame(kFrameThreadDump, payload)) return false;
        pending.count--;
    }

    for (const LogItem& l : logs) {
        std::vector<uint8_t> payload;
        PutCount(&payload, l.level);
        PutCount(&payload, l.timestamp);
        PutText(&payload, l.text);
        if (!SendFrame(kFrameLog, payload)) return false;
        pending.count--;
    }

    return true;
}

void LiveChannel::SendHeapSnapshot(const HeapSnapshotData& heap) {
    std::lock_guard<std::recursive_mutex> send_lock(send_mutex_);
    if (!connected_.load(std::memory_order_acquire)) return;
    if (!heap.valid) return;
    if (!SendDictionary()) return;

    const int64_t id = ++heap_transfer_seq_;
    const size_t object_count = heap.objects.size();
    const size_t ref_count = heap.refs.size();

    // Notify the server explicitly on transfer failure so the UI does not wait indefinitely for kHeapEnd.
    auto give_up = [&](const char* why) {
        std::vector<uint8_t> payload;
        PutVarint(&payload, kHeapAbort);
        PutCount(&payload, id);
        PutText(&payload, why);
        SendFrame(kFrameHeapChunk, payload);
        VLX_WARN("Live heap transfer aborted (%s); local heap snapshot remains intact", why);
    };

    {
        std::vector<uint8_t> payload;
        PutVarint(&payload, kHeapBeginNamed);
        PutVarint(&payload, object_count);
        PutVarint(&payload, ref_count);
        PutVarint(&payload, heap.roots.size());
        PutVarint(&payload, heap.primitives.size());
        PutVarint(&payload, heap.marked ? 1 : 0);
        PutCount(&payload, static_cast<int64_t>(heap.new_since_mark));
        PutCount(&payload, id);
        PutVarint(&payload, heap.ref_field_names ? 1 : 0);
        if (!SendFrame(kFrameHeapChunk, payload)) {
            give_up("failed to send initial heap header chunk");
            return;
        }
    }

    VLX_INFO("Streaming heap snapshot to analysis server: %zu objects, %zu reference edges", object_count, ref_count);

    // Iterate sequentially over `objects` and `refs` rather than indexing randomly, because both
    // tables may be backed by SpillVector's forward-sequential disk cache.
    {
        std::vector<uint8_t> payload;
        size_t at = 0;
        size_t in_chunk = 0;
        auto open_chunk = [&](size_t start, size_t n) {
            payload.clear();
            payload.reserve(n * 20 + 16);
            PutVarint(&payload, kHeapObjects);
            PutVarint(&payload, start);
            PutVarint(&payload, n);
        };
        size_t remaining = object_count;
        size_t n = std::min(kHeapObjectsPerChunk, remaining);
        if (n > 0) open_chunk(0, n);
        for (const HeapSnapshotData::ObjectRecord& o : heap.objects) {
            PutVarint(&payload, o.class_id);
            PutVarint(&payload, o.shallow_size);
            PutVarint(&payload, o.ref_start);
            PutVarint(&payload, o.ref_count);
            PutVarint(&payload, o.flags);
            if (++in_chunk < n) continue;
            if (!SendFrame(kFrameHeapChunk, payload)) {
                give_up("connection lost while sending heap objects");
                return;
            }
            at += n;
            remaining -= n;
            in_chunk = 0;
            n = std::min(kHeapObjectsPerChunk, remaining);
            if (n > 0) open_chunk(at, n);
        }
    }

    {
        std::vector<uint8_t> payload;
        size_t at = 0;
        size_t in_chunk = 0;
        auto open_chunk = [&](size_t start, size_t count) {
            payload.clear();
            payload.reserve(count * 10 + 16);
            PutVarint(&payload, kHeapRefsNamed);
            PutVarint(&payload, start);
            PutVarint(&payload, count);
        };
        size_t remaining = ref_count;
        size_t n = std::min(kHeapRefsPerChunk, remaining);
        if (n > 0) open_chunk(0, n);
        for (const HeapSnapshotData::RefRecord& r : heap.refs) {
            PutVarint(&payload, r.target_id);
            PutVarint(&payload, r.kind_and_name & 0xFF);
            PutText(&payload, heap.ref_field_names ? profiler_->strings().Get(r.kind_and_name >> 8) : "");
            if (++in_chunk < n) continue;
            if (!SendFrame(kFrameHeapChunk, payload)) {
                give_up("connection lost while sending heap references");
                return;
            }
            at += n;
            remaining -= n;
            in_chunk = 0;
            n = std::min(kHeapRefsPerChunk, remaining);
            if (n > 0) open_chunk(at, n);
        }
    }

    for (size_t at = 0; at < heap.roots.size(); at += kHeapRootsPerChunk) {
        size_t n = std::min(kHeapRootsPerChunk, heap.roots.size() - at);
        std::vector<uint8_t> payload;
        PutVarint(&payload, kHeapRoots);
        PutVarint(&payload, at);
        PutVarint(&payload, n);
        for (size_t i = 0; i < n; i++) {
            const HeapSnapshotData::RootRecord& r = heap.roots[at + i];
            PutVarint(&payload, r.object_id);
            PutVarint(&payload, r.root_type);
            PutCount(&payload, r.thread_id + 1);   // +1 encoding: 0 denotes not owned by any thread
            PutCount(&payload, r.stack_id + 1);
        }
        if (!SendFrame(kFrameHeapChunk, payload)) {
            give_up("connection lost while sending GC roots");
            return;
        }
    }

    {
        std::vector<uint8_t> payload;
        size_t at = 0;
        size_t in_chunk = 0;
        size_t remaining = heap.primitives.size();
        auto open_chunk = [&](size_t start, size_t count) {
            payload.clear();
            PutVarint(&payload, kHeapPrimitives);
            PutVarint(&payload, start);
            PutVarint(&payload, count);
        };
        size_t n = std::min(kHeapPrimitivesPerChunk, remaining);
        if (n > 0) open_chunk(0, n);
        for (const HeapSnapshotData::PrimitiveRecord& r : heap.primitives) {
            PutVarint(&payload, r.object_id);
            PutVarint(&payload, r.value);
            PutVarint(&payload, r.hash);
            if (++in_chunk < n) continue;
            if (!SendFrame(kFrameHeapChunk, payload)) {
                give_up("connection lost while sending heap primitive summaries");
                return;
            }
            at += n;
            remaining -= n;
            in_chunk = 0;
            n = std::min(kHeapPrimitivesPerChunk, remaining);
            if (n > 0) open_chunk(at, n);
        }
    }

    {
        std::vector<uint8_t> payload;
        size_t remaining = heap.string_samples.size();
        auto sample = heap.string_samples.begin();
        while (remaining > 0) {
            size_t n = std::min<size_t>(1024, remaining);
            payload.clear();
            PutVarint(&payload, 9);  // HeapChunk.KIND_STRING_SAMPLES
            PutVarint(&payload, n);
            for (size_t i = 0; i < n; ++i, ++sample) {
                PutVarint(&payload, sample->first);
                PutText(&payload, sample->second);
            }
            if (!SendFrame(kFrameHeapChunk, payload)) { give_up("failed to send string samples"); return; }
            remaining -= n;
        }
    }

    {
        std::vector<uint8_t> payload;
        PutVarint(&payload, kHeapEnd);
        PutCount(&payload, id);
        PutVarint(&payload, object_count);
        if (!SendFrame(kFrameHeapChunk, payload)) {
            give_up("failed to send final heap end chunk");
            return;
        }
    }
    VLX_INFO("%s", "Heap snapshot streamed to analysis server");
}

bool LiveChannel::SendHeartbeat() {
    int64_t now = NowMillis();
    if (now - last_heartbeat_millis_ < kHeartbeatIntervalMillis) return true;
    last_heartbeat_millis_ = now;

    size_t queued = 0;
    {
        std::lock_guard<std::mutex> lock(out_mutex_);
        queued = out_cpu_.size() + out_alloc_.size() + out_telemetry_.size();
    }
    int permyriad = static_cast<int>(
        std::min<size_t>(10000, queued * 10000 / (kMaxQueued * 2 + kMaxQueuedTelemetry)));

    std::vector<uint8_t> payload;
    PutCount(&payload, NanoTime() - profiler_->base_nanos());
    // Always report dropped event count so truncated live streams are never mistaken for complete data.
    PutCount(&payload, Dropped());
    PutCount(&payload, permyriad);
    PutCount(&payload, cpu_samples_total_);
    PutCount(&payload, alloc_samples_total_);
    return SendFrame(kFrameHeartbeat, payload);
}

}  // namespace vlx
