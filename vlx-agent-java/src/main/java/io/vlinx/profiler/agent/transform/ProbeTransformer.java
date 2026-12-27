package io.vlinx.profiler.agent.transform;

import io.vlinx.profiler.agent.AgentLog;
import io.vlinx.profiler.agent.probe.AnnotationProbe;
import io.vlinx.profiler.agent.probe.BootstrapLayer;
import io.vlinx.profiler.agent.probe.BootstrapWhitelist;
import io.vlinx.profiler.agent.probe.Probe;
import io.vlinx.profiler.agent.probe.ProbeGuard;
import io.vlinx.profiler.agent.probe.ProbeRegistry;
import io.vlinx.profiler.agent.probe.ProbeRuntime;
import io.vlinx.profiler.boot.BootProbeRuntime;

import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.commons.AdviceAdapter;
import org.objectweb.asm.commons.Method;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Applies probe instrumentation plans to target class bytecode.
 *
 * <p>Standard synchronous instrumentation wraps the method body as follows (using SQL execution
 * as an example):
 * <pre>
 *   long token = ProbeRuntime.onEnter(probeId, eventType, sql);
 *   try {
 *       ... original method body ...
 *       ProbeRuntime.onExit(probeId, eventType, token, false);
 *   } catch (Throwable t) {
 *       ProbeRuntime.onExit(probeId, eventType, token, true);
 *       throw t;
 *   }
 * </pre>
 *
 * <p>Catching and rethrowing {@link Throwable} ensures {@code onExit} runs on exceptional exits;
 * without it, repeatedly throwing methods would leak reentrancy depth until subsequent events on
 * the thread are dropped.
 */
public final class ProbeTransformer implements ClassFileTransformer {

    private static final int ASM_API = Opcodes.ASM9;

    /** Matches {@code HttpClientProbe.RECEIVER_ARG}: resolve payload from {@code this}. */
    private static final int RECEIVER_ARG = -2;

    /**
     * Maximum number of classes handed to ASM for probe instrumentation.
     *
     * <p>Built-in probes target narrow class prefixes well below this cap. This limit protects
     * against overly broad custom probe patterns (such as {@code com.**}) matching tens of
     * thousands of classes, each requiring two ASM passes plus {@code COMPUTE_FRAMES} hierarchy
     * resolution during startup.
     */
    public static final int DEFAULT_MAX_CLASSES = 5000;

    /** Maximum number of per-class "unreachable loader" warnings logged before summarizing. */
    private static final int OUT_OF_REACH_REPORT_LIMIT = 10;

    private final ProbeRegistry registry;
    private final int maxClasses;

    /** Number of classes handed to ASM so far; stops advancing once {@link #maxClasses} is reached. */
    private final AtomicInteger handledClasses = new AtomicInteger();
    /** Number of matching classes bypassed after reaching {@link #maxClasses}. */
    private final AtomicInteger skippedByCap = new AtomicInteger();
    /** Ensures the cap-reached warning is logged only once. */
    private final AtomicInteger capReports = new AtomicInteger();
    /**
     * Deduplicates method-ownership clash warnings across repeated class retransformations.
     */
    private final Set<String> claimReports = Collections.synchronizedSet(new HashSet<>());
    /**
     * Deduplicates unreachable-loader warnings per class across initial load and retransformation.
     */
    private final Set<String> outOfReachReports = Collections.synchronizedSet(new HashSet<>());
    /**
     * Methods actually instrumented inside the bootstrap forbidden zone, formatted as
     * {@code internalClassName#methodNameDescriptor}.
     *
     * <p>Stored as a set so retransforming an already loaded class does not double-count.
     * In acceptance checks this set size must match {@code BootstrapWhitelist.size()}.
     */
    private final Set<String> bootstrapMethods =
            Collections.synchronizedSet(new LinkedHashSet<>());

    public ProbeTransformer(ProbeRegistry registry) {
        this(registry, DEFAULT_MAX_CLASSES);
    }

    public ProbeTransformer(ProbeRegistry registry, int maxClasses) {
        this.registry = registry;
        this.maxClasses = maxClasses;
    }

    /** Returns the number of classes handed to ASM so far. */
    public int handledClasses() {
        return handledClasses.get();
    }

    /** Returns the number of matching classes skipped after reaching {@link #maxClasses}. */
    public int skippedByCap() {
        return skippedByCap.get();
    }

    /** Returns the number of methods instrumented inside the bootstrap zone. */
    public int bootstrapMethods() {
        return bootstrapMethods.size();
    }

    /** Returns the methods instrumented inside the bootstrap zone in insertion order. */
    public java.util.List<String> bootstrapMethodNames() {
        synchronized (bootstrapMethods) {
            return new ArrayList<>(bootstrapMethods);
        }
    }

    @Override
    public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        // Fast first gate: rejects the vast majority of loaded classes immediately.
        if (className == null || !registry.mightMatch(className)) {
            return null;
        }

        // Transform-time bootstrap-zone guardrail (hardcoded, non-configurable).
        //
        // Complements definition-time pattern validation by checking whether the target class's
        // ClassLoader can actually resolve agent classes (rather than matching package prefixes,
        // which would wrongly block application-loaded javax.servlet classes).
        //
        // Classes in the bootstrap/platform zone are allowed through only when all three hold:
        // (1) covered by BootstrapWhitelist, (2) BootstrapLayer is installed on the bootstrap
        // class path, and (3) individual methods match BootstrapWhitelist in visitMethod.
        boolean bootstrapZone = ProbeGuard.isForbidden(loader, className);
        if (bootstrapZone
                && (!BootstrapWhitelist.coversClass(className) || !BootstrapLayer.isInstalled())) {
            reportOutOfReach(loader, className);
            return null;
        }

