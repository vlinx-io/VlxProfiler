package io.vlinx.profiler.protocol.complexity;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.util.*;

/** Java 11 source of truth for Complexity Analysis payloads; encodes full non-destructive sample windows. */
public final class ComplexityPayload {
    public static final int VERSION = 1, MAX_BYTES = 32 * 1024 * 1024;
    public static final int DEFAULT_CAPACITY = 8192, MAX_CAPACITY = 65536, MAX_CONFIGS = 256, MAX_METHODS = 4096;
    public static final int MAX_METHOD_METADATA_BYTES = 16 * 1024 * 1024;
    private static final int MAGIC = 0x564c5843;
    private ComplexityPayload() { }

    public static final class Config {
        public final int id;
        public final long version;
        public final boolean active;
        public final String className, methodName, descriptor, expression, coverage;
        public Config(int id, long version, boolean active, String cls, String method, String desc, String expression, String coverage) {
            this.id=id; this.version=version; this.active=active; className=cls; methodName=method; descriptor=desc; this.expression=expression; this.coverage=coverage;
        }
    }
    public static final class Method {
        public final int id;
        public final String className, methodName, descriptor;
        public Method(int id, String cls, String name, String descriptor) { this.id=id; className=cls; methodName=name; this.descriptor=descriptor; }
    }
    public static final class Sample {
        public final long sequence, generation, configVersion, threadId, startNanos, n, durationNanos, weight;
        public final int configId, methodId;
        public final boolean exceptional;
        public Sample(long sequence, long generation, int configId, long version, int methodId, long threadId,
                      long start, long n, long duration, long weight, boolean exceptional) {
            this.sequence=sequence; this.generation=generation; this.configId=configId; configVersion=version; this.methodId=methodId;
            this.threadId=threadId; startNanos=start; this.n=n; durationNanos=duration; this.weight=weight; this.exceptional=exceptional;
        }
    }
    public static final class Data {
        public final boolean available, recording;
        public final long generation, sequence, attempted, accepted, dropped, extractionFailures, exceptionalCalls, discardedInFlight, inFlight;
        public final int capacity;
        public final List<Config> configs;
        public final List<Method> methods;
        public final List<Sample> samples;
        public Data(boolean available, boolean recording, long generation, long sequence, int capacity,
                    long attempted, long accepted, long dropped, long failures, long exceptional, long discarded, long inFlight,
                    List<Config> configs, List<Method> methods, List<Sample> samples) {
            this.available=available; this.recording=recording; this.generation=generation; this.sequence=sequence; this.capacity=capacity;
            this.attempted=attempted; this.accepted=accepted; this.dropped=dropped; extractionFailures=failures; exceptionalCalls=exceptional;
            discardedInFlight=discarded; this.inFlight=inFlight;
            this.configs=Collections.unmodifiableList(new ArrayList<>(configs));
            this.methods=Collections.unmodifiableList(new ArrayList<>(methods));
            this.samples=Collections.unmodifiableList(new ArrayList<>(samples));
        }
    }

    /** Control argument for {@code action=3}; Base64-encoded only for transport inside UTF-8 command frames. */
    public static final class Command {
        public final int operation, configId, capacity;
        public final long expectedVersion;
        public final String className, methodName, descriptor, expression;
        public Command(int operation,int id,long expected,int capacity,String cls,String method,String descriptor,String expression) {
            this.operation=operation;configId=id;expectedVersion=expected;this.capacity=capacity;className=cls;methodName=method;this.descriptor=descriptor;this.expression=expression;
        }
    }
    public static String encodeCommand(Command c) {
        checkCommand(c);
        try {
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();DataOutputStream out=new DataOutputStream(bytes);
            out.writeInt(MAGIC^1);out.writeInt(VERSION);out.writeInt(c.operation);out.writeInt(c.configId);out.writeLong(c.expectedVersion);out.writeInt(c.capacity);
            if(c.operation==1) {text(out,c.className,1024);text(out,c.methodName,256);text(out,c.descriptor,4096);text(out,c.expression,512);}
            return Base64.getEncoder().encodeToString(bytes.toByteArray());
        }catch(IOException e){throw new IllegalArgumentException("Failed to encode complexity command",e);}
    }
    public static Command decodeCommand(String text) {
        if(text==null||text.length()>40000)throw bad("invalid command length");
        try {
            byte[] b=Base64.getDecoder().decode(text);DataInputStream in=new DataInputStream(new ByteArrayInputStream(b));
            if(in.readInt()!=(MAGIC^1)||in.readInt()!=VERSION)throw bad("invalid command layout");
            int op=in.readInt(),id=in.readInt();long expected=in.readLong();int capacity=in.readInt();
            Command c=new Command(op,id,expected,capacity,op==1?text(in,1024):null,op==1?text(in,256):null,op==1?text(in,4096):null,op==1?text(in,512):null);
            if(in.available()!=0)throw bad("trailing bytes in command");checkCommand(c);return c;
        }catch(IOException e){throw new IllegalArgumentException("Truncated complexity command",e);}
    }
    private static void checkCommand(Command c) {
        if(c==null||c.operation<1||c.operation>3||c.configId<0||c.expectedVersion<0)throw bad("invalid command parameters");
        if(c.operation==1) {required(c.className,1024);required(c.methodName,256);required(c.descriptor,4096);required(c.expression,512);}
        if(c.operation==2&&c.configId<1)throw bad("configId required for delete operation");
        if(c.operation==3&&(c.capacity<1||c.capacity>MAX_CAPACITY))throw bad("invalid sample capacity");
    }

