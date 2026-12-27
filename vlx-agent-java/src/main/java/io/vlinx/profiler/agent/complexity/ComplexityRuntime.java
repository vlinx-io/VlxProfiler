package io.vlinx.profiler.agent.complexity;

import io.vlinx.profiler.agent.instrument.CpuRecordingNative;
import io.vlinx.profiler.agent.instrument.CpuRecordingRuntime;
import io.vlinx.profiler.protocol.complexity.ComplexityPayload;
import java.util.*;

/** Bounded per-invocation Complexity Analysis recorder; tokens retain only numeric values and config metadata, never application arguments or class loaders. */
public final class ComplexityRuntime implements CpuRecordingRuntime.Listener {
    private static final Object LOCK=new Object(), CONTROL=new Object();
    private static final ComplexityRuntime INSTANCE=new ComplexityRuntime();
    private static java.util.function.Function<Collection<String>,Map<String,String>> retransformer=CpuRecordingRuntime::retransform;
    private static boolean available, recording;
    private static long generation, sequence, attempted, accepted, dropped, failures, exceptional, discarded, inFlight, nextVersion;
    private static int nextId, capacity=ComplexityPayload.DEFAULT_CAPACITY;
    private static long methodMetadataBytes;
    private static final long BASE=System.nanoTime();
    private static final Map<Integer,Entry> CURRENT=new LinkedHashMap<>();
    private static final List<ComplexityPayload.Config> HISTORY=new ArrayList<>();
    private static final Map<Integer,ComplexityPayload.Method> METHODS=new LinkedHashMap<>();
    private static final Map<Integer,Entry> BY_METHOD=new HashMap<>();
    private static final List<ComplexityPayload.Sample> SAMPLES=new ArrayList<>();
    private ComplexityRuntime() { }
    public static void initialize() {
        retransformer=CpuRecordingRuntime::retransform;
        synchronized(LOCK) { available=CpuRecordingNative.register(CpuRecordingNative.COMPLEXITY,ComplexityRuntime.class); }
        CpuRecordingRuntime.install(INSTANCE);
    }
    @Override public boolean shouldInstrumentClass(String cls) {
        synchronized(LOCK) { for(Entry e:CURRENT.values()) if(e.config.className.equals(cls))return true;return false; }
    }
    @Override public boolean shouldInstrument(String cls,String name,String descriptor) {
        synchronized(LOCK) { for(Entry e:CURRENT.values()) if(matches(e.config,cls,name,descriptor))return true;return false; }
    }
    @Override public void registerMethod(int id,String cls,String name,String descriptor) {
        synchronized(LOCK) {
            for(Entry e:CURRENT.values()) if(matches(e.config,cls,name,descriptor)) {
                var method=new ComplexityPayload.Method(id,cls,name,descriptor);
                long previous=METHODS.containsKey(id)?ComplexityPayload.methodBytes(METHODS.get(id)):0;
                long nextBytes=methodMetadataBytes-previous+ComplexityPayload.methodBytes(method);
                if((!METHODS.containsKey(id)&&METHODS.size()>=ComplexityPayload.MAX_METHODS)||nextBytes>ComplexityPayload.MAX_METHOD_METADATA_BYTES) { e.capacityFailed=true;e.coverage="METHOD_CAPACITY";return; }
                methodMetadataBytes=nextBytes;METHODS.put(id,method);BY_METHOD.put(id,e);
            }
        }
    }
    @Override public boolean wantsArguments(int id) {
        synchronized(LOCK) {Entry e=BY_METHOD.get(id);return available&&recording&&e!=null&&(e.coverage.startsWith("OK:")||e.coverage.equals("NOT_LOADED"));}
    }
    @Override public Object onEnter(int id,Object[] arguments) {
        Entry entry;long g;
        synchronized(LOCK) {
            if(!available||!recording||(entry=BY_METHOD.get(id))==null||!(entry.coverage.startsWith("OK:")||entry.coverage.equals("NOT_LOADED")))return null;
            if(entry.coverage.equals("NOT_LOADED"))entry.coverage="OK:observed";
            attempted++; g=generation;
            if(inFlight>=ComplexityPayload.MAX_CAPACITY) {dropped++;sequence++;return null;}
            inFlight++;
        }
        long n;
        try {n=entry.rule.extract(arguments);}
        catch(Throwable ignored) {synchronized(LOCK){if(g==generation){inFlight--;failures++;}}return null;}
        synchronized(LOCK) {
            if(g!=generation||!recording)return null;
            return new Token(entry.config,id,g,n,Math.max(0,System.nanoTime()-BASE),Thread.currentThread().getId());
        }
    }
    @Override public void onExit(Object value,boolean threw) {
        if(!(value instanceof Token))return;
        Token token=(Token)value;
        long end=Math.max(0,System.nanoTime()-BASE);
        synchronized(LOCK) {
            if(token.closed)return;token.closed=true;
            if(token.generation!=generation)return;
            inFlight--;
            long seq=++sequence;
            if(threw)exceptional++;
            if(SAMPLES.size()>=capacity) {dropped++;return;}
            SAMPLES.add(new ComplexityPayload.Sample(seq,token.generation,token.config.id,token.config.version,token.methodId,token.threadId,
                    token.start,token.n,Math.max(0,end-token.start),1,threw));accepted++;
        }
    }
    public static byte[] snapshot() {synchronized(LOCK){return ComplexityPayload.encode(data());}}
    private static ComplexityPayload.Data data() {
        List<ComplexityPayload.Config> configs=new ArrayList<>(HISTORY);
        for(Entry e:CURRENT.values()) {var c=e.config;configs.add(new ComplexityPayload.Config(c.id,c.version,true,c.className,c.methodName,c.descriptor,c.expression,e.coverage));}
        return new ComplexityPayload.Data(available,recording,generation,sequence,capacity,attempted,accepted,dropped,failures,exceptional,discarded,inFlight,configs,new ArrayList<>(METHODS.values()),SAMPLES);
    }
    public static String control(int action,String argument) {
        synchronized(CONTROL) {
            try {
                synchronized(LOCK) {if(!available)return "ERROR:UNAVAILABLE:matching native bridge or instrumentation unavailable";}
                if(action==3)return configure(ComplexityPayload.decodeCommand(argument));
                synchronized(LOCK) {
                    switch(action) {
                        case 0:
                            if(CURRENT.isEmpty())return "ERROR:INVALID:no method configuration";
                            for(Entry e:CURRENT.values()) if(!(e.coverage.startsWith("OK:")||e.coverage.equals("NOT_LOADED")))return "ERROR:UNAVAILABLE:method coverage failed";
                            if(!recording){generation++;recording=true;}return "OK:0:0:recording";
                        case 1: stop();return "OK:0:0:stopped";
                        case 2:
                            boolean resume=recording;stop();generation++;SAMPLES.clear();METHODS.keySet().retainAll(BY_METHOD.keySet());HISTORY.clear();
                            methodMetadataBytes=METHODS.values().stream().mapToLong(ComplexityPayload::methodBytes).sum();
                            sequence=attempted=accepted=dropped=failures=exceptional=0;recording=resume;if(resume)generation++;
                            return "OK:0:0:cleared";
                        default:return "ERROR:INVALID:unknown action";
                    }
                }
            }catch(IllegalArgumentException|ArithmeticException e){return "ERROR:INVALID:invalid configuration or scale expression";}
            catch(Throwable ignored){return "ERROR:FAILED:complexity control failed";}
        }
    }
    private static void stop() {if(recording){recording=false;generation++;discarded+=inFlight;inFlight=0;}}
    private static String configure(ComplexityPayload.Command command) {
        if(command.operation==3) {
            synchronized(LOCK) {
                if(recording||!SAMPLES.isEmpty()||inFlight!=0)return "ERROR:CONFLICT:stop and clear before changing capacity";
                capacity=command.capacity;return "OK:0:0:capacity";
            }
        }
        ScaleRule rule=null;
        if(command.operation==1) {
            if(!validClass(command.className)||!validJvmName(command.methodName,true))throw new IllegalArgumentException("invalid method identity");
            rule=ScaleRule.compile(command.expression,command.descriptor);
        }
        Entry old,next=null;int id;Set<String> classes=new LinkedHashSet<>();
        synchronized(LOCK) {
            id=command.configId;
            old=CURRENT.get(id);
            if(id!=0&&(old==null||old.config.version!=command.expectedVersion))return "ERROR:CONFLICT:configuration version changed or does not exist";
            if(id==0&&command.expectedVersion!=0)return "ERROR:CONFLICT:new configuration expectedVersion must be zero";
            if(command.operation==1&&HISTORY.size()+CURRENT.size()>=ComplexityPayload.MAX_CONFIGS)return "ERROR:CAPACITY:clear samples before retaining more configuration versions";
            if(command.operation==1) {
                for(Entry e:CURRENT.values()) if(e!=old&&matches(e.config,command.className,command.methodName,command.descriptor))return "ERROR:CONFLICT:method already configured";
                if(id==0)id=Math.incrementExact(nextId);
                next=new Entry(new ComplexityPayload.Config(id,Math.incrementExact(nextVersion),true,command.className,command.methodName,command.descriptor,command.expression,"PENDING"),rule);
                nextId=Math.max(nextId,id);nextVersion=next.config.version;
            }
            if(old!=null) {archive(old);classes.add(old.config.className);CURRENT.remove(id);}
            if(next!=null){CURRENT.put(id,next);classes.add(next.config.className);}
            remap();
        }
        // Never hold LOCK while requesting JVM retransformation to avoid deadlocking with class-loading locks.
        Map<String,String> outcomes=retransformer.apply(classes);
        synchronized(LOCK) {
            if(next!=null) {
                next.coverage=next.capacityFailed?"METHOD_CAPACITY":outcomes.getOrDefault(next.config.className,"NOT_INSTRUMENTED");
                if(next.coverage.startsWith("OK:")&&!BY_METHOD.containsValue(next))next.coverage="METHOD_NOT_FOUND";
            }
            if(next!=null&&!(next.coverage.startsWith("OK:")||next.coverage.equals("NOT_LOADED")))return "ERROR:UNAVAILABLE:"+next.coverage;
            return "OK:"+id+":"+(next==null?old.config.version:next.config.version)+":"+(next==null?"deleted":next.coverage);
        }
    }
    private static void archive(Entry entry) {var c=entry.config;HISTORY.add(new ComplexityPayload.Config(c.id,c.version,false,c.className,c.methodName,c.descriptor,c.expression,entry.coverage));}
    private static void remap() {
        BY_METHOD.clear();for(var method:METHODS.values())for(Entry entry:CURRENT.values())if(matches(entry.config,method.className,method.methodName,method.descriptor))BY_METHOD.put(method.id,entry);
    }
    private static boolean matches(ComplexityPayload.Config c,String cls,String name,String desc) {return c.className.equals(cls)&&c.methodName.equals(name)&&c.descriptor.equals(desc);}
    private static boolean validClass(String text) {for(String part:text.split("\\.",-1))if(!validJvmName(part,false))return false;return true;}
    private static boolean validJvmName(String text,boolean method) {
        if(text.isEmpty())return false;
        for(int i=0;i<text.length();i++) {char c=text.charAt(i);if(c=='.'||c==';'||c=='['||c=='/'||method&&(c=='<'||c=='>'))return false;}
        return true;
    }
    private static final class Entry {
        final ComplexityPayload.Config config;final ScaleRule rule;String coverage="PENDING";boolean capacityFailed;
        Entry(ComplexityPayload.Config config,ScaleRule rule){this.config=config;this.rule=rule;}
    }
    private static final class Token {
        final ComplexityPayload.Config config;final int methodId;final long generation,n,start,threadId;boolean closed;
        Token(ComplexityPayload.Config config,int method,long generation,long n,long start,long thread){this.config=config;methodId=method;this.generation=generation;this.n=n;this.start=start;threadId=thread;}
    }
    /** Package-private reset helper for unit tests without the native agent. */
    static void resetForTest() {synchronized(CONTROL){synchronized(LOCK){available=true;recording=false;generation=sequence=attempted=accepted=dropped=failures=exceptional=discarded=inFlight=nextVersion=methodMetadataBytes=0;nextId=0;capacity=ComplexityPayload.DEFAULT_CAPACITY;CURRENT.clear();HISTORY.clear();METHODS.clear();BY_METHOD.clear();SAMPLES.clear();}retransformer=classes->{Map<String,String> m=new LinkedHashMap<>();for(String c:classes)m.put(c,"NOT_LOADED");return m;};CpuRecordingRuntime.install(INSTANCE);}}
}
