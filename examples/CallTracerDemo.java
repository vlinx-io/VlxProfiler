import java.nio.file.*;
import java.util.*;

/** Deterministic target for Call Tracer verification; Work only invokes real methods without synthesizing events. */
public final class CallTracerDemo {
    public static final class Work {
        volatile long sink;
        public int repeated(int n) { sink+=n;return n+1; }
        public long repeated(long n) { sink+=n;return n+1; }
        public int recursive(int n) { return n==0?1:recursive(n-1)+1; }
        public void exceptional() { try { throw new IllegalArgumentException("expected"); } finally { repeated(7); } }
        public void catches() { try { exceptional(); } catch(IllegalArgumentException expected) { sink++; } finally { repeated(9L); } }
        public void hold(Path release) throws Exception { while(!Files.exists(release))Thread.sleep(5); }
    }
    public static void main(String[] args) throws Exception {
        Path dir=Path.of(args[0]);Files.createDirectories(dir);Work work=new Work();Files.writeString(dir.resolve("ready"),"ready");
        int lifetimeSeconds=args.length>1?Integer.parseInt(args[1]):180;
        if(lifetimeSeconds<1||lifetimeSeconds>600)throw new IllegalArgumentException("Lifetime must be between 1 and 600 seconds");
        long deadline=System.nanoTime()+lifetimeSeconds*1_000_000_000L;
        while(System.nanoTime()<deadline && !Files.exists(dir.resolve("exit"))) {
            Path command=dir.resolve("command");if(!Files.exists(command)){Thread.sleep(10);continue;}
            String cmd=Files.readString(command).trim();Files.delete(command);
            if(cmd.equals("full")) {
                for(int i=0;i<10;i++)work.repeated(i);for(int i=0;i<5;i++)work.repeated((long)i);work.recursive(3);work.catches();
                List<Thread> threads=new ArrayList<>();for(int i=0;i<4;i++){Thread t=new Thread(()->{for(int j=0;j<25;j++)work.repeated(j);},"call-tracer-"+i);threads.add(t);t.start();}for(Thread t:threads)t.join();
            } else if(cmd.equals("capacity")) {for(int i=0;i<10000;i++)work.repeated(i);}
            else if(cmd.equals("memory")) {
                List<Long> samples=new ArrayList<>();for(int round=0;round<7;round++){for(int i=0;i<100000;i++)work.repeated(i);System.gc();Thread.sleep(150);Runtime r=Runtime.getRuntime();samples.add(r.totalMemory()-r.freeMemory());}
                Files.writeString(dir.resolve("memory.json"),samples.toString());
            }
            else if(cmd.equals("hold")) {Thread t=new Thread(()->{try{work.hold(dir.resolve("release"));}catch(Exception e){throw new RuntimeException(e);}},"call-tracer-hold");t.start();}
            else if(cmd.equals("bench")) {
                List<Long> samples=new ArrayList<>();for(int warm=0;warm<3;warm++)for(int i=0;i<10000;i++)work.repeated(i);
                for(int round=0;round<9;round++){long start=System.nanoTime();for(int i=0;i<10000;i++)work.repeated(i);samples.add(System.nanoTime()-start);}
                Files.writeString(dir.resolve("bench.json"),samples.toString());
            } else throw new IllegalArgumentException("Unknown workload");
            Files.writeString(dir.resolve("done"),cmd);
        }
        System.out.println("CallTracerDemo exited; business JVM remained responsive");
    }
}
