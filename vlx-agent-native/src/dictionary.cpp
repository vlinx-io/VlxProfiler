#include "dictionary.h"

#include <cstring>

#include "log.h"

namespace vlx {
namespace {

// Converts a JVMTI class signature into our internal class name format.
// "Ljava/lang/String;" becomes "java/lang/String"; array signatures ("[I", "[Ljava/lang/Object;")
// are kept as-is.
std::string SignatureToClassName(const char* signature) {
    if (signature == nullptr) return "";
    size_t len = std::strlen(signature);
    if (len >= 2 && signature[0] == 'L' && signature[len - 1] == ';') {
        return std::string(signature + 1, len - 2);
    }
    return std::string(signature, len);
}

// RAII wrapper for JVMTI-allocated buffers to prevent memory leaks in the target process.
struct JvmtiString {
    jvmtiEnv* jvmti;
    char* ptr = nullptr;

    explicit JvmtiString(jvmtiEnv* env) : jvmti(env) {}
    ~JvmtiString() {
        if (ptr != nullptr) {
            jvmti->Deallocate(reinterpret_cast<unsigned char*>(ptr));
        }
    }
    JvmtiString(const JvmtiString&) = delete;
    JvmtiString& operator=(const JvmtiString&) = delete;
};

}  // namespace

// ---------------- StringTable ----------------

StringTable::StringTable() {
    // Index 0 is reserved for the empty string so callers can represent "absent" with 0
    // without a separate presence flag.
    values_.emplace_back("");
    index_[""] = 0;
}

int32_t StringTable::Intern(const std::string& value) {
    std::lock_guard<std::mutex> lock(mutex_);
    auto it = index_.find(value);
    if (it != index_.end()) {
        return it->second;
    }
    int32_t idx = static_cast<int32_t>(values_.size());
    values_.push_back(value);
    index_.emplace(value, idx);
    return idx;
}

// ---------------- MethodTable ----------------

int32_t MethodTable::Intern(jvmtiEnv* jvmti, jmethodID method, StringTable* strings) {
    {
        std::lock_guard<std::mutex> lock(mutex_);
        auto it = index_.find(method);
        if (it != index_.end()) {
            return it->second;
        }
    }

    // Query JVMTI outside the lock to avoid calling potentially blocking JVM APIs while holding mutex_.
    MethodInfo info;
    JvmtiString name(jvmti);
    JvmtiString signature(jvmti);
    JvmtiString generic(jvmti);

    jvmtiError err = jvmti->GetMethodName(method, &name.ptr, &signature.ptr, &generic.ptr);
    if (err != JVMTI_ERROR_NONE) {
        // The declaring class may have been unloaded. Use placeholder names rather than
        // dropping the entire stack trace.
        info.method_name_idx = strings->Intern("<method info lost>");
        info.class_name_idx = strings->Intern("<unknown class>");
    } else {
        info.method_name_idx = strings->Intern(name.ptr != nullptr ? name.ptr : "");
        info.signature_idx = strings->Intern(signature.ptr != nullptr ? signature.ptr : "");

        jclass declaring = nullptr;
        if (jvmti->GetMethodDeclaringClass(method, &declaring) == JVMTI_ERROR_NONE &&
            declaring != nullptr) {
            JvmtiString class_sig(jvmti);
            JvmtiString class_generic(jvmti);
            if (jvmti->GetClassSignature(declaring, &class_sig.ptr, &class_generic.ptr) ==
                JVMTI_ERROR_NONE) {
                info.class_name_idx = strings->Intern(SignatureToClassName(class_sig.ptr));
            }

            JvmtiString source(jvmti);
            // ABSENT_INFORMATION is normal when classes are compiled without debug info.
            if (jvmti->GetSourceFileName(declaring, &source.ptr) == JVMTI_ERROR_NONE &&
                source.ptr != nullptr) {
                info.source_file_idx = strings->Intern(source.ptr);
            }
        }

        jboolean is_native = JNI_FALSE;
        if (jvmti->IsMethodNative(method, &is_native) == JVMTI_ERROR_NONE && is_native) {
            info.flags |= 1;
        }
        jboolean is_synthetic = JNI_FALSE;
        if (jvmti->IsMethodSynthetic(method, &is_synthetic) == JVMTI_ERROR_NONE && is_synthetic) {
            info.flags |= 2;
        }
    }

    std::lock_guard<std::mutex> lock(mutex_);
    // Re-check after reacquiring the lock in case another thread inserted the same method concurrently.
    auto it = index_.find(method);
    if (it != index_.end()) {
        return it->second;
    }
    int32_t idx = static_cast<int32_t>(methods_.size());
    methods_.push_back(info);
    index_.emplace(method, idx);
    return idx;
}

int32_t MethodTable::InternSynthetic(const std::string& class_name,
                                     const std::string& method_name, StringTable* strings) {
    // Join class and method name with '#'. '#' cannot appear in valid JVM class or method names,
    // so distinct pairs never collide.
    std::string key = class_name + "#" + method_name;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        auto it = synthetic_index_.find(key);
        if (it != synthetic_index_.end()) {
            return it->second;
        }
    }

