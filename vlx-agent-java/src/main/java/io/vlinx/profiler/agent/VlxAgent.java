package io.vlinx.profiler.agent;

import io.vlinx.profiler.agent.instrument.InstrumentCalibration;
import io.vlinx.profiler.agent.instrument.InstrumentFilter;
import io.vlinx.profiler.agent.instrument.InstrumentNative;
import io.vlinx.profiler.agent.instrument.InstrumentRuntime;
import io.vlinx.profiler.agent.instrument.InstrumentTransformer;
import io.vlinx.profiler.agent.jvm.GcMonitor;
import io.vlinx.profiler.agent.trigger.MethodTriggerTransformer;
import io.vlinx.profiler.agent.probe.BootstrapLayer;
import io.vlinx.profiler.agent.probe.BootstrapWhitelist;
import io.vlinx.profiler.agent.probe.CustomProbe;
import io.vlinx.profiler.agent.probe.CustomProbeLoader;
import io.vlinx.profiler.agent.probe.Probe;
import io.vlinx.profiler.agent.probe.ProbeNative;
import io.vlinx.profiler.agent.probe.ProbeRegistry;
import io.vlinx.profiler.agent.probe.ProbeRuntime;
import io.vlinx.profiler.agent.transform.ProbeTransformer;

import java.lang.instrument.Instrumentation;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Entry point for the Java agent.
 *
 * <p>The Java agent complements the native JVMTI agent rather than replacing it: the native
 * agent handles signal/JVMTI sampling and heap walking, while the Java agent performs
 * bytecode instrumentation and high-level Java API Probes (such as JDBC and Servlet).
 *
 * <p>Supported attachment modes:
 * <pre>
 *   -javaagent:vlx-agent.jar=probes=jdbc,http     Startup attachment
 *   Dynamic attach to a running JVM               Runtime attachment (subset of capabilities)
 * </pre>
 */
public final class VlxAgent {

    private static volatile boolean started;

    private VlxAgent() {
    }

    public static void premain(String args, Instrumentation instrumentation) {
        start(args, instrumentation, false);
    }

    public static void agentmain(String args, Instrumentation instrumentation) {
        start(args, instrumentation, true);
    }

