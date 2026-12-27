import io.grpc.*;
import io.grpc.netty.shaded.io.grpc.netty.*;
import io.grpc.stub.*;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;

/** Client response callback throws an exception; probe should still record one EXCEPTION when tracing is disabled. */
public final class GrpcProbeExceptionDemo {
    private static final MethodDescriptor.Marshaller<String> STRINGS=new MethodDescriptor.Marshaller<>() {
        public InputStream stream(String value) {return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));}
        public String parse(InputStream value) {try{return new String(value.readAllBytes(),StandardCharsets.UTF_8);}catch(IOException error){throw new UncheckedIOException(error);}}
    };
    public static void main(String[] args) throws Exception {
        int port=Integer.parseInt(args[0]);
        var method=MethodDescriptor.<String,String>newBuilder().setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName("e3.ExceptionService/CallbackFailure").setRequestMarshaller(STRINGS).setResponseMarshaller(STRINGS).build();
        var service=ServerServiceDefinition.builder("e3.ExceptionService").addMethod(method,ServerCalls.asyncUnaryCall(
                (String request,StreamObserver<String> response)->{response.onNext("response");response.onCompleted();})).build();
        var server=NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1",port)).addService(service).build().start();
        var channel=NettyChannelBuilder.forAddress("127.0.0.1",port).usePlaintext().build();
        var done=new CountDownLatch(1);
        try {
            ClientCalls.asyncUnaryCall(channel.newCall(method,CallOptions.DEFAULT.withDeadlineAfter(5,TimeUnit.SECONDS)),"request",new StreamObserver<>() {
                public void onNext(String value) {throw new IllegalStateException("fixture callback failure");}
                public void onError(Throwable error) {done.countDown();}
                public void onCompleted() {done.countDown();}
            });
            if(!done.await(8,TimeUnit.SECONDS)) throw new AssertionError("callback failure terminal timeout");
            System.out.println("CHECK grpc callbackFailure=1 trace=false");
        } finally {
            channel.shutdownNow();channel.awaitTermination(5,TimeUnit.SECONDS);
            server.shutdownNow();server.awaitTermination(5,TimeUnit.SECONDS);
        }
    }
}
