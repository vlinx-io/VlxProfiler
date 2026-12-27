package io.vlinx.profiler.engine.objectset;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Tests formatting of JVMTI class names and array descriptors into Java source notation. */
class ClassNamesTest {

    @Test
    void ordinaryClassReplacesSlashesWithDots() {
        assertEquals("java.util.ArrayList", ClassNames.pretty("java/util/ArrayList"));
        assertEquals("com.demo.Cache$Entry", ClassNames.pretty("com/demo/Cache$Entry"));
    }

    @Test
    void primitiveArraysFormatAsSourceSyntax() {
        assertEquals("byte[]", ClassNames.pretty("[B"));
        assertEquals("int[]", ClassNames.pretty("[I"));
        assertEquals("long[][]", ClassNames.pretty("[[J"));
        assertEquals("boolean[]", ClassNames.pretty("[Z"));
        assertEquals("char[]", ClassNames.pretty("[C"));
        assertEquals("double[]", ClassNames.pretty("[D"));
        assertEquals("float[]", ClassNames.pretty("[F"));
        assertEquals("short[]", ClassNames.pretty("[S"));
    }

    @Test
    void referenceArraysFormatAsSourceSyntax() {
        assertEquals("java.lang.Object[]", ClassNames.pretty("[Ljava/lang/Object;"));
        assertEquals("java.lang.String[][]", ClassNames.pretty("[[Ljava/lang/String;"));
    }

    @Test
    void formattingIsIdempotentForSourceNames() {
        assertEquals("byte[]", ClassNames.pretty("byte[]"));
        assertEquals("java.util.HashMap", ClassNames.pretty("java.util.HashMap"));
    }

    @Test
    void emptyAndMalformedInputsPassThroughSafely() {
        assertEquals("", ClassNames.pretty(null));
        assertEquals("", ClassNames.pretty(""));
        assertEquals("[[", ClassNames.pretty("[["));
    }
}
