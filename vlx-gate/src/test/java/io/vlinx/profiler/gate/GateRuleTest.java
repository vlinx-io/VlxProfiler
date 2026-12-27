package io.vlinx.profiler.gate;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Validation tests for {@link GateRule} configuration errors caught prior to test execution. */
class GateRuleTest {

    private static GateRule method(String name) {
        GateRule rule = new GateRule();
        rule.setMethod(name);
        return rule;
    }

    @Test
    void infersRuleKindFromConfiguredTargetField() {
        assertEquals(GateRule.Kind.HOTSPOT, method("com.example.Foo.bar").kind());

        GateRule probe = new GateRule();
        probe.setProbe("select * from users");
        assertEquals(GateRule.Kind.PROBE, probe.kind());
        assertEquals("select * from users", probe.target());

        GateRule telemetry = new GateRule();
        telemetry.setTelemetry("heap-used");
        assertEquals(GateRule.Kind.TELEMETRY, telemetry.kind());
    }

    @Test
    void rejectsMissingOrAmbiguousTargetFields() {
        IllegalArgumentException empty =
                assertThrows(IllegalArgumentException.class, () -> new GateRule().kind());
        assertTrue(empty.getMessage().contains("does not specify a target"), empty.getMessage());

        GateRule both = method("com.example.Foo.bar");
        both.setProbe("select 1");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, both::kind);
        assertTrue(e.getMessage().contains("ambiguous"), e.getMessage());
    }

    @Test
    void defaultsMetricByRuleKind() {
        assertEquals(GateRule.Metric.TOTAL_TIME, method("com.example.Foo.bar").metric());

        GateRule telemetry = new GateRule();
        telemetry.setTelemetry("heap-used");
        assertEquals(GateRule.Metric.VALUE, telemetry.metric());
        assertEquals("last", telemetry.measure(), "Telemetry defaults to the last recorded value");
    }

    @Test
    void parsesSupportedMetricNames() {
        GateRule rule = method("com.example.Foo.bar");
        rule.setMetric("self");
        assertEquals(GateRule.Metric.SELF_TIME, rule.metric());
        rule.setMetric("count");
        assertEquals(GateRule.Metric.COUNT, rule.metric());
        rule.setMetric("TOTAL");
        assertEquals(GateRule.Metric.TOTAL_TIME, rule.metric());

        rule.setMetric("duration");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, rule::metric);
        assertTrue(e.getMessage().contains("Unknown metric"), e.getMessage());
    }

    @Test
    void rejectsMetricIncompatibleWithRuleKind() {
        GateRule rule = method("com.example.Foo.bar");
        rule.setMetric("avg");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, rule::metric);
        assertTrue(e.getMessage().contains("not supported"), e.getMessage());

        GateRule telemetry = new GateRule();
        telemetry.setTelemetry("heap-used");
        telemetry.setMetric("self");
        assertThrows(IllegalArgumentException.class, telemetry::metric);
    }

    @Test
    void parsesAbsoluteLimitUsingMetricUnit() {
        GateRule time = method("com.example.Foo.bar");
        assertNull(time.absoluteLimit(), "Unset max means no absolute limit");
        time.setMax("500ms");
        assertEquals(500_000_000L, time.absoluteLimit());

        GateRule count = method("com.example.Foo.bar");
        count.setMetric("count");
        count.setMax("1000");
        assertEquals(1000L, count.absoluteLimit());
        count.setMax("500ms");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                count::absoluteLimit);
        assertTrue(e.getMessage().contains("integer"), e.getMessage());

        GateRule heap = new GateRule();
        heap.setTelemetry("heap-used");
        heap.setMax("512MB");
        assertEquals(512L * 1024 * 1024, heap.absoluteLimit());
    }
}
