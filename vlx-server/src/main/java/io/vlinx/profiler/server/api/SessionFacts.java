package io.vlinx.profiler.server.api;

import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.snapshot.AllocSampleCursor;
import io.vlinx.profiler.snapshot.BookmarkCursor;
import io.vlinx.profiler.snapshot.CpuSampleCursor;
import io.vlinx.profiler.snapshot.ExceptionSiteCursor;
import io.vlinx.profiler.snapshot.GcEventCursor;
import io.vlinx.profiler.snapshot.InstrumentCallCursor;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.MonitorEventCursor;
import io.vlinx.profiler.snapshot.ProbeEventCursor;
import io.vlinx.profiler.snapshot.TelemetrySeries;
import io.vlinx.profiler.snapshot.ThreadDumps;

/**
 * Summary of available data sections and record counts in a snapshot.
 *
 * <p>Allows the frontend to determine in one round-trip which views should be enabled or dimmed
 * rather than probing individual endpoints.
 *
 * @param durationNanos recording duration in nanoseconds, falling back to the latest event timestamp when omitted from metadata
 */
public record SessionFacts(boolean cpu, boolean alloc, boolean heap, boolean threads,
                           boolean monitors, boolean telemetry, boolean probes,
                           boolean exceptions, boolean gc, boolean threadDumps,
                           boolean instrument, boolean trace, boolean bookmarks,
                           long cpuSamples, long allocSamples, long heapObjects,
                           long threadCount, long monitorEvents, long probeEvents,
                           long exceptionSites, long gcEvents, long threadDumpCount,
                           long instrumentCalls, long traceSpans, long traceCount,
                           long bookmarkCount, long durationNanos) {

    public static SessionFacts of(Session session) {
        return session.cached("facts", () -> {
            CpuSampleCursor cpu = session.reader().cpuSamples();
            AllocSampleCursor alloc = session.reader().allocSamples();
            MonitorEventCursor monitors = session.reader().monitorEvents();
            ProbeEventCursor probes = session.reader().probeEvents();
            ExceptionSiteCursor exceptions = session.reader().exceptionSites();
            GcEventCursor gcEvents = session.reader().gcEvents();
            TelemetrySeries telemetry = session.reader().telemetry();
            ThreadDumps threadDumps = session.reader().threadDumps();
            InstrumentCallCursor instrument = session.reader().instrumentCalls();
            io.vlinx.profiler.snapshot.TraceSpanCursor traces = session.reader().traceSpans();
            BookmarkCursor bookmarks = session.reader().bookmarks();
            int threadCount = session.reader().threads().size();
            HeapGraph graph = session.reader().heapGraph();
            long heapObjects = graph == null ? 0 : graph.objectCount();

            long duration = session.meta().durationNanos();
            if (duration <= 0) {
                duration = latestEventNanos(cpu, alloc, monitors, probes, telemetry);
            }

            return new SessionFacts(
                    cpu.size() > 0,
                    alloc.count() > 0,
                    heapObjects > 0,
                    threadCount > 0,
                    monitors.count() > 0,
                    telemetry.channels().length > 0,
                    probes.count() > 0,
                    exceptions.count() > 0,
                    gcEvents.count() > 0,
                    threadDumps.count() > 0,
                    instrument.size() > 0,
                    // Enable Request Tracing both when trace spans exist and when split probes were
                    // active without spans, so the view can surface untracked cross-thread calls
                    // and prompt the user to enable trace propagation.
                    !traces.isEmpty() || hasSplitProbe(session),
                    bookmarks.count() > 0,
                    cpu.size(), alloc.count(), heapObjects,
                    threadCount, monitors.count(), probes.count(),
                    exceptions.count(), gcEvents.count(), threadDumps.count(),
                    instrument.size(), traces.size(), traces.traceCount(),
                    bookmarks.count(), duration);
        });
    }

    /**
     * Returns true if any split probe was enabled in this snapshot.
     *
     * <p>Counting calls outside any request split is meaningful only when at least one split probe
     * defines request boundaries.
     */
    private static boolean hasSplitProbe(Session session) {
        for (java.util.Map.Entry<String, String> entry : session.meta().entries().entrySet()) {
            if (entry.getKey().startsWith("probe.") && entry.getKey().endsWith(".split")
                    && "true".equals(entry.getValue())) {
                return true;
            }
        }
        return false;
    }

    /** Fallback when recording duration is absent from metadata: returns the latest timestamp across all events. */
    private static long latestEventNanos(CpuSampleCursor cpu, AllocSampleCursor alloc,
                                         MonitorEventCursor monitors, ProbeEventCursor probes,
                                         TelemetrySeries telemetry) {
        long latest = 0;
        if (cpu.size() > 0) {
            latest = Math.max(latest, cpu.timeAt(cpu.size() - 1));
        }
        if (alloc.count() > 0) {
            latest = Math.max(latest, alloc.timeAt(alloc.count() - 1));
        }
        // MonitorEventCursor exposes sequential iteration rather than random-access timestamps.
        monitors.reset();
        while (monitors.next()) {
            latest = Math.max(latest, monitors.timeNanos() + monitors.durationNanos());
        }
        monitors.reset();
        for (int i = 0; i < probes.count(); i++) {
            latest = Math.max(latest, probes.timeAt(i) + probes.durationAt(i));
        }
        for (int channel : telemetry.channels()) {
            long[] times = telemetry.timesOf(channel);
            if (times.length > 0) {
                latest = Math.max(latest, times[times.length - 1]);
            }
        }
        return latest;
    }
}
