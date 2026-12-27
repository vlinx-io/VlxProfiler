package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the method-level granularity and deny-list invariants of {@link BootstrapWhitelist}.
 */
class BootstrapWhitelistTest {

    /**
     * Pin the exact whitelist entry count so any addition to the bootstrap whitelist requires an
     * explicit, reviewed test update.
     */
    private static final int EXPECTED_ENTRIES = 20;

    @Test
    void whitelistSizeMatchesPinnedCount() {
        assertEquals(EXPECTED_ENTRIES, BootstrapWhitelist.size());
    }

    @Test
    void whitelistAndDenyListAreDisjoint() {
        assertTrue(BootstrapWhitelist.size() > 0);
        for (String never : BootstrapWhitelist.neverList()) {
            for (String covered : BootstrapWhitelist.coveredClasses()) {
                assertFalse(covered.startsWith(never),
                        "Whitelisted class " + covered + " collides with deny prefix " + never);
            }
        }
    }

    @Test
    void reentrancyGuardDependenciesAreNeverAllowed() {
        assertFalse(BootstrapWhitelist.coversClass("java/lang/ThreadLocal"));
        assertFalse(BootstrapWhitelist.allows("java/lang/ThreadLocal", "get",
                "()Ljava/lang/Object;"));
        assertFalse(BootstrapWhitelist.coversClass("java/util/concurrent/atomic/AtomicLong"));
        assertFalse(BootstrapWhitelist.allows("java/util/concurrent/atomic/AtomicLong",
                "incrementAndGet", "()J"));
    }

    @Test
    void allowsExplicitlyWhitelistedMethods() {
        assertTrue(BootstrapWhitelist.allows("java/io/FileInputStream", "read", "([BII)I"));
        assertTrue(BootstrapWhitelist.allows("java/io/FileOutputStream", "write", "([BII)V"));
        assertTrue(BootstrapWhitelist.allows("java/lang/ProcessBuilder", "start",
                "()Ljava/lang/Process;"));
        assertTrue(BootstrapWhitelist.allows("sun/nio/ch/SocketChannelImpl", "read",
                "(Ljava/nio/ByteBuffer;)I"));
    }

    @Test
    void rejectsUnlistedMethodsOnWhitelistedClasses() {
        assertTrue(BootstrapWhitelist.coversClass("java/io/FileInputStream"));
        assertFalse(BootstrapWhitelist.allows("java/io/FileInputStream", "close", "()V"));
        assertFalse(BootstrapWhitelist.allows("java/io/FileInputStream", "available", "()I"));
        assertFalse(BootstrapWhitelist.allows("java/io/FileInputStream", "skip", "(J)J"));
        assertFalse(BootstrapWhitelist.allows("java/lang/ProcessBuilder", "command",
                "()Ljava/util/List;"));
    }

    @Test
    void rejectsMismatchedDescriptorOverloads() {
        assertFalse(BootstrapWhitelist.allows("java/io/FileInputStream", "read", "([B)I"));
    }

    @Test
    void descriptorWildcardEntriesMatchAcrossJdkSignatureVariants() {
        assertTrue(BootstrapWhitelist.allows("sun/nio/ch/FileChannelImpl", "open",
                "(Ljava/io/FileDescriptor;Ljava/lang/String;ZZZLjava/io/Closeable;)"
                        + "Ljava/nio/channels/FileChannel;"));
        assertTrue(BootstrapWhitelist.allows("sun/nio/ch/FileChannelImpl", "open",
                "(Ljava/io/FileDescriptor;Ljava/lang/String;ZZZZLjava/io/Closeable;)"
                        + "Ljava/nio/channels/FileChannel;"));
        assertFalse(BootstrapWhitelist.allows("sun/nio/ch/FileChannelImpl", "force", "(Z)V"));
    }

    @Test
    void coversWhitelistedJndiAndRmiMethodsOnly() {
        assertTrue(BootstrapWhitelist.allows("javax/naming/InitialContext", "lookup",
                "(Ljava/lang/String;)Ljava/lang/Object;"));
        assertTrue(BootstrapWhitelist.allows("sun/rmi/server/UnicastRef", "invoke",
                "(Ljava/rmi/Remote;Ljava/lang/reflect/Method;[Ljava/lang/Object;J)"
                        + "Ljava/lang/Object;"));
        assertFalse(BootstrapWhitelist.allows("javax/naming/InitialContext", "lookup",
                "(Ljavax/naming/Name;)Ljava/lang/Object;"));
        assertFalse(BootstrapWhitelist.allows("sun/rmi/server/UnicastRef", "invoke",
                "(Ljava/rmi/server/RemoteCall;)V"));
    }

    @Test
    void rejectsClassesOutsideWhitelist() {
        assertFalse(BootstrapWhitelist.coversClass("java/lang/String"));
        assertFalse(BootstrapWhitelist.coversClass("java/net/Socket"));
        assertFalse(BootstrapWhitelist.coversClass("jdk/internal/misc/Unsafe"));
        assertFalse(BootstrapWhitelist.coversClass(null));
        assertFalse(BootstrapWhitelist.allows(null, "read", "()I"));
    }

    @Test
    void userProbeDefinitionsStillCannotTargetJdkPackages() {
        assertEquals("java", ProbeGuard.conflictOf(ClassMatcher.compile("java.**")));
        assertEquals("sun", ProbeGuard.conflictOf(ClassMatcher.compile("sun.nio.ch.**")));
    }
}
