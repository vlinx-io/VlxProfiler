#include <algorithm>
#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <iterator>
#include <string>
#include <unordered_map>
#include <unordered_set>
#include <utility>
#include <vector>

#if defined(VLX_WINDOWS)
#define NOMINMAX
#define WIN32_LEAN_AND_MEAN
#include <windows.h>

#include <psapi.h>
#else
#include <unistd.h>
#endif

#if defined(__APPLE__)
#include <mach/mach.h>
#endif

#include "collectors.h"
#include "heap_spill.h"
#include "log.h"
#include "options.h"
#include "profiler.h"

namespace vlx {
namespace {

// Returns current process physical memory (RSS) in bytes to monitor memory growth across repeated heap dumps.
uint64_t ProcessRssBytes() {
#if defined(__APPLE__)
    mach_task_basic_info_data_t info;
    mach_msg_type_number_t count = MACH_TASK_BASIC_INFO_COUNT;
    if (task_info(mach_task_self(), MACH_TASK_BASIC_INFO, reinterpret_cast<task_info_t>(&info),
                  &count) != KERN_SUCCESS) {
        return 0;
    }
    return static_cast<uint64_t>(info.resident_size);
#elif defined(__linux__)
    std::FILE* f = std::fopen("/proc/self/statm", "r");
    if (f == nullptr) return 0;
    unsigned long long total = 0, resident = 0;
    int matched = std::fscanf(f, "%llu %llu", &total, &resident);
    std::fclose(f);
    if (matched != 2) return 0;
    return static_cast<uint64_t>(resident) * static_cast<uint64_t>(::getpagesize());
#elif defined(VLX_WINDOWS)
    // WorkingSetSize is the Windows equivalent of RSS. Use the K32-prefixed entry point exported
    // directly by kernel32.dll to avoid linking psapi.lib.
    PROCESS_MEMORY_COUNTERS counters;
    std::memset(&counters, 0, sizeof(counters));
    counters.cb = sizeof(counters);
    if (!::K32GetProcessMemoryInfo(::GetCurrentProcess(), &counters, sizeof(counters))) return 0;
    return static_cast<uint64_t>(counters.WorkingSetSize);
#else
    return 0;
#endif
}

// JVMTI object tag layout.
//
// JVMTI attaches a user-defined 64-bit jlong tag to each heap object. Because java.lang.Class
// instances are themselves heap objects, they must serve both as type descriptors for instances
// and as ordinary heap objects in the object graph. We partition the tag space into two ranges:
// low values for class IDs, and values >= kObjectTagBase for ordinary object IDs.
constexpr jlong kObjectTagBase = 0x100000000LL;

// Heap mark bit in the JVMTI tag.
//
// Mark Heap identifies objects allocated after a baseline mark, requiring object identity to
// persist across heap traversals. Object IDs are reassigned on every dump, so only the JVMTI tag
// survives across runs, sharing the same 64-bit jlong with per-dump object numbering:
//
//   Classes          [1, 2^31]      class_id (jint) + 1, well below 2^32
//   Ordinary objects [2^32, 2^33)   kObjectTagBase + uint32 object_id
//
// Object numbering uses at most bits 0..32, leaving bits 33..62 unused (bit 63 is avoided to keep
// tags non-negative). We store the baseline mark in bit 62 (kMarkBit): traversal callbacks strip
// kMarkBit when reading IDs and preserve it when assigning or clearing per-dump tags.
constexpr jlong kMarkBit = 0x4000000000000000LL;

// Object record flag bits matching the HEAP_OBJECTS section in docs/snapshot-format.md:
// bit 0 = GC root, bit 1 = pre-existing ("old") object at Mark Heap time, bit 2 = Class object.
constexpr uint32_t kFlagGcRoot = 1;
constexpr uint32_t kFlagOld = 2;
constexpr uint32_t kFlagClass = 4;

// Reference kind codes matching REF_* in docs/snapshot-format.md. Only instance and static field
// edges carry a field index; array elements, class references, constant pool slots, etc. do not.
constexpr uint32_t kRefKindField = 0;
constexpr uint32_t kRefKindStaticField = 2;

// Memory budget during heap traversal. Defaults to 64 MB; override via VLX_HEAP_SPILL_BUDGET
// using byte-size syntax such as "128m".
constexpr int64_t kDefaultSpillBudget = 64 * 1024 * 1024;
constexpr int64_t kMinSpillBudget = 8 * 1024 * 1024;

int64_t SpillBudgetBytes() {
    const char* raw = std::getenv("VLX_HEAP_SPILL_BUDGET");
    if (raw == nullptr || *raw == '\0') return kDefaultSpillBudget;
    int64_t bytes = 0;
    if (!ParseByteSize(raw, &bytes) || bytes < kMinSpillBudget) {
        VLX_WARN("Invalid VLX_HEAP_SPILL_BUDGET value '%s' (minimum 8m); using default 64m", raw);
        return kDefaultSpillBudget;
    }
    return bytes;
}

struct DumpContext {
    Profiler* profiler = nullptr;
    HeapSnapshotData* out = nullptr;

    // Next object ID to assign.
    uint32_t next_object_id = 0;
    // Maps class tag -> object_id when a Class object is visited as a regular heap object.
    std::unordered_map<jlong, uint32_t> class_tag_to_object;
    // Per-object class ID, shallow size, and flags indexed by object_id.
    std::vector<uint32_t> object_class;
    std::vector<uint32_t> object_size;
    std::vector<uint32_t> object_flags;

    // Reference edges stream directly into spill storage rather than accumulating in memory.
    RefSpillStore* refs = nullptr;
    int64_t class_count = 0;
    int64_t skipped_refs = 0;

    // ---- Populated only when heap.primitives is enabled ----

