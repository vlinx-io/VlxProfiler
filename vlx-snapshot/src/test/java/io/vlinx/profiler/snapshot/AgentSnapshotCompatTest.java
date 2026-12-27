package io.vlinx.profiler.snapshot;

import io.vlinx.profiler.protocol.VlxFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies snapshot reading against real fixtures recorded by the native agent,
 * both before and after deflate section compression was introduced.
 *
 * <p>Neither fixture is synthetic: the same target workload (DemoApp) ran for eight seconds
 * with CPU sampling, allocation sampling, monitors, telemetries, and GC events enabled,
 * captured once with the pre-compression agent and once with the deflate-enabled agent.
 * Real native fixtures verify that legacy files do not depend on assumptions introduced by
 * newer writers and that C++ deflate streams decode cleanly on the Java side.
 *
 * <p>Keep both fixtures intact as regression baselines whenever the snapshot format evolves.
 */
class AgentSnapshotCompatTest {

    /** Written by the pre-compression native agent; every section is uncompressed. */
    private static final String OLD = "/agent-snapshots/agent-0.1.0-uncompressed.vlxsnap";
    /** Written by the deflate-enabled native agent; non-heap sections are deflate-compressed. */
    private static final String NEW = "/agent-snapshots/agent-0.1.0-deflate.vlxsnap";

    @TempDir
    Path tempDir;

    private Path fixture(String resource) throws IOException {
        String name = resource.substring(resource.lastIndexOf('/') + 1);
        Path target = tempDir.resolve(name);
        try (InputStream in = AgentSnapshotCompatTest.class.getResourceAsStream(resource)) {
            assertNotNull(in, "Missing snapshot fixture " + resource);
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        }
        return target;
    }

    @Test
    void legacySnapshotHasOnlyUncompressedSections() throws IOException {
        try (SnapshotReader r = SnapshotReader.open(fixture(OLD))) {
            assertFalse(r.sections().isEmpty(), "Snapshot fixture has no sections");
            for (SectionEntry e : r.sections()) {
                assertEquals(VlxFormat.COMPRESSION_NONE, e.compression(),
                        "Section " + e.type() + " must not be compressed in legacy fixture");
                assertEquals(e.storedLength(), e.rawLength(),
                        "Stored and raw lengths must match for uncompressed section " + e.type());
            }
        }
    }

    @Test
    void legacySnapshotSectionsParseCleanly() throws IOException {
        try (SnapshotReader r = SnapshotReader.open(fixture(OLD))) {
            assertSectionsUsable(r);

            SnapshotMeta meta = r.meta();
            // Legacy snapshots predate sampling-quality metadata keys; callers must tolerate absence.
            assertEquals("", meta.get("sampling.coverage"));
            assertEquals("", meta.get("sampling.safepointBias"));
            assertTrue(Double.isNaN(meta.samplingCoverage()));
            assertTrue(Double.isNaN(meta.samplingCoverageRaw()));
            assertFalse(meta.safepointBiasPossible());
        }
    }

    @Test
    void compressedSnapshotSectionsDecompressAndParseCleanly() throws IOException {
        try (SnapshotReader r = SnapshotReader.open(fixture(NEW))) {
            assertSectionsUsable(r);

            boolean anyCompressed = false;
            for (SectionEntry e : r.sections()) {
                if (!e.isCompressed()) {
                    continue;
                }
                anyCompressed = true;
                assertTrue(e.storedLength() > 0, "Compressed section must not be empty");
                assertTrue(e.rawLength() > 0);
            }
            assertTrue(anyCompressed, "Expected at least one compressed section in deflate fixture");
        }
    }

