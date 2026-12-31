package io.vlinx.profiler.cli;

import io.vlinx.profiler.snapshot.hprof.HprofImporter;
import io.vlinx.profiler.snapshot.jfr.JfrImporter;
import io.vlinx.profiler.snapshot.phd.PhdImporter;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Converts external profiling recordings and heap dumps into {@code .vlxsnap} snapshots.
 *
 * <p>Supports three input formats: HotSpot {@code hprof} heap dumps, OpenJ9 {@code PHD}
 * heap dumps, and JDK Flight Recorder ({@code JFR}) recordings.
 *
 * <p>Converting existing {@code jmap} / {@code -Xdump} heap dumps or production JFR recordings
 * enables inspecting them directly with Heap Walker (Dominator Tree, Class Histogram),
 * Hot Spots, Flame Graph, and snapshot comparison views.
 */
final class ConvertCommand {

    private ConvertCommand() {
    }

    static void run(String[] args) throws Exception {
        String input = VlxCli.positional(args, "-o", "--oop-size", "--sample-period-ms");
        if (input == null) {
            System.err.println("Input hprof, phd, or jfr file is required");
            System.exit(1);
        }
        Path source = Path.of(input);
        if (!Files.isReadable(source)) {
            System.err.println("Cannot read input file: " + source.toAbsolutePath());
            System.exit(1);
        }

        String outOption = VlxCli.option(args, "-o", null);
        Path out = outOption != null ? Path.of(outOption) : defaultOutput(source);

        System.out.println("Reading " + source.toAbsolutePath() + " ("
                + VlxCli.humanBytes(Files.size(source)) + ")");

        // Detect file format by magic header bytes rather than filename extension so renamed
        // dumps are routed accurately instead of failing with misleading format errors.
        if (JfrImporter.looksLikeJfr(source)) {
            convertJfr(source, out, args);
        } else if (looksLikeHprof(source)) {
            convertHprof(source, out, args);
        } else if (PhdImporter.looksLikePhd(source)) {
            convertPhd(source, out, args);
        } else {
            // Reject unrecognized headers upfront rather than falling through to a parser
            // that would report a confusing premature-EOF offset.
            System.err.println("Unrecognized file format (expected JFR recording, hprof heap dump, or PHD heap dump): "
                    + source.toAbsolutePath());
            System.err.println("Expected magic header: FLR\\0 for JFR, JAVA PROFILE 1.0 for hprof, "
                    + "or portable heap dump for PHD");
            System.exit(1);
        }
    }

