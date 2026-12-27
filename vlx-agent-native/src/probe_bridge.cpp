// JNI bridge from Java-side probes to native event tables.
//
// Why JNI: probes must live in Java because only Java bytecode instrumentation can inspect
// types like `PreparedStatement` or `HttpServletRequest`, while event tables, string pools,
// and stack trees live in the native agent that writes snapshots.
//
// Measured costs (macOS / Apple Silicon / JDK 21, best of 10 runs):
//
//   Empty static JNI call                            3.5 ns
//   JNI + mutex-locked append of fixed-size record   6.4 ns
//   Unsafe 64-byte write to off-heap memory          2.0 ns
//   JNI + GetStringUTFChars (76-char SQL)           91.6 ns
//   JNI + GetStackTrace of 32 frames (depth 40)   2403.0 ns
//
// Three design rules follow directly from these numbers:
//
// 1. **JNI call overhead itself is not a bottleneck.** At 3.5 ns per call, bypassing JNI with
//    `sun.misc.Unsafe` off-heap ring buffers saves ~4 ns at the cost of manual ring wraparound,
//    cross-thread memory ordering, and `Unsafe` deprecation in newer JDKs.
//
// 2. **Never pass strings on the hot path.** `GetStringUTFChars` on a 76-char SQL statement
//    costs 91.6 ns -- over 10x the record write itself. Strings are interned once on first
//    sight in exchange for an integer pool index cached on the Java side.
//
// 3. **Stack capture dominates probe cost.** Capturing 32 frames takes ~2.4 us (~400x the
//    record write). Stack depth is therefore configurable via `probestack=`: easily amortized
//    across tens-of-microseconds SQL queries, and tunable down to 0 for high-rate endpoints.

#include <jni.h>

#include <cstring>
#include <string>

#include "profiler.h"

namespace {

// Converts a `jstring` to `std::string`. Used only on cold paths (probe registration and
// first-time payload interning).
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

// Java probes call this method to detect whether the native agent library is loaded.
// When `-javaagent` is attached without `-agentpath`, linkage throws `UnsatisfiedLinkError`,
// which Java catches to fall back to local counting without native event reporting.
JNIEXPORT jboolean JNICALL
Java_io_vlinx_profiler_agent_probe_ProbeNative_nativeAvailable(JNIEnv*, jclass) {
    return vlx::Profiler::Instance().ProbesEnabled() ? JNI_TRUE : JNI_FALSE;
}

// Configured probe stack capture depth (0 = disabled), exposed for Java-side diagnostic logs.
JNIEXPORT jint JNICALL
Java_io_vlinx_profiler_agent_probe_ProbeNative_nativeStackDepth(JNIEnv*, jclass) {
    return vlx::Profiler::Instance().ProbeStackDepth();
}

JNIEXPORT void JNICALL
Java_io_vlinx_profiler_agent_probe_ProbeNative_nativeRegisterProbe(JNIEnv* jni, jclass,
                                                                   jint probe_id, jstring name,
                                                                   jstring display_name,
                                                                   jboolean is_split) {
    vlx::Profiler::Instance().RegisterProbe(probe_id, ToUtf8(jni, name),
                                            ToUtf8(jni, display_name), is_split == JNI_TRUE);
}

// Interns a payload description in the native string pool and returns its index.
// Cold path: Java caches the returned index per distinct string.
JNIEXPORT jint JNICALL
Java_io_vlinx_profiler_agent_probe_ProbeNative_nativeInternPayload(JNIEnv* jni, jclass,
                                                                   jstring payload) {
    if (payload == nullptr) return 0;
    return vlx::Profiler::Instance().strings().Intern(ToUtf8(jni, payload));
}

// Records the first raw statement example for a normalized template ID.
// Cold path: invoked at most once per distinct template.
JNIEXPORT void JNICALL
Java_io_vlinx_profiler_agent_probe_ProbeNative_nativeNoteTemplateSample(JNIEnv* jni, jclass,
                                                                        jint template_id,
                                                                        jstring raw_example) {
    if (raw_example == nullptr) return;
    vlx::Profiler::Instance().NoteTemplateSample(template_id, ToUtf8(jni, raw_example));
}

JNIEXPORT void JNICALL
Java_io_vlinx_profiler_agent_probe_ProbeNative_nativeNoteThrottled(JNIEnv*, jclass, jint probe_id,
                                                                   jlong count) {
    vlx::Profiler::Instance().NoteProbeThrottled(probe_id, count);
}

// Records a key/value diagnostic stat for a probe into snapshot META. Cold path.
JNIEXPORT void JNICALL
Java_io_vlinx_profiler_agent_probe_ProbeNative_nativeNoteProbeStat(JNIEnv* jni, jclass,
                                                                    jint probe_id, jstring key,
                                                                    jstring value) {
    if (key == nullptr || value == nullptr) return;
    vlx::Profiler::Instance().NoteProbeStat(probe_id, ToUtf8(jni, key), ToUtf8(jni, value));
}

// Opens a long-lived control object (e.g., JDBC connection or socket) and returns its ID.
// Cold path: opening a connection takes milliseconds, so capturing an allocation stack here
// is negligible.
JNIEXPORT jlong JNICALL
Java_io_vlinx_profiler_agent_probe_ProbeNative_nativeControlOpen(JNIEnv* jni, jclass,
                                                                  jint probe_id,
                                                                  jstring description) {
    int32_t name_idx = 0;
    if (description != nullptr) {
        name_idx = vlx::Profiler::Instance().strings().Intern(ToUtf8(jni, description));
    }
    return vlx::Profiler::Instance().OpenControlObject(probe_id, name_idx, jni);
}

JNIEXPORT void JNICALL
Java_io_vlinx_profiler_agent_probe_ProbeNative_nativeControlClose(JNIEnv*, jclass, jlong id) {
    vlx::Profiler::Instance().CloseControlObject(id);
}

// Hot path: primitive arguments only, zero object allocations or string conversions.
JNIEXPORT void JNICALL
Java_io_vlinx_profiler_agent_probe_ProbeNative_nativeRecord(JNIEnv* jni, jclass, jint probe_id,
                                                            jint flags, jint payload_idx,
                                                            jint split_idx,
                                                            jlong duration_nanos) {
    vlx::Profiler::Instance().RecordProbeEvent(probe_id, flags, payload_idx, split_idx,
                                               duration_nanos, 0, jni);
}

}  // extern "C"

// ---------------- JVM-level notifications: GC details ----------------
//
// Kept separate from application probes because their lifecycles differ: probes depend on
// per-probe activation, whereas GC detail notifications are active whenever `-javaagent` is
// present.

extern "C" {

// Current relative timestamp on the native snapshot timeline, used by Java to align JMX GC
// notification uptime timestamps against the native monotonic clock.
JNIEXPORT jlong JNICALL
Java_io_vlinx_profiler_agent_jvm_JvmNative_nativeNowNanos(JNIEnv*, jclass) {
    return static_cast<jlong>(vlx::Profiler::Instance().RelativeNow());
}

JNIEXPORT void JNICALL
Java_io_vlinx_profiler_agent_jvm_JvmNative_nativeRecordGcDetail(
    JNIEnv* jni, jclass, jstring collector_name, jstring cause, jlong start_nanos,
    jlong duration_nanos, jlong heap_used_before, jlong heap_used_after, jboolean full) {
    vlx::Profiler::Instance().NoteGcDetail(ToUtf8(jni, collector_name), ToUtf8(jni, cause),
                                           start_nanos, duration_nanos, heap_used_before,
                                           heap_used_after, full == JNI_TRUE);
}

}  // extern "C"
