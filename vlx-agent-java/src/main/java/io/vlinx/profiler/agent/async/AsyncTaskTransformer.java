package io.vlinx.profiler.agent.async;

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

/**
 * Instruments application {@code Runnable} and {@code Callable} classes directly:
 * captures context at constructor exit and restores it around {@code run()} / {@code call()}.
 *
 * <p>Implements {@link AsyncMode#TASK}, and also provides a specialized {@code TimerTask}
 * mode via {@link #forTimerTasks()} for {@link AsyncMode#CALLSITE}.
 *
 * <h2>Known Limitations of {@code TASK} Mode</h2>
 *
 * <ul>
 *   <li>Misses lambdas ({@code executor.submit(() -> doWork())}), which are generated at
 *       runtime via {@code LambdaMetafactory} as hidden classes invisible to
 *       {@link ClassFileTransformer}.</li>
 *   <li>Captures context at <b>construction time</b> rather than <b>submission time</b>,
 *       which can misattribute pre-allocated or queued task objects.</li>
 * </ul>
 *
 * <h2>{@code TimerTask} Support for {@code CALLSITE} Mode</h2>
 *
 * <p>{@link #forTimerTasks()} matches only subclasses of {@code java.util.TimerTask} and
 * instruments only {@code run()} (never constructors). Submission-time context is recorded
 * by {@code Timer.schedule(task, ...)} via {@code AsyncContext.remember(task)}, avoiding
 * wrapper subclasses that would break {@code TimerTask.cancel()} on the caller's reference.
 */
public final class AsyncTaskTransformer implements ClassFileTransformer {

    private static final int ASM_API = Opcodes.ASM9;
    private static final String RUNNABLE = "java/lang/Runnable";
    private static final String CALLABLE = "java/util/concurrent/Callable";
    private static final String TIMER_TASK = "java/util/TimerTask";

    /** When true, only instrument {@code run()} on direct {@code TimerTask} subclasses. */
    private final boolean timerTasksOnly;

    private final AtomicInteger classes = new AtomicInteger();
    private final AtomicInteger methods = new AtomicInteger();

    public AsyncTaskTransformer() {
        this(false);
    }

    private AsyncTaskTransformer(boolean timerTasksOnly) {
        this.timerTasksOnly = timerTasksOnly;
    }

    /**
     * Creates a transformer restricted to {@code TimerTask} subclasses for {@code callsite} mode.
     */
    public static AsyncTaskTransformer forTimerTasks() {
        return new AsyncTaskTransformer(true);
    }

    public int transformedClasses() {
        return classes.get();
    }

    public int instrumentedMethods() {
        return methods.get();
    }

