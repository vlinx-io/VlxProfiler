// Native entry point for the MBean browser.
//
// Actual MBean inspection runs in Java (`io.vlinx.profiler.agent.mbean.MBeanBridge`).
// This layer only forwards the JSON request string and returns the JSON response string.
//
// **Why we do not call MBeanServer directly from C++.** Reading an arbitrarily typed attribute
// value over JNI takes hundreds of lines: one branch per return type, explicit local-ref
// cleanup for every intermediate object, and an exception check after every call. The same
// logic is a few dozen lines in Java. Keeping the JNI boundary minimal eliminates whole
// classes of reference-leak and pending-exception bugs.

#include <jni.h>

#include <mutex>
#include <string>

#include "log.h"
#include "profiler.h"

namespace vlx {
namespace {

constexpr const char* kBridgeClass = "io/vlinx/profiler/agent/mbean/MBeanBridge";

std::mutex g_mutex;
jclass g_bridge_class = nullptr;
jmethodID g_handle_method = nullptr;
bool g_missing_reported = false;
// Cache the read-only flag on the native side first. Agent options are parsed before
// StartCollectors, when Java-side MBeanBridge has often not been loaded yet (-javaagent
// runs later in VM startup), so pushing directly to Java at parse time would be lost.
// We record it here and push it as soon as the bridge resolves.
bool g_read_only = false;
bool g_read_only_pushed = false;

/**
 * Resolves and caches the Java-side MBeanBridge class and entry method.
 *
 * Must be called on a thread attached to the JVM. FindClass uses the class loader associated
 * with the top Java frame on the current thread stack (falling back to the system/bootstrap
 * path when invoked from an attached native thread without Java frames), so a properly attached
 * JNIEnv is required.
 */
bool Resolve(JNIEnv* jni) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_handle_method != nullptr) {
        return true;
    }

    // **Do not latch resolution failure permanently.** Java-side MBeanBridge is loaded by
    // `-javaagent`, whereas native attachment options are processed when collectors start --
    // before the Java agent may have initialized. Latching the first failure would keep
    // reporting "Java component missing" forever even after the Java agent is ready.
    //
    // Retrying is negligible in cost: MBean requests are interactive UI actions occurring
    // at most a few times per second.
    jclass local = jni->FindClass(kBridgeClass);
    if (local == nullptr) {
        jni->ExceptionClear();
        return false;
    }
    jmethodID method = jni->GetStaticMethodID(local, "handle",
                                              "(Ljava/lang/String;)Ljava/lang/String;");
    if (method == nullptr) {
        jni->ExceptionClear();
        jni->DeleteLocalRef(local);
        return false;
    }
    g_bridge_class = static_cast<jclass>(jni->NewGlobalRef(local));
    g_handle_method = method;
    jni->DeleteLocalRef(local);

    // Bridge just connected; push the deferred read-only setting if enabled.
    if (g_read_only && !g_read_only_pushed) {
        jmethodID setter = jni->GetStaticMethodID(g_bridge_class, "setReadOnly", "(Z)V");
        if (setter != nullptr) {
            jni->CallStaticVoidMethod(g_bridge_class, setter, JNI_TRUE);
            if (jni->ExceptionCheck()) {
                jni->ExceptionClear();
            } else {
                g_read_only_pushed = true;
            }
        } else {
            jni->ExceptionClear();
        }
    }
    return true;
}

std::string JsonError(const std::string& message) {
    std::string escaped;
    for (char c : message) {
        if (c == '"' || c == '\\') escaped.push_back('\\');
        escaped.push_back(c);
    }
    return "{\"ok\":false,\"error\":\"" + escaped + "\"}";
}

}  // namespace

/**
 * Handles an MBean request and returns a JSON payload.
 *
 * When the Java agent is absent (`-agentpath` was passed without `-javaagent`), returns an
 * actionable error message rather than leaving the UI blank.
 */
std::string HandleMBeanRequest(Profiler* profiler, const std::string& request) {
    JavaVM* vm = profiler->vm();
    if (vm == nullptr) {
        return JsonError("No JVM reference is available in this process");
    }

    JNIEnv* jni = nullptr;
    bool attached = false;
    if (vm->GetEnv(reinterpret_cast<void**>(&jni), JNI_VERSION_1_8) != JNI_OK) {
        // The live-channel worker thread is not attached to the JVM. Attach as a daemon
        // thread so it never prevents JVM shutdown.
        if (vm->AttachCurrentThreadAsDaemon(reinterpret_cast<void**>(&jni), nullptr) != JNI_OK) {
            return JsonError("Failed to attach thread to JVM for MBean query");
        }
        attached = true;
    }

    std::string result;
    if (!Resolve(jni)) {
        if (!g_missing_reported) {
            g_missing_reported = true;
            VLX_WARN("%s", "Java-side MBeanBridge not found; MBean browser is unavailable. "
                           "Attach with -javaagent:vlx-agent.jar in addition to -agentpath");
        }
        result = JsonError("Java-side vlx agent component is not loaded; cannot query MBeans. "
                           "Include -javaagent:vlx-agent.jar at startup (-agentpath alone is "
                           "not sufficient)");
    } else {
        jstring arg = jni->NewStringUTF(request.c_str());
        auto reply = reinterpret_cast<jstring>(
            jni->CallStaticObjectMethod(g_bridge_class, g_handle_method, arg));
        if (jni->ExceptionCheck()) {
            // Clear the pending exception immediately. Returning with an active JNI exception
            // causes subsequent JNI calls on this thread to fail with unrelated errors.
            jni->ExceptionDescribe();
            jni->ExceptionClear();
            result = JsonError("Target process threw an exception while handling MBean request; "
                               "see target process logs for details");
        } else if (reply == nullptr) {
            result = JsonError("Empty response from Java MBean bridge");
        } else {
            const char* chars = jni->GetStringUTFChars(reply, nullptr);
            result = chars == nullptr ? JsonError("Failed to read MBean response")
                                      : std::string(chars);
            if (chars != nullptr) {
                jni->ReleaseStringUTFChars(reply, chars);
            }
        }
        if (reply != nullptr) jni->DeleteLocalRef(reply);
        if (arg != nullptr) jni->DeleteLocalRef(arg);
    }

    if (attached) {
        vm->DetachCurrentThread();
    }
    return result;
}

/**
 * Records the MBean read-only flag (`mbeanreadonly=true`).
 *
 * <p>Invoked during collector startup when Java-side `MBeanBridge` is typically not loaded
 * yet, so the state is cached natively and pushed to Java in {@link Resolve} once the bridge
 * connects. Until then {@link HandleMBeanRequest} cannot reach Java anyway.
 */
void SetMBeanReadOnly(Profiler* profiler, bool read_only) {
    (void)profiler;
    std::lock_guard<std::mutex> lock(g_mutex);
    g_read_only = read_only;
    g_read_only_pushed = false;
}

}  // namespace vlx
