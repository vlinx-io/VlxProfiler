package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the three supported class-name pattern forms in {@link ClassMatcher}.
 *
 * <p>Matching must never fall back to regular expressions because {@code matchesClass} runs on every
 * class load; unsupported wildcards must fail fast during compilation.
 */
class ClassMatcherTest {

    @Test
    void exactPatternMatchesOnlySingleClass() {
        ClassMatcher matcher = ClassMatcher.compile("com.example.job.NightlyJob");
        assertTrue(matcher.matches("com/example/job/NightlyJob"));
        assertFalse(matcher.matches("com/example/job/NightlyJobs"));
        assertFalse(matcher.matches("com/example/job/other/NightlyJob"));
        assertEquals("com/example/job/NightlyJob", matcher.prefix());
    }

    @Test
    void doubleStarMatchesPackageAndSubpackages() {
        ClassMatcher matcher = ClassMatcher.compile("org.apache.dubbo.rpc.**");
        assertTrue(matcher.matches("org/apache/dubbo/rpc/RpcInvocation"));
        assertTrue(matcher.matches("org/apache/dubbo/rpc/filter/AccessLogFilter"));
        assertFalse(matcher.matches("org/apache/dubbo/config/Foo"));
        assertEquals("org/apache/dubbo/rpc/", matcher.prefix());
    }

    @Test
    void simpleNameSuffixDoesNotCrossSubpackages() {
        ClassMatcher matcher = ClassMatcher.compile("com.example.job.*Job");
        assertTrue(matcher.matches("com/example/job/NightlyJob"));
        assertTrue(matcher.matches("com/example/job/Job"));
        // Classes in subpackages must not match single-package suffix patterns
        assertFalse(matcher.matches("com/example/job/inner/NightlyJob"));
        assertFalse(matcher.matches("com/example/job/JobRunner"));
    }

    @Test
    void arbitraryWildcardsAreRejectedImmediatelyWithoutRegexFallback() {
        // These forms would require regex or backtracking on every class load
        assertThrows(IllegalArgumentException.class,
                () -> ClassMatcher.compile("com.*.job.*Job"));
        assertThrows(IllegalArgumentException.class,
                () -> ClassMatcher.compile("com.example.**.*Job"));
        assertThrows(IllegalArgumentException.class,
                () -> ClassMatcher.compile("com.example.Job*Runner"));
        assertThrows(IllegalArgumentException.class, () -> ClassMatcher.compile("**"));
        assertThrows(IllegalArgumentException.class, () -> ClassMatcher.compile(""));
    }

    @Test
    void slashPatternSuggestsUsingDots() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ClassMatcher.compile("com/example/**"));
        assertTrue(e.getMessage().contains("dot"), e.getMessage());
    }
}
