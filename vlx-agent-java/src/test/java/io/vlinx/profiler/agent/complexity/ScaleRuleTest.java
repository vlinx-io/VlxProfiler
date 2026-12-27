package io.vlinx.profiler.agent.complexity;

import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.AbstractCollection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class ScaleRuleTest {
    @Test void numericAndExpressionsUseDescriptorParameterPositions() {
        ScaleRule rule = ScaleRule.compile("max(p0 * 2 + p1, length(p2))", "(IJLjava/lang/String;)J");
        assertEquals(13, rule.extract(new Object[] {5, 3L, "test"}));
        assertEquals(4, ScaleRule.compile("(p0 + 2) / 2", "(I)V").extract(new Object[] {6}));
        assertEquals(2, ScaleRule.compile("p0 % 3", "(I)V").extract(new Object[] {5}));
        assertEquals(0, ScaleRule.compile("min(p0, 0)", "(I)V").extract(new Object[] {10}));
    }
    @Test void arraysStringsCollectionsAndMapsUseSizeWithoutRetainingValues() {
        assertEquals(7, ScaleRule.compile("length(p0)", "([I)V").extract(new Object[] {new int[7]}));
        assertEquals(2, ScaleRule.compile("length(p0)", "(Ljava/lang/String;)V").extract(new Object[] {"😀"}));
        assertEquals(3, ScaleRule.compile("size(p0)", "(Ljava/util/List;)V").extract(new Object[] {List.of(1, 2, 3)}));
        assertEquals(1, ScaleRule.compile("size(p0)", "(Ljava/util/Map;)V").extract(new Object[] {Map.of(1, 2)}));
    }
    @Test void runtimeFailuresAreExplicit() {
        ScaleRule number = ScaleRule.compile("p0", "(Ljava/lang/Object;)V");
        assertThrows(IllegalArgumentException.class, () -> number.extract(new Object[] {null}));
        assertThrows(IllegalArgumentException.class, () -> number.extract(new Object[] {"42"}));
        assertThrows(IllegalArgumentException.class, () -> number.extract(new Object[] {-1}));
        assertThrows(ArithmeticException.class, () -> number.extract(new Object[] {1.5}));
        assertThrows(IllegalArgumentException.class, () -> number.extract(new Object[] {Double.POSITIVE_INFINITY}));
        assertThrows(ArithmeticException.class, () -> number.extract(new Object[] {new BigDecimal("9223372036854775808")}));
        assertThrows(ArithmeticException.class, () -> ScaleRule.compile("p0 * 2", "(J)V").extract(new Object[] {Long.MAX_VALUE}));
        assertThrows(ArithmeticException.class, () -> ScaleRule.compile("p0 / 2", "(I)V").extract(new Object[] {3}));
        assertThrows(ArithmeticException.class, () -> ScaleRule.compile("p0 / 0", "(I)V").extract(new Object[] {3}));
        assertThrows(IllegalArgumentException.class, () -> ScaleRule.compile("length(p0)", "([B)V").extract(new Object[] {null}));
        assertThrows(IllegalArgumentException.class, () -> number.extract(new Object[0]));
    }
    @Test void invalidOrUnboundedConfigurationFailsBeforeRecording() {
        for (String expression : List.of("p1", "p0.toString()", "Runtime.getRuntime()", "length(p0 + 1)", "size(p0)", "p0 +", "99999999999999999999999")) {
            assertThrows(IllegalArgumentException.class, () -> ScaleRule.compile(expression, "(I)V"), expression);
        }
        assertThrows(IllegalArgumentException.class, () -> ScaleRule.compile("1", "(I)Vextra"));
        for (String descriptor : List.of("(V)V", "([V)V", "(L;)V", "()", "(Ljava.lang.String;)V", "(" + "J".repeat(128) + ")V")) {
            assertThrows(IllegalArgumentException.class, () -> ScaleRule.compile("1", descriptor), descriptor);
        }
        assertThrows(IllegalArgumentException.class, () -> ScaleRule.compile("(".repeat(40) + "1" + ")".repeat(40), "()V"));
        assertThrows(IllegalArgumentException.class, () -> ScaleRule.compile("1+".repeat(130) + "1", "()V"));
        assertThrows(IllegalArgumentException.class, () -> ScaleRule.compile("1".repeat(513), "()V"));
    }
    @Test void referenceArgumentsAreCheckedAgainstTheirActualSupportedType() {
        assertThrows(IllegalArgumentException.class, () -> ScaleRule.compile("size(p0)", "(Ljava/lang/Object;)V").extract(new Object[] {new Object()}));
        assertEquals(Long.MAX_VALUE, ScaleRule.compile("p0", "(J)V").extract(new Object[] {Long.MAX_VALUE}));
        assertThrows(ArithmeticException.class, () -> ScaleRule.compile("-p0", "(J)V").extract(new Object[] {Long.MIN_VALUE}));
        assertEquals(12, ScaleRule.compile("p0", "(D)V").extract(new Object[] {12.0}));
    }
    @Test void collectionExceptionsRemainExtractionFailures() {
        AbstractCollection<Object> broken = new AbstractCollection<>() {
            public Iterator<Object> iterator() { throw new AssertionError("must not iterate"); }
            public int size() { throw new IllegalStateException("business collection"); }
        };
        assertThrows(IllegalStateException.class, () -> ScaleRule.compile("size(p0)", "(Ljava/util/Collection;)V").extract(new Object[] {broken}));
    }
}
