package io.vlinx.profiler.cli;

import io.vlinx.profiler.engine.DominatorTree;
import io.vlinx.profiler.engine.DominatorTreeCache;
import io.vlinx.profiler.engine.RetainedOptions;
import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.SnapshotReader;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Precomputes and caches the slowest step of Heap Walker analysis (the Dominator Tree)
 * so subsequent openings of the snapshot load immediately from disk.
 *
 * <p>Dominator Tree construction computes each object's Retained Size. Small heaps take
 * milliseconds, whereas heaps with tens of millions of objects can take minutes. Because
 * a snapshot is typically inspected multiple times across UI sessions and CLI exports,
 * precomputing avoids repeating that wait interactively.
 *
 * <p>Caching already happens automatically on first access in {@code vlx heap} or
 * {@code vlx export}. Running {@code vlx analyze} explicitly shifts that cost to an
 * unattended step such as CI post-processing or batch jobs.
 *
 * <p>Cache files live alongside the snapshot under {@code <snapshot>.analysis/}. Cache
 * validity rules (snapshot modification, format version, and reference strength options)
 * are enforced by {@link DominatorTreeCache}.
 */
final class AnalyzeCommand {

    private AnalyzeCommand() {
    }

    static void run(String[] args) throws Exception {
        if (VlxCli.flag(args, "-h") || VlxCli.flag(args, "--help")) {
            printUsage();
            return;
        }
        String path = VlxCli.positional(args, "--strength");
        if (path == null) {
            System.err.println("Snapshot file is required");
            printUsage();
            System.exit(1);
        }
        Path snapshot = Path.of(path).toAbsolutePath();
        if (!Files.isReadable(snapshot)) {
            System.err.println("Cannot read snapshot file: " + snapshot);
            System.exit(1);
        }

        RetainedOptions options = "all".equals(VlxCli.option(args, "--strength", "strong"))
                ? RetainedOptions.ALL : RetainedOptions.STRONG_ONLY;
        boolean checkOnly = VlxCli.flag(args, "--check");
        boolean force = VlxCli.flag(args, "--force");

        System.out.println("Snapshot    " + snapshot);
        System.out.println("References  " + (options.retainsAll()
                ? "all (strong, soft, weak, phantom, finalizer)" : "strong only"));

        DominatorTreeCache.Lookup before = DominatorTreeCache.inspect(snapshot, options);
        System.out.println("Cache       " + before);

        if (checkOnly) {
            System.out.println();
            if (before.state().usable()) {
                System.out.println("Cache is valid (" + VlxCli.humanBytes(
                        DominatorTreeCache.sizeOf(snapshot, options))
                        + "); opening this snapshot will skip Dominator Tree computation.");
            } else {
                System.out.println("No usable cache found for this snapshot. Run without --check to build it.");
            }
            return;
        }

        if (force) {
            // --force is an escape hatch when algorithm changes occur without bumping the cache version;
            // DominatorTreeCache already detects snapshot changes automatically.
            DominatorTreeCache.invalidate(snapshot);
            System.out.println("Removed existing cache; recomputing from scratch");
        }

        try (SnapshotReader reader = SnapshotReader.open(snapshot)) {
            if (!reader.hasSection(VlxFormat.SECTION_HEAP_OBJECTS)) {
                System.out.println();
                System.out.println("This snapshot contains no heap dump data; nothing to precompute. "
                        + "Capture with heap=true to include heap objects.");
                return;
            }
            try (HeapGraph heap = reader.heapGraph()) {
                System.out.printf("Heap        %,d objects, %,d references%n",
                        heap.objectCount(), heap.refCount());
                System.out.println();

                long begin = System.nanoTime();
                try (DominatorTree tree = DominatorTreeCache.open(heap, snapshot,
                        io.vlinx.profiler.engine.store.StorageMode.AUTO, options)) {
                    long millis = (System.nanoTime() - begin) / 1_000_000;
                    System.out.println((tree.fromCache() ? "Loaded from cache" : "Computed")
                            + " in " + millis + " ms");
                    // Phase timings span multiple lines with built-in indentation, so print under a heading.
                    System.out.println("Phases");
                    System.out.println("    " + tree.phaseReport());
                    System.out.printf("Reachable   %,d objects, %s%n",
                            tree.reachableCount(),
                            VlxCli.humanBytes(tree.totalReachableSize()));
                }
            }
        }

        long size = DominatorTreeCache.sizeOf(snapshot, options);
        System.out.println();
        if (size > 0) {
            System.out.println("Cache file  " + DominatorTreeCache.fileOf(snapshot, options));
            System.out.println("Size        " + VlxCli.humanBytes(size));
            System.out.println();
            System.out.println("Subsequent vprof heap, vprof export, and UI sessions will reuse this cache.");
        } else {
            // Failing to persist the cache does not invalidate the current run, but warn that future runs will recompute.
            System.out.println("Could not persist cache file; future openings will recompute the Dominator Tree "
                    + "(check directory write permissions).");
        }
    }

    private static void printUsage() {
        System.out.println("""
                Precompute and cache the Heap Walker Dominator Tree for a snapshot.

                Usage: vprof analyze <snapshot> [options]

                Options
                  --check                  Report cache status only without computing
                  --force                  Delete existing cache and recompute from scratch
                  --strength <strong|all>  Whether Retained Size includes soft/weak/phantom references (default: strong)

                Builds the Dominator Tree used for Retained Size queries and stores it under
                <snapshot>.analysis/ alongside the snapshot file.

                Dominator Tree caching runs automatically on first heap inspection; running
                this command explicitly pre-warms the cache in CI or batch workflows.

                Examples
                  vprof analyze app.vlxsnap
                  vprof analyze app.vlxsnap --check
                  vprof analyze app.vlxsnap --strength all
                """);
    }
}
