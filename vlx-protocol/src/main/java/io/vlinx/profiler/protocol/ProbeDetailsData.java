package io.vlinx.profiler.protocol;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Probe details binary layout v1: bounded payload sharing a string dictionary across gRPC call outcomes and class-loading events. */
public final class ProbeDetailsData {
    public static final int MAGIC = 0x50424431, VERSION = 1;
    public static final int MAX_BYTES = 24 * 1024 * 1024;
    public static final int MAX_DICTIONARY_BYTES = 4 * 1024 * 1024, MAX_STRINGS = 20_000;
    public static final int MAX_CLASS_EVENTS = 100_000, MAX_GRPC_EVENTS = 20_000;
    public long classGeneration = 1, grpcGeneration = 1, classLastSequence, grpcLastSequence;
    public long classDropped, grpcDropped, payloadDropped, loaderOverflow, transformed, transformFailures;
    public boolean classRecording, grpcRecording, classAvailable;
    public int classCapacity = 10_000, loaderCount;
    public String classPrefix = "", classUnavailableReason = "not installed";
    public final List<Grpc> grpc = new ArrayList<>();
    public final List<ClassLoad> classLoads = new ArrayList<>();

    public static final class Grpc {
        public final long sequence, callId, startNanos, durationNanos, sentMessages, receivedMessages;
        public final long traceHi, traceLo, spanId, parentSpanId;
        public final int probeId, eventType, statusCode;
        public final boolean server;
        public final String methodFullName, terminalState;
        public Grpc(long sequence, long callId, long startNanos, long durationNanos, long sentMessages,
                    long receivedMessages, long traceHi, long traceLo, long spanId, long parentSpanId,
                    int probeId, int eventType, int statusCode, boolean server, String methodFullName, String terminalState) {
            this.sequence=sequence; this.callId=callId; this.startNanos=startNanos; this.durationNanos=durationNanos;
            this.sentMessages=sentMessages; this.receivedMessages=receivedMessages; this.traceHi=traceHi;
            this.traceLo=traceLo; this.spanId=spanId; this.parentSpanId=parentSpanId; this.probeId=probeId;
            this.eventType=eventType; this.statusCode=statusCode; this.server=server;
            this.methodFullName=methodFullName; this.terminalState=terminalState;
        }
    }
    public static final class ClassLoad {
        public final long sequence, eventId, loaderId, definingLoaderId, parentLoaderId, parentEventId;
        public final long startNanos, durationNanos;
        public final int depth;
        public final String className, outcome, errorType;
        public ClassLoad(long sequence, long eventId, long loaderId, long definingLoaderId, long parentLoaderId,
                         long parentEventId, long startNanos, long durationNanos, int depth,
                         String className, String outcome, String errorType) {
            this.sequence=sequence; this.eventId=eventId; this.loaderId=loaderId; this.definingLoaderId=definingLoaderId;
            this.parentLoaderId=parentLoaderId; this.parentEventId=parentEventId; this.startNanos=startNanos;
            this.durationNanos=durationNanos; this.depth=depth; this.className=className; this.outcome=outcome; this.errorType=errorType;
        }
    }

