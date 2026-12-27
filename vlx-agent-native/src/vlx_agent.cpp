#include <jni.h>
#include <jvmti.h>

#include <cstdarg>
#include <cstring>
#include <string>

#include "collectors.h"
#include "log.h"
#include "options.h"
#include "profiler.h"
#include "sampler.h"

namespace vlx {

// Force the JVM to allocate jmethodIDs for all methods of this class.
//
// Without this step, signal-based sampling gets null method IDs for every frame.
// In HotSpot's forte.cpp, AsyncGetCallTrace populates frames using
// method->find_jmethod_id_or_null(). Because jmethodIDs are lazily allocated in
// the JVM, only methods previously queried via JVMTI or JNI have one; unqueried
// methods return null.
//
// Otherwise, stack traces and line numbers are captured, but method IDs are empty,
// producing unattributable samples. Calling GetClassMethods eagerly populates
// jmethodIDs for all methods of the class before sampling begins.
void ForceMethodIds(jvmtiEnv* jvmti, jclass klass) {
    jint method_count = 0;
    jmethodID* methods = nullptr;
    if (jvmti->GetClassMethods(klass, &method_count, &methods) == JVMTI_ERROR_NONE) {
        if (methods != nullptr) {
            jvmti->Deallocate(reinterpret_cast<unsigned char*>(methods));
        }
    }
}

namespace {

// Whether the JVM has finished initialization. Many JVMTI calls are unavailable before VMInit.
bool g_vm_initialized = false;

// Whether virtual thread mount events were successfully subscribed. Event registration runs
// before Profiler::Init(), so this state is recorded here and passed to the profiler afterward.
bool g_virtual_mount_tracking = false;



LogLevel ParseLogLevel(const std::string& name) {
    if (name == "trace") return LogLevel::kTrace;
    if (name == "debug") return LogLevel::kDebug;
    if (name == "info") return LogLevel::kInfo;
    if (name == "warn") return LogLevel::kWarn;
    if (name == "error") return LogLevel::kError;
    if (name == "off") return LogLevel::kOff;
    return LogLevel::kInfo;
}

// ---------------- JVMTI Event Callbacks ----------------

void JNICALL OnVMInit(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread) {
    g_vm_initialized = true;
    Profiler& profiler = Profiler::Instance();

    // Threads created before VMInit (main thread, GC threads, etc.) do not fire ThreadStart
    // events. Register them here so their samples can be attributed properly.
    jint thread_count = 0;
    jthread* threads = nullptr;
    if (jvmti->GetAllThreads(&thread_count, &threads) == JVMTI_ERROR_NONE) {
        for (jint i = 0; i < thread_count; i++) {
            profiler.OnThreadStart(jvmti, jni, threads[i], false);
            jni->DeleteLocalRef(threads[i]);
        }
        jvmti->Deallocate(reinterpret_cast<unsigned char*>(threads));
    }
    // Also register the current (main) thread in case GetAllThreads did not include it.
    profiler.OnThreadStart(jvmti, jni, thread, false);

    // Classes loaded before VMInit do not fire ClassPrepare events. Force jmethodID allocation
    // for them here; core JDK classes fall into this batch, and skipping them would leave the
    // bottom frames of sampled stacks unresolved.
    jint class_count = 0;
    jclass* classes = nullptr;
    if (jvmti->GetLoadedClasses(&class_count, &classes) == JVMTI_ERROR_NONE) {
        for (jint i = 0; i < class_count; i++) {
            ForceMethodIds(jvmti, classes[i]);
            jni->DeleteLocalRef(classes[i]);
        }
        jvmti->Deallocate(reinterpret_cast<unsigned char*>(classes));
        VLX_DEBUG("Initialized jmethodIDs for %d loaded classes", class_count);
    }

    // The JVM is now ready to run collectors. Starting them earlier would crash because new
    // threads cannot be attached yet and sampling signals would interrupt JVM initialization.
    std::string error;
    if (!profiler.StartCollectors(&error)) {
        VLX_ERROR("Failed to start collectors: %s", error.c_str());
        return;
    }
    VLX_INFO("JVM initialized; profiler started");
}

void JNICALL OnVMDeath(jvmtiEnv* jvmti, JNIEnv* jni) {
    Profiler::Instance().OnVMDeath(jvmti, jni);
}

void JNICALL OnThreadStart(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread) {
    Profiler::Instance().OnThreadStart(jvmti, jni, thread, false);
}

void JNICALL OnThreadEnd(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread) {
    Profiler::Instance().OnThreadEnd(jvmti, jni, thread);
}

void JNICALL OnVirtualThreadStart(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread) {
    Profiler::Instance().OnThreadStart(jvmti, jni, thread, true);
}

void JNICALL OnVirtualThreadEnd(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread) {
    Profiler::Instance().OnThreadEnd(jvmti, jni, thread);
}

// ---- Virtual Thread Mount and Unmount ----
//
// These are HotSpot extension events rather than standard JVMTI events
// (com.sun.hotspot.events.VirtualThreadMount / VirtualThreadUnmount), so their
// event indices must be queried dynamically via GetExtensionEvents.
//
// The callback signature MUST be variadic. In jvmti.h, jvmtiExtensionEvent is
// typedef'd as `void (JNICALL *)(jvmtiEnv*, ...)`, and the JVM invokes it using
// the variadic calling convention. On Apple ARM64, variadic arguments are passed
// on the stack while fixed arguments use registers; declaring fixed parameters
// reads garbage pointers and triggers an immediate SIGSEGV (often manifesting at
// the top of the stack inside a G1 access barrier).
void JNICALL OnVirtualThreadMount(jvmtiEnv* jvmti, ...) {
    va_list ap;
    va_start(ap, jvmti);
    JNIEnv* jni = va_arg(ap, JNIEnv*);
    va_end(ap);
    Profiler::Instance().OnVirtualThreadMount(jvmti, jni);
}

void JNICALL OnVirtualThreadUnmount(jvmtiEnv* jvmti, ...) {
    va_list ap;
    va_start(ap, jvmti);
    JNIEnv* jni = va_arg(ap, JNIEnv*);
    va_end(ap);
    Profiler::Instance().OnVirtualThreadUnmount(jvmti, jni);
}

// Subscribe to both virtual thread mount/unmount extension events. Returns the number
// of events enabled (0 if this JVM does not expose them).
//
// Both steps are required: SetExtensionEventCallback registers the callback, and
// SetEventNotificationMode actually enables delivery of the extension event. Calling
// only SetExtensionEventCallback succeeds (returns JVMTI_ERROR_NONE) without ever
// firing a single event, a detail left implicit in the JVMTI specification.
int EnableVirtualThreadMountEvents(jvmtiEnv* jvmti) {
    jint count = 0;
    jvmtiExtensionEventInfo* events = nullptr;
    if (jvmti->GetExtensionEvents(&count, &events) != JVMTI_ERROR_NONE || events == nullptr) {
        return 0;
    }
    int enabled = 0;
    for (jint i = 0; i < count; i++) {
        jvmtiExtensionEvent callback = nullptr;
        if (std::strcmp(events[i].id, "com.sun.hotspot.events.VirtualThreadMount") == 0) {
            callback = reinterpret_cast<jvmtiExtensionEvent>(&OnVirtualThreadMount);
        } else if (std::strcmp(events[i].id, "com.sun.hotspot.events.VirtualThreadUnmount") == 0) {
            callback = reinterpret_cast<jvmtiExtensionEvent>(&OnVirtualThreadUnmount);
        }
        if (callback == nullptr) continue;
        if (jvmti->SetExtensionEventCallback(events[i].extension_event_index, callback) !=
            JVMTI_ERROR_NONE) {
            continue;
        }
        if (jvmti->SetEventNotificationMode(
                JVMTI_ENABLE, static_cast<jvmtiEvent>(events[i].extension_event_index), nullptr) ==
            JVMTI_ERROR_NONE) {
            enabled++;
        }
    }
    jvmti->Deallocate(reinterpret_cast<unsigned char*>(events));
    return enabled;
}

void JNICALL OnSampledObjectAlloc(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread, jobject object,
                                  jclass object_class, jlong size) {
    Profiler::Instance().OnSampledObjectAlloc(jvmti, jni, thread, object, object_class, size);
}

// Fired when a thread begins waiting to enter a contended monitor.
//
// Subscribing to this event is essential: if we only subscribed to MonitorContendedEntered,
// threads stuck in a true deadlock would leave no record in the snapshot because they never
// acquire the monitor, whereas threads currently blocked on a monitor are the exact input
// needed for deadlock detection.
void JNICALL OnMonitorContendedEnter(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread,
                                     jobject monitor) {
    Profiler::Instance().OnMonitorContendedEnter(jvmti, jni, thread, monitor);
}

void JNICALL OnMonitorContendedEntered(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread,
                                       jobject monitor) {
    Profiler::Instance().OnMonitorContendedEntered(jvmti, jni, thread, monitor);
}

void JNICALL OnMonitorWait(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread, jobject monitor,
                           jlong timeout) {
    Profiler::Instance().OnMonitorWait(jvmti, jni, thread, monitor, timeout);
}

void JNICALL OnMonitorWaited(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread, jobject monitor,
                             jboolean timed_out) {
    Profiler::Instance().OnMonitorWaited(jvmti, jni, thread, monitor, 0);
}

// The ClassLoad callback itself is a no-op, but it MUST be registered and enabled for
// signal-based sampling to work.
//
// In HotSpot's forte.cpp, AsyncGetCallTrace immediately checks
// JvmtiExport::should_post_class_load(); if no agent has enabled ClassLoad events,
// it aborts without walking the stack and returns -1 (ticks_no_class_load).
void JNICALL OnClassLoad(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread, jclass klass) {}

// Eagerly allocate jmethodIDs as soon as a class is prepared so future sampled frames resolve.
void JNICALL OnClassPrepare(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread, jclass klass) {
    ForceMethodIds(jvmti, klass);
}

// Fired on every thrown exception on the throwing application thread, including exceptions
// caught immediately. Disabled by default due to its per-throw overhead.
void JNICALL OnException(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread, jmethodID method,
                         jlocation location, jobject exception, jmethodID catch_method,
                         jlocation catch_location) {
    Profiler::Instance().OnException(jvmti, jni, thread, method, location, exception,
                                     catch_method);
}

void JNICALL OnGarbageCollectionStart(jvmtiEnv* jvmti) {
    Profiler::Instance().OnGarbageCollectionStart();
}

void JNICALL OnGarbageCollectionFinish(jvmtiEnv* jvmti) {
    Profiler::Instance().OnGarbageCollectionFinish();
}

// Request JVMTI capabilities. Some capabilities cannot be acquired during dynamic attach;
// partial failure is non-fatal and merely disables the corresponding features.
void RequestCapabilities(jvmtiEnv* jvmti, const Options& options, bool on_attach) {
    jvmtiCapabilities potential;
    std::memset(&potential, 0, sizeof(potential));
    jvmti->GetPotentialCapabilities(&potential);

    jvmtiCapabilities wanted;
    std::memset(&wanted, 0, sizeof(wanted));

    // Object tagging is required for heap traversal and heap snapshots.
    wanted.can_tag_objects = potential.can_tag_objects;
    wanted.can_get_source_file_name = potential.can_get_source_file_name;
    wanted.can_get_line_numbers = potential.can_get_line_numbers;
    wanted.can_generate_garbage_collection_events =
        potential.can_generate_garbage_collection_events;
    if (options.record_exceptions) {
        // Request exception events only when explicitly enabled. Holding this capability
        // adds overhead to every exception throw in the JVM even when the event is disabled.
        wanted.can_generate_exception_events = potential.can_generate_exception_events;
    }

    if (options.sample_alloc) {
        wanted.can_generate_sampled_object_alloc_events =
            potential.can_generate_sampled_object_alloc_events;
    }
    if (options.record_monitors) {
        wanted.can_generate_monitor_events = potential.can_generate_monitor_events;
        // Needed by GetObjectMonitorUsage to query which thread currently owns a monitor,
        // which is required at snapshot time to resolve deadlock chains.
        wanted.can_get_monitor_info = potential.can_get_monitor_info;
        // Needed to query which monitor a thread is currently blocked on at snapshot time
        // without retaining strong references to monitor objects across events.
        wanted.can_get_current_contended_monitor = potential.can_get_current_contended_monitor;
    }
    // Virtual thread start/end events; required to distinguish virtual threads from platform threads.
    wanted.can_support_virtual_threads = potential.can_support_virtual_threads;

    jvmtiError err = jvmti->AddCapabilities(&wanted);
    if (err != JVMTI_ERROR_NONE) {
        VLX_WARN("AddCapabilities returned JVMTI error %d; some features may be unavailable",
                 static_cast<int>(err));
    }

    jvmtiCapabilities granted;
    std::memset(&granted, 0, sizeof(granted));
    jvmti->GetCapabilities(&granted);

    if (!granted.can_tag_objects) {
        VLX_WARN("can_tag_objects capability not granted; heap snapshots are unavailable");
    }
    if (options.sample_alloc && !granted.can_generate_sampled_object_alloc_events) {
        VLX_WARN("Sampled object allocation events are not supported on this JVM "
                 "(requires JDK 11+); allocation profiling is unavailable");
    }
    if (options.record_monitors && !granted.can_generate_monitor_events) {
        VLX_WARN("can_generate_monitor_events capability not granted; monitor profiling is unavailable");
    }
    if (options.record_exceptions && !granted.can_generate_exception_events) {
        VLX_WARN("can_generate_exception_events capability not granted; exception recording is unavailable");
    }
    if (options.record_monitors &&
        (!granted.can_get_monitor_info || !granted.can_get_current_contended_monitor)) {
        VLX_WARN("Monitor owner query capabilities not granted; monitor events will omit owners "
                 "and deadlock detection is unavailable");
    }
    if (!granted.can_support_virtual_threads) {
        VLX_INFO("Virtual thread events are not supported on this JVM; virtual threads will not "
                 "be tracked separately");
    }
    if (on_attach && !granted.can_generate_sampled_object_alloc_events && options.sample_alloc) {
        VLX_WARN("Some capabilities can only be requested at JVM startup; load the agent via "
                 "-agentpath for full functionality");
    }
}

void RegisterCallbacks(jvmtiEnv* jvmti, const Options& options) {
    jvmtiEventCallbacks callbacks;
    std::memset(&callbacks, 0, sizeof(callbacks));

    callbacks.VMInit = &OnVMInit;
    callbacks.VMDeath = &OnVMDeath;
    callbacks.ThreadStart = &OnThreadStart;
    callbacks.ThreadEnd = &OnThreadEnd;
    callbacks.VirtualThreadStart = &OnVirtualThreadStart;
    callbacks.VirtualThreadEnd = &OnVirtualThreadEnd;
    callbacks.SampledObjectAlloc = &OnSampledObjectAlloc;
    callbacks.MonitorContendedEnter = &OnMonitorContendedEnter;
    callbacks.MonitorContendedEntered = &OnMonitorContendedEntered;
    callbacks.MonitorWait = &OnMonitorWait;
    callbacks.MonitorWaited = &OnMonitorWaited;
    callbacks.GarbageCollectionStart = &OnGarbageCollectionStart;
    callbacks.GarbageCollectionFinish = &OnGarbageCollectionFinish;
    callbacks.ClassLoad = &OnClassLoad;
    callbacks.ClassPrepare = &OnClassPrepare;
    callbacks.Exception = &OnException;

    jvmti->SetEventCallbacks(&callbacks, sizeof(callbacks));

    jvmti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_VM_INIT, nullptr);
    jvmti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_VM_DEATH, nullptr);
    jvmti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_THREAD_START, nullptr);
    jvmti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_THREAD_END, nullptr);
    jvmti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_GARBAGE_COLLECTION_START, nullptr);
    jvmti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_GARBAGE_COLLECTION_FINISH, nullptr);
    // Required precondition for AsyncGetCallTrace; see OnClassLoad above.
    jvmti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_CLASS_LOAD, nullptr);
    jvmti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_CLASS_PREPARE, nullptr);

    jvmtiCapabilities granted;
    std::memset(&granted, 0, sizeof(granted));
    jvmti->GetCapabilities(&granted);

    if (granted.can_support_virtual_threads) {
        jvmti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_VIRTUAL_THREAD_START, nullptr);
        jvmti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_VIRTUAL_THREAD_END, nullptr);
        if (options.track_virtual_mounts) {
            int enabled = EnableVirtualThreadMountEvents(jvmti);
            if (enabled == 2) {
                g_virtual_mount_tracking = true;
                VLX_INFO("Virtual thread mount tracking enabled: mounted CPU samples are "
                         "attributed to virtual threads along with mounted and unmounted durations");
            } else {
                VLX_WARN("Virtual thread mount extension events unavailable on this JVM "
                         "(enabled %d of 2); mounted CPU samples remain attributed to carrier "
                         "threads and unmounted duration is unavailable",
                         enabled);
            }
        }
    } else if (options.track_virtual_mounts) {
        VLX_WARN("Virtual thread events are not supported on this JVM; vthreadmount=true has no effect");
    }
    if (options.sample_alloc && granted.can_generate_sampled_object_alloc_events) {
        // Set the heap allocation sampling interval in bytes so the JVM reports sampled
        // allocations rather than every allocation.
        jvmti->SetHeapSamplingInterval(static_cast<jint>(options.alloc_sampling_bytes));
        jvmti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_SAMPLED_OBJECT_ALLOC, nullptr);
    }
    if (options.record_exceptions && granted.can_generate_exception_events) {
        // Disabled by default; see Options::record_exceptions.
        jvmti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_EXCEPTION, nullptr);
    }
    if (options.record_monitors && granted.can_generate_monitor_events) {
        // Enable both begin-wait and end-wait pairs; omitting the enter/wait start events
        // would leave deadlocked threads invisible in snapshots.
        jvmti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_MONITOR_CONTENDED_ENTER,
                                        nullptr);
        jvmti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_MONITOR_CONTENDED_ENTERED,
                                        nullptr);
        jvmti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_MONITOR_WAIT, nullptr);
        jvmti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_MONITOR_WAITED, nullptr);
    }
}

