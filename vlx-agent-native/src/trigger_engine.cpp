#include "trigger_engine.h"

#include <cstdio>
#include <cstring>
#include <ctime>
#include <chrono>
#include <string>

#include "log.h"
#include "profiler.h"

#if defined(VLX_UNIX)
#include <sys/resource.h>
#include <unistd.h>
#elif defined(VLX_WINDOWS)
#define NOMINMAX
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <process.h>
#endif

namespace vlx {
namespace {

// Polling loop tick interval. Each condition tracks its own schedule; this tick bounds detection
// latency to 100 ms without burning CPU in tight spin-waits.
constexpr int64_t kTickNanos = 100LL * 1000 * 1000;

// Distinct bookmark color for trigger-generated bookmarks so they stand out from manual bookmarks in the UI.
constexpr int32_t kTriggerBookmarkColor = 0xFF8C00;

// Process-wide engine pointer used by free-function JVMTI event callbacks.
TriggerEngine* g_engine = nullptr;

int64_t ReadProcessCpuNanos() {
#if defined(VLX_UNIX)
    struct rusage usage;
    if (getrusage(RUSAGE_SELF, &usage) != 0) return -1;
    int64_t user = static_cast<int64_t>(usage.ru_utime.tv_sec) * 1000000000LL +
                   static_cast<int64_t>(usage.ru_utime.tv_usec) * 1000LL;
    int64_t sys = static_cast<int64_t>(usage.ru_stime.tv_sec) * 1000000000LL +
                  static_cast<int64_t>(usage.ru_stime.tv_usec) * 1000LL;
    return user + sys;
#elif defined(VLX_WINDOWS)
    FILETIME creation, exit, kernel, user;
    if (!::GetProcessTimes(::GetCurrentProcess(), &creation, &exit, &kernel, &user)) return -1;
    auto to_nanos = [](const FILETIME& ft) {
        ULARGE_INTEGER v;
        v.LowPart = ft.dwLowDateTime;
        v.HighPart = ft.dwHighDateTime;
        return static_cast<int64_t>(v.QuadPart) * 100LL;
    };
    return to_nanos(user) + to_nanos(kernel);
#else
    return -1;
#endif
}

int CpuCount() {
#if defined(VLX_UNIX)
    long n = sysconf(_SC_NPROCESSORS_ONLN);
    return n > 0 ? static_cast<int>(n) : 1;
#elif defined(VLX_WINDOWS)
    SYSTEM_INFO info;
    ::GetSystemInfo(&info);
    return info.dwNumberOfProcessors > 0 ? static_cast<int>(info.dwNumberOfProcessors) : 1;
#else
    return 1;
#endif
}

int CurrentPid() {
#if defined(VLX_UNIX)
    return static_cast<int>(getpid());
#elif defined(VLX_WINDOWS)
    return static_cast<int>(::GetCurrentProcessId());
#else
    return 0;
#endif
}

std::string NowStamp() {
    std::time_t now = std::time(nullptr);
    std::tm tm_buf;
#if defined(VLX_WINDOWS)
    localtime_s(&tm_buf, &now);
#else
    localtime_r(&now, &tm_buf);
#endif
    char buf[32];
    std::strftime(buf, sizeof(buf), "%Y%m%d-%H%M%S", &tm_buf);
    return buf;
}

// Sanitize a trigger name for use in output filenames by replacing path separators and
// control/reserved ASCII characters while preserving non-ASCII UTF-8 bytes intact.
std::string SanitizeForFilename(const std::string& raw) {
    std::string out;
    for (unsigned char c : raw) {
        if (c < 0x80 && (std::strchr("/\\:*?\"<>| \t", c) != nullptr || c < 0x20)) {
            out.push_back('-');
        } else {
            out.push_back(static_cast<char>(c));
        }
    }
    if (out.empty()) out = "trigger";
    return out;
}

std::string ReplaceAll(std::string text, const std::string& from, const std::string& to) {
    if (from.empty()) return text;
    size_t pos = 0;
    while ((pos = text.find(from, pos)) != std::string::npos) {
        text.replace(pos, from.size(), to);
        pos += to.size();
    }
    return text;
}

// Convert "Lcom/foo/Bar;" to "com.foo.Bar"; leave array and primitive descriptors as-is.
std::string PrettyClassName(const char* signature) {
    if (signature == nullptr) return "?";
    std::string s = signature;
    if (s.size() > 2 && s.front() == 'L' && s.back() == ';') {
        s = s.substr(1, s.size() - 2);
    }
    for (char& c : s) {
        if (c == '/') c = '.';
    }
    return s;
}

std::string DescribeThreadState(jint state) {
    if ((state & JVMTI_THREAD_STATE_ALIVE) == 0) {
        return (state & JVMTI_THREAD_STATE_TERMINATED) != 0 ? "TERMINATED" : "NEW";
    }
    std::string s;
    if ((state & JVMTI_THREAD_STATE_BLOCKED_ON_MONITOR_ENTER) != 0) s = "BLOCKED";
    else if ((state & JVMTI_THREAD_STATE_WAITING_INDEFINITELY) != 0) s = "WAITING";
    else if ((state & JVMTI_THREAD_STATE_WAITING_WITH_TIMEOUT) != 0) s = "TIMED_WAITING";
    else if ((state & JVMTI_THREAD_STATE_RUNNABLE) != 0) s = "RUNNABLE";
    else s = "ALIVE";
    if ((state & JVMTI_THREAD_STATE_SLEEPING) != 0) s += " (sleeping)";
    if ((state & JVMTI_THREAD_STATE_IN_NATIVE) != 0) s += " (native)";
    if ((state & JVMTI_THREAD_STATE_SUSPENDED) != 0) s += " (suspended)";
    if ((state & JVMTI_THREAD_STATE_INTERRUPTED) != 0) s += " (interrupted)";
    return s;
}

// Format a single frame as "ClassName.methodName(signature) @bci".
std::string DescribeFrame(jvmtiEnv* jvmti, jmethodID method, jlocation location) {
    char* method_name = nullptr;
    char* method_sig = nullptr;
    std::string text;
    if (jvmti->GetMethodName(method, &method_name, &method_sig, nullptr) != JVMTI_ERROR_NONE) {
        return "<method info lost>";
    }
    jclass declaring = nullptr;
    if (jvmti->GetMethodDeclaringClass(method, &declaring) == JVMTI_ERROR_NONE &&
        declaring != nullptr) {
        char* class_sig = nullptr;
        if (jvmti->GetClassSignature(declaring, &class_sig, nullptr) == JVMTI_ERROR_NONE) {
            text += PrettyClassName(class_sig);
            jvmti->Deallocate(reinterpret_cast<unsigned char*>(class_sig));
        }
    }
    text += ".";
    text += method_name != nullptr ? method_name : "?";
    if (method_sig != nullptr) text += method_sig;
    if (location >= 0) text += " @" + std::to_string(static_cast<long long>(location));

    jvmti->Deallocate(reinterpret_cast<unsigned char*>(method_name));
    jvmti->Deallocate(reinterpret_cast<unsigned char*>(method_sig));
    return text;
}

// Intern the monitor object's class in the snapshot class table, or return -1 on failure.
int32_t ClassIdOf(Profiler* profiler, JNIEnv* jni, jobject obj) {
    if (obj == nullptr || jni == nullptr) return -1;
    jclass klass = jni->GetObjectClass(obj);
    if (klass == nullptr) return -1;
    int32_t id = profiler->classes().Intern(profiler->jvmti(), jni, klass,
                                            &profiler->strings());
    jni->DeleteLocalRef(klass);
    return id;
}

// Format a monitor object for text dumps as "ClassName@identityHashHex".
std::string DescribeMonitor(jvmtiEnv* jvmti, JNIEnv* jni, jobject obj) {
    if (obj == nullptr || jni == nullptr) return "?";
    std::string text;
    jclass klass = jni->GetObjectClass(obj);
    if (klass != nullptr) {
        char* sig = nullptr;
        if (jvmti->GetClassSignature(klass, &sig, nullptr) == JVMTI_ERROR_NONE) {
            text = PrettyClassName(sig);
            jvmti->Deallocate(reinterpret_cast<unsigned char*>(sig));
        }
        jni->DeleteLocalRef(klass);
    }
    jint hash = 0;
    if (jvmti->GetObjectHashCode(obj, &hash) == JVMTI_ERROR_NONE) {
        char buf[32];
        std::snprintf(buf, sizeof(buf), "@%x", static_cast<unsigned>(hash));
        text += buf;
    }
    return text;
}

// Free the waiter arrays and local references allocated by JVMTI GetObjectMonitorUsage.
void ReleaseMonitorWaiters(jvmtiEnv* jvmti, JNIEnv* jni, jvmtiMonitorUsage* usage) {
    auto release = [&](jthread* list, jint n) {
        if (list == nullptr) return;
        if (jni != nullptr) {
            for (jint i = 0; i < n; i++) {
                if (list[i] != nullptr) jni->DeleteLocalRef(list[i]);
            }
        }
        jvmti->Deallocate(reinterpret_cast<unsigned char*>(list));
    };
    release(usage->waiters, usage->waiter_count);
    release(usage->notify_waiters, usage->notify_waiter_count);
}

// Return the current thread's JNIEnv if attached, or nullptr otherwise.
JNIEnv* CurrentJniEnv(JavaVM* vm) {
    if (vm == nullptr) return nullptr;
    JNIEnv* jni = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&jni), JNI_VERSION_1_6) != JNI_OK) return nullptr;
    return jni;
}

