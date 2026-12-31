package io.vlinx.profiler.cli;

import io.vlinx.profiler.engine.ProbeDetailsIndex;
import io.vlinx.profiler.protocol.ProbeDetailsData;
import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.SnapshotReader;
import java.nio.file.*;
import java.util.*;

/** Offline probe details query, filtering, and analysis command, dispatched by {@link VlxCli}. */
public final class ProbeDetailsCommand {
    private ProbeDetailsCommand() { }
    public static void run(String[] args) throws Exception {
        if(args.length<1)throw new IllegalArgumentException("Usage: vprof probe-details <snapshot> [--kind grpc|class-loading] [--status | --event <seq> | --analysis] [--after <seq>] [--limit 1..1000] [--method <substring>] [--class-prefix <prefix>] [--loader <id>] [--side client|server] [--status-code <code>] [--outcome LOADED|CACHE_HIT|FAILED] [--from <nanos>] [--to <nanos>] [--output <path>]");
        Map<String,String> options=new LinkedHashMap<>();Set<String> flags=new HashSet<>();
        Set<String> values=Set.of("--kind","--event","--after","--limit","--method","--class-prefix","--loader","--side","--status-code","--outcome","--from","--to","--output");
        for(int i=1;i<args.length;i++) {String key=args[i];if(Set.of("--status","--analysis").contains(key)){if(!flags.add(key))throw new IllegalArgumentException("Duplicate option: "+key);continue;}
            if(!values.contains(key)||i+1>=args.length)throw new IllegalArgumentException("Unknown or missing-value option: "+key);
            if(options.put(key,args[++i])!=null)throw new IllegalArgumentException("Duplicate option: "+key);
        }
        if(flags.size()+(options.containsKey("--event")?1:0)>1)throw new IllegalArgumentException("Only one of --status, --analysis, or --event may be specified");
        try(SnapshotReader reader=SnapshotReader.open(Path.of(args[0]))) {
            byte[] payload=reader.cpuRecording(VlxFormat.SECTION_PROBE_DETAILS);if(payload==null)throw new IllegalArgumentException("Snapshot contains no probe details data");
            ProbeDetailsIndex index=new ProbeDetailsIndex(ProbeDetailsData.decode(payload));String kind=options.getOrDefault("--kind","grpc");Object result;
            if(flags.contains("--status"))result=index.status();else if(options.containsKey("--event")) {long seq=Long.parseLong(options.get("--event"));if(seq<1)throw new IllegalArgumentException("Event sequence number must be a positive integer");result=index.detail(kind,seq);if(result==null)throw new IllegalArgumentException("Event was not retained or does not exist");}
            else {
                var filter=new ProbeDetailsIndex.Filter(Long.parseLong(options.getOrDefault("--after","0")),Integer.parseInt(options.getOrDefault("--limit","100")),options.get("--method"),options.get("--class-prefix"),
                    options.containsKey("--loader")?Long.valueOf(options.get("--loader")):null,options.get("--side"),options.containsKey("--status-code")?Integer.valueOf(options.get("--status-code")):null,options.get("--outcome"),
                    Long.parseLong(options.getOrDefault("--from",Long.toString(Long.MIN_VALUE))),Long.parseLong(options.getOrDefault("--to",Long.toString(Long.MAX_VALUE))));
                result=flags.contains("--analysis")?index.analysis(kind,filter):index.page(kind,filter);
            }
            String json=ProbeDetailsIndex.json(result)+"\n";if(options.containsKey("--output"))Files.writeString(Path.of(options.get("--output")),json);else System.out.print(json);
        }
    }
}
