package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests valid payload chain forms and invalid expressions rejected at parse time. */
class PayloadChainTest {

    @Test
    void bareArgumentRoot() {
        PayloadChain chain = PayloadChain.parse("arg0");
        assertEquals(PayloadChain.ROOT_ARG, chain.rootKind());
        assertEquals(0, chain.argIndex());
        assertEquals(0, chain.linkCount());
    }

    @Test
    void singleAccessorOnArgument() {
        PayloadChain chain = PayloadChain.parse("arg1.getMethodName()");
        assertEquals(1, chain.argIndex());
        assertEquals(1, chain.linkCount());
        assertEquals("getMethodName", chain.methodAt(0));
    }

    @Test
    void singleAccessorOnReceiver() {
        PayloadChain chain = PayloadChain.parse("this.getJobName()");
        assertEquals(PayloadChain.ROOT_THIS, chain.rootKind());
        assertEquals(-1, chain.argIndex());
        assertEquals("getJobName", chain.methodAt(0));
    }

    @Test
    void enforcesMaxThreeLinks() {
        PayloadChain chain = PayloadChain.parse("arg0.getFoo().getBar().getName()");
        assertEquals(3, chain.linkCount());
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> PayloadChain.parse("arg0.a().b().c().d()"));
        assertTrue(e.getMessage().contains("at most 3"), e.getMessage());
    }

    @Test
    void rejectsMethodsWithArguments() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> PayloadChain.parse("arg0.getHeader(\"X\")"));
        assertTrue(e.getMessage().contains("no arguments"), e.getMessage());
    }

    @Test
    void rejectsFieldAccess() {
        assertThrows(IllegalArgumentException.class, () -> PayloadChain.parse("arg0.name"));
    }

    @Test
    void rejectsBareThis() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> PayloadChain.parse("this"));
        // Error message must explain why: invoking toString() on the hot path executes arbitrary code.
        assertTrue(e.getMessage().contains("toString"), e.getMessage());
    }

    @Test
    void rootMustBeThisOrArgN() {
        assertThrows(IllegalArgumentException.class, () -> PayloadChain.parse("request.getUri()"));
        assertThrows(IllegalArgumentException.class, () -> PayloadChain.parse("arg.getUri()"));
        assertThrows(IllegalArgumentException.class, () -> PayloadChain.parse("argx.getUri()"));
    }
}
