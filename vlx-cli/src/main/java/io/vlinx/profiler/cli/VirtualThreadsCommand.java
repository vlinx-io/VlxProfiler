package io.vlinx.profiler.cli;

import io.vlinx.profiler.snapshot.CpuSampleCursor;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.ThreadTable;
import io.vlinx.profiler.snapshot.VirtualThreadLedger;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Virtual thread summary: mounted duration, unmounted (parked) duration, mount count, and CPU
 * sample hits per virtual thread.
 *
 * <p><b>Mounted</b> means the virtual thread is currently running on a carrier platform thread
 * and can consume CPU; <b>unmounted</b> means it yielded its carrier thread with its continuation
 * stack parked on the heap waiting to be woken ({@code Thread.sleep}, {@code LockSupport.park},
 * {@code java.util.concurrent} locks, and blocking I/O).
 *
 * <p>Mount/unmount durations require {@code vthreadmount=true} during recording. When disabled,
 * this command lists thread counts and CPU sample hits and explicitly marks mount durations as
 * unmeasured rather than displaying zero.
 */
final class VirtualThreadsCommand {

    private VirtualThreadsCommand() {
    }

    static void run(String[] args) throws Exception {
        String path = VlxCli.positional(args, "-n", "--sort");
        if (path == null) {
            System.err.println("Missing snapshot file");
            System.exit(1);
        }
        int limit = Integer.parseInt(VlxCli.option(args, "-n", "20"));
        String sort = VlxCli.option(args, "--sort", "cpu");

        try (SnapshotReader reader = SnapshotReader.open(Path.of(path))) {
            ThreadTable table = reader.threads();
            VirtualThreadLedger ledger = reader.virtualThreadLedger();
            long[] samples = samplesPerThread(reader, table.size());

            List<Integer> ids = new ArrayList<>();
            int bucketId = -1;
            for (int i = 0; i < table.size(); i++) {
                if (!table.isVirtual(i)) {
                    continue;
                }
                if (table.isVirtualBucket(i)) {
                    bucketId = i;
                    continue;
                }
                ids.add(i);
            }

            if (ids.isEmpty() && bucketId < 0) {
                System.out.println("No virtual threads in this snapshot");
                return;
            }

            boolean tracked = "true".equals(reader.meta().get("vthread.trackMounts"));
            System.out.printf("Virtual threads: %,d%n", ids.size());
            if (tracked) {
                System.out.printf("Mount events: %,d, unmount events: %,d%n",
                        reader.meta().getLong("vthread.mountEvents", 0),
                        reader.meta().getLong("vthread.unmountEvents", 0));
            } else {
                System.out.println("Mount tracking was not enabled during recording, so "
                        + "mounted/unmounted durations are unavailable. Pass vthreadmount=true "
                        + "in the agent arguments to enable it.");
            }
            long overflow = reader.meta().getLong("threads.virtualOverflowCount", 0);
            if (overflow > 0) {
                System.out.printf("Another %,d virtual threads exceeded the registration limit "
                        + "and were merged into an aggregated bucket without individual metrics%n",
                        overflow);
            }
            System.out.println();

            ids.sort(comparator(sort, ledger, samples).thenComparingInt(id -> id));

            System.out.printf("%-34s %12s %12s %8s %8s%n",
                    "Thread", "Mounted", "Unmounted", "Mounts", "Samples");
            System.out.println("-".repeat(80));
            for (int i = 0; i < ids.size() && i < limit; i++) {
                int id = ids.get(i);
                long mounted = ledger.mountedNanosOf(id);
                long unmounted = ledger.unmountedNanosOf(id);
                int mounts = ledger.mountCountOf(id);
                System.out.printf("%-34s %12s %12s %8s %8d%n",
                        truncate(table.name(id), 34),
                        mounted < 0 ? "—" : VlxCli.humanNanos(mounted),
                        unmounted < 0 ? "—" : VlxCli.humanNanos(unmounted),
                        mounts < 0 ? "—" : String.valueOf(mounts),
                        samples[id]);
            }
            if (ids.size() > limit) {
                System.out.printf("%n%,d more virtual threads omitted; use -n to adjust the limit%n", ids.size() - limit);
            }
            if (!tracked) {
                System.out.println("\nDashes indicate unmeasured values, not zero.");
            }
        }
    }

    private static Comparator<Integer> comparator(String sort, VirtualThreadLedger ledger,
                                                  long[] samples) {
        Comparator<Integer> byKey = switch (sort) {
            case "mounted" -> Comparator.comparingLong(ledger::mountedNanosOf);
            case "unmounted" -> Comparator.comparingLong(ledger::unmountedNanosOf);
            case "mounts" -> Comparator.comparingInt(ledger::mountCountOf);
            default -> Comparator.comparingLong((Integer id) -> samples[id]);
        };
        return byKey.reversed();
    }

    private static long[] samplesPerThread(SnapshotReader reader, int threadCount) {
        long[] per = new long[threadCount];
        CpuSampleCursor cpu = reader.cpuSamples();
        for (int i = 0, n = cpu.size(); i < n; i++) {
            int id = cpu.threadIdAt(i);
            if (id >= 0 && id < per.length) {
                per[id]++;
            }
        }
        return per;
    }

    private static String truncate(String text, int width) {
        return text.length() <= width ? text : text.substring(0, width - 1) + "…";
    }
}
