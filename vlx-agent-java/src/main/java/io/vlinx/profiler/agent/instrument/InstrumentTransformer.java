package io.vlinx.profiler.agent.instrument;

import io.vlinx.profiler.agent.AgentLog;
import io.vlinx.profiler.agent.probe.ProbeGuard;
import io.vlinx.profiler.agent.transform.SafeClassWriter;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.AdviceAdapter;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bytecode transformer for instrumentation CPU profiling, Call Tracer, and Complexity Analysis.
 * Inserts entry and exit hooks into methods accepted by the active {@link InstrumentFilter}.
 *
 * <p>This transformer is independent of {@code ProbeTransformer}, sharing only ASM and
 * {@link SafeClassWriter} (see {@link InstrumentNative} for details on why the two models stay
 * separate). Both transformers can remain registered simultaneously: each allocates its own local
 * variable slots via ASM without colliding.
 *
 * <h2>Instrumented Method Shape</h2>
 * <pre>
 *   Object token = InstrumentRuntime.onEnter(methodId);      // onEnterCompact for compact classes
 *   try {
 *       ... original method body ...
 *       InstrumentRuntime.onExit(token);      // before every normal return
 *   } catch (Throwable t) {
 *       InstrumentRuntime.onExit(token);
 *       throw t;
 *   }
 * </pre>
 *
 * <p>A fallback catch-all handler is mandatory so methods exiting via uncaught exceptions still
 * pop their shadow stack frame rather than leaking depth until all subsequent calls are truncated.
 *
 * <h2>Why {@link AdviceAdapter}</h2>
 *
 * <p>The JVM bytecode verifier forbids exception handlers from covering instructions prior to
 * {@code super()} / {@code this()} initialization in constructors. ASM's {@link AdviceAdapter}
 * guarantees {@code onMethodEnter} fires strictly after the delegating constructor call, even in
 * the presence of nested {@code new} expressions, and provides {@code newLocal} via
 * {@code LocalVariablesSorter}.
 */
public final class InstrumentTransformer implements ClassFileTransformer {

    private static final int ASM_API = Opcodes.ASM9;
    private static final Type OBJECT_TYPE = Type.getObjectType("java/lang/Object");

    /**
     * Default cap on instrumented classes to protect startup time and memory when an overly broad
     * filter matches the entire application classpath.
     */
    public static final int DEFAULT_MAX_CLASSES = 20000;

    /**
     * Assigns integer method IDs embedded into instrumented bytecode.
     *
     * <p>In production this delegates to {@link InstrumentNative#internMethod}. It is abstracted
     * so unit tests can verify bytecode generation and JVM class verification without loading the
     * native agent. Compact classes also intern method IDs at transform time because whether a
     * compact method acts as a region entry is only known dynamically at call time.
     */
    public interface MethodIds {
        int idOf(String dottedClassName, String methodName, String descriptor);
    }

    private final InstrumentFilter filter;
    private final boolean aggregateEnabled;
    private final int maxClasses;
    private final MethodIds methodIds;

    private final AtomicInteger instrumentedClasses = new AtomicInteger();
    private final AtomicInteger instrumentedMethods = new AtomicInteger();
    private final AtomicInteger compactClasses = new AtomicInteger();
    private final AtomicInteger skippedByCap = new AtomicInteger();
    private final AtomicInteger capReports = new AtomicInteger();
    private final AtomicLong transformFailures = new AtomicLong();

    public InstrumentTransformer(InstrumentFilter filter) {
        this(filter, DEFAULT_MAX_CLASSES);
    }

    public InstrumentTransformer(InstrumentFilter filter, int maxClasses) {
        this(filter, maxClasses, InstrumentNative::internMethod);
    }

    public InstrumentTransformer(InstrumentFilter filter, int maxClasses, MethodIds methodIds) {
        this(filter, maxClasses, methodIds, true);
    }

    public InstrumentTransformer(InstrumentFilter filter, int maxClasses, MethodIds methodIds, boolean aggregateEnabled) {
        this.aggregateEnabled = aggregateEnabled;
        this.filter = filter;
        this.maxClasses = maxClasses;
        this.methodIds = methodIds;
    }

    public int instrumentedClasses() {
        return instrumentedClasses.get();
    }

    public int instrumentedMethods() {
        return instrumentedMethods.get();
    }

    /** Returns how many instrumented classes were instrumented in compact (folded) mode. */
    public int compactClasses() {
        return compactClasses.get();
    }

    public int skippedByCap() {
        return skippedByCap.get();
    }

    public long transformFailures() {
        return transformFailures.get();
    }

