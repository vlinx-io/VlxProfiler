package io.vlinx.profiler.engine.diagnosis;

import io.vlinx.profiler.snapshot.ClassTable;
import io.vlinx.profiler.snapshot.GcEventCursor;
import io.vlinx.profiler.snapshot.MethodTable;
import io.vlinx.profiler.snapshot.ProbeEventCursor;
import io.vlinx.profiler.snapshot.StackTree;
import io.vlinx.profiler.snapshot.StringPool;
import io.vlinx.profiler.snapshot.ThreadDumps;
import io.vlinx.profiler.snapshot.ThreadTable;
import io.vlinx.profiler.snapshot.TraceSpanCursor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Test fixture builder for timeline diagnostic analyzers.
 *
 * <p>Unit tests for diagnostic thresholds verify exact boundary behavior on both sides of a
 * threshold, which often differ by a single event. Driving a live target JVM to emit an exact
 * event count would test target timing jitter rather than threshold logic, so this fixture builds
 * columnar inputs directly in memory. End-to-end live-target coverage lives in integration tests.
 */
final class DiagnosisFixture {

    private final List<String> strings = new ArrayList<>();
    private final Map<String, Integer> stringIndex = new LinkedHashMap<>();

    DiagnosisFixture() {
        intern("");   // Index 0 is always the empty string; probes use it for "not inside any split"
    }

    int intern(String value) {
        Integer at = stringIndex.get(value);
        if (at != null) {
            return at;
        }
        int index = strings.size();
        strings.add(value);
        stringIndex.put(value, index);
        return index;
    }

    StringPool pool() {
        return new StringPool(strings.toArray(new String[0]));
    }

    // ---------------- Monitors ----------------

    /** A single monitor event record. */
    record LockEvent(long timeNanos, int threadId, int ownerThreadId, int classId,
                     long identity, long durationNanos, int stackId) {
    }

    /** Builds columnar monitor data where all events are contended {@code MONITOR_EVENT_BLOCKED} events. */
    static DiagnosisContext.Locks blockedLocks(List<LockEvent> events) {
        return locks(events, io.vlinx.profiler.protocol.VlxFormat.MONITOR_EVENT_BLOCKED);
    }

    /** Same as above, except all events are voluntary {@code Object.wait()} waits that should not count as contention. */
    static DiagnosisContext.Locks waitedLocks(List<LockEvent> events) {
        return locks(events, io.vlinx.profiler.protocol.VlxFormat.MONITOR_EVENT_WAITED);
    }

    private static DiagnosisContext.Locks locks(List<LockEvent> events, int type) {
        int n = events.size();
        long[] time = new long[n];
        int[] kind = new int[n];
        int[] thread = new int[n];
        int[] owner = new int[n];
        int[] classId = new int[n];
        long[] identity = new long[n];
        long[] duration = new long[n];
        int[] stack = new int[n];
        for (int i = 0; i < n; i++) {
            LockEvent e = events.get(i);
            time[i] = e.timeNanos();
            kind[i] = type;
            thread[i] = e.threadId();
            owner[i] = e.ownerThreadId();
            classId[i] = e.classId();
            identity[i] = e.identity();
            duration[i] = e.durationNanos();
            stack[i] = e.stackId();
        }
        return DiagnosisContext.Locks.of(time, kind, thread, owner, classId, identity,
                duration, stack);
    }

