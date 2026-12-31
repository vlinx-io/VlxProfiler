package io.vlinx.profiler.cli;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.SectionEntry;
import io.vlinx.profiler.snapshot.SnapshotReader;

import java.nio.file.Files;
import java.nio.file.Path;

/** Snapshot overview: metadata, recorded sections, and suggested next commands. */
final class InfoCommand {

    private InfoCommand() {
    }

    static void run(String[] args) throws Exception {
        String path = VlxCli.positional(args);
        if (path == null) {
            System.err.println("Missing snapshot file");
            System.exit(1);
        }

        Path file = Path.of(path);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            System.out.println("File      " + file.toAbsolutePath());
            System.out.println("Size      " + VlxCli.humanBytes(Files.size(file)));
            System.out.println();

            var meta = reader.meta();
            System.out.println("JVM       " + orUnknown(meta.get("jvm.version"))
                    + "  " + orUnknown(meta.get("jvm.vendor")));
            System.out.println("OS        " + orUnknown(meta.get("os.name"))
                    + " " + orUnknown(meta.get("os.arch")));
            System.out.println("Sampler   " + orUnknown(meta.get("sampler.kind")));

            // Use getLong rather than parseLong: meta.get returns an empty string for absent keys,
            // and snapshots converted from HPROF naturally omit sampling metadata keys.
            long interval = meta.getLong("sampling.intervalNanos", -1);
            if (interval > 0) {
                System.out.println("Interval  " + VlxCli.humanNanos(interval));
            }
            long duration = meta.getLong("recording.durationNanos", -1);
            if (duration > 0) {
                System.out.println("Duration  " + VlxCli.humanNanos(duration));
            }
            System.out.println();

            System.out.println("Recorded sections");
            for (SectionEntry entry : reader.sections()) {
                String name = sectionName(entry.type());
                if (name == null || entry.elementCount() == 0) {
                    continue;
                }
                System.out.printf("  %-28s %,12d entries   %10s%n", name, entry.elementCount(),
                        VlxCli.humanBytes(entry.storedLength()));
            }

            System.out.println();
            System.out.println("Suggested commands");
            if (reader.hasSection(VlxFormat.SECTION_CPU_SAMPLES)) {
                System.out.println("  vprof hotspots " + path + "     CPU Hot Spots");
                System.out.println("  vprof flame " + path + "        Flame Graph");
            }
            if (reader.hasSection(VlxFormat.SECTION_HEAP_OBJECTS)) {
                System.out.println("  vprof heap " + path + "         Heap Summary");
            }
        }
    }

    private static String orUnknown(String value) {
        return value == null || value.isEmpty() ? "(not recorded)" : value;
    }

    private static String sectionName(int type) {
        switch (type) {
            case VlxFormat.SECTION_STRINGS: return "Strings";
            case VlxFormat.SECTION_METHODS: return "Methods";
            case VlxFormat.SECTION_CLASSES: return "Classes";
            case VlxFormat.SECTION_THREADS: return "Threads";
            case VlxFormat.SECTION_STACKS: return "Stack Nodes";
            case VlxFormat.SECTION_CPU_SAMPLES: return "CPU Samples";
            case VlxFormat.SECTION_ALLOC_SAMPLES: return "Allocation Samples";
            case VlxFormat.SECTION_TELEMETRY: return "Telemetry Channels";
            case VlxFormat.SECTION_THREAD_STATES: return "Thread State Timeline";
            case VlxFormat.SECTION_MONITOR_EVENTS: return "Monitor Events";
            case VlxFormat.SECTION_HEAP_OBJECTS: return "Heap Objects";
            case VlxFormat.SECTION_HEAP_REFS: return "Heap References";
            case VlxFormat.SECTION_HEAP_ROOTS: return "GC Roots";
            case VlxFormat.SECTION_GC_EVENTS: return "GC Events";
            case VlxFormat.SECTION_BOOKMARKS: return "Bookmarks";
            case VlxFormat.SECTION_THREAD_DUMPS: return "Thread Dumps";
            case VlxFormat.SECTION_HEAP_PRIMITIVES: return "Object Primitive Fields";
            case VlxFormat.SECTION_HEAP_STRING_SAMPLES: return "String Content Samples";
            case VlxFormat.SECTION_EXCEPTIONS: return "Exceptions";
            case VlxFormat.SECTION_PROBE_EVENTS: return "Probe Events";
            case VlxFormat.SECTION_PROBE_SPLITS: return "Probe Split Contexts";
            case VlxFormat.SECTION_PROBE_CONTROL_OBJECTS: return "Control Objects";
            case VlxFormat.SECTION_INSTRUMENT_CALLS: return "Instrumented Call Tree";
            case VlxFormat.SECTION_TRACE_SPANS: return "Request Trace Spans";
            case VlxFormat.SECTION_VTHREAD_LEDGER: return "Virtual Thread Mount Ledger";
            case VlxFormat.SECTION_CALL_TRACER: return "Call Tracer Events";
            case VlxFormat.SECTION_COMPLEXITY: return "Complexity Samples";
            case VlxFormat.SECTION_PROBE_DETAILS: return "Probe Details";
            // Every VlxFormat.SECTION_* constant must be mapped here; an unmapped section would
            // silently disappear from 'vlx info' output. InfoCommandTest verifies full coverage.
            default: return null;
        }
    }

    /** Package-private hook allowing InfoCommandTest to verify coverage across all VlxFormat section IDs. */
    static String sectionNameForTest(int type) {
        return sectionName(type);
    }
}