    @Override
    public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        if (className == null) {
            return null;
        }
        // Never instrument classes whose class loader cannot resolve agent runtime classes.
        // Unlike targeted bootstrap probes, package-wide instrumentation has no bootstrap bypass.
        if (ProbeGuard.isForbidden(loader, className)) {
            return null;
        }
        String dotted = className.replace('/', '.');
        InstrumentFilter.Action action = aggregateEnabled ? filter.actionFor(dotted) : InstrumentFilter.Action.SKIP;
        if (action == InstrumentFilter.Action.SKIP && !CpuRecordingRuntime.shouldInstrumentClass(dotted)) {
            return null;
        }
        boolean compact = action == InstrumentFilter.Action.COMPACT;

        // Non-atomic check-then-act is intentional: exceeding the safety cap by one or two classes
        // under concurrent class loading is harmless and avoids atomic contention on every load.
        if (instrumentedClasses.get() >= maxClasses) {
            skippedByCap.incrementAndGet();
            if (capReports.getAndIncrement() == 0) {
                AgentLog.warn("Instrumented class cap reached (" + maxClasses
                        + "); stopping instrumentation starting at " + dotted
                        + ". Narrow the filter with instrfilter= (e.g. profiled:<your.package>), "
                        + "or increase maxinstrclasses= if needed");
            }
            return null;
        }

