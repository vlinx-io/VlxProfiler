package io.vlinx.profiler.agent.instrument;

/** Dispatches method arguments to the Complexity Analysis runtime; skips argument array allocation when disabled or unselected. */
public final class CpuRecordingRuntime {
    public interface Listener {
        default boolean shouldInstrumentClass(String className) { return false; }
        default boolean shouldInstrument(String className, String methodName, String descriptor) { return false; }
        boolean wantsArguments(int methodId);
        Object onEnter(int methodId, Object[] arguments);
        void onExit(Object token, boolean threw);
        default void registerMethod(int id, String className, String methodName, String descriptor) { }
    }
    private static volatile Listener listener;
    private static volatile java.lang.instrument.Instrumentation instrumentation;
    private static final java.util.Map<String,String> outcomes = new java.util.concurrent.ConcurrentHashMap<>();
    public static void attach(java.lang.instrument.Instrumentation value) { instrumentation = value; }
    public static boolean shouldInstrumentClass(String cls) {
        try { Listener l = listener; return l != null && l.shouldInstrumentClass(cls); } catch (Throwable ignored) { return false; }
    }
    public static boolean shouldInstrument(String cls, String name, String descriptor) {
        try { Listener l = listener; return l != null && l.shouldInstrument(cls, name, descriptor); } catch (Throwable ignored) { return false; }
    }
    static void outcome(String cls, String result) { if (outcomes.size() < 20000 || outcomes.containsKey(cls)) outcomes.put(cls, result); }
    /** NOT_LOADED classes will be instrumented when loaded later; other failure codes must be reported or rolled back by callers. */
    public static java.util.Map<String,String> retransform(java.util.Collection<String> classes) {
        java.util.Map<String,String> results = new java.util.LinkedHashMap<>();
        java.lang.instrument.Instrumentation inst = instrumentation;
        for (String cls : classes) results.put(cls, "NOT_LOADED");
        if (inst == null || !inst.isRetransformClassesSupported()) {
            for (String cls : classes) results.put(cls, "RETRANSFORM_UNAVAILABLE"); return results;
        }
        for (Class<?> loaded : inst.getAllLoadedClasses()) {
            String cls = loaded.getName(); if (!results.containsKey(cls)) continue;
            if (!inst.isModifiableClass(loaded)) { results.put(cls, "UNMODIFIABLE"); continue; }
            try {
                outcomes.remove(cls); inst.retransformClasses(loaded);
                String result = outcomes.get(cls); results.put(cls, result == null ? "NOT_INSTRUMENTED" : result);
            } catch (Throwable ignored) { results.put(cls, "RETRANSFORM_FAILED"); }
        }
        return results;
    }
    private CpuRecordingRuntime() { }
    public static void install(Listener value) { listener = value; }
    public static boolean wantsArguments(int id) {
        try { Listener l = listener; return l != null && l.wantsArguments(id); }
        catch (Throwable ignored) { return false; }
    }
    public static Object onEnter(int id, Object[] args) {
        try { Listener l = listener; if (l == null) return null; Token token = new Token(l); token.value = l.onEnter(id, args); return token.value == null ? null : token; }
        catch (Throwable ignored) { return null; }
    }
    public static void onExit(Object token, boolean threw) {
        try { if (token instanceof Token) { Token t = (Token) token; t.listener.onExit(t.value, threw); } }
        catch (Throwable ignored) { }
    }
    public static void registerMethod(int id, String cls, String name, String descriptor) {
        try { Listener l = listener; if (l != null) l.registerMethod(id, cls, name, descriptor); }
        catch (Throwable ignored) { }
    }
    private static final class Token {
        final Listener listener; Object value;
        Token(Listener listener) { this.listener = listener; }
    }
}