    private static synchronized void start(String args, Instrumentation instrumentation,
                                           boolean attached) {
        if (started) {
            AgentLog.warn("Java agent is already active; ignoring duplicate attachment");
            return;
        }
        started = true;

        Map<String, String> options = parseOptions(args);
        AgentLog.setLevel(options.getOrDefault("log", "info"));

        ProbeRegistry registry = ProbeRegistry.createDefault();
        String wanted = options.get("probes");
        if (wanted != null) {
            registry.enableOnly(wanted.split(":"));
        }

        // Load custom probes after probes= filtering so explicit custom probe definitions
        // remain enabled without requiring users to repeat their names in probes=.
        List<CustomProbe> customProbes = CustomProbeLoader.load(options.get("probefile"),
                options.get("probe"), registry);

        // Annotation-based probes allow application code to split events by domain dimensions
        // (tenant, job type, channel) known only inside business methods.
        CustomProbeLoader.loadAnnotated(options.get("annotations"), registry);

        // Cap the number of instrumented classes to guard overly broad custom probe patterns
        // (such as com.**) from parsing and recomputing frames across tens of thousands of classes.
        int maxClasses = ProbeTransformer.DEFAULT_MAX_CLASSES;
        String maxClassesOption = options.get("maxprobeclasses");
        if (maxClassesOption != null) {
            try {
                maxClasses = Math.max(1, Integer.parseInt(maxClassesOption.trim()));
            } catch (NumberFormatException e) {
                AgentLog.warn("Invalid integer for maxprobeclasses: " + maxClassesOption
                        + "; using default");
            }
        }
        // Install the bootstrap class loader layer BEFORE registering transformers.
        // Otherwise classes instrumented before the boot JAR is appended to the bootstrap
        // search path will fail with NoClassDefFoundError when invoked.
        //
        // Only install the bootstrap layer when files / sockets / processes probes are enabled,
        // avoiding startup overhead and permanent bootstrap classpath changes when unused.
        boolean bootstrapWanted = registry.needsBootstrapLayer();
        if (bootstrapWanted) {
            BootstrapLayer.install(instrumentation);
        }

        // Enable Request Tracing BEFORE registering transformers so probe instrumentation
        // plans include trace-only hooks (e.g., Kafka send and gRPC ClientCallImpl.start).
        boolean tracing = "true".equalsIgnoreCase(options.getOrDefault("trace", "false"));
        io.vlinx.profiler.agent.trace.TraceContext.setEnabled(tracing);

        // Probe details operate independently of CPU instrumentation; register by default
        // without rewriting ClassLoader unless explicitly requested.
        try {
            Class<?> runtime = Class.forName("io.vlinx.profiler.agent.probe.ProbeDetailsRuntime");
            runtime.getMethod("initialize", Instrumentation.class).invoke(null, instrumentation);
            if (Boolean.parseBoolean(options.getOrDefault("classloading", "false"))) {
                int capacity = Integer.parseInt(options.getOrDefault("classloadingcapacity", "10000"));
                runtime.getMethod("configureClassLoading", boolean.class, int.class, String.class)
                        .invoke(null, true, capacity, options.getOrDefault("classloadingprefix", ""));
            }
        } catch (ClassNotFoundException ignored) {
            // Keep standard probe path when optional ProbeDetailsRuntime is absent from the JAR.
        } catch (Throwable failure) {
            AgentLog.warn("Failed to initialize ProbeDetailsRuntime; probe details unavailable");
        }
        ProbeTransformer transformer = new ProbeTransformer(registry, maxClasses);
        instrumentation.addTransformer(transformer, instrumentation.isRetransformClassesSupported());

        // Core JDK classes are already loaded before premain runs, so registering a transformer
        // alone will not intercept them. Retransform covered JDK classes explicitly in both
        // startup and dynamic attach modes.
        if (bootstrapWanted && BootstrapLayer.isInstalled()) {
            BootstrapLayer.retransformCovered(instrumentation, registry);
            // Verify that the number of instrumented JDK methods matches the whitelist count
            // for enabled probes so JDK signature changes across versions do not fail silently.
            int planted = transformer.bootstrapMethods();
            int allowed = BootstrapWhitelist.sizeFor(
                    BootstrapLayer.coveredByEnabled(registry));
            String detail = "Bootstrap layer instrumented " + planted + " JDK method(s); "
                    + "expected " + allowed + " for enabled probes";
            if (planted == allowed) {
                AgentLog.info(detail);
            } else {
                AgentLog.warn(detail + ". A mismatch usually indicates a JDK method signature "
                        + "difference on this JVM version, leaving missing hooks without data. "
                        + "Instrumented methods: "
                        + String.join(", ", transformer.bootstrapMethodNames()));
            }
        }

        if (attached) {
            // On dynamic attach, target classes are likely already loaded and must be retransformed.
            retransformAlreadyLoaded(instrumentation, registry);
        }

        // Publish probe IDs and display names to the native agent for snapshot serialization.
        registry.publishToNative();

        // Request Tracing is off by default because reading, formatting, and injecting headers
        // incurs per-request overhead at every boundary.
        if (tracing) {
            List<String> boundaries = registry.traceBoundaryNames();
            if (boundaries.isEmpty()) {
                AgentLog.warn("trace=true is enabled, but no trace boundary probes are active; "
                        + "cross-process headers cannot be extracted or injected. HTTP server and "
                        + "HTTP client probes are enabled by default -- check whether probes= disabled them");
            } else {
                AgentLog.info("Request Tracing enabled; boundary probes: "
                        + String.join(", ", boundaries)
                        + " (using W3C Trace Context traceparent header)");
            }
            installTraceInjection(instrumentation, options, attached);
            reportTraceOnExit();
        }

        // Asynchronous cross-thread context propagation (disabled by default).
        String asyncOption = options.get("asynctrace");
        io.vlinx.profiler.agent.async.AsyncMode asyncMode =
                io.vlinx.profiler.agent.async.AsyncMode.parse(asyncOption);
        if (asyncMode == null) {
            AgentLog.warn("Unrecognized asynctrace mode: " + asyncOption + "; valid options are "
                    + io.vlinx.profiler.agent.async.AsyncMode.options() + ", falling back to off");
            asyncMode = io.vlinx.profiler.agent.async.AsyncMode.OFF;
        }
        installAsyncPropagation(instrumentation, asyncMode, attached);

        // Payload normalization. Setting normalize=false preserves raw payload literals for
        // debugging template normalization, at the cost of high cardinality in the string table.
        boolean normalize = !"false".equalsIgnoreCase(options.getOrDefault("normalize", "true"));
        registry.applyNormalization(normalize);
        ProbeRuntime.setPayloadKinds(registry.payloadKinds());
        ProbeRuntime.setSplitProbes(registry.splitProbes());
        ProbeRuntime.setPayloadResolvers(registry.payloadResolvers());
        // Pass an empty array when tracing is disabled so runtime checks short-circuit.
        ProbeRuntime.setTraceKinds(registry.traceKinds(tracing));
        if (!normalize) {
            AgentLog.warn("Payload normalization disabled; SQL statements with literals will not be grouped");
        }

        // Per-probe rate limit (events/second) to protect snapshots against hot loops
        // such as tight exception-throwing loops.
        String limit = options.get("maxeventspersecond");
        if (limit != null) {
            try {
                ProbeRuntime.setMaxEventsPerSecond(Integer.parseInt(limit.trim()));
            } catch (NumberFormatException e) {
                AgentLog.warn("Invalid integer for maxeventspersecond: " + limit
                        + "; using default");
            }
        }

        if (!customProbes.isEmpty()) {
            CustomProbeLoader.publishStats(customProbes, registry);
            reportCustomProbesOnExit(customProbes, registry, transformer);
        }

        // Method invocation triggers require Java bytecode instrumentation, unlike threshold
        // triggers (heap, CPU) evaluated by the native polling thread.
        installMethodTriggers(instrumentation, attached);

        // Full method instrumentation mode (controlled by mode=instrument on the native agent).
        installInstrumentMode(instrumentation, options, attached);

        // Install JMX GC notification listener to capture collector names and before/after
        // heap sizes that raw JVMTI GC pause callbacks do not expose.
        GcMonitor.install();

        if (ProbeNative.isAvailable()) {
            reportThrottledOnExit(registry);
            reportProbeStatsOnExit(registry);
            // Enable Java-side recording once the native sink is available; the native agent
            // still applies its own recording gates (delay=, duration=, triggers).
            ProbeRuntime.setRecording(true);
            // Enable the bootstrap layer's separate recording flag visible to the bootstrap loader.
            BootstrapLayer.setRecording(true);
            warnAboutStackCost(bootstrapWanted);
            AgentLog.info("Java agent ready; enabled probes: " + registry.enabledNames()
                    + ", stack capture: " + (ProbeNative.stackDepth() > 0
                            ? ProbeNative.stackDepth() + " frames" : "disabled"));
        } else {
            // Loaded with -javaagent without -agentpath; warn explicitly rather than leaving
            // probe views silently empty.
            AgentLog.warn("Native agent not found; probe events will not be recorded to snapshots. "
                    + "Add -agentpath:<libvlxagent> to the JVM command line to capture probe data");
        }
    }

