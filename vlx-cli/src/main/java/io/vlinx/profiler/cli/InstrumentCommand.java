package io.vlinx.profiler.cli;

import io.vlinx.profiler.engine.CallTree;
import io.vlinx.profiler.engine.CallTreeOptions;
import io.vlinx.profiler.engine.HotSpot;
import io.vlinx.profiler.engine.InstrumentTree;
import io.vlinx.profiler.engine.InstrumentTuner;
import io.vlinx.profiler.engine.TimeMetric;
import io.vlinx.profiler.snapshot.SnapshotReader;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Inspects snapshots captured in bytecode instrumentation mode: exact method invocation counts
 * and instrumentation filter tuning advice.
 *
 * <p>This is a separate command rather than part of {@code hotspots} because {@code hotspots}
 * operates on statistical sampling data where counts represent sample hits, not invocation counts.
 * Mixing sampled estimates and exact invocation counts under one command blurs the distinction
 * that motivates instrumentation mode in the first place.
 *
 * <p>Usage:
 * <pre>
 *   vlx instrument &lt;snapshot&gt; [-n limit]   Method table sorted by invocation count
 *   vlx instrument &lt;snapshot&gt; --tune       Advice on narrowing the instrumentation filter
 * </pre>
 */
public final class InstrumentCommand {

    private InstrumentCommand() {
    }

    public static void run(String[] args) throws Exception {
        List<String> files = new java.util.ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].startsWith("-")) {
                // Only -n takes a value; --tune is a boolean flag. Skip the option argument
                // so a value like 25 is not mistaken for a snapshot filename.
                if ("-n".equals(args[i])) {
                    i++;
                }
                continue;
            }
            files.add(args[i]);
        }
        if (files.isEmpty()) {
            System.err.println("Usage: vprof instrument <snapshot> [-n limit] [--tune]");
            System.exit(1);
        }
        Path path = Path.of(files.get(0));
        if (!Files.isReadable(path)) {
            System.err.println("Cannot read file: " + path);
            System.exit(2);
        }
        boolean tune = VlxCli.flag(args, "--tune");
        int limit = Integer.parseInt(VlxCli.option(args, "-n", "25"));

        try (SnapshotReader reader = SnapshotReader.open(path)) {
            if (!"true".equals(reader.meta().get("instrument.mode"))) {
                System.err.println("This snapshot was not recorded in instrumentation mode. "
                        + "Pass mode=instrument in the agent arguments and specify target classes "
                        + "with instrfilter=.");
                System.exit(3);
            }
            if (reader.instrumentCalls().size() == 0) {
                System.err.println("The instrumentation section is empty. The filter likely "
                        + "excluded all classes; recorded filter in META: "
                        + reader.meta().get("instrument.filter"));
                System.exit(3);
            }
            if (tune) {
                printTuning(reader);
            } else {
                printMethods(reader, limit);
            }
        }
    }

    private static void printMethods(SnapshotReader reader, int limit) {
        CallTree tree = new InstrumentTree(reader.methods(), reader.stacks())
                .build(reader.instrumentCalls(), CallTreeOptions.defaults());
        List<HotSpot> spots = InstrumentTree.hotSpots(tree, TimeMetric.SELF,
                limit > 0 ? limit : Integer.MAX_VALUE);

        System.out.println("Instrumentation filter: " + reader.meta().get("instrument.filter"));
        System.out.printf("Counted %s method invocations across %s classes and %s methods%n%n",
                group(reader.instrumentCalls().totalInvocations()),
                orDash(reader.meta().get("instrument.classes")),
                orDash(reader.meta().get("instrument.methods")));

        System.out.printf("%14s  %12s  %12s  %10s  %s%n",
                "Invocations", "Self Time", "Total Time", "Avg Self", "Method");
        for (HotSpot spot : spots) {
            long count = spot.sampleCount();
            System.out.printf("%14s  %12s  %12s  %10s  %s%n",
                    group(count), millis(spot.selfTime()), millis(spot.totalTime()),
                    count > 0 ? nanos(spot.selfTime() / count) : "—", spot.label());
        }
    }

    private static void printTuning(SnapshotReader reader) throws java.io.IOException {
        InstrumentTuner.Result result = InstrumentTuner.analyze(reader);
        if (!result.usable()) {
            System.out.println("This snapshot has no measured per-call overhead "
                    + "(instrument.nanosPerCall); cannot generate tuning advice.");
            System.out.println("That value is self-calibrated when the agent starts. Guessing "
                    + "an overhead figure could recommend excluding genuine hot spots, which is "
                    + "worse than offering no advice.");
            return;
        }
        System.out.printf("Measured overhead per call: %.1f ns. Counted %s total invocations.%n",
                result.nanosPerCall(), group(result.totalInvocations()));
        System.out.printf("Instrumentation overhead totaled %s, or %.0f%% of "
                + "(method self time + overhead).%n%n",
                millis(result.totalOverheadNanos()), result.overheadShare() * 100);

        if (result.advice().isEmpty()) {
            System.out.println("No classes need to be excluded; the current instrumentation scope looks well tuned.");
            return;
        }
        System.out.println("The following classes have disproportionate instrumentation overhead "
                + "(more than one third of their total time):");
        System.out.println();
        System.out.printf("%14s  %12s  %12s  %6s  %s%n",
                "Invocations", "Self Time", "Overhead", "Share", "Class (Hottest Method)");
        for (InstrumentTuner.Advice advice : result.advice()) {
            System.out.printf("%14s  %12s  %12s  %5.0f%%  %s (%s)%n",
                    group(advice.invocations()), millis(advice.selfNanos()),
                    millis(advice.overheadNanos()), advice.overheadShare() * 100,
                    advice.className(), advice.hottestMethod());
        }
        System.out.println();
        System.out.println("Add this option to the agent arguments:");
        System.out.println("  instrfilter=" + result.suggestedFilter());
    }

    private static String orDash(String value) {
        return value == null || value.isEmpty() ? "—" : value;
    }

    /** Formats large integers with thousands separators so million-call counts stay readable. */
    private static String group(long value) {
        return String.format("%,d", value);
    }

    private static String millis(long nanos) {
        if (nanos < 1_000_000L) {
            return String.format("%.3f ms", nanos / 1e6);
        }
        return String.format("%.1f ms", nanos / 1e6);
    }

    /** Scales per-call duration units across ns, us, and ms so values spanning orders of magnitude remain comparable. */
    private static String nanos(long value) {
        if (value >= 1_000_000L) {
            return String.format("%.1f ms", value / 1e6);
        }
        if (value >= 1000L) {
            return String.format("%.1f us", value / 1000.0);
        }
        return value + " ns";
    }
}
