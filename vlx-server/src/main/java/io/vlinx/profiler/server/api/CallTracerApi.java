package io.vlinx.profiler.server.api;

import io.vlinx.profiler.engine.CallTracerIndex;
import io.vlinx.profiler.protocol.CallTracerData;
import io.vlinx.profiler.server.http.*;
import io.vlinx.profiler.server.json.JsonParser;
import io.vlinx.profiler.server.live.LiveSession;
import io.vlinx.profiler.server.session.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Per-invocation Call Tracer query and control endpoints, sharing server request IDs and access logs. */
public final class CallTracerApi {
    private final SessionManager sessions;
    public CallTracerApi(SessionManager sessions) { this.sessions=sessions; }
    public void register(Router router) {
        String base="/api/sessions/{id}/cpu/call-tracer";
        router.get(base+"/status",this::status);router.get(base+"/events",this::events);router.get(base+"/events/{sequence}",this::detail);
        router.post(base+"/start",r->control(r,24));router.post(base+"/stop",r->control(r,25));router.post(base+"/clear",r->control(r,26));router.post(base+"/config",r->control(r,27));
    }
    private CallTracerData data(Session s) {
        if(s instanceof LiveSession live) {byte[] p=live.data().cpuRecording(27);return p==null?null:CallTracerData.decode(p);}
        synchronized(s.lock()) { return s.reader().callTracer(); }
    }
    private static HttpResponse json(Object v) {return HttpResponse.json(200,CallTracerIndex.json(v).getBytes(StandardCharsets.UTF_8));}
    private HttpResponse status(HttpRequest r) {
        Session s=sessions.require(r.pathParam("id"));CallTracerData d=data(s);
        Map<String,Object> status=d==null?new LinkedHashMap<>(Map.of("version",1,"available",false,"reason","no-call-tracer-data")):new CallTracerIndex(d).status();
        boolean connected=s instanceof LiveSession live && live.isConnected();
        status.put("readOnly",!connected);status.put("connected",connected);status.put("canControl",d!=null && connected);
        status.put("invalidFrames",Long.toString(s instanceof LiveSession live?live.data().cpuRecordingInvalidFrames(27):s.reader().meta().getLong("cpuRecording.section27.invalidFrames",0)));
        status.put("state",d==null?"unavailable":s.isLive() && !connected?"disconnected":!s.isLive()?"read-only":d.recording?"recording":"stopped");
        status.put("configurationOptions",CallTracerIndex.configurationOptions());return json(status);
    }
    private CallTracerIndex require(HttpRequest r) {
        CallTracerData d=data(sessions.require(r.pathParam("id")));if(d==null)throw new HttpException(409,"Session does not have Call Tracer capability or recorded data");
        long g=r.queryLong("generation",d.generation);if(g!=d.generation)throw new HttpException(409,"Recording generation changed; refresh status and cursor");if(r.queryLong("windowSequence",d.lastSequence)!=d.lastSequence)throw new HttpException(409,"Recording window changed; restart query from the first page");return new CallTracerIndex(d);
    }
    private HttpResponse events(HttpRequest r) {
        CallTracerIndex index=require(r);
        try {return json(index.page(new CallTracerIndex.Filter(r.queryLong("after",0),r.queryInt("limit",100),
            r.query("thread")==null?null:r.queryLong("thread",0),r.query("method")==null?null:r.queryInt("method",-1),
            r.query("class"),r.query("package"),r.queryLong("from",0),r.queryLong("to",Long.MAX_VALUE),r.query("sort","sequence"),r.query("direction","asc"))));}
        catch(IllegalArgumentException e){throw HttpException.badRequest("Call Tracer query parameter out of range");}
    }
    private HttpResponse detail(HttpRequest r) {
        CallTracerIndex index=require(r);long seq;
        try {seq=Long.parseLong(r.pathParam("sequence"));if(seq<1)throw new NumberFormatException();}catch(NumberFormatException e){throw HttpException.badRequest("Event sequence must be a positive integer");}
        Map<String,Object> result=index.detail(seq);if(result==null)throw HttpException.notFound("Event was not retained or does not exist");return json(result);
    }
    private HttpResponse control(HttpRequest r,int command) {
        Session s=sessions.require(r.pathParam("id"));if(!(s instanceof LiveSession live) || !live.isConnected())throw new HttpException(409,"Cannot control recording on a read-only snapshot or disconnected session");
        if(data(s)==null)throw new HttpException(409,"Instrumentation is not enabled or agent does not support Call Tracer; use matching JAR/native binaries with mode=instrument");
        String arg="";
        if(command==27) {
            Map<String,Object> body=JsonParser.parseObject(r.bodyText());StringBuilder text=new StringBuilder();
            for(var e:body.entrySet()) {
                String key=e.getKey();Object value=e.getValue();
                if(!Set.of("maxEvents","maxBytes","maxDepth","maxThreads","classFilter","methodFilter").contains(key))throw HttpException.badRequest("Unknown configuration field");
                if(key.endsWith("Filter")) {if(!(value instanceof String) || ((String)value).length()>CallTracerData.MAX_FILTER || ((String)value).contains("\n") || ((String)value).contains("\r"))throw HttpException.badRequest("Invalid filter pattern");}
                else {
                    if(!(value instanceof Long))throw HttpException.badRequest("Capacity option must be an integer");
                    Map<?,?> bounds=(Map<?,?>)CallTracerIndex.configurationOptions().get(key);long n=(Long)value;
                    if(n<((Number)bounds.get("min")).longValue() || n>((Number)bounds.get("max")).longValue())throw HttpException.badRequest("Capacity option out of range");
                }
                text.append(key).append('=').append(value).append('\n');
            }
            arg=text.toString();
        }
        String reply=live.sendCommandAwait(command,arg,5000);
        if(reply.startsWith("ERROR:"))throw new HttpException(409,reply.substring(6));return json(Map.of("ok",true,"reply",reply));
    }
}
