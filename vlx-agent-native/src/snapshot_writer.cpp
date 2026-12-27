#include "cpu_recording.h"
#include <zlib.h>

#if defined(VLX_WINDOWS)
// On Windows, getpid is declared as _getpid in <process.h>.
#include <process.h>
#define getpid _getpid
#else
#include <unistd.h>
#endif

#include <algorithm>
#include <cstdio>
#include <cstring>
#include <string>
#include <thread>
#include <vector>

#include "collectors.h"
#include "log.h"
#include "profiler.h"
#include "sampler.h"

namespace vlx {
namespace {

// Section type IDs, matching VlxFormat on the Java side 1:1.
constexpr int kSectionMeta = 1;
constexpr int kSectionStrings = 2;
constexpr int kSectionMethods = 3;
constexpr int kSectionClasses = 4;
constexpr int kSectionThreads = 5;
constexpr int kSectionStacks = 6;
constexpr int kSectionCpuSamples = 7;
constexpr int kSectionAllocSamples = 8;
constexpr int kSectionTelemetry = 9;
constexpr int kSectionThreadStates = 10;
constexpr int kSectionMonitorEvents = 11;
constexpr int kSectionHeapObjects = 12;
constexpr int kSectionHeapRefs = 13;
constexpr int kSectionHeapRoots = 14;
constexpr int kSectionGcEvents = 15;
constexpr int kSectionProbeEvents = 16;
constexpr int kSectionBookmarks = 17;
constexpr int kSectionThreadDumps = 18;
constexpr int kSectionProbeSplits = 19;
constexpr int kSectionProbeControlObjects = 20;
constexpr int kSectionHeapPrimitives = 21;
constexpr int kSectionHeapStringSamples = 22;
constexpr int kSectionExceptions = 23;
constexpr int kSectionInstrumentCalls = 24;
constexpr int kSectionTraceSpans = 25;
constexpr int kSectionVirtualThreadLedger = 26;

constexpr uint32_t kCompressionNone = 0;
constexpr uint32_t kCompressionDeflate = 1;

// Fixed-size staging and deflate output buffers (512 KB combined).
//
// Streaming section data in 256 KB chunks keeps snapshot writer memory footprint constant
// regardless of heap or event volume, avoiding hundreds of megabytes of in-memory buffering
// inside the profiled JVM process.
constexpr size_t kStageBytes = 256 * 1024;
constexpr size_t kDeflateOutBytes = 256 * 1024;

// Use zlib's default compression level (6).
//
// Benchmarked on a 1-hour snapshot's largest sections (292 MB thread table, 108 MB alloc samples):
//   - Level 1: 26.7% / 35.8% ratio, 1.58 s compress, 70.3% overall savings
//   - Level 6: 25.5% / 31.7% ratio, 4.60 s compress, 72.3% overall savings
//   - Level 9: negligible size gain over level 6 at 33 s compress time
// Decompression time is virtually identical across levels (~235 ms vs ~238 ms), and typical
// snapshots compress in a few hundred milliseconds at level 6.
constexpr int kDeflateLevel = Z_DEFAULT_COMPRESSION;

struct SectionEntry {
    uint32_t type;
    uint32_t compression;
    uint64_t offset;
    uint64_t stored_length;
    uint64_t raw_length;
    uint64_t element_count;
};

// Streaming snapshot section writer.
//
// Only one section is open at a time: Write* calls between BeginSection and EndSection stream
// through the staging buffer (and optional zlib deflate stream) directly to disk without
// materializing entire sections in memory, and EndSection records the directory entry.
//
// Uses sticky error handling: the first I/O or compression failure latches error_ and turns
// subsequent writes into no-ops until EndSection or Finish reports failure.
class SnapshotFile {
public:
    ~SnapshotFile() { Close(); }

    bool Open(const std::string& path, std::string* error) {
        stage_.resize(kStageBytes);
        out_.resize(kDeflateOutBytes);
        file_ = std::fopen(path.c_str(), "wb");
        if (file_ == nullptr) {
            *error = "Failed to open output file: " + path;
            return false;
        }
        // Reserve 48 bytes for the file header; backfilled in Finish once the directory offset is known.
        uint8_t header[48];
        std::memset(header, 0, sizeof(header));
        if (std::fwrite(header, 1, sizeof(header), file_) != sizeof(header)) {
            *error = "Failed to write file header";
            return false;
        }
        offset_ = sizeof(header);
        return true;
    }

    // Begin a section. Only fixed-width heap sections (HEAP_OBJECTS, HEAP_REFS, HEAP_PRIMITIVES)
    // pass compress = false so the analysis engine can mmap multi-GB heap graphs directly.
    void BeginSection(int type, bool compress) {
        section_type_ = type;
        section_offset_ = offset_;
        raw_length_ = 0;
        stored_length_ = 0;
        stage_len_ = 0;
        compressing_ = compress && error_.empty();
        if (compressing_) {
            std::memset(&zs_, 0, sizeof(zs_));
            // Use standard zlib-wrapped deflate (RFC 1950) expected by java.util.zip.Inflater.
            if (deflateInit(&zs_, kDeflateLevel) != Z_OK) {
                SetError("Failed to initialize deflate compressor");
                compressing_ = false;
            } else {
                deflate_open_ = true;
            }
        }
        section_open_ = true;
    }

    bool EndSection(uint64_t element_count) {
        if (!section_open_) return error_.empty();
        FlushStage(true);
        if (deflate_open_) {
            deflateEnd(&zs_);
            deflate_open_ = false;
        }
        section_open_ = false;
        if (!error_.empty()) return false;

        SectionEntry entry;
        entry.type = static_cast<uint32_t>(section_type_);
        entry.compression = compressing_ ? kCompressionDeflate : kCompressionNone;
        entry.offset = section_offset_;
        entry.stored_length = stored_length_;
        entry.raw_length = raw_length_;
        entry.element_count = element_count;
        entries_.push_back(entry);
        offset_ += stored_length_;
        return true;
    }

    // ---- Section Payload Writers ----

    void WriteU8(uint8_t v) {
        if (stage_len_ + 1 > stage_.size()) FlushStage(false);
        stage_[stage_len_++] = v;
    }

    void WriteU32(uint32_t v) {
        // Little-endian encoding matching target architectures for zero-copy mmap reads.
        if (stage_len_ + 4 > stage_.size()) FlushStage(false);
        for (int i = 0; i < 4; i++) {
            stage_[stage_len_++] = static_cast<uint8_t>(v >> (i * 8));
        }
    }

    void WriteU64(uint64_t v) {
        if (stage_len_ + 8 > stage_.size()) FlushStage(false);
        for (int i = 0; i < 8; i++) {
            stage_[stage_len_++] = static_cast<uint8_t>(v >> (i * 8));
        }
    }

    void WriteVarint(uint64_t v) {
        // Unsigned LEB128 varint is at most 10 bytes; reserve upfront to avoid per-byte checks.
        if (stage_len_ + 10 > stage_.size()) FlushStage(false);
        while ((v & ~0x7FULL) != 0) {
            stage_[stage_len_++] = static_cast<uint8_t>((v & 0x7F) | 0x80);
            v >>= 7;
        }
        stage_[stage_len_++] = static_cast<uint8_t>(v);
    }

