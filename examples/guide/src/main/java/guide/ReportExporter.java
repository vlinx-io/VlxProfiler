package guide;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Scenario {@code gc}: sales report export.
 *
 * <p><b>Planted defect</b>: {@link #export} assembles the entire report into intermediate strings
 * and converts the whole payload into a single byte array, allocating roughly 3 MB of temporary
 * objects per request. Combined with the small 128 MB heap configured by the runner script for this
 * scenario, the young generation fills rapidly, triggering frequent GC pauses and burning CPU in
 * garbage collection.
 *
 * <p><b>Expected finding</b>: GC activity shows high pause frequency and pause-time ratio; top
 * allocation Hot Spots are string concatenation and {@code String.getBytes} inside
 * {@code ReportExporter.export}.
 *
 * <p><b>Proper fix</b>: stream rows directly to the output instead of materializing the full report
 * in memory.
 */
final class ReportExporter {

    private ReportExporter() {
    }

    static int export(int seed) {
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < 20_000; i++) {
            lines.add("order-" + (seed + i) + ",customer-" + (i % 200) + ",amount-" + (i * 7 % 1000) + ",note:standard-order");
        }
        String report = String.join("\n", lines);
        byte[] bytes = report.getBytes(StandardCharsets.UTF_8);
        return bytes.length;
    }
}
