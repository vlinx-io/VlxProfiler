package io.vlinx.profiler.cli;
import io.vlinx.profiler.engine.complexity.*;
import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.protocol.complexity.ComplexityPayload;
import io.vlinx.profiler.snapshot.SnapshotReader;
import java.nio.file.Path;
import java.util.*;

/** Offline machine-readable Complexity Analysis query and JSON export, sharing version filtering and analysis logic with the server API. */
public final class ComplexityCommand {
    private ComplexityCommand() { }
    public static void run(String[] args)throws Exception {System.out.println(execute(args));}
    public static String execute(String[] args)throws Exception {
        Path file=null;Integer configId=null;Long version=null;long width=1;boolean include=false;
        for(int i=0;i<args.length;i++)switch(args[i]) {
            case "--json":break;
            case "--include-exceptional":include=true;break;
            case "--method":case "--config":if(++i>=args.length)throw new IllegalArgumentException("Missing configuration ID");configId=Integer.parseInt(args[i]);break;
            case "--version":if(++i>=args.length)throw new IllegalArgumentException("Missing configuration version");version=Long.parseLong(args[i]);break;
            case "--bucket-width":if(++i>=args.length)throw new IllegalArgumentException("Missing bucket width");width=Long.parseLong(args[i]);break;
            default:if(args[i].startsWith("-")||file!=null)throw new IllegalArgumentException("Unknown option or duplicate snapshot argument: "+args[i]);file=Path.of(args[i]);
        }
        if(file==null||width<1||configId!=null&&configId<1||version!=null&&(version<1||configId==null))throw new IllegalArgumentException("Usage: vprof complexity <snapshot> --json [--method <configId>] [--version <ver>] [--bucket-width <positiveInt>] [--include-exceptional]");
        try(var reader=SnapshotReader.open(file)) {
            byte[] bytes=reader.cpuRecording(VlxFormat.SECTION_COMPLEXITY);
            if(bytes==null)return ComplexityJson.encode(ComplexityJson.object("schemaVersion",1,"available",false,"reason","NO_COMPLEXITY_DATA","readOnly",true,"catalog",ComplexityIndex.catalog()));
            var index=new ComplexityIndex(ComplexityPayload.decode(bytes));
            Object result=configId==null?index.export(width,include):index.analysis(configId,version,width,include,0,Long.MAX_VALUE);
            return ComplexityJson.encode(result);
        }
    }
}
