package vlxws;

import jakarta.jws.WebMethod;
import jakarta.jws.WebService;

/**
 * Target service interface. The interface and method names are combined into the
 * probe description string ({@code OrderService.placeOrder}).
 *
 * <p>Intentionally placed in a named package rather than the default package: JAX-WS
 * generates request and response wrapper classes using the service interface's package
 * name, and fails at runtime when no package is declared.
 */
@WebService(targetNamespace = "http://vlinx.io/vlx/ws")
public interface OrderService {

    /** Places an order and returns an order ID. Intentionally performs minimal work so the benchmark measures a SOAP round trip rather than business logic. */
    @WebMethod
    int placeOrder(int amount);

    /** Requests a price quote. A second operation used to verify accurate per-operation grouping and invocation counts. */
    @WebMethod
    int quote(int amount);
}
