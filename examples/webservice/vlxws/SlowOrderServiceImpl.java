package vlxws;

import jakarta.jws.WebService;

/**
 * Service implementation with an artificial delay, used by the asynchronous target workload.
 *
 * <p>The delay provides a reliable verification floor: when an asynchronous call is paired
 * properly from request dispatch to completion, its measured duration is at least this pause; if
 * only the request submission is measured, the duration drops to a few microseconds (three orders
 * of magnitude smaller). {@link OrderServiceImpl} returns immediately after adding two integers,
 * making it impossible to distinguish paired from unpaired async durations.
 */
@WebService(endpointInterface = "vlxws.OrderService",
        targetNamespace = "http://vlinx.io/vlx/ws",
        serviceName = "OrderServiceService",
        portName = "OrderServicePort")
public class SlowOrderServiceImpl implements OrderService {

    @Override
    public int placeOrder(int amount) {
        pause();
        return amount + 1;
    }

    @Override
    public int quote(int amount) {
        pause();
        return amount * 2;
    }

    private static void pause() {
        try {
            Thread.sleep(WebServiceAsyncDemo.SERVER_DELAY_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