void JNICALL OnResourceExhausted(jvmtiEnv* jvmti, JNIEnv* jni, jint flags, const void* reserved,
                                 const char* description) {
    if (g_engine != nullptr) {
        g_engine->FireResourceExhausted(flags, description);
    }
}


// Format the caller identity passed into guarded profiler operations (shared with live control commands).
std::string TriggerLabel(const TriggerDefinition& trigger) {
    return "trigger '" + trigger.name + "'";
}

}  // namespace

TriggerEngine::TriggerEngine(Profiler* profiler, TriggerConfig config)
    : profiler_(profiler), config_(std::move(config)) {
    states_.resize(config_.triggers.size());
    // Index enabled methodCall triggers in dense 0-based order so the Java agent can embed
    // stable trigger ordinals into instrumented bytecode constants.
    for (size_t i = 0; i < config_.triggers.size(); i++) {
        const TriggerDefinition& t = config_.triggers[i];
        if (t.enabled && t.condition.kind == TriggerConditionKind::kMethodCall) {
            method_triggers_.push_back(i);
        }
    }
    g_engine = this;
}

TriggerEngine::~TriggerEngine() {
    Stop();
    if (g_engine == this) g_engine = nullptr;
}

TriggerEngine* CurrentTriggerEngine() {
    return g_engine;
}

int TriggerEngine::MethodTriggerCount() const {
    return static_cast<int>(method_triggers_.size());
}

int TriggerEngine::MethodTriggerIndexOf(int index) const {
    if (index < 0 || static_cast<size_t>(index) >= method_triggers_.size()) return -1;
    return static_cast<int>(method_triggers_[index]);
}

std::string TriggerEngine::MethodTriggerMethod(int index) const {
    int at = MethodTriggerIndexOf(index);
    return at < 0 ? std::string() : config_.triggers[at].condition.method;
}

bool TriggerEngine::MethodTriggerWantsArgs(int index) const {
    int at = MethodTriggerIndexOf(index);
    if (at < 0) return false;
    for (const TriggerAction& a : config_.triggers[at].actions) {
        if (a.kind == TriggerActionKind::kPrintMethodCall) return true;
    }
    return false;
}

