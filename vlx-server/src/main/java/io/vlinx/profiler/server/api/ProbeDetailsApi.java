package io.vlinx.profiler.server.api;

import io.vlinx.profiler.engine.ProbeDetailsIndex;
import io.vlinx.profiler.protocol.ProbeDetailsData;
import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.protocol.WireProtocol;
import io.vlinx.profiler.server.http.*;
import io.vlinx.profiler.server.json.JsonParser;
import io.vlinx.profiler.server.live.LiveSession;
import io.vlinx.profiler.server.session.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Dedicated endpoints for gRPC and class-loading probe details, sharing the same payload and analyzer across live and snapshot sessions. */
public final class ProbeDetailsApi {
    private final SessionManager sessions;
    public ProbeDetailsApi(SessionManager sessions) { this.sessions=sessions; }
    public void register(Router router) {
        String base="/api/sessions/{id}/probes/details";
        router.get(base+"/status",this::status);
        for(String kind:List.of("grpc","class-loading")) {
            router.get(base+"/"+kind,r->events(r,kind));router.get(base+"/"+kind+"/analysis",r->analysis(r,kind));
            router.get(base+"/"+kind+"/{sequence}",r->detail(r,kind));
            for(String action:List.of("start","stop","clear","config")) router.post(base+"/"+kind+"/"+action,r->control(r,kind,action));
        }
    }
    private ProbeDetailsData data(Session session) {
        if(session instanceof LiveSession live) {byte[] p=live.data().cpuRecording(VlxFormat.SECTION_PROBE_DETAILS);return p==null?null:ProbeDetailsData.decode(p);}
        synchronized(session.lock()) {byte[] p=session.reader().cpuRecording(VlxFormat.SECTION_PROBE_DETAILS);return p==null?null:ProbeDetailsData.decode(p);}
    }
    private static HttpResponse json(Object value) {return HttpResponse.json(200,ProbeDetailsIndex.json(value).getBytes(StandardCharsets.UTF_8));}
    private HttpResponse status(HttpRequest request) {
        Session session=sessions.require(request.pathParam("id"));ProbeDetailsData d=data(session);
        Map<String,Object> value=d==null?new LinkedHashMap<>(Map.of("version",1,"available",false,"reason","no-probe-details-data")):new ProbeDetailsIndex(d).status();
        value.put("readOnly",!session.isLive());value.put("connected",session instanceof LiveSession live&&live.isConnected());return json(value);
    }
    private ProbeDetailsIndex require(HttpRequest request,String kind) {
        ProbeDetailsData d=data(sessions.require(request.pathParam("id")));if(d==null)throw new HttpException(409,"Session does not contain probe details capability or recorded data");
        ProbeDetailsIndex index=new ProbeDetailsIndex(d);long generation=request.queryLong("generation",index.generation(kind));
        if(generation!=index.generation(kind))throw new HttpException(409,"Recording generation changed; refresh status and cursor");return index;
    }
    private static ProbeDetailsIndex.Filter filter(HttpRequest r) {
        try {return new ProbeDetailsIndex.Filter(r.queryLong("after",0),r.queryInt("limit",100),r.query("method"),r.query("classPrefix"),
            r.query("loader")==null?null:r.queryLong("loader",0),r.query("side"),r.query("status")==null?null:r.queryInt("status",0),r.query("outcome"),
            r.queryLong("from",Long.MIN_VALUE),r.queryLong("to",Long.MAX_VALUE));}
        catch(IllegalArgumentException e){throw HttpException.badRequest("Probe details query parameter out of range");}
    }
    private HttpResponse events(HttpRequest r,String kind) {return json(require(r,kind).page(kind,filter(r)));}
    private HttpResponse analysis(HttpRequest r,String kind) {return json(require(r,kind).analysis(kind,filter(r)));}
    private HttpResponse detail(HttpRequest r,String kind) {
        ProbeDetailsIndex index=require(r,kind);long seq;
        try {seq=Long.parseLong(r.pathParam("sequence"));if(seq<1)throw new NumberFormatException();}catch(NumberFormatException e){throw HttpException.badRequest("Event sequence must be a positive integer");}
        Map<String,Object> result=index.detail(kind,seq);if(result==null)throw HttpException.notFound("Event was not retained or does not exist");return json(result);
    }
    private HttpResponse control(HttpRequest r,String kind,String action) {
        Session s=sessions.require(r.pathParam("id"));if(!(s instanceof LiveSession live)||!live.isConnected())throw new HttpException(409,"Cannot control recording on a read-only snapshot or disconnected session");
        if(data(s)==null)throw new HttpException(409,"Agent does not support probe details; use a matching agent JAR and native library");
        Map<String,Object> body=r.bodyText().isBlank()?Map.of():JsonParser.parseObject(r.bodyText());
        StringBuilder argument=new StringBuilder("kind=").append(kind).append("\naction=").append(action).append('\n');
        if(kind.equals("grpc") && (action.equals("config")||!body.isEmpty()))throw HttpException.badRequest("gRPC details only support start, stop, and clear after stop; no configuration options are supported");
        if(!action.equals("start")&&!action.equals("config")&&!body.isEmpty())throw HttpException.badRequest("Stop and clear actions do not accept configuration options");
        for(var entry:body.entrySet()) {
            String key=entry.getKey();Object value=entry.getValue();
            if(key.equals("maxEvents")) {if(!(value instanceof Long n)||n<1||n>ProbeDetailsData.MAX_CLASS_EVENTS)throw HttpException.badRequest("maxEvents must be an integer in 1..100000");}
            else if(key.equals("classPrefix")) {if(!(value instanceof String text)||text.length()>512||text.contains("\n")||text.contains("\r"))throw HttpException.badRequest("Invalid classPrefix");}
            else throw HttpException.badRequest("Unknown class-loading configuration field");
            argument.append(key).append('=').append(value).append('\n');
        }
        int command=switch(action) {
            case "start"->WireProtocol.CMD_START_PROBE_DETAILS;
            case "stop"->WireProtocol.CMD_STOP_PROBE_DETAILS;
            case "clear"->WireProtocol.CMD_CLEAR_PROBE_DETAILS;
            case "config"->WireProtocol.CMD_CONFIGURE_PROBE_DETAILS;
            default->throw new IllegalArgumentException("unknown action");
        };
        String reply=live.sendCommandAwait(command,argument.toString(),5000);
        if(reply.startsWith("ERROR:"))throw new HttpException(409,reply.substring(6));
        return json(Map.of("ok",true,"reply",reply));
    }
}
