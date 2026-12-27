package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Verifies {@link RedisProbe} interception plans and payload attachment across Jedis 2, 3, and 4+.
 *
 * <p>Each Jedis major version uses a distinct {@code sendCommand} sink signature; missing or
 * mis-targeting a signature silently produces empty payloads rather than throwing errors, so each
 * terminal overload and delegating overload is verified explicitly here.
 */
class RedisProbePlanTest {

    private static final int PUBLIC = 0x0001;
    private static final String CONNECTION = "redis/clients/jedis/Connection";
    private final RedisProbe probe = new RedisProbe();

    @Test
    void jedis2AttachesPayloadToReturnedConnection() {
        Probe.InterceptPlan plan = probe.planFor(CONNECTION, "sendCommand",
                "(Lredis/clients/jedis/Protocol$Command;[[B)Lredis/clients/jedis/Connection;",
                PUBLIC);
        assertNotNull(plan);
        assertEquals(Probe.InterceptPlan.ATTACH_STORE_OBJECT, plan.attach);
        assertEquals(0, plan.payloadObjectArgIndex, "Command is at argument 0");
        assertEquals(1, plan.payloadObjectArgIndex2, "Keys byte[][] is at argument 1");
    }

    @Test
    void jedis3ReturnsVoidSoAttachesToReceiver() {
        Probe.InterceptPlan plan = probe.planFor(CONNECTION, "sendCommand",
                "(Lredis/clients/jedis/commands/ProtocolCommand;[[B)V", PUBLIC);
        assertNotNull(plan);
        assertEquals(Probe.InterceptPlan.ATTACH_STORE_RECEIVER, plan.attach);
        assertEquals(0, plan.payloadObjectArgIndex);
        assertEquals(1, plan.payloadObjectArgIndex2, "Keys byte[][] remains at argument 1 when attaching to receiver");
    }

    @Test
    void jedis4ExtractsCommandAndKeyFromCommandArguments() {
        Probe.InterceptPlan plan = probe.planFor(CONNECTION, "sendCommand",
                "(Lredis/clients/jedis/CommandArguments;)V", PUBLIC);
        assertNotNull(plan);
        assertEquals(Probe.InterceptPlan.ATTACH_STORE_RECEIVER, plan.attach);
        assertEquals(0, plan.payloadObjectArgIndex);
        assertEquals(-1, plan.payloadObjectArgIndex2, "Single CommandArguments parameter; second argument index must be -1");
    }

    @Test
    void delegatingOverloadsAreNotIntercepted() {
        // String... overload encodes bytes and delegates to byte[][]; intercepting both attaches twice
        assertNull(probe.planFor(CONNECTION, "sendCommand",
                "(Lredis/clients/jedis/commands/ProtocolCommand;[Ljava/lang/String;)V", PUBLIC));
        assertNull(probe.planFor(CONNECTION, "sendCommand",
                "(Lredis/clients/jedis/commands/ProtocolCommand;)V", PUBLIC));
        // Jedis 4 Rawable overloads pack into CommandArguments and delegate
        assertNull(probe.planFor(CONNECTION, "sendCommand",
                "(Lredis/clients/jedis/commands/ProtocolCommand;Lredis/clients/jedis/args/Rawable;)V",
                PUBLIC));
    }

    @Test
    void replyReadersAndJedis4GetOneLookUpAttachedPayloadFromReceiver() {
        for (String reader : new String[]{"getBulkReply", "getStatusCodeReply",
                "getMultiBulkReply", "getIntegerReply"}) {
            Probe.InterceptPlan plan = probe.planFor(CONNECTION, reader, "()Ljava/lang/Object;",
                    PUBLIC);
            assertNotNull(plan, reader);
            assertEquals(Probe.InterceptPlan.ATTACH_LOOKUP, plan.attach, reader);
        }
        Probe.InterceptPlan getOne = probe.planFor(CONNECTION, "getOne", "()Ljava/lang/Object;",
                PUBLIC);
        assertNotNull(getOne, "Jedis 4 executeCommand reads replies via getOne()");
        assertEquals(Probe.InterceptPlan.ATTACH_LOOKUP, getOne.attach);
        assertNull(probe.planFor(CONNECTION, "flush", "()V", PUBLIC), "flush alone is not a full round trip");
    }

    @Test
    void payloadCombinesCommandAndKeyAndAppendsExtraCountForMultiKeyCommands() {
        byte[][] single = {"user:1".getBytes()};
        byte[][] multi = {"user:1".getBytes(), "user:2".getBytes(), "user:3".getBytes()};
        assertEquals("GET user:1", probe.resolvePayload(FakeCommand.GET, single));
        assertEquals("MGET user:1 +2", probe.resolvePayload(FakeCommand.MGET, multi));
        assertEquals("SET user:1", probe.resolvePayload(FakeCommand.SET, multi),
                "Trailing SET arguments are values/options rather than extra keys");
    }

    /** Stub for Protocol.Command; RedisProbe inspects Enum.name(). */
    private enum FakeCommand {
        GET, MGET, SET
    }
}
