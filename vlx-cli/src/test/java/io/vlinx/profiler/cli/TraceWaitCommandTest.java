package io.vlinx.profiler.cli;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.SnapshotWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.io.*;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

class TraceWaitCommandTest {
    @TempDir Path dir;
    @Test void summaryDistinguishesUnmeasuredCompleteAndIncomplete() throws Exception {
        int[] flags={0,VlxFormat.TRACE_FLAG_WAIT_MEASURED,VlxFormat.TRACE_FLAG_WAIT_MEASURED|VlxFormat.TRACE_FLAG_WAIT_INCOMPLETE};
        String id="00000000000000010000000000000002";
        for(int k=0;k<flags.length;k++) {
            Path file=dir.resolve("wait-"+k+".vlxsnap");
            try(var w=new SnapshotWriter(file)) {int name=w.internString("work");try(var spans=w.beginTraceSpans()){spans.add(1,1,2,3,0,100_000,20_000,-1,name,0,flags[k]);}}
            ByteArrayOutputStream out=new ByteArrayOutputStream();PrintStream previous=System.out;
            try {System.setOut(new PrintStream(out,true,StandardCharsets.UTF_8));TraceCommand.run(new String[]{file.toString()});TraceCommand.run(new String[]{file.toString(),"--id",id});}
            finally {System.setOut(previous);}
            String text=out.toString(StandardCharsets.UTF_8);assertFalse(text.contains("computing time"));assertTrue(text.contains("not actual CPU time"));
            if(k==0){assertTrue(text.contains("1 unmeasured"));assertTrue(text.contains("measured wait total: unmeasured"));}
            if(k==1){assertTrue(text.contains("0 unmeasured, 0 incomplete"));assertTrue(text.contains("measured wait total: 20 us"));}
            if(k==2){assertTrue(text.contains("1 incomplete"));assertTrue(text.contains("measured wait total: 20 us (incomplete)"));}
        }
    }
}
