package io.vlinx.profiler.agent.instrument;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link InstrumentFilter}, keeping recording-side filter evaluation aligned
 * with {@code io.vlinx.profiler.engine.MethodFilter}.
 */
class InstrumentFilterTest {

    @Test
    void emptyFilterReliesOnlyOnAlwaysIgnoredList() {
        InstrumentFilter filter = InstrumentFilter.none();
        assertFalse(filter.isActive());
        assertFalse(filter.shouldInstrument("java.lang.String"));
        assertFalse(filter.shouldInstrument("org.springframework.web.Dispatcher"));
        assertFalse(filter.shouldInstrument("io.vlinx.profiler.agent.AgentLog"));
        assertTrue(filter.shouldInstrument("com.example.OrderService"));
    }

    @Test
    void inclusiveFilterInstrumentsOnlyMatchingClasses() {
        InstrumentFilter filter = InstrumentFilter.parse("profiled:com.example");
        // First rule is profiled (inclusive whitelist), so unmatched classes fall back to COMPACT.
        assertEquals(InstrumentFilter.Type.COMPACT, filter.fallback());
        assertTrue(filter.shouldInstrument("com.example.OrderService"));
        assertFalse(filter.shouldInstrument("com.other.Thing"));
        assertFalse(filter.shouldInstrument("java.lang.String"));
    }

    @Test
    void exclusiveFilterInstrumentsUnlistedNonIgnoredClasses() {
        InstrumentFilter filter = InstrumentFilter.parse("compact:com.noisy");
        // First rule is compact (exclusive filter), so unmatched classes fall back to PROFILED.
        assertEquals(InstrumentFilter.Type.PROFILED, filter.fallback());
        assertTrue(filter.shouldInstrument("com.example.OrderService"));
        // Explicit compact rules are instrumented at boundary entry.
        assertEquals(InstrumentFilter.Action.COMPACT, filter.actionFor("com.noisy.Chatty"));
        assertTrue(filter.shouldInstrument("com.noisy.Chatty"));
        // Fallback ignore list still protects core JDK classes when fallback is PROFILED.
        assertFalse(filter.shouldInstrument("java.lang.String"));
    }

    @Test
    void instrumentsExplicitCompactRulesButSkipsFallbackCompact() {
        InstrumentFilter filter =
                InstrumentFilter.parse("profiled:com.example;compact:com.thirdparty");

        // Logical verdict matches MethodFilter for both explicit and fallback compact classes.
        assertEquals(InstrumentFilter.Type.COMPACT, filter.verdict("com.thirdparty.Client"));
        assertEquals(InstrumentFilter.Type.COMPACT, filter.verdict("com.whoever.Thing"));
        assertEquals(InstrumentFilter.Type.COMPACT, filter.fallback());

        // Recording action instruments explicit compact packages but skips fallback compact classes.
        assertEquals(InstrumentFilter.Action.PROFILED, filter.actionFor("com.example.Order"));
        assertEquals(InstrumentFilter.Action.COMPACT, filter.actionFor("com.thirdparty.Client"));
        assertEquals(InstrumentFilter.Action.SKIP, filter.actionFor("com.whoever.Thing"));
    }

    @Test
    void neverInstrumentsExplicitlyIgnoredClasses() {
        InstrumentFilter filter = InstrumentFilter.parse("ignored:com.gen;profiled:com.example");
        assertEquals(InstrumentFilter.Action.SKIP, filter.actionFor("com.gen.Stub"));
        assertEquals(InstrumentFilter.Action.PROFILED, filter.actionFor("com.example.Order"));
    }

    @Test
    void explicitCompactOverridesAlwaysIgnoredList() {
        InstrumentFilter filter = InstrumentFilter.parse("compact:org.springframework.web");
        assertEquals(InstrumentFilter.Action.COMPACT,
                filter.actionFor("org.springframework.web.Dispatcher"));
        // Unmatched Spring subpackages remain excluded by ALWAYS_IGNORED.
        assertEquals(InstrumentFilter.Action.SKIP,
                filter.actionFor("org.springframework.beans.Factory"));
    }

