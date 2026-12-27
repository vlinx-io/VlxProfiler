package guide;

/**
 * Scenario {@code exceptions}: parsing item quantities in a shopping cart.
 *
 * <p><b>Planted defect</b>: {@link #parse} calls {@code Integer.parseInt} directly and relies on
 * catching {@code NumberFormatException} to fall back to a default for non-numeric inputs such as
 * {@code "two"} or {@code "a3"}. Half of the sample cart entries are non-numeric, so every request
 * allocates and throws dozens of exceptions, paying the stack-trace fill cost each time.
 *
 * <p><b>Expected finding</b>: {@code java.lang.NumberFormatException} ranks first in exception
 * analysis, thrown from {@code Integer.parseInt} via {@code QuantityParser.parse}, with counts
 * proportional to request volume.
 *
 * <p><b>Proper fix</b>: validate that all characters are digits before parsing; see
 * {@link #parseFixed}.
 */
final class QuantityParser {

    private static final String[] SAMPLE = buildSample();

    private QuantityParser() {
    }

    /** Defective version: uses exceptions for control flow. */
    static int parse(String text) {
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    /** Fixed version for reference; not called by the running service. */
    static int parseFixed(String text) {
        if (text == null || text.isEmpty() || text.length() > 9) {
            return 1;
        }
        for (int i = 0; i < text.length(); i++) {
            if (!Character.isDigit(text.charAt(i))) {
                return 1;
            }
        }
        return Integer.parseInt(text);
    }

    static int sumSample() {
        int sum = 0;
        for (String s : SAMPLE) {
            sum += parse(s);
        }
        return sum;
    }

    private static String[] buildSample() {
        String[] sample = new String[60];
        for (int i = 0; i < sample.length; i++) {
            sample[i] = (i % 2 == 0) ? String.valueOf(1 + i % 9) : "two-" + i;
        }
        return sample;
    }
}