    @Test
    void newSnapshotIncludesSamplingQualityMetadata() throws IOException {
        try (SnapshotReader r = SnapshotReader.open(fixture(NEW))) {
            SnapshotMeta meta = r.meta();
            assertEquals("signal", meta.get("sampler.kind"));
            // Signal sampling avoids safepoint bias (trading it for dropped samples), so this must be "none".
            assertEquals("none", meta.get("sampling.safepointBias"));
            assertFalse(meta.safepointBiasPossible());

            // Signal sampling always installs crash-guard protection, so backtraceGuarded must be present even if 0.
            assertTrue(meta.entries().containsKey("sampling.backtraceGuarded"),
                    "Signal sampler must record backtraceGuarded; absence differs from 0");
            assertTrue(meta.getLong("sampling.backtraceGuarded", -1) >= 0);

            long signals = meta.getLong("sampling.signalsReceived", -1);
            long recorded = meta.getLong("sampling.samplesRecorded", -1);
            assertTrue(signals > 0, "Received signal count should be positive");
            assertTrue(recorded > 0, "Recorded sample count should be positive");
            assertTrue(recorded <= signals, "Recorded samples cannot exceed received signals");

            double coverage = meta.samplingCoverage();
            double raw = meta.samplingCoverageRaw();
            assertTrue(coverage > 0 && coverage <= 1, "Coverage must be in (0, 1], got " + coverage);
            assertTrue(raw > 0 && raw <= 1, "Raw coverage must be in (0, 1], got " + raw);
            // Excluding non-Java threads shrinks the denominator, so adjusted coverage is >= raw coverage.
            assertTrue(coverage >= raw, "Adjusted coverage must not be lower than raw coverage");

            // Sum of per-code failure counts must not exceed total trace failures.
            long failed = meta.getLong("sampling.traceFailed", -1);
            assertTrue(failed >= 0);
            long byCodeSum = 0;
            String byCode = meta.get("sampling.traceFailedByCode");
            if (!byCode.isEmpty()) {
                for (String part : byCode.split(",")) {
                    String[] kv = part.split(":");
                    assertEquals(2, kv.length, "Expected code:count entry, got " + part);
                    // Code 0 means "thread currently has no Java stack" and is valid; do not assume strictly negative.
                    assertTrue(Integer.parseInt(kv[0]) <= 0,
                            "AsyncGetCallTrace error code cannot be positive: " + part);
                    byCodeSum += Long.parseLong(kv[1]);
                }
            }
            assertTrue(byCodeSum <= failed, "Per-code failure sum exceeds total: " + byCodeSum + " > " + failed);
        }
    }

    @Test
    void legacyAndCompressedSnapshotsShareSectionStructure() throws IOException {
        try (SnapshotReader oldReader = SnapshotReader.open(fixture(OLD));
             SnapshotReader newReader = SnapshotReader.open(fixture(NEW))) {
            // Same target workload and configuration should produce the same set of core sections.
            for (int type : new int[]{VlxFormat.SECTION_META, VlxFormat.SECTION_STRINGS,
                    VlxFormat.SECTION_METHODS, VlxFormat.SECTION_THREADS,
                    VlxFormat.SECTION_STACKS, VlxFormat.SECTION_CPU_SAMPLES,
                    VlxFormat.SECTION_ALLOC_SAMPLES, VlxFormat.SECTION_TELEMETRY}) {
                assertTrue(oldReader.hasSection(type), "Legacy snapshot missing section " + type);
                assertTrue(newReader.hasSection(type), "Compressed snapshot missing section " + type);
            }
            assertEquals(oldReader.meta().get("sampler.kind"), newReader.meta().get("sampler.kind"));
        }
    }

    /** Reads all major sections to confirm they parse cleanly and contain non-empty data. */
    private void assertSectionsUsable(SnapshotReader r) throws IOException {
        SnapshotMeta meta = r.meta();
        assertEquals("signal", meta.get("sampler.kind"));
        assertTrue(meta.durationNanos() > 0, "Recording duration should be positive");
        assertTrue(meta.samplingIntervalNanos() > 0);

        assertTrue(r.strings().size() > 1, "String pool must contain empty string plus entries");
        assertEquals("", r.strings().get(0), "String pool index 0 is reserved for empty string");
        assertTrue(r.methods().size() > 0);
        assertTrue(r.threads().size() > 0);
        assertTrue(r.stacks().nodeCount() > 0);
        assertTrue(r.cpuSamples().size() > 0, "Fixture was recorded with CPU sampling enabled");
        assertTrue(r.allocSamples().count() > 0, "Fixture was recorded with allocation sampling enabled");
        assertTrue(r.monitorEvents().count() > 0, "Fixture was recorded with monitor events enabled");
        assertTrue(r.telemetry().channels().length > 0);
        assertEquals(0, r.unknownSectionTypes().length);

        // Stack traces must walk cleanly from leaf to root with valid method table indices.
        StackTree stacks = r.stacks();
        MethodTable methods = r.methods();
        CpuSampleCursor samples = r.cpuSamples();
        int walked = 0;
        for (int i = 0; i < samples.size() && walked < 50; i++) {
            int leaf = samples.stackIdAt(i);
            if (leaf < 0) {
                continue;
            }
            int[] methodIds = stacks.walkStack(leaf);
            assertTrue(methodIds.length > 0, "Leaf stack node failed to walk any frames");
            for (int methodId : methodIds) {
                assertTrue(methodId >= 0 && methodId < methods.size(),
                        "Method index out of range: " + methodId);
            }
            walked++;
        }
        assertTrue(walked > 0, "Expected at least one walkable stack trace in fixture");
    }
}
