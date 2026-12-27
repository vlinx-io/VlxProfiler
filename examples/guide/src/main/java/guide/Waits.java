package guide;

/** Simulates I/O wait time, preserving the thread's interrupt status if interrupted. */
final class Waits {

    private Waits() {
    }

    static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
