package io.vlinx.profiler.agent.instrument;

import io.vlinx.profiler.protocol.CallTracerData;
import java.lang.ref.WeakReference;
import java.util.*;

/** Per-invocation Call Tracer runtime independent of the aggregated Call Tree; stores events in a fixed-capacity primitive array and drops events once full. */
public final class CallTracerRuntime {
    private static final Object LOCK = new Object();
    private static volatile boolean recording;
    private static boolean available;
    private static long generation, baseNanos, sequence, dropped, depthDropped, firstDropped, failures;
    private static int maxEvents=CallTracerData.DEFAULT_EVENTS, maxBytes=CallTracerData.DEFAULT_BYTES, maxDepth=CallTracerData.DEFAULT_DEPTH, maxThreads=CallTracerData.DEFAULT_THREADS;
    private static String classFilter="", methodFilter="";
    private static long[] records = new long[maxEvents*8];
    private static int count, methodBytes;
    private static final Map<Integer,CallTracerData.Method> METHODS = new LinkedHashMap<>();
    private static final Map<Long,State> STATES = new LinkedHashMap<>();
    private CallTracerRuntime() { }
    public static void initialize() { available=InstrumentNative.isAvailable() && CpuRecordingNative.register(1,CallTracerRuntime.class); }
    public static void registerMethod(int id,String cls,String name,String desc) {
        try { synchronized(LOCK) {
            int bytes=(cls.length()+name.length()+desc.length())*3+16;
            if(cls.length()>1024 || name.length()>1024 || desc.length()>1024 || METHODS.size()>=8192 || methodBytes+bytes>1024*1024) { failures++; return; }
            if(!METHODS.containsKey(id)) { METHODS.put(id,new CallTracerData.Method(id,cls,name,desc)); methodBytes+=bytes; }
        } } catch(Throwable ignored) { }
    }
    public static Object onEnter(int id) {
        if(!recording) return null;
        try { synchronized(LOCK) {
            if(!recording) return null;
            CallTracerData.Method method=METHODS.get(id);
            if(method==null) { failures++; return null; }
            if(!method.className.startsWith(classFilter) || !method.name.equals(methodFilter) && !methodFilter.isEmpty()) return null;
            Thread thread=Thread.currentThread(); long tid=thread.getId(); State state=STATES.get(tid);
            if(state==null) {
                if(STATES.size()>=maxThreads) { discard(); return null; }
                state=new State(thread); STATES.put(tid,state);
            }
            if(state.depth>=maxDepth) { depthDropped++; discard(); return null; }
            long seq=++sequence;
            Frame frame=new Frame(generation,seq,state.depth==0?0:state.stack[state.depth-1].callId,tid,id,state.depth);
            state.stack[state.depth++]=frame;
            append(seq,frame,CallTracerData.ENTER,0);
            return frame;
        } } catch(Throwable ignored) { synchronized(LOCK) { failures++; } return null; }
    }
    public static void onExit(Object token,boolean threw) {
        if(!(token instanceof Frame)) return;
        try { synchronized(LOCK) {
            Frame f=(Frame)token;
            if(f.generation!=generation || f.closed) return;
            State s=STATES.get(f.threadId);
            if(s==null || s.depth==0 || s.stack[s.depth-1]!=f) { failures++; return; }
            s.stack[--s.depth]=null; f.closed=true;
            append(++sequence,f,CallTracerData.EXIT,threw?CallTracerData.THREW:0);
        } } catch(Throwable ignored) { synchronized(LOCK) { failures++; } }
    }
    private static void discard() { dropped++; if(firstDropped==0) firstDropped=sequence+1; sequence++; }
    private static void append(long seq,Frame f,int kind,int flags) {
        if(count>=records.length/8) { dropped++; if(firstDropped==0) firstDropped=seq; return; }
        int p=count++*8; records[p]=seq; records[p+1]=Math.max(0,System.nanoTime()-baseNanos); records[p+2]=f.callId;
        records[p+3]=f.parent; records[p+4]=f.threadId; records[p+5]=f.method; records[p+6]=f.depth; records[p+7]=(flags<<8)|kind;
    }
    private static void close(State s,int flags) {
        while(s.depth>0) { Frame f=s.stack[--s.depth]; s.stack[s.depth]=null; f.closed=true; append(++sequence,f,CallTracerData.EXIT,flags); }
    }
    private static void stop() { recording=false; for(State s:STATES.values()) close(s,CallTracerData.STOPPED); }
    private static void reset() { stop(); generation++; baseNanos=System.nanoTime(); sequence=dropped=depthDropped=firstDropped=0; count=0; STATES.clear(); }
    /** Argument text is encoded by the backend as newline-separated key=value pairs; only defined keys are permitted. */
    public static String control(int action,String argument) {
        try { synchronized(LOCK) {
            if(!available) return "ERROR:instrumentation or matching native bridge unavailable";
            switch(action) {
                case 0: if(!recording) { reset(); recording=true; } break;
                case 1: stop(); break;
                case 2: reset(); break;
                case 3:
                    if(recording) return "ERROR:stop recording before configuration";
                    configure(argument); reset(); break;
                default: return "ERROR:unknown action";
            }
            return "OK";
        } } catch(Throwable e) { return "ERROR:invalid Call Tracer configuration"; }
    }
    private static void configure(String arg) {
        int e=maxEvents,b=maxBytes,d=maxDepth,t=maxThreads; String c=classFilter,m=methodFilter; Set<String> keys=new HashSet<>();
        for(String row:arg.split("\n")) {
            if(row.isEmpty()) continue; int eq=row.indexOf('='); if(eq<=0) throw new IllegalArgumentException();
            String k=row.substring(0,eq),v=row.substring(eq+1); if(!keys.add(k)) throw new IllegalArgumentException();
            switch(k) {
                case "maxEvents": e=Integer.parseInt(v); break; case "maxBytes": b=Integer.parseInt(v); break;
                case "maxDepth": d=Integer.parseInt(v); break; case "maxThreads": t=Integer.parseInt(v); break;
                case "classFilter": c=v; break; case "methodFilter": m=v; break; default: throw new IllegalArgumentException();
            }
        }
        if(e<CallTracerData.MIN_EVENTS || e>CallTracerData.MAX_EVENTS || b<CallTracerData.MIN_BYTES || b>CallTracerData.MAX_BYTES || d<1 || d>CallTracerData.MAX_DEPTH || t<1 || t>CallTracerData.MAX_THREADS
            || c.length()>CallTracerData.MAX_FILTER || m.length()>CallTracerData.MAX_FILTER || c.indexOf('\r')>=0 || m.indexOf('\r')>=0) throw new IllegalArgumentException();
        int cap=Math.min(e,(b-2*1024*1024)/64); long[] replacement=new long[cap*8];
        maxEvents=e;maxBytes=b;maxDepth=d;maxThreads=t;classFilter=c;methodFilter=m;records=replacement;
    }
    public static byte[] snapshot() {
        try { synchronized(LOCK) {
            for(State s:STATES.values()) { Thread t=s.thread.get(); if(s.depth>0 && (t==null || !t.isAlive())) close(s,CallTracerData.THREAD_ENDED); }
            CallTracerData data=new CallTracerData(); data.generation=generation;data.baseNanos=baseNanos;data.lastSequence=sequence;
            data.dropped=dropped;data.depthDropped=depthDropped;data.firstDroppedSequence=firstDropped;data.failures=failures;data.recording=recording;
            data.maxEvents=maxEvents;data.maxBytes=maxBytes;data.maxDepth=maxDepth;data.maxThreads=maxThreads;data.classFilter=classFilter;data.methodFilter=methodFilter;
            data.methods.putAll(METHODS); for(Map.Entry<Long,State> entry:STATES.entrySet()) data.threads.put(entry.getKey(),entry.getValue().name);
            for(int i=0;i<count;i++) { int p=i*8; data.events.add(new CallTracerData.Event(records[p],records[p+1],records[p+2],records[p+3],records[p+4],(int)records[p+5],(int)records[p+6],(int)records[p+7]&255,(int)records[p+7]>>>8)); }
            return data.encode();
        } } catch(Throwable ignored) { synchronized(LOCK) { failures++; } return null; }
    }
    private static final class State {
        final WeakReference<Thread> thread; final String name; final Frame[] stack; int depth;
        State(Thread t) { thread=new WeakReference<>(t);name=t.getName().substring(0,Math.min(t.getName().length(),64));stack=new Frame[maxDepth]; }
    }
    private static final class Frame {
        final long generation,callId,parent,threadId; final int method,depth; boolean closed;
        Frame(long g,long c,long p,long t,int m,int d) { generation=g;callId=c;parent=p;threadId=t;method=m;depth=d; }
    }
}
