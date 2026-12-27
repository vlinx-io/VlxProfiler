package io.vlinx.profiler.cli;

import io.vlinx.profiler.engine.CallTreeOptions;
import io.vlinx.profiler.engine.HotSpot;
import io.vlinx.profiler.engine.HotSpotAnalyzer;
import io.vlinx.profiler.snapshot.SnapshotReader;

import java.nio.file.Path;
import java.util.List;

/** CPU Hot Spots: methods spending the most self CPU time. */
final class HotSpotsCommand {

    private HotSpotsCommand() {
    }

    static void run(String[] args) throws Exception {
        String path = VlxCli.positional(args, "-n");
        if (path == null) {
            System.err.println("Missing snapshot file");
            System.exit(1);
        }
        int limit = Integer.parseInt(VlxCli.option(args, "-n", "15"));

        try (SnapshotReader reader = SnapshotReader.open(Path.of(path))) {
            var cpu = reader.cpuSamples();
            if (cpu.size() == 0) {
                System.out.println("No CPU samples in this snapshot");
                return;
            }

            var analyzer = new HotSpotAnalyzer(reader.methods(), reader.stacks());
            List<HotSpot> hotspots = analyzer.analyze(cpu, CallTreeOptions.defaults(), limit);

            long total = 0;
            for (HotSpot h : hotspots) {
                total += h.selfTime();
            }

            System.out.printf("%,d samples total%n%n", cpu.size());
            System.out.printf("%-58s %12s %7s%n", "Method", "Self Time", "Share");
            System.out.println("-".repeat(96));

            for (HotSpot h : hotspots) {
                double share = total > 0 ? h.selfTime() * 100.0 / total : 0;
                System.out.printf("%-58s %12s %6.1f%%  %s%n",
                        truncate(h.label(), 58),
                        VlxCli.humanNanos(h.selfTime()),
                        share,
                        bar(share));
            }
        }
    }

    /** Elide the middle of overly long names while keeping the leading package prefix and class/method tail. */
    private static String truncate(String text, int width) {
        if (text.length() <= width) {
            return text;
        }
        int keepTail = width - 3 - 12;
        return text.substring(0, 12) + "..." + text.substring(text.length() - keepTail);
    }

    private static String bar(double percent) {
        int blocks = (int) Math.round(percent / 5);
        return "█".repeat(Math.max(0, Math.min(20, blocks)));
    }
}
