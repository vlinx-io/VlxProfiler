package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link AnnotationProbe}: dynamic probe ID registration on first encounter and
 * parameter-name vs. positional {@code argN} payload resolution.
 */
class AnnotationProbeTest {

    private static final int PUBLIC = 0x0001;

    /** Stub per-class annotation metadata simulating the bytecode pre-pass. */
    private static final class Facts implements AnnotationProbe.Facts {
        final Map<String, AnnotationProbe.Mark> marks = new HashMap<>();

        @Override
        public AnnotationProbe.Mark markOf(String key) {
            return marks.get(key);
        }
    }

    private static AnnotationProbe.Mark mark(String name, boolean split, String payload,
                                             String... parameterNames) {
        AnnotationProbe.Mark m = new AnnotationProbe.Mark();
        m.name = name;
        m.split = split;
        m.payload = payload;
        m.parameterNames = parameterNames;
        return m;
    }

    private static AnnotationProbe probeWith(Facts facts, ProbeRegistry registry) {
        AnnotationProbe probe = new AnnotationProbe(ClassMatcher.compile("com.acme.tenant.**"),
                registry);
        registry.register(probe);
        probe.beginClass(facts);
        return probe;
    }

    @Test
    void twoMethodsInSameClassCanRegisterDistinctProbes() {
        Facts facts = new Facts();
        facts.marks.put("handle(Ljava/lang/String;I)V",
                mark("tenant", true, "tenantId", "tenantId", "items"));
        facts.marks.put("charge(Ljava/lang/String;I)Ljava/lang/String;",
                mark("billing", false, "plan", "plan", "items"));

        ProbeRegistry registry = ProbeRegistry.createDefault();
        AnnotationProbe probe = probeWith(facts, registry);

        Probe.InterceptPlan tenant = probe.planFor("com/acme/tenant/TenantGateway", "handle",
                "(Ljava/lang/String;I)V", PUBLIC);
        Probe.InterceptPlan billing = probe.planFor("com/acme/tenant/TenantGateway", "charge",
                "(Ljava/lang/String;I)Ljava/lang/String;", PUBLIC);

        assertNotNull(tenant);
        assertNotNull(billing);
        assertNotEquals(tenant.probeId, billing.probeId);
        assertEquals(Probe.InterceptPlan.KIND_SPLIT, tenant.kind);
        assertEquals(Probe.InterceptPlan.KIND_PAYLOAD, billing.kind);
        assertEquals(0, tenant.payloadArgIndex);
        assertEquals(0, billing.payloadArgIndex);

        assertTrue(registry.contains("tenant"));
        assertTrue(registry.contains("billing"));
    }

    @Test
    void sameProbeNameRegistersOnlyOnce() {
        Facts facts = new Facts();
        facts.marks.put("a()V", mark("tenant", false, "", new String[0]));
        facts.marks.put("b()V", mark("tenant", false, "", new String[0]));

        ProbeRegistry registry = ProbeRegistry.createDefault();
        AnnotationProbe probe = probeWith(facts, registry);
        int before = registry.enabledProbes().size();

        Probe.InterceptPlan first = probe.planFor("com/acme/tenant/G", "a", "()V", PUBLIC);
        Probe.InterceptPlan second = probe.planFor("com/acme/tenant/G", "b", "()V", PUBLIC);
        assertEquals(first.probeId, second.probeId);
        assertEquals(before + 1, registry.enabledProbes().size());
    }

    @Test
    void fallsBackToPositionalArgSyntaxWhenParameterNamesAreUnavailable() {
        Facts facts = new Facts();
        // Empty parameterNames simulates compilation without javac -parameters.
        facts.marks.put("handle(Ljava/lang/String;)V", mark("tenant", false, "arg0"));

        AnnotationProbe probe = probeWith(facts, ProbeRegistry.createDefault());
        Probe.InterceptPlan plan = probe.planFor("com/acme/tenant/G", "handle",
                "(Ljava/lang/String;)V", PUBLIC);
        assertEquals(0, plan.payloadArgIndex);
    }

    @Test
    void stillRecordsEventsWithoutPayloadWhenNamedParameterCannotBeResolved() {
        Facts facts = new Facts();
        facts.marks.put("handle(Ljava/lang/String;)V", mark("tenant", false, "tenantId"));

        AnnotationProbe probe = probeWith(facts, ProbeRegistry.createDefault());
        Probe.InterceptPlan plan = probe.planFor("com/acme/tenant/G", "handle",
                "(Ljava/lang/String;)V", PUBLIC);
        assertNotNull(plan, "Events must still be recorded when payload resolution fails");
        assertEquals(-1, plan.payloadArgIndex);
    }

    @Test
    void ignoresNonStringPayloadParameter() {
        Facts facts = new Facts();
        facts.marks.put("handle(I)V", mark("tenant", false, "items", "items"));

        AnnotationProbe probe = probeWith(facts, ProbeRegistry.createDefault());
        Probe.InterceptPlan plan = probe.planFor("com/acme/tenant/G", "handle", "(I)V", PUBLIC);
        assertNotNull(plan);
        assertEquals(-1, plan.payloadArgIndex);
    }

    @Test
    void defaultsProbeNameToSimpleClassNameWhenOmitted() {
        Facts facts = new Facts();
        facts.marks.put("handle()V", mark("", false, "", new String[0]));

        ProbeRegistry registry = ProbeRegistry.createDefault();
        AnnotationProbe probe = probeWith(facts, registry);
        probe.planFor("com/acme/tenant/TenantGateway", "handle", "()V", PUBLIC);
        assertTrue(registry.contains("TenantGateway"));
    }

    @Test
    void skipsAnnotationCollidingWithBuiltInProbeName() {
        Facts facts = new Facts();
        facts.marks.put("handle()V", mark("jdbc", false, "", new String[0]));

        ProbeRegistry registry = ProbeRegistry.createDefault();
        AnnotationProbe probe = probeWith(facts, registry);
        assertNull(probe.planFor("com/acme/tenant/G", "handle", "()V", PUBLIC));
    }

    @Test
    void ignoresUnannotatedMethods() {
        Facts facts = new Facts();
        AnnotationProbe probe = probeWith(facts, ProbeRegistry.createDefault());
        assertNull(probe.planFor("com/acme/tenant/G", "handle", "()V", PUBLIC));
    }

    @Test
    void ignoresClassesOutsideConfiguredScope() {
        AnnotationProbe probe = new AnnotationProbe(
                ClassMatcher.compile("com.acme.tenant.**"), ProbeRegistry.createDefault());
        assertTrue(probe.matchesClass("com/acme/tenant/TenantGateway"));
        assertTrue(!probe.matchesClass("com/acme/rpc/AcmeInvoker"));
    }
}
