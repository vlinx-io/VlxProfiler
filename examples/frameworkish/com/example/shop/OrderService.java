package com.example.shop;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Application business logic. Only this class and {@link PriceCalculator}
 * represent user code in this fixture.
 *
 * <p>Once Method Filters are configured, these two classes should be the only
 * uncollapsed frames remaining in the Call Tree.
 */
public final class OrderService {

    private final ObjectMapper mapper = new ObjectMapper();
    private final PriceCalculator calculator = new PriceCalculator();
    private long orders;

    /** Business method reached after descending through the simulated framework layers. */
    public long settle(long request) {
        orders++;
        long amount = calculator.compute(request);
        // Delegate serialization to the simulated framework, which calls back into render.
        // Folding should collapse only the framework segment and expand again on the callback.
        return mapper.writeValue(this, amount);
    }

    /** Callback invoked by Jackson; still belongs to application code. */
    public long render(long amount) {
        long sum = 0;
        for (int i = 0; i < 4000; i++) {
            sum += (amount ^ i) * 31L;
        }
        return sum + orders;
    }
}