    /** Generates {@code count} equal-duration blocked events rotating across {@code threads} threads. */
    static List<LockEvent> repeatedBlocks(int count, long durationNanos, int classId,
                                          long identity, int threads) {
        List<LockEvent> events = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            events.add(new LockEvent(i * 1_000_000L, i % threads, (i + 1) % threads,
                    classId, identity, durationNanos, -1));
        }
        return events;
    }

    // ---------------- Classes, Threads, Methods, Stacks ----------------

    ClassTable classes(String... jvmNames) {
        int[] nameIdx = new int[jvmNames.length];
        int[] loaderIdx = new int[jvmNames.length];
        long[] size = new long[jvmNames.length];
        int[] superId = new int[jvmNames.length];
        int[] flags = new int[jvmNames.length];
        for (int i = 0; i < jvmNames.length; i++) {
            nameIdx[i] = intern(jvmNames[i]);
            loaderIdx[i] = intern("app");
            superId[i] = -1;
        }
        return new ClassTable(pool(), nameIdx, loaderIdx, size, superId, flags);
    }

    ThreadTable threads(String... names) {
        int[] nameIdx = new int[names.length];
        int[] groupIdx = new int[names.length];
        long[] osId = new long[names.length];
        long[] start = new long[names.length];
        int[] flags = new int[names.length];
        for (int i = 0; i < names.length; i++) {
            nameIdx[i] = intern(names[i]);
            groupIdx[i] = intern("main");
            osId[i] = 100 + i;
        }
        return new ThreadTable(pool(), nameIdx, groupIdx, osId, start, flags);
    }

    /** Builds a method table from entries formatted as {@code internalClassName#methodName}. */
    MethodTable methods(String... qualified) {
        int[] classIdx = new int[qualified.length];
        int[] nameIdx = new int[qualified.length];
        int[] sigIdx = new int[qualified.length];
        int[] fileIdx = new int[qualified.length];
        int[] flags = new int[qualified.length];
        for (int i = 0; i < qualified.length; i++) {
            int hash = qualified[i].indexOf('#');
            classIdx[i] = intern(qualified[i].substring(0, hash));
            nameIdx[i] = intern(qualified[i].substring(hash + 1));
            sigIdx[i] = intern("()V");
            fileIdx[i] = intern("Demo.java");
        }
        return new MethodTable(pool(), classIdx, nameIdx, sigIdx, fileIdx, flags);
    }

    /**
     * Builds a stack tree where node {@code i} calls {@code methodIds[i]} with parent {@code parents[i]} (-1 for root).
     *
     * <p>Each node ID in {@link StackTree} identifies a full call stack obtained by walking parent pointers to the root.
     */
    static StackTree stacks(int[] parents, int[] methodIds) {
        int[] lines = new int[parents.length];
        int[] bcis = new int[parents.length];
        return new StackTree(parents, methodIds, lines, bcis);
    }

    // ---------------- GC ----------------

    /** A single GC pause record. */
    record Gc(long timeNanos, long durationNanos, String collector, String cause,
              long before, long after, boolean full) {
    }

    GcEventCursor gc(List<Gc> events) {
        int n = events.size();
        long[] time = new long[n];
        long[] duration = new long[n];
        int[] collector = new int[n];
        int[] cause = new int[n];
        long[] before = new long[n];
        long[] after = new long[n];
        int[] flags = new int[n];
        for (int i = 0; i < n; i++) {
            Gc e = events.get(i);
            time[i] = e.timeNanos();
            duration[i] = e.durationNanos();
            collector[i] = intern(e.collector());
            cause[i] = intern(e.cause());
            before[i] = e.before();
            after[i] = e.after();
            flags[i] = e.full() ? GcEventCursor.FLAG_FULL : 0;
        }
        return new GcEventCursor(pool(), time, duration, collector, cause, before, after, flags);
    }

    // ---------------- Probes ----------------

    /** A single probe event record. */
    record Probe(long timeNanos, long durationNanos, int probeId, int threadId,
                 String payload, String split) {
    }

    ProbeEventCursor probes(List<Probe> events) {
        int n = events.size();
        long[] time = new long[n];
        int[] probeId = new int[n];
        int[] thread = new int[n];
        int[] stack = new int[n];
        long[] duration = new long[n];
        int[] payload = new int[n];
        long[] control = new long[n];
        int[] flags = new int[n];
        int[] split = new int[n];
        for (int i = 0; i < n; i++) {
            Probe e = events.get(i);
            time[i] = e.timeNanos();
            duration[i] = e.durationNanos();
            probeId[i] = e.probeId();
            thread[i] = e.threadId();
            stack[i] = -1;
            flags[i] = ProbeEventCursor.FLAG_NO_STACK;
            payload[i] = intern(e.payload());
            control[i] = -1;
            split[i] = intern(e.split());
        }
        return new ProbeEventCursor(pool(), time, probeId, thread, stack, duration, payload,
                control, flags, split);
    }

    // ---------------- Context Builders ----------------

    /** Builds a context populated only with monitor contention data. */
    DiagnosisContext lockContext(DiagnosisContext.Locks locks, ClassTable classes,
                                 ThreadTable threads, long durationNanos,
                                 DiagnosisOptions options) {
        StringPool pool = pool();
        return DiagnosisContext.of(locks, GcEventCursor.empty(pool),
                ProbeEventCursor.empty(pool), ThreadDumps.empty(pool), TraceSpanCursor.empty(),
                threads, classes, MethodTable.empty(pool), StackTree.empty(),
                new boolean[0], durationNanos, options);
    }

    /** Builds a context populated only with GC pause data. */
    DiagnosisContext gcContext(GcEventCursor gc, long durationNanos, DiagnosisOptions options) {
        StringPool pool = pool();
        return DiagnosisContext.of(emptyLocks(), gc, ProbeEventCursor.empty(pool),
                ThreadDumps.empty(pool), TraceSpanCursor.empty(), ThreadTable.empty(pool),
                ClassTable.empty(pool), MethodTable.empty(pool), StackTree.empty(),
                new boolean[0], durationNanos, options);
    }

    /** Builds a context populated only with probe event data. */
    DiagnosisContext probeContext(ProbeEventCursor probes, boolean[] splitProbes,
                                  long durationNanos, DiagnosisOptions options) {
        StringPool pool = pool();
        return DiagnosisContext.of(emptyLocks(), GcEventCursor.empty(pool), probes,
                ThreadDumps.empty(pool), TraceSpanCursor.empty(), ThreadTable.empty(pool),
                ClassTable.empty(pool), MethodTable.empty(pool), StackTree.empty(),
                splitProbes, durationNanos, options);
    }

    /** Builds a context populated only with thread dump data. */
    DiagnosisContext dumpContext(ThreadDumps dumps, ThreadTable threads, MethodTable methods,
                                 StackTree stacks, long durationNanos, DiagnosisOptions options) {
        StringPool pool = pool();
        return DiagnosisContext.of(emptyLocks(), GcEventCursor.empty(pool),
                ProbeEventCursor.empty(pool), dumps, TraceSpanCursor.empty(), threads,
                ClassTable.empty(pool), methods, stacks, new boolean[0], durationNanos, options);
    }

    static DiagnosisContext.Locks emptyLocks() {
        return DiagnosisContext.Locks.of(new long[0], new int[0], new int[0], new int[0],
                new int[0], new long[0], new long[0], new int[0]);
    }
}
