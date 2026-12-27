package io.vlinx.profiler.agent.transform;

import io.vlinx.profiler.agent.probe.CustomProbe;
import io.vlinx.profiler.agent.probe.Probe;
import io.vlinx.profiler.agent.probe.ProbeDefinitionParser;
import io.vlinx.profiler.agent.probe.ProbeRegistry;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that when two probes match the same class, each probe still claims its own methods.
 *
 * <p>Regression test for a prior bug where class transformation stopped after the first matching
 * probe: whenever a user-defined custom probe pattern overlapped a built-in probe's class range
 * (such as {@code org.h2.**} overlapping the JDBC probe), none of the custom rules fired and no
 * warning was emitted.
 *
 * <p>Method ownership is now resolved per method rather than per class.
 */
class ProbeOverlapTest {

    /** Application class loader that loaded ASM; passed to satisfy class-loader reachability checks. */
    private static final ClassLoader APP_LOADER = ProbeOverlapTest.class.getClassLoader();

    /** Stub probe matching a class prefix and claiming only explicitly listed method names. */
    private static final class NamedProbe implements Probe, ProbeRegistry.PrefixHinted {
        private final String name;
        private final String prefix;
        private final List<String> methods;
        final List<String> claimed = new ArrayList<>();

        NamedProbe(String name, String prefix, String... methods) {
            this.name = name;
            this.prefix = prefix;
            this.methods = java.util.Arrays.asList(methods);
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String displayName() {
            return name;
        }

        @Override
        public String[] classPrefixes() {
            return new String[]{prefix};
        }

        @Override
        public boolean matchesClass(String internalClassName) {
            return internalClassName.startsWith(prefix);
        }

        @Override
        public InterceptPlan planFor(String internalClassName, String methodName,
                                     String descriptor, int access) {
            if (!methods.contains(methodName)) {
                return null;
            }
            claimed.add(methodName);
            return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, 0, -1);
        }
    }

    private static byte[] bytesOf(String internalName) throws IOException {
        try (InputStream in = ProbeOverlapTest.class.getClassLoader()
                .getResourceAsStream(internalName + ".class")) {
            assertNotNull(in, "Missing class file resource for " + internalName);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    @Test
    void twoProbesMatchingSameClassEachClaimTheirOwnMethods() throws IOException {
        // Register two probes matching org/objectweb/asm/ that target distinct methods.
        NamedProbe builtin = new NamedProbe("builtin", "org/objectweb/asm/", "visitEnd");
        NamedProbe custom = new NamedProbe("custom", "org/objectweb/asm/", "visitAttribute");

        ProbeRegistry registry = ProbeRegistry.createDefault();
        registry.enableOnly(new String[0]);
        registry.register(builtin);
        registry.register(custom);

        ProbeTransformer transformer = new ProbeTransformer(registry);
        byte[] rewritten = transformer.transform(APP_LOADER, "org/objectweb/asm/ClassVisitor", null,
                null, bytesOf("org/objectweb/asm/ClassVisitor"));

        assertNotNull(rewritten, "Class should be instrumented");
        assertTrue(builtin.claimed.contains("visitEnd"), "First registered probe should claim visitEnd");
        // Second probe must not be starved simply because the first probe matched the class.
        assertTrue(custom.claimed.contains("visitAttribute"),
                "Second registered probe should claim visitAttribute, actual claimed: " + custom.claimed);
    }

    @Test
    void customProbeOverlappingBuiltinProbeStillClaimsUnclaimedMethods() throws IOException {
        NamedProbe builtin = new NamedProbe("builtin", "org/objectweb/asm/", "visitEnd");
        CustomProbe custom = new CustomProbe(ProbeDefinitionParser.parseInline(
                "mine:org.objectweb.asm.**:visitAttribute").get(0));

        ProbeRegistry registry = ProbeRegistry.createDefault();
        registry.enableOnly(new String[0]);
        registry.register(builtin);
        registry.register(custom);

        ProbeTransformer transformer = new ProbeTransformer(registry);
        transformer.transform(APP_LOADER, "org/objectweb/asm/ClassVisitor", null, null,
                bytesOf("org/objectweb/asm/ClassVisitor"));

        assertEquals(1, custom.instrumentedMethods(),
                "Custom probe must instrument visitAttribute despite class-range overlap");
    }
}
