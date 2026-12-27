// JNI bridge from Java-side bytecode instrumentation mode to the native agent.
//
// Intentionally separate from the probe bridge (probe_bridge.cpp) because call volumes differ
// by three orders of magnitude: probes intercept a handful of high-level entry points with
// 32-frame stack captures, whereas full instrumentation hooks tens of thousands of methods at
// tens of millions of invocations per second.
//
// Two design consequences follow:
//
// 1. Hot instrumented calls never cross JNI. Even a ~3.5 ns JNI transition would cost tens of
//    milliseconds per second at tens of millions of calls. Invocation counts and timings are
//    aggregated entirely in Java per-thread Call Trees and drained in batches when writing a
//    snapshot or flushing live data. Every JNI entry point here is cold-path only (class-load
//    method registration and snapshot/live tree draining).
//
// 2. Instrumented call counts do not go through the probe event table, which enforces per-second
//    rate limiting for unbounded probe streams. Call Trees naturally converge to a bounded set
//    of call paths and must record exact invocation counts without rate-limit truncation.

#include <jni.h>

#include <string>

#include "profiler.h"
#include "trigger_engine.h"

namespace {

// Converts a jstring to UTF-8 std::string (cold path only).
std::string ToUtf8(JNIEnv* jni, jstring value) {
    if (jni == nullptr || value == nullptr) return std::string();
    const char* chars = jni->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return std::string();
    std::string result(chars);
    jni->ReleaseStringUTFChars(value, chars);
    return result;
}

}  // namespace

extern "C" {

// Java checks whether this native method resolves to detect the native agent, and uses its return
// value to check whether instrumentation mode is enabled.
JNIEXPORT jboolean JNICALL
Java_io_vlinx_profiler_agent_instrument_InstrumentNative_nativeInstrumentEnabled(JNIEnv*, jclass) {
    return vlx::Profiler::Instance().InstrumentEnabled() ? JNI_TRUE : JNI_FALSE;
}

// Returns the instrumentation method filter configured on the native agent so `mode=instrument`
// and its filter live in a single agent option string rather than split across -agentpath and -javaagent.
JNIEXPORT jstring JNICALL
Java_io_vlinx_profiler_agent_instrument_InstrumentNative_nativeInstrumentFilter(JNIEnv* jni,
                                                                                jclass) {
    return jni->NewStringUTF(vlx::Profiler::Instance().InstrumentFilterText().c_str());
}

// Interns an instrumented method and returns its MethodTable index (called once per method at transform time).
//
// The returned ID is baked directly into the instrumented bytecode so Java and native share a
// single method numbering table.
JNIEXPORT jint JNICALL
Java_io_vlinx_profiler_agent_instrument_InstrumentNative_nativeInternMethod(
    JNIEnv* jni, jclass, jstring class_name, jstring method_name, jstring signature) {
    return vlx::Profiler::Instance().InternInstrumentMethod(
        ToUtf8(jni, class_name), ToUtf8(jni, method_name), ToUtf8(jni, signature));
}

// Finds or creates a child node in the shared StackTree (called once per tree node during drain).
//
// Sharing StackTree with CPU sampling lets the engine render both modes in the same Call Tree views.
JNIEXPORT jint JNICALL
Java_io_vlinx_profiler_agent_instrument_InstrumentNative_nativeInternNode(JNIEnv*, jclass,
                                                                          jint parent_node,
                                                                          jint method_id) {
    return vlx::Profiler::Instance().InternInstrumentNode(parent_node, method_id);
}

// Records aggregated invocation count and total duration for one (node_id, thread_id) pair during drain.
JNIEXPORT void JNICALL
Java_io_vlinx_profiler_agent_instrument_InstrumentNative_nativeAddCall(JNIEnv*, jclass,
                                                                       jint node_id,
                                                                       jint thread_id,
                                                                       jlong invocations,
                                                                       jlong total_nanos) {
    vlx::Profiler::Instance().AddInstrumentCall(node_id, thread_id, invocations, total_nanos);
}

// Returns the current thread's index in the native ThreadRegistry (called once when a thread initializes its tree).
//
// Reads ThreadRegistry TLS directly so thread IDs match snapshot thread table indices rather than
// JVM-internal thread IDs.
JNIEXPORT jint JNICALL
Java_io_vlinx_profiler_agent_instrument_InstrumentNative_nativeCurrentThreadId(JNIEnv*, jclass) {
    vlx::ThreadLocalData* tls = vlx::ThreadRegistry::CurrentUnsafe();
    return tls != nullptr ? tls->thread_id : -1;
}

// Records an instrumentation diagnostic/stat key-value pair into snapshot META (cold path).
JNIEXPORT void JNICALL
Java_io_vlinx_profiler_agent_instrument_InstrumentNative_nativeNoteStat(JNIEnv* jni, jclass,
                                                                        jstring key,
                                                                        jstring value) {
    if (key == nullptr || value == nullptr) return;
    vlx::Profiler::Instance().NoteInstrumentStat(ToUtf8(jni, key), ToUtf8(jni, value));
}

// Registers the Java drain callback invoked before writing snapshots (called once at startup).
JNIEXPORT void JNICALL
Java_io_vlinx_profiler_agent_instrument_InstrumentNative_nativeArmDrain(JNIEnv* jni, jclass) {
    vlx::Profiler::Instance().ArmInstrumentDrain(jni);
}

}  // extern "C"

