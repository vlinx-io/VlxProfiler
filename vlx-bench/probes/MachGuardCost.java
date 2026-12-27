/**
 * Probe: measure how much overhead the macOS Mach exception guard adds to faults
 * that do not belong to our agent.
 *
 * <p>The guard installs a thread-level exception port on every thread, so **every**
 * EXC_BAD_ACCESS in the process first detours through our exception server thread
 * to verify that it is not ours before being forwarded. Because the JVM itself relies
 * on hardware faults for implicit null checks, safepoint polling, and stack-overflow
 * detection, that round-trip is the fixed cost of keeping the guard active.
 *
 * <p>Stack overflow is the easiest fault to count: each thrown StackOverflowError
 * corresponds to hitting the stack guard page once, i.e., one EXC_BAD_ACCESS.
 * This probe repeatedly recurses until overflow and reports microseconds per overflow.
 *
 * <p>Usage:
 * <pre>
 *   javac -d /tmp/probe MachGuardCost.java
 *   java -cp /tmp/probe MachGuardCost [rounds]                      # without agent
 *   java -agentpath:...=cpu=true -cp /tmp/probe MachGuardCost       # with agent, guard enabled
 *   VLX_MACH_GUARD=0 java -agentpath:... -cp /tmp/probe MachGuardCost  # guard disabled
 * </pre>
 *
 * <p>Run each of the three configurations several times before comparing. Recursion
 * depth changes under JIT compilation, so warmup runs execute before timing starts.
 */
public class MachGuardCost {

    private static int sink;

    private static int burn(int depth) {
        if (depth > 100_000_000) return depth;
        return burn(depth + 1) + 1;
    }

    private static long round(int overflows) {
        long start = System.nanoTime();
        for (int i = 0; i < overflows; i++) {
            try {
                sink += burn(0);
            } catch (StackOverflowError e) {
                sink++;
            }
        }
        return System.nanoTime() - start;
    }

    public static void main(String[] args) {
        int rounds = args.length > 0 ? Integer.parseInt(args[0]) : 8;
        int overflows = args.length > 1 ? Integer.parseInt(args[1]) : 200;

        // Warm up so JIT compilation of the recursive method finishes before timing.
        round(overflows);

        long best = Long.MAX_VALUE;
        long total = 0;
        for (int r = 0; r < rounds; r++) {
            long nanos = round(overflows);
            total += nanos;
            if (nanos < best) best = nanos;
            System.out.printf("Round %d: %d stack overflows, %.1f ms, %.1f us avg per overflow%n",
                    r + 1, overflows, nanos / 1e6, nanos / 1000.0 / overflows);
        }
        System.out.printf("Fastest round avg: %.1f us/overflow, overall avg: %.1f us/overflow%n",
                best / 1000.0 / overflows, total / 1000.0 / overflows / rounds);
    }
}
