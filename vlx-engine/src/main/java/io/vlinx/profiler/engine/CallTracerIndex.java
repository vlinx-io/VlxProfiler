package io.vlinx.profiler.engine;

import io.vlinx.profiler.protocol.CallTracerData;
import java.util.*;

/** Shared per-call Call Tracer index used by both API and CLI; filtering and call pairing run on the engine side. */
public final class CallTracerIndex {
    public record Filter(long after, int limit, Long thread, Integer method, String className,
                         String packageName, long from, long to, String sort, String direction) {
        public Filter(long after, int limit, Long thread, Integer method, String className, String packageName, long from, long to) {
            this(after,limit,thread,method,className,packageName,from,to,"sequence","asc");
        }
        public Filter {
            if(!Set.of("sequence","time","duration").contains(sort) || !Set.of("asc","desc").contains(direction))
                throw new IllegalArgumentException("Invalid Call Tracer ordering");
            if(after<0 || limit<1 || limit>1000 || from<0 || to<from || thread!=null && thread<1 || method!=null && method<0)
                throw new IllegalArgumentException("Invalid Call Tracer query");
        }
    }
    private final CallTracerData data;
    private final Map<Long,CallTracerData.Event> entries=new HashMap<>(), exits=new HashMap<>();
    public CallTracerIndex(CallTracerData data) {
        this.data=Objects.requireNonNull(data);
        for(CallTracerData.Event e:data.events) (e.kind==CallTracerData.ENTER?entries:exits).put(e.callId,e);
    }
    private boolean matches(CallTracerData.Event e,Filter f) {
        CallTracerData.Method m=data.methods.get(e.methodId);
        return (f.thread==null || e.threadId==f.thread) && (f.method==null || e.methodId==f.method)
            && (f.className==null || m.className.equals(f.className))
            && (f.packageName==null || m.className.startsWith(f.packageName.endsWith(".")?f.packageName:f.packageName+"."))
            && e.timeNanos>=f.from && e.timeNanos<=f.to;
    }
    public static Map<String,Object> configurationOptions() {
        return Map.of("maxEvents",Map.of("min",CallTracerData.MIN_EVENTS,"max",CallTracerData.MAX_EVENTS,"default",CallTracerData.DEFAULT_EVENTS),
            "maxBytes",Map.of("min",CallTracerData.MIN_BYTES,"max",CallTracerData.MAX_BYTES,"default",CallTracerData.DEFAULT_BYTES,"unit","bytes"),
            "maxDepth",Map.of("min",1,"max",CallTracerData.MAX_DEPTH,"default",CallTracerData.DEFAULT_DEPTH),
            "maxThreads",Map.of("min",1,"max",CallTracerData.MAX_THREADS,"default",CallTracerData.DEFAULT_THREADS),
            "classFilter",Map.of("maxLength",CallTracerData.MAX_FILTER,"match","prefix"),
            "methodFilter",Map.of("maxLength",CallTracerData.MAX_FILTER,"match","exact"));
    }
    public Map<String,Object> status() {
        Map<String,Object> m=new LinkedHashMap<>(); m.put("version",1);m.put("timeUnit","ns");m.put("available",true);
        m.put("generation",Long.toString(data.generation));m.put("recording",data.recording);m.put("eventCount",data.events.size());
        m.put("lastSequence",Long.toString(data.lastSequence));m.put("dropped",Long.toString(data.dropped));m.put("depthDropped",Long.toString(data.depthDropped));
        m.put("firstDroppedSequence",Long.toString(data.firstDroppedSequence));m.put("failures",Long.toString(data.failures));m.put("truncated",data.dropped>0);
        m.put("unretainedSequences",Long.toString(Math.max(0,data.lastSequence-data.events.size())));m.put("captureGaps",Long.toString(Math.max(0,data.lastSequence-data.events.size()-data.dropped)));
        m.put("retention","drop-newest");m.put("ordering","capture-sequence; monotonic clock resolution does not imply absolute cross-thread ordering");
        m.put("configurationOptions",configurationOptions());
        m.put("maxEvents",data.maxEvents);m.put("maxBytes",data.maxBytes);m.put("maxDepth",data.maxDepth);m.put("maxThreads",data.maxThreads);
        m.put("queryDefaults",Map.of("limit",100,"after","0","from","0","to",Long.toString(Long.MAX_VALUE),"sort","sequence","direction","asc"));
        m.put("queryOptions",Map.of("sort",List.of("sequence","time","duration"),"direction",List.of("asc","desc"),"limitMin",1,"limitMax",1000));
        m.put("classFilter",data.classFilter);m.put("methodFilter",data.methodFilter);
        List<Object> methods=new ArrayList<>();for(CallTracerData.Method v:data.methods.values()) methods.add(Map.of("id",v.id,"className",v.className,"name",v.name,"descriptor",v.descriptor));m.put("methods",methods);
        List<Object> threads=new ArrayList<>();for(var v:data.threads.entrySet()) threads.add(Map.of("id",Long.toString(v.getKey()),"name",v.getValue()));m.put("threads",threads);
        return m;
    }
    public Map<String,Object> page(Filter f) {
        List<CallTracerData.Event> matched=new ArrayList<>();
        for(CallTracerData.Event e:data.events) if(matches(e,f))matched.add(e);
        Comparator<CallTracerData.Event> order;
        if(f.sort.equals("duration")) {
            Comparator<Long> values=f.direction.equals("asc")?Comparator.naturalOrder():Comparator.reverseOrder();
            order=Comparator.comparing(this::duration,Comparator.nullsLast(values)).thenComparingLong(e->e.sequence);
        } else {
            order=Comparator.comparingLong(e->f.sort.equals("time")?e.timeNanos:e.sequence);
            if(f.direction.equals("desc"))order=order.reversed();
            order=order.thenComparingLong(e->e.sequence);
        }
        matched.sort(order);
        int start=0;
        if(f.sort.equals("sequence") && f.direction.equals("asc")) {
            while(start<matched.size() && matched.get(start).sequence<=f.after)start++;
        } else if(f.after!=0) {
            while(start<matched.size() && matched.get(start).sequence!=f.after)start++;
            if(start==matched.size())throw new IllegalArgumentException("Cursor does not match query");
            start++;
        }
        int end=Math.min(matched.size(),start+f.limit);long next=f.after;List<Object> result=new ArrayList<>();
        for(int i=start;i<end;i++){var e=matched.get(i);result.add(event(e));next=e.sequence;}
        Map<String,Object> m=new LinkedHashMap<>();m.put("version",1);m.put("timeUnit","ns");m.put("generation",Long.toString(data.generation));
        m.put("windowSequence",Long.toString(data.lastSequence));m.put("sort",f.sort);m.put("direction",f.direction);
        m.put("events",result);m.put("matchedCount",matched.size());m.put("next",Long.toString(next));m.put("hasMore",end<matched.size());
        m.put("truncated",data.dropped>0);m.put("dropped",Long.toString(data.dropped));m.put("firstDroppedSequence",Long.toString(data.firstDroppedSequence));return m;
    }
    private Long duration(CallTracerData.Event e) {
        var enter=entries.get(e.callId);var exit=exits.get(e.callId);
        return enter==null || exit==null?null:Math.max(0,exit.timeNanos-enter.timeNanos);
    }
    public Map<String,Object> detail(long sequence) {
        int low=0,high=data.events.size()-1;
        while(low<=high) { int mid=(low+high)>>>1;long seq=data.events.get(mid).sequence;if(seq<sequence)low=mid+1;else if(seq>sequence)high=mid-1;else {low=mid;break;} }
        if(low>=data.events.size() || data.events.get(low).sequence!=sequence) return null;
        CallTracerData.Event e=data.events.get(low);Map<String,Object> m=new LinkedHashMap<>(event(e));
        m.put("generation",Long.toString(data.generation));m.put("previous",low==0?null:Long.toString(data.events.get(low-1).sequence));
        m.put("next",low+1==data.events.size()?null:Long.toString(data.events.get(low+1).sequence));
        long prev=0,next=0;for(int i=low-1;i>=0;i--)if(data.events.get(i).threadId==e.threadId){prev=data.events.get(i).sequence;break;}
        for(int i=low+1;i<data.events.size();i++)if(data.events.get(i).threadId==e.threadId){next=data.events.get(i).sequence;break;}
        m.put("previousInThread",prev==0?null:Long.toString(prev));m.put("nextInThread",next==0?null:Long.toString(next));
        List<Object> stack=new ArrayList<>();CallTracerData.Event cur=entries.get(e.callId);boolean complete=true;
        Set<Long> seen=new HashSet<>();while(cur!=null && seen.add(cur.callId) && stack.size()<data.maxDepth) {stack.add(event(cur));if(cur.parentCallId==0)break;cur=entries.get(cur.parentCallId);if(cur==null)complete=false;}
        Collections.reverse(stack);m.put("stack",stack);m.put("stackComplete",complete && !stack.isEmpty());return m;
    }
    private Map<String,Object> event(CallTracerData.Event e) {
        CallTracerData.Method method=data.methods.get(e.methodId);CallTracerData.Event enter=entries.get(e.callId),exit=exits.get(e.callId);
        Map<String,Object> m=new LinkedHashMap<>();m.put("sequence",Long.toString(e.sequence));m.put("timeNanos",Long.toString(e.timeNanos));
        m.put("callId",Long.toString(e.callId));m.put("parentCallId",Long.toString(e.parentCallId));m.put("threadId",Long.toString(e.threadId));m.put("threadName",data.threads.get(e.threadId));
        m.put("methodId",e.methodId);m.put("className",method.className);m.put("methodName",method.name);m.put("descriptor",method.descriptor);m.put("depth",e.depth);
        m.put("kind",e.kind==CallTracerData.ENTER?"enter":"exit");m.put("threw",(e.flags&1)!=0);m.put("synthetic",(e.flags&6)!=0);
        m.put("exitReason",(e.flags&2)!=0?"stopped":(e.flags&4)!=0?"thread-ended":e.kind==2?"returned":"");
        m.put("pairedSequence",e.kind==1?(exit==null?null:Long.toString(exit.sequence)):(enter==null?null:Long.toString(enter.sequence)));
        m.put("pairState",enter==null?"missing-enter":exit!=null?"paired":data.dropped>0?"capacity-or-active":data.recording?"active":"missing-exit");
        m.put("durationNanos",enter!=null && exit!=null?Long.toString(Math.max(0,exit.timeNanos-enter.timeNanos)):null);return m;
    }
    /** Minimal JSON serializer for Call Tracer payloads used by the CLI without server dependencies. */
    public static String json(Object value) {
        StringBuilder out=new StringBuilder();writeJson(out,value);return out.toString();
    }
    private static void writeJson(StringBuilder out,Object v) {
        if(v==null)out.append("null");
        else if(v instanceof String s) {out.append('"');for(char c:s.toCharArray()) {switch(c) {case '"':out.append("\\\"");break;case '\\':out.append("\\\\");break;case '\n':out.append("\\n");break;case '\r':out.append("\\r");break;case '\t':out.append("\\t");break;default:if(c<32)out.append(String.format("\\u%04x",(int)c));else out.append(c);}}out.append('"');}
        else if(v instanceof Number || v instanceof Boolean)out.append(v);
        else if(v instanceof Map<?,?> map) {out.append('{');boolean comma=false;for(var e:map.entrySet()){if(comma)out.append(',');comma=true;writeJson(out,e.getKey().toString());out.append(':');writeJson(out,e.getValue());}out.append('}');}
        else if(v instanceof Iterable<?> items) {out.append('[');boolean comma=false;for(Object e:items){if(comma)out.append(',');comma=true;writeJson(out,e);}out.append(']');}
        else throw new IllegalArgumentException("Unsupported JSON value");
    }
}
