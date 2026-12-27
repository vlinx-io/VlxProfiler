#ifndef VLX_DICTIONARY_H
#define VLX_DICTIONARY_H

#include <jvmti.h>

#include <cstdint>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

namespace vlx {

// Deduplicated string pool. Each distinct string is stored once and referenced by 32-bit index.
class StringTable {
public:
    StringTable();

    // Returns the existing index if present, or appends and returns the new index. Thread-safe.
    int32_t Intern(const std::string& value);

    const std::vector<std::string>& All() const { return values_; }
    size_t Size() const { return values_.size(); }

    // ---- Thread-safe incremental readers for LiveChannel ----
    //
    // All() exposes the underlying vector without locking, which is safe during offline snapshot
    // writing after collection stops, but would race during live streaming while sampling runs.
    //
    // Because dictionary tables are append-only, a watermark ("entries sent so far") remains
    // valid indefinitely without invalidation from ring-buffer eviction.

    size_t SizeLocked() const;
    // Appends [from, end) to out and returns the number of copied entries (0 if from >= size).
    size_t CopyFrom(size_t from, std::vector<std::string>* out) const;
    // Looks up a string by index, returning "" if out of bounds so a bad watermark degrades
    // to an unnamed frame rather than crashing the live channel.
    std::string Get(int32_t index) const;

private:
    mutable std::mutex mutex_;
    std::unordered_map<std::string, int32_t> index_;
    std::vector<std::string> values_;
};

struct MethodInfo {
    int32_t class_name_idx = 0;
    int32_t method_name_idx = 0;
    int32_t signature_idx = 0;
    int32_t source_file_idx = 0;
    int32_t flags = 0;
};

// Maps jmethodID handles to contiguous indices and resolves method names and signatures eagerly.
//
// Names must be resolved during collection because a jmethodID is only valid while its declaring
// class remains loaded; deferring resolution until snapshot write time risks dereferencing stale IDs.
class MethodTable {
public:
    // NEVER call from a signal handler: acquires a mutex and calls JVMTI.
    int32_t Intern(jvmtiEnv* jvmti, jmethodID method, StringTable* strings);

    // Registers a synthetic pseudo-method without a backing jmethodID, deduplicated by
    // class_name + method_name.
    //
    // Used to represent non-application pseudo-frames (such as stack unwind failure reasons)
    // so failed samples remain visible in Flame Graphs and Call Trees instead of being silently dropped.
    //
    // Like Intern, NEVER call from a signal handler: acquires a mutex and allocates memory.
    int32_t InternSynthetic(const std::string& class_name, const std::string& method_name,
                            StringTable* strings);

    // Registers a real application method by class name, method name, and descriptor.
    // Used by bytecode instrumentation, which transforms classes before a jmethodID exists.
    //
    // Unlike InternSynthetic, this does NOT set the synthetic flag because the method belongs
    // to the profiled application and should render identically to sampled methods.
    //
    // Deduplicated by (class_name, method_name, signature).
    int32_t InternNamed(const std::string& class_name, const std::string& method_name,
                        const std::string& signature, StringTable* strings);

    const std::vector<MethodInfo>& All() const { return methods_; }
    size_t Size() const { return methods_.size(); }

    // Incremental readers for LiveChannel; see StringTable comments.
    size_t SizeLocked() const;
    size_t CopyFrom(size_t from, std::vector<MethodInfo>* out) const;

private:
    mutable std::mutex mutex_;
    std::unordered_map<jmethodID, int32_t> index_;
    // Synthetic and named methods lack a jmethodID key, so index them separately by composite name.
    std::unordered_map<std::string, int32_t> synthetic_index_;
    std::vector<MethodInfo> methods_;
};

struct ClassInfo {
    int32_t name_idx = 0;
    int32_t loader_idx = 0;
    int32_t instance_size = 0;
    int32_t super_class_id = -1;
    int32_t flags = 0;
};

class ClassTable {
public:
    int32_t Intern(jvmtiEnv* jvmti, JNIEnv* jni, jclass klass, StringTable* strings);
    // Heap traversal callbacks only receive class signature strings without a jclass handle.
    int32_t InternBySignature(const std::string& signature, StringTable* strings);

    const std::vector<ClassInfo>& All() const { return classes_; }
    size_t Size() const { return classes_.size(); }

    // Incremental readers for LiveChannel; see StringTable comments.
    size_t SizeLocked() const;
    size_t CopyFrom(size_t from, std::vector<ClassInfo>* out) const;

private:
    mutable std::mutex mutex_;
    std::unordered_map<std::string, int32_t> index_;
    std::vector<ClassInfo> classes_;
};

// Prefix tree (trie) of call stacks.
//
// Stacks are interned bottom-to-top by (parent, method_idx, line_number), sharing common prefixes.
// In typical server workloads tens of thousands of stack traces collapse into a few thousand nodes.
class StackTree {
public:
    struct Node {
        int32_t parent;      // -1 for root
        int32_t method_idx;
        int32_t line_number;
        int32_t bci;
    };

    // Frames are supplied top-of-stack first; returns the leaf node ID (top frame).
    // Internally builds nodes from bottom to top so parent IDs are always less than child IDs,
    // allowing snapshot readers to reconstruct the tree in a single sequential pass.
    int32_t InternStack(const int32_t* method_indices, const int32_t* line_numbers,
                        const int32_t* bcis, int count);

    // Finds or creates a child node under parent (-1 for root) and returns the child node ID.
    //
    // Used by bytecode instrumentation, which walks the Call Tree one method entry at a time
    // rather than capturing full stacks at once. Line number and BCI are recorded as -1 and 0
    // because instrumentation hooks fire at method entry rather than at a specific line.
    int32_t InternChild(int32_t parent, int32_t method_idx);

    const std::vector<Node>& All() const { return nodes_; }
    size_t Size() const { return nodes_.size(); }

    // Incremental readers for LiveChannel; see StringTable comments.
    size_t SizeLocked() const;
    size_t CopyFrom(size_t from, std::vector<Node>* out) const;

private:
    // Packs (parent, method_idx, line, bci) into a 64-bit hash key using 16 bits each for line
    // and bci; hash collisions only create extra nodes without affecting correctness.
    static uint64_t MakeKey(int32_t parent, int32_t method_idx, int32_t line, int32_t bci);

    mutable std::mutex mutex_;
    std::unordered_map<uint64_t, int32_t> index_;
    std::vector<Node> nodes_;
};

}  // namespace vlx

#endif  // VLX_DICTIONARY_H
