package io.vlinx.profiler.engine.objectset;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests parsing and round-trip serialization of {@link SelectionStep} chain specifications. */
class SelectionStepTest {

    @Test
    void parsesCompleteChain() {
        List<SelectionStep> steps = SelectionStep.parse("class:12|in|ofclass:45|retained");
        assertEquals(4, steps.size());
        assertEquals(SelectionStep.Kind.CLASS, steps.get(0).kind());
        assertEquals(12, steps.get(0).classId());
        assertEquals(SelectionStep.Kind.IN, steps.get(1).kind());
        assertEquals(-1, steps.get(1).classId(), "Omitted argument means no class filter");
        assertEquals(45, steps.get(2).classId());
        assertEquals(SelectionStep.Kind.RETAINED, steps.get(3).kind());
    }

    @Test
    void serializationRoundTripsWithParse() {
        String spec = "classname:byte[]|in|dom:7|elements";
        assertEquals(spec, SelectionStep.toSpec(SelectionStep.parse(spec)));
    }

    @Test
    void emptySpecRepresentsEmptySelectionChain() {
        assertTrue(SelectionStep.parse("").isEmpty());
        assertTrue(SelectionStep.parse(null).isEmpty());
        assertTrue(SelectionStep.parse("  ").isEmpty());
    }

    @Test
    void splitsCommaSeparatedObjectIds() {
        SelectionStep step = SelectionStep.parse("objects:3, 4,5").get(0);
        assertArrayEquals(new int[]{3, 4, 5}, step.objectIds());
    }

    @Test
    void rejectsRelativeStepAtStartOfChain() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> SelectionStep.parse("in|class:1"));
        assertTrue(e.getMessage().contains("First step"));
    }

    @Test
    void rejectsAbsoluteStepAfterFirstPosition() {
        assertThrows(IllegalArgumentException.class, () -> SelectionStep.parse("class:1|class:2"));
    }

    @Test
    void rejectsUnrecognizedStepKind() {
        assertThrows(IllegalArgumentException.class, () -> SelectionStep.parse("nosuchstep"));
    }

    @Test
    void preservesSquareBracketsInArrayClassNameArgument() {
        SelectionStep step = SelectionStep.parse("classname:byte[]").get(0);
        assertEquals("byte[]", step.arg());
    }
}
