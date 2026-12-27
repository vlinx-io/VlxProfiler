package io.vlinx.profiler.cli;
import io.vlinx.profiler.engine.complexity.*;
import io.vlinx.profiler.protocol.complexity.ComplexityPayload;
import io.vlinx.profiler.snapshot.SnapshotWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
class ComplexityCommandTest {
    @TempDir Path dir;
    @Test void offlineExportMatchesSharedAnalysisAndMissingDataIsExplicit()throws Exception {
        var c=new ComplexityPayload.Config(1,1,true,"a.B","f","(J)V","p0","OK:1");var m=new ComplexityPayload.Method(7,"a.B","f","(J)V");
        var d=new ComplexityPayload.Data(true,false,1,1,8,1,1,0,0,0,0,0,List.of(c),List.of(m),List.of(new ComplexityPayload.Sample(1,1,1,1,7,1,1,7,9,1,false)));
        Path file=dir.resolve("data.vlxsnap");try(var w=new SnapshotWriter(file)){w.writeCpuRecording(28,ComplexityPayload.encode(d));}
        assertEquals(ComplexityJson.encode(new ComplexityIndex(d).export(1,false)),ComplexityCommand.execute(new String[]{file.toString(),"--json"}));
        assertEquals(ComplexityJson.encode(new ComplexityIndex(d).analysis(1,1L,2,true,0,Long.MAX_VALUE)),ComplexityCommand.execute(new String[]{file.toString(),"--method","1","--version","1","--bucket-width","2","--include-exceptional"}));
        Path old=dir.resolve("old.vlxsnap");try(var w=new SnapshotWriter(old)){w.putMeta("process.name","legacy");}
        assertTrue(ComplexityCommand.execute(new String[]{old.toString()}).contains("NO_COMPLEXITY_DATA"));
        for(String[] args:new String[][]{{},{file.toString(),"--version","1"},{file.toString(),"--bucket-width","0"},{file.toString(),"--method"},{file.toString(),"--unknown"}})assertThrows(IllegalArgumentException.class,()->ComplexityCommand.execute(args));
    }
}