bool TriggerEngine::MethodTriggerWantsArgValues(int index) const {
    int at = MethodTriggerIndexOf(index);
    if (at < 0) return false;
    for (const TriggerAction& a : config_.triggers[at].actions) {
        if (a.kind == TriggerActionKind::kPrintMethodCall && a.print_arg_values) return true;
    }
    return false;
}

void TriggerEngine::FireMethodCall(int index, const std::string& description) {
    int at = MethodTriggerIndexOf(index);
    if (at < 0) return;
    // Store the call description under action_mutex_ before calling Fire so concurrent
    // application threads cannot overwrite last_method_call_ mid-execution.
    std::lock_guard<std::recursive_mutex> lock(action_mutex_);
    last_method_call_ = description;
    Fire(static_cast<size_t>(at), "method invoked: " + description);
    last_method_call_.clear();
}

bool TriggerEngine::HasCondition(TriggerConditionKind kind) const {
    for (const TriggerDefinition& t : config_.triggers) {
        if (t.enabled && t.condition.kind == kind) return true;
    }
    return false;
}

bool TriggerEngine::HasAction(TriggerActionKind kind) const {
    for (const TriggerDefinition& t : config_.triggers) {
        if (!t.enabled) continue;
        for (const TriggerAction& a : t.actions) {
            if (a.kind == kind) return true;
        }
    }
    return false;
}

// Request auxiliary JVMTI capabilities during Agent_OnLoad.
//
// Uses a separate jvmtiEnv so trigger callbacks and capabilities never disturb the primary
// profiler jvmtiEnv's callback table (especially ClassLoad required by AsyncGetCallTrace).
void TriggerEngine::PrepareEarly(JavaVM* vm) {
    vm_ = vm;
    const bool wants_oom = HasCondition(TriggerConditionKind::kOutOfMemory);
    // Both thread dumps and monitor dumps inspect monitor ownership and contention, and live
    // sessions may request on-demand thread dumps at any time.
    const bool wants_monitors = !profiler_->options().server_host.empty() ||
                                HasAction(TriggerActionKind::kMonitorDump) ||
                                HasAction(TriggerActionKind::kThreadDump);
    if (!wants_oom && !wants_monitors) return;

    jvmtiEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JVMTI_VERSION_1_2) != JNI_OK || env == nullptr) {
        VLX_WARN("Trigger engine failed to acquire auxiliary JVMTI environment; "
                 "resource-exhausted triggers and monitor details in dumps are unavailable");
        return;
    }

    jvmtiCapabilities caps;
    std::memset(&caps, 0, sizeof(caps));
    if (wants_oom) {
        caps.can_generate_resource_exhaustion_heap_events = 1;
        caps.can_generate_resource_exhaustion_threads_events = 1;
    }
    if (wants_monitors) {
        caps.can_get_owned_monitor_info = 1;
        caps.can_get_current_contended_monitor = 1;
        caps.can_get_monitor_info = 1;
    }
    jvmtiError err = env->AddCapabilities(&caps);
    if (err != JVMTI_ERROR_NONE) {
        // Retry capability groups individually so one unsupported group does not forfeit the other.
        VLX_WARN("Trigger engine failed to acquire all requested JVMTI capabilities at once "
                 "(error %d); retrying individually", err);
        jvmtiCapabilities one;
        if (wants_oom) {
            std::memset(&one, 0, sizeof(one));
            one.can_generate_resource_exhaustion_heap_events = 1;
            one.can_generate_resource_exhaustion_threads_events = 1;
            if (env->AddCapabilities(&one) != JVMTI_ERROR_NONE) {
                VLX_WARN("JVM declined resource exhaustion capabilities; oom triggers will not fire");
            }
        }
        if (wants_monitors) {
            std::memset(&one, 0, sizeof(one));
            one.can_get_owned_monitor_info = 1;
            one.can_get_current_contended_monitor = 1;
            one.can_get_monitor_info = 1;
            if (env->AddCapabilities(&one) != JVMTI_ERROR_NONE) {
                VLX_WARN("JVM declined monitor capabilities; dumps will include thread states and stacks only");
            } else {
                aux_monitor_caps_ = true;
            }
        }
    } else {
        aux_monitor_caps_ = wants_monitors;
    }

    if (wants_oom) {
        jvmtiEventCallbacks callbacks;
        std::memset(&callbacks, 0, sizeof(callbacks));
        callbacks.ResourceExhausted = &OnResourceExhausted;
        env->SetEventCallbacks(&callbacks, sizeof(callbacks));
        if (env->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_RESOURCE_EXHAUSTED, nullptr) !=
            JVMTI_ERROR_NONE) {
            VLX_WARN("Failed to enable JVMTI ResourceExhausted event; oom triggers will not fire");
        }
    }
    aux_jvmti_ = env;
}

bool TriggerEngine::Start(std::string* error) {
    if (config_.triggers.empty()) return true;
    if (vm_ == nullptr) vm_ = profiler_->vm();

    for (const TriggerDefinition& t : config_.triggers) {
        VLX_INFO("Trigger %s", DescribeTrigger(t).c_str());
    }

    // Do not spawn the background thread when no polled conditions are configured.
    bool needs_polling = HasCondition(TriggerConditionKind::kTimer) ||
                         HasCondition(TriggerConditionKind::kHeapUsage) ||
                         HasCondition(TriggerConditionKind::kCpuLoad);
    if (!needs_polling) return true;

    running_.store(true, std::memory_order_release);
    finished_.store(false, std::memory_order_release);
    thread_ = std::thread([this]() { Run(); });
    return true;
}

