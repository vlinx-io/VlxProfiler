package guide;

/**
 * Scenario {@code lock}: inventory reservation.
 *
 * <p><b>Planted defect</b>: {@link #reserve} is a {@code static synchronized} method, so all SKUs
 * share a single monitor ({@code Inventory.class}) while holding the lock across a simulated 4 ms
 * database write. As concurrency grows, more threads queue on the monitor and throughput stalls.
 *
 * <p><b>Expected finding</b>: in Monitors analysis, the most contended monitor class is
 * {@code java.lang.Class} (the {@code Inventory} class object), with many request threads in the
 * {@code BLOCKED} state at {@code Inventory.reserve}.
 *
 * <p><b>Proper fix</b>: stripe locks by SKU and move the slow database write outside the critical
 * section.
 */
final class Inventory {

    private static final int[] STOCK = new int[1000];

    static {
        java.util.Arrays.fill(STOCK, Integer.MAX_VALUE / 2);
    }

    private Inventory() {
    }

    static synchronized boolean reserve(int sku) {
        int index = Math.floorMod(sku, STOCK.length);
        if (STOCK[index] <= 0) {
            return false;
        }
        STOCK[index]--;
        Waits.sleep(4); // Simulate a synchronous database write while holding the lock
        return true;
    }
}