    /**
     * Installs call-site request replacement for immutable HTTP client requests.
     *
     * <p>OkHttp and {@code java.net.http} use immutable request objects that cannot be
     * mutated inside a probe entry hook. Rewriting the client send call site replaces the
     * request with a copy carrying the {@code traceparent} header.
     *
     * <p>Set {@code traceinject=off} to disable this bytecode transformer; unmodifiable
     * requests will then be counted under {@code trace.injectFailed}.
     */
    private static void installTraceInjection(Instrumentation instrumentation,
                                              Map<String, String> options, boolean attached) {
        String mode = options.getOrDefault("traceinject", "on").trim();
        if ("off".equalsIgnoreCase(mode) || "false".equalsIgnoreCase(mode)) {
            AgentLog.info("Trace call-site injection disabled (traceinject=off). Immutable OkHttp "
                    + "and java.net.http requests will be counted in trace.injectFailed");
            return;
        }
        io.vlinx.profiler.agent.trace.TraceCallSiteTransformer transformer =
                new io.vlinx.profiler.agent.trace.TraceCallSiteTransformer();
        instrumentation.addTransformer(transformer, false);
        AgentLog.info("Trace call-site injection enabled for OkHttp and java.net.http "
                + "(see TraceInjectSites for supported call patterns)");
        Runtime.getRuntime().addShutdownHook(new Thread(() ->
                AgentLog.info("Trace call-site injection summary: transformed "
                        + transformer.transformedClasses() + " class(es) across "
                        + transformer.rewrittenSites() + " call site(s), injected "
                        + io.vlinx.profiler.agent.trace.TraceInject.copiedCount()
                        + " request copy/copies, failed "
                        + io.vlinx.profiler.agent.trace.TraceInject.failedCount() + " time(s)")));
        if (attached) {
            AgentLog.warn("Agent attached dynamically; trace call-site injection applies only to "
                    + "subsequently loaded classes");
        }
    }

