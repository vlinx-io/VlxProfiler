package io.vlinx.profiler.agent.transform;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;

import java.io.IOException;
import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Verifies that {@link SafeClassWriter} <b>never calls {@code Class.forName} on the class
 * currently being transformed</b> when computing common supertypes.
 *
 * <p>Calling {@code Class.forName} on a class while the JVM is in the middle of defining it
 * triggers a fatal {@code LinkageError} ("attempted duplicate class definition") that aborts
 * application startup.
 */
class SafeClassWriterTest {

    /** Use an existing class name as the target currently being transformed. */
    private static final String SELF = "io/vlinx/profiler/agent/transform/SafeClassWriterTest";

    @Test
    void doesNotLoadClassCurrentlyBeingTransformed() throws IOException {
        SafeClassWriter writer = new SafeClassWriter(readerFor(SELF),
                SafeClassWriterTest.class.getClassLoader(), 0, SELF);
        // Unrelated resolvable types compute their exact common superclass.
        assertEquals("java/lang/Number",
                writer.getCommonSuperClass("java/lang/Integer", "java/lang/Long"));
        // Whenever either type matches currentClass, return java/lang/Object without calling Class.forName.
        assertEquals("java/lang/Object", writer.getCommonSuperClass(SELF, "java/lang/Integer"));
        assertEquals("java/lang/Object", writer.getCommonSuperClass("java/lang/Integer", SELF));
    }

    @Test
    void fallsBackToClassNameFromReaderWhenNotSpecified() throws IOException {
        // The 3-arg constructor must derive currentClass from ClassReader so existing callers stay protected.
        SafeClassWriter writer = new SafeClassWriter(readerFor(SELF),
                SafeClassWriterTest.class.getClassLoader(), 0);
        assertEquals("java/lang/Object", writer.getCommonSuperClass(SELF, "java/lang/Integer"));
    }

    @Test
    void fallsBackToObjectWhenTypeCannotBeResolved() throws IOException {
        SafeClassWriter writer = new SafeClassWriter(readerFor(SELF),
                SafeClassWriterTest.class.getClassLoader(), 0, SELF);
        assertEquals("java/lang/Object",
                writer.getCommonSuperClass("com/nowhere/Missing", "java/lang/Integer"));
    }

    private static ClassReader readerFor(String internalName) throws IOException {
        try (InputStream in = SafeClassWriterTest.class.getClassLoader()
                .getResourceAsStream(internalName + ".class")) {
            assertNotNull(in, "Missing bytecode resource for " + internalName);
            return new ClassReader(in);
        }
    }
}
