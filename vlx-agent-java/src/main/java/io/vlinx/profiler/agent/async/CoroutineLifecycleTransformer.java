package io.vlinx.profiler.agent.async;

import io.vlinx.profiler.agent.probe.ProbeGuard;
import io.vlinx.profiler.agent.transform.SafeClassWriter;
import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.AdviceAdapter;
import org.objectweb.asm.tree.MethodNode;

/** Instruments Kotlin continuation construction, state-machine resumption, and suspension probes without binding to scheduler threads. */
public final class CoroutineLifecycleTransformer implements ClassFileTransformer {
    private static final String BASE = "kotlin/coroutines/jvm/internal/BaseContinuationImpl";
    private static final String DEBUG = "kotlin/coroutines/jvm/internal/DebugProbesKt";
    private static final String HOOK = CoroutineLifecycle.INTERNAL_NAME;

    @Override
    public byte[] transform(ClassLoader loader, String name, Class<?> redef,
                            ProtectionDomain domain, byte[] bytes) {
        if (name == null || bytes == null || name.startsWith("io/vlinx/profiler/")
                || ProbeGuard.isForbidden(loader, name)) { return null; }
        try {
            ClassReader reader = new ClassReader(bytes);
            boolean base = BASE.equals(name);
            boolean debug = DEBUG.equals(name);
            boolean job = "kotlinx/coroutines/JobSupport".equals(name);
            boolean machine = reader.getSuperName() != null
                    && reader.getSuperName().startsWith("kotlin/coroutines/jvm/internal/");
            if (!base && !debug && !machine && !job) { return null; }
            ClassWriter writer = new SafeClassWriter(reader, loader,
                    ClassWriter.COMPUTE_FRAMES, name);
            final boolean[] changed = {false};
            reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
                @Override public MethodVisitor visitMethod(int access, String method, String desc,
                                                           String signature, String[] exceptions) {
                    MethodVisitor next = super.visitMethod(access, method, desc, signature, exceptions);
                    if ((access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) { return next; }
                    boolean constructor = base && "<init>".equals(method);
                    boolean suspend = debug && "probeCoroutineSuspended".equals(method)
                            && "(Lkotlin/coroutines/Continuation;)V".equals(desc);
                    boolean body = machine && "invokeSuspend".equals(method)
                            && "(Ljava/lang/Object;)Ljava/lang/Object;".equals(desc);
                    boolean jobFinish = job && "completeStateFinalization".equals(method)
                            && "(Lkotlinx/coroutines/Incomplete;Ljava/lang/Object;)V".equals(desc);
                    if (!constructor && !suspend && !body && !jobFinish) { return next; }
                    changed[0] = true;
                    // Buffer the method so the catch-all handler is appended after existing handlers, preserving user catch/finally precedence.
                    MethodNode buffer = new MethodNode(Opcodes.ASM9, access, method, desc, signature, exceptions) {
                        @Override public void visitEnd() { super.visitEnd(); accept(next); }
                    };
                    return new AdviceAdapter(Opcodes.ASM9, buffer, access, method, desc) {
                        int token;
                        Label start = new Label(), end = new Label();
                        @Override protected void onMethodEnter() {
                            if (jobFinish) {
                                loadThis();
                                invokeStatic(Type.getObjectType(HOOK),
                                        new org.objectweb.asm.commons.Method("jobEnded", "(Ljava/lang/Object;)V"));
                            } else if (suspend) {
                                loadArg(0);
                                invokeStatic(Type.getObjectType(HOOK),
                                        new org.objectweb.asm.commons.Method("suspended", "(Ljava/lang/Object;)V"));
                            } else if (body) {
                                token = newLocal(Type.getType(Object.class));
                                loadThis();
                                invokeStatic(Type.getObjectType(HOOK),
                                        new org.objectweb.asm.commons.Method("begin", "(Ljava/lang/Object;)Ljava/lang/Object;"));
                                storeLocal(token);
                                visitLabel(start);
                            }
                        }
                        @Override protected void onMethodExit(int opcode) {
                            if (constructor && opcode == RETURN) {
                                loadThis(); loadArg(0);
                                invokeStatic(Type.getObjectType(HOOK),
                                        new org.objectweb.asm.commons.Method("created", "(Ljava/lang/Object;Ljava/lang/Object;)V"));
                            } else if (body && opcode == ARETURN) {
                                int result = newLocal(Type.getType(Object.class));
                                storeLocal(result);
                                loadThis(); loadLocal(token); loadLocal(result);
                                invokeStatic(Type.getObjectType(HOOK),
                                        new org.objectweb.asm.commons.Method("end", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V"));
                                loadLocal(result);
                            }
                        }
                        @Override public void visitMaxs(int stack, int locals) {
                            if (body) {
                                mv.visitTryCatchBlock(start, end, end, null);
                                mv.visitLabel(end);
                                mv.visitVarInsn(ALOAD, 0);
                                mv.visitVarInsn(ALOAD, token);
                                mv.visitMethodInsn(INVOKESTATIC, HOOK, "failed",
                                        "(Ljava/lang/Object;Ljava/lang/Object;)V", false);
                                mv.visitInsn(ATHROW);
                            }
                            super.visitMaxs(stack, locals);
                        }
                    };
                }
            }, ClassReader.EXPAND_FRAMES);
            return changed[0] ? writer.toByteArray() : null;
        } catch (Throwable ignored) { return null; }
    }
}
