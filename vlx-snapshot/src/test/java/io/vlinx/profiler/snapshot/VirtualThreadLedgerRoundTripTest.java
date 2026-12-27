package io.vlinx.profiler.snapshot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-trip tests for the virtual thread mount ledger section (section 26).
 *
 * <p>Verifies three invariants:
 *
 * <ul>
 *   <li>Mounted duration, unmounted duration, and mount count round-trip accurately per thread ID.</li>
 *   <li><b>Unrecorded threads return -1 rather than 0</b>, distinguishing unmeasured threads from
 *       threads measured with zero unmount time.</li>
 *   <li><b>Snapshots without section 26 read an empty ledger rather than failing to open.</b></li>
 * </ul>
 */
class VirtualThreadLedgerRoundTripTest {

    @TempDir
    Path tempDir;

    @Test
    void ledgerEntriesCanBeQueriedByThreadId() throws IOException {
        Path file = tempDir.resolve("ledger.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.setBaseNanos(0);
            w.putMeta("vthread.trackMounts", "true");
            w.addThread("main", "main", 100, 0, 0);                                       // ID 0: platform thread
            w.addThread("vthread-busy-0", "VirtualThreads", -1, 10, ThreadTable.FLAG_VIRTUAL);  // ID 1
            w.addThread("vthread-sleep-0", "VirtualThreads", -1, 20, ThreadTable.FLAG_VIRTUAL); // ID 2
            w.addVirtualThreadLedger(1, 900_000_000L, 100_000_000L, 7);
            w.addVirtualThreadLedger(2, 3_000_000L, 1_500_000_000L, 31);
        }

        try (SnapshotReader r = SnapshotReader.open(file)) {
            VirtualThreadLedger ledger = r.virtualThreadLedger();
            assertTrue(ledger.isPresent(), "Expected ledger to be present when two entries were written");
            assertEquals(2, ledger.size());

            assertEquals(900_000_000L, ledger.mountedNanosOf(1));
            assertEquals(100_000_000L, ledger.unmountedNanosOf(1));
            assertEquals(7, ledger.mountCountOf(1));

            assertEquals(3_000_000L, ledger.mountedNanosOf(2));
            assertEquals(1_500_000_000L, ledger.unmountedNanosOf(2));
            assertEquals(31, ledger.mountCountOf(2));
        }
    }

    @Test
    void unrecordedThreadsReturnMinusOneInsteadOfZero() throws IOException {
        Path file = tempDir.resolve("partial.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.setBaseNanos(0);
            w.addThread("main", "main", 100, 0, 0);
            w.addThread("vthread-0", "VirtualThreads", -1, 10, ThreadTable.FLAG_VIRTUAL);
            w.addVirtualThreadLedger(1, 0, 0, 1);
        }

        try (SnapshotReader r = SnapshotReader.open(file)) {
            VirtualThreadLedger ledger = r.virtualThreadLedger();
            // Thread 1 has an explicit ledger entry with 0 durations
            assertEquals(0, ledger.mountedNanosOf(1));
            assertEquals(0, ledger.unmountedNanosOf(1));
            // Thread 0 (platform thread) has no ledger entry and must be distinguishable from 0
            assertEquals(-1, ledger.mountedNanosOf(0));
            assertEquals(-1, ledger.unmountedNanosOf(0));
            assertEquals(-1, ledger.mountCountOf(0));
            // Out-of-bounds thread IDs must also return -1 rather than throwing
            assertEquals(-1, ledger.mountedNanosOf(99));
            assertEquals(-1, ledger.mountedNanosOf(-1));
        }
    }

    @Test
    void snapshotWithoutLedgerSectionReadsAsEmptyInsteadOfFailing() throws IOException {
        Path file = tempDir.resolve("noledger.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.setBaseNanos(0);
            w.putMeta("vthread.trackMounts", "false");
            w.addThread("main", "main", 100, 0, 0);
        }

        try (SnapshotReader r = SnapshotReader.open(file)) {
            VirtualThreadLedger ledger = r.virtualThreadLedger();
            assertFalse(ledger.isPresent(), "Expected ledger to be absent when section 26 was omitted");
            assertEquals(0, ledger.size());
            assertEquals(-1, ledger.mountedNanosOf(0));
            assertEquals("false", r.meta().get("vthread.trackMounts"));
        }
    }
}