        try {
            // Collect ALL enabled probes matching this class rather than stopping at the first
            // match, so overlapping built-in and custom probe patterns resolve ownership per
            // method in ProbeClassVisitor.visitMethod.
            List<Probe> matched = new ArrayList<>();
            for (Probe probe : registry.enabledProbes()) {
                if (probe.matchesClass(className)) {
                    matched.add(probe);
                }
            }
            if (matched.isEmpty()) {
                return null;
            }

            // Second gate: inspect class header (superclass and interfaces) before counting or
            // parsing method bodies, allowing probes to match anonymous inner classes by interface.
            ClassReader reader = new ClassReader(classfileBuffer);
            String superName = reader.getSuperName();
            String[] interfaces = reader.getInterfaces();
            for (int i = matched.size() - 1; i >= 0; i--) {
                if (!matched.get(i).matchesClassHeader(className, superName, interfaces)) {
                    matched.remove(i);
                }
            }
            if (matched.isEmpty()) {
                return null;
            }

            // Enforce the ASM class cap. Non-atomic check-then-increment may admit one or two
            // extra classes under concurrent loading, which is harmless and avoids CAS contention.
            if (handledClasses.get() >= maxClasses) {
                skippedByCap.incrementAndGet();
                if (capReports.getAndIncrement() == 0) {
                    AgentLog.warn("Probe class instrumentation cap reached (" + maxClasses
                            + " classes); stopping instrumentation starting at "
                            + className.replace('/', '.') + ". One or more enabled probes have an "
                            + "overly broad class pattern -- narrow probe class patterns, or "
                            + "increase maxprobeclasses= if needed (each additional class adds "
                            + "bytecode parsing and stack map frame computation at startup).");
                }
                return null;
            }
            handledClasses.incrementAndGet();

            // Pre-scan original maxLocals for every method so the 2-slot long token can be placed
            // strictly past all method-body local variables (including exception-handler slots).
            MaxLocalsScanner scanner = new MaxLocalsScanner();
            // AnnotationProbe also needs MethodParameters attributes for @VlxProbe payload names;
            // ASM skips MethodParameters under SKIP_DEBUG, so retain debug info only when needed.
            AnnotationProbe annotationProbe = null;
            for (Probe probe : matched) {
                if (probe instanceof AnnotationProbe) {
                    annotationProbe = (AnnotationProbe) probe;
                    break;
                }
            }
            int scanOptions = annotationProbe != null ? ClassReader.SKIP_FRAMES
                    : ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG;
            reader.accept(scanner, scanOptions);
            // COMPUTE_FRAMES is required because injected try-finally handlers introduce new
            // branch targets that require StackMapTable entries on Java 7+ class files.
            SafeClassWriter fallback = new SafeClassWriter(reader, loader, ClassWriter.COMPUTE_FRAMES);
            ClassWriter writer = !"io/grpc/internal/DelayedClientCall".equals(className) ? fallback
                    : new ClassWriter(reader, ClassWriter.COMPUTE_FRAMES) {
                @Override protected String getCommonSuperClass(String left, String right) {
                    // Merging Listener and DelayedListener inside start() would load DelayedListener
                    // early and bypass its constructor alias hook; inspect its class header directly.
                    String listener="io/grpc/ClientCall$Listener";
                    String delayed="io/grpc/internal/DelayedClientCall$DelayedListener";
                    if ("io/grpc/internal/DelayedClientCall".equals(className)
                            && ((left.equals(listener)&&right.equals(delayed))
                                ||(right.equals(listener)&&left.equals(delayed)))) {
                        try (java.io.InputStream input=loader.getResourceAsStream(delayed+".class")) {
                            if(input!=null && listener.equals(new ClassReader(input).getSuperName()))
                                return listener;
                        } catch(java.io.IOException ignored) { }
                        throw new IllegalStateException("unsupported gRPC delayed listener hierarchy");
                    }
                    return fallback.getCommonSuperClass(left,right);
                }
            };
            int[] probeIds = new int[matched.size()];
            for (int i = 0; i < probeIds.length; i++) {
                probeIds[i] = registry.idOf(matched.get(i));
            }
            ProbeClassVisitor visitor = new ProbeClassVisitor(writer, matched, probeIds,
                    className, scanner, claimReports, bootstrapZone, bootstrapMethods);
            // Supply scanned @VlxProbe annotations and parameter names to AnnotationProbe for this class.
            if (annotationProbe != null) {
                annotationProbe.beginClass(scanner);
            }
            try {
                reader.accept(visitor, ClassReader.EXPAND_FRAMES);
            } finally {
                if (annotationProbe != null) {
                    annotationProbe.endClass();
                }
            }

            if (!visitor.changed) {
                return null;  // No methods matched; skip class rewrite.
            }
            AgentLog.debug("Instrumented " + className + " with probes: " + visitor.usedProbeNames());
            return writer.toByteArray();
        } catch (Throwable t) {
            // Never allow instrumentation errors to abort target application class loading.
            AgentLog.debug("Failed to instrument " + className + ", skipping: " + t);
            return null;
        }
    }

    /**
     * Logs a warning when an enabled probe matches a class whose loader cannot reach agent classes.
     *
     * <p>Without explicit feedback, a custom probe targeting platform/bootstrap classes (such as
     * {@code javax.naming.**}) would appear active while recording zero events.
     */
    private void reportOutOfReach(ClassLoader loader, String className) {
        // Skip internal profiler classes silently.
        if (ProbeGuard.isProfilerClass(className)) {
            return;
        }
        if (!outOfReachReports.add(className)) {
            return;
        }
        // Cap per-class warnings at 10 and emit a single summary line thereafter.
        int reported = outOfReachReports.size();
        if (reported > OUT_OF_REACH_REPORT_LIMIT) {
            if (reported == OUT_OF_REACH_REPORT_LIMIT + 1) {
                AgentLog.warn("Additional classes were skipped for the same reason (further "
                        + "per-class warnings suppressed). Narrow probe class patterns to your "
                        + "application packages to avoid matching JDK classes.");
            }
            return;
        }
        List<String> interested = new ArrayList<>();
        boolean anyBootstrapZoned = false;
        for (Probe probe : registry.enabledProbes()) {
            if (probe.matchesClass(className)) {
                interested.add(probe.name());
                anyBootstrapZoned |= probe instanceof ProbeRegistry.BootstrapZoned;
            }
        }
        if (interested.isEmpty()) {
            return;
        }
        String head = "Probe " + String.join(", ", interested) + " matched "
                + className.replace('/', '.') + ", skipped: ";
        // Report bootstrap-layer installation failure only for built-in BootstrapZoned probes.
        if (anyBootstrapZoned && BootstrapWhitelist.coversClass(className)
                && !BootstrapLayer.isInstalled()) {
            String failure = BootstrapLayer.failure();
            AgentLog.warn(head + "bootstrap layer is not installed"
                    + (failure == null ? "" : " (" + failure + ")")
                    + ". Instrumenting JDK classes without the bootstrap layer would inject "
                    + "unresolvable references and throw NoClassDefFoundError.");
        } else {
            AgentLog.warn(head + ProbeGuard.loaderReason(loader)
                    + " cannot resolve agent classes; injected calls would throw "
                    + "NoClassDefFoundError inside core JVM classes. Only hardcoded methods "
                    + "whitelisted for the five built-in probes (files / sockets / processes / "
                    + "jndi / rmi) can be instrumented in this layer.");
        }
    }

    /**
     * Single pre-scan pass recording original {@code maxLocals}, {@code @VlxProbe} method
     * annotations, and compiled parameter names.
     */
    private static final class MaxLocalsScanner extends ClassVisitor
            implements AnnotationProbe.Facts {

        private final Map<String, Integer> maxLocals = new HashMap<>();
        /** Maps {@code methodName + descriptor} to its {@code @VlxProbe} metadata, if annotated. */
        private final Map<String, AnnotationProbe.Mark> marks = new HashMap<>();

        MaxLocalsScanner() {
            super(ASM_API);
        }

        int maxLocalsOf(String name, String descriptor) {
            Integer value = maxLocals.get(name + descriptor);
            return value == null ? -1 : value;
        }

        @Override
        public AnnotationProbe.Mark markOf(String key) {
            return marks.get(key);
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor,
                                         String signature, String[] exceptions) {
            String key = name + descriptor;
            return new MethodVisitor(ASM_API) {
                /** Parameter names collected in order when compiled with {@code -parameters}. */
                private final List<String> parameterNames = new ArrayList<>();

                @Override
                public void visitParameter(String parameterName, int parameterAccess) {
                    parameterNames.add(parameterName == null ? "" : parameterName);
                }

                @Override
                public AnnotationVisitor visitAnnotation(String annotationDescriptor,
                                                         boolean visible) {
                    // @VlxProbe uses RetentionPolicy.CLASS (visible == false) so no runtime annotation JAR is needed.
                    if (!AnnotationProbe.DESCRIPTOR.equals(annotationDescriptor)) {
                        return null;
                    }
                    AnnotationProbe.Mark mark = new AnnotationProbe.Mark();
                    marks.put(key, mark);
                    return new AnnotationVisitor(ASM_API) {
                        @Override
                        public void visit(String attribute, Object value) {
                            if ("name".equals(attribute)) {
                                mark.name = String.valueOf(value);
                            } else if ("displayName".equals(attribute)) {
                                mark.displayName = String.valueOf(value);
                            } else if ("payload".equals(attribute)) {
                                mark.payload = String.valueOf(value);
                            } else if ("split".equals(attribute)) {
                                mark.split = Boolean.TRUE.equals(value);
                            }
                        }
                    };
                }

                @Override
                public void visitEnd() {
                    AnnotationProbe.Mark mark = marks.get(key);
                    if (mark != null && !parameterNames.isEmpty()) {
                        mark.parameterNames = parameterNames.toArray(new String[0]);
                    }
                }

                @Override
                public void visitMaxs(int maxStack, int methodMaxLocals) {
                    maxLocals.put(key, methodMaxLocals);
                }
            };
        }
    }

    private static final class ProbeClassVisitor extends ClassVisitor {
        /** All probes matching this class; ownership is resolved per method. */
        private final List<Probe> probes;
        private final int[] probeIds;
        private final String className;
        private final MaxLocalsScanner scanner;
        /** Tracks logged method-ownership clashes so each conflict is reported once. */
        private final Set<String> claimReports;
        /**
         * Whether this class resides in the bootstrap/platform zone where agent classes are
         * unreachable directly.
         *
         * <p>When {@code true}, only methods in {@link BootstrapWhitelist} may be instrumented,
         * and injected calls target {@link BootProbeRuntime} on the bootstrap class path.
         */
        private final boolean bootstrapZone;
        /** Records methods actually instrumented in the bootstrap zone for verification. */
        private final Set<String> bootstrapMethods;
        /** Names of probes that instrumented at least one method on this class (for debug logging). */
        private final Set<String> used = new LinkedHashSet<>();
        boolean changed;

        ProbeClassVisitor(ClassVisitor delegate, List<Probe> probes, int[] probeIds,
                          String className, MaxLocalsScanner scanner, Set<String> claimReports,
                          boolean bootstrapZone, Set<String> bootstrapMethods) {
            super(ASM_API, delegate);
            this.bootstrapZone = bootstrapZone;
            this.bootstrapMethods = bootstrapMethods;
            this.probes = probes;
            this.probeIds = probeIds;
            this.className = className;
            this.scanner = scanner;
            this.claimReports = claimReports;
        }

        String usedProbeNames() {
            return String.join(", ", used);
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor,
                                         String signature, String[] exceptions) {
            MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature,
                    exceptions);
            if (delegate == null) {
                return null;
            }

            // Method-level bootstrap whitelist check: never instrument unwhitelisted JDK methods
            // (such as ThreadLocal.get or AtomicLong.incrementAndGet used by reentrancy guards).
            if (bootstrapZone && !BootstrapWhitelist.allows(className, name, descriptor)) {
                return delegate;
            }

            // Resolve probe ownership per method rather than per class.
            Probe winner = null;
            Probe.InterceptPlan plan = null;
            int probeId = -1;
            for (int i = 0; i < probes.size(); i++) {
                Probe.InterceptPlan candidate = probes.get(i).planFor(className, name, descriptor,
                        access);
                if (candidate == null) {
                    continue;
                }
                if (plan == null) {
                    plan = candidate;
                    winner = probes.get(i);
                    probeId = probeIds[i];
                    continue;
                }
                // Only one probe may instrument a single method; first match wins and logs a warning.
                reportClash(winner, probes.get(i), name);
            }
            if (plan == null) {
                return delegate;
            }

            if (plan.kind == Probe.InterceptPlan.KIND_STREAM_WRAP
                    && Type.getReturnType(descriptor).getSort() != Type.OBJECT) {
                // Return-value wrapping is valid only on methods returning an object reference.
                AgentLog.warn("Probe " + winner.name() + " configured return-value wrapping on "
                        + className.replace('/', '.') + "." + name
                        + ", which does not return an object reference; skipping method.");
                return delegate;
            }

            if (bootstrapZone) {
                // Bootstrap-zone methods may only be claimed by built-in BootstrapZoned probes.
                if (!(winner instanceof ProbeRegistry.BootstrapZoned)) {
                    AgentLog.warn("Probe " + winner.name() + " matched JDK method "
                            + className.replace('/', '.') + "." + name
                            + "; only the five built-in bootstrap probes (files / sockets / "
                            + "processes / jndi / rmi) may instrument JDK classes, skipping.");
                    return delegate;
                }
                // Attaching payload to `this` requires an initialized receiver (ALOAD 0), which is
                // unavailable in static methods and before super() in constructors.
                boolean staticOrInit = (access & Opcodes.ACC_STATIC) != 0
                        || "<init>".equals(name);
                if (plan.attach == Probe.InterceptPlan.ATTACH_STORE_RECEIVER && staticOrInit) {
                    AgentLog.warn("Probe " + winner.name() + " configured receiver payload "
                            + "attachment on " + className.replace('/', '.') + "." + name
                            + ", which has no initialized receiver (static method or constructor); "
                            + "skipping method.");
                    return delegate;
                }
                // BootProbeRuntime exposes only the core bootstrap hooks and does not implement
                // async pairing, stream pairing, or typed payload attachment.
                if (plan.kind == Probe.InterceptPlan.KIND_ASYNC_BEGIN
                        || plan.kind == Probe.InterceptPlan.KIND_ASYNC_END
                        || plan.kind >= Probe.InterceptPlan.KIND_STREAM_SCOPE
                        || plan.attach == Probe.InterceptPlan.ATTACH_STORE_OBJECT_TYPED
                        || plan.attach == Probe.InterceptPlan.ATTACH_LOOKUP_TYPED) {
                    AgentLog.warn("Probe " + winner.name() + " configured async pairing, stream "
                            + "pairing, or typed attachment on JDK method "
                            + className.replace('/', '.') + "." + name
                            + ", which is unsupported by the bootstrap runtime; skipping method.");
                    return delegate;
                }
                bootstrapMethods.add(className + "#" + name + descriptor);
            }
            changed = true;
            used.add(winner.name());
            boolean isStatic = (access & Opcodes.ACC_STATIC) != 0;
            // Allow InterceptPlan to override probeId (used by @VlxProbe methods sharing one class).
            int effectiveProbeId = plan.probeId >= 0 ? plan.probeId : probeId;
            // Redirect JDK class calls to BootProbeRuntime on the bootstrap class path.
            String runtimeOwner = bootstrapZone ? BootProbeRuntime.INTERNAL_NAME
                    : ProbeRuntime.INTERNAL_NAME;
            if (plan.kind >= Probe.InterceptPlan.KIND_GRPC_METADATA
                    && plan.kind <= Probe.InterceptPlan.KIND_GRPC_LISTENER_ALIAS) {
                return new GrpcMethodVisitor(delegate, access, name, descriptor, plan.kind,
                        effectiveProbeId);
            }
            if (winner instanceof io.vlinx.profiler.agent.probe.ProbeRegistry.PrefixHinted
                    && winner.name().equals("grpc") && plan.kind == Probe.InterceptPlan.KIND_SPLIT) {
                delegate = new GrpcCallbackVisitor(delegate, access, name, descriptor,
                        name.equals("onMessage"));
            }
            return new ProbeMethodVisitor(delegate, plan, effectiveProbeId, isStatic, descriptor,
                    scanner.maxLocalsOf(name, descriptor), runtimeOwner);
        }

        private void reportClash(Probe winner, Probe loser, String methodName) {
            String key = className + "#" + methodName + "|" + loser.name();
            if (claimReports.add(key)) {
                AgentLog.warn("Probes " + winner.name() + " and " + loser.name()
                        + " both matched " + className.replace('/', '.') + "." + methodName
                        + "; only one probe can instrument a method, assigning to " + winner.name()
                        + ". Disable " + winner.name() + " (omit it from probes=) or select a "
                        + "non-overlapping method if " + loser.name() + " should claim it.");
            }
        }
    }

    /** Restores callback trace scope across all normal and exceptional exits independent of split rate limiting. */
    private static final class GrpcCallbackVisitor extends AdviceAdapter {
        private static final Type RUNTIME=Type.getObjectType("io/vlinx/profiler/agent/probe/GrpcRuntime");
        private final boolean message;
        private int ticket;
        private final Label start=new Label(),end=new Label(),handler=new Label();
        GrpcCallbackVisitor(MethodVisitor target,int access,String name,String desc,boolean message) {
            super(ASM_API,target,access,name,desc);this.message=message;
        }
        @Override protected void onMethodEnter() {
            loadThis();invokeStatic(RUNTIME,new Method("enterCallback","(Ljava/lang/Object;)Ljava/lang/Object;"));
            ticket=newLocal(Type.getType(Object.class));storeLocal(ticket);
            if(message) {loadThis();invokeStatic(RUNTIME,new Method("received","(Ljava/lang/Object;)V"));}
            mark(start);
        }
        @Override protected void onMethodExit(int opcode) {
            if(opcode==ATHROW)return;
            loadLocal(ticket);visitInsn(ACONST_NULL);invokeStatic(RUNTIME,new Method("leaveCallback","(Ljava/lang/Object;Ljava/lang/Throwable;)V"));
        }
        @Override public void visitMaxs(int stack,int locals) {
            mark(end);visitTryCatchBlock(start,end,handler,"java/lang/Throwable");mark(handler);
            int error=newLocal(Type.getType(Throwable.class));storeLocal(error);loadLocal(ticket);loadLocal(error);
            invokeStatic(RUNTIME,new Method("leaveCallback","(Ljava/lang/Object;Ljava/lang/Throwable;)V"));
            loadLocal(error);throwException();super.visitMaxs(stack,locals);
        }
    }

    private static final class GrpcMethodVisitor extends AdviceAdapter {
        private static final Type RUNTIME = Type.getObjectType("io/vlinx/profiler/agent/probe/GrpcRuntime");
        private final int kind, probeId;
        private int ticket;
        private final Label start = new Label(), end = new Label(), handler = new Label();
        GrpcMethodVisitor(MethodVisitor target, int access, String name, String desc, int kind, int id) {
            super(ASM_API,target,access,name,desc); this.kind=kind; probeId=id;
        }
        @Override protected void onMethodEnter() {
            if(kind==Probe.InterceptPlan.KIND_GRPC_SERVER_START) {
                push(probeId); loadArg(0); loadArg(1);
                invokeStatic(RUNTIME,new Method("startServer","(ILjava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"));
                ticket=newLocal(Type.getType(Object.class)); storeLocal(ticket); mark(start);
            } else if(kind==Probe.InterceptPlan.KIND_GRPC_START) {
                push(probeId); loadThis(); loadArg(0); loadArg(1);
                invokeStatic(RUNTIME,new Method("start","(ILjava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"));
                ticket=newLocal(Type.getType(Object.class)); storeLocal(ticket); mark(start);
            } else if(kind==Probe.InterceptPlan.KIND_GRPC_RECEIVE) {
                callbackTicket();
                loadThis(); invokeStatic(RUNTIME,new Method("received","(Ljava/lang/Object;)V"));
                mark(start);
            } else if(kind==Probe.InterceptPlan.KIND_GRPC_CLOSE) {
                callbackTicket();
                loadThis(); loadArg(0); invokeStatic(RUNTIME,new Method("close","(Ljava/lang/Object;Ljava/lang/Object;)V"));
                mark(start);
            } else if(kind==Probe.InterceptPlan.KIND_GRPC_CANCEL) {
                loadThis(); invokeStatic(RUNTIME,new Method("cancel","(Ljava/lang/Object;)V"));
            } else if(kind==Probe.InterceptPlan.KIND_GRPC_SEND) {
                loadThis(); invokeStatic(RUNTIME,new Method("sending","(Ljava/lang/Object;)Ljava/lang/Object;"));
                ticket=newLocal(Type.getType(Object.class)); storeLocal(ticket); mark(start);
            } else if(kind==Probe.InterceptPlan.KIND_GRPC_SERVER_CLOSE) {
                mark(start);
            } else if(kind==Probe.InterceptPlan.KIND_GRPC_SERVER_CANCEL) {
                callbackTicket();
                loadThis(); invokeStatic(RUNTIME,new Method("serverCancelled","(Ljava/lang/Object;)V"));
                mark(start);
            }
        }
        private void callbackTicket() {
            loadThis(); invokeStatic(RUNTIME,new Method("enterCallback","(Ljava/lang/Object;)Ljava/lang/Object;"));
            ticket=newLocal(Type.getType(Object.class)); storeLocal(ticket);
        }
        private boolean callback() {
            return kind==Probe.InterceptPlan.KIND_GRPC_RECEIVE ||kind==Probe.InterceptPlan.KIND_GRPC_CLOSE
                    ||kind==Probe.InterceptPlan.KIND_GRPC_SERVER_CANCEL;
        }
        @Override protected void onMethodExit(int opcode) {
            if(opcode==ATHROW) return;
            if(kind==Probe.InterceptPlan.KIND_GRPC_METADATA && opcode==ARETURN) {
                dup(); loadArg(0);
                invokeStatic(Type.getObjectType("io/vlinx/profiler/agent/probe/GrpcCallMetadata"),
                        new Method("bind","(Ljava/lang/Object;Ljava/lang/Object;)V"));
            } else if(kind==Probe.InterceptPlan.KIND_GRPC_LISTENER_ALIAS) {
                loadThis();loadArg(0);invokeStatic(RUNTIME,new Method("bindListenerAlias","(Ljava/lang/Object;Ljava/lang/Object;)V"));
            } else if(kind==Probe.InterceptPlan.KIND_GRPC_SERVER_START && opcode==ARETURN) {
                dup(); int listener=newLocal(Type.getType(Object.class)); storeLocal(listener);
                loadLocal(ticket); loadLocal(listener); visitInsn(ACONST_NULL);
                invokeStatic(RUNTIME,new Method("serverStarted","(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Throwable;)V"));
            } else if(kind==Probe.InterceptPlan.KIND_GRPC_SERVER_CLOSE) {
                loadThis(); loadArg(0); invokeStatic(RUNTIME,new Method("closeCall","(Ljava/lang/Object;Ljava/lang/Object;)V"));
            } else if(kind==Probe.InterceptPlan.KIND_GRPC_SEND) {
                loadLocal(ticket); visitInsn(ACONST_NULL);
                invokeStatic(RUNTIME,new Method("sent","(Ljava/lang/Object;Ljava/lang/Throwable;)V"));
            } else if(kind==Probe.InterceptPlan.KIND_GRPC_START) {
                loadLocal(ticket); visitInsn(ACONST_NULL);
                invokeStatic(RUNTIME,new Method("started","(Ljava/lang/Object;Ljava/lang/Throwable;)V"));
            } else if(callback()) {
                loadLocal(ticket); visitInsn(ACONST_NULL);
                invokeStatic(RUNTIME,new Method("leaveCallback","(Ljava/lang/Object;Ljava/lang/Throwable;)V"));
            }
        }
        @Override public void visitMaxs(int stack,int locals) {
            if(kind==Probe.InterceptPlan.KIND_GRPC_START || kind==Probe.InterceptPlan.KIND_GRPC_SEND
                    ||kind==Probe.InterceptPlan.KIND_GRPC_SERVER_START ||kind==Probe.InterceptPlan.KIND_GRPC_SERVER_CLOSE ||callback()) {
                mark(end); visitTryCatchBlock(start,end,handler,"java/lang/Throwable"); mark(handler);
                int error=newLocal(Type.getType(Throwable.class)); storeLocal(error);
                if(kind==Probe.InterceptPlan.KIND_GRPC_SERVER_CLOSE) loadThis(); else loadLocal(ticket);
                loadLocal(error);
                String hook=kind==Probe.InterceptPlan.KIND_GRPC_SEND?"sent":
                        kind==Probe.InterceptPlan.KIND_GRPC_SERVER_CLOSE?"failed":callback()?"leaveCallback":"started";
                invokeStatic(RUNTIME,new Method(hook,
                        "(Ljava/lang/Object;Ljava/lang/Throwable;)V"));
                loadLocal(error); throwException();
            }
            super.visitMaxs(stack,locals);
        }
    }

    private static final class ProbeMethodVisitor extends MethodVisitor {
        private final Probe.InterceptPlan plan;
        private final int probeId;
        private final boolean isStatic;
        private final Type[] argTypes;
        /** Original method maxLocals; the 2-slot token is placed after it. */
        private final int originalMaxLocals;
        /**
         * Internal name of the target runtime helper ({@code ProbeRuntime} for application classes,
         * {@code BootProbeRuntime} for bootstrap JDK classes; both expose identical descriptors).
         */
        private final String runtimeOwner;

        private final Label tryStart = new Label();
        private final Label tryEnd = new Label();
        private final Label handler = new Label();

        /** Local variable slot index holding the entry token, assigned in {@link #visitCode()}. */
        private int tokenSlot = -1;

        /** Declared method return type, used for {@code CHECKCAST} on wrapped return values. */
        private final Type returnType;

        ProbeMethodVisitor(MethodVisitor delegate, Probe.InterceptPlan plan, int probeId,
                           boolean isStatic, String descriptor, int originalMaxLocals,
                           String runtimeOwner) {
            super(ASM_API, delegate);
            this.runtimeOwner = runtimeOwner;
            this.plan = plan;
            this.probeId = probeId;
            this.isStatic = isStatic;
            this.argTypes = Type.getArgumentTypes(descriptor);
            this.returnType = Type.getReturnType(descriptor);
            this.originalMaxLocals = originalMaxLocals;
        }

        /**
         * Returns {@code true} when this method only attaches a payload string without recording
         * an event (for example, {@code prepareStatement(sql)}, where recording an event would
         * double-count every prepared SQL execution).
         */
        private boolean attachOnly() {
            return plan.attach == Probe.InterceptPlan.ATTACH_STORE
                    || plan.attach == Probe.InterceptPlan.ATTACH_STORE_OBJECT
                    || plan.attach == Probe.InterceptPlan.ATTACH_STORE_OBJECT_TYPED
                    || plan.attach == Probe.InterceptPlan.ATTACH_STORE_RECEIVER;
        }

        /**
         * Returns {@code true} when the async pairing key is the method's return value (requiring
         * a local token slot across execution). Neither async begin nor async end wraps in
         * try-finally: binding happens only on normal return, and completion merely looks up the
         * pending entry.
         */
        private boolean asyncKeyIsReturn() {
            return plan.asyncKeyIndex == Probe.InterceptPlan.ASYNC_KEY_RETURN;
        }

        /**
         * Stream callback points that only perform a table lookup on entry (item, completion, failure)
         * without holding a token or try-finally block.
         */
        private boolean streamKeyedOnly() {
            return plan.kind == Probe.InterceptPlan.KIND_STREAM_ITEM
                    || plan.kind == Probe.InterceptPlan.KIND_STREAM_END
                    || plan.kind == Probe.InterceptPlan.KIND_STREAM_FAIL;
        }

        /**
         * Returns {@code true} for async or stream initiation points (identical bytecode layout,
         * differing only in the runtime bind method name).
         */
        private boolean issuePoint() {
            return plan.kind == Probe.InterceptPlan.KIND_ASYNC_BEGIN
                    || plan.kind == Probe.InterceptPlan.KIND_STREAM_BEGIN;
        }

        /** Returns the runtime bind method name for async vs. stream initiation points. */
        private String bindMethod() {
            return plan.kind == Probe.InterceptPlan.KIND_STREAM_BEGIN ? "onStreamBind"
                    : "onAsyncBind";
        }

        /**
         * Pushes the async/stream pairing key onto the stack (return-value keys are handled at
         * {@code ARETURN} instead; {@link Probe.InterceptPlan#ASYNC_KEY_RECEIVER} equals
         * {@link #RECEIVER_ARG}).
         */
        private void pushAsyncKey() {
            pushObjectArg(plan.asyncKeyIndex);
        }

        /**
         * Returns {@code true} when this method only injects or captures trace headers without
         * recording a probe event.
         */
        private boolean traceOnly() {
            return plan.kind == Probe.InterceptPlan.KIND_TRACE_INJECT
                    || plan.kind == Probe.InterceptPlan.KIND_TRACE_CAPTURE;
        }

        /** Returns {@code true} when inbound trace headers reside on the method return value (e.g. JMS {@code receive}, Kafka {@code poll}). */
        private boolean traceFromReturn() {
            return plan.traceObjectArgIndex == Probe.InterceptPlan.TRACE_FROM_RETURN;
        }

        @Override
        public void visitCode() {
            if (attachOnly()) {
                super.visitCode();
                if (plan.attach == Probe.InterceptPlan.ATTACH_STORE_RECEIVER && !isStatic) {
                    // Attach payload to `this` on method entry (e.g. FileInputStream.open(String),
                    // where the path is only available here and subsequent read() calls only see `this`).
                    pushInt(probeId);
                    super.visitVarInsn(Opcodes.ALOAD, 0);
                    if (plan.payloadObjectArgIndex != -1) {
                        // Resolve payload from one or two object arguments (e.g. SocketChannelImpl.connect
                        // or Jedis sendCommand(command, args)); push null when the second arg is unused.
                        pushObjectArg(plan.payloadObjectArgIndex);
                        if (plan.payloadObjectArgIndex2 != -1) {
                            pushObjectArg(plan.payloadObjectArgIndex2);
                        } else {
                            super.visitInsn(Opcodes.ACONST_NULL);
                        }
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner,
                                "onAttachPayloadObject", ProbeRuntime.ON_ATTACH_OBJECT_DESC,
                                false);
                    } else {
                        pushPayload();
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner,
                                "onAttachPayload", ProbeRuntime.ON_ATTACH_DESC, false);
                    }
                }
                return;
            }
            if (plan.kind == Probe.InterceptPlan.KIND_ASYNC_END) {
                // Async completion: resolve pending entry by key and record event; no try-finally needed.
                super.visitCode();
                pushInt(probeId);
                pushAsyncKey();
                super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner, "onAsyncEnd",
                        ProbeRuntime.ON_ASYNC_END_DESC, false);
                return;
            }
            if (streamKeyedOnly()) {
                // Stream item / completion / failure points: single keyed lookup on entry.
                super.visitCode();
                pushInt(probeId);
                pushAsyncKey();
                if (plan.kind == Probe.InterceptPlan.KIND_STREAM_ITEM) {
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner, "onStreamItem",
                            ProbeRuntime.ON_STREAM_ITEM_DESC, false);
                } else {
                    super.visitInsn(plan.kind == Probe.InterceptPlan.KIND_STREAM_FAIL
                            ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner, "onStreamEnd",
                            ProbeRuntime.ON_STREAM_END_DESC, false);
                }
                return;
            }
            if (plan.kind == Probe.InterceptPlan.KIND_STREAM_WRAP) {
                // Return-value stream wrapper: capture start timestamp in tokenSlot on entry and
                // wrap the returned stream at each ARETURN (no try-finally needed on throw).
                super.visitCode();
                int afterArgs = isStatic ? 0 : 1;
                for (Type t : argTypes) {
                    afterArgs += t.getSize();
                }
                tokenSlot = Math.max(afterArgs, originalMaxLocals);
                pushInt(probeId);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner, "onAsyncBegin",
                        ProbeRuntime.ON_ASYNC_BEGIN_DESC, false);
                super.visitVarInsn(Opcodes.LSTORE, tokenSlot);
                return;
            }
            if (issuePoint()) {
                super.visitCode();
                if (asyncKeyIsReturn()) {
                    // Pairing key is the return value, which does not exist yet on entry;
                    // store the start timestamp in tokenSlot and bind at each normal ARETURN.
                    int afterArgs = isStatic ? 0 : 1;
                    for (Type t : argTypes) {
                        afterArgs += t.getSize();
                    }
                    tokenSlot = Math.max(afterArgs, originalMaxLocals);
                    pushInt(probeId);
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner, "onAsyncBegin",
                            ProbeRuntime.ON_ASYNC_BEGIN_DESC, false);
                    super.visitVarInsn(Opcodes.LSTORE, tokenSlot);
                    return;
                }
                // Pairing key is receiver or an argument already available on entry; capture
                // timestamp and bind immediately without allocating a local variable slot.
                pushAsyncKey();
                pushInt(probeId);
                pushInt(plan.eventType);
                pushObjectArg(plan.payloadObjectArgIndex);
                pushInt(probeId);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner, "onAsyncBegin",
                        ProbeRuntime.ON_ASYNC_BEGIN_DESC, false);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner, bindMethod(),
                        ProbeRuntime.ON_ASYNC_BIND_DESC, false);
                return;
            }
            if (plan.kind == Probe.InterceptPlan.KIND_TRACE_CAPTURE) {
                // Capture inbound trace header keyed by an object accessible later; entry-only hook.
                super.visitCode();
                pushInt(probeId);
                pushObjectArg(plan.payloadObjectArgIndex);
                pushObjectArg(plan.traceObjectArgIndex);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner, "onTraceCapture",
                        ProbeRuntime.ON_TRACE_CAPTURE_DESC, false);
                return;
            }
            if (plan.kind == Probe.InterceptPlan.KIND_STREAM_SCOPE_FILL) {
                // Populate payload into the enclosing thread-local stream scope slot; entry-only hook.
                super.visitCode();
                pushInt(probeId);
                pushInt(plan.eventType);
                pushObjectArg(plan.payloadObjectArgIndex);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner, "onStreamScopeFill",
                        ProbeRuntime.ON_STREAM_SCOPE_FILL_DESC, false);
                return;
            }
            super.visitCode();

            // Place the 2-slot long token strictly after all original method locals (not merely
            // after parameters, which would collide with method-body locals and cause VerifyError).
            int afterArgs = isStatic ? 0 : 1;
            for (Type t : argTypes) {
                afterArgs += t.getSize();
            }
            tokenSlot = Math.max(afterArgs, originalMaxLocals);

            if (plan.kind == Probe.InterceptPlan.KIND_STREAM_SCOPE) {
                // Enclosing stream initiation scope: set thread-local payload/eventType on entry
                // and clear in try-finally so thrown exceptions never leak stale scope onto the thread.
                pushInt(probeId);
                pushInt(plan.eventType);
                pushObjectArg(plan.payloadObjectArgIndex);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner, "onStreamScope",
                        ProbeRuntime.ON_STREAM_SCOPE_DESC, false);
                super.visitVarInsn(Opcodes.LSTORE, tokenSlot);
                super.visitLabel(tryStart);
                return;
            }

            if (plan.kind == Probe.InterceptPlan.KIND_CONTROL_CLOSE && !isStatic) {
                // Unregister the control object on method entry rather than return so connections
                // whose close() throws are not misreported as leaked open objects.
                pushInt(probeId);
                super.visitVarInsn(Opcodes.ALOAD, 0);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner,
                        "onControlClose", ProbeRuntime.ON_CONTROL_CLOSE_DESC, false);
            }

            pushInt(probeId);
            pushInt(plan.eventType);
            if (plan.kind == Probe.InterceptPlan.KIND_TRACE_INJECT) {
                pushObjectArg(plan.payloadObjectArgIndex);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner, "onTraceInject",
                        ProbeRuntime.ON_TRACE_INJECT_DESC, false);
            } else if (plan.payloadObjectArgIndex == RECEIVER_ARG
                    || plan.payloadObjectArgIndex >= 0) {
                pushObjectArg(plan.payloadObjectArgIndex);
                if (plan.traceObjectArgIndex == RECEIVER_ARG
                        || plan.traceObjectArgIndex >= 0) {
                    // Payload and trace header live on separate arguments (e.g. JMS send(dest, msg)).
                    pushObjectArg(plan.traceObjectArgIndex);
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner,
                            "onEnterObject2", ProbeRuntime.ON_ENTER_OBJECT2_DESC, false);
                } else if (traceFromReturn()) {
                    // Trace header is on the return value and unavailable at entry; pass null
                    // explicitly so entry does not open a spurious root span.
                    super.visitInsn(Opcodes.ACONST_NULL);
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner,
                            "onEnterObject2", ProbeRuntime.ON_ENTER_OBJECT2_DESC, false);
                } else {
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner,
                            "onEnterObject", ProbeRuntime.ON_ENTER_OBJECT_DESC, false);
                }
            } else if (plan.attach == Probe.InterceptPlan.ATTACH_LOOKUP_TYPED && !isStatic) {
                // Look up both payload and event type previously attached to `this` (e.g. LangChain4j RequestExecutor).
                super.visitVarInsn(Opcodes.ALOAD, 0);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner,
                        "onEnterAttachedTyped", ProbeRuntime.ON_ENTER_ATTACHED_TYPED_DESC,
                        false);
            } else if (plan.attach == Probe.InterceptPlan.ATTACH_LOOKUP && !isStatic) {
                // Look up payload previously attached to `this` (e.g. PreparedStatement SQL).
                super.visitVarInsn(Opcodes.ALOAD, 0);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner,
                        "onEnterAttached", ProbeRuntime.ON_ENTER_ATTACHED_DESC, false);
            } else {
                pushPayload();
                super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner, "onEnter",
                        ProbeRuntime.ON_ENTER_DESC, false);
            }
            super.visitVarInsn(Opcodes.LSTORE, tokenSlot);

            super.visitLabel(tryStart);
        }

        /** Pushes the first {@link String} method parameter onto the stack, or {@code null} if none exists. */
        private void pushFirstStringArg() {
            int slot = isStatic ? 0 : 1;
            for (Type argType : argTypes) {
                if (argType.getSort() == Type.OBJECT
                        && "java/lang/String".equals(argType.getInternalName())) {
                    super.visitVarInsn(Opcodes.ALOAD, slot);
                    return;
                }
                slot += argType.getSize();
            }
            super.visitInsn(Opcodes.ACONST_NULL);
        }

        /** Pushes an object-reference parameter (or {@code this} for {@link #RECEIVER_ARG}), or {@code null} for primitives. */
        private void pushObjectArg(int index) {
            if (index == RECEIVER_ARG) {
                // Special sentinel: extract payload from `this` (e.g. no-arg OkHttp Call.execute()).
                if (isStatic) {
                    super.visitInsn(Opcodes.ACONST_NULL);
                } else {
                    super.visitVarInsn(Opcodes.ALOAD, 0);
                }
                return;
            }
            if (index < 0 || index >= argTypes.length) {
                super.visitInsn(Opcodes.ACONST_NULL);
                return;
            }
            Type argType = argTypes[index];
            if (argType.getSort() != Type.OBJECT && argType.getSort() != Type.ARRAY) {
                super.visitInsn(Opcodes.ACONST_NULL);
                return;
            }
            int slot = isStatic ? 0 : 1;
            for (int i = 0; i < index; i++) {
                slot += argTypes[i].getSize();
            }
            super.visitVarInsn(Opcodes.ALOAD, slot);
        }

        /** Pushes the configured {@link String} payload argument onto the stack, or {@code null} if unavailable. */
        private void pushPayload() {
            int index = plan.payloadArgIndex;
            if (index < 0 || index >= argTypes.length) {
                super.visitInsn(Opcodes.ACONST_NULL);
                return;
            }
            Type argType = argTypes[index];
            if (argType.getSort() != Type.OBJECT && argType.getSort() != Type.ARRAY) {
                // Never auto-box primitive arguments on the hot path.
                super.visitInsn(Opcodes.ACONST_NULL);
                return;
            }
            int slot = isStatic ? 0 : 1;
            for (int i = 0; i < index; i++) {
                slot += argTypes[i].getSize();
            }
            super.visitVarInsn(Opcodes.ALOAD, slot);
            if (!"java/lang/String".equals(argType.getInternalName())) {
                // Do not invoke arbitrary user toString() on the direct String payload path; push null.
                super.visitInsn(Opcodes.POP);
                super.visitInsn(Opcodes.ACONST_NULL);
            }
        }

        private void pushInt(int value) {
            if (value >= -1 && value <= 5) {
                super.visitInsn(Opcodes.ICONST_0 + value);
            } else if (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) {
                super.visitIntInsn(Opcodes.BIPUSH, value);
            } else {
                super.visitLdcInsn(value);
            }
        }

        /**
         * @param threw {@code true} when emitting cleanup inside the exception handler
         */
        private void emitExit(boolean threw) {
            if (plan.kind == Probe.InterceptPlan.KIND_STREAM_SCOPE) {
                // Stream initiation scope emits no event on exit; only clears the thread-local slot.
                pushInt(probeId);
                super.visitVarInsn(Opcodes.LLOAD, tokenSlot);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner, "onStreamScopeExit",
                        ProbeRuntime.ON_STREAM_SCOPE_EXIT_DESC, false);
                return;
            }
            if (plan.kind == Probe.InterceptPlan.KIND_TRACE_INJECT) {
                // Header-only injection emits no probe event; exit simply closes the opened trace span.
                pushInt(probeId);
                super.visitVarInsn(Opcodes.LLOAD, tokenSlot);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner, "onTraceInjectExit",
                        ProbeRuntime.ON_TRACE_INJECT_EXIT_DESC, false);
                return;
            }
            pushInt(probeId);
            pushInt(plan.eventType);
            super.visitVarInsn(Opcodes.LLOAD, tokenSlot);
            super.visitInsn(threw ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner, "onExit",
                    ProbeRuntime.ON_EXIT_DESC, false);
        }

        /**
         * Emits normal-return exit passing the return value on top of the stack as the first argument
         * to {@code onExitTraced} via {@code DUP} without needing an extra local slot.
         */
        private void emitExitWithReturn() {
            super.visitInsn(Opcodes.DUP);
            pushInt(probeId);
            pushInt(plan.eventType);
            super.visitVarInsn(Opcodes.LLOAD, tokenSlot);
            super.visitInsn(Opcodes.ICONST_0);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner, "onExitTraced",
                    ProbeRuntime.ON_EXIT_TRACED_DESC, false);
        }

        @Override
        public void visitInsn(int opcode) {
            if (attachOnly()) {
                // ATTACH_STORE_RECEIVER was already emitted on entry in visitCode().
                if (opcode == Opcodes.ARETURN
                        && plan.attach == Probe.InterceptPlan.ATTACH_STORE_OBJECT_TYPED) {
                    // Attach both payload and event type to the returned object.
                    // Stack: [ret] -> [ret, probeId, eventType, ret, payloadArg]
                    super.visitInsn(Opcodes.DUP);         // ret, ret
                    pushInt(probeId);                     // ret, ret, probeId
                    pushInt(plan.eventType);              // ret, ret, probeId, eventType
                    super.visitInsn(Opcodes.DUP2_X1);
                    super.visitInsn(Opcodes.POP2);        // ret, probeId, eventType, ret
                    pushObjectArg(plan.payloadObjectArgIndex);
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner,
                            "onAttachPayloadTyped", ProbeRuntime.ON_ATTACH_TYPED_DESC, false);
                    super.visitInsn(opcode);
                    return;
                }
                if (opcode == Opcodes.ARETURN
                        && plan.attach != Probe.InterceptPlan.ATTACH_STORE_RECEIVER) {
                    super.visitInsn(Opcodes.DUP);
                    pushInt(probeId);
                    super.visitInsn(Opcodes.SWAP);
                    if (plan.attach == Probe.InterceptPlan.ATTACH_STORE_OBJECT) {
                        // Compute payload from two object arguments (e.g. Jedis command + key).
                        pushObjectArg(plan.payloadObjectArgIndex);
                        pushObjectArg(plan.payloadObjectArgIndex2);
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner,
                                "onAttachPayloadObject", ProbeRuntime.ON_ATTACH_OBJECT_DESC,
                                false);
                    } else {
                        pushPayload();
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner,
                                "onAttachPayload", ProbeRuntime.ON_ATTACH_DESC, false);
                    }
                }
                super.visitInsn(opcode);
                return;
            }
            if (plan.kind == Probe.InterceptPlan.KIND_STREAM_WRAP) {
                if (opcode == Opcodes.ARETURN) {
                    // Pass the returned stream to onStreamWrap and CHECKCAST back to the declared return type.
                    pushInt(probeId);
                    pushInt(plan.eventType);
                    pushObjectArg(plan.payloadObjectArgIndex);
                    super.visitVarInsn(Opcodes.LLOAD, tokenSlot);
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner, "onStreamWrap",
                            ProbeRuntime.ON_STREAM_WRAP_DESC, false);
                    super.visitTypeInsn(Opcodes.CHECKCAST, returnType.getInternalName());
                }
                super.visitInsn(opcode);
                return;
            }
            if (plan.kind == Probe.InterceptPlan.KIND_TRACE_CAPTURE
                    || plan.kind == Probe.InterceptPlan.KIND_STREAM_SCOPE_FILL
                    || plan.kind == Probe.InterceptPlan.KIND_ASYNC_END
                    || streamKeyedOnly()) {
                // Single entry-only hook already emitted in visitCode().
                super.visitInsn(opcode);
                return;
            }
            if (issuePoint()) {
                if (asyncKeyIsReturn() && opcode == Opcodes.ARETURN) {
                    // Duplicate the return value to bind the pending entry while returning the original object.
                    super.visitInsn(Opcodes.DUP);
                    pushInt(probeId);
                    pushInt(plan.eventType);
                    pushObjectArg(plan.payloadObjectArgIndex);
                    super.visitVarInsn(Opcodes.LLOAD, tokenSlot);
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner, bindMethod(),
                            ProbeRuntime.ON_ASYNC_BIND_DESC, false);
                }
                super.visitInsn(opcode);
                return;
            }
            // Emit cleanup before every normal return instruction.
            if (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN) {
                if (plan.attach == Probe.InterceptPlan.ATTACH_STORE
                        && opcode == Opcodes.ARETURN) {
                    // Attach payload to the returned object (e.g. PreparedStatement).
                    super.visitInsn(Opcodes.DUP);
                    pushInt(probeId);
                    super.visitInsn(Opcodes.SWAP);
                    pushPayload();
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner,
                            "onAttachPayload", ProbeRuntime.ON_ATTACH_DESC, false);
                }
                if (plan.kind == Probe.InterceptPlan.KIND_CONTROL_OPEN
                        && opcode == Opcodes.ARETURN) {
                    // Register newly opened control object using the first String parameter (e.g. JDBC URL) as hint.
                    super.visitInsn(Opcodes.DUP);
                    pushInt(probeId);
                    super.visitInsn(Opcodes.SWAP);
                    pushFirstStringArg();
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, runtimeOwner,
                            "onControlOpen", ProbeRuntime.ON_CONTROL_OPEN_DESC, false);
                }
                if (traceFromReturn() && opcode == Opcodes.ARETURN) {
                    emitExitWithReturn();
                } else {
                    emitExit(false);
                }
            }
            super.visitInsn(opcode);
        }

        @Override
        public void visitMaxs(int maxStack, int maxLocals) {
            if (plan.kind == Probe.InterceptPlan.KIND_TRACE_CAPTURE
                    || plan.kind == Probe.InterceptPlan.KIND_STREAM_SCOPE_FILL) {
                // Single entry call pushing 3 operand slots; no token slot or exception handler.
                super.visitMaxs(Math.max(maxStack, 3), maxLocals);
                return;
            }
            if (attachOnly()) {
                // Attach-only methods allocate no token slot or try-finally; peak stack is 6 slots.
                super.visitMaxs(Math.max(maxStack, 6), maxLocals);
                return;
            }
            if (plan.kind == Probe.InterceptPlan.KIND_ASYNC_END || streamKeyedOnly()) {
                // Single keyed lookup pushing at most 3 operand slots; no token slot or handler.
                super.visitMaxs(Math.max(maxStack, 3), maxLocals);
                return;
            }
            if (plan.kind == Probe.InterceptPlan.KIND_STREAM_WRAP) {
                // Return-value wrapping uses a 2-slot token without try-finally (tryStart is unvisited);
                // peak stack is 6 slots (ret, probeId, eventType, payloadSource, 2-slot token).
                super.visitMaxs(Math.max(maxStack, 6), tokenSlot + 2);
                return;
            }
            if (issuePoint()) {
                // Bind call pushes 6 operand slots (key, probeId, eventType, payloadSource, 2-slot token).
                if (asyncKeyIsReturn()) {
                    super.visitMaxs(Math.max(maxStack, 6), tokenSlot + 2);
                } else {
                    super.visitMaxs(Math.max(maxStack, 6), maxLocals);
                }
                return;
            }
            // Emit catch-all exception handler recording exceptional exit and rethrowing unchanged.
            super.visitLabel(tryEnd);
            super.visitLabel(handler);
            emitExit(true);
            super.visitInsn(Opcodes.ATHROW);
            super.visitTryCatchBlock(tryStart, tryEnd, handler, null);

            // Reserve 2 local slots for the token and up to 7 stack slots for exit + control-open hooks.
            super.visitMaxs(Math.max(maxStack, 7), tokenSlot + 2);
        }
    }
}