    /** Omits records whose strings exceed the dictionary budget and reports them in payloadDropped rather than emitting dangling indices. */
    public byte[] encode() {
        try {
            LinkedHashMap<String,Integer> dictionary = new LinkedHashMap<>();
            long[] bytes = {0};
            List<Grpc> g = new ArrayList<>(); List<ClassLoad> c = new ArrayList<>(); long omitted=0;
            for(Grpc e:grpc) {
                if(g.size()<MAX_GRPC_EVENTS && reserve(dictionary,bytes,e.methodFullName,e.terminalState)) g.add(e); else omitted++;
            }
            for(ClassLoad e:classLoads) {
                if(c.size()<MAX_CLASS_EVENTS && reserve(dictionary,bytes,e.className,e.outcome,e.errorType)) c.add(e); else omitted++;
            }
            ByteArrayOutputStream out=new ByteArrayOutputStream(); DataOutputStream w=new DataOutputStream(out);
            w.writeInt(MAGIC); w.writeInt(VERSION);
            w.writeLong(classGeneration); w.writeLong(grpcGeneration); w.writeLong(classLastSequence); w.writeLong(grpcLastSequence);
            w.writeLong(classDropped); w.writeLong(grpcDropped); w.writeLong(payloadDropped+omitted);
            w.writeLong(loaderOverflow); w.writeLong(transformed); w.writeLong(transformFailures);
            w.writeBoolean(classRecording); w.writeBoolean(grpcRecording); w.writeBoolean(classAvailable);
            w.writeInt(classCapacity); w.writeInt(loaderCount); text(w,classPrefix); text(w,classUnavailableReason);
            w.writeInt(dictionary.size()); for(String value:dictionary.keySet()) text(w,value);
            w.writeInt(g.size());
            for(Grpc e:g) {
                w.writeLong(e.sequence); w.writeLong(e.callId); w.writeLong(e.startNanos); w.writeLong(e.durationNanos);
                w.writeLong(e.sentMessages); w.writeLong(e.receivedMessages); w.writeLong(e.traceHi); w.writeLong(e.traceLo);
                w.writeLong(e.spanId); w.writeLong(e.parentSpanId); w.writeInt(e.probeId); w.writeInt(e.eventType);
                w.writeInt(e.statusCode); w.writeBoolean(e.server); w.writeInt(index(dictionary,e.methodFullName)); w.writeInt(index(dictionary,e.terminalState));
            }
            w.writeInt(c.size());
            for(ClassLoad e:c) {
                w.writeLong(e.sequence); w.writeLong(e.eventId); w.writeLong(e.loaderId); w.writeLong(e.definingLoaderId);
                w.writeLong(e.parentLoaderId); w.writeLong(e.parentEventId); w.writeLong(e.startNanos); w.writeLong(e.durationNanos);
                w.writeInt(e.depth); w.writeInt(index(dictionary,e.className)); w.writeInt(index(dictionary,e.outcome)); w.writeInt(index(dictionary,e.errorType));
            }
            w.flush(); byte[] result=out.toByteArray(); if(result.length>MAX_BYTES) throw invalid(); return result;
        } catch(IOException e) { throw new IllegalStateException(e); }
    }
    private static boolean reserve(Map<String,Integer> dictionary,long[] used,String... values) {
        Set<String> missing=new LinkedHashSet<>(); long extra=0;
        for(String value:values) if(value!=null && !dictionary.containsKey(value) && missing.add(value)) {
            int n=value.getBytes(StandardCharsets.UTF_8).length; if(n>16384) return false; extra+=n;
        }
        if(dictionary.size()+missing.size()>MAX_STRINGS || used[0]+extra>MAX_DICTIONARY_BYTES) return false;
        for(String value:missing) dictionary.put(value,dictionary.size()); used[0]+=extra; return true;
    }
    private static int index(Map<String,Integer> dictionary,String value) { return value==null?-1:dictionary.get(value); }
    public static void validate(byte[] payload) { decode(payload); }
    public static ProbeDetailsData decode(byte[] payload) {
        if(payload==null || payload.length<115 || payload.length>MAX_BYTES) throw invalid();
        try {
            DataInputStream r=new DataInputStream(new ByteArrayInputStream(payload));
            if(r.readInt()!=MAGIC || r.readInt()!=VERSION) throw new IllegalArgumentException("Unsupported probe details layout");
            ProbeDetailsData d=new ProbeDetailsData();
            d.classGeneration=positive(r.readLong()); d.grpcGeneration=positive(r.readLong());
            d.classLastSequence=nonnegative(r.readLong()); d.grpcLastSequence=nonnegative(r.readLong());
            d.classDropped=nonnegative(r.readLong()); d.grpcDropped=nonnegative(r.readLong()); d.payloadDropped=nonnegative(r.readLong());
            d.loaderOverflow=nonnegative(r.readLong()); d.transformed=nonnegative(r.readLong()); d.transformFailures=nonnegative(r.readLong());
            d.classRecording=bool(r); d.grpcRecording=bool(r); d.classAvailable=bool(r);
            if(d.classRecording && !d.classAvailable) throw invalid();
            d.classCapacity=range(r.readInt(),1,MAX_CLASS_EVENTS); d.loaderCount=range(r.readInt(),0,20_000);
            d.classPrefix=text(r); d.classUnavailableReason=text(r);
            if(d.classPrefix.length()>512 || d.classPrefix.indexOf('\n')>=0 || d.classPrefix.indexOf('\r')>=0) throw invalid();
            int n=range(r.readInt(),0,MAX_STRINGS); List<String> dictionary=new ArrayList<>(); Set<String> seen=new HashSet<>(); long textBytes=0;
            for(int i=0;i<n;i++) {
                String value=text(r); textBytes+=value.getBytes(StandardCharsets.UTF_8).length;
                if(textBytes>MAX_DICTIONARY_BYTES || !seen.add(value)) throw invalid(); dictionary.add(value);
            }
            n=range(r.readInt(),0,MAX_GRPC_EVENTS); if((long)n*101>r.available()) throw invalid(); long prev=0;
            Set<Long> callIds=new HashSet<>();
            for(int i=0;i<n;i++) {
                long seq=positive(r.readLong()), call=positive(r.readLong()), start=r.readLong(), duration=nonnegative(r.readLong());
                long sent=nonnegative(r.readLong()), received=nonnegative(r.readLong());
                long hi=r.readLong(),lo=r.readLong(),span=r.readLong(),parent=r.readLong();
                int probe=range(r.readInt(),0,255), shape=r.readInt(), code=range(r.readInt(),-1,16); boolean server=bool(r);
                String name=lookup(r,dictionary,true), state=lookup(r,dictionary,false);
                if(seq<=prev || seq>d.grpcLastSequence || !callIds.add(call) || !(shape==0||shape>=2&&shape<=5)
                    || !(state.equals("OK")&&code==0 || state.equals("CANCELLED")&&code==1
                    || state.equals("ERROR")&&code!=0&&code!=1 || state.equals("EXCEPTION")&&code==-1)) throw invalid();
                if(span==0 && (hi!=0||lo!=0||parent!=0) || span!=0 && hi==0 && lo==0) throw invalid();
                if(name!=null && (name.isEmpty() || name.length()>4096)) throw invalid();
                d.grpc.add(new Grpc(seq,call,start,duration,sent,received,hi,lo,span,parent,probe,shape,code,server,name,state)); prev=seq;
            }
            n=range(r.readInt(),0,d.classCapacity); if((long)n*80!=r.available()) throw invalid(); prev=0;
            Set<Long> eventIds=new HashSet<>();
            for(int i=0;i<n;i++) {
                long seq=positive(r.readLong()), id=positive(r.readLong()), loader=loader(r.readLong()), defining=loader(r.readLong()), parentLoader=loader(r.readLong());
                long parent=nonnegative(r.readLong()),start=r.readLong(),duration=nonnegative(r.readLong());
                int depth=range(r.readInt(),0,127); String name=lookup(r,dictionary,false),outcome=lookup(r,dictionary,false),error=lookup(r,dictionary,true);
                if(seq<=prev || seq>d.classLastSequence || !eventIds.add(id) || parent>=id || name.isEmpty() || name.length()>4096
                    || !Set.of("LOADED","CACHE_HIT","FAILED").contains(outcome)
                    || (!outcome.equals("FAILED") && (defining<0 && d.loaderOverflow==0 || error!=null))) throw invalid();
                d.classLoads.add(new ClassLoad(seq,id,loader,defining,parentLoader,parent,start,duration,depth,name,outcome,error)); prev=seq;
            }
            if(r.available()!=0) throw invalid(); return d;
        } catch(IOException e) { throw new IllegalArgumentException("Truncated probe details payload",e); }
    }
    private static String lookup(DataInputStream r,List<String> dictionary,boolean nullable) throws IOException {
        int index=r.readInt(); if(index==-1 && nullable) return null; return dictionary.get(range(index,0,dictionary.size()-1));
    }
    private static void text(DataOutputStream w,String value) throws IOException {
        byte[] b=value.getBytes(StandardCharsets.UTF_8); if(b.length>16384) throw invalid(); w.writeInt(b.length); w.write(b);
    }
    private static String text(DataInputStream r) throws IOException {
        int n=range(r.readInt(),0,16384); if(n>r.available()) throw invalid(); byte[] b=new byte[n]; r.readFully(b);
        String s=new String(b,StandardCharsets.UTF_8); if(!Arrays.equals(b,s.getBytes(StandardCharsets.UTF_8))) throw invalid(); return s;
    }
    private static boolean bool(DataInputStream r) throws IOException { return range(r.readUnsignedByte(),0,1)==1; }
    private static long loader(long v) { if(v< -1) throw invalid(); return v; }
    private static long positive(long v) { if(v<1) throw invalid(); return v; }
    private static long nonnegative(long v) { if(v<0) throw invalid(); return v; }
    private static int range(int v,int min,int max) { if(v<min || v>max) throw invalid(); return v; }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid probe details payload"); }
}