    void WriteSVarint(int64_t v) {
        // ZigZag-encode signed integers so small negative values stay compact instead of taking 10 bytes.
        WriteVarint(static_cast<uint64_t>((v << 1) ^ (v >> 63)));
    }

    void WriteString(const std::string& s) {
        WriteVarint(s.size());
        WriteRaw(s.data(), s.size());
    }

    void WriteRaw(const void* src, size_t len) {
        const auto* p = static_cast<const uint8_t*>(src);
        while (len > 0) {
            if (stage_len_ == stage_.size()) FlushStage(false);
            size_t n = std::min(len, stage_.size() - stage_len_);
            std::memcpy(stage_.data() + stage_len_, p, n);
            stage_len_ += n;
            p += n;
            len -= n;
        }
    }

    bool Finish(int64_t created_at_millis, int64_t base_nanos, uint32_t flags) {
        if (!error_.empty()) return false;
        uint64_t table_offset = offset_;

        // The section directory holds at most ~30 entries (40 bytes each).
        std::vector<uint8_t> table;
        table.reserve(entries_.size() * 40);
        auto put32 = [&table](uint32_t v) {
            for (int i = 0; i < 4; i++) table.push_back(static_cast<uint8_t>(v >> (i * 8)));
        };
        auto put64 = [&table](uint64_t v) {
            for (int i = 0; i < 8; i++) table.push_back(static_cast<uint8_t>(v >> (i * 8)));
        };
        for (const SectionEntry& entry : entries_) {
            put32(entry.type);
            put32(entry.compression);
            put64(entry.offset);
            put64(entry.stored_length);
            put64(entry.raw_length);
            put64(entry.element_count);
        }
        if (!table.empty() &&
            std::fwrite(table.data(), 1, table.size(), file_) != table.size()) {
            SetError("Failed to write section directory");
            return false;
        }

        // Seek back to byte 0 and write the completed file header.
        if (std::fseek(file_, 0, SEEK_SET) != 0) {
            SetError("Failed to seek to beginning of file to write header");
            return false;
        }

        uint8_t header[48];
        std::memset(header, 0, sizeof(header));
        static const uint8_t kMagic[8] = {'V', 'L', 'X', 'S', 'N', 'A', 'P', '\n'};
        std::memcpy(header, kMagic, 8);
        header[8] = 1;  // Major version (uint16 LE)
        header[10] = 0;  // Minor version
        auto put_header32 = [&header](size_t at, uint32_t v) {
            for (int i = 0; i < 4; i++) header[at + i] = static_cast<uint8_t>(v >> (i * 8));
        };
        auto put_header64 = [&header](size_t at, uint64_t v) {
            for (int i = 0; i < 8; i++) header[at + i] = static_cast<uint8_t>(v >> (i * 8));
        };
        put_header32(12, flags);
        put_header64(16, static_cast<uint64_t>(created_at_millis));
        put_header64(24, static_cast<uint64_t>(base_nanos));
        put_header64(32, table_offset);
        put_header32(40, static_cast<uint32_t>(entries_.size()));
        put_header32(44, 0);

        if (std::fwrite(header, 1, sizeof(header), file_) != sizeof(header)) {
            SetError("Failed to write file header");
            return false;
        }
        return true;
    }

    void Close() {
        if (deflate_open_) {
            deflateEnd(&zs_);
            deflate_open_ = false;
        }
        if (file_ != nullptr) {
            std::fclose(file_);
            file_ = nullptr;
        }
    }

    bool ok() const { return error_.empty(); }
    const std::string& error() const { return error_; }

private:
    void SetError(const char* what) {
        if (error_.empty()) error_ = what;
    }

    // Flush the staged chunk through deflate or directly to disk.
    // When finish is true, finalize the deflate trailer for the current section.
    void FlushStage(bool finish) {
        if (!error_.empty()) {
            stage_len_ = 0;
            return;
        }
        if (!compressing_) {
            if (stage_len_ > 0) {
                if (std::fwrite(stage_.data(), 1, stage_len_, file_) != stage_len_) {
                    SetError("Failed to write section data");
                }
                stored_length_ += stage_len_;
                raw_length_ += stage_len_;
            }
            stage_len_ = 0;
            return;
        }

        raw_length_ += stage_len_;
        zs_.next_in = stage_.data();
        zs_.avail_in = static_cast<uInt>(stage_len_);
        int flush = finish ? Z_FINISH : Z_NO_FLUSH;
        // Standard zlib loop: keep calling deflate until avail_out > 0 to drain all pending output.
        do {
            zs_.next_out = out_.data();
            zs_.avail_out = static_cast<uInt>(out_.size());
            int rc = deflate(&zs_, flush);
            if (rc == Z_STREAM_ERROR) {
                SetError("Failed to compress section data");
                stage_len_ = 0;
                return;
            }
            size_t produced = out_.size() - zs_.avail_out;
            if (produced > 0) {
                if (std::fwrite(out_.data(), 1, produced, file_) != produced) {
                    SetError("Failed to write section data");
                    stage_len_ = 0;
                    return;
                }
                stored_length_ += produced;
            }
        } while (zs_.avail_out == 0);
        stage_len_ = 0;
    }

    std::FILE* file_ = nullptr;
    uint64_t offset_ = 0;
    std::vector<SectionEntry> entries_;
    std::string error_;

    std::vector<uint8_t> stage_;
    size_t stage_len_ = 0;
    std::vector<uint8_t> out_;

    bool section_open_ = false;
    int section_type_ = 0;
    uint64_t section_offset_ = 0;
    uint64_t raw_length_ = 0;
    uint64_t stored_length_ = 0;
    bool compressing_ = false;

