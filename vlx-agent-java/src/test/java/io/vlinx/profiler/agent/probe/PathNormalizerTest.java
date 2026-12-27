package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests for file path normalization: replaces generated tokens while preserving human-chosen names.
 *
 * <p>Uses the same asymmetric-cost principle as URL normalization: replacing a real directory name
 * merges unrelated files into one group, whereas missing a random string merely adds extra templates.
 */
class PathNormalizerTest {

    private static String normalize(String path) {
        char[] out = new char[PathNormalizer.MAX_LENGTH];
        int len = PathNormalizer.normalize(path, out);
        return new String(out, 0, len);
    }

    @Test
    void replacesRandomDigitsInTempFileName() {
        assertEquals("/tmp/upload{}.tmp", normalize("/tmp/upload8461930572841.tmp"));
        assertEquals("/tmp/upload{}.tmp", normalize("/tmp/upload8461930572999.tmp"));
    }

    @Test
    void collapsesDateDirectories() {
        // Daily rotated log directories should collapse into a single template.
        assertEquals("/var/log/app/{}/access.log",
                normalize("/var/log/app/2026-08-31/access.log"));
        assertEquals("/var/log/app/{}/access.log",
                normalize("/var/log/app/2026-09-01/access.log"));
    }

    @Test
    void replacesUuidDirectory() {
        assertEquals("/data/session/{}",
                normalize("/data/session/3f2504e0-4f89-11d3-9a0c-0305e82c3301"));
    }

    @Test
    void replacesPureNumericSegment() {
        assertEquals("/data/shard/{}/index.db", normalize("/data/shard/42/index.db"));
    }

    @Test
    void replacesLongHexSegment() {
        assertEquals("/objects/{}",
                normalize("/objects/9f86d081884c7d659a2feaa0c55ad015"));
    }

    @Test
    void preservesHumanNamedDirectories() {
        assertEquals("/usr/local/share/app/config.yaml",
                normalize("/usr/local/share/app/config.yaml"));
        // Version tags are meaningful directory names and must not be merged.
        assertEquals("/opt/app/v2/lib/core.jar", normalize("/opt/app/v2/lib/core.jar"));
        // Short alphanumeric tokens are likely human-chosen identifiers.
        assertEquals("/reports/2024q1/summary.csv", normalize("/reports/2024q1/summary.csv"));
    }

    @Test
    void preservesShortHexWords() {
        // Ordinary English words like "face" or "cafe" consist entirely of hex letters.
        assertEquals("/img/face/avatar.png", normalize("/img/face/avatar.png"));
        assertEquals("/tmp/cafe.log", normalize("/tmp/cafe.log"));
    }

    @Test
    void normalizesPathsContainingSpaces() {
        // Segments before a space in a directory name must still be normalized.
        assertEquals("/tmp/{}/My Documents/x.log",
                normalize("/tmp/8461930572841/My Documents/x.log"));
    }

    @Test
    void normalizesFirstSegmentOfRelativePath() {
        // Relative paths have no leading slash before the first segment.
        assertEquals("data/tmp{}.log", normalize("data/tmp12345678.log"));
    }

    @Test
    void normalizesWindowsBackslashPaths() {
        // Templates should have consistent structure across POSIX and Windows path separators.
        assertEquals("C:\\logs\\{}\\app.log", normalize("C:\\logs\\20260831\\app.log"));
    }

    @Test
    void handlesNullEmptyAndOverlongPaths() {
        assertEquals(0, PathNormalizer.normalize(null, new char[16]));
        assertEquals("", normalize(""));
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 500; i++) {
            deep.append("/segment").append(i);
        }
        String result = normalize(deep.toString());
        org.junit.jupiter.api.Assertions.assertTrue(result.length() <= PathNormalizer.MAX_LENGTH);
    }

    @Test
    void overlongInputReturnsExactWrittenLength() {
        // Because the output buffer is reused per thread, returning limit when fewer than limit
        // characters were actually written would expose stale trailing characters.
        char[] out = new char[PathNormalizer.MAX_LENGTH];
        java.util.Arrays.fill(out, '\u0000');
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 500; i++) {
            deep.append("/segment").append(i);
        }
        int len = PathNormalizer.normalize(deep.toString(), out);
        for (int i = 0; i < len; i++) {
            org.junit.jupiter.api.Assertions.assertNotEquals('\u0000', out[i],
                    "Index " + i + " was not written but was included in returned length");
        }
    }

    @Test
    void doesNotLeaveStaleTrailingCharWhenPlaceholderDoesNotFit() {
        // Regression test: only 1 slot remains in the buffer when a 2-char placeholder "{}" is due.
        // The returned length must be 10, leaving slot 10 ('~') untouched and excluded.
        char[] out = new char[11];
        java.util.Arrays.fill(out, '~');
        int len = PathNormalizer.normalize("/data/upload12345678901234.tmp", out);
        assertEquals("/data/uplo", new String(out, 0, len));
        for (int i = 0; i < len; i++) {
            org.junit.jupiter.api.Assertions.assertNotEquals('~', out[i],
                    "Index " + i + " was not written but was included in returned length");
        }
    }

    @Test
    void preservesPathAfterConsecutiveSeparators() {
        assertEquals("/a//b/c.log", normalize("/a//b/c.log"));
    }

    @Test
    void writesDirectlyIntoCallerBuffer() {
        char[] out = new char[64];
        int len = PathNormalizer.normalize("/tmp/a1234567890.log", out);
        assertEquals("/tmp/a{}.log", new String(out, 0, len));
    }
}