jint InitAgent(JavaVM* vm, char* raw_options, bool on_attach) {
    jvmtiEnv* jvmti = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&jvmti), JVMTI_VERSION_1_2) != JNI_OK ||
        jvmti == nullptr) {
        VLX_ERROR("Failed to obtain JVMTI environment; this JVM may not support JVMTI");
        return JNI_ERR;
    }

    Options options;
    std::string error;
    if (!options.Parse(raw_options, &error)) {
        VLX_ERROR("Invalid agent options: %s", error.c_str());
        return JNI_ERR;
    }
    SetLogLevel(ParseLogLevel(options.log_level));
    // Log any option string encoding conversion note (only populated on Windows when
    // raw_options contains non-ASCII characters).
    if (!options.encoding_note.empty()) {
        VLX_INFO("%s", options.encoding_note.c_str());
    }

    if (!options.Validate(&error)) {
        VLX_ERROR("Invalid agent options: %s", error.c_str());
        return JNI_ERR;
    }

    RequestCapabilities(jvmti, options, on_attach);
    RegisterCallbacks(jvmti, options);

    if (!Profiler::Instance().Init(vm, jvmti, options, &error)) {
        VLX_ERROR("Profiler initialization failed: %s", error.c_str());
        return JNI_ERR;
    }

    // Inform the profiler which monitor capabilities were actually granted so it avoids
    // calling GetObjectMonitorUsage on every contention event when unsupported.
    jvmtiCapabilities granted;
    std::memset(&granted, 0, sizeof(granted));
    jvmti->GetCapabilities(&granted);
    Profiler::Instance().SetMonitorOwnerAvailable(granted.can_get_monitor_info != 0);
    Profiler::Instance().SetStuckMonitorAvailable(granted.can_get_monitor_info != 0 &&
                                                  granted.can_get_current_contended_monitor != 0);
    // Only mark virtual mount tracking active when the extension events are subscribed;
    // otherwise every virtual thread would falsely appear mounted for its entire lifetime.
    Profiler::Instance().SetVirtualMountTrackingActive(g_virtual_mount_tracking);

    VLX_INFO("vlx-profiler agent loaded. %s", options.Describe().c_str());
    return JNI_OK;
}

}  // namespace
}  // namespace vlx

