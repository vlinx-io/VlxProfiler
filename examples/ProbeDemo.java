import io.vlinx.profiler.agent.probe.ProbeRuntime;
import org.h2.FakeStatement;

/** Verifies that bytecode instrumentation is active by invoking instrumented methods and checking runtime event counts. */
public class ProbeDemo {
    public static void main(String[] args) throws Exception {
        FakeStatement stmt = new FakeStatement();

        // Execute once while recording is off to verify no events are recorded prematurely.
        stmt.execute("select 1");
        System.out.println("Events while recording disabled: " + ProbeRuntime.eventCount() + " (expected 0)");

        ProbeRuntime.setRecording(true);
        for (int i = 0; i < 100; i++) {
            stmt.execute("select * from users where id = " + i);
            stmt.executeUpdate("update users set name = 'x' where id = " + i);
        }
        // describe() is not intercepted by the probe and must not emit events.
        for (int i = 0; i < 50; i++) {
            stmt.describe();
        }

        long count = ProbeRuntime.eventCount();
        System.out.println("Events after recording enabled: " + count + " (expected 200)");
        System.out.println("Total duration: " + ProbeRuntime.totalNanos() / 1_000_000 + " ms");

        if (count != 200) {
            System.out.println("Unexpected event count");
            System.exit(1);
        }
        System.out.println("Instrumentation check passed");
    }
}
