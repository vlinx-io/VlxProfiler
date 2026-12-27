import io.grpc.*;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.*;
import java.net.InetSocketAddress;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/** Real loopback RPC matrix: 5 call shapes across OK, business error, pre-response failure, cancellation, and concurrency isolation. */
public final class GrpcProbeMatrixDemo {
    private static final MethodDescriptor.Marshaller<String> TEXT=new MethodDescriptor.Marshaller<String>() {
        public InputStream stream(String v) { return new ByteArrayInputStream(v.getBytes(StandardCharsets.UTF_8)); }
        public String parse(InputStream in) { try { return new String(in.readAllBytes(),StandardCharsets.UTF_8); } catch(IOException e) { throw new UncheckedIOException(e); } }
    };
    private static MethodDescriptor<String,String> method(String shape,String scenario) {
        MethodDescriptor.MethodType type=shape.equals("Unary")?MethodDescriptor.MethodType.UNARY:
                shape.equals("Server")?MethodDescriptor.MethodType.SERVER_STREAMING:
                shape.equals("Client")?MethodDescriptor.MethodType.CLIENT_STREAMING:MethodDescriptor.MethodType.BIDI_STREAMING;
        return MethodDescriptor.<String,String>newBuilder(TEXT,TEXT).setFullMethodName("e3.Probe/"+shape+"_"+scenario).setType(type).build();
    }
    public static void main(String[] args) throws Exception {
        if(args.length!=1) throw new IllegalArgumentException("configured port required");
        int port=Integer.parseInt(args[0]);
        ServerServiceDefinition.Builder service=ServerServiceDefinition.builder("e3.Probe");
        for(String shape:new String[]{"Unary","Server","Client","Bidi"}) for(String scenario:new String[]{"OK","ERROR","FAIL","CANCEL"}) {
            MethodDescriptor<String,String> method=method(shape,scenario);
            if(shape.equals("Unary")||shape.equals("Server")) {
                ServerCalls.UnaryMethod<String,String> unary=(request,out)->respond(out,shape,scenario);
                if(shape.equals("Unary")) service.addMethod(method,ServerCalls.asyncUnaryCall(unary));
                else service.addMethod(method,ServerCalls.asyncServerStreamingCall((request,out)->respond(out,shape,scenario)));
            } else {
                ServerCalls.ClientStreamingMethod<String,String> client=out->requestObserver(out,shape,scenario);
                if(shape.equals("Client")) service.addMethod(method,ServerCalls.asyncClientStreamingCall(client));
                else service.addMethod(method,ServerCalls.asyncBidiStreamingCall(out->requestObserver(out,shape,scenario)));
            }
        }
        Server server=NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1",port)).addService(service.build()).build().start();
        ManagedChannel channel=ManagedChannelBuilder.forAddress("127.0.0.1",port).usePlaintext().build();
        try {
            for(String scenario:new String[]{"OK","ERROR","FAIL","CANCEL"}) {
                for(String shape:new String[]{"Unary","Server","Client","Bidi"}) run(channel,shape,scenario,false);
                run(channel,"Server",scenario,true);
            }
            ExecutorService workers=Executors.newFixedThreadPool(6);
            try {
                List<Future<?>> work=new ArrayList<>();
                for(int i=0;i<24;i++) { final String shape=new String[]{"Unary","Server","Client","Bidi"}[i%4];
                    work.add(workers.submit(()->{ try { run(channel,shape,"OK",false); } catch(Exception e) { throw new CompletionException(e); } }));
                }
                for(Future<?> f:work) f.get(15,TimeUnit.SECONDS);
            } finally { workers.shutdownNow(); }
        } finally { channel.shutdownNow().awaitTermination(5,TimeUnit.SECONDS); server.shutdownNow().awaitTermination(5,TimeUnit.SECONDS); }
        System.out.println("CHECK grpc calls=44 shapes=5 scenarios=4 concurrent=24");
    }
    private static void respond(StreamObserver<String> out,String shape,String scenario) {
        if(scenario.equals("CANCEL")) return;
        if(scenario.equals("FAIL")) { out.onError(Status.UNAVAILABLE.asRuntimeException()); return; }
        if(!scenario.equals("ERROR") || shape.equals("Server")) {
            for(int i=0;i<(shape.equals("Server")?3:1);i++) out.onNext("response-"+i);
        }
        if(scenario.equals("ERROR")) out.onError(Status.INVALID_ARGUMENT.asRuntimeException()); else out.onCompleted();
    }
    private static StreamObserver<String> requestObserver(StreamObserver<String> out,String shape,String scenario) {
        return new StreamObserver<String>() {
            public void onNext(String value) { if(shape.equals("Bidi") && !scenario.equals("FAIL") && !scenario.equals("CANCEL")) out.onNext(value); }
            public void onError(Throwable error) { }
            public void onCompleted() {
                if(shape.equals("Client")) respond(out,shape,scenario);
                else if(scenario.equals("CANCEL")) { }
                else if(scenario.equals("FAIL")) out.onError(Status.UNAVAILABLE.asRuntimeException());
                else if(scenario.equals("ERROR")) out.onError(Status.INVALID_ARGUMENT.asRuntimeException());
                else out.onCompleted();
            }
        };
    }
    private static void run(ManagedChannel channel,String shape,String scenario,boolean blocking) throws Exception {
        MethodDescriptor<String,String> method=method(shape,scenario);
        ClientCall<String,String> call=channel.newCall(method,CallOptions.DEFAULT.withDeadlineAfter(10,TimeUnit.SECONDS));
        int expectedStatus=scenario.equals("OK")?0:scenario.equals("ERROR")?3:scenario.equals("FAIL")?14:1;
        if(blocking) {
            Iterator<String> stream=ClientCalls.blockingServerStreamingCall(call,"request");
            if(scenario.equals("CANCEL")) call.cancel("matrix cancellation",null);
            int code=0;
            try { while(stream.hasNext()) stream.next(); } catch(StatusRuntimeException e) { code=e.getStatus().getCode().value(); }
            if(code!=expectedStatus) throw new AssertionError("blocking status="+code+" expected="+expectedStatus);
            return;
        }
        CountDownLatch done=new CountDownLatch(1); int[] status={-1};
        StreamObserver<String> observer=new StreamObserver<String>() {
            public void onNext(String value) { }
            public void onError(Throwable error) { status[0]=Status.fromThrowable(error).getCode().value(); done.countDown(); }
            public void onCompleted() { status[0]=0; done.countDown(); }
        };
        if(shape.equals("Unary")) ClientCalls.asyncUnaryCall(call,"request",observer);
        else if(shape.equals("Server")) ClientCalls.asyncServerStreamingCall(call,"request",observer);
        else {
            StreamObserver<String> sender=shape.equals("Client")?ClientCalls.asyncClientStreamingCall(call,observer):ClientCalls.asyncBidiStreamingCall(call,observer);
            for(int i=0;i<4;i++) sender.onNext("request-"+i);
            sender.onCompleted();
        }
        if(scenario.equals("CANCEL")) call.cancel("matrix cancellation",null);
        if(!done.await(12,TimeUnit.SECONDS)) throw new AssertionError("RPC timeout");
        if(status[0]!=expectedStatus) throw new AssertionError(shape+"_"+scenario+" status="+status[0]);
    }
}
