package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Tests {@link CustomProbe} interception planning and class-load-time signature validation.
 *
 * <p>Validating getter chains against method descriptors during class loading prevents silent
 * runtime failures that would otherwise render empty payloads indistinguishable from an idle probe.
 */
class CustomProbePlanTest {

    private static final int PUBLIC = 0x0001;
    private static final int STATIC = 0x0008;
    private static final int ABSTRACT = 0x0400;

    private static CustomProbe probe(String payload) {
        String inline = "acme:com.acme.rpc.**:invoke"
                + (payload == null ? "" : ":" + payload);
        return new CustomProbe(ProbeDefinitionParser.parseInline(inline).get(0));
    }

    @Test
    void stringArgumentUsesDirectZeroAllocationPath() {
        Probe.InterceptPlan plan = probe("arg0").planFor("com/acme/rpc/AcmeInvoker", "invoke",
                "(Ljava/lang/String;)V", PUBLIC);
        assertNotNull(plan);
        // payloadArgIndex passes the String argument directly in bytecode without allocation or reflection
        assertEquals(0, plan.payloadArgIndex);
        assertEquals(-1, plan.payloadObjectArgIndex);
    }

    @Test
    void nonStringArgumentWithoutGetterChainIsSkippedImmediately() {
        // Formatting an arbitrary object without a getter would invoke user toString() on the hot path
        assertNull(probe("arg0").planFor("com/acme/rpc/AcmeInvoker", "invoke",
                "(Lcom/acme/rpc/RpcInvocation;)V", PUBLIC));
    }

    @Test
    void getterChainOnObjectArgumentUsesObjectCallbackPath() {
        Probe.InterceptPlan plan = probe("arg0.getMethodName()").planFor(
                "com/acme/rpc/AcmeInvoker", "invoke", "(Lcom/acme/rpc/RpcInvocation;)V", PUBLIC);
        assertNotNull(plan);
        assertEquals(0, plan.payloadObjectArgIndex);
        assertEquals(-1, plan.payloadArgIndex);
    }

    @Test
    void outOfBoundsArgumentIndexIsSkipped() {
        assertNull(probe("arg3.getMethodName()").planFor("com/acme/rpc/AcmeInvoker", "invoke",
                "(Lcom/acme/rpc/RpcInvocation;)V", PUBLIC));
    }

    @Test
    void getterChainOnPrimitiveArgumentIsSkipped() {
        assertNull(probe("arg0.getMethodName()").planFor("com/acme/rpc/AcmeInvoker", "invoke",
                "(IJ)V", PUBLIC));
    }

    @Test
    void receiverChainOnStaticMethodIsSkipped() {
        assertNull(probe("this.getName()").planFor("com/acme/rpc/AcmeInvoker", "invoke",
                "(Ljava/lang/String;)V", PUBLIC | STATIC));
    }

    @Test
    void receiverChainUsesSentinelReceiverIndex() {
        Probe.InterceptPlan plan = probe("this.getName()").planFor("com/acme/rpc/AcmeInvoker",
                "invoke", "()V", PUBLIC);
        assertNotNull(plan);
        assertEquals(CustomProbe.RECEIVER_ARG, plan.payloadObjectArgIndex);
    }

    @Test
    void abstractMethodsAreNotInstrumented() {
        assertNull(probe("arg0").planFor("com/acme/rpc/AcmeInvoker", "invoke",
                "(Ljava/lang/String;)V", PUBLIC | ABSTRACT));
    }

    @Test
    void unmatchedMethodNamesAreSkipped() {
        assertNull(probe("arg0").planFor("com/acme/rpc/AcmeInvoker", "call",
                "(Ljava/lang/String;)V", PUBLIC));
    }

    @Test
    void ruleWithoutPayloadChainRecordsDurationOnly() {
        Probe.InterceptPlan plan = probe(null).planFor("com/acme/rpc/AcmeInvoker", "invoke",
                "()V", PUBLIC);
        assertNotNull(plan);
        assertEquals(-1, plan.payloadArgIndex);
        assertEquals(-1, plan.payloadObjectArgIndex);
    }

    @Test
    void splitRuleMarksProbeAsSplitAndEmitsSplitPlan() {
        CustomProbe split = new CustomProbe(ProbeDefinitionParser.parseInline(
                "job:com.acme.job.*Job:run:this.getJobName():split").get(0));
        assertEquals(true, split.isSplit());
        Probe.InterceptPlan plan = split.planFor("com/acme/job/CleanupJob", "run", "()V", PUBLIC);
        assertNotNull(plan);
        assertEquals(Probe.InterceptPlan.KIND_SPLIT, plan.kind);
    }
}
