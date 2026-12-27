package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies runtime evaluation of {@link PayloadChain}.
 *
 * <p>Covers four invariants: valid chains resolve values; missing or return-type-incompatible
 * methods notify the {@link PayloadChain.BadMethodListener} (since silent failure looks identical
 * to an inactive probe in the UI); exceptions thrown by target accessors never escape onto the
 * application stack; and package-private implementation classes implementing public interfaces
 * resolve cleanly without {@link IllegalAccessException}.
 */
class PayloadChainResolveTest {

    /** Records reported bad-method notifications in place of a logger. */
    private final List<String> complaints = new ArrayList<>();

    private final PayloadChain.BadMethodListener listener =
            (link, type) -> complaints.add(link + "@" + type.getSimpleName());

    // ---------------- Target fixtures ----------------

    public interface Invocation {
        String getMethodName();

        Peer getPeer();

        int getRetries();

        Object getPayload();

        String boom();
    }

    public interface Peer {
        String getAddress();

        Region getRegion();
    }

    public interface Region {
        String getName();
    }

    /**
     * Intentionally <b>package-private</b> implementation of a public interface.
     *
     * <p>Matches common framework patterns (such as Tomcat's {@code RequestFacade} and internal
     * HTTP client classes). Invoking a {@code Method} reflected directly from a non-public class
     * throws {@link IllegalAccessException}, so accessors must be resolved on public supertypes.
     */
    static final class InvocationImpl implements Invocation {
        @Override
        public String getMethodName() {
            return "listOrders";
        }

        @Override
        public Peer getPeer() {
            return new PeerImpl();
        }

        @Override
        public int getRetries() {
            return 3;
        }

        @Override
        public Object getPayload() {
            return new Object();
        }

        @Override
        public String boom() {
            throw new IllegalStateException("accessor threw an exception");
        }
    }

    static final class PeerImpl implements Peer {
        @Override
        public String getAddress() {
            return "127.0.0.1:18787";
        }

        @Override
        public Region getRegion() {
            return new RegionImpl();
        }
    }

    static final class RegionImpl implements Region {
        @Override
        public String getName() {
            return "east";
        }
    }

    // ---------------- Test cases ----------------

    @Test
    void resolvesSingleStepEvenOnPackagePrivateImpl() {
        PayloadChain chain = PayloadChain.parse("arg0.getMethodName()");
        assertEquals("listOrders", chain.resolve(new InvocationImpl(), listener));
        assertTrue(complaints.isEmpty(), complaints.toString());
    }

    @Test
    void resolvesTwoAndThreeStepChains() {
        assertEquals("127.0.0.1:18787",
                PayloadChain.parse("arg0.getPeer().getAddress()")
                        .resolve(new InvocationImpl(), listener));
        assertEquals("east",
                PayloadChain.parse("arg0.getPeer().getRegion().getName()")
                        .resolve(new InvocationImpl(), listener));
        assertTrue(complaints.isEmpty(), complaints.toString());
    }

    @Test
    void formatsPrimitiveReturnValuesAsPayload() {
        assertEquals("3", PayloadChain.parse("arg0.getRetries()")
                .resolve(new InvocationImpl(), listener));
    }

    @Test
    void reportsIncompatibleReturnTypeInsteadOfSilentlyReturningEmpty() {
        // getPayload() returns Object; converting it would require arbitrary toString() on the hot path.
        assertNull(PayloadChain.parse("arg0.getPayload()")
                .resolve(new InvocationImpl(), listener));
        assertEquals(1, complaints.size());
        assertTrue(complaints.get(0).startsWith("0@"), complaints.toString());
    }

    @Test
    void reportsPrimitiveReturnOnIntermediateStep() {
        assertNull(PayloadChain.parse("arg0.getRetries().getName()")
                .resolve(new InvocationImpl(), listener));
        assertEquals(1, complaints.size());
    }

    @Test
    void reportsMissingMethod() {
        assertNull(PayloadChain.parse("arg0.getNothing()")
                .resolve(new InvocationImpl(), listener));
        assertEquals(1, complaints.size());
    }

    @Test
    void swallowsExceptionsThrownByAccessor() {
        // Event is still recorded without a payload; exceptions must never propagate to caller code.
        assertNull(PayloadChain.parse("arg0.boom()").resolve(new InvocationImpl(), listener));
        assertTrue(complaints.isEmpty(), "Method exists; it only threw at invocation time");
    }

    @Test
    void stopsCleanlyWhenRootOrIntermediateValueIsNull() {
        assertNull(PayloadChain.parse("arg0.getMethodName().getBytes()")
                .resolve(null, listener));
    }
}
