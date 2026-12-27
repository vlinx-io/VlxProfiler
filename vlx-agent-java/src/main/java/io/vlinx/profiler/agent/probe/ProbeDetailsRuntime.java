package io.vlinx.profiler.agent.probe;

import io.vlinx.profiler.agent.instrument.CpuRecordingNative;
import io.vlinx.profiler.protocol.ProbeDetailsData;
import java.lang.instrument.Instrumentation;
import java.util.LinkedHashMap;
import java.util.Map;

/** Single agent-side configuration and snapshot entry point for Probe Details lane 3, independent of CPU instrumentation mode. */
public final class ProbeDetailsRuntime {
    private static volatile Instrumentation instrumentation;
    private static volatile boolean bridgeAvailable;
    private static volatile boolean classRequested;
    private ProbeDetailsRuntime() { }

    /** Production startup entry owned by VlxAgent. Registers the channel by default without rewriting ClassLoader. */
    public static synchronized boolean initialize(Instrumentation value) {
        instrumentation=value;
        bridgeAvailable=CpuRecordingNative.isAvailable()
                && CpuRecordingNative.register(CpuRecordingNative.PROBE_DETAILS,ProbeDetailsRuntime.class);
        return bridgeAvailable;
    }
    public static boolean isAvailable() { return bridgeAvailable; }
    public static byte[] snapshot() {
        ProbeDetailsData data=new ProbeDetailsData();
        ClassLoadingRuntime.appendTo(data); GrpcRuntime.appendTo(data);
        data.classAvailable=ClassLoadingSupport.unavailableReason()==null;
        data.classUnavailableReason=data.classAvailable?"":ClassLoadingSupport.unavailableReason();
        data.transformed=ClassLoadingSupport.transformed(); data.transformFailures=ClassLoadingSupport.failures();
        return data.encode();
    }
    public static void validate(byte[] body) { ProbeDetailsData.validate(body); }

    public static synchronized void configureClassLoading(boolean on,int capacity,String prefix) {
        if(!bridgeAvailable) throw new IllegalStateException("probe details native bridge unavailable");
        if(!on && ClassLoadingSupport.unavailableReason()!=null) {
            ClassLoadingRuntime.configure(false,capacity,prefix);classRequested=false;return;
        }
        if(instrumentation==null || !ClassLoadingSupport.install(instrumentation))
            throw new IllegalStateException("class loading probe unavailable: "+ClassLoadingSupport.unavailableReason());
        ClassLoadingSupport.configure(on,capacity,prefix); classRequested=on;
    }
    /** Synchronizes with the global probe recording toggle; an explicitly disabled class-loading probe is not turned on by global start. */
    public static synchronized void setGlobalRecording(boolean on) {
        ProbeRuntime.setRecording(on); BootstrapLayer.setRecording(on);
        if(ClassLoadingSupport.unavailableReason()==null)
            ClassLoadingSupport.configure(on&&classRequested,ClassLoadingRuntime.capacity(),ClassLoadingRuntime.classPrefix());
    }
    /** Actions 0/1/2/3 correspond to start, stop, clear, and configure. IDs and command routing are owned by the shared bridge. */
    public static synchronized String control(int action,String argument) {
        try {
            if(!bridgeAvailable) throw new IllegalStateException("probe details native bridge unavailable");
            Map<String,String> args=parse(argument);
            String kind=args.remove("kind"); args.remove("action");
            if(!"class-loading".equals(kind) && !"grpc".equals(kind)) throw new IllegalArgumentException("kind must be class-loading or grpc");
            if(action<0||action>3) throw new IllegalArgumentException("unknown action");
            if(kind.equals("grpc")) {
                if(!args.isEmpty() || action==3) throw new IllegalArgumentException("gRPC supports start, stop and clear");
                if(action==0) {
                    if(!GrpcRuntime.isConfigured()) throw new IllegalStateException("gRPC probes were not enabled at agent startup");
                    if(!ProbeRuntime.isRecording()) throw new IllegalStateException("start global probe recording before gRPC details");
                    GrpcRuntime.setRecording(true);
                }
                if(action==1) GrpcRuntime.setRecording(false);
                if(action==2) GrpcRuntime.clear();
            } else {
                int capacity=ClassLoadingRuntime.capacity(); String prefix=ClassLoadingRuntime.classPrefix();
                String max=args.remove("maxEvents"), filter=args.remove("classPrefix");
                if(!args.isEmpty()) throw new IllegalArgumentException("unknown class loading config field");
                if(max!=null) capacity=Integer.parseInt(max);
                if(filter!=null) prefix=filter;
                if((action==1||action==2) && (max!=null||filter!=null)) throw new IllegalArgumentException("stop and clear do not accept config");
                if(action==2) ClassLoadingRuntime.clear();
                else configureClassLoading(action==0 || action==3&&ClassLoadingRuntime.isRecording(),capacity,prefix);
            }
            return "OK";
        } catch(RuntimeException error) {
            return "ERROR:"+error.getMessage();
        }
    }
    private static Map<String,String> parse(String text) {
        if(text==null || text.length()>2048 || text.indexOf('\r')>=0) throw new IllegalArgumentException("invalid config text");
        Map<String,String> values=new LinkedHashMap<>();
        for(String line:text.split("\n",-1)) {
            if(line.isEmpty()) continue; int eq=line.indexOf('=');
            if(eq<1 || values.put(line.substring(0,eq),line.substring(eq+1))!=null) throw new IllegalArgumentException("invalid or duplicate config field");
        }
        return values;
    }
}