    z_stream zs_;
    bool deflate_open_ = false;
};

// Format a ratio to 4 decimal places (cleaner than std::to_string's fixed 6 trailing decimals).
std::string FormatRatio(double value) {
    char buf[32];
    std::snprintf(buf, sizeof(buf), "%.4f", value);
    return std::string(buf);
}

std::string ToKeyText(int32_t code) { return std::to_string(code); }
std::string ToKeyText(const char* text) { return std::string(text); }

// Format categorized counts as comma-separated "key:count" pairs.
template <typename T>
std::string JoinCounts(const std::vector<std::pair<T, int64_t>>& items) {
    std::string result;
    for (const auto& item : items) {
        if (!result.empty()) result.push_back(',');
        result += ToKeyText(item.first);
        result.push_back(':');
        result += std::to_string(item.second);
    }
    return result;
}

// Append sampling quality metrics to META (keys defined in docs/snapshot-format.md Section 3.1).
void AppendSamplingQualityImpl(const SamplingStats& stats,
                           std::vector<std::pair<std::string, std::string>>* meta) {
    meta->emplace_back("sampling.signalsReceived", std::to_string(stats.signals_received));
    meta->emplace_back("sampling.samplesRecorded", std::to_string(stats.samples_recorded));
    meta->emplace_back("sampling.samplesDroppedBuffer",
                       std::to_string(stats.samples_dropped_buffer));
    meta->emplace_back("sampling.noThreadIdentity", std::to_string(stats.no_thread_identity));
    meta->emplace_back("sampling.traceFailed", std::to_string(stats.trace_failed));
    if (!stats.trace_failed_by_code.empty()) {
        meta->emplace_back("sampling.traceFailedByCode", JoinCounts(stats.trace_failed_by_code));
    }
    if (stats.has_backtrace_guard) {
        // Emit 0 explicitly so readers can distinguish "guard active, 0 faults" from "guard absent".
        meta->emplace_back("sampling.backtraceGuarded", std::to_string(stats.backtrace_guarded));
    }
    if (!stats.backtrace_guarded_by_reason.empty()) {
        meta->emplace_back("sampling.backtraceGuardedByReason",
                           JoinCounts(stats.backtrace_guarded_by_reason));
    }
    meta->emplace_back("sampling.safepointBias", stats.safepoint_bias ? "possible" : "none");

    // Coverage applies only to signal sampling; in JVMTI sampling one round sweeps all threads.
    if (!stats.coverage_meaningful || stats.signals_received <= 0) {
        return;
    }
    double raw = static_cast<double>(stats.samples_recorded) /
                 static_cast<double>(stats.signals_received);
    meta->emplace_back("sampling.coverageRaw", FormatRatio(raw));

    // Process-wide ITIMER_PROF signals frequently land on non-Java JVM threads (GC, JIT, VMThread)
    // where no Java stack exists. Exclude those from the effective coverage denominator.
    int64_t denominator =
        stats.signals_received - stats.no_thread_identity - stats.no_java_code_running;
    if (denominator > 0) {
        double coverage =
            static_cast<double>(stats.samples_recorded) / static_cast<double>(denominator);
        meta->emplace_back("sampling.coverage", FormatRatio(coverage));
    }
}

// Query JVM system properties and input arguments for the META section.
//
// Uses JNI System.getProperty rather than JVMTI GetSystemProperty because the latter only sees
// early VM-level properties and returns empty strings for Java-initialized properties like
// java.version or os.name. Must be called BEFORE locking events_mutex_ (see WriteSnapshotFile).
void CollectJvmProperties(Profiler* profiler,
                          std::vector<std::pair<std::string, std::string>>* out) {
    JNIEnv* jni = nullptr;
    if (profiler->vm()->GetEnv(reinterpret_cast<void**>(&jni), JNI_VERSION_1_6) != JNI_OK ||
        jni == nullptr) {
        return;
    }
    jclass system = jni->FindClass("java/lang/System");
    jmethodID get_property =
        system != nullptr ? jni->GetStaticMethodID(system, "getProperty",
                                                   "(Ljava/lang/String;)Ljava/lang/String;")
                          : nullptr;
    if (get_property != nullptr) {
        // Map Java system property names to snapshot META keys.
        static const struct {
            const char* property;
            const char* meta_key;
        } kWanted[] = {
            {"java.version", "jvm.version"},     {"java.vm.vendor", "jvm.vendor"},
            {"java.vm.name", "jvm.name"},        {"os.name", "os.name"},
            {"os.arch", "os.arch"},              {"java.class.path", "process.classpath"},
            {"sun.java.command", "process.name"},
        };
        for (const auto& entry : kWanted) {
            jstring key_str = jni->NewStringUTF(entry.property);
            auto value_str = reinterpret_cast<jstring>(
                jni->CallStaticObjectMethod(system, get_property, key_str));
            if (jni->ExceptionCheck()) {
                jni->ExceptionClear();
            } else if (value_str != nullptr) {
                const char* chars = jni->GetStringUTFChars(value_str, nullptr);
                if (chars != nullptr) {
                    out->emplace_back(entry.meta_key, chars);
                    jni->ReleaseStringUTFChars(value_str, chars);
                }
            }
            if (value_str != nullptr) jni->DeleteLocalRef(value_str);
            jni->DeleteLocalRef(key_str);
        }
    }
    if (system != nullptr) jni->DeleteLocalRef(system);

    // Query JVM startup flags via RuntimeMXBean.getInputArguments() (not exposed via System.getProperty).
    jclass factory = jni->FindClass("java/lang/management/ManagementFactory");
    if (factory != nullptr) {
        jmethodID get_runtime = jni->GetStaticMethodID(
            factory, "getRuntimeMXBean", "()Ljava/lang/management/RuntimeMXBean;");
        jobject runtime = get_runtime != nullptr
                              ? jni->CallStaticObjectMethod(factory, get_runtime)
                              : nullptr;
        if (jni->ExceptionCheck()) {
            jni->ExceptionClear();
            runtime = nullptr;
        }
        if (runtime != nullptr) {
            jclass runtime_cls = jni->GetObjectClass(runtime);
            jmethodID get_args =
                jni->GetMethodID(runtime_cls, "getInputArguments", "()Ljava/util/List;");
            jobject list = get_args != nullptr ? jni->CallObjectMethod(runtime, get_args) : nullptr;
            if (jni->ExceptionCheck()) {
                jni->ExceptionClear();
                list = nullptr;
            }
            if (list != nullptr) {
                jclass list_cls = jni->GetObjectClass(list);
                jmethodID size_m = jni->GetMethodID(list_cls, "size", "()I");
                jmethodID get_m = jni->GetMethodID(list_cls, "get", "(I)Ljava/lang/Object;");
                std::string joined;
                jint n = size_m != nullptr ? jni->CallIntMethod(list, size_m) : 0;
                for (jint i = 0; i < n && get_m != nullptr; i++) {
                    auto arg = reinterpret_cast<jstring>(jni->CallObjectMethod(list, get_m, i));
                    if (jni->ExceptionCheck()) {
                        jni->ExceptionClear();
                        continue;
                    }
                    if (arg == nullptr) continue;
                    const char* chars = jni->GetStringUTFChars(arg, nullptr);
                    if (chars != nullptr) {
                        if (!joined.empty()) joined.push_back(' ');
                        joined += chars;
                        jni->ReleaseStringUTFChars(arg, chars);
                    }
                    jni->DeleteLocalRef(arg);
                }
                out->emplace_back("jvm.args", joined);
                jni->DeleteLocalRef(list_cls);
                jni->DeleteLocalRef(list);
            }
            jni->DeleteLocalRef(runtime_cls);
            jni->DeleteLocalRef(runtime);
        }
        jni->DeleteLocalRef(factory);
    }

    // Query PID and CPU count directly from the OS without touching the Java heap.
    out->emplace_back("process.pid", std::to_string(static_cast<long long>(getpid())));
    unsigned cpus = std::thread::hardware_concurrency();
    out->emplace_back("cpu.count", std::to_string(cpus == 0 ? 1u : cpus));
}

}  // namespace

void AppendSamplingQuality(const SamplingStats& stats,
                           std::vector<std::pair<std::string, std::string>>* meta) {
    AppendSamplingQualityImpl(stats, meta);
}

bool WriteSnapshotFile(Profiler* profiler, const std::string& path, std::string* error) {
    // Collect JVM properties BEFORE acquiring events_mutex_. JNI string allocation on the Java
    // heap can trigger JVMTI SampledObjectAlloc on the same thread, which locks events_mutex_;
    // calling JNI while already holding events_mutex_ would self-deadlock on shutdown.
    std::vector<std::pair<std::string, std::string>> jvm_properties;
    CollectJvmProperties(profiler, &jvm_properties);

    // Read atomic sampling quality counters outside the lock as well.
    SamplingStats sampling_stats;
    bool has_sampling_stats = GetSamplingStats(&sampling_stats);

    // In instrumentation mode, drain the Java-side call tree before locking events_mutex_ for
    // the same reason (Java allocations inside DrainInstrumentation could re-enter OnSampledObjectAlloc),
    // and before serializing METHODS and STACKS because draining interns new methods and stack nodes.
    int32_t instrument_nodes = 0;
    if (profiler->InstrumentEnabled()) {
        JNIEnv* jni = nullptr;
        if (profiler->vm()->GetEnv(reinterpret_cast<void**>(&jni), JNI_VERSION_1_6) == JNI_OK
            && jni != nullptr) {
            instrument_nodes = profiler->DrainInstrumentation(jni);
        } else {
            VLX_WARN("%s", "Snapshot writer thread is not attached to JVM; instrumented call tree data cannot be drained");
        }
    }

    JNIEnv* recording_jni = nullptr;
    profiler->vm()->GetEnv(reinterpret_cast<void**>(&recording_jni), JNI_VERSION_1_6);
    std::vector<std::vector<uint8_t>> cpu_recording_payloads;
    for (int lane = 1; lane <= 3; ++lane) cpu_recording_payloads.push_back(CpuRecordingSnapshot(recording_jni, lane));

    // Hold events_mutex_ across serialization so event tables stay consistent while writing sections.
    std::lock_guard<std::mutex> lock(profiler->events_mutex_);

    SnapshotFile file;
    if (!file.Open(path, error)) {
        return false;
    }
    // Stream all section payloads directly to disk without buffering full sections in memory.
    auto fail = [&]() {
        *error = file.error().empty() ? std::string("Failed to write snapshot") : file.error();
        return false;
    };

    // ---- META ----
    {
        const Options& opts = profiler->options_;
        std::vector<std::pair<std::string, std::string>> meta;
        meta.emplace_back("agent.version", "1.0.0");
        meta.emplace_back("sampling.intervalNanos", std::to_string(opts.sample_interval_nanos));
        meta.emplace_back("alloc.samplingBytes", std::to_string(opts.alloc_sampling_bytes));
        meta.emplace_back("recording.startMillis", std::to_string(profiler->start_wall_millis_));
        meta.emplace_back("recording.durationNanos",
                          std::to_string(NanoTime() - profiler->base_nanos_));
        meta.emplace_back("sampler.kind",
                          opts.sampler == SamplerKind::kSignal ? "signal" : "jvmti");

        // Record whether primitive heap payloads were captured so readers can distinguish
        // "disabled via options" from "legacy agent without primitive dump support".
        meta.emplace_back("heap.primitives", opts.dump_heap_primitives ? "true" : "false");

        // Heap mark accounting: records whether a valid heap mark was active when the heap was
        // captured so unmarked snapshots do not treat every object (old-bit == 0) as newly allocated.
        meta.emplace_back("heap.marked", profiler->heap_.marked ? "true" : "false");

        // Indicates whether reference edge name slots hold string-table field name indices (true)
        // rather than legacy raw JVMTI field ordinals (false).
        meta.emplace_back("heap.refFieldNames", profiler->heap_.ref_field_names ? "true" : "false");
        if (profiler->heap_.marked) {
            meta.emplace_back("heap.markedObjects",
                              std::to_string(profiler->heap_marked_objects()));
            meta.emplace_back("heap.markTimeNanos", std::to_string(profiler->heap_mark_nanos()));
            meta.emplace_back("heap.newSinceMark", std::to_string(profiler->heap_.new_since_mark));
        }
        meta.emplace_back("limits.maxEvents", std::to_string(opts.max_events));
        meta.emplace_back("limits.maxEventBytes", std::to_string(opts.max_event_bytes));
        meta.emplace_back("limits.maxVirtualThreads", std::to_string(opts.max_virtual_threads));
        meta.emplace_back("events.droppedByLimit",
                          std::to_string(profiler->events_dropped_by_limit_));
        meta.emplace_back("events.trimCount", std::to_string(profiler->event_trim_count_));
        meta.emplace_back("events.retainedFromNanos",
                          std::to_string(profiler->retained_from_nanos_));
        meta.emplace_back("threads.virtualOverflowCount",
                          std::to_string(profiler->threads_.VirtualOverflowCount()));

        // Virtual thread mount tracking active flag and event counters. Records actual runtime
        // activation rather than user option intent so missing JVMTI events are reported accurately.
        const bool vt_tracking = profiler->VirtualMountTrackingActive();
        meta.emplace_back("vthread.trackMounts", vt_tracking ? "true" : "false");
        if (vt_tracking) {
            meta.emplace_back("vthread.mountEvents", std::to_string(VirtualMountCount()));
            meta.emplace_back("vthread.unmountEvents", std::to_string(VirtualUnmountCount()));
            meta.emplace_back("vthread.mountEventNanos", std::to_string(VirtualMountNanos()));
            meta.emplace_back("vthread.mountOrphans", std::to_string(VirtualMountOrphanCount()));
            meta.emplace_back("vthread.noCarrier", std::to_string(VirtualNoCarrierCount()));
        }

        // Probe metadata: probe IDs in PROBE_EVENTS map to names, throttling counts, custom stats,
        // and template sample string indices stored here in META.
        {
            std::lock_guard<std::mutex> lock(profiler->probes_mutex_);
            for (size_t i = 0; i < profiler->probes_.size(); i++) {
                const ProbeInfo& probe = profiler->probes_[i];
                if (probe.name.empty()) continue;
                meta.emplace_back("probe." + std::to_string(i) + ".name", probe.name);
                meta.emplace_back("probe." + std::to_string(i) + ".displayName",
                                  probe.display_name);
                if (probe.is_split) {
                    meta.emplace_back("probe." + std::to_string(i) + ".split", "true");
                }
            }
            meta.emplace_back("probe.stackDepth", std::to_string(opts.probe_stack_depth));

            // Per-probe count of events dropped due to rate limiting.
            for (const auto& entry : profiler->probe_throttled_) {
                meta.emplace_back("probe." + std::to_string(entry.first) + ".throttled",
                                  std::to_string(entry.second));
            }

            // Custom probe attributes and overhead statistics.
            for (const auto& entry : profiler->probe_stats_) {
                meta.emplace_back("probe." + std::to_string(entry.first.first) + "."
                                      + entry.first.second,
                                  entry.second);
            }

            // Representative sample payload string index per normalized template.
            for (const auto& entry : profiler->template_samples_) {
                meta.emplace_back("probe.sample." + std::to_string(entry.first),
                                  std::to_string(entry.second));
            }
        }

        // Instrumentation mode metadata (distinguishes exact call counts from sampled estimates).
        if (opts.instrument_mode) {
            meta.emplace_back("instrument.mode", "true");
            meta.emplace_back("instrument.filter", opts.instrument_filter);
            meta.emplace_back("instrument.nodes", std::to_string(instrument_nodes));
            std::lock_guard<std::mutex> lock(profiler->instrument_mutex_);
            for (const auto& entry : profiler->instrument_stats_) {
                meta.emplace_back("instrument." + entry.first, entry.second);
            }
        }

        // Request tracing span and header propagation statistics.
        {
            std::lock_guard<std::mutex> lock(profiler->trace_mutex_);
            if (!profiler->trace_spans_.empty() || !profiler->trace_stats_.empty()) {
                meta.emplace_back("trace.enabled", "true");
                meta.emplace_back("trace.spans",
                                  std::to_string(profiler->trace_spans_.size()));
                for (const auto& entry : profiler->trace_stats_) {
                    meta.emplace_back("trace." + entry.first, entry.second);
                }
            }
        }

        // Exception recording totals, rate-limited drops, and site-capacity drops.
        if (opts.record_exceptions) {
            meta.emplace_back("exceptions.enabled", "true");
            meta.emplace_back("exceptions.seen",
                              std::to_string(profiler->exceptions_seen_.load()));
            meta.emplace_back("exceptions.dropped",
                              std::to_string(profiler->exceptions_dropped_.load()));
            meta.emplace_back("exceptions.overCapacity",
                              std::to_string(profiler->exceptions_over_capacity_.load()));
            meta.emplace_back("exceptions.maxPerSecond",
                              std::to_string(opts.max_exceptions_per_second));
        }

        // GC event correlation counts (concurrent GC notifications do not emit JVMTI stop-the-world GC pauses).
        {
            // Do NOT re-lock events_mutex_ here; WriteSnapshotFile already holds it above.
            int64_t named = 0;
            for (const GcEvent& e : profiler->gc_events_) {
                if (e.collector_name_idx != 0) named++;
            }
            if (!profiler->gc_events_.empty()) {
                meta.emplace_back("gc.events", std::to_string(profiler->gc_events_.size()));
                meta.emplace_back("gc.named", std::to_string(named));
                meta.emplace_back("gc.detailUnmatched",
                                  std::to_string(profiler->gc_details_unmatched_));
            }
        }

        if (has_sampling_stats) {
            AppendSamplingQuality(sampling_stats, &meta);
        }

        for (auto& kv : jvm_properties) {
            meta.emplace_back(std::move(kv.first), std::move(kv.second));
        }

        file.BeginSection(kSectionMeta, true);
        file.WriteVarint(meta.size());
        for (const auto& kv : meta) {
            file.WriteString(kv.first);
            file.WriteString(kv.second);
        }
        if (!file.EndSection(meta.size())) return fail();
    }

    // Intern heap string samples into the string pool before serializing kSectionStrings
    // (cannot be done during the stop-the-world heap iteration callback because Intern takes a mutex).
    std::vector<std::pair<uint64_t, int32_t>> string_samples;
    if (profiler->heap_.valid && !profiler->heap_.string_samples.empty()) {
        string_samples.reserve(profiler->heap_.string_samples.size());
        for (const auto& kv : profiler->heap_.string_samples) {
            string_samples.emplace_back(kv.first, profiler->strings_.Intern(kv.second));
        }
        // Sort deterministically so writing the same heap twice produces identical output.
        std::sort(string_samples.begin(), string_samples.end());
    }

    // ---- String Pool ----
    {
        const auto& strings = profiler->strings_.All();
        file.BeginSection(kSectionStrings, true);
        file.WriteVarint(strings.size());
        for (const std::string& s : strings) {
            file.WriteString(s);
        }
        if (!file.EndSection(strings.size())) return fail();
    }

    // ---- Method Table ----
    {
        const auto& methods = profiler->methods_.All();
        file.BeginSection(kSectionMethods, true);
        file.WriteVarint(methods.size());
        for (const MethodInfo& m : methods) {
            file.WriteVarint(static_cast<uint64_t>(m.class_name_idx));
            file.WriteVarint(static_cast<uint64_t>(m.method_name_idx));
            file.WriteVarint(static_cast<uint64_t>(m.signature_idx));
            file.WriteVarint(static_cast<uint64_t>(m.source_file_idx));
            file.WriteVarint(static_cast<uint64_t>(m.flags));
        }
        if (!file.EndSection(methods.size())) return fail();
    }

    // ---- Class Table ----
    {
        const auto& classes = profiler->classes_.All();
        file.BeginSection(kSectionClasses, true);
        file.WriteVarint(classes.size());
        for (const ClassInfo& c : classes) {
            file.WriteVarint(static_cast<uint64_t>(c.name_idx));
            file.WriteVarint(static_cast<uint64_t>(c.loader_idx));
            file.WriteVarint(static_cast<uint64_t>(c.instance_size));
            file.WriteVarint(static_cast<uint64_t>(c.super_class_id + 1));
            file.WriteVarint(static_cast<uint64_t>(c.flags));
        }
        if (!file.EndSection(classes.size())) return fail();
    }

    // ---- Thread Table ----
    {
        std::vector<ThreadInfo> threads = profiler->threads_.Snapshot();
        file.BeginSection(kSectionThreads, true);
        file.WriteVarint(threads.size());
        for (const ThreadInfo& t : threads) {
            file.WriteVarint(static_cast<uint64_t>(t.name_idx));
            file.WriteVarint(static_cast<uint64_t>(t.group_idx));
            file.WriteSVarint(t.os_thread_id);
            file.WriteVarint(
                static_cast<uint64_t>(t.start_time_nanos < 0 ? 0 : t.start_time_nanos));
            file.WriteVarint(static_cast<uint64_t>(t.flags));
        }
        if (!file.EndSection(threads.size())) return fail();
    }

    // ---- Virtual Thread Mount Ledger ----
    //
    // Stored in its own section (present only when virtual thread mount tracking is active)
    // to preserve backward compatibility with existing kSectionThreads record layouts and avoid
    // writing three zero fields on every platform thread.
    if (profiler->VirtualMountTrackingActive()) {
        std::vector<VirtualThreadLedgerRow> ledger =
            profiler->threads_.VirtualLedger(NanoTime() - profiler->base_nanos());
        file.BeginSection(kSectionVirtualThreadLedger, true);
        file.WriteVarint(ledger.size());
        for (const VirtualThreadLedgerRow& row : ledger) {
            file.WriteVarint(static_cast<uint64_t>(row.thread_id));
            file.WriteVarint(static_cast<uint64_t>(row.mounted_nanos < 0 ? 0 : row.mounted_nanos));
            file.WriteVarint(
                static_cast<uint64_t>(row.unmounted_nanos < 0 ? 0 : row.unmounted_nanos));
            file.WriteVarint(static_cast<uint64_t>(row.mount_count < 0 ? 0 : row.mount_count));
        }
        if (!file.EndSection(ledger.size())) return fail();
    }

    // ---- Call Stack Tree ----
    {
        const auto& nodes = profiler->stacks_.All();
        file.BeginSection(kSectionStacks, true);
        file.WriteVarint(nodes.size());
        for (const StackTree::Node& n : nodes) {
            // Store parent + 1 so 0 encodes "no parent" (-1) without an extra flag bit.
            file.WriteVarint(static_cast<uint64_t>(n.parent + 1));
            file.WriteVarint(static_cast<uint64_t>(n.method_idx));
            file.WriteSVarint(n.line_number);
            file.WriteVarint(static_cast<uint64_t>(n.bci < 0 ? 0 : n.bci));
        }
        if (!file.EndSection(nodes.size())) return fail();
    }

    // ---- CPU Samples ----
    {
        file.BeginSection(kSectionCpuSamples, true);
        file.WriteVarint(profiler->cpu_samples_.size());
        int64_t last_time = 0;
        for (const CpuSample& s : profiler->cpu_samples_) {
            int64_t delta = s.timestamp - last_time;
            // Clamp slightly out-of-order concurrent timestamps to 0 so unsigned varints stay compact.
            file.WriteVarint(static_cast<uint64_t>(delta < 0 ? 0 : delta));
            last_time = s.timestamp;
            file.WriteVarint(static_cast<uint64_t>(s.thread_id < 0 ? 0 : s.thread_id));
            file.WriteVarint(static_cast<uint64_t>(s.stack_id < 0 ? 0 : s.stack_id));
            file.WriteVarint(static_cast<uint64_t>(s.thread_state));
            file.WriteVarint(static_cast<uint64_t>(s.weight < 0 ? 0 : s.weight));
        }
        if (!file.EndSection(profiler->cpu_samples_.size())) return fail();
    }

    // ---- Allocation Samples ----
    {
        file.BeginSection(kSectionAllocSamples, true);
        file.WriteVarint(profiler->alloc_samples_.size());
        int64_t last_time = 0;
        for (const AllocSample& s : profiler->alloc_samples_) {
            int64_t delta = s.timestamp - last_time;
            file.WriteVarint(static_cast<uint64_t>(delta < 0 ? 0 : delta));
            last_time = s.timestamp;
            file.WriteVarint(static_cast<uint64_t>(s.thread_id < 0 ? 0 : s.thread_id));
            file.WriteVarint(static_cast<uint64_t>(s.stack_id < 0 ? 0 : s.stack_id));
            file.WriteVarint(static_cast<uint64_t>(s.class_id < 0 ? 0 : s.class_id));
            file.WriteVarint(static_cast<uint64_t>(s.size));
            file.WriteVarint(static_cast<uint64_t>(s.scale));
            file.WriteVarint(static_cast<uint64_t>(s.flags));
        }
        if (!file.EndSection(profiler->alloc_samples_.size())) return fail();
    }

    // ---- Telemetries ----
    {
        size_t non_empty = 0;
        for (const auto& channel : profiler->telemetry_) {
            if (!channel.empty()) non_empty++;
        }
        file.BeginSection(kSectionTelemetry, true);
        file.WriteVarint(non_empty);
        for (size_t ch = 0; ch < profiler->telemetry_.size(); ch++) {
            const auto& points = profiler->telemetry_[ch];
            if (points.empty()) continue;
            file.WriteVarint(ch);
            file.WriteVarint(points.size());
            int64_t last_time = 0;
            int64_t last_value = 0;
            for (const TelemetryPoint& p : points) {
                int64_t dt = p.timestamp - last_time;
                file.WriteVarint(static_cast<uint64_t>(dt < 0 ? 0 : dt));
                last_time = p.timestamp;
                file.WriteSVarint(p.value - last_value);
                last_value = p.value;
            }
        }
        if (!file.EndSection(non_empty)) return fail();
    }

    // ---- Thread State Changes ----
    {
        file.BeginSection(kSectionThreadStates, true);
        file.WriteVarint(profiler->thread_states_.size());
        int64_t last_time = 0;
        for (const ThreadStateChange& c : profiler->thread_states_) {
            int64_t delta = c.timestamp - last_time;
            file.WriteVarint(static_cast<uint64_t>(delta < 0 ? 0 : delta));
            last_time = c.timestamp;
            file.WriteVarint(static_cast<uint64_t>(c.thread_id < 0 ? 0 : c.thread_id));
            file.WriteVarint(static_cast<uint64_t>(c.new_state));
        }
        if (!file.EndSection(profiler->thread_states_.size())) return fail();
    }

    // ---- Monitor Events ----
    {
        file.BeginSection(kSectionMonitorEvents, true);
        file.WriteVarint(profiler->monitor_events_.size());
        int64_t last_time = 0;
        for (const MonitorEvent& e : profiler->monitor_events_) {
            int64_t delta = e.timestamp - last_time;
            file.WriteVarint(static_cast<uint64_t>(delta < 0 ? 0 : delta));
            last_time = e.timestamp;
            file.WriteVarint(static_cast<uint64_t>(e.event_type));
            file.WriteVarint(static_cast<uint64_t>(e.thread_id < 0 ? 0 : e.thread_id));
            file.WriteVarint(static_cast<uint64_t>(e.owner_thread_id + 1));
            file.WriteVarint(
                static_cast<uint64_t>(e.monitor_class_id < 0 ? 0 : e.monitor_class_id));
            file.WriteVarint(static_cast<uint64_t>(e.monitor_object_id));
            file.WriteVarint(static_cast<uint64_t>(e.duration_nanos < 0 ? 0 : e.duration_nanos));
            file.WriteVarint(static_cast<uint64_t>(e.stack_id < 0 ? 0 : e.stack_id));
        }
        if (!file.EndSection(profiler->monitor_events_.size())) return fail();
    }

    // ---- Probe Events ----
    {
        file.BeginSection(kSectionProbeEvents, true);
        file.WriteVarint(profiler->probe_events_.size());
        int64_t last_time = 0;
        for (const ProbeEvent& e : profiler->probe_events_) {
            int64_t delta = e.timestamp - last_time;
            file.WriteVarint(static_cast<uint64_t>(delta < 0 ? 0 : delta));
            last_time = e.timestamp;
            file.WriteVarint(static_cast<uint64_t>(e.probe_id < 0 ? 0 : e.probe_id));
            file.WriteVarint(static_cast<uint64_t>(e.thread_id < 0 ? 0 : e.thread_id));
            file.WriteVarint(static_cast<uint64_t>(e.stack_id < 0 ? 0 : e.stack_id));
            file.WriteVarint(static_cast<uint64_t>(e.duration_nanos < 0 ? 0 : e.duration_nanos));
            file.WriteVarint(static_cast<uint64_t>(e.payload_idx < 0 ? 0 : e.payload_idx));
            file.WriteVarint(static_cast<uint64_t>(e.control_object_id + 1));
            file.WriteVarint(static_cast<uint64_t>(e.flags));
        }
        if (!file.EndSection(profiler->probe_events_.size())) return fail();
    }

    // ---- Probe Event Split Contexts ----
    //
    // Stored as a parallel array in its own additive section so older snapshot readers can skip it
    // without breaking binary compatibility of kSectionProbeEvents.
    {
        file.BeginSection(kSectionProbeSplits, true);
        file.WriteVarint(profiler->probe_events_.size());
        for (const ProbeEvent& e : profiler->probe_events_) {
            file.WriteVarint(static_cast<uint64_t>(e.split_idx < 0 ? 0 : e.split_idx));
        }
        if (!file.EndSection(profiler->probe_events_.size())) return fail();
    }

    // ---- Control Objects ----
    //
    // Any control object still open at snapshot end (close_nanos == 0) represents an unclosed leak.
    {
        std::lock_guard<std::mutex> lock(profiler->control_mutex_);
        const auto& objects = profiler->control_objects_;
        file.BeginSection(kSectionProbeControlObjects, true);
        file.WriteVarint(objects.size());
        int64_t last_open = 0;
        for (const ControlObject& o : objects) {
            int64_t delta = o.open_nanos - last_open;
            file.WriteVarint(static_cast<uint64_t>(delta < 0 ? 0 : delta));
            last_open = o.open_nanos;
            file.WriteVarint(static_cast<uint64_t>(o.id));
            file.WriteVarint(static_cast<uint64_t>(o.probe_id < 0 ? 0 : o.probe_id));
            file.WriteVarint(static_cast<uint64_t>(o.name_idx < 0 ? 0 : o.name_idx));
            file.WriteVarint(static_cast<uint64_t>(o.close_nanos < 0 ? 0 : o.close_nanos));
            file.WriteVarint(static_cast<uint64_t>(o.open_stack_id + 1));
            file.WriteVarint(static_cast<uint64_t>(o.thread_id + 1));
        }
        if (!file.EndSection(objects.size())) return fail();
    }

    // ---- GC Events ----
    {
        file.BeginSection(kSectionGcEvents, true);
        file.WriteVarint(profiler->gc_events_.size());
        int64_t last_time = 0;
        for (const GcEvent& e : profiler->gc_events_) {
            int64_t delta = e.timestamp - last_time;
            file.WriteVarint(static_cast<uint64_t>(delta < 0 ? 0 : delta));
            last_time = e.timestamp;
            file.WriteVarint(static_cast<uint64_t>(e.duration_nanos < 0 ? 0 : e.duration_nanos));
            file.WriteVarint(static_cast<uint64_t>(e.collector_name_idx));
            file.WriteVarint(static_cast<uint64_t>(e.cause_idx));
            file.WriteVarint(static_cast<uint64_t>(e.heap_used_before));
            file.WriteVarint(static_cast<uint64_t>(e.heap_used_after));
            file.WriteVarint(static_cast<uint64_t>(e.flags));
        }
        if (!file.EndSection(profiler->gc_events_.size())) return fail();
    }

    // ---- Exceptions ----
    //
    // Pre-sort throw sites by descending count with deterministic tie-breakers (class, method, bci)
    // so row ordering and URLs remain stable across loads.
    {
        std::vector<const ExceptionSite*> sites;
        {
            std::lock_guard<std::mutex> lock(profiler->exceptions_mutex_);
            sites.reserve(profiler->exception_sites_.size());
            for (const auto& entry : profiler->exception_sites_) {
                sites.push_back(&entry.second);
            }
        }
        std::sort(sites.begin(), sites.end(),
                  [](const ExceptionSite* a, const ExceptionSite* b) {
                      if (a->count != b->count) return a->count > b->count;
                      if (a->class_id != b->class_id) return a->class_id < b->class_id;
                      if (a->method_idx != b->method_idx) return a->method_idx < b->method_idx;
                      return a->location < b->location;
                  });

        file.BeginSection(kSectionExceptions, true);
        file.WriteVarint(sites.size());
        for (const ExceptionSite* site : sites) {
            file.WriteVarint(static_cast<uint64_t>(site->class_id));
            file.WriteVarint(static_cast<uint64_t>(site->method_idx));
            file.WriteVarint(static_cast<uint64_t>(site->location));
            // Store stack_id + 1 so 0 encodes "no stack".
            file.WriteVarint(static_cast<uint64_t>(site->stack_id + 1));
            file.WriteVarint(static_cast<uint64_t>(site->count));
            file.WriteVarint(static_cast<uint64_t>(site->first_nanos < 0 ? 0 : site->first_nanos));
            file.WriteVarint(static_cast<uint64_t>(site->last_nanos < 0 ? 0 : site->last_nanos));
            file.WriteVarint(static_cast<uint64_t>(site->uncaught_count));
        }
        if (!file.EndSection(sites.size())) return fail();
    }

    // ---- Instrumented Call Tree ----
    //
    // Each record stores exact invocation count and total elapsed nanos for a (thread_id, stack_id)
    // pair referencing nodes in the shared STACKS section.
    {
        std::lock_guard<std::mutex> lock(profiler->instrument_mutex_);
        file.BeginSection(kSectionInstrumentCalls, true);
        file.WriteVarint(profiler->instrument_calls_.size());
        for (const InstrumentCall& call : profiler->instrument_calls_) {
            file.WriteVarint(static_cast<uint64_t>(call.stack_id < 0 ? 0 : call.stack_id));
            // Store thread_id + 1 so 0 encodes "unknown thread" (-1).
            file.WriteVarint(static_cast<uint64_t>(call.thread_id + 1));
            file.WriteVarint(static_cast<uint64_t>(call.invocations));
            file.WriteVarint(static_cast<uint64_t>(call.total_nanos));
        }
        if (!file.EndSection(profiler->instrument_calls_.size())) return fail();
    }

    // ---- Request Trace Spans ----
    //
    // Emitted only when spans were actually recorded so snapshots without request tracing omit this section.
    {
        std::lock_guard<std::mutex> lock(profiler->trace_mutex_);
        if (!profiler->trace_spans_.empty()) {
            file.BeginSection(kSectionTraceSpans, true);
            file.WriteVarint(profiler->trace_spans_.size());
            int64_t last_time = 0;
            std::vector<TraceSpan> sorted_spans = profiler->trace_spans_;
            std::stable_sort(sorted_spans.begin(), sorted_spans.end(),
                             [](const TraceSpan& a, const TraceSpan& b) { return a.timestamp < b.timestamp; });
            for (const TraceSpan& span : sorted_spans) {
                int64_t delta = span.timestamp - last_time;
                file.WriteVarint(static_cast<uint64_t>(delta < 0 ? 0 : delta));
                last_time = span.timestamp;
                // Trace and span IDs are random 64-bit values; span counts are small enough
                // (one per request boundary) that direct varints need no separate deduplication table.
                file.WriteVarint(static_cast<uint64_t>(span.trace_hi));
                file.WriteVarint(static_cast<uint64_t>(span.trace_lo));
                file.WriteVarint(static_cast<uint64_t>(span.span_id));
                file.WriteVarint(static_cast<uint64_t>(span.parent_span_id));
                file.WriteVarint(static_cast<uint64_t>(span.duration_nanos < 0
                                                           ? 0 : span.duration_nanos));
                // Portion of duration spent waiting (already clamped to [0, duration] in RecordTraceSpan).
                file.WriteVarint(static_cast<uint64_t>(span.wait_nanos < 0
                                                           ? 0 : span.wait_nanos));
                // Store thread_id + 1 so 0 encodes "unknown thread" (-1).
                file.WriteVarint(static_cast<uint64_t>(span.thread_id + 1));
                file.WriteVarint(static_cast<uint64_t>(span.name_idx < 0 ? 0 : span.name_idx));
                file.WriteVarint(static_cast<uint64_t>(span.kind));
                file.WriteVarint(static_cast<uint64_t>(span.flags));
            }
            if (!file.EndSection(profiler->trace_spans_.size())) return fail();
        }
    }

    // ---- Bookmarks ----
    {
        file.BeginSection(kSectionBookmarks, true);
        file.WriteVarint(profiler->bookmarks_.size());
        for (const Bookmark& b : profiler->bookmarks_) {
            file.WriteVarint(static_cast<uint64_t>(b.timestamp < 0 ? 0 : b.timestamp));
            file.WriteVarint(static_cast<uint64_t>(b.name_idx));
            file.WriteVarint(static_cast<uint64_t>(b.color));
            file.WriteVarint(static_cast<uint64_t>(b.flags));
        }
        if (!file.EndSection(profiler->bookmarks_.size())) return fail();
    }

    // ---- Thread Dumps ----
    //
    // Layout documented in docs/snapshot-format.md Section 3.18. Each dump nests a thread list
    // and each thread nests held monitors; section element_count records the number of dumps.
    {
        file.BeginSection(kSectionThreadDumps, true);
        file.WriteVarint(profiler->thread_dumps_.size());
        for (const ThreadDump& dump : profiler->thread_dumps_) {
            file.WriteVarint(static_cast<uint64_t>(dump.timestamp < 0 ? 0 : dump.timestamp));
            file.WriteVarint(static_cast<uint64_t>(dump.label_idx));
            file.WriteVarint(static_cast<uint64_t>(dump.flags));
            file.WriteVarint(static_cast<uint64_t>(
                dump.live_virtual_threads < 0 ? 0 : dump.live_virtual_threads));
            file.WriteVarint(dump.entries.size());
            for (const ThreadDumpEntry& e : dump.entries) {
                // Store thread_id + 1 (0 = unregistered pre-existing thread) and stack_id + 1
                // (0 = no Java frames, distinguishing empty stacks from stack tree node 0).
                file.WriteVarint(static_cast<uint64_t>(e.thread_id + 1));
                file.WriteVarint(static_cast<uint64_t>(e.stack_id + 1));
                file.WriteVarint(static_cast<uint64_t>(e.state < 0 ? 0 : e.state));
                file.WriteVarint(static_cast<uint64_t>(e.flags));
                file.WriteVarint(static_cast<uint64_t>(e.wait_object));
                file.WriteVarint(static_cast<uint64_t>(e.wait_class + 1));
                file.WriteVarint(static_cast<uint64_t>(e.wait_owner + 1));
                file.WriteVarint(e.held.size());
                for (const auto& lock : e.held) {
                    file.WriteVarint(static_cast<uint64_t>(lock.first));
                    file.WriteVarint(static_cast<uint64_t>(lock.second + 1));
                }
            }
        }
        if (!file.EndSection(profiler->thread_dumps_.size())) return fail();
    }

    // ---- Heap Graph Data ----
    uint32_t flags = 0;
    if (profiler->heap_.valid) {
        flags |= 1;

        // Object and reference sections use uncompressed fixed-size records for direct mmap random access.
        file.BeginSection(kSectionHeapObjects, false);
        file.WriteU64(profiler->heap_.objects.size());
        file.WriteU32(24);  // Record stride in bytes
        file.WriteU32(0);
        for (const auto& obj : profiler->heap_.objects) {
            file.WriteU32(obj.class_id);
            file.WriteU32(obj.shallow_size);
            file.WriteU64(obj.ref_start);
            file.WriteU32(obj.ref_count);
            file.WriteU32(obj.flags);
        }
        if (!file.EndSection(profiler->heap_.objects.size())) return fail();

        file.BeginSection(kSectionHeapRefs, false);
        file.WriteU64(profiler->heap_.refs.size());
        file.WriteU32(8);
        file.WriteU32(0);
        for (const auto& ref : profiler->heap_.refs) {
            file.WriteU32(ref.target_id);
            file.WriteU32(ref.kind_and_name);
        }
        if (!file.EndSection(profiler->heap_.refs.size())) return fail();

        file.BeginSection(kSectionHeapRoots, true);
        file.WriteVarint(profiler->heap_.roots.size());
        for (const auto& root : profiler->heap_.roots) {
            file.WriteVarint(root.object_id);
            file.WriteVarint(root.root_type);
            file.WriteVarint(static_cast<uint64_t>(root.thread_id + 1));
            file.WriteVarint(static_cast<uint64_t>(root.stack_id + 1));
        }
        if (!file.EndSection(profiler->heap_.roots.size())) return fail();

        // Sparse primitive/value payloads: fixed-width uncompressed records for mmap binary search.
        if (profiler->heap_.primitives.size() > 0) {
            file.BeginSection(kSectionHeapPrimitives, false);
            file.WriteU64(profiler->heap_.primitives.size());
            file.WriteU32(16);  // Record stride in bytes
            file.WriteU32(0);
            for (const auto& p : profiler->heap_.primitives) {
                file.WriteU32(p.object_id);
                file.WriteU32(p.value);
                file.WriteU64(p.hash);
            }
            if (!file.EndSection(profiler->heap_.primitives.size())) return fail();
        }

        if (!string_samples.empty()) {
            file.BeginSection(kSectionHeapStringSamples, true);
            file.WriteVarint(string_samples.size());
            for (const auto& sample : string_samples) {
                // Write uniform 64-bit hashes as fixed-width uint64 (cheaper than 9-10 byte varints).
                file.WriteU64(sample.first);
                file.WriteVarint(static_cast<uint64_t>(sample.second));
            }
            if (!file.EndSection(string_samples.size())) return fail();
        }
    }

    // Set header flag bit 1 whenever events or virtual threads were dropped due to buffer overflow
    // or retention caps; META breaks down the exact cause and drop counts.
    if (profiler->dropped_events_.load(std::memory_order_relaxed) > 0 ||
        profiler->events_dropped_by_limit_ > 0 || profiler->threads_.VirtualOverflowCount() > 0) {
        flags |= 2;
    }

    for (size_t i = 0; i < cpu_recording_payloads.size(); ++i) {
        const auto& payload = cpu_recording_payloads[i];
        if (payload.empty()) continue;
        file.BeginSection(27 + static_cast<int>(i), true);
        file.WriteRaw(payload.data(), payload.size());
        if (!file.EndSection(1)) return fail();
    }
    if (!file.Finish(profiler->start_wall_millis_, profiler->base_nanos_, flags)) {
        return fail();
    }
    file.Close();
    return true;
}

}  // namespace vlx
