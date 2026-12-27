package io.vlinx.profiler.agent.transform;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import io.vlinx.profiler.agent.probe.ClassLoadingHierarchy;
import java.util.concurrent.atomic.AtomicLong;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.AdviceAdapter;
import org.objectweb.asm.commons.Method;

/** Dedicated class-loading instrumentation pipeline; keeps general BootstrapWhitelist and custom probe boundaries intact. */
public final class ClassLoadingTransformer implements ClassFileTransformer {
    private static final String BOOT = "io/vlinx/profiler/boot/BootProbeRuntime";
    private static final String DESC = "(Ljava/lang/String;Z)Ljava/lang/Class;";
    private static final String PUBLIC_DESC = "(Ljava/lang/String;)Ljava/lang/Class;";
    private final ClassLoadingHierarchy loaderClasses = new ClassLoadingHierarchy();
    private final AtomicLong transformed = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();

    public ClassLoadingTransformer() {
        loaderClasses.remember(null,"java/lang/ClassLoader");
        loaderClasses.remember(null,"java/net/URLClassLoader");
        loaderClasses.remember(null,"jdk/internal/loader/BuiltinClassLoader");
    }
    public void registerLoaded(Class<?> type) {
        if(ClassLoader.class.isAssignableFrom(type)) remember(type.getClassLoader(),type.getName().replace('.','/'));
    }
    private boolean remember(ClassLoader loader,String name) {
        if(loaderClasses.remember(loader,name))return true;
        failures.incrementAndGet();return false;
    }
    public long transformed() { return transformed.get(); }
    public long failures() { return failures.get(); }

    @Override public byte[] transform(ClassLoader loader, String name, Class<?> redef,
            ProtectionDomain domain, byte[] bytes) {
        if(name==null || name.startsWith("io/vlinx/profiler/")) return null;
        // Allow only the two exact bootstrap loader classes without widening the jdk/internal/ boundary by inheritance.
        if(loader==null && !name.equals("java/lang/ClassLoader")
                && !name.equals("jdk/internal/loader/BuiltinClassLoader")) return null;
        try {
            ClassReader reader=new ClassReader(bytes);
            if(redef!=null && !ClassLoader.class.isAssignableFrom(redef))return null;
            boolean root=loader==null && (name.equals("java/lang/ClassLoader")||name.equals("jdk/internal/loader/BuiltinClassLoader"));
            if(!root && redef==null && !loaderClasses.parentKnown(loader,reader.getSuperName()))return null;
            if(!remember(loader,name)) return null;
            ClassWriter writer=new SafeClassWriter(reader,loader,ClassWriter.COMPUTE_FRAMES);
            final boolean[] changed={false};
            reader.accept(new ClassVisitor(Opcodes.ASM9,writer) {
                @Override public MethodVisitor visitMethod(int access,String method,String descriptor,
                        String signature,String[] exceptions) {
                    MethodVisitor target=super.visitMethod(access,method,descriptor,signature,exceptions);
                    boolean load=method.equals("loadClass") && (DESC.equals(descriptor)||PUBLIC_DESC.equals(descriptor));
                    boolean builtin=name.equals("jdk/internal/loader/BuiltinClassLoader") && method.equals("loadClassOrNull") && DESC.equals(descriptor);
                    if((access&(Opcodes.ACC_ABSTRACT|Opcodes.ACC_NATIVE|Opcodes.ACC_STATIC))!=0 || !(load||builtin)) return target;
                    changed[0]=true;
                    return new AdviceAdapter(Opcodes.ASM9,target,access,method,descriptor) {
                        int token;
                        final Label start=new Label(),end=new Label(),handler=new Label();
                        @Override protected void onMethodEnter() {
                            token=newLocal(Type.LONG_TYPE); push(0L); storeLocal(token);
                            invokeStatic(Type.getObjectType(BOOT),new Method("isClassLoadingRecording","()Z"));
                            Label inactive=new Label(); ifZCmp(EQ,inactive);
                            loadThis(); loadArg(0);
                            loadThis(); loadArg(0);
                            visitMethodInsn(INVOKEVIRTUAL,"java/lang/ClassLoader","findLoadedClass",
                                    "(Ljava/lang/String;)Ljava/lang/Class;",false);
                            Label missing=new Label(),cached=new Label();
                            ifNull(missing); push(true); goTo(cached); mark(missing); push(false); mark(cached);
                            invokeStatic(Type.getObjectType(BOOT),new Method("onClassLoadEnter",
                                    "(Ljava/lang/Object;Ljava/lang/String;Z)J")); storeLocal(token);
                            mark(inactive); mark(start);
                        }
                        @Override protected void onMethodExit(int opcode) {
                            if(opcode==ATHROW) return; // Recorded once by the outer Throwable handler
                            int result=newLocal(Type.getType(Class.class)); storeLocal(result);
                            loadLocal(token); loadLocal(result); visitInsn(ACONST_NULL);
                            invokeStatic(Type.getObjectType(BOOT),new Method("onClassLoadExit",
                                    "(JLjava/lang/Class;Ljava/lang/Throwable;)V"));
                            loadLocal(result);
                        }
                        @Override public void visitMaxs(int stack,int locals) {
                            mark(end); visitTryCatchBlock(start,end,handler,"java/lang/Throwable"); mark(handler);
                            int error=newLocal(Type.getType(Throwable.class)); storeLocal(error);
                            loadLocal(token); visitInsn(ACONST_NULL); loadLocal(error);
                            invokeStatic(Type.getObjectType(BOOT),new Method("onClassLoadExit",
                                    "(JLjava/lang/Class;Ljava/lang/Throwable;)V"));
                            loadLocal(error); throwException(); super.visitMaxs(stack,locals);
                        }
                    };
                }
            },ClassReader.EXPAND_FRAMES);
            if(!changed[0]) return null;
            transformed.incrementAndGet(); return writer.toByteArray();
        } catch(Throwable ignored) { failures.incrementAndGet(); return null; }
    }
}
