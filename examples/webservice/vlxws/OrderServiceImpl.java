package vlxws;

import jakarta.jws.WebService;

/** Minimal service implementation; latency comes from XML marshaling/unmarshaling and the HTTP round trip. */
@WebService(endpointInterface = "vlxws.OrderService",
        targetNamespace = "http://vlinx.io/vlx/ws",
        serviceName = "OrderServiceService",
        portName = "OrderServicePort")
public class OrderServiceImpl implements OrderService {

    @Override
    public int placeOrder(int amount) {
        return amount + 1;
    }

    @Override
    public int quote(int amount) {
        return amount * 2;
    }
}