    public static byte[] encode(Data data) {
        check(data);
        try {
            ByteArrayOutputStream bytes=new ByteArrayOutputStream(); DataOutputStream out=new DataOutputStream(bytes);
            out.writeInt(MAGIC); out.writeInt(VERSION); out.writeBoolean(data.available); out.writeBoolean(data.recording);
            out.writeLong(data.generation); out.writeLong(data.sequence); out.writeInt(data.capacity);
            for(long value:new long[]{data.attempted,data.accepted,data.dropped,data.extractionFailures,data.exceptionalCalls,data.discardedInFlight,data.inFlight}) out.writeLong(value);
            out.writeInt(data.configs.size());
            for(Config c:data.configs) { out.writeInt(c.id); out.writeLong(c.version); out.writeBoolean(c.active); text(out,c.className,1024);text(out,c.methodName,256);text(out,c.descriptor,4096);text(out,c.expression,512);text(out,c.coverage,256); }
            out.writeInt(data.methods.size());
            for(Method m:data.methods) {out.writeInt(m.id);text(out,m.className,1024);text(out,m.methodName,256);text(out,m.descriptor,4096);}
            out.writeInt(data.samples.size());
            for(Sample s:data.samples) {
                out.writeLong(s.sequence);out.writeLong(s.generation);out.writeInt(s.configId);out.writeLong(s.configVersion);out.writeInt(s.methodId);
                out.writeLong(s.threadId);out.writeLong(s.startNanos);out.writeLong(s.n);out.writeLong(s.durationNanos);out.writeLong(s.weight);out.writeBoolean(s.exceptional);
            }
            out.flush(); byte[] result=bytes.toByteArray();
            if(result.length>MAX_BYTES) throw bad("payload exceeds 32 MiB"); return result;
        } catch(IOException e) {throw new IllegalArgumentException("Failed to encode complexity payload",e);}
    }
    public static void validate(byte[] payload) { decode(payload); }
    public static Data decode(byte[] payload) {
        if(payload==null || payload.length<94 || payload.length>MAX_BYTES) throw bad("invalid payload length");
        try {
            DataInputStream in=new DataInputStream(new ByteArrayInputStream(payload));
            if(in.readInt()!=MAGIC || in.readInt()!=VERSION) throw bad("unsupported layout or magic");
            boolean available=bool(in), recording=bool(in);
            long generation=in.readLong(), sequence=in.readLong(); int capacity=in.readInt();
            long attempted=in.readLong(),accepted=in.readLong(),dropped=in.readLong(),failures=in.readLong(),exceptional=in.readLong(),discarded=in.readLong(),inFlight=in.readLong();
            int count=count(in,MAX_CONFIGS);List<Config> configs=new ArrayList<>();
            for(int i=0;i<count;i++) configs.add(new Config(in.readInt(),in.readLong(),bool(in),text(in,1024),text(in,256),text(in,4096),text(in,512),text(in,256)));
            count=count(in,MAX_METHODS);List<Method> methods=new ArrayList<>();
            for(int i=0;i<count;i++) methods.add(new Method(in.readInt(),text(in,1024),text(in,256),text(in,4096)));
            count=count(in,MAX_CAPACITY);
            if((long)count*73>in.available()) throw bad("truncated sample data");
            List<Sample> samples=new ArrayList<>();
            for(int i=0;i<count;i++) samples.add(new Sample(in.readLong(),in.readLong(),in.readInt(),in.readLong(),in.readInt(),in.readLong(),in.readLong(),in.readLong(),in.readLong(),in.readLong(),bool(in)));
            if(in.available()!=0) throw bad("trailing bytes in payload");
            Data data=new Data(available,recording,generation,sequence,capacity,attempted,accepted,dropped,failures,exceptional,discarded,inFlight,configs,methods,samples);check(data);return data;
        } catch(IOException e) {throw new IllegalArgumentException("Truncated or malformed complexity payload",e);}
    }
    private static void check(Data d) {
        if(d==null || d.capacity<1 || d.capacity>MAX_CAPACITY || d.configs.size()>MAX_CONFIGS || d.methods.size()>MAX_METHODS || d.samples.size()>d.capacity) throw bad("invalid capacity or count");
        for(long n:new long[]{d.generation,d.sequence,d.attempted,d.accepted,d.dropped,d.extractionFailures,d.exceptionalCalls,d.discardedInFlight,d.inFlight}) if(n<0) throw bad("counters must not be negative");
        if(d.recording&&!d.available || d.inFlight>MAX_CAPACITY || d.accepted!=d.samples.size() || d.sequence!=d.accepted+d.dropped || d.sequence<d.accepted || d.exceptionalCalls>d.sequence) throw bad("inconsistent state counters");
        if(!d.recording&&d.inFlight!=0 || d.extractionFailures>d.attempted || d.sequence>d.attempted-d.extractionFailures || d.inFlight>d.attempted-d.extractionFailures-d.sequence) throw bad("inconsistent attempt and outcome counters");
        Map<String,Config> configs=new HashMap<>();Set<Integer> active=new HashSet<>();Map<Integer,Method> methods=new HashMap<>();
        for(Config c:d.configs) {
            if(c.id<1 || c.version<1 || configs.put(key(c.id,c.version),c)!=null || c.active&&!active.add(c.id)) throw bad("duplicate or invalid config id or version");
            required(c.className,1024); required(c.methodName,256); required(c.descriptor,4096); required(c.expression,512); required(c.coverage,256);
        }
        long metadataBytes=0;
        for(Method m:d.methods) {if(m.id<0 || methods.put(m.id,m)!=null) throw bad("duplicate or invalid method id");required(m.className,1024);required(m.methodName,256);required(m.descriptor,4096);metadataBytes+=methodBytes(m);}
        if(metadataBytes>MAX_METHOD_METADATA_BYTES)throw bad("method metadata exceeds byte limit");
        long previous=0, retainedExceptional=0;
        for(Sample s:d.samples) {
            Config c=configs.get(key(s.configId,s.configVersion)); Method m=methods.get(s.methodId);
            if(s.sequence<=previous || s.sequence>d.sequence || s.generation<1 || s.generation>d.generation || s.threadId<1 || s.startNanos<0 || s.n<0 || s.durationNanos<0 || s.weight!=1 || c==null || m==null) throw bad("invalid sample field or reference");
            if(!c.className.equals(m.className)||!c.methodName.equals(m.methodName)||!c.descriptor.equals(m.descriptor)) throw bad("sample method identity mismatch");
            previous=s.sequence;
            if(s.exceptional)retainedExceptional++;
        }
        if(retainedExceptional>d.exceptionalCalls)throw bad("inconsistent exceptional sample count");
    }
    private static String key(int id,long version) {return id+":"+version;}
    public static int methodBytes(Method m) {return 16+m.className.getBytes(StandardCharsets.UTF_8).length+m.methodName.getBytes(StandardCharsets.UTF_8).length+m.descriptor.getBytes(StandardCharsets.UTF_8).length;}
    private static void required(String text,int limit) {
        if(text==null||text.isEmpty()||text.length()>limit||text.chars().anyMatch(c->c<32)) throw bad("invalid metadata text");
        for(int i=0;i<text.length();i++) {
            char c=text.charAt(i);
            if(Character.isHighSurrogate(c)){if(++i>=text.length()||!Character.isLowSurrogate(text.charAt(i)))throw bad("invalid metadata Unicode");}
            else if(Character.isLowSurrogate(c))throw bad("invalid metadata Unicode");
        }
    }
    private static boolean bool(DataInputStream in)throws IOException {int v=in.readUnsignedByte();if(v>1)throw bad("invalid boolean flag");return v==1;}
    private static int count(DataInputStream in,int max)throws IOException {int count=in.readInt();if(count<0||count>max)throw bad("element count exceeds limit");return count;}
    private static void text(DataOutputStream out,String text,int max)throws IOException {required(text,max);byte[] b=text.getBytes(StandardCharsets.UTF_8);out.writeInt(b.length);out.write(b);}
    private static String text(DataInputStream in,int max)throws IOException {
        int n=in.readInt();if(n<1||n>max*4||n>in.available())throw bad("invalid string length");byte[] b=new byte[n];in.readFully(b);
        try {String text=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b)).toString();required(text,max);return text;}
        catch(CharacterCodingException e){throw new IllegalArgumentException("Complexity text is not valid UTF-8",e);}
    }
    private static IllegalArgumentException bad(String reason) {return new IllegalArgumentException("Complexity payload: "+reason);}
}
