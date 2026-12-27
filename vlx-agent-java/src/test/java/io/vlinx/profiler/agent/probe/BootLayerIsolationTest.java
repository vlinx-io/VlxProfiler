package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that bootstrap-layer class files contain zero references to agent-classloader classes
 * or third-party dependencies, and that their entry method signatures match {@link ProbeRuntime}.
 *
 * <p>Bootstrap-layer classes are loaded by the bootstrap class loader, which can only see JDK
 * modules and {@code vlx-agent-boot.jar}. Any reference to {@code io.vlinx.profiler.agent.*} in
 * their constant pool would trigger {@link NoClassDefFoundError} inside instrumented JDK classes
 * such as {@code FileInputStream.read}.
 */
class BootLayerIsolationTest {

    private static final String[] BOOT_CLASSES = {
            "io/vlinx/profiler/boot/BootProbeRuntime.class",
            "io/vlinx/profiler/boot/BootProbeSink.class",
    };

    @Test
    void bootClassConstantPoolsContainNoAgentPackageReferences() throws IOException {
        for (String resource : BOOT_CLASSES) {
            byte[] bytes = read(resource);
            assertNotNull(bytes, "Missing " + resource + "; check vlx-agent-boot build output");
            assertFalse(contains(bytes, "io/vlinx/profiler/agent"),
                    resource + " references an agent-side class; bootstrap classes cannot resolve "
                            + "agent classloader types at runtime");
            assertFalse(contains(bytes, "io.vlinx.profiler.agent"),
                    resource + " contains a dotted agent-side class name reference");
        }
    }

    @Test
    void bootLayerDependsOnlyOnJdkClasses() throws IOException {
        byte[] bytes = read(BOOT_CLASSES[0]);
        assertNotNull(bytes);
        assertFalse(contains(bytes, "org/objectweb/asm"),
                "Bootstrap layer must not reference ASM");
        assertFalse(contains(bytes, "org/junit"),
                "Bootstrap layer must not reference test frameworks");
    }

    @Test
    void bootAndAgentEntryMethodDescriptorsMatchExactly() {
        // Instrumented bytecode switches only the target owner between BootProbeRuntime and
        // ProbeRuntime while sharing identical method names and descriptors.
        assertEquals("io/vlinx/profiler/boot/BootProbeRuntime",
                io.vlinx.profiler.boot.BootProbeRuntime.INTERNAL_NAME);
        assertTrue(hasStatic("onEnter", int.class, int.class, String.class));
        assertTrue(hasStatic("onEnterObject", int.class, int.class, Object.class));
        assertTrue(hasStatic("onEnterAttached", int.class, int.class, Object.class));
        assertTrue(hasStatic("onExit", int.class, int.class, long.class, boolean.class));
        assertTrue(hasStatic("onAttachPayload", int.class, Object.class, String.class));
        assertTrue(hasStatic("onAttachPayloadObject", int.class, Object.class, Object.class,
                Object.class));
    }

    private static boolean hasStatic(String name, Class<?>... params) {
        try {
            java.lang.reflect.Method boot =
                    io.vlinx.profiler.boot.BootProbeRuntime.class.getMethod(name, params);
            java.lang.reflect.Method agent = ProbeRuntime.class.getMethod(name, params);
            return boot.getReturnType() == agent.getReturnType();
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    private static byte[] read(String resource) throws IOException {
        try (InputStream in = BootLayerIsolationTest.class.getClassLoader()
                .getResourceAsStream(resource)) {
            if (in == null) {
                return null;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int n;
            while ((n = in.read(buffer)) > 0) {
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static boolean contains(byte[] haystack, String needle) {
        byte[] pattern = needle.getBytes(StandardCharsets.UTF_8);
        outer:
        for (int i = 0; i + pattern.length <= haystack.length; i++) {
            for (int j = 0; j < pattern.length; j++) {
                if (haystack[i + j] != pattern[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }
}
