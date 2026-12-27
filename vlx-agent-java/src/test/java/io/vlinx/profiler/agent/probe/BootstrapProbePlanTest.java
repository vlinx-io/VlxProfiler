package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies exact interception targets, payload resolution, and default enablement rules for the
 * five bootstrap-zoned JDK probes ({@code files}, {@code sockets}, {@code processes},
 * {@code jndi}, and {@code rmi}).
 */
class BootstrapProbePlanTest {

    private static final int PUBLIC = 0x0001;
    private static final int PRIVATE = 0x0002;
    private static final int STATIC = 0x0008;

    // ---------------- files ----------------

    private final FilesProbe files = new FilesProbe();

    @Test
    void filesProbeCoversNioFileChannelAlongsideClassicStreams() {
        assertTrue(files.matchesClass("sun/nio/ch/FileChannelImpl"));
        assertNotNull(files.planFor("sun/nio/ch/FileChannelImpl", "read",
                "(Ljava/nio/ByteBuffer;)I", PUBLIC));
        assertNotNull(files.planFor("sun/nio/ch/FileChannelImpl", "write",
                "(Ljava/nio/ByteBuffer;)I", PUBLIC));
    }

    @Test
    void filePathIsAttachedToStreamInstanceDuringOpen() {
        // read(byte[], int, int) only receives 'this', so the path must be attached at open(String).
        Probe.InterceptPlan plan = files.planFor("java/io/FileInputStream", "open",
                "(Ljava/lang/String;)V", PRIVATE);
        assertNotNull(plan);
        assertEquals(Probe.InterceptPlan.ATTACH_STORE_RECEIVER, plan.attach);
        assertEquals(0, plan.payloadArgIndex);
    }

    @Test
    void nioFilePathIsAttachedToReturnedFileChannel() {
        // FileChannelImpl.open is a static factory taking the path as parameter 1 and returning the channel.
        Probe.InterceptPlan plan = files.planFor("sun/nio/ch/FileChannelImpl", "open",
                "(Ljava/io/FileDescriptor;Ljava/lang/String;ZZZLjava/io/Closeable;)"
                        + "Ljava/nio/channels/FileChannel;", PUBLIC | STATIC);
        assertNotNull(plan);
        assertEquals(Probe.InterceptPlan.ATTACH_STORE, plan.attach);
        assertEquals(1, plan.payloadArgIndex);
    }

    @Test
    void streamReadAndWriteLookUpAttachedPath() {
        Probe.InterceptPlan read = files.planFor("java/io/FileInputStream", "read", "([BII)I",
                PUBLIC);
        assertNotNull(read);
        assertEquals(Probe.InterceptPlan.ATTACH_LOOKUP, read.attach);
        assertEquals(FilesProbe.EVENT_READ, read.eventType);

        Probe.InterceptPlan write = files.planFor("java/io/FileOutputStream", "write", "([BII)V",
                PUBLIC);
        assertNotNull(write);
        assertEquals(FilesProbe.EVENT_WRITE, write.eventType);
    }

    @Test
    void skipsDelegatingSingleArrayReadOverload() {
        // read(byte[]) delegates directly to read(byte[], 0, len).
        assertNull(files.planFor("java/io/FileInputStream", "read", "([B)I", PUBLIC));
    }

    @Test
    void filesProbeUsesPathPayloadNormalization() {
        assertEquals(ProbePayloadCache.KIND_PATH, files.payloadKind());
    }

    // ---------------- sockets ----------------

    private final SocketsProbe sockets = new SocketsProbe();

    @Test
    void socketsProbeCoversBothStreamSocketImplAndSocketChannel() {
        assertNotNull(sockets.planFor("sun/nio/ch/NioSocketImpl", "read", "([BII)I", PRIVATE));
        assertNotNull(sockets.planFor("sun/nio/ch/SocketChannelImpl", "read",
                "(Ljava/nio/ByteBuffer;)I", PUBLIC));
    }

    @Test
    void remoteAddressIsAttachedDuringConnectRatherThanQueriedUnderLockOnReadWrite() {
        // SocketChannelImpl.getRemoteAddress() acquires stateLock; attaching at connect avoids lock contention.
        Probe.InterceptPlan plan = sockets.planFor("sun/nio/ch/SocketChannelImpl", "connect",
                "(Ljava/net/SocketAddress;)Z", PUBLIC);
        assertNotNull(plan);
        assertEquals(Probe.InterceptPlan.ATTACH_STORE_RECEIVER, plan.attach);
        assertEquals(0, plan.payloadObjectArgIndex);
    }

    @Test
    void socketAddressPayloadAvoidsReverseDnsLookup() {
        // Uses getHostString() rather than getHostName() so unresolved addresses never trigger DNS queries.
        assertEquals("db-01.internal:5432",
                sockets.resolvePayload(InetSocketAddress.createUnresolved("db-01.internal", 5432)));
        assertNull(sockets.resolvePayload("not-an-address"));
        assertNull(sockets.resolvePayload(null));
    }

    @Test
    void socketsProbeUsesAddressPayloadNormalization() {
        assertEquals(ProbePayloadCache.KIND_ADDRESS, sockets.payloadKind());
    }

    // ---------------- processes ----------------

    private final ProcessesProbe processes = new ProcessesProbe();