    MethodInfo info;
    info.class_name_idx = strings->Intern(class_name);
    info.method_name_idx = strings->Intern(method_name);
    // Bit 1 marks a synthetic method so the analysis engine knows this frame is not user code.
    info.flags |= 2;

    std::lock_guard<std::mutex> lock(mutex_);
    auto it = synthetic_index_.find(key);
    if (it != synthetic_index_.end()) {
        return it->second;
    }
    int32_t idx = static_cast<int32_t>(methods_.size());
    methods_.push_back(info);
    synthetic_index_.emplace(std::move(key), idx);
    return idx;
}

// ---------------- ClassTable ----------------

int32_t ClassTable::Intern(jvmtiEnv* jvmti, JNIEnv* jni, jclass klass, StringTable* strings) {
    JvmtiString signature(jvmti);
    JvmtiString generic(jvmti);
    if (jvmti->GetClassSignature(klass, &signature.ptr, &generic.ptr) != JVMTI_ERROR_NONE) {
        return InternBySignature("<unknown class>", strings);
    }
    std::string name = SignatureToClassName(signature.ptr);

    {
        std::lock_guard<std::mutex> lock(mutex_);
        auto it = index_.find(name);
        if (it != index_.end()) {
            return it->second;
        }
    }

    ClassInfo info;
    info.name_idx = strings->Intern(name);

    jint modifiers = 0;
    if (jvmti->GetClassModifiers(klass, &modifiers) == JVMTI_ERROR_NONE) {
        // 0x0200 is ACC_INTERFACE
        if ((modifiers & 0x0200) != 0) info.flags |= 2;
    }
    if (!name.empty() && name[0] == '[') {
        info.flags |= 1;
        if (name.size() >= 2 && name[1] != 'L' && name[1] != '[') {
            info.flags |= 4;
        }
    }

    jobject loader = nullptr;
    if (jvmti->GetClassLoader(klass, &loader) == JVMTI_ERROR_NONE) {
        if (loader == nullptr) {
            info.loader_idx = strings->Intern("bootstrap");
        } else {
            // Calling ClassLoader.toString() is expensive; record the class loader's class name,
            // which suffices to distinguish loader hierarchies (e.g., Tomcat WebappClassLoader).
            jclass loader_class = jni != nullptr ? jni->GetObjectClass(loader) : nullptr;
            if (loader_class != nullptr) {
                JvmtiString loader_sig(jvmti);
                JvmtiString loader_generic(jvmti);
                if (jvmti->GetClassSignature(loader_class, &loader_sig.ptr,
                                             &loader_generic.ptr) == JVMTI_ERROR_NONE) {
                    info.loader_idx = strings->Intern(SignatureToClassName(loader_sig.ptr));
                }
                jni->DeleteLocalRef(loader_class);
            }
        }
        if (loader != nullptr && jni != nullptr) {
            jni->DeleteLocalRef(loader);
        }
    }

    std::lock_guard<std::mutex> lock(mutex_);
    auto it = index_.find(name);
    if (it != index_.end()) {
        return it->second;
    }
    int32_t idx = static_cast<int32_t>(classes_.size());
    classes_.push_back(info);
    index_.emplace(name, idx);
    return idx;
}

int32_t ClassTable::InternBySignature(const std::string& signature, StringTable* strings) {
    std::string name = SignatureToClassName(signature.c_str());
    std::lock_guard<std::mutex> lock(mutex_);
    auto it = index_.find(name);
    if (it != index_.end()) {
        return it->second;
    }
    ClassInfo info;
    info.name_idx = strings->Intern(name);
    if (!name.empty() && name[0] == '[') {
        info.flags |= 1;
        if (name.size() >= 2 && name[1] != 'L' && name[1] != '[') {
            info.flags |= 4;
        }
    }
    int32_t idx = static_cast<int32_t>(classes_.size());
    classes_.push_back(info);
    index_.emplace(name, idx);
    return idx;
}

// ---------------- StackTree ----------------

uint64_t StackTree::MakeKey(int32_t parent, int32_t method_idx, int32_t line, int32_t bci) {
    uint64_t key = static_cast<uint32_t>(parent);
    key = key * 1000003u + static_cast<uint32_t>(method_idx);
    key = key * 1000003u + static_cast<uint32_t>(line & 0xFFFF);
    key = key * 1000003u + static_cast<uint32_t>(bci & 0xFFFF);
    return key;
}

