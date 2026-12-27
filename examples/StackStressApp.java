import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongUnaryOperator;

/**
 * Stress workload designed specifically to exercise stack unwinding and crash-guard signal
 * chaining.
 *
 * <p>Whereas {@code DemoApp} simulates typical CPU/allocation bottlenecks, this workload creates
 * transitional stack states where {@code AsyncGetCallTrace} is most likely to fail mid-walk. It
 * also acts as a negative test for the agent's SIGSEGV crash guard: the JVM routinely relies on
 * SIGSEGV for implicit null checks and stack-overflow guard pages, so if the agent fails to chain
 * non-profiler SIGSEGV signals back to the JVM handler, this workload crashes immediately.
 *
 * <p>Usage: {@code java StackStressApp [seconds] [threads-per-workload]}
 */
public class StackStressApp {

    private static volatile boolean running = true;

    private static final AtomicLong deoptRounds = new AtomicLong();
    private static final AtomicLong lambdaCalls = new AtomicLong();
    private static final AtomicLong reflectCalls = new AtomicLong();
    private static final AtomicLong virtualTasks = new AtomicLong();
    private static final AtomicLong tinyCalls = new AtomicLong();
    private static final AtomicLong stackOverflows = new AtomicLong();
    private static final AtomicLong nullChecks = new AtomicLong();
    private static final AtomicLong hiddenClasses = new AtomicLong();

    public static void main(String[] args) throws Exception {
        int seconds = args.length > 0 ? Integer.parseInt(args[0]) : 60;
        int perKind = args.length > 1 ? Integer.parseInt(args[1]) : 2;

        System.out.println("Stack stress workload starting: " + seconds + "s, " + perKind + " threads per category");
        System.out.println("PID = " + ProcessHandle.current().pid());

        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < perKind; i++) {
            threads.add(daemon("deopt-" + i, StackStressApp::deoptChurn));
            threads.add(daemon("lambda-" + i, StackStressApp::lambdaStorm));
            threads.add(daemon("reflect-" + i, StackStressApp::reflectionStorm));
            threads.add(daemon("tiny-" + i, StackStressApp::tinyFrameStorm));
            threads.add(daemon("deep-" + i, StackStressApp::deepRecursion));
            threads.add(daemon("nullcheck-" + i, StackStressApp::implicitNullChecks));
            threads.add(daemon("vthread-" + i, StackStressApp::virtualThreadStorm));
            threads.add(daemon("hidden-" + i, StackStressApp::hiddenClassChurn));
        }
        threads.forEach(Thread::start);

