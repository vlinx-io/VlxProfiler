package io.vlinx.profiler.agent.probe;

import io.vlinx.profiler.agent.transform.ProbeTransformer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Verifies the per-probe bootstrap guardrail in {@link ProbeTransformer}: even when
 * {@link BootstrapLayer} is marked installed, only built-in {@link ProbeRegistry.BootstrapZoned}
 * probes may instrument whitelisted JDK methods, never user-defined {@link CustomProbe} instances.
 */
class BootstrapTransformGuardTest {

    @AfterEach
    void tearDown() {
        BootstrapLayer.resetForTest();
    }

    /** Reads the real class file bytes for {@code internalName}. */
    private static byte[] bytesOf(String internalName) throws IOException {
        try (InputStream in = BootstrapTransformGuardTest.class.getClassLoader()
                .getResourceAsStream(internalName + ".class")) {
            assertNotNull(in, "Could not locate class file for " + internalName);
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
    void customProbesCannotInstrumentJdkClassesEvenWhenBootstrapLayerIsInstalled() throws IOException {
        // Bypass ProbeGuard.conflictOf during definition parsing by registering directly into
        // ProbeRegistry so the final transformer-level guardrail is tested in isolation.
        ProbeRegistry registry = ProbeRegistry.createDefault();
        registry.enableOnly(new String[0]);
        registry.register(new CustomProbe(
                ProbeDefinitionParser.parseInline("sneaky:java.io.FileInputStream:read").get(0)));
        ProbeTransformer transformer = new ProbeTransformer(registry);

        byte[] original = bytesOf("java/io/FileInputStream");
        BootstrapLayer.markInstalledForTest();
        assertNull(transformer.transform(null, "java/io/FileInputStream", null, null, original),
                "Custom probes must never be allowed to instrument bootstrap-loaded JDK classes");
        assertEquals(0, transformer.bootstrapMethods(),
                "No bootstrap methods should be counted when rejected");
    }

    @Test
    void builtInBootstrapProbeInstrumentsWhitelistedClassUnderSameConditions() throws IOException {
        ProbeRegistry registry = ProbeRegistry.createDefault();
        registry.enableOnly(new String[]{"files"});
        ProbeTransformer transformer = new ProbeTransformer(registry);

        byte[] original = bytesOf("java/io/FileInputStream");
        BootstrapLayer.markInstalledForTest();
        assertNotNull(transformer.transform(null, "java/io/FileInputStream", null, null, original),
                "Built-in files probe should instrument whitelisted FileInputStream methods");
        // Whitelisted methods on FileInputStream: open, read([BII)I, and read()I.
        assertEquals(3, transformer.bootstrapMethods());
    }

    @Test
    void noBootstrapMethodsAreInstrumentedWhenBootstrapLayerIsNotInstalled() throws IOException {
        ProbeRegistry registry = ProbeRegistry.createDefault();
        registry.enableOnly(new String[]{"files"});
        ProbeTransformer transformer = new ProbeTransformer(registry);

        byte[] original = bytesOf("java/io/FileInputStream");
        assertNull(transformer.transform(null, "java/io/FileInputStream", null, null, original));
        assertEquals(0, transformer.bootstrapMethods());
    }
}