    @Test
    void processesProbeInterceptsStartAndSkipsCommandMutation() {
        assertNotNull(processes.planFor("java/lang/ProcessBuilder", "start",
                "()Ljava/lang/Process;", PUBLIC));
        assertNull(processes.planFor("java/lang/ProcessBuilder", "command",
                "()Ljava/util/List;", PUBLIC));
    }

    @Test
    void processPayloadOmitsCommandLineArguments() {
        ProcessBuilder builder = new ProcessBuilder("/usr/local/bin/ffmpeg", "-i", "in.mp4",
                "--token", "s3cr3t");
        String payload = processes.resolvePayload(builder);
        assertEquals("ffmpeg", payload);
        // Command-line arguments may contain secrets or tokens and must never enter snapshots.
        assertTrue(payload.indexOf(' ') < 0);
        assertTrue(!payload.contains("s3cr3t"));
        assertTrue(!payload.contains("--token"));
        assertTrue(!payload.contains("in.mp4"));
    }

    @Test
    void executablesAtDifferentPathsGroupByBaseName() {
        assertEquals("ffmpeg", ProcessesProbe.baseName("/usr/local/bin/ffmpeg"));
        assertEquals("ffmpeg", ProcessesProbe.baseName("/opt/homebrew/bin/ffmpeg"));
        assertEquals("ffmpeg", ProcessesProbe.baseName("ffmpeg"));
        assertEquals("git.exe", ProcessesProbe.baseName("C:\\Program Files\\Git\\bin\\git.exe"));
        assertNull(ProcessesProbe.baseName(null));
        assertNull(ProcessesProbe.baseName(""));
    }

    // ---------------- jndi ----------------

    private final JndiProbe jndi = new JndiProbe();

    @Test
    void jndiProbeInterceptsLookupRatherThanContextConstruction() {
        assertNotNull(jndi.planFor("javax/naming/InitialContext", "lookup",
                "(Ljava/lang/String;)Ljava/lang/Object;", PUBLIC));
        assertNull(jndi.planFor("javax/naming/InitialContext", "<init>",
                "(Ljava/util/Hashtable;)V", PUBLIC));
        assertNull(jndi.planFor("javax/naming/InitialContext", "close", "()V", PUBLIC));
    }

    @Test
    void jndiProbeSkipsNameObjectOverload() {
        // Extracting a string from javax.naming.Name requires invoking arbitrary user toString() code.
        assertNull(jndi.planFor("javax/naming/InitialContext", "lookup",
                "(Ljavax/naming/Name;)Ljava/lang/Object;", PUBLIC));
    }

    @Test
    void jndiNamesKeepRawPayloadsWithoutAddressNormalization() {
        // Scheme-prefixed JNDI URLs (e.g. rmi://10.0.3.24 vs. rmi://99.0.3.24) must not have IP
        // octets collapsed by host-number address normalization.
        assertEquals(ProbePayloadCache.KIND_RAW, jndi.payloadKind());
    }

    // ---------------- rmi ----------------

    private final RmiProbe rmi = new RmiProbe();

    @Test
    void rmiProbeInterceptsReflectiveUnicastRefInvoke() {
        Probe.InterceptPlan plan = rmi.planFor("sun/rmi/server/UnicastRef", "invoke",
                "(Ljava/rmi/Remote;Ljava/lang/reflect/Method;[Ljava/lang/Object;J)"
                        + "Ljava/lang/Object;", PUBLIC);
        assertNotNull(plan);
        assertEquals(1, plan.payloadObjectArgIndex);
    }

    @Test
    void rmiProbeSkipsLegacyRemoteCallOverloads() {
        assertNull(rmi.planFor("sun/rmi/server/UnicastRef", "invoke",
                "(Ljava/rmi/server/RemoteCall;)V", PUBLIC));
        assertNull(rmi.planFor("sun/rmi/server/UnicastRef", "newCall",
                "(Ljava/rmi/server/RemoteObject;[Ljava/rmi/server/Operation;IJ)"
                        + "Ljava/rmi/server/RemoteCall;", PUBLIC));
    }

    @Test
    void rmiPayloadFormatsDeclaringSimpleNameAndMethodName() throws Exception {
        java.lang.reflect.Method method = java.util.List.class.getMethod("get", int.class);
        assertEquals("List.get", rmi.resolvePayload(method));
        assertNull(rmi.resolvePayload("not-a-method"));
    }

    // ---------------- Registration & Default State ----------------

    @Test
    void bootstrapProbesAreRegisteredButDisabledByDefault() {
        ProbeRegistry registry = ProbeRegistry.createDefault();
        for (String name : new String[]{"files", "sockets", "processes", "jndi", "rmi"}) {
            assertTrue(registry.contains(name), name + " should be registered");
        }
        for (Probe probe : registry.enabledProbes()) {
            assertTrue(!(probe instanceof ProbeRegistry.BootstrapZoned),
                    probe.name() + " instruments JDK classes and must not be enabled by default");
        }
        assertTrue(!registry.needsBootstrapLayer());
    }

    @Test
    void bootstrapLayerIsRequestedOnlyWhenBootstrapProbeIsExplicitlyEnabled() {
        ProbeRegistry registry = ProbeRegistry.createDefault();
        registry.enableOnly(new String[]{"jdbc", "files"});
        assertTrue(registry.needsBootstrapLayer());

        ProbeRegistry onlyJdbc = ProbeRegistry.createDefault();
        onlyJdbc.enableOnly(new String[]{"jdbc"});
        assertTrue(!onlyJdbc.needsBootstrapLayer());
    }
}
