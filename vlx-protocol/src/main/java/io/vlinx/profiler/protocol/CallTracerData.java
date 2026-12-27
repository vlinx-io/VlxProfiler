package io.vlinx.profiler.protocol;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Call Tracer binary layout v1: big-endian fixed header and event records with bounded length-prefixed UTF-8 strings. */
public final class CallTracerData {
    public static final int MAGIC = 0x43545231, VERSION = 1;
    public static final int MAX_BYTES = 32 * 1024 * 1024, MAX_EVENTS = 200_000;
    public static final int DEFAULT_EVENTS=100_000, DEFAULT_BYTES=16*1024*1024, DEFAULT_DEPTH=256, DEFAULT_THREADS=256;
    public static final int MIN_EVENTS=2, MIN_BYTES=2*1024*1024+128, MAX_DEPTH=1024, MAX_THREADS=4096, MAX_FILTER=1024;
    public static final int ENTER = 1, EXIT = 2;
    public static final int THREW = 1, STOPPED = 2, THREAD_ENDED = 4;
    public long generation, baseNanos, lastSequence, dropped, depthDropped, firstDroppedSequence, failures;
    public boolean recording;
    public int maxEvents = DEFAULT_EVENTS, maxBytes = DEFAULT_BYTES, maxDepth = DEFAULT_DEPTH, maxThreads = DEFAULT_THREADS;
    public String classFilter = "", methodFilter = "";
    public final Map<Integer, Method> methods = new LinkedHashMap<>();
    public final Map<Long, String> threads = new LinkedHashMap<>();
    public final List<Event> events = new ArrayList<>();
    public static final class Method {
        public final int id; public final String className, name, descriptor;
        public Method(int id, String className, String name, String descriptor) {
            this.id = id; this.className = className; this.name = name; this.descriptor = descriptor;
        }
    }
    public static final class Event {
        public final long sequence, timeNanos, callId, parentCallId, threadId;
        public final int methodId, depth, kind, flags;
        public Event(long sequence, long timeNanos, long callId, long parentCallId, long threadId,
                     int methodId, int depth, int kind, int flags) {
            this.sequence = sequence; this.timeNanos = timeNanos; this.callId = callId;
            this.parentCallId = parentCallId; this.threadId = threadId; this.methodId = methodId;
            this.depth = depth; this.kind = kind; this.flags = flags;
        }
    }
    public byte[] encode() {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(); DataOutputStream w = new DataOutputStream(out);
            w.writeInt(MAGIC); w.writeInt(VERSION); w.writeLong(generation); w.writeLong(baseNanos);
            w.writeLong(lastSequence); w.writeLong(dropped); w.writeLong(depthDropped);
            w.writeLong(firstDroppedSequence); w.writeLong(failures); w.writeBoolean(recording);
            w.writeInt(maxEvents); w.writeInt(maxBytes); w.writeInt(maxDepth); w.writeInt(maxThreads);
            text(w, classFilter); text(w, methodFilter); w.writeInt(methods.size());
            for (Method m : methods.values()) { w.writeInt(m.id); text(w, m.className); text(w, m.name); text(w, m.descriptor); }
            w.writeInt(threads.size()); for (Map.Entry<Long,String> t : threads.entrySet()) { w.writeLong(t.getKey()); text(w,t.getValue()); }
            w.writeInt(events.size());
            for (Event e : events) {
                w.writeLong(e.sequence); w.writeLong(e.timeNanos); w.writeLong(e.callId); w.writeLong(e.parentCallId); w.writeLong(e.threadId);
                w.writeInt(e.methodId); w.writeInt(e.depth); w.writeInt(e.kind); w.writeInt(e.flags);
            }
            w.flush(); byte[] bytes = out.toByteArray();
            if (bytes.length > MAX_BYTES) throw new IllegalArgumentException("Call Tracer payload too large");
            return bytes;
        } catch (IOException e) { throw new IllegalStateException(e); }
    }
    public static CallTracerData decode(byte[] bytes) {
        if (bytes == null || bytes.length < 97 || bytes.length > MAX_BYTES) throw invalid();
        try {
            DataInputStream r = new DataInputStream(new ByteArrayInputStream(bytes));
            if (r.readInt() != MAGIC || r.readInt() != VERSION) throw new IllegalArgumentException("Unsupported Call Tracer layout");
            CallTracerData d = new CallTracerData(); d.generation = nonnegative(r.readLong()); d.baseNanos = r.readLong();
            d.lastSequence = nonnegative(r.readLong()); d.dropped = nonnegative(r.readLong()); d.depthDropped = nonnegative(r.readLong());
            d.firstDroppedSequence = nonnegative(r.readLong()); d.failures = nonnegative(r.readLong());
            int active=r.readUnsignedByte(); if(active>1) throw invalid(); d.recording=active==1;
            d.maxEvents = range(r.readInt(),MIN_EVENTS,MAX_EVENTS); d.maxBytes = range(r.readInt(),MIN_BYTES,MAX_BYTES);
            d.maxDepth=range(r.readInt(),1,MAX_DEPTH); d.maxThreads=range(r.readInt(),1,MAX_THREADS);
            d.classFilter=text(r); d.methodFilter=text(r);
            int n=range(r.readInt(),0,8192);
            for(int i=0;i<n;i++) { int id=range(r.readInt(),0,Integer.MAX_VALUE); Method m=new Method(id,text(r),text(r),text(r)); if(d.methods.put(id,m)!=null) throw invalid(); }
            n=range(r.readInt(),0,d.maxThreads);
            for(int i=0;i<n;i++) { long id=nonnegative(r.readLong()); if(id==0 || d.threads.put(id,text(r))!=null) throw invalid(); }
            n=range(r.readInt(),0,d.maxEvents);
            if((long)n*56 != r.available()) throw invalid();
            long prev=0,lastTime=-1;Map<Long,Event> entries=new HashMap<>();Set<Long> exits=new HashSet<>();Map<Long,Deque<Event>> activeStacks=new HashMap<>();
            for(int i=0;i<n;i++) {
                Event e=new Event(nonnegative(r.readLong()),nonnegative(r.readLong()),nonnegative(r.readLong()),nonnegative(r.readLong()),nonnegative(r.readLong()),r.readInt(),r.readInt(),r.readInt(),r.readInt());
                if(e.sequence<=prev || e.sequence>d.lastSequence || e.callId==0 || e.callId>e.sequence || e.parentCallId>=e.callId
                    || !d.methods.containsKey(e.methodId) || !d.threads.containsKey(e.threadId) || e.depth<0 || e.depth>=d.maxDepth
                    || (e.kind!=ENTER && e.kind!=EXIT) || (e.flags & ~7)!=0 || (e.kind==ENTER && e.flags!=0)) throw invalid();
                if(e.timeNanos<lastTime || (e.flags&6)!=0 && (e.flags&1)!=0 || (e.flags&6)==6)throw invalid();
                Deque<Event> stack=activeStacks.computeIfAbsent(e.threadId,k->new ArrayDeque<>());
                if(e.kind==ENTER) {
                    if(e.parentCallId!=(stack.isEmpty()?0:stack.peek().callId))throw invalid();
                    if(e.callId!=e.sequence || entries.put(e.callId,e)!=null)throw invalid();
                    Event parent=e.parentCallId==0?null:entries.get(e.parentCallId);
                    if(e.parentCallId!=0 && (parent==null || parent.threadId!=e.threadId || exits.contains(parent.callId))
                        || e.depth!=(parent==null?0:parent.depth+1))throw invalid();
                    stack.push(e);
                } else {
                    if(stack.isEmpty() || stack.pop().callId!=e.callId)throw invalid();
                    Event entry=entries.get(e.callId);
                    if(!exits.add(e.callId) || entry==null || entry.threadId!=e.threadId || entry.methodId!=e.methodId
                        || entry.parentCallId!=e.parentCallId || entry.depth!=e.depth || entry.timeNanos>e.timeNanos)throw invalid();
                }
                prev=e.sequence;lastTime=e.timeNanos; d.events.add(e);
            }
            if(r.available()!=0 || d.firstDroppedSequence>d.lastSequence || (d.dropped==0 && d.firstDroppedSequence!=0) || bytes.length>d.maxBytes) throw invalid();
            return d;
        } catch(IOException e) { throw new IllegalArgumentException("Truncated Call Tracer payload",e); }
    }
    private static void text(DataOutputStream w,String s) throws IOException {
        byte[] b=s.getBytes(StandardCharsets.UTF_8); if(b.length>4096) throw invalid(); w.writeInt(b.length); w.write(b);
    }
    private static String text(DataInputStream r) throws IOException {
        int n=range(r.readInt(),0,4096); if(n>r.available()) throw invalid(); byte[] b=new byte[n]; r.readFully(b);
        String s=new String(b,StandardCharsets.UTF_8); if(!Arrays.equals(b,s.getBytes(StandardCharsets.UTF_8))) throw invalid(); return s;
    }
    private static long nonnegative(long v) { if(v<0) throw invalid(); return v; }
    private static int range(int v,int min,int max) { if(v<min || v>max) throw invalid(); return v; }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid Call Tracer payload"); }
}