    /** Checks the NUL-terminated hprof header prefix ({@code JAVA PROFILE}). */
    private static boolean looksLikeHprof(Path file) throws java.io.IOException {
        byte[] want = "JAVA PROFILE".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] head = new byte[want.length];
        try (var in = Files.newInputStream(file)) {
            if (in.readNBytes(head, 0, head.length) < head.length) {
                return false;
            }
        }
        return java.util.Arrays.equals(head, want);
    }

    // ---------------- JFR ----------------

    private static void convertJfr(Path source, Path out, String[] args) throws Exception {
        JfrImporter.Options options = new JfrImporter.Options();
        String period = VlxCli.option(args, "--sample-period-ms", null);
        if (period != null) {
            long ms = Long.parseLong(period);
            if (ms <= 0) {
                // Reject non-positive values explicitly rather than silently falling back to the recording's period.
                System.err.println("--sample-period-ms must be a positive integer, got: " + period);
                System.exit(1);
            }
            options.samplePeriodNanos = ms * 1_000_000L;
        }

        JfrImporter.Result r = JfrImporter.convert(source, out, options, System.out::println);

        System.out.println();
        System.out.printf("Wrote   %s (%s)%n", out.toAbsolutePath(), VlxCli.humanBytes(r.outputBytes));
        System.out.printf("Recording span %s, converted in %,d ms%n",
                VlxCli.humanNanos(r.recordingNanos), r.elapsedMillis);
        System.out.println();

        if (r.eventsRead == 0) {
            // Valid JFR files recorded with settings=none contain zero events and produce an empty snapshot.
            System.out.println("This JFR recording contains zero events; the output snapshot is empty.");
            System.out.println("Record with settings=profile to capture CPU sampling and allocation events.");
            return;
        }

        System.out.printf("Read %,d events: %d imported types (%,d events), %d dropped types (%,d events)%n",
                r.eventsRead, r.importedTypes.size(), r.eventsImported,
                r.droppedTypes.size(), r.eventsDropped);
        System.out.println();

        printImported(r);
        printDropped(r, VlxCli.flag(args, "--list-dropped"));
        printCaveats(r);

        System.out.println();
        System.out.println("Next steps:");
        if (r.cpuSamples > 0) {
            System.out.println("  vprof hotspots " + out + "    CPU Hot Spots");
            System.out.println("  vprof flame " + out + "       Flame Graph");
        }
        System.out.println("  vprof info " + out + "        Snapshot summary");
    }

    /** Lists imported JFR event types grouped by target snapshot section. */
    private static void printImported(JfrImporter.Result r) {
        Map<JfrImporter.Destination, StringBuilder> byDest = new LinkedHashMap<>();
        Map<JfrImporter.Destination, Long> counts = new LinkedHashMap<>();
        for (JfrImporter.TypeCount t : r.importedTypes) {
            byDest.computeIfAbsent(t.destination(), k -> new StringBuilder());
            StringBuilder sb = byDest.get(t.destination());
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(shortName(t.name())).append(' ').append(String.format("%,d", t.count()));
            counts.merge(t.destination(), t.count(), Long::sum);
        }
        System.out.println("Imported events by snapshot section");
        for (Map.Entry<JfrImporter.Destination, StringBuilder> e : byDest.entrySet()) {
            System.out.printf("  %-10s %s%n", e.getKey().label(), e.getValue());
        }
        System.out.println();
        System.out.println("Snapshot totals");
        System.out.printf("  CPU samples: %,d, allocation samples: %,d (total %s), GC events: %,d%n",
                r.cpuSamples, r.allocSamples, VlxCli.humanBytes(r.allocBytes), r.gcEvents);
        System.out.printf("  Monitor events: %,d, thread state transitions: %,d, telemetry points: %,d%n",
                r.monitorEvents, r.threadStateChanges, r.telemetryPoints);
        System.out.printf("  Threads: %,d, methods: %,d, classes: %,d, stack nodes: %,d%n",
                r.threadCount, r.methodCount, r.classCount, r.stackNodeCount);
    }

    /** Maximum number of dropped event types shown by default without {@code --list-dropped}. */
    private static final int DROPPED_PREVIEW = 12;

    /** Reports dropped JFR event types individually rather than hiding them behind a single total. */
    private static void printDropped(JfrImporter.Result r, boolean listAll) {
        if (r.droppedTypes.isEmpty()) {
            return;
        }
        System.out.println();
        System.out.printf("Dropped %d event types (no direct mapping in vlx snapshot sections)%n",
                r.droppedTypes.size());
        int limit = listAll ? r.droppedTypes.size() : Math.min(DROPPED_PREVIEW, r.droppedTypes.size());
        long shownCount = 0;
        for (int i = 0; i < limit; i++) {
            JfrImporter.TypeCount t = r.droppedTypes.get(i);
            System.out.printf("  %-42s %,10d%n", t.name(), t.count());
            shownCount += t.count();
        }
        if (limit < r.droppedTypes.size()) {
            System.out.printf("  ... and %d more types totaling %,d events (pass --list-dropped to list all)%n",
                    r.droppedTypes.size() - limit, r.eventsDropped - shownCount);
        }
    }

    /** Reports known data-completeness caveats encountered during JFR import. */
    private static void printCaveats(JfrImporter.Result r) {
        List<String> notes = new ArrayList<>();
        if (r.samplePeriodOverridden) {
            notes.add("Sample period overridden via CLI to " + JfrImporter.humanPeriod(r.samplePeriodNanos)
                    + " (recording setting ignored)");
        } else if (!r.samplePeriodFromRecording && r.cpuSamples > 0) {
            notes.add("Recording did not declare a CPU sample period; assuming "
                    + JfrImporter.humanPeriod(r.samplePeriodNanos)
                    + " per sample (affects absolute durations, not relative percentages)");
        }
        if (r.allocOverlapDropped > 0) {
            notes.add(String.format("Both allocation event streams were active for the same allocations; "
                            + "kept ObjectAllocationSample and dropped %,d TLAB events to avoid double-counting",
                    r.allocOverlapDropped));
        }
        if (r.cpuSamplesWithoutStack > 0) {
            notes.add(String.format("%,d CPU samples had no stack trace and were dropped",
                    r.cpuSamplesWithoutStack));
        }
        if (r.allocSamplesWithoutStack > 0) {
            notes.add(String.format("%,d allocation samples had no stack trace and were grouped under the missing-stack placeholder frame",
                    r.allocSamplesWithoutStack));
        }
        if (r.truncatedStacks > 0) {
            notes.add(String.format("%,d stack traces were already truncated by JFR near the root frames",
                    r.truncatedStacks));
        }
        if (r.gcWithoutHeapUsage > 0) {
            notes.add(String.format("%,d GC events lacked paired before/after heap usage and were recorded with 0 bytes reclaimed",
                    r.gcWithoutHeapUsage));
        }
        if (r.threadStateChanges > 0) {
            notes.add("Thread state timeline is reconstructed only from park, monitor, and I/O events exceeding JFR thresholds (not exhaustive)");
        }
        if (notes.isEmpty()) {
            return;
        }
        System.out.println();
        System.out.println("Data completeness notes");
        for (String n : notes) {
            System.out.println("  " + n);
        }
    }

    /** Strips the {@code jdk.} prefix for compact summary output. */
    private static String shortName(String eventType) {
        return eventType.startsWith("jdk.") ? eventType.substring(4) : eventType;
    }

    // ---------------- hprof ----------------

    private static void convertHprof(Path source, Path out, String[] args) throws Exception {
        HprofImporter.Options options = new HprofImporter.Options();
        options.classRefs = !VlxCli.flag(args, "--no-class-refs");
        String oop = VlxCli.option(args, "--oop-size", null);
        if (oop != null) {
            options.oopSize = Integer.parseInt(oop);
        }

        HprofImporter.Result r = HprofImporter.convert(source, out, options, System.out::println);

        System.out.println();
        System.out.printf("Wrote   %s (%s)%n", out.toAbsolutePath(),
                VlxCli.humanBytes(r.outputBytes));
        System.out.printf("Objects: %,d, references: %,d, GC roots: %,d, classes: %,d%n",
                r.objectCount, r.refCount, r.rootCount, r.classCount);
        System.out.printf("Total Shallow Size: %s, converted in %,d ms%n",
                VlxCli.humanBytes(r.totalShallowSize), r.elapsedMillis);
        System.out.printf("Non-strong references: soft %,d, weak %,d, phantom %,d, finalizer %,d%n",
                r.softRefs, r.weakRefs, r.phantomRefs, r.finalizerRefs);
        if (r.danglingRefs > 0) {
            System.out.printf("Dropped %,d dangling references targeting objects absent from the dump%n", r.danglingRefs);
        }
        if (r.duplicateObjects > 0) {
            System.out.printf("Skipped %,d duplicate object records (kept first occurrence)%n", r.duplicateObjects);
        }
        System.out.println();
        System.out.println("Next steps:");
        System.out.println("  vprof heap " + out + "        Heap Walker analysis");
        System.out.println("  vprof info " + out + "        Snapshot summary");
    }

    // ---------------- PHD ----------------

    private static void convertPhd(Path source, Path out, String[] args) throws Exception {
        PhdImporter.Options options = new PhdImporter.Options();
        options.classRefs = !VlxCli.flag(args, "--no-class-refs");
        options.orphanRoots = !VlxCli.flag(args, "--no-orphan-roots");

        PhdImporter.Result r = PhdImporter.convert(source, out, options, System.out::println);

        System.out.println();
        System.out.printf("Wrote   %s (%s)%n", out.toAbsolutePath(),
                VlxCli.humanBytes(r.outputBytes));
        System.out.printf("PHD version %d, word size %d bytes, JVM: %s%n",
                r.phdVersion, r.wordSize, r.jvmVersion.isEmpty() ? "(not recorded in dump)"
                        : r.jvmVersion);
        System.out.printf("Objects: %,d, references: %,d, classes: %,d%n",
                r.objectCount, r.refCount, r.classCount);
        System.out.printf("  Instances: %,d, object arrays: %,d, primitive arrays: %,d, class objects: %,d%n",
                r.instanceRecords, r.objectArrayRecords, r.primitiveArrayRecords, r.classRecords);
        System.out.printf("Total Shallow Size: %s, converted in %,d ms%n",
                VlxCli.humanBytes(r.totalShallowSize), r.elapsedMillis);
        // Measured directly from array record sizes in PHD rather than estimated heuristically.
        System.out.printf("Measured layout: heap oop %s, array header %s%n",
                r.heapReferenceBytes > 0 ? r.heapReferenceBytes + " bytes"
                        + (r.heapReferenceBytes == 4 ? " (compressed oops)" : " (uncompressed oops)")
                        : "unknown (no sufficiently large object array in dump)",
                r.arrayHeaderBytes > 0 ? r.arrayHeaderBytes + " bytes"
                        : "unknown (no primitive array in dump)");
        printPhdCaveats(r);

        System.out.println();
        System.out.println("Next steps:");
        System.out.println("  vprof heap " + out + "        Heap Walker analysis");
        System.out.println("  vprof info " + out + "        Snapshot summary");
    }

    /**
     * Explains metadata synthesized during PHD import due to inherent PHD format omissions
     * (no GC root records, no field names, and no reference-strength distinction).
     */
    private static void printPhdCaveats(PhdImporter.Result r) {
        System.out.println();
        System.out.println("Inferred metadata (not recorded natively in PHD format)");
        System.out.printf("  GC roots: %,d inferred (%,d class objects, %,d unreferenced root objects; "
                + "PHD omits GC roots, which are required for Dominator Tree reachability)%n",
                r.rootCount, r.classRoots, r.orphanRoots);
        System.out.println("  All references treated as strong (PHD omits field names, so Soft/Weak/Phantom "
                + "referent slots cannot be distinguished)");
        System.out.println("  Reference edges have no field names (PHD records target addresses without field names)");
        if (r.classObjectShallow > 0) {
            System.out.printf("  Class object Shallow Size estimated from java/lang/Class instance size (%,d bytes)%n",
                    r.classObjectShallow);
        } else {
            System.out.println("  Dump contains no java/lang/Class record; class object Shallow Size recorded as 0");
        }

        if (r.danglingRefs > 0) {
            System.out.printf("Dropped %,d dangling references targeting objects absent from the dump%n", r.danglingRefs);
        }
        if (r.duplicateObjects > 0) {
            System.out.printf("Skipped %,d duplicate object addresses (kept first occurrence)%n", r.duplicateObjects);
        }
        if (r.objectsWithUnknownClass > 0) {
            System.out.printf("%,d objects referenced an unresolved class address and were assigned to \"UnknownClass\"%n",
                    r.objectsWithUnknownClass);
        }
        // Legacy object-array and long primitive-array records are decoded per the PHD specification;
        // surface their counts explicitly when encountered in older dumps.
        if (r.oldObjectArrayRecords > 0 || r.longPrimitiveArrayRecords > 0) {
            System.out.printf("Dump contained %,d legacy object-array records and %,d long primitive-array records "
                            + "decoded per specification; verify array sizes independently%n",
                    r.oldObjectArrayRecords, r.longPrimitiveArrayRecords);
        }
    }

    /** Derives the default output path by replacing the input file extension with {@code .vlxsnap}. */
    private static Path defaultOutput(Path source) {
        String name = source.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        Path dir = source.toAbsolutePath().getParent();
        return dir == null ? Path.of(base + ".vlxsnap") : dir.resolve(base + ".vlxsnap");
    }
}
