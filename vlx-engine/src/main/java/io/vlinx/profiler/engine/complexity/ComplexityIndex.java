package io.vlinx.profiler.engine.complexity;

import io.vlinx.profiler.protocol.complexity.ComplexityPayload;
import java.util.*;

/** Shared configuration, sample, and curve-fit queries for live and offline complexity analysis; never mixes distinct configuration versions. */
public final class ComplexityIndex {
    public static final int DEFAULT_LIMIT=100, MAX_LIMIT=1000;
    private final ComplexityPayload.Data data;
    public ComplexityIndex(ComplexityPayload.Data data){this.data=Objects.requireNonNull(data);}
    public ComplexityPayload.Data data(){return data;}
    public static Map<String,Object> catalog() {
        var result=ComplexityJson.catalog();
        result.putAll(ComplexityJson.object("defaultSampleCapacity",ComplexityPayload.DEFAULT_CAPACITY,"maxSampleCapacity",ComplexityPayload.MAX_CAPACITY,
                "maxConfigVersions",ComplexityPayload.MAX_CONFIGS,"maxMethodMetadata",ComplexityPayload.MAX_METHODS,"maxMethodMetadataBytes",ComplexityPayload.MAX_METHOD_METADATA_BYTES,
                "defaultPageLimit",DEFAULT_LIMIT,"maxPageLimit",MAX_LIMIT,"scaleExpressionRequired",true,
                "sampleSorts",List.of(ComplexityJson.object("id","sequence","label","Completion Sequence"),ComplexityJson.object("id","n","label","Input Scale"),ComplexityJson.object("id","duration","label","Invocation Duration")),
                "sampleOrders",List.of(ComplexityJson.object("id","asc","label","Ascending"),ComplexityJson.object("id","desc","label","Descending")),
                "defaultSampleSort","sequence","defaultSampleOrder","asc","sortedCursorPolicy","after is sample sequence; subsequent sorted pages bind generation and windowSequence; changed window requires restart",
                "ruleSyntax","pN, length(pN), size(pN), min(a,b), max(a,b), integer + - * / %, parentheses",
                "maxExpressionLength",512,"maxExpressionNodes",128,"maxExpressionDepth",32,"configIdEncoding","int32",
                "controlLifecycle","start retains samples; stop discards active calls; clear retains configuration and current recording switch; updates retain entry version",
                "retentionPolicy","retain earliest completed samples; drop later samples at capacity; no merging",
                "snapshotPolicy","complete retained window; reads do not consume samples"));
        return result;
    }
    public Map<String,Object> status() {
        return ComplexityJson.object("schemaVersion",ComplexityPayload.VERSION,"available",data.available,"recording",data.recording,
                "reason",data.available?null:"BRIDGE_UNAVAILABLE","generation",data.generation,"lastSequence",data.sequence,
                "capacity",(long)data.capacity,"retained",(long)data.samples.size(),"attempted",data.attempted,"accepted",data.accepted,"dropped",data.dropped,
                "extractionFailures",data.extractionFailures,"exceptionalCalls",data.exceptionalCalls,"discardedInFlight",data.discardedInFlight,
                "inFlight",data.inFlight,"truncated",data.dropped>0,"firstSequence",data.samples.isEmpty()?0L:data.samples.getFirst().sequence,
                "lastRetainedSequence",data.samples.isEmpty()?0L:data.samples.getLast().sequence,"configs",configs(),"catalog",catalog());
    }
    public List<Map<String,Object>> configs() {
        List<Map<String,Object>> rows=new ArrayList<>();
        for(var c:data.configs) {
            long samples=data.samples.stream().filter(s->s.configId==c.id&&s.configVersion==c.version).count();
            rows.add(ComplexityJson.object("configId",c.id,"configVersion",c.version,"active",c.active,"className",c.className,
                    "methodName",c.methodName,"descriptor",c.descriptor,"scaleExpression",c.expression,"coverage",c.coverage,"sampleCount",samples));
        }
        return rows;
    }
    public ComplexityPayload.Config config(int id,Long version) {
        ComplexityPayload.Config found=null;
        for(var c:data.configs)if(c.id==id&&(version!=null?c.version==version:c.active))found=c;
        if(found==null)throw new NoSuchElementException("Configuration or version not found; deleted versions require an explicit version");return found;
    }
    private List<ComplexityPayload.Sample> select(int id,Long version,boolean includeExceptional,long minN,long maxN) {
        if(minN<0||maxN<minN)throw new IllegalArgumentException("Invalid scale range");
        var c=config(id,version);List<ComplexityPayload.Sample> selected=new ArrayList<>();
        for(var s:data.samples)if(s.configId==id&&s.configVersion==c.version&&s.n>=minN&&s.n<=maxN&&(includeExceptional||!s.exceptional))selected.add(s);
        return selected;
    }
    public Map<String,Object> samples(int id,Long version,long after,int limit,boolean includeExceptional,long minN,long maxN) {
        return samples(id,version,after,limit,includeExceptional,minN,maxN,"sequence","asc");
    }
    public Map<String,Object> samples(int id,Long version,long after,int limit,boolean includeExceptional,long minN,long maxN,String sort,String order) {
        if(after<0||limit<1||limit>MAX_LIMIT)throw new IllegalArgumentException("Invalid cursor or page limit");
        Comparator<ComplexityPayload.Sample> comparator;
        switch(sort){case "sequence":comparator=Comparator.comparingLong(s->s.sequence);break;case "n":comparator=Comparator.comparingLong(s->s.n);break;case "duration":comparator=Comparator.comparingLong(s->s.durationNanos);break;default:throw new IllegalArgumentException("Unknown sample sort field");}
        comparator=comparator.thenComparingLong(s->s.sequence);
        if(order.equals("desc"))comparator=comparator.reversed();else if(!order.equals("asc"))throw new IllegalArgumentException("Unknown sample sort order");
        var selected=select(id,version,includeExceptional,minN,maxN);selected.sort(comparator);
        boolean defaultOrder=sort.equals("sequence")&&order.equals("asc");
        int from=0;
        if(after>0&&!defaultOrder){while(from<selected.size()&&selected.get(from).sequence!=after)from++;if(from==selected.size())throw new IllegalArgumentException("Sort cursor is outside the current filter window; reset pagination");from++;}
        List<Map<String,Object>> rows=new ArrayList<>();boolean more=false;long cursor=after;
        for(int i=from;i<selected.size();i++) {var s=selected.get(i);if(defaultOrder&&s.sequence<=after)continue;
            if(rows.size()==limit){more=true;break;}
            rows.add(sample(s));cursor=s.sequence;
        }
        return ComplexityJson.object("schemaVersion",1,"configId",id,"configVersion",config(id,version).version,"generation",data.generation,
                "after",after,"nextAfter",cursor,"hasMore",more,"limit",limit,"samples",rows,"dropped",data.dropped,"extractionFailures",data.extractionFailures,
                "sort",sort,"order",order,"windowSequence",data.sequence,
                "integerEncoding","decimal string","durationUnit","ns");
    }
    public Map<String,Object> analysis(int id,Long version,long width,boolean includeExceptional,long minN,long maxN) {
        if(width<1)throw new IllegalArgumentException("bucketWidth must be a positive integer");
        var c=config(id,version);List<ComplexityAnalyzer.Sample> values=new ArrayList<>();boolean precision=false;
        Map<Long,long[]> extrema=new HashMap<>();
        // Pass exceptional samples to the analyzer as well to preserve excludedExceptional counts; range filtering runs on the backend.
        for(var s:select(id,version,true,minN,maxN)) {
            values.add(new ComplexityAnalyzer.Sample(s.n,s.durationNanos,s.weight,s.exceptional));if(s.n>9007199254740991L||s.durationNanos>9007199254740991L)precision=true;
            if(includeExceptional||!s.exceptional){long lower=s.n/width*width;var range=extrema.computeIfAbsent(lower,key->new long[]{Long.MAX_VALUE,0});range[0]=Math.min(range[0],s.durationNanos);range[1]=Math.max(range[1],s.durationNanos);}
        }
        var result=ComplexityJson.analysis(ComplexityAnalyzer.analyze(values,width,includeExceptional));
        // Extrema come directly from exact int64 samples rather than converting back from fitting doubles.
        for(Object value:(List<?>)result.get("buckets")) {
            @SuppressWarnings("unchecked") var row=(Map<String,Object>)value;
            var range=extrema.get((Long)row.get("lowerN"));row.put("minNanos",range[0]);row.put("maxNanos",range[1]);
        }
        result.putAll(ComplexityJson.object("schemaVersion",1,"configId",id,"configVersion",c.version,"className",c.className,"methodName",c.methodName,
                "descriptor",c.descriptor,"scaleExpression",c.expression,"includeExceptional",includeExceptional,"filterMinN",minN,"filterMaxN",maxN,
                "chartPrecisionLimited",precision,"dropped",data.dropped,"extractionFailures",data.extractionFailures,"durationUnit","ns","integerEncoding","decimal string",
                "bucketExtremaEncoding","exact int64 decimal strings","statisticalEncoding","finite approximate doubles or null"));
        return result;
    }
    public Map<String,Object> export(long width,boolean includeExceptional) {
        List<Object> analyses=new ArrayList<>();for(var c:data.configs)analyses.add(analysis(c.id,c.version,width,includeExceptional,0,Long.MAX_VALUE));
        return ComplexityJson.object("schemaVersion",1,"status",status(),"analyses",analyses,"samples",data.samples.stream().map(ComplexityIndex::sample).toList(),
                "catalog",catalog(),"durationUnit","ns","integerEncoding","decimal string");
    }
    public static Map<String,Object> sample(ComplexityPayload.Sample s) {
        return ComplexityJson.object("sequence",s.sequence,"generation",s.generation,"configId",s.configId,"configVersion",s.configVersion,"methodId",s.methodId,
                "threadId",s.threadId,"startNanos",s.startNanos,"n",s.n,"durationNanos",s.durationNanos,"weight",s.weight,"exceptional",s.exceptional,"availability","measured");
    }
}