int32_t StackTree::InternStack(const int32_t* method_indices, const int32_t* line_numbers,
                               const int32_t* bcis, int count) {
    if (count <= 0) return -1;

    std::lock_guard<std::mutex> lock(mutex_);
    int32_t parent = -1;
    // Walk bottom-to-top; input arrays are ordered top-of-stack first, so iterate in reverse.
    for (int i = count - 1; i >= 0; i--) {
        int32_t method_idx = method_indices[i];
        int32_t line = line_numbers != nullptr ? line_numbers[i] : -1;
        int32_t bci = bcis != nullptr ? bcis[i] : 0;

        uint64_t key = MakeKey(parent, method_idx, line, bci);
        auto it = index_.find(key);
        if (it != index_.end()) {
            // On 64-bit hash collision, fall through and allocate a duplicate node; correctness is preserved.
            const Node& existing = nodes_[it->second];
            if (existing.parent == parent && existing.method_idx == method_idx &&
                existing.line_number == line && existing.bci == bci) {
                parent = it->second;
                continue;
            }
        }

        Node node;
        node.parent = parent;
        node.method_idx = method_idx;
        node.line_number = line;
        node.bci = bci;
        int32_t idx = static_cast<int32_t>(nodes_.size());
        nodes_.push_back(node);
        index_[key] = idx;
        parent = idx;
    }
    return parent;
}

int32_t MethodTable::InternNamed(const std::string& class_name,
                                 const std::string& method_name,
                                 const std::string& signature, StringTable* strings) {
    // Join class name, method name, and descriptor with '#'. '#' cannot appear in valid JVM
    // class names, method names, or method descriptors, so distinct triples never collide.
    //
    // Including the descriptor prevents overloaded methods from being merged into a single
    // Call Tree node.
    std::string key = class_name + "#" + method_name + "#" + signature;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        auto it = synthetic_index_.find(key);
        if (it != synthetic_index_.end()) {
            return it->second;
        }
    }

    // Intern strings before acquiring mutex_ to avoid nesting StringTable's lock inside ours.
    MethodInfo info;
    info.class_name_idx = strings->Intern(class_name);
    info.method_name_idx = strings->Intern(method_name);
    info.signature_idx = strings->Intern(signature);

    std::lock_guard<std::mutex> lock(mutex_);
    auto it = synthetic_index_.find(key);
    if (it != synthetic_index_.end()) {
        return it->second;
    }
    int32_t idx = static_cast<int32_t>(methods_.size());
    methods_.push_back(info);
    synthetic_index_[key] = idx;
    return idx;
}

int32_t StackTree::InternChild(int32_t parent, int32_t method_idx) {
    std::lock_guard<std::mutex> lock(mutex_);
    uint64_t key = MakeKey(parent, method_idx, -1, 0);
    auto it = index_.find(key);
    if (it != index_.end()) {
        // On 64-bit hash collision, fall through and allocate a duplicate node; correctness is preserved.
        const Node& existing = nodes_[it->second];
        if (existing.parent == parent && existing.method_idx == method_idx &&
            existing.line_number == -1 && existing.bci == 0) {
            return it->second;
        }
    }
    Node node;
    node.parent = parent;
    node.method_idx = method_idx;
    node.line_number = -1;
    node.bci = 0;
    int32_t idx = static_cast<int32_t>(nodes_.size());
    nodes_.push_back(node);
    index_[key] = idx;
    return idx;
}

// ---------------- Incremental Readers for LiveChannel ----------------
//
// All four tables share the same pattern: acquire mutex_ and append [from, end) to out.
// Implemented explicitly per class rather than via a shared template to keep each table's
// private mutex_ and storage self-contained.

size_t StringTable::SizeLocked() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return values_.size();
}

size_t StringTable::CopyFrom(size_t from, std::vector<std::string>* out) const {
    std::lock_guard<std::mutex> lock(mutex_);
    if (from >= values_.size()) return 0;
    out->insert(out->end(), values_.begin() + static_cast<ptrdiff_t>(from), values_.end());
    return values_.size() - from;
}

std::string StringTable::Get(int32_t index) const {
    std::lock_guard<std::mutex> lock(mutex_);
    if (index < 0 || static_cast<size_t>(index) >= values_.size()) return std::string();
    return values_[static_cast<size_t>(index)];
}

size_t MethodTable::SizeLocked() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return methods_.size();
}

size_t MethodTable::CopyFrom(size_t from, std::vector<MethodInfo>* out) const {
    std::lock_guard<std::mutex> lock(mutex_);
    if (from >= methods_.size()) return 0;
    out->insert(out->end(), methods_.begin() + static_cast<ptrdiff_t>(from), methods_.end());
    return methods_.size() - from;
}

size_t ClassTable::SizeLocked() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return classes_.size();
}

size_t ClassTable::CopyFrom(size_t from, std::vector<ClassInfo>* out) const {
    std::lock_guard<std::mutex> lock(mutex_);
    if (from >= classes_.size()) return 0;
    out->insert(out->end(), classes_.begin() + static_cast<ptrdiff_t>(from), classes_.end());
    return classes_.size() - from;
}

size_t StackTree::SizeLocked() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return nodes_.size();
}

size_t StackTree::CopyFrom(size_t from, std::vector<Node>* out) const {
    std::lock_guard<std::mutex> lock(mutex_);
    if (from >= nodes_.size()) return 0;
    out->insert(out->end(), nodes_.begin() + static_cast<ptrdiff_t>(from), nodes_.end());
    return nodes_.size() - from;
}

}  // namespace vlx
