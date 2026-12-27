package io.vlinx.profiler.engine.complexity;
import io.vlinx.profiler.protocol.complexity.ComplexityPayload;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
class ComplexityIndexTest {
    @Test void versionsPaginationAndExceptionExclusionRemainSeparate() {
        var configs=List.of(new ComplexityPayload.Config(1,1,false,"a.B","f","(J)V","p0","OK:1"),new ComplexityPayload.Config(1,2,true,"a.B","f","(J)V","p0*2","OK:1"));
        var samples=List.of(new ComplexityPayload.Sample(1,1,1,1,7,1,1,1,10,1,false),new ComplexityPayload.Sample(2,1,1,2,7,1,2,2,20,1,false),new ComplexityPayload.Sample(3,1,1,2,7,1,3,4,40,1,true));
        var data=new ComplexityPayload.Data(true,false,1,3,8,3,3,0,0,1,0,0,configs,List.of(new ComplexityPayload.Method(7,"a.B","f","(J)V")),samples);
        var index=new ComplexityIndex(ComplexityPayload.decode(ComplexityPayload.encode(data)));
        assertEquals(2,index.config(1,null).version);assertEquals(1,index.config(1,1L).version);
        assertEquals(1L,index.analysis(1,null,1,false,0,99).get("sampleCount"));assertEquals(1L,index.analysis(1,null,1,false,0,99).get("excludedExceptional"));
        var page=index.samples(1,null,0,1,true,0,99);assertEquals(true,page.get("hasMore"));assertEquals(2L,page.get("nextAfter"));
        assertEquals(false,index.samples(1,null,2,1,true,0,99).get("hasMore"));
        assertThrows(IllegalArgumentException.class,()->index.samples(1,null,0,1001,true,0,99));
        assertThrows(NoSuchElementException.class,()->index.config(1,3L));
    }
    @Test void exactIntegersSurviveCodecAndJsonAndChartsDeclarePrecision() {
        long n=9007199254740993L;var c=new ComplexityPayload.Config(1,1,true,"a.B","f","(J)V","p0","OK:1");
        var data=new ComplexityPayload.Data(true,false,1,1,8,1,1,0,0,0,0,0,List.of(c),List.of(new ComplexityPayload.Method(7,"a.B","f","(J)V")),List.of(new ComplexityPayload.Sample(1,1,1,1,7,n,1,n,n,1,false)));
        var index=new ComplexityIndex(ComplexityPayload.decode(ComplexityPayload.encode(data)));
        assertTrue(ComplexityJson.encode(index.export(1,false)).contains("\"n\":\"9007199254740993\""));
        assertTrue(ComplexityJson.encode(index.export(1,false)).contains("\"minNanos\":\"9007199254740993\""));
        assertTrue(ComplexityJson.encode(index.export(1,false)).contains("\"maxNanos\":\"9007199254740993\""));
        assertEquals(true,index.analysis(1,null,1,false,0,Long.MAX_VALUE).get("chartPrecisionLimited"));
    }
    @Test void sortedPagesUseStableSequenceTieBreakerWithoutDuplicates() {
        var c=new ComplexityPayload.Config(1,1,true,"a.B","f","(J)V","p0","OK:1");
        List<ComplexityPayload.Sample> samples=new ArrayList<>();long[] ns={2,1,2,0,2},durations={30,20,10,20,20};
        for(int i=0;i<5;i++)samples.add(new ComplexityPayload.Sample(i+1,1,1,1,7,1,i,ns[i],durations[i],1,false));
        var index=new ComplexityIndex(new ComplexityPayload.Data(true,false,1,5,8,5,5,0,0,0,0,0,List.of(c),List.of(new ComplexityPayload.Method(7,"a.B","f","(J)V")),samples));
        var first=index.samples(1,null,0,3,true,0,99,"n","asc");assertEquals(1L,first.get("nextAfter"));assertEquals(true,first.get("hasMore"));
        var second=index.samples(1,null,1,3,true,0,99,"n","asc");assertEquals(List.of(3L,5L),((List<?>)second.get("samples")).stream().map(row->((Map<?,?>)row).get("sequence")).toList());
        var descending=index.samples(1,null,0,5,true,0,99,"duration","desc");assertEquals(List.of(1L,5L,4L,2L,3L),((List<?>)descending.get("samples")).stream().map(row->((Map<?,?>)row).get("sequence")).toList());
        assertThrows(IllegalArgumentException.class,()->index.samples(1,null,9,3,true,0,99,"n","asc"));
        assertThrows(IllegalArgumentException.class,()->index.samples(1,null,0,3,true,0,99,"unknown","asc"));
    }
}