// ---------------- Method Invocation Triggers ----------------
//
// Distinct from Call Tree instrumentation above, grouped here only because both use Java bytecode
// transformers. Method triggers watch one or two user-specified methods where each invocation may
// fire trigger actions (such as saving a snapshot or taking a heap dump), so crossing JNI on every
// matched call is negligible.

extern "C" {

// Returns the number of configured method triggers so the Java agent skips installing the class
// transformer altogether when zero method triggers are configured.
JNIEXPORT jint JNICALL
Java_io_vlinx_profiler_agent_trigger_MethodTriggerNative_nativeMethodTriggerCount(JNIEnv*, jclass) {
    vlx::TriggerEngine* engine = vlx::CurrentTriggerEngine();
    return engine == nullptr ? 0 : engine->MethodTriggerCount();
}

JNIEXPORT jstring JNICALL
Java_io_vlinx_profiler_agent_trigger_MethodTriggerNative_nativeMethodTriggerMethod(JNIEnv* jni,
                                                                                    jclass,
                                                                                    jint index) {
    vlx::TriggerEngine* engine = vlx::CurrentTriggerEngine();
    std::string method = engine == nullptr ? std::string() : engine->MethodTriggerMethod(index);
    return jni->NewStringUTF(method.c_str());
}

JNIEXPORT jboolean JNICALL
Java_io_vlinx_profiler_agent_trigger_MethodTriggerNative_nativeMethodTriggerWantsArgs(
    JNIEnv*, jclass, jint index) {
    vlx::TriggerEngine* engine = vlx::CurrentTriggerEngine();
    return engine != nullptr && engine->MethodTriggerWantsArgs(index) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_io_vlinx_profiler_agent_trigger_MethodTriggerNative_nativeMethodTriggerWantsArgValues(
    JNIEnv*, jclass, jint index) {
    vlx::TriggerEngine* engine = vlx::CurrentTriggerEngine();
    return engine != nullptr && engine->MethodTriggerWantsArgValues(index) ? JNI_TRUE : JNI_FALSE;
}

// Invoked when a watched trigger method executes; forwards the Java-formatted context to TriggerEngine.
JNIEXPORT void JNICALL
Java_io_vlinx_profiler_agent_trigger_MethodTriggerNative_nativeFireMethodTrigger(
    JNIEnv* jni, jclass, jint index, jstring description) {
    vlx::TriggerEngine* engine = vlx::CurrentTriggerEngine();
    if (engine == nullptr) return;
    engine->FireMethodCall(index, ToUtf8(jni, description));
}

}  // extern "C"

#include "cpu_recording.h"
#include <array>
#include <mutex>
namespace {
struct CpuRecordingEntry { jclass runtime = nullptr; jmethodID snapshot = nullptr; jmethodID control = nullptr; jmethodID global_probe = nullptr; };
std::mutex cpu_recording_mutex;
std::array<CpuRecordingEntry, 4> cpu_recordings;
CpuRecordingEntry CpuEntry(int lane) {
    std::lock_guard<std::mutex> guard(cpu_recording_mutex);
    return lane > 0 && lane < 4 ? cpu_recordings[lane] : CpuRecordingEntry{};
}
}
extern "C" JNIEXPORT jboolean JNICALL
Java_io_vlinx_profiler_agent_instrument_CpuRecordingNative_nativeRegister__IILjava_lang_Class_2(
    JNIEnv* jni, jclass, jint version, jint lane, jclass runtime) {
    if (version != vlx::kCpuRecordingBridgeVersion || lane < 1 || lane > 3 || runtime == nullptr) return JNI_FALSE;
    jmethodID snapshot = jni->GetStaticMethodID(runtime, "snapshot", "()[B");
    if (jni->ExceptionCheck()) { jni->ExceptionClear(); return JNI_FALSE; }
    jmethodID control = jni->GetStaticMethodID(runtime, "control", "(ILjava/lang/String;)Ljava/lang/String;");
    if (jni->ExceptionCheck()) { jni->ExceptionClear(); return JNI_FALSE; }
    jmethodID global_probe = nullptr;
    if (lane == 3) {
        global_probe = jni->GetStaticMethodID(runtime, "setGlobalRecording", "(Z)V");
        if (jni->ExceptionCheck()) { jni->ExceptionClear(); global_probe = nullptr; }
    }
    std::lock_guard<std::mutex> guard(cpu_recording_mutex);
    if (cpu_recordings[lane].runtime != nullptr) return JNI_FALSE;
    jclass ref = static_cast<jclass>(jni->NewGlobalRef(runtime));
    if (ref == nullptr || jni->ExceptionCheck()) { jni->ExceptionClear(); return JNI_FALSE; }
    cpu_recordings[lane] = {ref, snapshot, control, global_probe};
    return JNI_TRUE;
}
namespace vlx {
std::vector<uint8_t> CpuRecordingSnapshot(JNIEnv* jni, int lane) {
    std::vector<uint8_t> bytes;
    if (jni == nullptr) return bytes;
    CpuRecordingEntry e = CpuEntry(lane);
    if (e.runtime == nullptr) return bytes;
    jbyteArray result = static_cast<jbyteArray>(jni->CallStaticObjectMethod(e.runtime, e.snapshot));
    if (jni->ExceptionCheck()) { jni->ExceptionClear(); return bytes; }
    if (result == nullptr) return bytes;
    jsize size = jni->GetArrayLength(result);
    if (size > 0 && static_cast<size_t>(size) <= kCpuRecordingMaxBytes) {
        try {
            bytes.resize(size);
            jni->GetByteArrayRegion(result, 0, size, reinterpret_cast<jbyte*>(bytes.data()));
        } catch (...) { bytes.clear(); }
        if (jni->ExceptionCheck()) { jni->ExceptionClear(); bytes.clear(); }
    }
    jni->DeleteLocalRef(result);
    return bytes;
}
void CpuRecordingSetGlobalProbe(JavaVM* vm, bool on) {
    CpuRecordingEntry e = CpuEntry(3);
    if (vm == nullptr || e.runtime == nullptr || e.global_probe == nullptr) return;
    JNIEnv* jni = nullptr;
    bool attached = false;
    jint state = vm->GetEnv(reinterpret_cast<void**>(&jni), JNI_VERSION_1_6);
    if (state == JNI_EDETACHED) {
        if (vm->AttachCurrentThreadAsDaemon(reinterpret_cast<void**>(&jni), nullptr) != JNI_OK) return;
        attached = true;
    } else if (state != JNI_OK) return;
    jni->CallStaticVoidMethod(e.runtime, e.global_probe, static_cast<jboolean>(on));
    if (jni->ExceptionCheck()) jni->ExceptionClear();
    if (attached) vm->DetachCurrentThread();
}
bool CpuRecordingControl(JNIEnv* jni, int command, const std::string& arg, std::string* result) {
    if (command < 24 || command > 35 || jni == nullptr) { *result = "CPU recording runtime unavailable"; return false; }
    int lane = 1+(command-24)/4;
    CpuRecordingEntry e = CpuEntry(lane);
    if (e.runtime == nullptr) { *result = "CPU recording capability unavailable; update matching agent JAR/native and enable instrumentation"; return false; }
    jstring argument = jni->NewStringUTF(arg.c_str());
    if (jni->ExceptionCheck()) { jni->ExceptionClear(); *result = "CPU recording argument unavailable"; return false; }
    jstring reply = static_cast<jstring>(jni->CallStaticObjectMethod(e.runtime, e.control, (command - 24) % 4, argument));
    jni->DeleteLocalRef(argument);
    if (jni->ExceptionCheck()) { jni->ExceptionClear(); *result = "CPU recording control failed"; return false; }
    *result = reply == nullptr ? "ERROR:empty control response" : ToUtf8(jni, reply);
    if (reply != nullptr) jni->DeleteLocalRef(reply);
    return result->compare(0, 6, "ERROR:") != 0;
}
}
extern "C" JNIEXPORT jint JNICALL
Java_io_vlinx_profiler_agent_instrument_CpuRecordingNative_nativeBridgeVersion(JNIEnv*, jclass) { return vlx::kCpuRecordingBridgeVersion; }
extern "C" JNIEXPORT jint JNICALL
Java_io_vlinx_profiler_agent_instrument_CpuRecordingNative_nativeInternMethod__Ljava_lang_String_2Ljava_lang_String_2Ljava_lang_String_2(
    JNIEnv* jni, jclass, jstring cls, jstring name, jstring descriptor) {
    try { return vlx::Profiler::Instance().InternInstrumentMethod(ToUtf8(jni,cls),ToUtf8(jni,name),ToUtf8(jni,descriptor)); }
    catch (...) { if (jni->ExceptionCheck()) jni->ExceptionClear(); return -1; }
}
