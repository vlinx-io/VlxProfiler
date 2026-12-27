package io.vlinx.profiler.cli;

import io.vlinx.profiler.engine.ClassHistogram;
import io.vlinx.profiler.engine.DominatorTree;
import io.vlinx.profiler.engine.DominatorTreeCache;
import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.SnapshotReader;

import java.nio.file.Path;

/** Heap summary: top classes by shallow size and top dominator objects by retained size. */
final class HeapCommand {

    private HeapCommand() {
    }

    static void run(String[] args) throws Exception {
        String path = VlxCli.positional(args, "-n");
        if (path == null) {
            System.err.println("Missing snapshot file");
            System.exit(1);
        }
        int limit = Integer.parseInt(VlxCli.option(args, "-n", "15"));

        try (SnapshotReader reader = SnapshotReader.open(Path.of(path))) {
            if (!reader.hasSection(VlxFormat.SECTION_HEAP_OBJECTS)) {
                System.out.println("No heap data in this snapshot. Pass heap=true during recording to capture heap objects.");
                return;
            }

            try (HeapGraph heap = reader.heapGraph()) {
                System.out.printf("Heap contains %,d objects and %,d references%n", heap.objectCount(),
                        heap.refCount());

                long begin = System.nanoTime();
                // Use the disk-backed cache so subsequent inspections of the same snapshot skip recomputation.
                DominatorTree dom = DominatorTreeCache.open(heap, Path.of(path));
                ClassHistogram histogram = ClassHistogram.compute(heap, dom);
                System.out.printf("Analyzed in %d ms%n%n", (System.nanoTime() - begin) / 1_000_000);

                System.out.println("Top classes by shallow size:");
                System.out.printf("  %-52s %10s %12s%n", "Class", "Instances", "Shallow Size");
                System.out.println("  " + "-".repeat(76));
                for (var entry : histogram.topByShallow(limit)) {
                    System.out.printf("  %-52s %,10d %12s%n",
                            truncate(entry.className(), 52), entry.instanceCount(),
                            VlxCli.humanBytes(entry.shallowSize()));
                }

                System.out.println();
                System.out.println("Top dominator objects by retained size:");
                System.out.printf("  %-52s %14s%n", "Object Class", "Retained Size");
                System.out.println("  " + "-".repeat(70));

                int[] top = dom.topLevelObjects();
                Integer[] sorted = new Integer[top.length];
                for (int i = 0; i < top.length; i++) {
                    sorted[i] = top[i];
                }
                java.util.Arrays.sort(sorted,
                        (a, b) -> Long.compare(dom.retainedSize(b), dom.retainedSize(a)));

                for (int i = 0; i < Math.min(limit, sorted.length); i++) {
                    int oid = sorted[i];
                    System.out.printf("  %-52s %14s%n",
                            truncate(heap.classes().name(heap.classIdOf(oid)), 52),
                            VlxCli.humanBytes(dom.retainedSize(oid)));
                }

                System.out.println();
                System.out.println("Shallow size is the memory occupied by an object itself; retained size is the total memory freed if it is collected.");
                System.out.println("Focus on retained size when hunting memory leaks -- a 24-byte collection object can retain hundreds of megabytes.");
            }
        }
    }

    private static String truncate(String text, int width) {
        if (text.length() <= width) {
            return text;
        }
        return "..." + text.substring(text.length() - width + 3);
    }
}
