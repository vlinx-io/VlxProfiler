package io.vlinx.profiler.agent.probe;

import java.lang.reflect.Method;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** Tracks full per-call gRPC lifecycle outcomes using weak identity correlation keys and bidirectional message counters without retaining message payloads. */
public final class GrpcRuntime {
    private static final BoundedWeakIdentityMap<Open> CALLS = new BoundedWeakIdentityMap<>(20_000);
    private static final BoundedWeakIdentityMap<Open> LISTENERS = new BoundedWeakIdentityMap<>(20_000);
    private static final AtomicLong IDS = new AtomicLong();
    private static final Object RESULTS_LOCK = new Object();
    private static final List<Result> RESULTS = new ArrayList<>();
    private static long dropped;
    private static long sequence;
    private static long generation=1;
    private static volatile boolean enabled=true;
    private static volatile ResultSink sink = result -> { };
    private static volatile TraceBridge traces = new GrpcDetachedTraceBridge();
    private static final ClassValue<Method> STATUS_CODES = new ClassValue<Method>() {
        @Override protected Method computeValue(Class<?> type) { return PayloadAccessors.find(type,"getCode",false); }
    };
    public interface ResultSink { void record(Result result); }
    /** Backed by the {@code TraceContext} detached span API; span objects must never retain application objects. */
    public interface TraceBridge {
        Object beginClient(int nameIdx);
        Object beginServer(String header,int nameIdx);
        String header(Object span);
        Object enter(Object span);
        void leave(Object token);
        void finish(Object span);
    }
    public static final class Result {
        public final long callId,startNanos,durationNanos,sentMessages,receivedMessages;
        public long sequence;
        public final int probeId,eventType,payloadIdx,statusCode;
        public final String methodFullName,terminalState;
        public final boolean server;
        public final long traceHi,traceLo,spanId,parentSpanId;
        Result(Open open,int code,String state) {
            callId=open.id; startNanos=open.start; durationNanos=Math.max(0,open.closedAt-open.start);
            sentMessages=open.sent; receivedMessages=open.received; probeId=open.probeId;
            eventType=open.type; payloadIdx=open.payload; statusCode=code;
            methodFullName=open.name; terminalState=state;
            server=open.server; traceHi=open.traceHi; traceLo=open.traceLo; spanId=open.spanId; parentSpanId=open.parentSpanId;
        }
    }
    private static final class Open {
        final long id=IDS.incrementAndGet(),start=System.nanoTime();
        final int probeId,type,payload,split;
        final String name;
        final TraceBridge bridge;
        final Object span;
        final boolean server;
        final WeakReference<Object> call;
        volatile WeakReference<Object> listener;
        final List<WeakReference<Object>> callAliases=new ArrayList<>(), listenerAliases=new ArrayList<>();
        final long traceHi,traceLo,spanId,parentSpanId;
        long sent,received,closedAt,firstReceived;
        int activeSends,closedCode;
        String closedState;
        boolean terminal,emitted,cancelRequested;
        Open(int probeId,int type,String name,int payload,int split,Object call,Object listener,boolean server,String header) {
            this.probeId=probeId; this.type=type; this.name=name; this.payload=payload; this.split=split;
            this.call=new WeakReference<>(call); this.listener=new WeakReference<>(listener);
            if(call!=null) callAliases.add(this.call);
            if(listener!=null) listenerAliases.add(this.listener);
            this.server=server;
            bridge=traces; Object started=null;
            long parent=io.vlinx.profiler.agent.trace.TraceContext.currentSpanId();
            long[] parsed=new long[4];
            if(server) {
                parent=io.vlinx.profiler.agent.trace.Traceparent.parse(header,parsed)?parsed[2]:0;
            }
            if(bridge!=null) try { started=server?bridge.beginServer(header,payload):bridge.beginClient(payload); } catch(Throwable ignored) { }
            span=started;
            boolean parsedSpan=false;
            try { parsedSpan=started!=null&&io.vlinx.profiler.agent.trace.Traceparent.parse(bridge.header(started),parsed); } catch(Throwable ignored) { }
            traceHi=parsedSpan?parsed[0]:0; traceLo=parsedSpan?parsed[1]:0; spanId=parsedSpan?parsed[2]:0; parentSpanId=parsedSpan?parent:0;
        }
    }
    private static final class Ticket {
        final Open open;
        final Object traceToken;
        Ticket(Open open,Object traceToken) { this.open=open; this.traceToken=traceToken; }
    }
    private GrpcRuntime() { }
    public static void setTraceBridge(TraceBridge bridge) { traces=bridge==null?new GrpcDetachedTraceBridge():bridge; }
    public static void setSink(ResultSink replacement) { sink=replacement==null?result -> { }:replacement; }
    public static List<Result> query(long after,int limit) {
        if(after<0||limit<1||limit>1000) throw new IllegalArgumentException("invalid query");
        synchronized(RESULTS_LOCK) {
            List<Result> out=new ArrayList<>();
            for(Result r:RESULTS) if(r.sequence>after && out.size()<limit) out.add(r);
            return out;
        }
    }
    public static long dropped() { synchronized(RESULTS_LOCK) { return dropped+CALLS.rejected()+LISTENERS.rejected(); } }
    public static int pending() { return LISTENERS.size(); }
    private static volatile boolean configured=true;
    public static boolean isConfigured() { return configured; }
    static void setConfigured(boolean on) { configured=on; }
    public static boolean isRecording() { return enabled && configured && ProbeRuntime.isRecording(); }
    public static void setRecording(boolean on) { enabled=on; }
    public static void clear() {
        if(isRecording()) throw new IllegalStateException("stop gRPC recording before clear");
        if(pending()!=0) throw new IllegalStateException("wait for active gRPC calls before clear");
        synchronized(RESULTS_LOCK) { RESULTS.clear(); dropped=0; generation++; }
    }
    static void appendTo(io.vlinx.profiler.protocol.ProbeDetailsData data) {
        synchronized(RESULTS_LOCK) {
            data.grpcGeneration=generation; data.grpcLastSequence=sequence; data.grpcDropped=dropped();
            data.grpcRecording=isRecording();
            for(Result e:RESULTS) data.grpc.add(new io.vlinx.profiler.protocol.ProbeDetailsData.Grpc(e.sequence,e.callId,
                    e.startNanos,e.durationNanos,e.sentMessages,e.receivedMessages,e.traceHi,e.traceLo,e.spanId,
                    e.parentSpanId,e.probeId,e.eventType,e.statusCode,e.server,e.methodFullName,e.terminalState));
        }
    }
    static void reset() { enabled=true;configured=true; CALLS.clear(); LISTENERS.clear(); synchronized(RESULTS_LOCK) { RESULTS.clear(); dropped=0; generation++; } GrpcCallMetadata.reset(); }

