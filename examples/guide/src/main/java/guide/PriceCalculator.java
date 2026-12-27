package guide;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Scenario {@code cpu}: cart price calculation.
 *
 * <p><b>Planted defect</b>: {@link #total} invokes {@code Pattern.compile} inside the loop,
 * recompiling the same regular expression for every cart line. Compiling a regex is far more
 * expensive than matching, so CPU time concentrates in {@code java.util.regex.Pattern} compilation
 * methods.
 *
 * <p><b>Expected finding</b>: top CPU Hot Spots are internal methods of
 * {@code java.util.regex.Pattern}; walking up the Call Tree leads to {@code PriceCalculator.total}.
 *
 * <p><b>Proper fix</b>: hoist the {@code Pattern} into a static constant compiled once; see
 * {@link #totalFixed}.
 */
final class PriceCalculator {

    private static final Pattern LINE = Pattern.compile("^SKU-(\\d+)x(\\d+)@(\\d+)$");

    private PriceCalculator() {
    }

    /** Defective version: recompiles the regex on every line. */
    static long total(String[] lines) {
        long sum = 0;
        for (String line : lines) {
            Pattern pattern = Pattern.compile("^SKU-(\\d+)x(\\d+)@(\\d+)$");
            Matcher m = pattern.matcher(line);
            if (m.matches()) {
                sum += Long.parseLong(m.group(2)) * Long.parseLong(m.group(3));
            }
        }
        return sum;
    }

    /** Fixed version for reference; not called by the running service. */
    static long totalFixed(String[] lines) {
        long sum = 0;
        for (String line : lines) {
            Matcher m = LINE.matcher(line);
            if (m.matches()) {
                sum += Long.parseLong(m.group(2)) * Long.parseLong(m.group(3));
            }
        }
        return sum;
    }

    /** Builds a fixed-size sample cart so each request performs identical work. */
    static String[] sampleCart(int seed) {
        String[] lines = new String[2000];
        for (int i = 0; i < lines.length; i++) {
            lines[i] = "SKU-" + (seed + i) + "x" + (1 + i % 5) + "@" + (100 + i);
        }
        return lines;
    }
}