        long deadline = System.nanoTime() + seconds * 1_000_000_000L;
        long nextReport = System.nanoTime();
        while (System.nanoTime() < deadline) {
            Thread.sleep(200);
            if (System.nanoTime() >= nextReport) {
                nextReport += 30_000_000_000L;
                report(deadline);
            }
        }
        running = false;
        for (Thread t : threads) {
            t.join(5000);
        }
        System.out.println("Done.");
        report(deadline);
    }

    private static void report(long deadline) {
        long left = Math.max(0, (deadline - System.nanoTime()) / 1_000_000_000L);
        System.out.printf(
                "[%4ds left] deopt=%d, lambda=%d, reflect=%d, vthread=%d, "
                        + "tiny=%d, stackOverflow=%d, nullCheck=%d, hiddenClass=%d%n",
                left, deoptRounds.get(), lambdaCalls.get(), reflectCalls.get(),
                virtualTasks.get(), tinyCalls.get(), stackOverflows.get(),
                nullChecks.get(), hiddenClasses.get());
    }

    private static Thread daemon(String name, Runnable body) {
        Thread t = new Thread(body, name);
        t.setDaemon(true);
        return t;
    }

    // ---------------- 1. Repeated Deoptimization ----------------
    //
    // The JIT specializes monomorphic/bimorphic call sites and inlines them. Introducing new
    // receiver types invalidates those assumptions and forces on-stack replacement from compiled
    // frames back to interpreted frames; sampling mid-deoptimization stresses frame unwinding.

    interface Shape {
        long area(long side);
    }

    static final class Square implements Shape {
        public long area(long side) { return side * side; }
    }

    static final class Circle implements Shape {
        public long area(long side) { return side * side * 3; }
    }

    static final class Triangle implements Shape {
        public long area(long side) { return side * side / 2; }
    }

    static final class Pentagon implements Shape {
        public long area(long side) { return side * side * 5 / 3; }
    }

    private static long sumAreas(Shape shape, int rounds) {
        long total = 0;
        for (int i = 0; i < rounds; i++) {
            total += shape.area(i);
        }
        return total;
    }

    private static void deoptChurn() {
        Shape[] shapes = {new Square(), new Circle(), new Triangle(), new Pentagon()};
        long sink = 0;
        while (running) {
            // Warm up with a single receiver so the JIT compiles and inlines it.
            sink += sumAreas(shapes[0], 60_000);
            // Switch receiver types to invalidate the compiled specialization.
            for (int i = 1; i < shapes.length; i++) {
                sink += sumAreas(shapes[i], 3_000);
            }
            deoptRounds.incrementAndGet();
        }
        consume(sink);
    }

    // ---------------- 2. Lambdas and Method Handles ----------------
    //
    // Capturing lambdas execute through hidden classes and internal MethodHandle adapter frames
    // (LambdaForm / Invokers) that require special handling during stack walking.

    private static void lambdaStorm() {
        long sink = 0;
        while (running) {
            long seed = ThreadLocalRandom.current().nextLong(1, 1000);
            // Capture a fresh variable on every iteration so the JVM cannot reuse a singleton lambda.
            LongUnaryOperator step1 = x -> x * seed + 1;
            LongUnaryOperator step2 = x -> x ^ (x >>> 7);
            LongUnaryOperator step3 = step1.andThen(step2)::applyAsLong;
            for (int i = 0; i < 2_000; i++) {
                sink += step3.applyAsLong(i);
            }
            lambdaCalls.addAndGet(2_000);
        }
        consume(sink);
    }

    // ---------------- 3. Reflection Invocations ----------------
    //
    // Reflective calls interleave generated accessor/invoker stubs and transitional frames
    // between caller and callee.

    public static long reflectTarget(long value) {
        return value * 31 + 7;
    }

    private static void reflectionStorm() {
        try {
            Method method = StackStressApp.class.getMethod("reflectTarget", long.class);
            method.setAccessible(true);
            long sink = 0;
            while (running) {
                for (int i = 0; i < 2_000; i++) {
                    sink += (Long) method.invoke(null, (long) i);
                }
                reflectCalls.addAndGet(2_000);
            }
            consume(sink);
        } catch (Exception e) {
            System.out.println("Reflection workload exited: " + e);
        }
    }

    // ---------------- 4. Virtual Threads ----------------
    //
    // On JDK 21, parking a virtual thread copies its stack frames from the carrier stack into a
    // heap-allocated continuation chunk and restores them on resume; sampling during mount/unmount
    // exercises continuation boundary unwinding.

    private static void virtualThreadStorm() {
        while (running) {
            List<Thread> batch = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                final int depth = 4 + (i % 12);
                batch.add(Thread.ofVirtual().unstarted(() -> {
                    virtualNest(depth);
                    virtualTasks.incrementAndGet();
                }));
            }
            batch.forEach(Thread::start);
            for (Thread t : batch) {
                try {
                    t.join();
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    // Park at every recursion level to vary the depth of mounted/unmounted continuation frames.
    private static void virtualNest(int depth) {
        if (depth <= 0) {
            Thread.yield();
            return;
        }
        try {
            Thread.sleep(1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        virtualNest(depth - 1);
    }

    // ---------------- 5. Deep Chains of Tiny Inlined Methods ----------------
    //
    // Trivial methods are aggressively inlined by the JIT so a single physical stack frame maps to
    // many logical Java frames via compiled debug metadata.

    private static long t0(long x) { return x + 1; }
    private static long t1(long x) { return t0(x) ^ 3; }
    private static long t2(long x) { return t1(x) + 5; }
    private static long t3(long x) { return t2(x) ^ 7; }
    private static long t4(long x) { return t3(x) + 11; }
    private static long t5(long x) { return t4(x) ^ 13; }
    private static long t6(long x) { return t5(x) + 17; }
    private static long t7(long x) { return t6(x) ^ 19; }
    private static long t8(long x) { return t7(x) + 23; }
    private static long t9(long x) { return t8(x) ^ 29; }

    private static void tinyFrameStorm() {
        long sink = 0;
        while (running) {
            for (int i = 0; i < 200_000; i++) {
                sink += t9(i);
            }
            tinyCalls.addAndGet(200_000);
        }
        consume(sink);
    }

    // ---------------- 6. Stack Overflow Guard Pages ----------------
    //
    // The JVM detects stack overflow by tripping stack guard pages via SIGSEGV and translating the
    // fault into StackOverflowError. If the agent's SIGSEGV handler fails to chain the signal back
    // to the JVM, the process crashes immediately instead of throwing StackOverflowError.

    private static int burnStack(int depth) {
        if (depth > 2_000_000) return depth;
        return burnStack(depth + 1) + 1;
    }

    private static void deepRecursion() {
        while (running) {
            try {
                burnStack(0);
            } catch (StackOverflowError e) {
                stackOverflows.incrementAndGet();
            }
            try {
                Thread.sleep(2);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    // ---------------- 7. Implicit Null Checks ----------------
    //
    // JIT-compiled field loads omit explicit null checks and rely on hardware SIGSEGV traps
    // translated by the JVM into NullPointerException.

    static final class Box {
        long value;
        Box(long value) { this.value = value; }
    }

    private static long readBox(Box box) {
        return box.value;
    }

    private static void implicitNullChecks() {
        Box real = new Box(42);
        long sink = 0;
        while (running) {
            for (int i = 0; i < 20_000; i++) {
                // Supply non-null most of the time so the JIT uses an implicit null check, then trap periodically.
                Box box = (i % 997 == 0) ? null : real;
                try {
                    sink += readBox(box);
                } catch (NullPointerException e) {
                    nullChecks.incrementAndGet();
                }
            }
        }
        consume(sink);
    }

    // ---------------- 8. Hidden Class Definition and Unloading ----------------
    //
    // jmethodIDs are allocated lazily and become invalid after class unloading; rapidly defining
    // and discarding hidden classes stresses method-table safety.

    private static void hiddenClassChurn() {
        byte[] template;
        try (var in = StackStressApp.class.getResourceAsStream("StackStressApp$Box.class")) {
            if (in == null) {
                System.out.println("Hidden-class workload exited: template bytecode not found");
                return;
            }
            template = in.readAllBytes();
        } catch (Exception e) {
            System.out.println("Hidden-class workload exited: " + e);
            return;
        }

        while (running) {
            try {
                for (int i = 0; i < 50; i++) {
                    Class<?> hidden = MethodHandles.lookup()
                            .defineHiddenClass(template, true)
                            .lookupClass();
                    // Force jmethodID allocation for the newly defined hidden class.
                    hidden.getDeclaredMethods();
                    hiddenClasses.incrementAndGet();
                }
                Thread.sleep(5);
            } catch (InterruptedException e) {
                return;
            } catch (Throwable e) {
                System.out.println("Hidden-class workload exited: " + e);
                return;
            }
        }
    }

    // Prevent the JIT from dead-code-eliminating the workload loops above.
    private static void consume(long value) {
        if (value == Long.MIN_VALUE) {
            System.out.println("Unreachable: " + value);
        }
    }
}