        try {
            ClassReader reader = new ClassReader(classfileBuffer);
            ClassWriter writer = new SafeClassWriter(reader, loader, ClassWriter.COMPUTE_FRAMES);
            ClassVisitor visitor = new InstrumentClassVisitor(writer, className, compact, action != InstrumentFilter.Action.SKIP);
            reader.accept(visitor, ClassReader.EXPAND_FRAMES);
            InstrumentClassVisitor icv = (InstrumentClassVisitor) visitor;
            if (icv.planted == 0) {
                return null;   // No methods instrumented; avoid rewriting the class bytes.
            }
            instrumentedClasses.incrementAndGet();
            instrumentedMethods.addAndGet(icv.planted);
            if (compact) {
                compactClasses.incrementAndGet();
            }
            AgentLog.debug("Instrumented " + dotted + ", " + icv.planted + " methods"
                    + (compact ? " (compact)" : ""));
            byte[] result = writer.toByteArray();
            CpuRecordingRuntime.outcome(dotted, "OK:" + icv.planted);
            return result;
        } catch (Throwable t) {
            // Never allow a bytecode transformation failure to break application class loading.
            CpuRecordingRuntime.outcome(dotted, "TRANSFORM_FAILED");
            transformFailures.incrementAndGet();
            AgentLog.debug("Failed to instrument " + dotted + ", skipping: " + t);
            return null;
        }
    }

    private final class InstrumentClassVisitor extends ClassVisitor {
        private final String className;
        private final boolean compact;
        private final boolean aggregate;
        int planted;

        InstrumentClassVisitor(ClassVisitor delegate, String className, boolean compact, boolean aggregate) {
            super(ASM_API, delegate);
            this.className = className;
            this.aggregate = aggregate;
            this.compact = compact;
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor,
                                         String signature, String[] exceptions) {
            MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature,
                    exceptions);
            if (delegate == null) {
                return null;
            }
            // Abstract and native methods have no bytecode body to instrument.
            if ((access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
                return delegate;
            }
            // Skip static initializers (<clinit>): they run once during class loading when
            // InstrumentRuntime itself may not be initialized yet.
            if ("<clinit>".equals(name)) {
                return delegate;
            }
            if (!aggregate && !CpuRecordingRuntime.shouldInstrument(className.replace('/', '.'), name, descriptor)) return delegate;
            int methodId = methodIds.idOf(className.replace('/', '.'), name, descriptor);
            if (methodId < 0) {
                return delegate;   // Native method table could not intern this method.
            }
            CallTracerRuntime.registerMethod(methodId, className.replace('/', '.'), name, descriptor);
            CpuRecordingRuntime.registerMethod(methodId, className.replace('/', '.'), name, descriptor);
            planted++;
            return new InstrumentMethodAdapter(delegate, access, name, descriptor, methodId,
                    compact, aggregate);
        }
    }

    private static final class InstrumentMethodAdapter extends AdviceAdapter {
        private final int methodId;
        private final boolean compact;
        private final boolean aggregate;
        private final Label tryStart = new Label();
        private final Label tryEnd = new Label();
        private final Label handler = new Label();
        private int tokenSlot = -1;
        private int tracerSlot = -1, complexitySlot = -1;
        private boolean armed;

        InstrumentMethodAdapter(MethodVisitor delegate, int access, String name,
                                String descriptor, int methodId, boolean compact, boolean aggregate) {
            super(ASM_API, delegate, access, name, descriptor);
            this.methodId = methodId;
            this.aggregate = aggregate;
            this.compact = compact;
        }

        @Override
        protected void onMethodEnter() {
            tokenSlot = newLocal(OBJECT_TYPE);
            tracerSlot = newLocal(OBJECT_TYPE);
            complexitySlot = newLocal(OBJECT_TYPE);
            visitInsn(ACONST_NULL); storeLocal(tokenSlot, OBJECT_TYPE);
            visitInsn(ACONST_NULL); storeLocal(tracerSlot, OBJECT_TYPE);
            visitInsn(ACONST_NULL); storeLocal(complexitySlot, OBJECT_TYPE);
            Label hookStart = new Label(), hookEnd = new Label(), hookFailure = new Label(), hookDone = new Label();
            mark(hookStart);
            if (aggregate) {
            push(methodId);
            // Compact vs. profiled class tier is resolved at transform time so no tier lookup is
            // needed on the runtime hot path.
            invokeStatic(Type.getObjectType(InstrumentRuntime.INTERNAL_NAME),
                    org.objectweb.asm.commons.Method.getMethod(
                            compact ? "Object onEnterCompact (int)" : "Object onEnter (int)"));
            } else visitInsn(ACONST_NULL);
            storeLocal(tokenSlot, OBJECT_TYPE);
            if (aggregate) {
            push(methodId);
            invokeStatic(Type.getType(CallTracerRuntime.class), org.objectweb.asm.commons.Method.getMethod("Object onEnter (int)"));
            } else visitInsn(ACONST_NULL);
            storeLocal(tracerSlot, OBJECT_TYPE);
            push(methodId);
            invokeStatic(Type.getType(CpuRecordingRuntime.class), org.objectweb.asm.commons.Method.getMethod("boolean wantsArguments (int)"));
            Label noArguments = new Label(), entered = new Label();
            ifZCmp(EQ, noArguments);
            push(methodId);
            loadArgArray();
            invokeStatic(Type.getType(CpuRecordingRuntime.class), org.objectweb.asm.commons.Method.getMethod("Object onEnter (int, Object[])"));
            storeLocal(complexitySlot, OBJECT_TYPE);
            goTo(entered);
            mark(noArguments);
            visitInsn(ACONST_NULL);
            storeLocal(complexitySlot, OBJECT_TYPE);
            mark(entered);
            mark(hookEnd);
            goTo(hookDone);
            mark(hookFailure);
            pop(); // Swallow hook failures (such as argument boxing errors) before entering user code.
            mark(hookDone);
            super.visitTryCatchBlock(hookStart, hookEnd, hookFailure, "java/lang/Throwable");
            mark(tryStart);
            armed = true;
        }

        @Override
        protected void onMethodExit(int opcode) {
            // Defer ATHROW to the catch-all handler below; emitting exit hooks at both ATHROW and
            // the fallback handler would double-count explicit throws.
            if (opcode == ATHROW || !armed) {
                return;
            }
            emitExit(false);
        }

        private void emitExit(boolean threw) {
            loadLocal(tokenSlot, OBJECT_TYPE);
            invokeStatic(Type.getObjectType(InstrumentRuntime.INTERNAL_NAME),
                    org.objectweb.asm.commons.Method.getMethod("void onExit (Object)"));
            loadLocal(tracerSlot, OBJECT_TYPE);
            push(threw);
            invokeStatic(Type.getType(CallTracerRuntime.class), org.objectweb.asm.commons.Method.getMethod("void onExit (Object, boolean)"));
            loadLocal(complexitySlot, OBJECT_TYPE);
            push(threw);
            invokeStatic(Type.getType(CpuRecordingRuntime.class), org.objectweb.asm.commons.Method.getMethod("void onExit (Object, boolean)"));
        }

        @Override
        public void visitMaxs(int maxStack, int maxLocals) {
            if (!armed) {
                super.visitMaxs(maxStack, maxLocals);
                return;
            }
            mark(tryEnd);
            mark(handler);
            // Record exit with the exception still on the operand stack, then rethrow unchanged.
            emitExit(true);
            visitInsn(ATHROW);
            // Register the catch-all handler LAST so the method's own catch blocks always match
            // ahead of it in the exception table.
            super.visitTryCatchBlock(tryStart, tryEnd, handler, null);
            super.visitMaxs(Math.max(maxStack, 2), maxLocals);
        }
    }
}