    private static void installCoroutineLifecycle(Instrumentation instrumentation, boolean attached) {
        try {
            java.lang.instrument.ClassFileTransformer lifecycle = (java.lang.instrument.ClassFileTransformer)
                    Class.forName("io.vlinx.profiler.agent.async.CoroutineLifecycleTransformer")
                            .getConstructor().newInstance();
            boolean retransform = instrumentation.isRetransformClassesSupported();
            instrumentation.addTransformer(lifecycle, retransform);
            if (attached && retransform) {
                for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
                    Class<?> parent = loaded.getSuperclass();
                    if (!loaded.getName().startsWith("kotlin.coroutines.")
                            && !loaded.getName().equals("kotlinx.coroutines.JobSupport")
                            && (parent == null || !parent.getName().startsWith("kotlin.coroutines.jvm.internal."))) continue;
                    if (!instrumentation.isModifiableClass(loaded)) continue;
                    try { instrumentation.retransformClasses(loaded); }
                    catch (Throwable ignored) { AgentLog.debug("Skipped coroutine lifecycle retransformation for " + loaded.getName()); }
                }
            }
        } catch (ClassNotFoundException ignored) {
            // Preserve call-site propagation when coroutine lifecycle transformer is absent.
        } catch (Throwable ignored) {
            AgentLog.warn("Failed to initialize coroutine lifecycle transformer; resume correlation unavailable");
        }
    }

    /**
     * Installs cross-thread async context propagation.
     *
     * <p>When {@link io.vlinx.profiler.agent.async.AsyncMode#OFF} is selected, no transformer
     * is registered at all so application bytecode remains completely untouched.
     */
    private static void installAsyncPropagation(Instrumentation instrumentation,
                                                io.vlinx.profiler.agent.async.AsyncMode mode,
                                                boolean attached) {
        io.vlinx.profiler.agent.async.AsyncContext.setMode(mode);
        switch (mode) {
            case OFF:
                return;
            case CALLSITE: {
                installCoroutineLifecycle(instrumentation, attached);
                io.vlinx.profiler.agent.async.AsyncCallSiteTransformer transformer =
                        new io.vlinx.profiler.agent.async.AsyncCallSiteTransformer();
                instrumentation.addTransformer(transformer, false);
                // java.util.Timer accepts the abstract class TimerTask, which cannot be wrapped
                // without breaking TimerTask.cancel() on the caller's reference. Instead, the
                // submission site captures context on the task instance and this transformer
                // restores it around TimerTask.run().
                io.vlinx.profiler.agent.async.AsyncTaskTransformer timerTasks =
                        io.vlinx.profiler.agent.async.AsyncTaskTransformer.forTimerTasks();
                instrumentation.addTransformer(timerTasks, false);
                AgentLog.info("Async context propagation: call-site rewriting enabled "
                        + "(asynctrace=callsite; see SubmissionSites for supported patterns)");
                Runtime.getRuntime().addShutdownHook(new Thread(() ->
                        AgentLog.info("Async context propagation summary: transformed "
                                + transformer.transformedClasses() + " class(es) across "
                                + transformer.rewrittenSites() + " submission site(s), wrapped "
                                + io.vlinx.profiler.agent.async.AsyncContext.wrappedCount()
                                + " task(s), carried context on "
                                + io.vlinx.profiler.agent.async.AsyncContext.carriedCount()
                                + ", restored "
                                + io.vlinx.profiler.agent.async.AsyncContext.restoredCount()
                                + " time(s), recorded "
                                + io.vlinx.profiler.agent.async.AsyncContext.coroutineWaitCount()
                                + " coroutine suspension(s) totaling "
                                + io.vlinx.profiler.agent.async.AsyncContext.coroutineWaitNanos() / 1_000_000
                                + " ms, and instrumented " + timerTasks.transformedClasses()
                                + " TimerTask subclass(es)")));
                break;
            }
            case TASK: {
                io.vlinx.profiler.agent.async.AsyncTaskTransformer transformer =
                        new io.vlinx.profiler.agent.async.AsyncTaskTransformer();
                instrumentation.addTransformer(transformer, false);
                AgentLog.info("Async context propagation: task class instrumentation enabled "
                        + "(asynctrace=task; runtime-generated lambdas are not visible to this mode)");
                Runtime.getRuntime().addShutdownHook(new Thread(() ->
                        AgentLog.info("Async context propagation summary: instrumented "
                                + transformer.instrumentedMethods() + " method(s) across "
                                + transformer.transformedClasses() + " task class(es), captured "
                                + io.vlinx.profiler.agent.async.AsyncContext.carriedCount()
                                + " task context(s), restored "
                                + io.vlinx.profiler.agent.async.AsyncContext.restoredCount()
                                + " time(s)")));
                break;
            }
            case INHERIT:
                ProbeRuntime.setInheritSplits(true);
                AgentLog.warn("Async context propagation: thread inheritance enabled "
                        + "(asynctrace=inherit). Pooled worker threads retain the context of the "
                        + "first request that created them and misattribute subsequent tasks; "
                        + "this mode exists only for baseline measurement and must not be used in production");
                break;
            default:
                break;
        }
        if (attached) {
            AgentLog.warn("Agent attached dynamically; async context propagation applies only to "
                    + "subsequently loaded classes");
        }
    }

    /**
     * Publishes Request Tracing counters to snapshot META and logs a summary at JVM exit.
     *
     * <p>Reporting {@code injectFailed} is critical so downstream trace gaps caused by
     * immutable client request objects are distinguishable from unprofiled downstream services.
     */
    private static void reportTraceOnExit() {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            io.vlinx.profiler.agent.trace.TraceNative.noteStat("continued",
                    Long.toString(io.vlinx.profiler.agent.trace.TraceContext.continuedCount()));
            io.vlinx.profiler.agent.trace.TraceNative.noteStat("injected",
                    Long.toString(io.vlinx.profiler.agent.trace.TraceContext.injectedCount()));
            io.vlinx.profiler.agent.trace.TraceNative.noteStat("injectFailed",
                    Long.toString(
                            io.vlinx.profiler.agent.trace.TraceContext.injectFailedCount()));
            io.vlinx.profiler.agent.trace.TraceNative.noteStat("malformed",
                    Long.toString(io.vlinx.profiler.agent.trace.TraceContext.malformedCount()));
            io.vlinx.profiler.agent.trace.TraceNative.noteStat("overflow",
                    Long.toString(io.vlinx.profiler.agent.trace.TraceContext.overflowCount()));
            // Record wait metrics in META so zero-wait traces are unambiguous.
            io.vlinx.profiler.agent.trace.TraceNative.noteStat("waitingSpans",
                    Long.toString(
                            io.vlinx.profiler.agent.trace.TraceContext.waitingSpanCount()));
            io.vlinx.profiler.agent.trace.TraceNative.noteStat("waitNanos",
                    Long.toString(io.vlinx.profiler.agent.trace.TraceContext.waitTotalNanos()));
            // Multi-trace consumer poll batches share the same poll duration across spans.
            io.vlinx.profiler.agent.trace.TraceNative.noteStat("batchShared",
                    Long.toString(
                            io.vlinx.profiler.agent.trace.TraceContext.batchSharedCount()));
            // Keep call-site injection counters separate from probe-level injected/injectFailed
            // to avoid double-counting requests seen by both the call site and the probe.
            io.vlinx.profiler.agent.trace.TraceNative.noteStat("callsiteInjected",
                    Long.toString(io.vlinx.profiler.agent.trace.TraceInject.copiedCount()));
            io.vlinx.profiler.agent.trace.TraceNative.noteStat("callsiteFailed",
                    Long.toString(io.vlinx.profiler.agent.trace.TraceInject.failedCount()));
            String reason = io.vlinx.profiler.agent.trace.TraceNative.unavailableReason();
            if (!reason.isEmpty()
                    && io.vlinx.profiler.agent.trace.TraceContext.spanCount() > 0) {
                AgentLog.warn("Request Tracing recorded "
                        + io.vlinx.profiler.agent.trace.TraceContext.spanCount()
                        + " span(s) in memory, but none could be written to the snapshot: "
                        + reason);
            }
            AgentLog.info("Request Tracing summary: opened "
                    + io.vlinx.profiler.agent.trace.TraceContext.spanCount() + " span(s), "
                    + io.vlinx.profiler.agent.trace.TraceContext.continuedCount()
                    + " continued from upstream; header injection succeeded "
                    + io.vlinx.profiler.agent.trace.TraceContext.injectedCount() + " time(s), "
                    + "failed "
                    + io.vlinx.profiler.agent.trace.TraceContext.injectFailedCount()
                    + " time(s) (immutable client request), malformed incoming headers: "
                    + io.vlinx.profiler.agent.trace.TraceContext.malformedCount());
        }));
    }

    /**
     * Installs method invocation triggers if any rules are configured.
     *
     * <p>Kept separate from {@link InstrumentTransformer}: full instrumentation targets
     * thousands of methods with nanosecond budgets, whereas method triggers watch a handful
     * of user-specified methods to start/stop recording or dump snapshots.
     */
    private static void installMethodTriggers(Instrumentation instrumentation, boolean attached) {
        MethodTriggerTransformer transformer = MethodTriggerTransformer.create();
        if (transformer == null) {
            return;
        }
        instrumentation.addTransformer(transformer,
                instrumentation.isRetransformClassesSupported());
        if (attached) {
            // Only retransform the specific target classes named by method trigger rules
            // rather than scanning and re-parsing every loaded class in the JVM.
            java.util.Set<String> wanted = transformer.targetClassNames();
            for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
                if (!wanted.contains(loaded.getName())
                        || !instrumentation.isModifiableClass(loaded)) {
                    continue;
                }
                try {
                    instrumentation.retransformClasses(loaded);
                } catch (Throwable t) {
                    AgentLog.warn("Failed to retransform " + loaded.getName()
                            + " for method trigger: " + t);
                }
            }
        }
        AgentLog.info("Method triggers installed with " + transformer.ruleCount() + " rule(s)");
    }

    /**
     * Installs full method instrumentation mode when enabled on the native agent.
     *
     * <p>Initialization order is strict:
     * <ol>
     *   <li>Calibrate per-call instrumentation overhead before registering the transformer
     *       so calibration iterations do not pollute recorded Call Trees, then clear
     *       calibration state.</li>
     *   <li>Register {@link InstrumentTransformer} (and retransform loaded classes on attach).</li>
     *   <li>Arm native drain and enable recording only after the transformer is active.</li>
     * </ol>
     */
    private static void installInstrumentMode(Instrumentation instrumentation,
                                              Map<String, String> options, boolean attached) {
        if (!io.vlinx.profiler.agent.instrument.CpuRecordingNative.isAvailable()) {
            if (InstrumentNative.isAvailable()) {
                AgentLog.warn("CPU recording bridge version mismatch; refusing to enable "
                        + "instrumentation. Use matching JAR and native agent builds");
            }
            return;
        }
        boolean aggregate = InstrumentNative.isAvailable();
        InstrumentFilter filter;
        String filterText = InstrumentNative.filterText();
        try {
            filter = InstrumentFilter.parse(filterText);
        } catch (RuntimeException e) {
            AgentLog.error("Invalid instrfilter: " + e.getMessage()
                    + ". Instrumentation mode disabled");
            return;
        }
        if (aggregate && !filter.isActive()) {
            AgentLog.warn("Instrumentation mode is enabled without instrfilter=; only the fallback "
                    + "ignore list is active. While JDK and common frameworks are excluded, "
                    + "instrumenting thousands of application classes can add heavy overhead -- "
                    + "configure instrfilter=profiled:<your.package>");
        }

        int maxClasses = InstrumentTransformer.DEFAULT_MAX_CLASSES;
        String maxOption = options.get("maxinstrclasses");
        if (maxOption != null) {
            try {
                maxClasses = Math.max(1, Integer.parseInt(maxOption.trim()));
            } catch (NumberFormatException e) {
                AgentLog.warn("Invalid integer for maxinstrclasses: " + maxOption
                        + "; using default");
            }
        }

        io.vlinx.profiler.agent.instrument.CpuRecordingRuntime.attach(instrumentation);
        // Initialize shared runtimes before calibration so calibration covers their disabled branches.
        io.vlinx.profiler.agent.instrument.CallTracerRuntime.initialize();
        // Load Complexity Analysis runtime optionally while keeping native registration centralized here.
        try {
            Class<?> runtime = Class.forName("io.vlinx.profiler.agent.complexity.ComplexityRuntime");
            runtime.getMethod("initialize").invoke(null);
        } catch (ClassNotFoundException ignored) {
            // Keep base instrumentation active when optional ComplexityRuntime is absent.
        } catch (Throwable t) {
            AgentLog.warn("Failed to initialize ComplexityRuntime; Complexity Analysis unavailable");
        }
        // Step 1: Measure per-call overhead for auto-tuning overhead estimates.
        double nanosPerCall = aggregate ? InstrumentCalibration.measureNanosPerCall() : -1;
        if (nanosPerCall >= 0) {
            InstrumentNative.noteStat("nanosPerCall", String.format("%.2f", nanosPerCall));
        }

        InstrumentTransformer transformer = new InstrumentTransformer(
                filter, maxClasses,
                io.vlinx.profiler.agent.instrument.CpuRecordingNative::internMethod, aggregate);
        instrumentation.addTransformer(transformer,
                instrumentation.isRetransformClassesSupported());
        if (attached && aggregate) {
            retransformForInstrument(instrumentation, filter);
        }

        // Step 3: Arm native snapshot drain and enable recording.
        if (aggregate) {
            InstrumentNative.armDrain();
            InstrumentRuntime.setRecording(true);
            reportInstrumentOnExit(transformer);
        }

        AgentLog.info("Instrumentation mode ready; filter: "
                + (filter.isActive() ? filter.toText() : "fallback ignore list only")
                + (nanosPerCall >= 0
                        ? ", calibrated overhead: " + String.format("%.1f", nanosPerCall) + " ns/call"
                        : ""));
    }

    /**
     * Retransforms matching already-loaded classes one by one in dynamic attach mode
     * so a single class failure does not abort the entire batch.
     */
    private static void retransformForInstrument(Instrumentation instrumentation,
                                                 InstrumentFilter filter) {
        int done = 0;
        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
            if (!instrumentation.isModifiableClass(loaded)) {
                continue;
            }
            String name = loaded.getName();
            if (!filter.shouldInstrument(name)) {
                continue;
            }
            try {
                instrumentation.retransformClasses(loaded);
                done++;
            } catch (Throwable t) {
                AgentLog.debug("Failed to retransform " + name + ", skipping: " + t);
            }
        }
        AgentLog.info("Retransformed " + done + " already-loaded class(es) in attach mode");
    }

    /** Publishes instrumentation self-check counters to native snapshot META on exit. */
    private static void reportInstrumentOnExit(InstrumentTransformer transformer) {
        Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
            @Override
            public void run() {
                InstrumentNative.noteStat("classes",
                        String.valueOf(transformer.instrumentedClasses()));
                InstrumentNative.noteStat("methods",
                        String.valueOf(transformer.instrumentedMethods()));
                InstrumentNative.noteStat("compactClasses",
                        String.valueOf(transformer.compactClasses()));
                // Compact-folded calls aggregate inner time into the entry node without data loss,
                // whereas truncated calls represent dropped depth; keep them in separate counters.
                InstrumentNative.noteStat("compactFoldedCalls",
                        String.valueOf(InstrumentRuntime.compactFoldedCount()));
                InstrumentNative.noteStat("skippedByCap",
                        String.valueOf(transformer.skippedByCap()));
                InstrumentNative.noteStat("transformFailures",
                        String.valueOf(transformer.transformFailures()));
                InstrumentNative.noteStat("truncatedCalls",
                        String.valueOf(InstrumentRuntime.truncatedCount()));
                InstrumentNative.noteStat("threadOverflow",
                        String.valueOf(InstrumentRuntime.threadOverflow()));
            }
        }, "vlx-instrument-report"));
    }

    /**
     * Logs an upfront warning when high-frequency bootstrap I/O probes are paired with
     * deep native stack capture.
     *
     * <p>Measured on macOS ARM64 (JDK 21): recording an event without stack capture adds
     * ~74 ns/call, while capturing a 32-frame stack adds ~758 ns/call due to native stack
     * walking. That cost is negligible for JDBC or HTTP calls, but noticeable on sub-microsecond
     * file or socket reads.
     */
    private static void warnAboutStackCost(boolean bootstrapWanted) {
        if (!bootstrapWanted || ProbeNative.stackDepth() <= 0) {
            return;
        }
        AgentLog.warn("files / sockets / processes probes intercept sub-microsecond JDK methods "
                + "with " + ProbeNative.stackDepth() + "-frame stack capture enabled "
                + "(~758 ns/call vs. ~74 ns/call without stacks). "
                + "Set probestack=0 on -agentpath if you only need target paths/endpoints "
                + "without caller stack traces");
    }

    private static void retransformAlreadyLoaded(Instrumentation instrumentation,
                                                 ProbeRegistry registry) {
        if (!instrumentation.isRetransformClassesSupported()) {
            AgentLog.warn("Current JVM does not support class retransformation; classes loaded "
                    + "before dynamic attach will not be instrumented");
            return;
        }
        int count = 0;
        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
            if (!instrumentation.isModifiableClass(loaded)) {
                continue;
            }
            String internalName = loaded.getName().replace('.', '/');
            if (!registry.mightMatch(internalName)) {
                continue;
            }
            try {
                instrumentation.retransformClasses(loaded);
                count++;
            } catch (Throwable t) {
                AgentLog.debug("Failed to retransform " + loaded.getName() + ": " + t);
            }
        }
        AgentLog.info("Retransformed " + count + " already-loaded class(es)");
    }

    /**
     * Reports rate-limited dropped event counts to the native agent at JVM exit before
     * the native {@code VMDeath} callback writes the snapshot.
     */
    private static void reportThrottledOnExit(ProbeRegistry registry) {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                long total = ProbeRuntime.throttledTotal();
                if (total <= 0) {
                    return;
                }
                for (Probe probe : registry.enabledProbes()) {
                    int id = registry.idOf(probe);
                    ProbeNative.noteThrottled(id, ProbeRuntime.throttledCount(id));
                }
                AgentLog.warn("Dropped " + total + " probe event(s) due to rate limiting; "
                        + "increase maxeventspersecond or set it to 0 to record all events");
            } catch (Throwable ignored) {
                // Suppress shutdown hook exceptions to avoid noisy exit stack traces
            }
        }, "vlx-probe-throttle-report"));
    }

    /**
     * Publishes accumulated per-probe summary counters (such as async/stream pairing stats
     * and out-of-band token counts) to native snapshot META during JVM shutdown.
     */
    private static void reportProbeStatsOnExit(ProbeRegistry registry) {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            for (Probe probe : registry.enabledProbes()) {
                try {
                    int id = registry.idOf(probe);
                    probe.publishStats(id);
                    publishAsyncStats(id);
                    publishStreamStats(id);
                } catch (Throwable ignored) {
                    // Isolate individual probe failures during shutdown
                }
            }
        }, "vlx-probe-stats-report"));
    }

    /**
     * Publishes async request/completion pairing counters for a probe to snapshot META
     * when at least one async operation was issued.
     */
    private static void publishAsyncStats(int probeId) {
        long issued = ProbeRuntime.asyncIssued(probeId);
        if (issued <= 0) {
            return;
        }
        ProbeNative.noteProbeStat(probeId, "async.issued", Long.toString(issued));
        ProbeNative.noteProbeStat(probeId, "async.paired",
                Long.toString(ProbeRuntime.asyncPaired(probeId)));
        ProbeNative.noteProbeStat(probeId, "async.pending",
                Long.toString(ProbeRuntime.asyncPending()));
        ProbeNative.noteProbeStat(probeId, "async.overflow",
                Long.toString(ProbeRuntime.asyncOverflow()));
    }

    /**
     * Publishes streaming call lifecycle counters (opened, closed, failed, item count, and
     * cumulative time-to-first-item) for a probe to snapshot META when streams were opened.
     */
    private static void publishStreamStats(int probeId) {
        long opened = ProbeRuntime.streamOpened(probeId);
        if (opened <= 0) {
            return;
        }
        ProbeNative.noteProbeStat(probeId, "stream.opened", Long.toString(opened));
        ProbeNative.noteProbeStat(probeId, "stream.closed",
                Long.toString(ProbeRuntime.streamClosed(probeId)));
        ProbeNative.noteProbeStat(probeId, "stream.failed",
                Long.toString(ProbeRuntime.streamFailed(probeId)));
        ProbeNative.noteProbeStat(probeId, "stream.items",
                Long.toString(ProbeRuntime.streamItems(probeId)));
        ProbeNative.noteProbeStat(probeId, "stream.firstItemNanos",
                Long.toString(ProbeRuntime.streamFirstItemNanos(probeId)));
        ProbeNative.noteProbeStat(probeId, "stream.pending",
                Long.toString(ProbeRuntime.streamPending()));
        ProbeNative.noteProbeStat(probeId, "stream.overflow",
                Long.toString(ProbeRuntime.streamOverflow()));
    }

    /**
     * Reports custom probes that matched zero methods by JVM exit (checked at exit rather
     * than startup because target classes are loaded lazily).
     */
    private static void reportCustomProbesOnExit(List<CustomProbe> probes,
                                                 ProbeRegistry registry,
                                                 ProbeTransformer transformer) {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                CustomProbeLoader.reportIdle(probes);
                CustomProbeLoader.publishResolveStats(probes, registry);
                AgentLog.info("Probe instrumentation processed " + transformer.handledClasses()
                        + " class(es)"
                        + (transformer.skippedByCap() > 0
                                ? " (" + transformer.skippedByCap()
                                        + " skipped due to class limit)" : ""));
            } catch (Throwable ignored) {
                // Suppress shutdown hook exceptions
            }
        }, "vlx-custom-probe-report"));
    }

    private static Map<String, String> parseOptions(String args) {
        Map<String, String> options = new HashMap<>();
        if (args == null || args.isEmpty()) {
            return options;
        }
        for (String part : args.split(",")) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int eq = trimmed.indexOf('=');
            if (eq < 0) {
                options.put(trimmed, "true");
            } else {
                options.put(trimmed.substring(0, eq).trim(), trimmed.substring(eq + 1).trim());
            }
        }
        return options;
    }
}
