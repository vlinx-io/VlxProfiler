package io.vlinx.profiler.cli;

import io.vlinx.profiler.engine.CallTracerIndex;
import io.vlinx.profiler.snapshot.SnapshotReader;
import java.nio.file.*;
import java.util.*;

/** Offline per-call event query and JSON export for Call Tracer sections; keeps timestamps (ns), sequences, and thread IDs as decimal strings. */
public final class CallTracerCommand {
    private CallTracerCommand() { }
    public static void run(String[] args) throws Exception {
        if(args.length==0)throw new IllegalArgumentException("Usage: vprof call-tracer <snapshot> [--status | --event <seq>] [--after <seq>] [--limit 1..1000] [--thread <id>] [--method <id>] [--class <name>] [--package <pkg>] [--from <ns>] [--to <ns>] [--sort sequence|time|duration] [--direction asc|desc] [--output <path>]");
        Map<String,String> options=new LinkedHashMap<>();Set<String> flags=new HashSet<>();
        for(int i=1;i<args.length;i++) {String key=args[i];if(key.equals("--status")){flags.add(key);continue;}
            if(!Set.of("--event","--after","--limit","--thread","--method","--class","--package","--from","--to","--output","--sort","--direction").contains(key) || i+1>=args.length)throw new IllegalArgumentException("Unknown or missing argument for option: "+key);
            if(options.put(key,args[++i])!=null)throw new IllegalArgumentException("Duplicate option: "+key);
        }
        try(SnapshotReader reader=SnapshotReader.open(Path.of(args[0]))) {
            var data=reader.callTracer();if(data==null)throw new IllegalArgumentException("Snapshot does not contain Call Tracer data");CallTracerIndex index=new CallTracerIndex(data);Object result;
            if(flags.contains("--status"))result=index.status();else if(options.containsKey("--event")){result=index.detail(Long.parseLong(options.get("--event")));if(result==null)throw new IllegalArgumentException("Call Tracer event was not retained or does not exist");}
            else result=index.page(new CallTracerIndex.Filter(Long.parseLong(options.getOrDefault("--after","0")),Integer.parseInt(options.getOrDefault("--limit","100")),
                options.containsKey("--thread")?Long.valueOf(options.get("--thread")):null,options.containsKey("--method")?Integer.valueOf(options.get("--method")):null,
                options.get("--class"),options.get("--package"),Long.parseLong(options.getOrDefault("--from","0")),Long.parseLong(options.getOrDefault("--to",Long.toString(Long.MAX_VALUE))),options.getOrDefault("--sort","sequence"),options.getOrDefault("--direction","asc")));
            String json=CallTracerIndex.json(result)+"\n";if(options.containsKey("--output"))Files.writeString(Path.of(options.get("--output")),json);else System.out.print(json);
        }
    }
}