void TriggerEngine::Stop() {
    if (!running_.exchange(false)) {
        if (thread_.joinable()) thread_.join();
        return;
    }
    // Wait up to 3 seconds for the JVM-attached polling thread to detach cleanly before JVM
    // teardown; detach if it is still blocked inside a long heap walk so shutdown cannot hang.
    for (int i = 0; i < 300 && !finished_.load(std::memory_order_acquire); i++) {
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    if (finished_.load(std::memory_order_acquire)) {
        if (thread_.joinable()) thread_.join();
    } else if (thread_.joinable()) {
        VLX_WARN("Trigger polling thread did not finish within 3 seconds; detaching to avoid blocking JVM shutdown");
        thread_.detach();
    }
}

void TriggerEngine::Run() {
    JNIEnv* jni = nullptr;
    if (vm_->AttachCurrentThreadAsDaemon(reinterpret_cast<void**>(&jni), nullptr) != JNI_OK) {
        VLX_ERROR("Failed to attach trigger polling thread to JVM; polled trigger conditions are disabled");
        finished_.store(true, std::memory_order_release);
        return;
    }

    const int64_t start = NanoTime();
    for (size_t i = 0; i < config_.triggers.size(); i++) {
        const TriggerCondition& cond = config_.triggers[i].condition;
        int64_t period = cond.interval_nanos > 0 ? cond.interval_nanos : kTickNanos * 10;
        // Timers fire first at delay + period, whereas threshold conditions begin polling after delay.
        states_[i].next_poll_nanos =
            start + cond.delay_nanos +
            (config_.triggers[i].condition.kind == TriggerConditionKind::kTimer ? period : 0);
    }

    while (running_.load(std::memory_order_acquire)) {
        int64_t now = NanoTime();
        for (size_t i = 0; i < config_.triggers.size(); i++) {
            const TriggerDefinition& trigger = config_.triggers[i];
            if (!trigger.enabled) continue;
            switch (trigger.condition.kind) {
                case TriggerConditionKind::kTimer:
                case TriggerConditionKind::kHeapUsage:
                case TriggerConditionKind::kCpuLoad:
                    break;
                default:
                    continue;
            }
            if (now < states_[i].next_poll_nanos) continue;
            int64_t period = trigger.condition.interval_nanos > 0 ? trigger.condition.interval_nanos
                                                                  : 1000LL * 1000 * 1000;
            states_[i].next_poll_nanos = now + period;

            std::string why;
            if (EvaluatePolled(trigger, &states_[i], now, jni, &why)) {
                Fire(i, why);
            }
            if (!running_.load(std::memory_order_acquire)) break;
        }
        std::this_thread::sleep_for(std::chrono::nanoseconds(kTickNanos));
    }

    if (runtime_obj_ != nullptr) {
        jni->DeleteGlobalRef(runtime_obj_);
        runtime_obj_ = nullptr;
    }
    vm_->DetachCurrentThread();
    finished_.store(true, std::memory_order_release);
}

bool TriggerEngine::EvaluatePolled(const TriggerDefinition& trigger, TriggerState* state,
                                   int64_t now, JNIEnv* jni, std::string* why) {
    if (trigger.condition.kind == TriggerConditionKind::kTimer) {
        *why = "timer elapsed";
        return true;
    }

    int value = -1;
    const char* label = nullptr;
    if (trigger.condition.kind == TriggerConditionKind::kHeapUsage) {
        value = ReadHeapUsagePercent(jni);
        label = "heap usage";
    } else {
        value = ReadCpuLoadPercent(now);
        label = "CPU load";
    }
    if (value < 0) return false;

    // Edge-triggered evaluation: fire once upon reaching the threshold and re-arm only after
    // dropping below the threshold to avoid repeated snapshots under sustained high load.
    if (value < trigger.condition.threshold_percent) {
        if (!state->armed) {
            VLX_DEBUG("Trigger '%s' %s dropped back to %d%%; re-armed",
                      trigger.name.c_str(), label, value);
        }
        state->armed = true;
        return false;
    }
    if (!state->armed) return false;
    state->armed = false;
    char buf[128];
    std::snprintf(buf, sizeof(buf), "%s reached %d%% (threshold %d%%)", label, value,
                  trigger.condition.threshold_percent);
    *why = buf;
    return true;
}

bool TriggerEngine::ResolveRuntimeMethods(JNIEnv* jni) {
    if (runtime_resolved_) return runtime_obj_ != nullptr;
    runtime_resolved_ = true;
    if (jni == nullptr) return false;

    jclass runtime_class = jni->FindClass("java/lang/Runtime");
    if (runtime_class == nullptr) {
        jni->ExceptionClear();
        return false;
    }
    jmethodID get_runtime =
        jni->GetStaticMethodID(runtime_class, "getRuntime", "()Ljava/lang/Runtime;");
    if (get_runtime == nullptr) {
        jni->ExceptionClear();
        jni->DeleteLocalRef(runtime_class);
        return false;
    }
    jobject runtime = jni->CallStaticObjectMethod(runtime_class, get_runtime);
    if (jni->ExceptionCheck()) {
        jni->ExceptionClear();
        jni->DeleteLocalRef(runtime_class);
        return false;
    }
    runtime_obj_ = jni->NewGlobalRef(runtime);
    total_memory_method_ = jni->GetMethodID(runtime_class, "totalMemory", "()J");
    free_memory_method_ = jni->GetMethodID(runtime_class, "freeMemory", "()J");
    max_memory_method_ = jni->GetMethodID(runtime_class, "maxMemory", "()J");
    jni->DeleteLocalRef(runtime);
    jni->DeleteLocalRef(runtime_class);
    return runtime_obj_ != nullptr && total_memory_method_ != nullptr &&
           free_memory_method_ != nullptr && max_memory_method_ != nullptr;
}

int TriggerEngine::ReadHeapUsagePercent(JNIEnv* jni) {
    if (!ResolveRuntimeMethods(jni)) return -1;
    jlong total = jni->CallLongMethod(runtime_obj_, total_memory_method_);
    jlong freed = jni->CallLongMethod(runtime_obj_, free_memory_method_);
    jlong max = jni->CallLongMethod(runtime_obj_, max_memory_method_);
    if (jni->ExceptionCheck()) {
        jni->ExceptionClear();
        return -1;
    }
    if (max <= 0) return -1;
    jlong used = total - freed;
    if (used < 0) used = 0;
    return static_cast<int>(used * 100 / max);
}

int TriggerEngine::ReadCpuLoadPercent(int64_t now) {
    int64_t cpu_nanos = ReadProcessCpuNanos();
    if (cpu_nanos < 0) return -1;
    int result = -1;
    if (last_cpu_nanos_ >= 0 && now > last_wall_nanos_) {
        int64_t cpu_delta = cpu_nanos - last_cpu_nanos_;
        int64_t wall_delta = now - last_wall_nanos_;
        result = static_cast<int>(cpu_delta * 100 / (wall_delta * CpuCount()));
        if (result > 100) result = 100;
        if (result < 0) result = 0;
    }
    last_cpu_nanos_ = cpu_nanos;
    last_wall_nanos_ = now;
    return result;
}

// ---------------- Event-Driven Conditions ----------------

void TriggerEngine::FireJvmStart() {
    for (size_t i = 0; i < config_.triggers.size(); i++) {
        if (config_.triggers[i].enabled &&
            config_.triggers[i].condition.kind == TriggerConditionKind::kJvmStart) {
            Fire(i, "JVM started");
        }
    }
}

void TriggerEngine::FireJvmExit() {
    for (size_t i = 0; i < config_.triggers.size(); i++) {
        if (config_.triggers[i].enabled &&
            config_.triggers[i].condition.kind == TriggerConditionKind::kJvmExit) {
            Fire(i, "JVM exiting");
        }
    }
}

void TriggerEngine::FireResourceExhausted(jint flags, const char* description) {
    // Handle at most one ResourceExhausted event per process: the first OOM captures the cleanest
    // heap state and avoids cascading re-entrancy while heap memory is exhausted.
    if (oom_handled_.exchange(true)) return;

    std::string why = "JVM reported resource exhaustion";
    if ((flags & JVMTI_RESOURCE_EXHAUSTED_JAVA_HEAP) != 0) why += " (Java heap)";
    if ((flags & JVMTI_RESOURCE_EXHAUSTED_THREADS) != 0) why += " (threads)";
    if (description != nullptr && description[0] != '\0') {
        why += ": ";
        why += description;
    }
    for (size_t i = 0; i < config_.triggers.size(); i++) {
        if (config_.triggers[i].enabled &&
            config_.triggers[i].condition.kind == TriggerConditionKind::kOutOfMemory) {
            Fire(i, why);
        }
    }
}

// ---------------- Trigger Firing & Action Execution ----------------

void TriggerEngine::Fire(size_t index, const std::string& why) {
    const TriggerDefinition& trigger = config_.triggers[index];
    TriggerState& state = states_[index];

    std::lock_guard<std::recursive_mutex> lock(action_mutex_);
    if (trigger.limit > 0 && state.fire_count >= trigger.limit) {
        return;
    }
    int64_t now = NanoTime();
    if (trigger.cooldown_nanos > 0 && state.last_fire_nanos > 0 &&
        now - state.last_fire_nanos < trigger.cooldown_nanos) {
        VLX_DEBUG("Trigger '%s' is still in cooldown; skipping", trigger.name.c_str());
        return;
    }
    state.fire_count++;
    state.last_fire_nanos = now;
    int64_t fire_index = fire_sequence_.fetch_add(1, std::memory_order_relaxed) + 1;

    VLX_INFO("Trigger '%s' fired (#%lld): %s", trigger.name.c_str(),
             static_cast<long long>(state.fire_count), why.c_str());
    RunActions(trigger, fire_index, why);
}

void TriggerEngine::RunActions(const TriggerDefinition& trigger, int64_t fire_index,
                               const std::string& why) {
    for (const TriggerAction& action : trigger.actions) {
        RunOneAction(trigger, action, fire_index);
    }
}

void TriggerEngine::RunOneAction(const TriggerDefinition& trigger, const TriggerAction& action,
                                 int64_t fire_index) {
    std::string error;
    switch (action.kind) {
        case TriggerActionKind::kPrint: {
            std::string text = action.text.empty() ? trigger.name : action.text;
            VLX_INFO("Trigger '%s': %s", trigger.name.c_str(), text.c_str());
            break;
        }
        case TriggerActionKind::kPrintMethodCall: {
            // Call details are formatted on the Java side to avoid per-argument JNI reflection overhead.
            if (last_method_call_.empty()) {
                VLX_WARN("Trigger '%s' requested printMethodCall, but no call context is available",
                         trigger.name.c_str());
                break;
            }
            VLX_INFO("Trigger '%s': %s", trigger.name.c_str(), last_method_call_.c_str());
            break;
        }
        case TriggerActionKind::kBookmark: {
            std::string name = action.text.empty() ? trigger.name : action.text;
            profiler_->AddBookmark(name, kTriggerBookmarkColor);
            VLX_INFO("Added bookmark '%s'", name.c_str());
            break;
        }
        case TriggerActionKind::kSleep: {
            VLX_INFO("Sleeping for %lld ms", static_cast<long long>(action.nanos / 1000000));
            std::this_thread::sleep_for(std::chrono::nanoseconds(action.nanos));
            break;
        }
        case TriggerActionKind::kStartRecording:
            profiler_->SetRecording(action.target, true);
            break;
        case TriggerActionKind::kStopRecording:
            profiler_->SetRecording(action.target, false);
            break;
        case TriggerActionKind::kHeapDump: {
            if (!profiler_->TakeHeapSnapshotGuarded(TriggerLabel(trigger).c_str(), &error)) {
                VLX_WARN("Trigger '%s' failed to capture heap dump: %s", trigger.name.c_str(), error.c_str());
            }
            break;
        }
        case TriggerActionKind::kMarkHeap: {
            if (!profiler_->MarkHeapGuarded(TriggerLabel(trigger).c_str(), &error)) {
                VLX_WARN("Trigger '%s' failed to mark heap: %s", trigger.name.c_str(), error.c_str());
            }
            break;
        }
        case TriggerActionKind::kUnmarkHeap: {
            if (!profiler_->UnmarkHeapGuarded(TriggerLabel(trigger).c_str(), &error)) {
                VLX_WARN("Trigger '%s' failed to unmark heap: %s", trigger.name.c_str(), error.c_str());
            }
            break;
        }
        case TriggerActionKind::kSaveSnapshot: {
            std::string path = ResolvePath(action.text, trigger, fire_index, "vlx-trigger",
                                           ".vlxsnap");
            if (profiler_->SaveSnapshotGuarded(path, TriggerLabel(trigger).c_str(), &error)) {
                VLX_INFO("Trigger '%s' saved snapshot to %s", trigger.name.c_str(), path.c_str());
            } else {
                VLX_ERROR("Trigger '%s' failed to save snapshot: %s", trigger.name.c_str(), error.c_str());
            }
            break;
        }
        case TriggerActionKind::kThreadDump: {
            std::string path = ResolvePath(action.text, trigger, fire_index, "vlx-threaddump",
                                           ".txt");
            if (WriteThreadDump(path, trigger, &error)) {
                VLX_INFO("Trigger '%s' wrote thread dump to %s", trigger.name.c_str(), path.c_str());
            } else {
                VLX_WARN("Trigger '%s' failed to write thread dump: %s", trigger.name.c_str(), error.c_str());
            }
            break;
        }
        case TriggerActionKind::kMonitorDump: {
            std::string path = ResolvePath(action.text, trigger, fire_index, "vlx-monitordump",
                                           ".txt");
            if (WriteMonitorDump(path, trigger, &error)) {
                VLX_INFO("Trigger '%s' wrote monitor dump to %s", trigger.name.c_str(), path.c_str());
            } else {
                VLX_WARN("Trigger '%s' failed to write monitor dump: %s", trigger.name.c_str(), error.c_str());
            }
            break;
        }
    }
}

std::string TriggerEngine::ResolvePath(const std::string& raw, const TriggerDefinition& trigger,
                                       int64_t fire_index, const char* default_prefix,
                                       const char* suffix) {
    std::string path = raw;
    if (path.empty()) {
        // Default to the directory of output= when no explicit path is specified.
        std::string dir;
        const std::string& snapshot = profiler_->options().snapshot_path;
        size_t slash = snapshot.find_last_of("/\\");
        if (slash != std::string::npos) dir = snapshot.substr(0, slash + 1);
        path = dir + default_prefix + "-{name}-{time}-{n}" + suffix;
    }
    path = ReplaceAll(path, "{n}", std::to_string(static_cast<long long>(fire_index)));
    path = ReplaceAll(path, "{name}", SanitizeForFilename(trigger.name));
    path = ReplaceAll(path, "{time}", NowStamp());
    path = ReplaceAll(path, "{pid}", std::to_string(CurrentPid()));
    return path;
}

// ---------------- Thread Dumps & Monitor Dumps ----------------
//
// Capturing a thread dump writes both a human-readable text file (comparable directly alongside
// jstack output) and a structured record in snapshot section 18 (sharing stack tree node IDs,
// thread table IDs, and monitor identities with the rest of the snapshot for UI diffing/grouping).
//
// Monitor dumps produce a text file only, since thread dump entries already embed contended
// and held monitor edges inside the snapshot.

bool TriggerEngine::TakeThreadDumpNow(const std::string& path, const std::string& label,
                                      std::string* error) {
    // Pass a synthetic TriggerDefinition carrying only the requested label to WriteThreadDump.
    TriggerDefinition fake;
    fake.name = label;
    return WriteThreadDump(path, fake, error);
}

bool TriggerEngine::WriteThreadDump(const std::string& path, const TriggerDefinition& trigger,
                                    std::string* error) {
    jvmtiEnv* jvmti = profiler_->jvmti();
    if (jvmti == nullptr) {
        *error = "JVMTI environment unavailable";
        return false;
    }
    // Use the auxiliary JVMTI environment for monitor queries when monitor capabilities were granted.
    jvmtiEnv* lock_env = aux_monitor_caps_ ? aux_jvmti_ : nullptr;
    JNIEnv* jni = CurrentJniEnv(vm_);

    jint max_depth = profiler_->options().max_stack_depth;
    if (max_depth > 256) max_depth = 256;
    jint count = 0;
    jvmtiStackInfo* infos = nullptr;
    jvmtiError err = jvmti->GetAllStackTraces(max_depth, &infos, &count);
    if (err != JVMTI_ERROR_NONE) {
        *error = "GetAllStackTraces failed with error " + std::to_string(err);
        return false;
    }

    FILE* out = std::fopen(path.c_str(), "wb");
    if (out == nullptr) {
        jvmti->Deallocate(reinterpret_cast<unsigned char*>(infos));
        *error = "Failed to open file " + path;
        return false;
    }

    ThreadDump dump;
    dump.timestamp = profiler_->RelativeNow();
    dump.label_idx = profiler_->strings().Intern(trigger.name);
    if (lock_env != nullptr) dump.flags |= kThreadDumpFlagHasLocks;
    dump.live_virtual_threads = profiler_->threads().LiveVirtualCount();
    dump.entries.reserve(static_cast<size_t>(count));

    std::fprintf(out, "vlx-profiler Thread Dump\n");
    std::fprintf(out, "Source: %s\n", trigger.name.c_str());
    std::fprintf(out, "Timestamp: %s (%lld ms since profiling start)\n", NowStamp().c_str(),
                 static_cast<long long>((NanoTime() - profiler_->base_nanos()) / 1000000));
    std::fprintf(out, "Threads: %d\n", count);
    // Explicitly state platform-thread scope and live virtual thread count in the header so dumps
    // omitting unenumerated virtual threads are not misread as complete thread inventories.
    std::fprintf(out, "Scope: Platform threads only. JVMTI GetAllStackTraces does not include virtual threads; "
                      "%lld virtual threads are currently live and omitted below.\n",
                 static_cast<long long>(dump.live_virtual_threads));
    if (lock_env == nullptr) {
        std::fprintf(out, "Note: JVM did not grant monitor JVMTI capabilities; monitor information is omitted below.\n");
    }
    std::fprintf(out, "\n");

    for (jint i = 0; i < count; i++) {
        jvmtiThreadInfo info;
        std::memset(&info, 0, sizeof(info));
        const char* name = "<unnamed>";
        if (jvmti->GetThreadInfo(infos[i].thread, &info) == JVMTI_ERROR_NONE) {
            if (info.name != nullptr) name = info.name;
        }

        ThreadDumpEntry entry;
        entry.thread_id = ThreadIdOf(jvmti, infos[i].thread);
        entry.state = TranslateThreadState(infos[i].state);
        if (info.is_daemon) entry.flags |= 1;

        std::fprintf(out, "\"%s\" prio=%d%s state=%s\n", name, info.priority,
                     info.is_daemon ? " daemon" : "",
                     DescribeThreadState(infos[i].state).c_str());

        // Intern frames into the shared stack tree so identical stacks group together and correlate with Call Tree views.
        if (infos[i].frame_count > 0) {
            entry.stack_id = InternDumpStack(jvmti, infos[i].frame_buffer, infos[i].frame_count);
        }
        for (jint f = 0; f < infos[i].frame_count; f++) {
            std::fprintf(out, "    at %s\n",
                         DescribeFrame(jvmti, infos[i].frame_buffer[f].method,
                                       infos[i].frame_buffer[f].location)
                             .c_str());
        }
        if (infos[i].frame_count == 0) {
            std::fprintf(out, "    (no Java frames)\n");
        }

        if (lock_env != nullptr) {
            CollectThreadLocks(lock_env, jni, infos[i].thread, &entry, out);
        }
        std::fprintf(out, "\n");

        dump.entries.push_back(std::move(entry));

        if (info.name != nullptr) {
            jvmti->Deallocate(reinterpret_cast<unsigned char*>(info.name));
        }
        if (jni != nullptr) {
            if (info.thread_group != nullptr) jni->DeleteLocalRef(info.thread_group);
            if (info.context_class_loader != nullptr) {
                jni->DeleteLocalRef(info.context_class_loader);
            }
        }
    }

    std::fclose(out);
    // GetAllStackTraces allocates a single contiguous buffer covering both infos and all frame_buffers.
    jvmti->Deallocate(reinterpret_cast<unsigned char*>(infos));

    profiler_->AddThreadDump(std::move(dump));
    return true;
}

int32_t TriggerEngine::InternDumpStack(jvmtiEnv* jvmti, const jvmtiFrameInfo* frames, jint count) {
    if (count <= 0) return -1;
    // Unpack jvmtiFrameInfo structs into parallel method and BCI arrays expected by InternStackFromFrames.
    constexpr jint kMaxFrames = 256;
    if (count > kMaxFrames) count = kMaxFrames;
    jmethodID methods[kMaxFrames];
    jint bcis[kMaxFrames];
    for (jint i = 0; i < count; i++) {
        methods[i] = frames[i].method;
        jlocation location = frames[i].location;
        bcis[i] = location > 0 ? static_cast<jint>(location) : 0;
    }
    return profiler_->InternStackFromFrames(methods, bcis, static_cast<int>(count));
}

void TriggerEngine::CollectThreadLocks(jvmtiEnv* lock_env, JNIEnv* jni, jthread thread,
                                       ThreadDumpEntry* entry, FILE* out) {
    jvmtiEnv* main_jvmti = profiler_->jvmti();

    // First query the monitor this thread is currently blocked attempting to enter (deadlock wait edge).
    jobject contended = nullptr;
    if (lock_env->GetCurrentContendedMonitor(thread, &contended) == JVMTI_ERROR_NONE &&
        contended != nullptr) {
        entry->wait_object = MonitorIdentity(main_jvmti, contended);
        entry->wait_class = ClassIdOf(profiler_, jni, contended);
        if (out != nullptr) {
            std::fprintf(out, "    waiting to lock %s\n", DescribeMonitor(main_jvmti, jni, contended).c_str());
        }
        jvmtiMonitorUsage usage;
        std::memset(&usage, 0, sizeof(usage));
        if (lock_env->GetObjectMonitorUsage(contended, &usage) == JVMTI_ERROR_NONE) {
            if (usage.owner != nullptr) {
                entry->wait_owner = ThreadIdOf(main_jvmti, usage.owner);
                if (out != nullptr) {
                    jvmtiThreadInfo owner_info;
                    std::memset(&owner_info, 0, sizeof(owner_info));
                    if (main_jvmti->GetThreadInfo(usage.owner, &owner_info) == JVMTI_ERROR_NONE &&
                        owner_info.name != nullptr) {
                        std::fprintf(out, "        owned by \"%s\"\n", owner_info.name);
                        main_jvmti->Deallocate(reinterpret_cast<unsigned char*>(owner_info.name));
                    }
                }
                if (jni != nullptr) jni->DeleteLocalRef(usage.owner);
            }
            if (out != nullptr) {
                std::fprintf(out, "        %d thread(s) waiting on this monitor\n",
                             usage.waiter_count + usage.notify_waiter_count);
            }
            ReleaseMonitorWaiters(lock_env, jni, &usage);
        }
        if (jni != nullptr) jni->DeleteLocalRef(contended);
    }

    // Next query all monitors currently owned by this thread (uncontended held locks emit no monitor events).
    jint owned_count = 0;
    jobject* owned = nullptr;
    if (lock_env->GetOwnedMonitorInfo(thread, &owned_count, &owned) == JVMTI_ERROR_NONE) {
        for (jint m = 0; m < owned_count; m++) {
            entry->held.emplace_back(MonitorIdentity(main_jvmti, owned[m]),
                                     ClassIdOf(profiler_, jni, owned[m]));
            if (out != nullptr) {
                std::fprintf(out, "    holding %s\n",
                             DescribeMonitor(main_jvmti, jni, owned[m]).c_str());
            }
            if (jni != nullptr) jni->DeleteLocalRef(owned[m]);
        }
        if (owned != nullptr) {
            lock_env->Deallocate(reinterpret_cast<unsigned char*>(owned));
        }
    }
}

bool TriggerEngine::WriteMonitorDump(const std::string& path, const TriggerDefinition& trigger,
                                     std::string* error) {
    jvmtiEnv* jvmti = aux_monitor_caps_ ? aux_jvmti_ : nullptr;
    jvmtiEnv* main_jvmti = profiler_->jvmti();
    if (main_jvmti == nullptr) {
        *error = "JVMTI environment unavailable";
        return false;
    }
    JNIEnv* jni = CurrentJniEnv(vm_);

    jint count = 0;
    jthread* threads = nullptr;
    jvmtiError err = main_jvmti->GetAllThreads(&count, &threads);
    if (err != JVMTI_ERROR_NONE) {
        *error = "GetAllThreads failed with error " + std::to_string(err);
        return false;
    }

    FILE* out = std::fopen(path.c_str(), "wb");
    if (out == nullptr) {
        main_jvmti->Deallocate(reinterpret_cast<unsigned char*>(threads));
        *error = "Failed to open file " + path;
        return false;
    }

    std::fprintf(out, "vlx-profiler Monitor Dump\n");
    std::fprintf(out, "Trigger: %s\n", trigger.name.c_str());
    std::fprintf(out, "Timestamp: %s\n", NowStamp().c_str());
    if (jvmti == nullptr) {
        std::fprintf(out, "Note: JVM did not grant monitor JVMTI capabilities; only thread states are shown below.\n");
    }
    std::fprintf(out, "\n");

    for (jint i = 0; i < count; i++) {
        jvmtiThreadInfo info;
        std::memset(&info, 0, sizeof(info));
        const char* name = "<unnamed>";
        if (main_jvmti->GetThreadInfo(threads[i], &info) == JVMTI_ERROR_NONE &&
            info.name != nullptr) {
            name = info.name;
        }
        jint state = 0;
        main_jvmti->GetThreadState(threads[i], &state);
        std::fprintf(out, "\"%s\" state=%s\n", name, DescribeThreadState(state).c_str());

        if (jvmti != nullptr) {
            jobject contended = nullptr;
            if (jvmti->GetCurrentContendedMonitor(threads[i], &contended) == JVMTI_ERROR_NONE &&
                contended != nullptr) {
                std::fprintf(out, "    waiting to lock %s\n", DescribeMonitor(main_jvmti, jni, contended).c_str());
                jvmtiMonitorUsage usage;
                std::memset(&usage, 0, sizeof(usage));
                if (jvmti->GetObjectMonitorUsage(contended, &usage) == JVMTI_ERROR_NONE) {
                    if (usage.owner != nullptr) {
                        jvmtiThreadInfo owner_info;
                        std::memset(&owner_info, 0, sizeof(owner_info));
                        if (main_jvmti->GetThreadInfo(usage.owner, &owner_info) ==
                                JVMTI_ERROR_NONE &&
                            owner_info.name != nullptr) {
                            std::fprintf(out, "        owned by \"%s\"\n", owner_info.name);
                            main_jvmti->Deallocate(
                                reinterpret_cast<unsigned char*>(owner_info.name));
                        }
                    }
                    std::fprintf(out, "        %d thread(s) waiting on this monitor\n",
                                 usage.waiter_count + usage.notify_waiter_count);
                    ReleaseMonitorWaiters(jvmti, jni, &usage);
                }
                if (jni != nullptr) jni->DeleteLocalRef(contended);
            }

            jint owned_count = 0;
            jobject* owned = nullptr;
            if (jvmti->GetOwnedMonitorInfo(threads[i], &owned_count, &owned) ==
                JVMTI_ERROR_NONE) {
                for (jint m = 0; m < owned_count; m++) {
                    std::fprintf(out, "    holding %s\n", DescribeMonitor(main_jvmti, jni, owned[m]).c_str());
                    if (jni != nullptr) jni->DeleteLocalRef(owned[m]);
                }
                if (owned != nullptr) {
                    jvmti->Deallocate(reinterpret_cast<unsigned char*>(owned));
                }
            }
        }
        std::fprintf(out, "\n");

        if (info.name != nullptr) {
            main_jvmti->Deallocate(reinterpret_cast<unsigned char*>(info.name));
        }
        if (jni != nullptr) {
            if (info.thread_group != nullptr) jni->DeleteLocalRef(info.thread_group);
            if (info.context_class_loader != nullptr) {
                jni->DeleteLocalRef(info.context_class_loader);
            }
            jni->DeleteLocalRef(threads[i]);
        }
    }

    std::fclose(out);
    main_jvmti->Deallocate(reinterpret_cast<unsigned char*>(threads));
    return true;
}

}  // namespace vlx