extern "C" {

JNIEXPORT jint JNICALL Agent_OnLoad(JavaVM* vm, char* options, void* reserved) {
    return vlx::InitAgent(vm, options, false);
}

// Attach dynamically to a running JVM. Capabilities are restricted compared to Agent_OnLoad
// because some JVMTI capabilities can only be acquired during JVM startup.
JNIEXPORT jint JNICALL Agent_OnAttach(JavaVM* vm, char* options, void* reserved) {
    jint result = vlx::InitAgent(vm, options, true);
    if (result != JNI_OK) {
        return result;
    }

    // VMInit has already fired prior to dynamic attach, so backfill the two VMInit tasks here:
    // force jmethodIDs for already-loaded classes and register existing threads.
    JNIEnv* jni = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&jni), JNI_VERSION_1_6) == JNI_OK) {
        jvmtiEnv* jvmti = vlx::Profiler::Instance().jvmti();

        jint class_count = 0;
        jclass* classes = nullptr;
        if (jvmti->GetLoadedClasses(&class_count, &classes) == JVMTI_ERROR_NONE) {
            for (jint i = 0; i < class_count; i++) {
                vlx::ForceMethodIds(jvmti, classes[i]);
                jni->DeleteLocalRef(classes[i]);
            }
            jvmti->Deallocate(reinterpret_cast<unsigned char*>(classes));
            VLX_DEBUG("Initialized jmethodIDs for %d pre-loaded classes on attach", class_count);
        }

        jint count = 0;
        jthread* threads = nullptr;
        if (jvmti->GetAllThreads(&count, &threads) == JVMTI_ERROR_NONE) {
            for (jint i = 0; i < count; i++) {
                vlx::Profiler::Instance().OnThreadStart(jvmti, jni, threads[i], false);
                jni->DeleteLocalRef(threads[i]);
            }
            jvmti->Deallocate(reinterpret_cast<unsigned char*>(threads));
        }
    }

#if defined(VLX_UNIX)
    // Signal handlers may call GetEnv only on threads that already existed at attach time;
    // record them before sampling signals begin.
    vlx::RecordPreAttachThreads();
#endif

    // The JVM is already running, so collectors can start immediately without waiting for VMInit.
    std::string error;
    if (!vlx::Profiler::Instance().StartCollectors(&error)) {
        VLX_ERROR("Failed to start collectors: %s", error.c_str());
        return JNI_ERR;
    }
    return JNI_OK;
}

JNIEXPORT void JNICALL Agent_OnUnload(JavaVM* vm) {
    vlx::Profiler::Instance().Stop();
}

}  // extern "C"
