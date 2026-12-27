package io.vlinx.profiler.agent.probe;

import java.lang.instrument.Instrumentation;
import io.vlinx.profiler.agent.transform.ClassLoadingTransformer;

/** Dedicated installation entry point for {@code VlxAgent}; initializes all runtime dependencies before retransforming loaded {@link ClassLoader} classes. */
public final class ClassLoadingSupport {
    private static volatile ClassLoadingTransformer transformer;
    private static volatile String unavailable = "not installed";
    private ClassLoadingSupport() { }
    public static String unavailableReason() { return unavailable; }
    public static long transformed() { return transformer==null?0:transformer.transformed(); }
    public static long failures() { return transformer==null?0:transformer.failures(); }
    public static synchronized boolean install(Instrumentation instrumentation) {
        if(transformer!=null) return true;
        if(!instrumentation.isRetransformClassesSupported()) { unavailable="retransformation unavailable"; return false; }
        if(!BootstrapLayer.install(instrumentation)) { unavailable=BootstrapLayer.failure(); return false; }
        ClassLoadingTransformer candidate = null;
        try {
            ClassLoadingRuntime.warmup();
            candidate=new ClassLoadingTransformer();
            Class<?> boot=Class.forName("io.vlinx.profiler.boot.BootProbeRuntime",true,null);
            boot.getMethod("setClassLoadingRecording",boolean.class).invoke(null,false);
            Class<?>[] loaded=instrumentation.getAllLoadedClasses();
            for(Class<?> c:loaded) candidate.registerLoaded(c);
            instrumentation.addTransformer(candidate,true);
            boolean base=false,builtin=false;
            for(Class<?> c:loaded) {
                if(!ClassLoader.class.isAssignableFrom(c) || !instrumentation.isModifiableClass(c)) continue;
                if(c.getClassLoader()==null && c!=ClassLoader.class
                        && !c.getName().equals("jdk.internal.loader.BuiltinClassLoader")) continue;
                instrumentation.retransformClasses(c);
                if(c==ClassLoader.class) base=true;
                if(c.getName().equals("jdk.internal.loader.BuiltinClassLoader")) builtin=true;
            }
            if(!base || !builtin || candidate.failures()!=0) {
                instrumentation.removeTransformer(candidate);
                unavailable="required loader entry not transformed"; return false;
            }
            transformer=candidate; unavailable=null;
            return true;
        } catch(Throwable error) {
            if(candidate!=null) try {instrumentation.removeTransformer(candidate);} catch(Throwable ignored) { }
            unavailable=error.getClass().getName(); return false;
        }
    }
    public static synchronized void configure(boolean recording,int capacity,String prefix) {
        if(transformer==null) throw new IllegalStateException("class loading probe unavailable: "+unavailable);
        ClassLoadingRuntime.configure(recording,capacity,prefix);
        try {
            Class.forName("io.vlinx.profiler.boot.BootProbeRuntime",false,null)
                    .getMethod("setClassLoadingRecording",boolean.class).invoke(null,recording);
        } catch(ReflectiveOperationException e) {
            ClassLoadingRuntime.configure(false,capacity,prefix);
            throw new IllegalStateException("cannot set bootstrap recording",e);
        }
    }
}