    @Test
    void explicitProfiledOverridesAlwaysIgnoredList() {
        InstrumentFilter filter = InstrumentFilter.parse("profiled:org.springframework.web");
        assertTrue(filter.shouldInstrument("org.springframework.web.Dispatcher"));
        assertFalse(filter.shouldInstrument("org.springframework.beans.Factory"));
    }

    @Test
    void evaluatesRulesInOrderUsingFirstMatch() {
        InstrumentFilter filter = InstrumentFilter.parse(
                "ignored:com.example.internal;profiled:com.example");
        assertFalse(filter.shouldInstrument("com.example.internal.Helper"));
        assertTrue(filter.shouldInstrument("com.example.OrderService"));
    }

    @Test
    void matchesPrefixWithoutWildcardsAndFullStringWithWildcards() {
        assertTrue(InstrumentFilter.matches("com.example", "com.example.Order"));
        assertFalse(InstrumentFilter.matches("com.example", "com.other.Order"));
        assertTrue(InstrumentFilter.matches("com.*.Order", "com.example.Order"));
        assertFalse(InstrumentFilter.matches("com.*.Order", "com.example.Invoice"));
        assertTrue(InstrumentFilter.matches("com.example.Order?", "com.example.OrderX"));
        assertFalse(InstrumentFilter.matches("com.example.Order?", "com.example.OrderXY"));
        // Repeated wildcards must not trigger exponential backtracking.
        assertTrue(InstrumentFilter.matches("a*a*a*a*b", "aaaaaaaaaaaaaaaaaaaab"));
        assertFalse(InstrumentFilter.matches("a*a*a*a*b", "aaaaaaaaaaaaaaaaaaaac"));
    }

    @Test
    void acceptsSingleLetterTypeShorthands() {
        InstrumentFilter filter = InstrumentFilter.parse("p:com.a;c:com.b;i:com.c");
        assertEquals(3, filter.rules().size());
        assertEquals(InstrumentFilter.Type.PROFILED, filter.rules().get(0).type());
        assertEquals(InstrumentFilter.Type.COMPACT, filter.rules().get(1).type());
        assertEquals(InstrumentFilter.Type.IGNORED, filter.rules().get(2).type());
    }

    @Test
    void rejectsMalformedRulesImmediately() {
        assertThrows(IllegalArgumentException.class, () -> InstrumentFilter.parse("com.example"));
        assertThrows(IllegalArgumentException.class,
                () -> InstrumentFilter.parse("profiled:"));
        assertThrows(IllegalArgumentException.class,
                () -> InstrumentFilter.parse("unknown:com.example"));
    }

    @Test
    void roundTripsFilterText() {
        String text = "profiled:com.example;compact:org.springframework;ignored:com.noisy";
        assertEquals(text, InstrumentFilter.parse(text).toText());
    }

    @Test
    void alwaysIgnoredListCoversJdkAndCommonFrameworks() {
        for (String cls : Arrays.asList("java.util.HashMap", "javax.naming.InitialContext",
                "jdk.internal.misc.Unsafe", "sun.nio.ch.FileChannelImpl",
                "com.sun.crypto.provider.AESCipher", "kotlin.collections.CollectionsKt",
                "org.apache.catalina.core.StandardEngine", "io.netty.channel.DefaultChannelPipeline",
                "com.fasterxml.jackson.databind.ObjectMapper", "org.objectweb.asm.ClassReader")) {
            assertTrue(InstrumentFilter.isAlwaysIgnored(cls),
                    cls + " should be covered by ALWAYS_IGNORED");
        }
        assertFalse(InstrumentFilter.isAlwaysIgnored("com.example.OrderService"));
        // Trailing dot in "java." must preserve package boundaries (e.g., not match javaparser.*).
        assertFalse(InstrumentFilter.isAlwaysIgnored("javaparser.ast.Node"));
    }
}
