package guide;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * HTTP endpoints for the demo service. Each endpoint invokes a single defect class, mapping paths
 * 1:1 to scenarios.
 *
 * <p>Routing every request through a Servlet enables HTTP server probes in both profilers to split
 * the Call Tree by endpoint path, showing which endpoint is slow first and which line inside it
 * dominates time.
 */
final class ShopServlet extends HttpServlet {

    private final AtomicInteger seq = new AtomicInteger();
    private final Runnable onShutdown;

    ShopServlet(Runnable onShutdown) {
        this.onShutdown = onShutdown;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        int n = seq.incrementAndGet();
        String body;
        try {
            body = switch (req.getRequestURI()) {
                case "/price" -> "total=" + PriceCalculator.total(PriceCalculator.sampleCart(n));
                case "/login" -> "token=" + SessionCache.login("user" + (n % 1000));
                case "/reserve" -> "reserved=" + Inventory.reserve(n);
                case "/transfer" -> "ok=" + TransferService.transfer(
                        req.getParameter("from"), req.getParameter("to"), 1);
                case "/orders/report" -> {
                    List<String> rows = OrderRepository.report(n % 100);
                    yield "rows=" + rows.size();
                }
                case "/cart" -> "quantity=" + QuantityParser.sumSample();
                case "/export" -> "bytes=" + ReportExporter.export(n);
                case "/orders/submit" -> "accepted=" + OrderPipeline.submit(n);
                case "/ping" -> "pong";
                case "/stats" -> "sessions=" + SessionCache.size() + ", poolTimeouts="
                        + OrderPipeline.TIMEOUTS.get();
                case "/shutdown" -> {
                    onShutdown.run();
                    yield "bye";
                }
                default -> null;
            };
        } catch (Exception e) {
            resp.sendError(500, e.toString());
            return;
        }
        if (body == null) {
            resp.sendError(404);
            return;
        }
        resp.setContentType("text/plain;charset=UTF-8");
        resp.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
    }
}
