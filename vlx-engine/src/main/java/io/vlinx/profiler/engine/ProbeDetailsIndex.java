package io.vlinx.profiler.engine;

import io.vlinx.profiler.protocol.ProbeDetailsData;
import java.util.*;

/** Shared probe-details filtering and aggregation for API and CLI, serializing 64-bit integers as decimal strings. */
public final class ProbeDetailsIndex {
    public record Filter(long after,int limit,String method,String classPrefix,Long loader,String side,
                         Integer status,String outcome,long from,long to) {
        public Filter {
            if(after<0||limit<1||limit>1000||from>to||loader!=null&&loader<0
                ||side!=null&&!Set.of("client","server").contains(side)
                ||status!=null&&(status< -1||status>16)
                ||outcome!=null&&!Set.of("LOADED","CACHE_HIT","FAILED").contains(outcome))
                throw new IllegalArgumentException("Invalid probe details query");
        }
    }
    private final ProbeDetailsData data;
    public ProbeDetailsIndex(ProbeDetailsData data) { this.data=Objects.requireNonNull(data); }
    public Map<String,Object> status() {
        Map<String,Object> m=new LinkedHashMap<>(); m.put("version",1);m.put("available",true);m.put("timeUnit","ns");
        m.put("ordering","completion-sequence");m.put("retention","drop-newest");m.put("payloadDropped",s(data.payloadDropped));
        Map<String,Object> c=new LinkedHashMap<>();c.put("available",data.classAvailable);c.put("reason",data.classUnavailableReason);
        c.put("recording",data.classRecording);c.put("generation",s(data.classGeneration));c.put("lastSequence",s(data.classLastSequence));
        c.put("dropped",s(data.classDropped));c.put("eventCount",data.classLoads.size());c.put("maxEvents",data.classCapacity);
        c.put("classPrefix",data.classPrefix);c.put("loaderCount",data.loaderCount);c.put("loaderOverflow",s(data.loaderOverflow));
        c.put("transformed",s(data.transformed));c.put("transformFailures",s(data.transformFailures));m.put("classLoading",c);
        Map<String,Object> g=new LinkedHashMap<>();g.put("recording",data.grpcRecording);g.put("generation",s(data.grpcGeneration));
        g.put("lastSequence",s(data.grpcLastSequence));g.put("dropped",s(data.grpcDropped));g.put("eventCount",data.grpc.size());g.put("maxEvents",ProbeDetailsData.MAX_GRPC_EVENTS);m.put("grpc",g);
        List<Object> shapes=new ArrayList<>();
        String[] shapeNames={"unary","server-streaming","client-streaming","bidirectional","blocking-server-streaming"};
        int[] shapeIds={0,2,3,4,5};for(int i=0;i<shapeIds.length;i++)shapes.add(Map.of("id",shapeIds[i],"name",shapeNames[i]));
        String[] statusNames={"OK","CANCELLED","UNKNOWN","INVALID_ARGUMENT","DEADLINE_EXCEEDED","NOT_FOUND","ALREADY_EXISTS","PERMISSION_DENIED","RESOURCE_EXHAUSTED","FAILED_PRECONDITION","ABORTED","OUT_OF_RANGE","UNIMPLEMENTED","INTERNAL","UNAVAILABLE","DATA_LOSS","UNAUTHENTICATED"};
        List<Object> statuses=new ArrayList<>();statuses.add(Map.of("code",-1,"name","UNAVAILABLE_OR_EXCEPTION"));
        for(int i=0;i<statusNames.length;i++)statuses.add(Map.of("code",i,"name",statusNames[i]));
        m.put("catalog",Map.of("eventTypes",shapes,"statusCodes",statuses,"terminalStates",List.of("OK","ERROR","CANCELLED","EXCEPTION"),
                "outcomes",List.of("LOADED","CACHE_HIT","FAILED"),"sides",List.of("client","server"),"validatedGrpcVersions",List.of("1.68.1")));
        m.put("configSpec",Map.of("classLoading",Map.of("maxEvents",Map.of("min",1,"max",ProbeDetailsData.MAX_CLASS_EVENTS,"default",10000),
                "classPrefix",Map.of("maxLength",512,"default","")),"grpc",Map.of("maxEvents",ProbeDetailsData.MAX_GRPC_EVENTS)));
        m.put("pageSpec",Map.of("minLimit",1,"maxLimit",1000,"defaultLimit",100));
        return m;
    }
    public long generation(String kind) { checkKind(kind);return kind.equals("grpc")?data.grpcGeneration:data.classGeneration; }
    private boolean matches(ProbeDetailsData.Grpc e,Filter f) {
        return (f.method==null || e.methodFullName!=null&&e.methodFullName.contains(f.method))
            && (f.side==null || e.server==f.side.equals("server")) && (f.status==null||e.statusCode==f.status)
            && e.startNanos>=f.from&&e.startNanos<=f.to;
    }
    private boolean matches(ProbeDetailsData.ClassLoad e,Filter f) {
        return (f.classPrefix==null||e.className.startsWith(f.classPrefix)) && (f.loader==null||e.loaderId==f.loader)
            && (f.outcome==null||e.outcome.equals(f.outcome)) && e.startNanos>=f.from&&e.startNanos<=f.to;
    }
    public Map<String,Object> page(String kind,Filter filter) {
        checkKind(kind);List<Object> events=new ArrayList<>();int matched=0;boolean more=false;long next=filter.after;
        if(kind.equals("grpc")) {
            for(var e:data.grpc) if(matches(e,filter)) {matched++;if(e.sequence<=filter.after)continue;
                if(events.size()<filter.limit) {events.add(grpc(e));next=e.sequence;}else more=true;}
        } else {
            for(var e:data.classLoads) if(matches(e,filter)) {matched++;if(e.sequence<=filter.after)continue;
                if(events.size()<filter.limit) {events.add(classLoad(e));next=e.sequence;}else more=true;}
        }
        Map<String,Object> result=new LinkedHashMap<>();result.put("version",1);result.put("kind",kind);result.put("timeUnit","ns");
        result.put("generation",s(generation(kind)));result.put("events",events);result.put("next",s(next));result.put("hasMore",more);
        result.put("matchedCount",matched);long dropped=kind.equals("grpc")?data.grpcDropped:data.classDropped;
        result.put("dropped",s(dropped));result.put("payloadDropped",s(data.payloadDropped));result.put("truncated",dropped>0||data.payloadDropped>0);return result;
    }
    public Map<String,Object> detail(String kind,long sequence) {
        checkKind(kind);
        if(kind.equals("grpc")) {for(var e:data.grpc)if(e.sequence==sequence)return grpc(e);}
        else for(var e:data.classLoads)if(e.sequence==sequence)return classLoad(e);
        return null;
    }
    /** Class-loading events grouped by loader and class name; parent delegation counts as separate loadClass events rather than class definitions. */
    public Map<String,Object> analysis(String kind,Filter filter) {
        checkKind(kind);Map<String,long[]> groups=new LinkedHashMap<>();Map<String,Map<String,Object>> rows=new LinkedHashMap<>();
        if(kind.equals("grpc")) { for(var e:data.grpc) if(matches(e,filter)) {
            String key=(e.server?"server":"client")+"|"+e.eventType+"|"+e.methodFullName;
            long[] counts=groups.computeIfAbsent(key,k->new long[7]);counts[0]++;counts[1]=add(counts[1],e.durationNanos);
            counts[2]=add(counts[2],e.sentMessages);counts[3]=add(counts[3],e.receivedMessages);
            if(e.statusCode!=0)counts[4]++;if(e.statusCode==1)counts[5]++;
            rows.computeIfAbsent(key,k->{Map<String,Object> row=new LinkedHashMap<>();row.put("methodFullName",e.methodFullName);row.put("side",e.server?"server":"client");row.put("eventType",e.eventType);return row;});
        } } else { for(var e:data.classLoads) if(matches(e,filter)) {
            String key=e.loaderId+"|"+e.className;long[] counts=groups.computeIfAbsent(key,k->new long[7]);counts[0]++;counts[1]=add(counts[1],e.durationNanos);
            counts[2]+=e.outcome.equals("LOADED")?1:0;counts[3]+=e.outcome.equals("CACHE_HIT")?1:0;counts[4]+=e.outcome.equals("FAILED")?1:0;
            counts[5]+=e.parentEventId!=0?1:0;
            rows.computeIfAbsent(key,k->new LinkedHashMap<>(Map.of("loaderId",s(e.loaderId),"className",e.className)));
        }
        }
        for(var entry:groups.entrySet()) {
            long[] c=entry.getValue();Map<String,Object> row=rows.get(entry.getKey());row.put("count",s(c[0]));row.put("totalNanos",s(c[1]));
            if(kind.equals("grpc")) {row.put("sentMessages",s(c[2]));row.put("receivedMessages",s(c[3]));row.put("nonOkCalls",s(c[4]));row.put("cancelledCalls",s(c[5]));}
            else {row.put("uncachedSuccess",s(c[2]));row.put("cacheHits",s(c[3]));row.put("failures",s(c[4]));row.put("nestedEvents",s(c[5]));}
        }
        Map<String,Object> result=new LinkedHashMap<>();result.put("kind",kind);result.put("generation",s(generation(kind)));result.put("timeUnit","ns");result.put("groups",new ArrayList<>(rows.values()));
        result.put("truncated",data.payloadDropped>0||(kind.equals("grpc")?data.grpcDropped:data.classDropped)>0);return result;
    }
    private static long add(long a,long b) { return b>Long.MAX_VALUE-a?Long.MAX_VALUE:a+b; }
    private static Map<String,Object> grpc(ProbeDetailsData.Grpc e) {
        Map<String,Object> m=new LinkedHashMap<>();m.put("sequence",s(e.sequence));m.put("callId",s(e.callId));m.put("startNanos",s(e.startNanos));m.put("durationNanos",s(e.durationNanos));
        m.put("methodFullName",e.methodFullName);m.put("nameAvailable",e.methodFullName!=null);m.put("probeId",e.probeId);m.put("side",e.server?"server":"client");m.put("eventType",e.eventType);
        m.put("statusCode",e.statusCode);m.put("terminalState",e.terminalState);m.put("sentMessages",s(e.sentMessages));m.put("receivedMessages",s(e.receivedMessages));
        m.put("traceAvailable",e.spanId!=0);m.put("traceId",e.spanId==0?null:String.format("%016x%016x",e.traceHi,e.traceLo));m.put("spanId",e.spanId==0?null:String.format("%016x",e.spanId));
        m.put("parentSpanId",e.parentSpanId==0?null:String.format("%016x",e.parentSpanId));return m;
    }
    private static Map<String,Object> classLoad(ProbeDetailsData.ClassLoad e) {
        Map<String,Object> m=new LinkedHashMap<>();m.put("sequence",s(e.sequence));m.put("eventId",s(e.eventId));m.put("className",e.className);m.put("startNanos",s(e.startNanos));m.put("durationNanos",s(e.durationNanos));
        m.put("loaderId",s(e.loaderId));m.put("definingLoaderId",s(e.definingLoaderId));m.put("parentLoaderId",s(e.parentLoaderId));m.put("parentEventId",s(e.parentEventId));m.put("depth",e.depth);
        m.put("outcome",e.outcome);m.put("success",!e.outcome.equals("FAILED"));m.put("errorType",e.errorType);return m;
    }
    private static void checkKind(String kind) { if(!Set.of("grpc","class-loading").contains(kind))throw new IllegalArgumentException("unknown probe details kind"); }
    private static String s(long value) { return Long.toString(value); }
    public static String json(Object value) { return CallTracerIndex.json(value); }
}
