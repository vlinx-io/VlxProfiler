package io.vlinx.profiler.agent.probe;

import java.lang.reflect.Method;

/** Captures method metadata from public {@code newCall(MethodDescriptor, CallOptions)} without reading version-specific internal fields. */
public final class GrpcCallMetadata {
    private static final BoundedWeakIdentityMap<Description> CALLS = new BoundedWeakIdentityMap<>(20_000);
    private static final ClassValue<Method> NAMES = new ClassValue<Method>() {
        @Override protected Method computeValue(Class<?> type) {
            return PayloadAccessors.find(type,"getFullMethodName",true);
        }
    };
    private static final ClassValue<Method> TYPES = new ClassValue<Method>() {
        @Override protected Method computeValue(Class<?> type) {
            return PayloadAccessors.find(type,"getType",false);
        }
    };
    static final class Description {
        final String name;
        final int eventType;
        Description(String name,int type) { this.name=name; eventType=type; }
    }
    private GrpcCallMetadata() { }
    public static void bind(Object call,Object descriptor) {
        if(call==null || descriptor==null || !GrpcRuntime.isRecording()) return;
        try {
            Method getter=NAMES.get(descriptor.getClass());
            if(getter==PayloadAccessors.NONE) return;
            Object value=getter.invoke(descriptor);
            if(!(value instanceof String) || ((String)value).isEmpty() || ((String)value).length()>4096) return;
            int type=GrpcClientProbe.EVENT_UNARY;
            Method kind=TYPES.get(descriptor.getClass());
            Object shape=kind==PayloadAccessors.NONE?null:kind.invoke(descriptor);
            String shapeName=shape instanceof Enum<?>?((Enum<?>)shape).name():"";
            if(shapeName.equals("SERVER_STREAMING")) type=GrpcClientProbe.EVENT_SERVER_STREAM;
            if(shapeName.equals("CLIENT_STREAMING")) type=GrpcClientProbe.EVENT_CLIENT_STREAM;
            if(shapeName.equals("BIDI_STREAMING")) type=GrpcClientProbe.EVENT_BIDI_STREAM;
            CALLS.put(call,new Description((String)value,type));
        } catch(Throwable ignored) { }
    }
    static Description get(Object call) { return CALLS.get(call); }
    static String name(Object call) { Description d=get(call); return d==null?null:d.name; }
    public static int size() { return CALLS.size(); }
    public static long overflow() { return CALLS.rejected(); }
    static void reset() { CALLS.clear(); }
}
