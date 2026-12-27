// JNI bridge from Java request tracing to the native trace span table.
//
// Kept separate from probe_bridge.cpp because their lifecycles and event volumes differ:
// probe events fire whenever -javaagent and a probe are enabled (often dozens of SQL events
// per request), whereas trace spans are emitted only when trace=true is explicitly set and
// occur only at request boundaries (a few spans per millisecond-scale HTTP request).
// Because this bridge is not on a sub-microsecond hot path, a plain JNI call and mutex suffice.

#include <jni.h>

#include <string>

#include "profiler.h"

extern "C" {

// The Java agent resolves this symbol to check whether the native agent is loaded.
// When -javaagent is used without -agentpath, JNI resolution throws UnsatisfiedLinkError
// and the Java side falls back to in-process context propagation without persisting spans.
JNIEXPORT jboolean JNICALL
Java_io_vlinx_profiler_agent_trace_TraceNative_nativeTraceAvailable(JNIEnv*, jclass) {
    return vlx::Profiler::Instance().ProbesEnabled() ? JNI_TRUE : JNI_FALSE;
}

// Span record layout version. Must match the constant on the Java side before spans are recorded.
//
// Prevents silent ABI skew if vlx-agent.jar and the native library come from different builds
// (for example, when wait_nanos was added as the 9th parameter while an older jar still passed 8).
constexpr jint kSpanLayoutVersion = 2;

JNIEXPORT jint JNICALL
Java_io_vlinx_profiler_agent_trace_TraceNative_nativeSpanLayoutVersion(JNIEnv*, jclass) {
    return kSpanLayoutVersion;
}

// Intentionally exported with the mangled JNI long symbol name (encoding the parameter signature)
// rather than the short name. A short JNI symbol binds regardless of parameter count, which would
// silently read stack garbage on a signature mismatch; the long symbol fails fast with
// UnsatisfiedLinkError so the Java side disables native span recording cleanly.
JNIEXPORT void JNICALL
Java_io_vlinx_profiler_agent_trace_TraceNative_nativeRecordSpan__JJJJIIIJJ(
    JNIEnv*, jclass, jlong trace_hi, jlong trace_lo, jlong span_id, jlong parent_span_id,
    jint flags, jint kind, jint name_idx, jlong duration_nanos, jlong wait_nanos) {
    vlx::Profiler::Instance().RecordTraceSpan(trace_hi, trace_lo, span_id, parent_span_id,
                                              flags, kind, name_idx, duration_nanos,
                                              wait_nanos);
}

JNIEXPORT void JNICALL
Java_io_vlinx_profiler_agent_trace_TraceNative_nativeNoteTraceStat(JNIEnv* jni, jclass,
                                                                   jstring key, jstring value) {
    if (key == nullptr) return;
    const char* key_chars = jni->GetStringUTFChars(key, nullptr);
    const char* value_chars = value == nullptr ? nullptr
                                               : jni->GetStringUTFChars(value, nullptr);
    if (key_chars != nullptr) {
        vlx::Profiler::Instance().NoteTraceStat(
            std::string(key_chars), value_chars == nullptr ? std::string() : std::string(value_chars));
    }
    if (key_chars != nullptr) jni->ReleaseStringUTFChars(key, key_chars);
    if (value_chars != nullptr) jni->ReleaseStringUTFChars(value, value_chars);
}

}  // extern "C"
