/**
 * Method-call trigger demo workload.
 *
 * <p>Verifies exact trigger firing counts: the trigger must fire once per invocation of the
 * targeted method, with neither missed nor spurious invocations. Expected counts are declared as
 * public constants so verification checks can read them via reflection.
 *
 * <p>Three methods test distinct aspects of method matching:
 *
 * <ul>
 *   <li>{@link Orders#place}: targeted method, invoked {@link #PLACE_CALLS} times.</li>
 *   <li>{@link Orders#quote}: untargeted method in the same class, invoked {@link #QUOTE_CALLS}
 *       times. Must never fire the trigger (matching is per method, not per class).</li>
 *   <li>{@link Other#place}: identically named method in a different class, invoked
 *       {@link #OTHER_CALLS} times. Must never fire the trigger (prevents name-only matching bugs).</li>
 * </ul>
 *
 * <p>Parameters intentionally mix primitive types and strings: when a trigger logs method
 * invocations, primitive values are printed directly while string contents are redacted by default
 * (only the length is logged) to avoid leaking user data.
 *
 * <p>Usage: {@code java MethodTriggerDemo}
 */
public final class MethodTriggerDemo {

    /** Number of calls to the targeted method; trigger firings must match this exact count. */
    public static final int PLACE_CALLS = 7;
    /** Number of calls to an untargeted method in the same class; must never trigger. */
    public static final int QUOTE_CALLS = 5;
    /** Number of calls to a same-named method in another class; must never trigger. */
    public static final int OTHER_CALLS = 4;

    /** Sample string argument content; default mode must NOT print this value in logs. */
    public static final String SECRET_CITY = "SecretCityYuhang";

    private static long sink;

    private MethodTriggerDemo() {
    }

    public static void main(String[] args) throws Exception {
        Orders orders = new Orders();
        for (int i = 0; i < PLACE_CALLS; i++) {
            sink += orders.place(1000 + i, SECRET_CITY, 3.5).length();
        }
        for (int i = 0; i < QUOTE_CALLS; i++) {
            sink += orders.quote(i);
        }
        Other other = new Other();
        for (int i = 0; i < OTHER_CALLS; i++) {
            sink += other.place(i, SECRET_CITY, 1.0).length();
        }
        System.out.println("Invoked targeted method " + PLACE_CALLS + " times, same-class untargeted "
                + QUOTE_CALLS + " times, other-class same-name " + OTHER_CALLS + " times");
        System.out.println("Accumulated result: " + sink);
        // Trigger actions run synchronously on the calling thread; pause briefly so logs flush cleanly.
        Thread.sleep(200);
    }

    public static final class Orders {
        /** Targeted method with mixed primitive and string parameters to verify argument formatting. */
        public String place(int id, String city, double amount) {
            return id + "|" + city + "|" + amount;
        }

        /** Untargeted method in the same class; must not fire the trigger. */
        public long quote(int seed) {
            return seed * 31L + 7L;
        }
    }

    /** Same-named method in a different class; catches name-only matching bugs. */
    public static final class Other {
        public String place(int id, String city, double amount) {
            return "other:" + id + city + amount;
        }
    }
}
