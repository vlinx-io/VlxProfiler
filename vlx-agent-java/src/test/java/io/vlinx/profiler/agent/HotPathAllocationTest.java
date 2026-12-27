package io.vlinx.profiler.agent;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Bytecode-level zero-allocation audit for instrumentation runtime hot paths.
 *
 * <p>The three hot-path invariants -- no exceptions thrown, no object allocations, and
 * no locking -- cannot be enforced by comments alone. Adding a debug log statement such as
 * {@code log.debug("entered " + name)} inside {@code onEnter} compiles and passes functional
 * tests while allocating a string on every instrumented method call, increasing GC pressure
 * and degrading target throughput in production.
 *
 * <p>This test starts from the entry points invoked directly by instrumented bytecode and
 * traverses the call graph within {@link #REGION}. Each visited method is checked for
 * {@code NEW} / array allocation opcodes, {@code INVOKEDYNAMIC} (string concatenation and
 * capturing lambdas), {@code MONITORENTER} (locking), and {@code ATHROW} (throwing). Calls
 * leaving {@link #REGION} must appear in {@link #ALLOWED_CALLS}, preventing accidental
 * indirection through unreviewed helper classes.
 *
 * <p>Amortized cold-path allocations that are intentionally permitted are listed in
 * {@link #ALLOCATES_ON_PURPOSE} with explicit justification.
 *
 * <p>Keep this test synchronized with section 6 of {@code docs/zero-allocation-audit.md}.
 */
class HotPathAllocationTest {

    // ---- Entry points invoked directly by instrumented bytecode ----
    //
    // Method names and descriptors must match the INVOKESTATIC instructions emitted by the
    // transformers; a dedicated test below cross-checks them against runtime constants.
    private static final String INSTRUMENT_RUNTIME =
            "io/vlinx/profiler/agent/instrument/InstrumentRuntime";
    private static final String BOOT_PROBE_RUNTIME =
            "io/vlinx/profiler/boot/BootProbeRuntime";
    private static final String TRACE_CONTEXT =
            "io/vlinx/profiler/agent/trace/TraceContext";

    private static final String[][] ENTRY_POINTS = {
            // mode=instrument: called on every entry and exit of instrumented methods
            {INSTRUMENT_RUNTIME, "onEnter", "(I)Ljava/lang/Object;"},
            // Entry point for compact classes; even hotter than onEnter because framework
            // and library calls have higher call density and every folded inner call still
            // checks whether it is the boundary entry.
            {INSTRUMENT_RUNTIME, "onEnterCompact", "(I)Ljava/lang/Object;"},
            {INSTRUMENT_RUNTIME, "onExit", "(Ljava/lang/Object;)V"},
            // Bootstrap layer: six hooks injected into JDK classes
            {BOOT_PROBE_RUNTIME, "onEnter", "(IILjava/lang/String;)J"},
            {BOOT_PROBE_RUNTIME, "onEnterObject", "(IILjava/lang/Object;)J"},
            {BOOT_PROBE_RUNTIME, "onEnterAttached", "(IILjava/lang/Object;)J"},
            {BOOT_PROBE_RUNTIME, "onExit", "(IIJZ)V"},
            {BOOT_PROBE_RUNTIME, "onAttachPayload", "(ILjava/lang/Object;Ljava/lang/String;)V"},
            {BOOT_PROBE_RUNTIME, "onAttachPayloadObject",
                    "(ILjava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V"},
            // Request Tracing span exit, invoked on exit of every traced boundary call
            {TRACE_CONTEXT, "exit", "()V"},
    };

    /** Classes traversed during call-graph inspection; calls outside this set must be whitelisted. */
    private static final Set<String> REGION = Set.of(
            INSTRUMENT_RUNTIME,
            INSTRUMENT_RUNTIME + "$ThreadState",
            BOOT_PROBE_RUNTIME,
            TRACE_CONTEXT,
            TRACE_CONTEXT + "$Local");

    /**
     * Permitted external calls formatted as {@code owner#nameDescriptor}.
     *
     * <p>Each entry documents why it satisfies the hot-path invariants.
     */
    private static final Set<String> ALLOWED_CALLS = Set.of(
            // Steady-state thread-local slot lookup. Initial ThreadLocalMap and state
            // creation occurs once per thread on the cold path.
            "java/lang/ThreadLocal#get()Ljava/lang/Object;",
            // JIT intrinsic, zero allocation
            "java/lang/System#nanoTime()J",
            // Lock-free CAS operations
            "java/util/concurrent/atomic/AtomicLong#incrementAndGet()J",
            "java/util/concurrent/atomic/AtomicLong#addAndGet(J)J",
            // Bootstrap bridge handoff to the agent-side ProbeRuntime (audited separately
            // in section 6 of docs/zero-allocation-audit.md)
            "io/vlinx/profiler/boot/BootProbeSink#onEnter(IILjava/lang/String;)J",
            "io/vlinx/profiler/boot/BootProbeSink#onEnterObject(IILjava/lang/Object;)J",
            "io/vlinx/profiler/boot/BootProbeSink#onEnterAttached(IILjava/lang/Object;)J",
            "io/vlinx/profiler/boot/BootProbeSink#onExit(IIJZ)V",
            "io/vlinx/profiler/boot/BootProbeSink#onAttachPayload"
                    + "(ILjava/lang/Object;Ljava/lang/String;)V",
            "io/vlinx/profiler/boot/BootProbeSink#onAttachPayloadObject"
                    + "(ILjava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V",
            // Span handoff to native bridge: all primitive parameters, no JNI local refs or
            // heap allocations (see vlx-agent-native/src/trace_bridge.cpp)
            TRACE_CONTEXT + "$SpanSink#record(JJJJIIIJJ)V");

    /**
     * Methods that intentionally allocate on amortized cold paths; traversal stops at them.
     *
     * <p>Only allocations whose amortized per-call cost converges to zero qualify.
     */
    private static final Map<String, String> ALLOCATES_ON_PURPOSE = Map.of(
            INSTRUMENT_RUNTIME + "$ThreadState#growNodes()V",
            "Doubles the four parallel Call Tree arrays; per-thread Call Trees converge "
                    + "after a few thousand nodes so amortized allocation approaches zero",
            INSTRUMENT_RUNTIME + "$ThreadState#rehash()V",
            "Doubles the open-addressing child lookup table at 50% load factor; "
                    + "converges alongside growNodes");

    // ---- Bytecode scanner ----

    private static final class Insn {
        final String kind;
        final String detail;
        Insn(String kind, String detail) {
            this.kind = kind;
            this.detail = detail;
        }
    }

    private static final class Finding {
        final String where;
        final String what;
        Finding(String where, String what) {
            this.where = where;
            this.what = what;
        }
        @Override public String toString() {
            return where + ": " + what;
        }
    }

    /** Instructions and outgoing calls collected from a single method body. */
    private static final class Scanned {
        final List<Insn> problems = new ArrayList<>();
        final List<String[]> calls = new ArrayList<>();   // {owner, name, desc}
        boolean synchronizedMethod;
        boolean found;
    }

    private static byte[] classBytes(String internalName) {
        try (InputStream in = HotPathAllocationTest.class.getClassLoader()
                .getResourceAsStream(internalName + ".class")) {
            if (in == null) {
                return null;
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read bytecode for " + internalName, e);
        }
    }

    private final Map<String, Map<String, Scanned>> cache = new HashMap<>();

    private Scanned scan(String owner, String name, String desc) {
        Map<String, Scanned> methods = cache.get(owner);
        if (methods == null) {
            methods = new HashMap<>();
            byte[] bytes = classBytes(owner);
            if (bytes != null) {
                readAll(bytes, methods);
            }
            cache.put(owner, methods);
        }
        Scanned s = methods.get(name + desc);
        return s == null ? new Scanned() : s;
    }

    private static void readAll(byte[] bytes, Map<String, Scanned> out) {
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                Scanned scanned = new Scanned();
                scanned.found = true;
                scanned.synchronizedMethod = (access & Opcodes.ACC_SYNCHRONIZED) != 0;
                out.put(name + descriptor, scanned);
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override public void visitTypeInsn(int opcode, String type) {
                        if (opcode == Opcodes.NEW) {
                            scanned.problems.add(new Insn("object allocation", "new " + type));
                        } else if (opcode == Opcodes.ANEWARRAY) {
                            scanned.problems.add(new Insn("array allocation", "new " + type + "[]"));
                        }
                    }
                    @Override public void visitIntInsn(int opcode, int operand) {
                        if (opcode == Opcodes.NEWARRAY) {
                            scanned.problems.add(new Insn("array allocation", "primitive array allocation"));
                        }
                    }
                    @Override public void visitMultiANewArrayInsn(String d, int dims) {
                        scanned.problems.add(new Insn("array allocation", dims + "-D array allocation"));
                    }
                    @Override public void visitInsn(int opcode) {
                        if (opcode == Opcodes.MONITORENTER) {
                            scanned.problems.add(new Insn("lock acquisition", "monitorenter"));
                        } else if (opcode == Opcodes.ATHROW) {
                            scanned.problems.add(new Insn("exception throw", "athrow"));
                        }
                    }
                    @Override public void visitInvokeDynamicInsn(String n, String d, Handle h,
                                                                 Object... args) {
                        // Both string concatenation (makeConcatWithConstants) and lambda capture
                        // use invokedynamic and allocate on the hot path.
                        scanned.problems.add(new Insn("dynamic invocation", "invokedynamic " + n));
                    }
                    @Override public void visitMethodInsn(int opcode, String owner, String name,
                                                          String descriptor, boolean itf) {
                        scanned.calls.add(new String[]{owner, name, descriptor});
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    }

    /** Traverses the call graph within REGION from an entry point and collects violations. */
    private List<Finding> walk(String owner, String name, String desc, Set<String> visited) {
        return walk(owner, name, desc, visited, Set.of());
    }

    /**
     * Same as {@link #walk(String, String, String, Set)}, except methods in
     * {@code ignoreExemptions} are inspected as if they were not exempted.
     */
    private List<Finding> walk(String owner, String name, String desc, Set<String> visited,
                               Set<String> ignoreExemptions) {
        List<Finding> findings = new ArrayList<>();
        Deque<String[]> queue = new ArrayDeque<>();
        queue.add(new String[]{owner, name, desc});
        while (!queue.isEmpty()) {
            String[] m = queue.poll();
            String key = m[0] + "#" + m[1] + m[2];
            if (!visited.add(key)) {
                continue;
            }
            if (ALLOCATES_ON_PURPOSE.containsKey(key) && !ignoreExemptions.contains(key)) {
                continue;   // Intentionally exempted; do not traverse further
            }
            Scanned scanned = scan(m[0], m[1], m[2]);
            if (!scanned.found) {
                findings.add(new Finding(key, "Method not found in bytecode; "
                        + "method name or descriptor is out of sync"));
                continue;
            }
            if (scanned.synchronizedMethod) {
                findings.add(new Finding(key, "Method is synchronized; locking is forbidden on hot paths"));
            }
            for (Insn insn : scanned.problems) {
                findings.add(new Finding(key, insn.kind + ": " + insn.detail));
            }
            for (String[] call : scanned.calls) {
                String callee = call[0] + "#" + call[1] + call[2];
                if (REGION.contains(call[0])) {
                    queue.add(call);
                } else if (!ALLOWED_CALLS.contains(callee)
                        && !(ALLOCATES_ON_PURPOSE.containsKey(callee)
                             && !ignoreExemptions.contains(callee))) {
                    findings.add(new Finding(key, "Calls external method " + callee
                            + " outside whitelist; either document and add it to ALLOWED_CALLS "
                            + "if safe, or remove it from the hot path"));
                }
            }
        }
        return findings;
    }

    @Test
    void hotPathDoesNotAllocateLockOrThrow() {
        List<Finding> all = new ArrayList<>();
        Set<String> visited = new LinkedHashSet<>();
        for (String[] entry : ENTRY_POINTS) {
            all.addAll(walk(entry[0], entry[1], entry[2], visited));
        }
        if (!all.isEmpty()) {
            StringBuilder sb = new StringBuilder("Found ")
                    .append(all.size()).append(" hot-path invariant violation(s):\n");
            for (Finding f : all) {
                sb.append("  - ").append(f).append('\n');
            }
            fail(sb.toString());
        }
        // Guard against vacuous passes if entry points fail to resolve downstream methods.
        assertTrue(visited.size() >= 15,
                "Only visited " + visited.size() + " methods; entry points did not traverse expected graph");
    }

    @Test
    void exemptedAllocationSitesStillExistAndAllocate() {
        // Ensure stale exemptions do not linger in ALLOCATES_ON_PURPOSE after refactoring.
        for (String key : ALLOCATES_ON_PURPOSE.keySet()) {
            int hash = key.indexOf('#');
            String owner = key.substring(0, hash);
            String rest = key.substring(hash + 1);
            int paren = rest.indexOf('(');
            String name = rest.substring(0, paren);
            String desc = rest.substring(paren);
            assertTrue(scan(owner, name, desc).found,
                    "Exempted method " + key + " no longer exists in bytecode; remove it");
            // Walk with the exemption disabled rather than inspecting only local opcodes,
            // because array growth delegates to Arrays.copyOf without a local NEWARRAY.
            List<Finding> findings = walk(owner, name, desc, new LinkedHashSet<>(), Set.of(key));
            assertTrue(!findings.isEmpty(),
                    "Exempted method " + key + " no longer triggers any findings; "
                            + "remove the unnecessary exemption");
        }
    }

    @Test
    void entryPointDescriptorsMatchRuntimeConstants() throws Exception {
        // Cross-check the hardcoded ENTRY_POINTS table against the descriptor constants
        // used by bytecode transformers when emitting INVOKESTATIC calls.
        Class<?> runtime = Class.forName("io.vlinx.profiler.agent.instrument.InstrumentRuntime");
        assertEquals(INSTRUMENT_RUNTIME, runtime.getField("INTERNAL_NAME").get(null));
        assertEquals("(I)Ljava/lang/Object;", runtime.getField("ON_ENTER_DESC").get(null));
        assertEquals("(I)Ljava/lang/Object;",
                runtime.getField("ON_ENTER_COMPACT_DESC").get(null));
        assertEquals("(Ljava/lang/Object;)V", runtime.getField("ON_EXIT_DESC").get(null));

        Class<?> boot = Class.forName("io.vlinx.profiler.boot.BootProbeRuntime");
        assertEquals(BOOT_PROBE_RUNTIME, boot.getField("INTERNAL_NAME").get(null));

        // The six bootstrap hook descriptors must match ProbeRuntime constants identically.
        Class<?> probe = Class.forName("io.vlinx.profiler.agent.probe.ProbeRuntime");
        Set<String> bootDescs = new HashSet<>();
        for (String[] entry : ENTRY_POINTS) {
            if (entry[0].equals(BOOT_PROBE_RUNTIME)) {
                bootDescs.add(entry[1] + entry[2]);
            }
        }
        String[][] pairs = {
                {"ON_ENTER_DESC", "onEnter"},
                {"ON_ENTER_OBJECT_DESC", "onEnterObject"},
                {"ON_ENTER_ATTACHED_DESC", "onEnterAttached"},
                {"ON_EXIT_DESC", "onExit"},
                {"ON_ATTACH_DESC", "onAttachPayload"},
                {"ON_ATTACH_OBJECT_DESC", "onAttachPayloadObject"},
        };
        for (String[] pair : pairs) {
            String desc = (String) probe.getField(pair[0]).get(null);
            assertTrue(bootDescs.contains(pair[1] + desc),
                    "Entry point " + pair[1] + " does not match ProbeRuntime." + pair[0]
                            + " (" + desc + ")");
        }
    }
}
