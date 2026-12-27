package io.vlinx.profiler.server.api;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests for {@link MonitorsApi#readableClassName(String)}.
 *
 * <p>JVM array class descriptors such as {@code [I} are unreadable in the UI and appear frequently
 * when code synchronizes on array instances.
 */
class MonitorsApiNameTest {

    @Test
    void ordinaryClassesReplaceSlashesWithDots() {
        assertEquals("java.lang.Object", MonitorsApi.readableClassName("java/lang/Object"));
        assertEquals("Demo$Inner", MonitorsApi.readableClassName("Demo$Inner"));
    }

    @Test
    void arrayDescriptorsFormatAsReadableJavaTypes() {
        assertEquals("int[]", MonitorsApi.readableClassName("[I"));
        assertEquals("byte[]", MonitorsApi.readableClassName("[B"));
        assertEquals("java.lang.String[]", MonitorsApi.readableClassName("[Ljava/lang/String;"));
        assertEquals("java.lang.Object[][]", MonitorsApi.readableClassName("[[Ljava/lang/Object;"));
    }

    @Test
    void nullOrEmptyNamesReturnEmptyString() {
        assertEquals("", MonitorsApi.readableClassName(null));
        assertEquals("", MonitorsApi.readableClassName(""));
    }
}
