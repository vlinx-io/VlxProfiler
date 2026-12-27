package io.vlinx.profiler.engine;

import io.vlinx.profiler.engine.MethodFilter.Rule;
import io.vlinx.profiler.engine.MethodFilter.Type;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link MethodFilter} evaluation semantics, JProfiler-compatible fallback rules, globbing,
 * text serialization, and stack rewriting.
 */
class MethodFilterTest {

    @Test
    void emptyFilterProfilesEverything() {
        MethodFilter filter = MethodFilter.none();
        assertFalse(filter.isActive());
        assertEquals(Type.PROFILED, filter.verdict("com.example.AnyClass"));
        assertEquals(Type.PROFILED, filter.fallback());
    }

    @Test
    void firstRuleProfiledDefaultsUnmatchedToCompact() {
        MethodFilter filter = MethodFilter.of(List.of(new Rule(Type.PROFILED, "com.example")));
        assertEquals(Type.COMPACT, filter.fallback(), "Allowlist: unlisted packages default to compact");
        assertEquals(Type.PROFILED, filter.verdict("com.example.Service"));
        assertEquals(Type.COMPACT, filter.verdict("org.springframework.web.Dispatcher"));
    }

    @Test
    void firstRuleCompactOrIgnoredDefaultsUnmatchedToProfiled() {
        MethodFilter compactFirst = MethodFilter.of(List.of(new Rule(Type.COMPACT, "java.")));
        assertEquals(Type.PROFILED, compactFirst.fallback(), "Blocklist: unlisted packages remain profiled");
        assertEquals(Type.COMPACT, compactFirst.verdict("java.util.ArrayList"));
        assertEquals(Type.PROFILED, compactFirst.verdict("com.example.Service"));

        MethodFilter ignoredFirst = MethodFilter.of(List.of(new Rule(Type.IGNORED, "vlx.")));
        assertEquals(Type.PROFILED, ignoredFirst.fallback());
    }

    @Test
    void evaluatesRulesInOrderAndFirstMatchWins() {
        MethodFilter filter = MethodFilter.of(List.of(
                new Rule(Type.PROFILED, "com.example.core"),
                new Rule(Type.COMPACT, "com.example")));

        assertEquals(Type.PROFILED, filter.verdict("com.example.core.Engine"));
        assertEquals(Type.COMPACT, filter.verdict("com.example.web.Controller"));
        assertEquals(0, filter.matchedRuleIndex("com.example.core.Engine"));
        assertEquals(1, filter.matchedRuleIndex("com.example.web.Controller"));
        assertEquals(-1, filter.matchedRuleIndex("java.util.ArrayList"));

        MethodFilter swapped = MethodFilter.of(List.of(
                new Rule(Type.COMPACT, "com.example"),
                new Rule(Type.PROFILED, "com.example.core")));
        assertEquals(Type.COMPACT, swapped.verdict("com.example.core.Engine"));
    }

    @Test
    void patternWithoutWildcardsMatchesPrefix() {
        assertTrue(MethodFilter.matches("com.example", "com.example.Service"));
        assertTrue(MethodFilter.matches("com.example", "com.example"));
        assertFalse(MethodFilter.matches("com.example", "org.example.Service"));
        // Prefix matching intentionally does not enforce dot boundaries, matching JProfiler behavior.
        assertTrue(MethodFilter.matches("com.example", "com.examples.Other"));
    }

