package vlxws;

import jakarta.jws.WebMethod;
import jakarta.jws.WebService;
import jakarta.xml.ws.AsyncHandler;
import jakarta.xml.ws.RequestWrapper;
import jakarta.xml.ws.Response;
import jakarta.xml.ws.ResponseWrapper;

import java.util.concurrent.Future;

/**
 * Client-side service endpoint interface adding two asynchronous methods to {@link OrderService}.
 *
 * <p>JAX-WS supports two asynchronous invocation styles, and both are defined here:
 *
 * <ul>
 *   <li><b>Polling</b>: returns a {@code Response<T>} that the caller polls or waits on via {@code get()}.</li>
 *   <li><b>Callback</b>: accepts an {@code AsyncHandler} and returns a {@code Future<?>},
 *       invoking the callback when the response arrives.</li>
 * </ul>
 *
 * <p>The naming and signatures follow the {@code wsimport} conventions rather than being arbitrary:
 * Metro recognizes an asynchronous method specifically by the {@code Async} suffix combined with a
 * {@code Response} or {@code Future} return type. Otherwise it treats the method as a normal
 * synchronous operation and fails because the server does not expose that operation.
 * {@code operationName} maps back to the same WSDL operation so both asynchronous forms invoke the
 * same server method.
 *
 * <p>The server does not implement this interface: it is only used on the client to build the proxy,
 * while the server continues to publish {@link OrderServiceImpl}. Both sides share the same WSDL
 * contract.
 */
@WebService(name = "OrderService", targetNamespace = "http://vlinx.io/vlx/ws")
public interface OrderServiceAsync {

    /** Fully qualified request wrapper class name shared by all three methods (see below). */
    String REQUEST_WRAPPER = "vlxws.jaxws.PlaceOrder";
    /** Fully qualified response wrapper class name. */
    String RESPONSE_WRAPPER = "vlxws.jaxws.PlaceOrderResponse";
    String NS = "http://vlinx.io/vlx/ws";

    /** Synchronous operation required so JAX-WS can match the asynchronous methods to it. */
    @WebMethod
    @RequestWrapper(localName = "placeOrder", targetNamespace = NS,
            className = REQUEST_WRAPPER)
    @ResponseWrapper(localName = "placeOrderResponse", targetNamespace = NS,
            className = RESPONSE_WRAPPER)
    int placeOrder(int amount);

    /**
     * Polling asynchronous call: returns a handle that the caller waits on.
     *
     * <p>The type argument is {@code Object} rather than {@code Integer}: under doc/lit wrapped
     * binding, Metro returns a runtime-generated response wrapper instance whose class does not
     * exist at compile time and cannot appear in the signature. This workload only cares about the
     * round-trip duration rather than the return value itself, so the wrapper is discarded.
     */
    @WebMethod(operationName = "placeOrder")
    @RequestWrapper(localName = "placeOrder", targetNamespace = NS,
            className = REQUEST_WRAPPER)
    @ResponseWrapper(localName = "placeOrderResponse", targetNamespace = NS,
            className = RESPONSE_WRAPPER)
    Response<Object> placeOrderAsync(int amount);

    /** Callback asynchronous call: JAX-WS invokes the handler when the response arrives (same type parameter rationale as above). */
    @WebMethod(operationName = "placeOrder")
    @RequestWrapper(localName = "placeOrder", targetNamespace = NS,
            className = REQUEST_WRAPPER)
    @ResponseWrapper(localName = "placeOrderResponse", targetNamespace = NS,
            className = RESPONSE_WRAPPER)
    Future<?> placeOrderAsync(int amount, AsyncHandler<Object> handler);
}