    bool want_primitives = false;
    // Per-object primitive summary indexed by object_id: array length, String char length,
    // or collection size. kNoPrimitive marks objects without primitive value data (distinct from 0,
    // since zero-length arrays and empty collections must be recorded).
    std::vector<uint32_t> object_value;
    // Per-object String content hash indexed by object_id; 0 for non-String objects.
    std::vector<uint64_t> object_hash;
    // Maps class_id -> flattened JVMTI field index of the collection's size field, precomputed before traversal.
    std::unordered_map<uint32_t, jint> size_field_index;
    // Candidate duplicate String samples collected during traversal: content_hash -> (approx_hits, utf8_text).
    // Approximate hit counts only guide eviction when full; final ranking uses exact post-traversal counts.
    std::unordered_map<uint64_t, std::pair<uint32_t, std::string>> string_candidates;
    // Maximum entries in string_candidates; sized well above the final sample limit so singletons can be evicted.
    size_t candidate_limit = 0;
    // True if string_candidates overflowed at least once, meaning some string texts may not have been retained.
    bool candidates_overflowed = false;
    int64_t string_count = 0;
    int64_t array_count = 0;
    int64_t collection_count = 0;
};

// Strips kMarkBit from a JVMTI tag to extract the raw class/object ID. Centralized here so no
// callback accidentally reads kMarkBit as an astronomical object ID.
inline jlong TagValue(jlong tag) { return tag & ~kMarkBit; }

// Sentinel in object_value indicating "no primitive summary for this object". Uses UINT32_MAX,
// which no Java array length, String length, or collection size (all signed 32-bit ints) can reach.
constexpr uint32_t kNoPrimitive = 0xFFFFFFFFu;

// Maximum String text samples retained in the snapshot. Defaults to 4096; override via VLX_HEAP_STRING_SAMPLES.
constexpr size_t kDefaultStringSampleLimit = 4096;
// Strings longer than this byte limit are excluded from text samples; duplicate strings of interest
// are typically short (status codes, class names, URL templates).
constexpr size_t kStringSampleMaxBytes = 256;

size_t StringSampleLimit() {
    const char* raw = std::getenv("VLX_HEAP_STRING_SAMPLES");
    if (raw == nullptr || *raw == '\0') return kDefaultStringSampleLimit;
    long long n = std::strtoll(raw, nullptr, 10);
    if (n < 0 || n > 1000000) {
        VLX_WARN("Invalid VLX_HEAP_STRING_SAMPLES value '%s' (valid range 0..1000000); using default %zu",
                 raw, kDefaultStringSampleLimit);
        return kDefaultStringSampleLimit;
    }
    return static_cast<size_t>(n);
}

// 64-bit FNV-1a over UTF-16 code units.
//
// We use 64-bit FNV-1a instead of 32-bit java.lang.String.hashCode() because 100M strings would
// inevitably suffer tens of thousands of 32-bit collisions, falsely reporting distinct strings as duplicates.
uint64_t HashChars(const jchar* value, jint length) {
    uint64_t hash = 1469598103934665603ULL;
    for (jint i = 0; i < length; i++) {
        uint16_t c = static_cast<uint16_t>(value[i]);
        hash = (hash ^ static_cast<uint8_t>(c & 0xFF)) * 1099511628211ULL;
        hash = (hash ^ static_cast<uint8_t>(c >> 8)) * 1099511628211ULL;
    }
    return hash;
}

// Encodes UTF-16 code units as UTF-8 for storing string sample text in the string table.
// Unpaired or split surrogates encode individually as 3-byte sequences, which is acceptable for
// human-readable duplicate string previews.
std::string Utf8Of(const jchar* value, jint length) {
    std::string out;
    out.reserve(static_cast<size_t>(length));
    for (jint i = 0; i < length; i++) {
        uint32_t c = static_cast<uint16_t>(value[i]);
        if (c < 0x80) {
            out.push_back(static_cast<char>(c));
        } else if (c < 0x800) {
            out.push_back(static_cast<char>(0xC0 | (c >> 6)));
            out.push_back(static_cast<char>(0x80 | (c & 0x3F)));
        } else {
            out.push_back(static_cast<char>(0xE0 | (c >> 12)));
            out.push_back(static_cast<char>(0x80 | ((c >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (c & 0x3F)));
        }
        if (out.size() > kStringSampleMaxBytes) break;
    }
    return out;
}

uint32_t EnsureObjectRecord(DumpContext* ctx, jlong* tag_ptr, jlong class_tag, jlong size) {
    // Preserve kMarkBit when writing back a newly assigned object tag so the baseline heap mark
    // survives across the entire traversal.
    const jlong mark = *tag_ptr & kMarkBit;
    jlong tag = TagValue(*tag_ptr);
    uint32_t object_id;

    if (tag == 0) {
        // First encounter with this object; assign a new object_id.
        object_id = ctx->next_object_id++;
        *tag_ptr = mark | (kObjectTagBase + object_id);
    } else if (tag >= kObjectTagBase) {
        return static_cast<uint32_t>(tag - kObjectTagBase);
    } else {
        // Low-range tag denotes a java.lang.Class object pre-tagged before traversal.
        auto it = ctx->class_tag_to_object.find(tag);
        if (it != ctx->class_tag_to_object.end()) {
            return it->second;
        }
        object_id = ctx->next_object_id++;
        ctx->class_tag_to_object.emplace(tag, object_id);
    }

    if (object_id >= ctx->object_class.size()) {
        size_t new_size = object_id + 1;
        // Grow capacity geometrically to avoid per-element reallocation overhead on tens of millions of objects.
        if (new_size < ctx->object_class.capacity()) {
            ctx->object_class.resize(new_size);
            ctx->object_size.resize(new_size);
            ctx->object_flags.resize(new_size);
        } else {
            size_t reserve = std::max<size_t>(new_size * 2, 1024);
            ctx->object_class.reserve(reserve);
            ctx->object_size.reserve(reserve);
            ctx->object_flags.reserve(reserve);
            ctx->object_class.resize(new_size);
            ctx->object_size.resize(new_size);
            ctx->object_flags.resize(new_size);
        }
        if (ctx->want_primitives) {
            // Initialize newly grown slots with kNoPrimitive rather than 0, otherwise every heap
            // object would be misinterpreted as a zero-length array/collection.
            ctx->object_value.resize(new_size, kNoPrimitive);
            ctx->object_hash.resize(new_size, 0);
        }
    }

    uint32_t class_id = 0;
    // Class objects may also carry kMarkBit; strip it before extracting class_id.
    const jlong class_tag_value = TagValue(class_tag);
    if (class_tag_value > 0 && class_tag_value < kObjectTagBase) {
        class_id = static_cast<uint32_t>(class_tag_value - 1);
    }
    ctx->object_class[object_id] = class_id;
    ctx->object_size[object_id] = static_cast<uint32_t>(size > 0xFFFFFFFFLL ? 0xFFFFFFFFLL : size);
    if (tag != 0 && tag < kObjectTagBase) {
        ctx->object_flags[object_id] |= kFlagClass;
    }
    if (mark != 0) {
        // Object already existed when Mark Heap was invoked; unmarked objects are newly allocated.
        ctx->object_flags[object_id] |= kFlagOld;
    }
    return object_id;
}

// Invoked by FollowReferences for every reference edge while the target JVM is paused at a safepoint.
// Must remain fast: no locks, no JVMTI calls, and no synchronous disk I/O. Edges append 12-byte
// records to an in-memory block; full blocks hand off to a background spill thread.
jint JNICALL HeapReferenceCallback(jvmtiHeapReferenceKind reference_kind,
                                   const jvmtiHeapReferenceInfo* reference_info, jlong class_tag,
                                   jlong referrer_class_tag, jlong size, jlong* tag_ptr,
                                   jlong* referrer_tag_ptr, jint length, void* user_data) {
    auto* ctx = static_cast<DumpContext*>(user_data);
    if (tag_ptr == nullptr) return JVMTI_VISIT_OBJECTS;

    uint32_t target_id = EnsureObjectRecord(ctx, tag_ptr, class_tag, size);

    // Array length is passed directly by JVMTI (length >= 0 for arrays, -1 otherwise), avoiding
    // a separate heap pass or fragile shallow-size arithmetic that depends on compressed oops layout.
    if (ctx->want_primitives && length >= 0 && ctx->object_value[target_id] == kNoPrimitive) {
        ctx->object_value[target_id] = static_cast<uint32_t>(length);
        ctx->array_count++;
    }

    if (referrer_tag_ptr == nullptr) {
        // Null referrer indicates a GC root reference.
        uint32_t root_type = 0;
        switch (reference_kind) {
            case JVMTI_HEAP_REFERENCE_JNI_GLOBAL: root_type = 1; break;
            case JVMTI_HEAP_REFERENCE_JNI_LOCAL: root_type = 2; break;
            case JVMTI_HEAP_REFERENCE_STACK_LOCAL: root_type = 3; break;
            case JVMTI_HEAP_REFERENCE_SYSTEM_CLASS: root_type = 5; break;
            case JVMTI_HEAP_REFERENCE_MONITOR: root_type = 7; break;
            case JVMTI_HEAP_REFERENCE_THREAD: root_type = 8; break;
            default: root_type = 0; break;
        }
        HeapSnapshotData::RootRecord root;
        root.object_id = target_id;
        root.root_type = root_type;
        root.thread_id = -1;
        root.stack_id = -1;
        ctx->out->roots.push_back(root);
        ctx->object_flags[target_id] |= kFlagGcRoot;
        return JVMTI_VISIT_OBJECTS;
    }

    uint32_t src_id = EnsureObjectRecord(ctx, referrer_tag_ptr, referrer_class_tag, 0);

    uint32_t kind = 0;
    uint32_t name_idx = 0;
    switch (reference_kind) {
        case JVMTI_HEAP_REFERENCE_FIELD: kind = kRefKindField; break;
        case JVMTI_HEAP_REFERENCE_ARRAY_ELEMENT: kind = 1; break;
        case JVMTI_HEAP_REFERENCE_STATIC_FIELD: kind = kRefKindStaticField; break;
        case JVMTI_HEAP_REFERENCE_CLASS: kind = 3; break;
        case JVMTI_HEAP_REFERENCE_CLASS_LOADER: kind = 4; break;
        case JVMTI_HEAP_REFERENCE_SIGNERS: kind = 5; break;
        case JVMTI_HEAP_REFERENCE_PROTECTION_DOMAIN: kind = 6; break;
        case JVMTI_HEAP_REFERENCE_INTERFACE: kind = 7; break;
        case JVMTI_HEAP_REFERENCE_SUPERCLASS: kind = 8; break;
        case JVMTI_HEAP_REFERENCE_CONSTANT_POOL: kind = 9; break;
        default: kind = 0; break;
    }

    // Resolving field names requires calling JVMTI on the declaring class, which is unsafe inside
    // FollowReferences. Store the raw JVMTI field index in the upper 24 bits for now; FieldNameResolver
    // replaces it with a StringTable index after JVM execution resumes.
    if (reference_info != nullptr &&
        (reference_kind == JVMTI_HEAP_REFERENCE_FIELD ||
         reference_kind == JVMTI_HEAP_REFERENCE_STATIC_FIELD)) {
        name_idx = static_cast<uint32_t>(reference_info->field.index) & 0xFFFFFF;
    }

    // Low 8 bits: reference kind (low 5 bits kind, high 3 bits strength); upper 24 bits: field index / name_idx.
    // Matches docs/snapshot-format.md and the Java snapshot reader.
    ctx->refs->Append(src_id, target_id, ((name_idx & 0xFFFFFF) << 8) | (kind & 0xFF));

    return JVMTI_VISIT_OBJECTS;
}

// Invoked once per java.lang.String instance with its UTF-16 contents while the JVM is paused.
//
// Records content hash and char length for every String, while keeping bounded UTF-8 text samples
// only for top duplicate candidates (up to kDefaultStringSampleLimit / VLX_HEAP_STRING_SAMPLES).
jint JNICALL StringPrimitiveCallback(jlong class_tag, jlong size, jlong* tag_ptr,
                                     const jchar* value, jint value_length, void* user_data) {
    auto* ctx = static_cast<DumpContext*>(user_data);
    if (tag_ptr == nullptr || value == nullptr || value_length < 0) return JVMTI_VISIT_OBJECTS;

    uint32_t id = EnsureObjectRecord(ctx, tag_ptr, class_tag, size);
    uint64_t hash = HashChars(value, value_length);
    ctx->object_value[id] = static_cast<uint32_t>(value_length);
    ctx->object_hash[id] = hash;
    ctx->string_count++;

    // Retain candidate sample texts: increment hit count if seen, or insert while capacity permits.
    //
    // When candidate_limit is reached, evict entries seen only once. High-frequency duplicates
    // accumulate count > 1 and survive eviction, whereas singletons do not need sample text for
    // duplicate-string inspections.
    auto& candidates = ctx->string_candidates;
    auto found = candidates.find(hash);
    if (found != candidates.end()) {
        found->second.first++;
    } else if (value_length >= 0
               && static_cast<size_t>(value_length) <= kStringSampleMaxBytes) {
        if (candidates.size() >= ctx->candidate_limit) {
            ctx->candidates_overflowed = true;
            for (auto it = candidates.begin(); it != candidates.end();) {
                it = it->second.first <= 1 ? candidates.erase(it) : std::next(it);
            }
        }
        if (candidates.size() < ctx->candidate_limit) {
            std::string text = Utf8Of(value, value_length);
            candidates.emplace(hash, std::make_pair(1u, std::move(text)));
        }
    }
    return JVMTI_VISIT_OBJECTS;
}

// Invoked for every primitive field on every heap object while the JVM is paused.
//
// Because this fires at very high volume across all int/long/boolean fields on the heap, exit
// immediately on the cheapest checks unless the object belongs to a tracked collection class.
jint JNICALL PrimitiveFieldCallback(jvmtiHeapReferenceKind reference_kind,
                                    const jvmtiHeapReferenceInfo* reference_info,
                                    jlong object_class_tag, jlong* object_tag_ptr, jvalue value,
                                    jvmtiPrimitiveType value_type, void* user_data) {
    auto* ctx = static_cast<DumpContext*>(user_data);
    if (object_tag_ptr == nullptr || reference_info == nullptr) return JVMTI_VISIT_OBJECTS;
    if (reference_kind != JVMTI_HEAP_REFERENCE_FIELD) return JVMTI_VISIT_OBJECTS;
    if (value_type != JVMTI_PRIMITIVE_TYPE_INT) return JVMTI_VISIT_OBJECTS;
    // Both class and object tags may carry kMarkBit; strip it before range checks.
    const jlong class_tag_value = TagValue(object_class_tag);
    if (class_tag_value <= 0 || class_tag_value >= kObjectTagBase) return JVMTI_VISIT_OBJECTS;

    uint32_t class_id = static_cast<uint32_t>(class_tag_value - 1);
    auto it = ctx->size_field_index.find(class_id);
    if (it == ctx->size_field_index.end() || it->second != reference_info->field.index) {
        return JVMTI_VISIT_OBJECTS;
    }
    jlong tag = TagValue(*object_tag_ptr);
    if (tag < kObjectTagBase) {
        // Object has not yet been visited by HeapReferenceCallback, so its shallow size is unknown.
        // Skip rather than creating a bogus 0-byte object record.
        return JVMTI_VISIT_OBJECTS;
    }
    uint32_t id = static_cast<uint32_t>(tag - kObjectTagBase);
    if (id < ctx->object_value.size() && value.i >= 0) {
        ctx->object_value[id] = static_cast<uint32_t>(value.i);
        ctx->collection_count++;
    }
    return JVMTI_VISIT_OBJECTS;
}

// Known collection classes whose element count resides directly in a single int field.
//
// Excludes collections whose size is computed across multiple fields (e.g., ArrayDeque head/tail,
// ConcurrentHashMap baseCount/counterCells) rather than reporting inaccurate numbers.
// HashSet is also omitted because it delegates to an internal HashMap that inspections follow directly.
struct SizeField {
    const char* class_name;
    const char* field_name;
};

constexpr SizeField kSizeFields[] = {
    {"java/util/ArrayList", "size"},
    {"java/util/LinkedList", "size"},
    {"java/util/HashMap", "size"},
    {"java/util/LinkedHashMap", "size"},
    {"java/util/TreeMap", "size"},
    {"java/util/IdentityHashMap", "size"},
    {"java/util/WeakHashMap", "size"},
    {"java/util/PriorityQueue", "size"},
    {"java/util/Vector", "elementCount"},
    {"java/util/Hashtable", "count"},
};

// One slot in a class's flattened JVMTI field index table.
struct FlatField {
    std::string name;
    // First character of the JVM field descriptor: 'L' and '[' are object/array references;
    // others are primitives. Used as a sanity check: JVMTI only reports reference edges on
    // reference fields, so landing on a primitive slot indicates a field-order mismatch.
    char signature_first = 0;
};

// Counts total fields declared across all interfaces implemented by a class hierarchy, or -1 on error.
//
// JVMTI's flattened field numbering places interface fields first (each interface constant shifts
// class field indices forward by 1; fieldless interfaces like Serializable take 0 slots; superinterfaces
// and superclass interfaces are counted once via deduplication).
//
// `chain` is the class's inheritance chain prebuilt by the caller.
jint InterfaceFieldCount(jvmtiEnv* jvmti, JNIEnv* jni, const std::vector<jclass>& chain) {
    std::vector<jclass> pending;
    std::unordered_set<std::string> seen;
    bool failed = false;

    // Enqueue direct interfaces implemented by klass for traversal.
    auto collect = [&](jclass klass) {
        jint count = 0;
        jclass* interfaces = nullptr;
        if (jvmti->GetImplementedInterfaces(klass, &count, &interfaces) != JVMTI_ERROR_NONE) {
            failed = true;
            return;
        }
        for (jint i = 0; i < count; i++) {
            pending.push_back(interfaces[i]);
        }
        jvmti->Deallocate(reinterpret_cast<unsigned char*>(interfaces));
    };

    for (jclass klass : chain) {
        collect(klass);
    }

    jint total = 0;
    while (!pending.empty()) {
        jclass interface_class = pending.back();
        pending.pop_back();

        char* signature = nullptr;
        std::string key;
        if (jvmti->GetClassSignature(interface_class, &signature, nullptr) == JVMTI_ERROR_NONE
            && signature != nullptr) {
            key.assign(signature);
        } else {
            // Cannot deduplicate an interface without its signature; abort to avoid shifted field names.
            failed = true;
        }
        jvmti->Deallocate(reinterpret_cast<unsigned char*>(signature));

        if (key.empty() || !seen.insert(key).second) {
            jni->DeleteLocalRef(interface_class);
            continue;
        }
        jint field_count = 0;
        jfieldID* ids = nullptr;
        if (jvmti->GetClassFields(interface_class, &field_count, &ids) == JVMTI_ERROR_NONE) {
            total += field_count;
            jvmti->Deallocate(reinterpret_cast<unsigned char*>(ids));
        } else {
            failed = true;
        }
        collect(interface_class);
        jni->DeleteLocalRef(interface_class);
    }
    for (jclass leftover : pending) {
        jni->DeleteLocalRef(leftover);
    }
    return failed ? -1 : total;
}

// Builds a class's flattened field table matching JVMTI's field index order (index == slot).
// Returns an empty vector if complete field metadata cannot be obtained.
//
// JVMTI orders slots in three segments: (1) fields from all implemented interfaces (reserved as
// empty slots since interface constants are static fields on the interface Class object itself),
// followed by (2) superclass fields from java.lang.Object down to (3) klass's own declared fields
// in GetClassFields order.
//
// Shared by both pre-traversal collection size-field lookup and post-traversal reference edge
// field-name resolution so field indices are guaranteed consistent.
std::vector<FlatField> FlattenFields(jvmtiEnv* jvmti, JNIEnv* jni, jclass klass,
                                     jint* interface_slots = nullptr) {
    std::vector<jclass> chain;
    jclass current = static_cast<jclass>(jni->NewLocalRef(klass));
    while (current != nullptr) {
        chain.push_back(current);
        jclass super = jni->GetSuperclass(current);
        current = super;
        if (chain.size() > 64) {
            // Guard against abnormal hierarchy depth; release `current` before breaking since it is not in `chain`.
            if (current != nullptr) jni->DeleteLocalRef(current);
            break;
        }
    }

    std::vector<FlatField> fields;
    jint reserved = InterfaceFieldCount(jvmti, jni, chain);
    bool complete = reserved >= 0;
    if (complete) {
        fields.resize(static_cast<size_t>(reserved));
    }
    if (interface_slots != nullptr) *interface_slots = complete ? reserved : 0;
    // Walk from highest ancestor down to klass
    for (size_t level = complete ? chain.size() : 0; level-- > 0;) {
        jint field_count = 0;
        jfieldID* ids = nullptr;
        if (jvmti->GetClassFields(chain[level], &field_count, &ids) != JVMTI_ERROR_NONE) {
            // Missing any level would shift all subsequent field indices; discard the entire table.
            complete = false;
            break;
        }
        for (jint i = 0; i < field_count; i++) {
            char* name = nullptr;
            char* signature = nullptr;
            FlatField field;
            if (jvmti->GetFieldName(chain[level], ids[i], &name, &signature, nullptr)
                == JVMTI_ERROR_NONE) {
                if (name != nullptr) field.name.assign(name);
                if (signature != nullptr) field.signature_first = signature[0];
            }
            jvmti->Deallocate(reinterpret_cast<unsigned char*>(name));
            jvmti->Deallocate(reinterpret_cast<unsigned char*>(signature));
            // Keep placeholder slot even if GetFieldName failed so subsequent indices stay aligned.
            fields.push_back(std::move(field));
        }
        jvmti->Deallocate(reinterpret_cast<unsigned char*>(ids));
    }
    for (jclass c : chain) {
        jni->DeleteLocalRef(c);
    }
    if (!complete) fields.clear();
    return fields;
}

// Returns the flattened JVMTI field index of `wanted` on `klass`, or -1 if not found.
//
// Searches from most-derived class upward so shadowed fields resolve to the subclass declaration
// while inherited fields (such as HashMap.size on LinkedHashMap) are also found.
jint FlattenedFieldIndex(jvmtiEnv* jvmti, JNIEnv* jni, jclass klass, const char* wanted) {
    std::vector<FlatField> fields = FlattenFields(jvmti, jni, klass);
    for (size_t i = fields.size(); i-- > 0;) {
        if (fields[i].name == wanted) return static_cast<jint>(i);
    }
    return -1;
}

// Resolves raw JVMTI field indices on reference edges into StringTable indices after heap traversal.
//
// Field names cannot be queried via JVMTI during the safepoint callback, so raw 24-bit field indices
// are recorded during traversal and translated here once JVM execution has resumed.
//
// Field tables are cached per class so JVMTI queries scale with loaded classes rather than edge count.
class FieldNameResolver {
public:
    FieldNameResolver(jvmtiEnv* jvmti, JNIEnv* jni, Profiler* profiler)
            : jvmti_(jvmti), jni_(jni), profiler_(profiler) {
        // Reference edges store class_id rather than jclass. Classes still carry their pre-traversal
        // tags (ClearAllTags runs at the very end), allowing us to map class_id -> jclass.
        jint count = 0;
        jclass* classes = nullptr;
        if (jvmti->GetLoadedClasses(&count, &classes) != JVMTI_ERROR_NONE) {
            VLX_WARN("%s", "Failed to get loaded classes; reference edges in this heap snapshot will omit field names");
            return;
        }
        for (jint i = 0; i < count; i++) {
            jlong tag = 0;
            jlong value = 0;
            if (jvmti->GetTag(classes[i], &tag) == JVMTI_ERROR_NONE) {
                value = tag & ~kMarkBit;
            }
            if (value > 0 && value < kObjectTagBase) {
                uint32_t class_id = static_cast<uint32_t>(value - 1);
                if (class_id >= class_objects_.size()) {
                    class_objects_.resize(class_id + 1, nullptr);
                }
                // Retain this local ref until destruction for lazy field-table lookups.
                class_objects_[class_id] = classes[i];
                continue;
            }
            jni->DeleteLocalRef(classes[i]);
        }
        jvmti->Deallocate(reinterpret_cast<unsigned char*>(classes));
        ready_ = true;
    }

    ~FieldNameResolver() {
        for (jclass klass : class_objects_) {
            if (klass != nullptr) jni_->DeleteLocalRef(klass);
        }
    }

    FieldNameResolver(const FieldNameResolver&) = delete;
    FieldNameResolver& operator=(const FieldNameResolver&) = delete;

    // True if loaded classes were indexed; when false, readers know field names were not recorded.
    bool ready() const { return ready_; }

    /**
     * Resolves (class_id, field_index) to a StringTable index, or 0 ("") if unavailable.
     *
     * @param class_id Owning class ID (referrer's class for instance fields, represented class for static fields).
     */
    int32_t Resolve(uint32_t class_id, uint32_t field_index) {
        if (!ready_) return 0;
        Table& table = TableFor(class_id);
        if (!table.trusted) return 0;
        if (field_index >= table.name_idx.size()) {
            Distrust(class_id, &table, "field index exceeds class field table size");
            return 0;
        }
        if (field_index < static_cast<uint32_t>(table.interface_slots)) {
            // Slot belongs to an interface constant; leave unnamed without invalidating the class's
            // field table.
            unnamed_++;
            return 0;
        }
        if (!table.is_reference[field_index]) {
            // JVMTI only reports reference edges on reference fields; hitting a primitive slot
            // means our flattened layout disagrees with the JVM.
            Distrust(class_id, &table, "field index points to a primitive field");
            return 0;
        }
        int32_t name_idx = table.name_idx[field_index];
        if (name_idx > 0) {
            resolved_++;
        } else {
            unnamed_++;
        }
        return name_idx;
    }

    int64_t resolved() const { return resolved_; }
    int64_t unnamed() const { return unnamed_; }
    int64_t distrusted_classes() const { return distrusted_classes_; }

private:
    struct Table {
        // StringTable index for each field slot (0 = unnamed).
        std::vector<int32_t> name_idx;
        // True if the slot's descriptor is an object or array reference.
        std::vector<bool> is_reference;
        // Number of leading slots reserved for interface fields; see FlattenFields.
        jint interface_slots = 0;
        // Set to false as soon as any mismatch is detected so we leave edges unnamed rather than
        // attaching wrong field names.
        bool trusted = true;
    };

    Table& TableFor(uint32_t class_id) {
        auto it = tables_.find(class_id);
        if (it != tables_.end()) return it->second;

        Table table;
        jclass klass = class_id < class_objects_.size() ? class_objects_[class_id] : nullptr;
        if (klass == nullptr) {
            // Class was unloaded after traversal or never tagged; mark untrusted so lookups return 0.
            table.trusted = false;
        } else {
            std::vector<FlatField> fields = FlattenFields(jvmti_, jni_, klass,
                                                          &table.interface_slots);
            if (fields.empty()) {
                // Incomplete field hierarchy would shift indices; mark untrusted.
                table.trusted = false;
            }
            table.name_idx.reserve(fields.size());
            table.is_reference.reserve(fields.size());
            for (const FlatField& field : fields) {
                const bool is_ref = field.signature_first == 'L' || field.signature_first == '[';
                int32_t name_idx = 0;
                // Only reference field names appear on edges; skip interning primitive field names.
                if (is_ref && !field.name.empty()) {
                    int32_t interned = profiler_->strings().Intern(field.name);
                    // Edge format packs name_idx into 24 bits; treat overflow as unnamed rather than
                    // truncating into an unrelated StringTable entry.
                    name_idx = (interned > 0 && interned <= 0xFFFFFF) ? interned : 0;
                }
                table.name_idx.push_back(name_idx);
                table.is_reference.push_back(is_ref);
            }
        }
        return tables_.emplace(class_id, std::move(table)).first->second;
    }

    void Distrust(uint32_t class_id, Table* table, const char* reason) {
        table->trusted = false;
        distrusted_classes_++;
        VLX_WARN("Cannot resolve field names for %s: %s; omitting field names on its reference edges",
                 ClassName(class_id).c_str(), reason);
    }

    std::string ClassName(uint32_t class_id) const {
        const auto& class_infos = profiler_->classes().All();
        if (class_id >= class_infos.size()) return "UnknownClass#" + std::to_string(class_id);
        const auto& string_values = profiler_->strings().All();
        int32_t name_idx = class_infos[class_id].name_idx;
        if (name_idx < 0 || static_cast<size_t>(name_idx) >= string_values.size()) {
            return "UnknownClass#" + std::to_string(class_id);
        }
        return string_values[name_idx];
    }

    jvmtiEnv* jvmti_;
    JNIEnv* jni_;
    Profiler* profiler_;
    bool ready_ = false;
    // Maps class_id -> jclass local ref (nullptr if unregistered).
    std::vector<jclass> class_objects_;
    std::unordered_map<uint32_t, Table> tables_;
    int64_t resolved_ = 0;
    int64_t unnamed_ = 0;
    int64_t distrusted_classes_ = 0;
};

// Clears per-dump object numbering from JVMTI tags while preserving kMarkBit.
//
// Zeroing the entire tag would erase baseline heap marks across dumps; masking with kMarkBit
// clears per-dump IDs while keeping baseline marks intact (and reduces to 0 when unmarked).
jint JNICALL ClearTagCallback(jlong class_tag, jlong size, jlong* tag_ptr, jint length,
                              void* user_data) {
    if (tag_ptr != nullptr) {
        *tag_ptr &= kMarkBit;
    }
    return JVMTI_VISIT_OBJECTS;
}

// Per-dump object IDs must be cleared after each traversal so subsequent heap dumps do not
// mistake stale tags for already-registered object IDs.
void ClearAllTags(jvmtiEnv* jvmti) {
    jvmtiHeapCallbacks clear_callbacks;
    std::memset(&clear_callbacks, 0, sizeof(clear_callbacks));
    clear_callbacks.heap_iteration_callback = &ClearTagCallback;
    jvmti->IterateThroughHeap(0, nullptr, &clear_callbacks, nullptr);
}

// Mark Heap callback: sets kMarkBit on every live object while the JVM is paused.
// Performs only a bitwise OR and counter increment - no allocation, locking, or exceptions.
jint JNICALL MarkTagCallback(jlong class_tag, jlong size, jlong* tag_ptr, jint length,
                             void* user_data) {
    if (tag_ptr != nullptr) {
        *tag_ptr |= kMarkBit;
        ++*static_cast<uint64_t*>(user_data);
    }
    return JVMTI_VISIT_OBJECTS;
}

// Unmark Heap callback: zeroes non-zero tags completely (only called outside DumpHeap when tags
// hold at most kMarkBit). Setting a tag to 0 removes the entry from HotSpot's JVMTI tag map,
// reclaiming ~64 bytes per object (though the tag map's hash bucket array remains allocated).
jint JNICALL UnmarkTagCallback(jlong class_tag, jlong size, jlong* tag_ptr, jint length,
                               void* user_data) {
    if (tag_ptr != nullptr && *tag_ptr != 0) {
        *tag_ptr = 0;
        ++*static_cast<uint64_t*>(user_data);
    }
    return JVMTI_VISIT_OBJECTS;
}

// Guards MarkHeap and UnmarkHeap against concurrent tag mutation; concurrent tag writes during
// traversal or marking would clobber per-object tag bits.
std::atomic<bool> g_tagging{false};

struct TaggingGuard {
    std::atomic<bool>* flag;
    ~TaggingGuard() { flag->store(false, std::memory_order_release); }
};

// Self-consistency audit summary for one heap traversal pass.
struct DumpAudit {
    uint64_t object_count = 0;
    uint64_t ref_count = 0;
    uint64_t root_count = 0;
    uint64_t total_shallow = 0;
    // Content hash; identical fingerprints across quiescent rounds confirm deterministic graph capture.
    uint64_t fingerprint = 0;
    // Non-zero values in any of the four counters below indicate a corrupt snapshot.
    uint64_t broken_ref_range = 0;
    uint64_t target_out_of_range = 0;
    uint64_t class_out_of_range = 0;
    uint64_t root_out_of_range = 0;

    bool clean() const {
        return broken_ref_range == 0 && target_out_of_range == 0 && class_out_of_range == 0 &&
               root_out_of_range == 0;
    }
};

inline void MixIn(uint64_t* h, uint64_t value) {
    *h = (*h ^ value) * 0x100000001b3ULL;
}

// Audits the generated object, reference, and GC root tables for internal consistency.
//
// Catches stale-tag ID aliasing across consecutive heap dumps where traversal appears to succeed
// on the surface but reference edges point to out-of-range or mismatched object IDs.
void AuditDump(const HeapSnapshotData& data, uint32_t class_count, DumpAudit* audit) {
    audit->object_count = data.objects.size();
    audit->ref_count = data.refs.size();
    audit->root_count = data.roots.size();

    uint64_t cursor = 0;
    uint64_t hash = 0xcbf29ce484222325ULL;
    for (const auto& object : data.objects) {
        if (object.ref_start != cursor) audit->broken_ref_range++;
        cursor += object.ref_count;
        audit->total_shallow += object.shallow_size;
        if (object.class_id >= class_count) audit->class_out_of_range++;
        MixIn(&hash, (static_cast<uint64_t>(object.class_id) << 32) | object.shallow_size);
        MixIn(&hash, (static_cast<uint64_t>(object.ref_count) << 32) | object.flags);
    }
    // Sum of per-object ref_count fields must equal total entries in the reference edge table.
    if (cursor != audit->ref_count) audit->broken_ref_range++;

    for (const auto& ref : data.refs) {
        if (ref.target_id >= audit->object_count) audit->target_out_of_range++;
        MixIn(&hash, (static_cast<uint64_t>(ref.target_id) << 32) | ref.kind_and_name);
    }
    for (const auto& root : data.roots) {
        if (root.object_id >= audit->object_count) audit->root_out_of_range++;
        MixIn(&hash, (static_cast<uint64_t>(root.object_id) << 32) | root.root_type);
    }
    audit->fingerprint = hash;
}

// Number of consecutive heap traversal rounds (default 1; override via VLX_HEAP_DUMP_ROUNDS).
//
// Exercises repeated heap snapshots in a single process for stress and leak verification.
// Only the final round remains in `out`, so every round is audited immediately.
constexpr int kMaxDumpRounds = 16;

int DumpRounds() {
    const char* raw = std::getenv("VLX_HEAP_DUMP_ROUNDS");
    if (raw == nullptr || *raw == '\0') return 1;
    int rounds = std::atoi(raw);
    if (rounds < 1 || rounds > kMaxDumpRounds) {
        VLX_WARN("Invalid VLX_HEAP_DUMP_ROUNDS value '%s' (valid range 1..%d); using 1", raw,
                 kMaxDumpRounds);
        return 1;
    }
    return rounds;
}

bool AuditEnabled(int rounds) {
    if (rounds > 1) return true;
    const char* raw = std::getenv("VLX_HEAP_DUMP_AUDIT");
    return raw != nullptr && *raw != '\0' && std::strcmp(raw, "0") != 0;
}

// Selects the top duplicate String text samples to store in the snapshot.
//
// Ranks candidates using exact post-traversal occurrence counts from `object_hash` rather than
// approximate candidate hit counters (which may have been reset by singleton eviction).
// Hashes absent from `string_candidates` omit sample text; inspections still report their exact
// duplicate counts and wasted bytes.
void SelectStringSamples(DumpContext* ctx, HeapSnapshotData* out, size_t limit) {
    if (limit == 0 || ctx->string_candidates.empty()) {
        return;
    }
    // Compute exact occurrence counts
    std::unordered_map<uint64_t, uint32_t> counts;
    counts.reserve(ctx->string_candidates.size() * 2);
    for (size_t id = 0; id < ctx->object_hash.size(); id++) {
        uint64_t hash = ctx->object_hash[id];
        if (hash == 0) continue;   // Only Strings have a non-zero hash here
        auto it = ctx->string_candidates.find(hash);
        if (it != ctx->string_candidates.end()) {
            counts[hash]++;
        }
    }
    std::vector<std::pair<uint32_t, uint64_t>> ranked;
    ranked.reserve(counts.size());
    for (const auto& kv : counts) {
        ranked.emplace_back(kv.second, kv.first);
    }
    // Sort by descending count, breaking ties by ascending hash for deterministic selection.
    std::sort(ranked.begin(), ranked.end(), [](const auto& a, const auto& b) {
        return a.first != b.first ? a.first > b.first : a.second < b.second;
    });
    size_t take = std::min(limit, ranked.size());
    for (size_t i = 0; i < take; i++) {
        auto it = ctx->string_candidates.find(ranked[i].second);
        if (it != ctx->string_candidates.end()) {
            out->string_samples.emplace(ranked[i].second, it->second.second);
        }
    }
}

bool DumpHeapOnce(Profiler* profiler, HeapSnapshotData* out, std::string* error) {
    // Clear `valid` up front so an aborted second heap dump never leaves stale flags set over
    // partially cleared or previous-round tables.
    out->valid = false;
    out->marked = false;
    out->new_since_mark = 0;
    out->ref_field_names = false;

    jvmtiEnv* jvmti = profiler->jvmti();
    JNIEnv* jni = nullptr;
    if (profiler->vm()->GetEnv(reinterpret_cast<void**>(&jni), JNI_VERSION_1_6) != JNI_OK) {
        *error = "Current thread is not attached to the JVM; cannot traverse heap";
        return false;
    }

    // Force a full GC before traversal so unreachable garbage does not pollute retained-size analysis.
    jvmti->ForceGarbageCollection();

    // Pre-tag all loaded classes because FollowReferences callbacks only receive class tags,
    // not jclass handles.
    jint class_count = 0;
    jclass* classes = nullptr;
    if (jvmti->GetLoadedClasses(&class_count, &classes) != JVMTI_ERROR_NONE) {
        *error = "Failed to query loaded classes via JVMTI";
        return false;
    }

    const bool want_primitives = profiler->options().dump_heap_primitives;
    // If a baseline heap mark is active, preserve kMarkBit on Class objects when assigning class
    // tags so classes loaded before Mark Heap are not misreported as newly allocated.
    const bool mark_active = profiler->heap_marked();
    std::unordered_map<uint32_t, jint> size_field_index;
    for (jint i = 0; i < class_count; i++) {
        int32_t class_id = profiler->classes().Intern(jvmti, jni, classes[i], &profiler->strings());
        jlong keep_mark = 0;
        if (mark_active) {
            jlong existing = 0;
            if (jvmti->GetTag(classes[i], &existing) == JVMTI_ERROR_NONE) {
                keep_mark = existing & kMarkBit;
            }
        }
        // Class tags are 1-based (class_id + 1); 0 means untagged.
        jvmti->SetTag(classes[i], (static_cast<jlong>(class_id) + 1) | keep_mark);
        // Precompute collection size-field indices here while both jclass and class_id are in hand;
        // traversal callbacks only see numeric tags.
        if (want_primitives && class_id >= 0) {
            const auto& class_infos = profiler->classes().All();
            const auto& string_values = profiler->strings().All();
            int32_t name_idx = static_cast<size_t>(class_id) < class_infos.size()
                                       ? class_infos[class_id].name_idx : -1;
            const std::string& name = (name_idx >= 0
                                       && static_cast<size_t>(name_idx) < string_values.size())
                                              ? string_values[name_idx] : std::string();
            for (const SizeField& sf : kSizeFields) {
                if (name != sf.class_name) continue;
                jint index = FlattenedFieldIndex(jvmti, jni, classes[i], sf.field_name);
                if (index >= 0) {
                    size_field_index.emplace(static_cast<uint32_t>(class_id), index);
                } else {
                    VLX_WARN("Field '%s' not found on %s; empty-collection inspection unavailable for this class",
                             sf.field_name, sf.class_name);
                }
                break;
            }
        }
        jni->DeleteLocalRef(classes[i]);
    }
    jvmti->Deallocate(reinterpret_cast<unsigned char*>(classes));

    // Split spill memory budget: 1/2 for RefSpillStore, 1/4 for object table, 1/4 for reference table.
    const int64_t budget = SpillBudgetBytes();
    const size_t store_budget = static_cast<size_t>(budget) / 2;
    const size_t table_budget = static_cast<size_t>(budget) / 4;
    RefSpillStore store;
    if (!store.Start(store_budget, error)) {
        ClearAllTags(jvmti);
        return false;
    }

    DumpContext ctx;
    ctx.profiler = profiler;
    ctx.out = out;
    ctx.class_count = class_count;
    ctx.refs = &store;
    // Reserve initial capacity to reduce reallocations during traversal.
    ctx.object_class.reserve(1 << 18);
    ctx.object_size.reserve(1 << 18);
    ctx.object_flags.reserve(1 << 18);
    ctx.want_primitives = want_primitives;
    if (want_primitives) {
        ctx.size_field_index = std::move(size_field_index);
        // Size candidate pool to 8x the final sample limit (minimum 8192) so singleton eviction
        // reclaims meaningful headroom instead of refilling immediately.
        ctx.candidate_limit = std::max<size_t>(StringSampleLimit() * 8, 8192);
        ctx.object_value.reserve(1 << 18);
        ctx.object_hash.reserve(1 << 18);
    }

    out->objects.clear();
    out->refs.clear();
    out->roots.clear();
    out->primitives.clear();
    out->string_samples.clear();
    // Spill object, reference, and primitive tables to temporary files once they exceed table_budget.
    out->objects.SetMemoryBudget(table_budget);
    out->refs.SetMemoryBudget(table_budget);
    out->primitives.SetMemoryBudget(table_budget);

    jvmtiHeapCallbacks callbacks;
    std::memset(&callbacks, 0, sizeof(callbacks));
    callbacks.heap_reference_callback = &HeapReferenceCallback;
    if (want_primitives) {
        callbacks.string_primitive_value_callback = &StringPrimitiveCallback;
        // PrimitiveFieldCallback fires on every primitive field in the heap; enable it only when
        // at least one tracked collection class is loaded.
        if (!ctx.size_field_index.empty()) {
            callbacks.primitive_field_callback = &PrimitiveFieldCallback;
        }
    }

    VLX_INFO("Starting heap traversal: %d loaded classes, spill memory budget %lld MB", class_count,
             static_cast<long long>(budget / (1024 * 1024)));
    const int64_t walk_begin = NanoTime();
    jvmtiError err = jvmti->FollowReferences(0, nullptr, nullptr, &callbacks, &ctx);
    const int64_t walk_nanos = NanoTime() - walk_begin;
    if (err != JVMTI_ERROR_NONE) {
        *error = "JVMTI FollowReferences failed with error code " + std::to_string(static_cast<int>(err));
        ClearAllTags(jvmti);
        return false;
    }

    const uint64_t ref_count = store.size();
    VLX_INFO("Heap graph traversal finished in %lld ms: %u objects, %llu reference edges, "
             "spilled %llu MB, callback waited on background spill %llu times",
             static_cast<long long>(walk_nanos / 1000000), ctx.next_object_id,
             static_cast<unsigned long long>(ref_count),
             static_cast<unsigned long long>(store.spilled_bytes() / (1024 * 1024)),
             static_cast<unsigned long long>(store.stall_count()));

    // JVM execution has resumed at this point; sorting and merging do not add to safepoint pause time.
    if (!store.Finish(error)) {
        ClearAllTags(jvmti);
        return false;
    }
    const int64_t merge_begin = NanoTime();
    if (!store.BeginMerge(error)) {
        ClearAllTags(jvmti);
        return false;
    }

    // Resolve field names during the merge pass where both the edge and its source object ID are known.
    FieldNameResolver resolver(jvmti, jni, profiler);
    // Reverse-map Class object_id -> represented class_id so static field edges resolve against
    // the target class rather than java.lang.Class.
    std::unordered_map<uint32_t, uint32_t> class_object_to_class;
    class_object_to_class.reserve(ctx.class_tag_to_object.size() * 2);
    for (const auto& entry : ctx.class_tag_to_object) {
        // Key is the unmasked class tag (class_id + 1).
        if (entry.first > 0 && entry.first < kObjectTagBase) {
            class_object_to_class.emplace(entry.second, static_cast<uint32_t>(entry.first - 1));
        }
    }

    // Merged edges arrive sorted by ascending source object ID, allowing us to populate both the
    // contiguous per-object reference slice and the object record in a single pass.
    const size_t object_count = ctx.next_object_id;
    uint64_t cursor = 0;
    // Count objects allocated since Mark Heap in the same pass.
    uint64_t new_since_mark = 0;
    for (uint32_t id = 0; id < object_count; id++) {
        // Guard against out-of-order/out-of-range source IDs skewing ref_start offsets.
        while (store.Valid() && store.Current().src < id) {
            store.Advance();
            ctx.skipped_refs++;
        }
        uint32_t count = 0;
        while (store.Valid() && store.Current().src == id) {
            HeapSnapshotData::RefRecord record;
            record.target_id = store.Current().dst;
            record.kind_and_name = store.Current().kind_and_name;
            // Upper 24 bits currently hold the raw JVMTI field index; translate to StringTable
            // index (or 0 if unresolved).
            const uint32_t kind = record.kind_and_name & 0xFF;
            if (kind == kRefKindField || kind == kRefKindStaticField) {
                const uint32_t field_index = record.kind_and_name >> 8;
                uint32_t owner = ctx.object_class[id];
                bool known_owner = true;
                if (kind == kRefKindStaticField) {
                    auto it = class_object_to_class.find(id);
                    known_owner = it != class_object_to_class.end();
                    if (known_owner) owner = it->second;
                }
                int32_t name_idx = known_owner ? resolver.Resolve(owner, field_index) : 0;
                record.kind_and_name = (static_cast<uint32_t>(name_idx) << 8) | kind;
            }
            out->refs.push_back(record);
            store.Advance();
            count++;
        }
        HeapSnapshotData::ObjectRecord object;
        object.class_id = ctx.object_class[id];
        object.shallow_size = ctx.object_size[id];
        object.ref_start = cursor;
        object.ref_count = count;
        object.flags = ctx.object_flags[id];
        out->objects.push_back(object);
        cursor += count;
        if (mark_active && (object.flags & kFlagOld) == 0) new_since_mark++;

        // Emit primitive summary records in ascending object_id order within this same pass,
        // satisfying the binary-search ordering requirement of the snapshot format.
        if (want_primitives && ctx.object_value[id] != kNoPrimitive) {
            HeapSnapshotData::PrimitiveRecord primitive;
            primitive.object_id = id;
            primitive.value = ctx.object_value[id];
            primitive.hash = ctx.object_hash[id];
            out->primitives.push_back(primitive);
        }
    }
    while (store.Valid()) {
        store.Advance();
        ctx.skipped_refs++;
    }
    const int64_t merge_nanos = NanoTime() - merge_begin;

    // Break down merge wall time into disk read, disk write, and in-memory tournament/copy work.
    const int64_t read_nanos = store.merge_read_nanos();
    const int64_t write_nanos = out->refs.write_nanos() + out->objects.write_nanos();
    VLX_INFO("Heap edge merge finished in %lld ms: run reads %lld ms (%llu reads, %zu records/read), "
             "table writes %lld ms, tournament & copy %lld ms",
             static_cast<long long>(merge_nanos / 1000000),
             static_cast<long long>(read_nanos / 1000000),
             static_cast<unsigned long long>(store.merge_read_count()),
             store.merge_read_records(), static_cast<long long>(write_nanos / 1000000),
             static_cast<long long>((merge_nanos - read_nanos - write_nanos) / 1000000));

    // Log field-name resolution coverage so empty field names can be distinguished from unnamed edge kinds.
    out->ref_field_names = resolver.ready();
    VLX_INFO("Reference field names resolved: %lld named, %lld unnamed slots, %lld classes with mismatched field tables",
             static_cast<long long>(resolver.resolved()),
             static_cast<long long>(resolver.unnamed()),
             static_cast<long long>(resolver.distrusted_classes()));

    if (store.failed()) {
        *error = "Failed to merge heap reference edges: " + store.error();
        ClearAllTags(jvmti);
        return false;
    }
    if (out->refs.failed()) {
        *error = "Failed to write temporary reference edge table: " + out->refs.error();
        ClearAllTags(jvmti);
        return false;
    }
    if (out->objects.failed()) {
        *error = "Failed to write temporary heap object table: " + out->objects.error();
        ClearAllTags(jvmti);
        return false;
    }
    if (out->primitives.failed()) {
        *error = "Failed to write temporary heap primitive table: " + out->primitives.error();
        ClearAllTags(jvmti);
        return false;
    }
    store.Release();

    ClearAllTags(jvmti);

    out->valid = true;
    VLX_INFO("Heap snapshot complete: %zu objects, %zu references, %zu GC roots, merged in %lld ms, "
             "skipped %lld out-of-range edges",
             out->objects.size(), out->refs.size(), out->roots.size(),
             static_cast<long long>(merge_nanos / 1000000),
             static_cast<long long>(ctx.skipped_refs));
    if (mark_active) {
        out->marked = true;
        out->new_since_mark = new_since_mark;
        VLX_INFO("Mark Heap summary: %llu baseline objects at mark time, %llu new objects in this snapshot",
                 static_cast<unsigned long long>(profiler->heap_marked_objects()),
                 static_cast<unsigned long long>(new_since_mark));
    }
    if (want_primitives) {
        SelectStringSamples(&ctx, out, StringSampleLimit());
        VLX_INFO("Heap primitive summaries: %zu records (%lld arrays, %lld strings, %lld collections); "
                 "retained %zu string samples%s; extra traversal memory ~%llu MB",
                 out->primitives.size(), static_cast<long long>(ctx.array_count),
                 static_cast<long long>(ctx.string_count),
                 static_cast<long long>(ctx.collection_count), out->string_samples.size(),
                 ctx.candidates_overflowed ? " (candidate pool overflowed; some string texts omitted)" : "",
                 static_cast<unsigned long long>(
                         (ctx.object_value.size() * 4 + ctx.object_hash.size() * 8) / (1024 * 1024)));
    }
    return true;
}

}  // namespace

bool MarkHeap(Profiler* profiler, uint64_t* marked_objects, std::string* error) {
    bool idle = false;
    if (!g_tagging.compare_exchange_strong(idle, true, std::memory_order_acq_rel)) {
        *error = "Previous heap mark or unmark operation is still in progress; skipping";
        return false;
    }
    TaggingGuard guard{&g_tagging};

    jvmtiEnv* jvmti = profiler->jvmti();
    JNIEnv* jni = nullptr;
    if (profiler->vm()->GetEnv(reinterpret_cast<void**>(&jni), JNI_VERSION_1_6) != JNI_OK) {
        *error = "Current thread is not attached to the JVM; cannot traverse heap";
        return false;
    }

    // Run a full GC first so unreachable objects are not needlessly tagged in the JVMTI tag map.
    jvmti->ForceGarbageCollection();

    uint64_t count = 0;
    jvmtiHeapCallbacks callbacks;
    std::memset(&callbacks, 0, sizeof(callbacks));
    callbacks.heap_iteration_callback = &MarkTagCallback;
    const int64_t begin = NanoTime();
    jvmtiError err = jvmti->IterateThroughHeap(0, nullptr, &callbacks, &count);
    if (err != JVMTI_ERROR_NONE) {
        *error = "JVMTI IterateThroughHeap failed with error code " + std::to_string(static_cast<int>(err));
        return false;
    }
    // Each tagged object consumes ~64 bytes in HotSpot's native JVMTI tag map until unmarkHeap or JVM exit.
    VLX_INFO("Mark Heap complete: %llu live objects marked in %lld ms (~%llu MB native JVMTI tag-map overhead). "
             "Subsequent heap snapshots will identify unmarked objects as newly allocated; run unmarkHeap to reclaim tag memory",
             static_cast<unsigned long long>(count),
             static_cast<long long>((NanoTime() - begin) / 1000000),
             static_cast<unsigned long long>(count * 64 / (1024 * 1024)));
    if (marked_objects != nullptr) *marked_objects = count;
    return true;
}

bool UnmarkHeap(Profiler* profiler, uint64_t* cleared_objects, std::string* error) {
    bool idle = false;
    if (!g_tagging.compare_exchange_strong(idle, true, std::memory_order_acq_rel)) {
        *error = "Previous heap mark or unmark operation is still in progress; skipping";
        return false;
    }
    TaggingGuard guard{&g_tagging};

    jvmtiEnv* jvmti = profiler->jvmti();
    JNIEnv* jni = nullptr;
    if (profiler->vm()->GetEnv(reinterpret_cast<void**>(&jni), JNI_VERSION_1_6) != JNI_OK) {
        *error = "Current thread is not attached to the JVM; cannot traverse heap";
        return false;
    }

    // Filter out untagged objects (tag == 0) so JVMTI skips them without invoking the callback.
    uint64_t count = 0;
    jvmtiHeapCallbacks callbacks;
    std::memset(&callbacks, 0, sizeof(callbacks));
    callbacks.heap_iteration_callback = &UnmarkTagCallback;
    const int64_t begin = NanoTime();
    jvmtiError err = jvmti->IterateThroughHeap(JVMTI_HEAP_FILTER_UNTAGGED, nullptr, &callbacks,
                                               &count);
    if (err != JVMTI_ERROR_NONE) {
        *error = "JVMTI IterateThroughHeap failed with error code " + std::to_string(static_cast<int>(err));
        return false;
    }
    VLX_INFO("Heap marks cleared: untagged %llu objects in %lld ms, releasing JVMTI tag-map entries. "
             "Subsequent heap snapshots will no longer distinguish baseline vs. new objects",
             static_cast<unsigned long long>(count),
             static_cast<long long>((NanoTime() - begin) / 1000000));
    if (cleared_objects != nullptr) *cleared_objects = count;
    return true;
}

bool DumpHeap(Profiler* profiler, HeapSnapshotData* out, std::string* error) {
    // Allow only one heap dump at a time.
    //
    // Duration-expiry shutdown (timer thread) and JVM-exit shutdown (VM thread) can race into DumpHeap;
    // concurrent writes to the shared output tables and JVMTI tags would corrupt memory and crash the JVM.
    // Note that multi-round verification runs sequentially on the same thread within a single guard scope.
    static std::atomic<bool> dumping{false};
    bool idle = false;
    if (!dumping.compare_exchange_strong(idle, true, std::memory_order_acq_rel)) {
        *error = "Another heap traversal is already in progress; skipping";
        return false;
    }
    struct DumpingGuard {
        std::atomic<bool>* flag;
        ~DumpingGuard() { flag->store(false, std::memory_order_release); }
    } guard{&dumping};

    const int rounds = DumpRounds();
    const bool audit_on = AuditEnabled(rounds);
    const uint64_t rss_before = ProcessRssBytes();
    DumpAudit previous;
    bool has_previous = false;

    for (int round = 1; round <= rounds; round++) {
        if (rounds > 1) {
            VLX_INFO("Heap traversal round %d starting (process RSS %llu MB)", round,
                     static_cast<unsigned long long>(ProcessRssBytes() / (1024 * 1024)));
        }
        if (!DumpHeapOnce(profiler, out, error)) {
            return false;
        }
        if (!audit_on) continue;

        const int64_t audit_begin = NanoTime();
        DumpAudit audit;
        AuditDump(*out, static_cast<uint32_t>(profiler->classes().Size()), &audit);
        VLX_INFO("Round %d self-audit: %llu objects, %llu reference edges, %llu GC roots, "
                 "total shallow size %llu MB, fingerprint %016llx (%lld ms)",
                 round, static_cast<unsigned long long>(audit.object_count),
                 static_cast<unsigned long long>(audit.ref_count),
                 static_cast<unsigned long long>(audit.root_count),
                 static_cast<unsigned long long>(audit.total_shallow / (1024 * 1024)),
                 static_cast<unsigned long long>(audit.fingerprint),
                 static_cast<long long>((NanoTime() - audit_begin) / 1000000));
        if (!audit.clean()) {
            // Internal inconsistency detected; discard this snapshot.
            *error = "Round " + std::to_string(round) + " heap self-audit failed: " +
                     std::to_string(audit.broken_ref_range) + " broken ref ranges, " +
                     std::to_string(audit.target_out_of_range) + " out-of-range targets, " +
                     std::to_string(audit.class_out_of_range) + " out-of-range classes, " +
                     std::to_string(audit.root_out_of_range) + " out-of-range roots";
            out->valid = false;
            return false;
        }
        if (has_previous) {
            if (audit.fingerprint == previous.fingerprint) {
                VLX_INFO("Round %d fingerprint matches previous round; repeated traversal captured an identical object graph", round);
            } else {
                // If application threads ran between rounds, graph changes are expected.
                VLX_INFO("Round %d fingerprint differs from previous round: objects %llu -> %llu, edges %llu -> %llu",
                         round, static_cast<unsigned long long>(previous.object_count),
                         static_cast<unsigned long long>(audit.object_count),
                         static_cast<unsigned long long>(previous.ref_count),
                         static_cast<unsigned long long>(audit.ref_count));
            }
        }
        previous = audit;
        has_previous = true;
    }

    if (rounds > 1) {
        const uint64_t rss_after = ProcessRssBytes();
        VLX_INFO("Completed %d heap traversal rounds: process RSS %llu MB -> %llu MB", rounds,
                 static_cast<unsigned long long>(rss_before / (1024 * 1024)),
                 static_cast<unsigned long long>(rss_after / (1024 * 1024)));
    }
    return true;
}

}  // namespace vlx