    @Override
    public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        if (className == null || classfileBuffer == null) {
            return null;
        }
        try {
            if (className.startsWith("io/vlinx/profiler/")
                    || ProbeGuard.isForbidden(loader, className)) {
                return null;
            }
            ClassReader reader = new ClassReader(classfileBuffer);
            if (!matches(reader)) {
                return null;
            }
            // Adding a catch-all try-catch introduces new basic blocks requiring COMPUTE_FRAMES.
            // Passing className avoids circular loading of the class currently being defined.
            ClassWriter writer = new SafeClassWriter(reader, loader,
                    ClassWriter.COMPUTE_FRAMES, className);
            TaskVisitor visitor = new TaskVisitor(writer, timerTasksOnly);
            reader.accept(visitor, ClassReader.EXPAND_FRAMES);
            if (visitor.touched == 0) {
                return null;
            }
            classes.incrementAndGet();
            methods.addAndGet(visitor.touched);
            return writer.toByteArray();
        } catch (Throwable t) {
            AgentLog.debug("Async context propagation: failed to transform " + className
                    + ", leaving unchanged: " + t);
            return null;
        }
    }

    /**
     * Checks whether the class is an eligible task implementation.
     *
     * <p>For {@code TimerTask} subclasses, checks {@code getSuperName()} directly because
     * {@code getInterfaces()} only returns interfaces declared on the subclass itself, whereas
     * {@code Runnable} is declared on {@code TimerTask}.
     */
    private boolean matches(ClassReader reader) {
        if (timerTasksOnly) {
            return TIMER_TASK.equals(reader.getSuperName());
        }
        for (String iface : reader.getInterfaces()) {
            if (RUNNABLE.equals(iface) || CALLABLE.equals(iface)) {
                return true;
            }
        }
        return false;
    }

    private static final class TaskVisitor extends ClassVisitor {
        private final boolean timerTasksOnly;
        int touched;

        TaskVisitor(ClassVisitor next, boolean timerTasksOnly) {
            super(ASM_API, next);
            this.timerTasksOnly = timerTasksOnly;
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor,
                                         String signature, String[] exceptions) {
            MethodVisitor next = super.visitMethod(access, name, descriptor, signature,
                    exceptions);
            if (next == null || (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
                return next;
            }
            // Skip constructors for TimerTask mode since submission-time context is recorded
            // at the Timer.schedule call site.
            boolean isConstructor = !timerTasksOnly && "<init>".equals(name);
            boolean isBody = ("run".equals(name) && "()V".equals(descriptor))
                    || (!timerTasksOnly && "call".equals(name)
                            && "()Ljava/lang/Object;".equals(descriptor));
            if ((access & Opcodes.ACC_STATIC) != 0 || (!isConstructor && !isBody)) {
                return next;
            }
            touched++;
            return new TaskMethodVisitor(next, access, name, descriptor, isConstructor);
        }
    }

    /**
     * Records context on constructor exit and wraps {@code run()} / {@code call()} with
     * {@code resume} and {@code finish}.
     *
     * <p>Uses {@link AdviceAdapter} so constructor hooks run strictly after {@code super()}
     * initialization, satisfying JVM bytecode verifier rules.
     */
    private static final class TaskMethodVisitor extends AdviceAdapter {
        private final boolean isConstructor;
        private int tokenSlot = -1;
        private Label start;
        private Label end;

        TaskMethodVisitor(MethodVisitor next, int access, String name, String descriptor,
                          boolean isConstructor) {
            super(ASM_API, next, access, name, descriptor);
            this.isConstructor = isConstructor;
        }

        @Override
        protected void onMethodEnter() {
            if (isConstructor) {
                return;
            }
            tokenSlot = newLocal(Type.LONG_TYPE);
            start = new Label();
            end = new Label();
            // Declare the catch-all try-catch block before visiting start/end labels per ASM contract.
            visitTryCatchBlock(start, end, end, null);
            loadThis();
            visitMethodInsn(Opcodes.INVOKESTATIC, AsyncContext.INTERNAL_NAME, "resume",
                    AsyncContext.RESUME_DESC, false);
            mv.visitVarInsn(Opcodes.LSTORE, tokenSlot);
            visitLabel(start);
        }

        @Override
        protected void onMethodExit(int opcode) {
            if (isConstructor) {
                // Only record context when constructor completes normally.
                if (opcode != ATHROW) {
                    loadThis();
                    visitMethodInsn(Opcodes.INVOKESTATIC, AsyncContext.INTERNAL_NAME,
                            "remember", AsyncContext.REMEMBER_DESC, false);
                }
                return;
            }
            // Do NOT emit finish() on ATHROW here; the catch-all handler at visitMaxs
            // handles exceptional exits. Emitting finish() at both ATHROW and the catch-all
            // handler would pop the TraceContext span stack multiple times per throw
            // (up to three times when javac generates try-finally rethrows), corrupting the
            // caller's active span stack.
            if (opcode == ATHROW) {
                return;
            }
            mv.visitVarInsn(Opcodes.LLOAD, tokenSlot);
            visitMethodInsn(Opcodes.INVOKESTATIC, AsyncContext.INTERNAL_NAME, "finish",
                    AsyncContext.FINISH_DESC, false);
        }

        @Override
        public void visitMaxs(int maxStack, int maxLocals) {
            if (!isConstructor && start != null) {
                // Emit catch-all cleanup directly to mv (bypassing AdviceAdapter so the
                // rethrown ATHROW does not re-trigger onMethodExit).
                mv.visitLabel(end);
                mv.visitVarInsn(Opcodes.LLOAD, tokenSlot);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, AsyncContext.INTERNAL_NAME, "finish",
                        AsyncContext.FINISH_DESC, false);
                mv.visitInsn(Opcodes.ATHROW);
            }
            super.visitMaxs(maxStack, maxLocals);
        }
    }
}