    @Test
    void wildcardsMatchFullClassName() {
        assertTrue(MethodFilter.matches("*.Service", "com.example.Service"));
        assertFalse(MethodFilter.matches("*.Service", "com.example.ServiceImpl"));
        assertTrue(MethodFilter.matches("com.*.web.*", "com.example.web.Controller"));
        assertTrue(MethodFilter.matches("com.example.?ervice", "com.example.Service"));
        assertFalse(MethodFilter.matches("com.example.?ervice", "com.example.XXervice"));
        // Multi-star patterns complete in bounded time without exponential backtracking.
        assertFalse(MethodFilter.matches("a*a*a*a*a*a*b", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaac"));
    }

    @Test
    void textFormatRoundTripsAndNormalizesLegacyUnwindPrefix() {
        MethodFilter filter = MethodFilter.parse(
                "profiled:com.example; compact:org.springframework. ; ignored:vlx.Unwind");
        assertEquals(3, filter.rules().size());
        assertEquals(Type.PROFILED, filter.rules().get(0).type());
        assertEquals("org.springframework.", filter.rules().get(1).pattern());
        assertEquals(Type.IGNORED, filter.rules().get(2).type());
        assertEquals("vlx.Unwind", filter.rules().get(2).pattern());
        assertEquals(filter.toText(), MethodFilter.parse(filter.toText()).toText());

        assertEquals("profiled:x;compact:y", MethodFilter.parse("p:x;c:y").toText(),
                "Single-letter shorthand types are supported");

        MethodFilter legacy = MethodFilter.parse("ignored:vlx.\u6808\u56de\u6eaf\u5931\u8d25");
        assertEquals("vlx.Unwind", legacy.rules().get(0).pattern());
        assertEquals("ignored:vlx.Unwind", legacy.toText());
        assertEquals(Type.IGNORED, legacy.verdict("vlx.Unwind"));
        assertEquals(Type.IGNORED, legacy.verdict("vlx.Unwind.unknownJavaState"));
    }

    @Test
    void malformedFilterTextThrowsIllegalArgumentException() {
        assertThrows(IllegalArgumentException.class, () -> MethodFilter.parse("com.example"));
        assertThrows(IllegalArgumentException.class, () -> MethodFilter.parse("hidden:com.example"));
        assertThrows(IllegalArgumentException.class, () -> MethodFilter.parse("profiled:"));
    }

    @Test
    void stripsIgnoredFramesAndKeepsOnlyCompactEntryFrame() {
        byte[] verdict = {
                (byte) Type.PROFILED.ordinal(),   // 0 main
                (byte) Type.COMPACT.ordinal(),    // 1 Framework A
                (byte) Type.COMPACT.ordinal(),    // 2 Framework B
                (byte) Type.PROFILED.ordinal(),   // 3 App Controller
                (byte) Type.IGNORED.ordinal(),    // 4 Synthetic bridge
        };
        // Raw stack (top-first): Controller <- FrameworkB <- FrameworkA <- main
        int[] framesTopFirst = {3, 2, 1, 0};
        int[] out = new int[4];
        int len = MethodFilter.applyToStack(verdict, framesTopFirst, 4, out);
        assertEquals(3, len, "Framework A and B collapse into a single entry node");
        assertEquals(0, out[0], "Root is main");
        assertEquals(1, out[1], "Compact region keeps its entry frame (Framework A)");
        assertEquals(3, out[2], "Callback into application code unfolds again");

        // Ignored bridge frame is dropped and its time rolls up to its caller.
        int[] withBridge = {3, 4, 1, 0};
        len = MethodFilter.applyToStack(verdict, withBridge, 4, out);
        assertEquals(3, len);
        assertEquals(3, out[2]);
    }

    @Test
    void stackWithAllFramesIgnoredReturnsZeroLength() {
        byte[] verdict = {(byte) Type.IGNORED.ordinal(), (byte) Type.IGNORED.ordinal()};
        assertEquals(0, MethodFilter.applyToStack(verdict, new int[]{0, 1}, 2, new int[2]));
    }

    @Test
    void twoCompactRegionsSeparatedByProfiledCallbackEachKeepEntryFrame() {
        byte[] verdict = {
                (byte) Type.PROFILED.ordinal(),   // 0 main
                (byte) Type.COMPACT.ordinal(),    // 1 Framework
                (byte) Type.PROFILED.ordinal(),   // 2 App code
        };
        // main -> Framework -> App code -> Framework -> Framework
        int[] framesTopFirst = {1, 1, 2, 1, 0};
        int[] out = new int[5];
        int len = MethodFilter.applyToStack(verdict, framesTopFirst, 5, out);
        assertEquals(4, len);
        assertEquals(0, out[0]);
        assertEquals(1, out[1], "Entry of first compact region");
        assertEquals(2, out[2]);
        assertEquals(1, out[3], "Entry of second compact region after callback");
    }
}
