package io.vlinx.profiler.agent.transform;

import io.vlinx.profiler.agent.probe.CustomProbe;
import io.vlinx.profiler.agent.probe.ProbeDefinitionParser;
import io.vlinx.profiler.agent.probe.ProbeRegistry;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Tests the two safety guardrails in {@link ProbeTransformer}: the forbidden bootstrap-zone guard
 * and the maximum instrumented class cap.
 *
 * <p>The first guardrail prevents injecting unresolvable agent calls into core JDK classes;
 * the second prevents overly broad custom probe patterns (such as {@code com.**}) from stalling
 * application startup.
 *
 * <p>The third guardrail covering {@code BootstrapZoned} built-in probes when the bootstrap layer
 * is installed is tested in {@code io.vlinx.profiler.agent.probe.BootstrapTransformGuardTest}.
 */
class ProbeTransformerGuardTest {

    /**
     * Application class loader that loaded ASM.
     *
     * <p>Passing {@code null} would represent the bootstrap class loader and trigger the
     * bootstrap-zone guard even on ASM classes.
     */
    private static final ClassLoader APP_LOADER =
            ProbeTransformerGuardTest.class.getClassLoader();

    /** Reads real compiled bytecode for {@code internalName}. */
    private static byte[] bytesOf(String internalName) throws IOException {
        try (InputStream in = ProbeTransformerGuardTest.class.getClassLoader()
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

    private static ProbeRegistry registryFor(String inlineDefinition) {
        ProbeRegistry registry = ProbeRegistry.createDefault();
        registry.enableOnly(new String[0]);   // Disable built-in probes; keep only this custom probe.
        registry.register(new CustomProbe(
                ProbeDefinitionParser.parseInline(inlineDefinition).get(0)));
        return registry;
    }

    @Test
    void blocksForbiddenBootstrapClassesAtTransformTime() throws IOException {
        // Bypass definition-time validation by registering directly so we verify that
        // ProbeTransformer independently blocks bootstrap classes at transform time.
        ProbeRegistry registry = registryFor("danger:java.lang.**:hashCode");
        ProbeTransformer transformer = new ProbeTransformer(registry);

        byte[] original = bytesOf("java/lang/String");
        assertNull(transformer.transform(null, "java/lang/String", null, null, original),
                "Classes in java.lang must never be rewritten by custom probes");
        assertEquals(0, transformer.handledClasses(), "Must be rejected before reaching ASM parsing");
    }

    @Test
    void stopsInstrumentingOnceMaxClassesCapIsReached() throws IOException {
        // Cap set to 1: the first matching class is instrumented, the second is skipped.
        ProbeRegistry registry = registryFor("asm:org.objectweb.asm.**:visitEnd");
        ProbeTransformer transformer = new ProbeTransformer(registry, 1);

        byte[] label = bytesOf("org/objectweb/asm/ClassVisitor");
        byte[] type = bytesOf("org/objectweb/asm/MethodVisitor");

        transformer.transform(APP_LOADER, "org/objectweb/asm/ClassVisitor", null, null, label);
        assertEquals(1, transformer.handledClasses());

        assertNull(transformer.transform(APP_LOADER, "org/objectweb/asm/MethodVisitor", null, null,
                        type),
                "Classes beyond the cap must be passed through unchanged");
        assertEquals(1, transformer.handledClasses());
        assertEquals(1, transformer.skippedByCap());
    }

    @Test
    void instrumentsMatchingClassesBelowCap() throws IOException {
        ProbeRegistry registry = registryFor("asm:org.objectweb.asm.**:visitEnd");
        ProbeTransformer transformer = new ProbeTransformer(registry, 100);

        byte[] original = bytesOf("org/objectweb/asm/ClassVisitor");
        byte[] rewritten = transformer.transform(APP_LOADER, "org/objectweb/asm/ClassVisitor", null,
                null, original);
        assertNotNull(rewritten, "ClassVisitor defines visitEnd and should be instrumented");
    }
}