    public static Object start(int probeId,Object call,Object listener,Object headers) {
        if(!isRecording()||call==null||listener==null) return null;
        try {
            Open existing=LISTENERS.get(listener);
            if(existing!=null && !existing.server) {
                synchronized(existing) {
                    if(existing.terminal || !alias(existing,call,false)) return null;
                }
                return adopt(existing,headers);
            }
            GrpcCallMetadata.Description d=GrpcCallMetadata.get(call);
            int type=ProbeRuntime.grpcScopeType(probeId,d==null?0:d.eventType);
            String name=d==null?null:d.name;
            int payload=ProbePayloadCache.idOf(name,ProbePayloadCache.KIND_RAW);
            Open open=new Open(probeId,type,name,payload,ProbeRuntime.currentSplit(),call,listener,false,null);
            if(!CALLS.put(call,open)||!LISTENERS.put(listener,open)) {
                CALLS.remove(call); LISTENERS.remove(listener);
                if(open.bridge!=null&&open.span!=null) open.bridge.finish(open.span);
                return null;
            }
            ProbeRuntime.grpcOpened(probeId,type);
            return adopt(open,headers);
        } catch(Throwable ignored) { return null; }
    }
    private static Ticket adopt(Open open,Object headers) {
        Object token=null;
        try { if(open.bridge!=null&&open.span!=null) {
            String header=open.bridge.header(open.span);
            if(header!=null && !header.equals(GrpcMetadata.read(headers))) {
                if(GrpcMetadata.write(headers,header)) io.vlinx.profiler.agent.trace.TraceContext.noteInjected();
                else io.vlinx.profiler.agent.trace.TraceContext.noteInjectFailed();
            }
            token=open.bridge.enter(open.span);
        } } catch(Throwable ignored) { }
        return new Ticket(open,token);
    }
    /** Associates a {@code DelayedListener} wrapper with its delegate so pre- and post-delay callbacks share one call span. */
    public static void bindListenerAlias(Object wrapper,Object delegate) {
        try {
            Open open=LISTENERS.get(delegate);
            if(open!=null) synchronized(open) { if(!open.terminal) alias(open,wrapper,true); }
        } catch(Throwable ignored) { }
    }
    // Caller must hold monitor on open; alias count is bounded independently and weak references do not extend wrapper lifetime.
    private static boolean alias(Open open,Object key,boolean listener) {
        if(key==null) return false;
        List<WeakReference<Object>> aliases=listener?open.listenerAliases:open.callAliases;
        for(WeakReference<Object> ref:aliases) if(ref.get()==key) return true;
        if(aliases.size()>=8) return false;
        if(!(listener?LISTENERS:CALLS).put(key,open)) return false;
        aliases.add(new WeakReference<>(key));return true;
    }
    public static void started(Object ticket,Throwable error) {
        if(!(ticket instanceof Ticket)) return;
        Ticket t=(Ticket)ticket;
        try { if(t.open.bridge!=null) t.open.bridge.leave(t.traceToken); } catch(Throwable ignored) { }
        if(error!=null) try { finish(t.open,-1,"EXCEPTION"); } catch(Throwable ignored) { }
    }
    public static Object startServer(int probeId,Object call,Object headers) {
        if(!isRecording()||call==null) return null;
        try {
            Method getter=PayloadAccessors.find(call.getClass(),"getMethodDescriptor",false);
            Object descriptor=getter==PayloadAccessors.NONE?null:getter.invoke(call);
            GrpcCallMetadata.bind(call,descriptor);
            GrpcCallMetadata.Description d=GrpcCallMetadata.get(call);
            String name=d==null?null:d.name;
            Open open=new Open(probeId,d==null?0:d.eventType,name,ProbePayloadCache.idOf(name,ProbePayloadCache.KIND_RAW),
                    ProbeRuntime.currentSplit(),call,null,true,GrpcMetadata.read(headers));
            if(!CALLS.put(call,open)) {
                if(open.span!=null) open.bridge.finish(open.span);
                return null;
            }
            Object scope=null;
            try { if(open.bridge!=null&&open.span!=null) scope=open.bridge.enter(open.span); } catch(Throwable ignored) { }
            return new Ticket(open,scope);
        } catch(Throwable ignored) { return null; }
    }
    public static void serverStarted(Object ticket,Object listener,Throwable error) {
        if(!(ticket instanceof Ticket)) return;
        Ticket t=(Ticket)ticket;
        try { if(error==null && listener!=null && !t.open.terminal) {
            t.open.listener=new WeakReference<>(listener);
            synchronized(t.open) { if(!alias(t.open,listener,true)) finish(t.open,-1,"EXCEPTION"); }
        } } catch(Throwable ignored) { }
        started(ticket,error);
    }
    static String methodName(Object listener) {
        Open o=LISTENERS.get(listener); return o==null?null:o.name;
    }
    public static Object enterCallback(Object listener) {
        try {
            Open open=LISTENERS.get(listener);
            if(open==null) return null;
            Object scope=null;
            try {if(open.bridge!=null&&open.span!=null) scope=open.bridge.enter(open.span);} catch(Throwable ignored) { }
            return new Ticket(open,scope);
        }
        catch(Throwable ignored) { return null; }
    }
    public static void leaveCallback(Object ticket,Throwable error) { started(ticket,error); }
    public static void closeCall(Object call,Object status) {
        try { Open open=CALLS.get(call); if(open!=null) {
            int code=statusCode(status); finish(open,code,code==0?"OK":code==1?"CANCELLED":"ERROR");
        } } catch(Throwable ignored) { }
    }
    public static void serverCancelled(Object listener) {
        try { Open open=LISTENERS.get(listener); if(open!=null) finish(open,1,"CANCELLED"); }
        catch(Throwable ignored) { }
    }
    public static void sent(Object call) {
        if(!ProbeRuntime.isRecording()) return;
        try { Open o=CALLS.get(call); if(o!=null) synchronized(o) { if(!o.terminal) o.sent++; } } catch(Throwable ignored) { }
    }
    public static Object sending(Object call) {
        try {
            Open open=CALLS.get(call);
            if(open==null) return null;
            synchronized(open) { if(open.terminal) return null; open.activeSends++; return open; }
        } catch(Throwable ignored) { return null; }
    }
    public static void sent(Object ticket,Throwable error) {
        if(!(ticket instanceof Open)) return;
        try {
            Open open=(Open)ticket;
            synchronized(open) { if(error==null) open.sent++; open.activeSends--; }
            if(error!=null) finish(open,-1,"EXCEPTION");
            emitIfReady(open);
        } catch(Throwable ignored) { }
    }
    public static void received(Object listener) {
        try { Open o=LISTENERS.get(listener); if(o!=null) synchronized(o) {
            if(!o.terminal) {
                o.received++; if(o.firstReceived==0) o.firstReceived=System.nanoTime();
                if(!o.server) ProbeRuntime.grpcReceived(o.probeId,o.type);
            }
        } } catch(Throwable ignored) { }
    }
    public static void cancel(Object call) {
        try { Open o=CALLS.get(call); if(o!=null) synchronized(o) { o.cancelRequested=true; } } catch(Throwable ignored) { }
    }
    public static void failed(Object call,Throwable error) {
        try { Open open=CALLS.get(call); if(open!=null) finish(open,-1,"EXCEPTION"); }
        catch(Throwable ignored) { }
    }
    public static void close(Object listener,Object status) {
        try {
            Open open=LISTENERS.remove(listener); if(open==null) return;
            int code=statusCode(status);
            finish(open,code,code==0?"OK":code==1?"CANCELLED":"ERROR");
        } catch(Throwable ignored) { }
    }
    static int statusCode(Object status) {
        if(status==null) return -1;
        try {
            Method getter=STATUS_CODES.get(status.getClass());
            Object code=getter==PayloadAccessors.NONE?null:getter.invoke(status);
            // Read Status.Code.value() directly rather than relying on enum ordinal.
            if(code!=null) {
                Method value=PayloadAccessors.find(code.getClass(),"value",true);
                Object n=value==PayloadAccessors.NONE?null:value.invoke(code);
                if(n instanceof Integer && (Integer)n>=0 && (Integer)n<=16) return (Integer)n;
            }
        } catch(Throwable ignored) { }
        return -1;
    }
    private static void finish(Open open,int code,String state) {
        synchronized(open) {
            if(open.terminal) return;
            open.terminal=true; open.closedAt=System.nanoTime(); open.closedCode=code; open.closedState=state;
        }
        synchronized(open) {
            for(WeakReference<Object> key:open.callAliases) CALLS.remove(key.get());
            for(WeakReference<Object> key:open.listenerAliases) LISTENERS.remove(key.get());
            open.callAliases.clear();open.listenerAliases.clear();
        }
        try { if(open.bridge!=null&&open.span!=null) open.bridge.finish(open.span); } catch(Throwable ignored) { }
        emitIfReady(open);
    }
    private static void emitIfReady(Open open) {
        Result result;
        synchronized(open) {
            if(!open.terminal || open.emitted || open.activeSends!=0) return;
            open.emitted=true; result=new Result(open,open.closedCode,open.closedState);
        }
        if(!open.server) ProbeRuntime.grpcFinished(open.probeId,open.type,open.payload,open.split,result.durationNanos,
                open.firstReceived==0?0:Math.max(0,open.firstReceived-open.start),!result.terminalState.equals("OK"));
        synchronized(RESULTS_LOCK) {
            result.sequence=++sequence;
            if(RESULTS.size()<20_000) RESULTS.add(result); else dropped++;
        }
        try { sink.record(result); } catch(Throwable ignored) { }
    }
}
