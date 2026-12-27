package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.MethodTable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Method Filters: controls how classes are presented in CPU views -- expanded normally, collapsed
 * into an entry node, or omitted altogether.
 *
 * <p>Follows JProfiler's exact filter semantics so existing JProfiler filter lists produce
 * identical call trees when imported.
 *
 * <h2>Filter Types</h2>
 *
 * <ul>
 *   <li><b>profiled</b>: recorded normally, expanding every method frame. Used for application code.</li>
 *   <li><b>compact</b>: retains only the <b>first</b> method entered from profiled code and folds
 *       all subsequent internal calls within the compact region into that single entry node. If a
 *       compact region calls back into profiled code (for example, a framework invoking an
 *       application controller), unfolding resumes for the callback.</li>
 *   <li><b>ignored</b>: removes matching frames completely and credits their self time to the
 *       nearest surviving caller. Used for unwind pseudo-frames and synthetic bridge methods.</li>
 * </ul>
 *
 * <h2>Evaluation Order and Fallback Rule</h2>
 *
 * <p>Rules are evaluated <b>top-to-bottom</b>; the first matching rule wins. When no rule matches,
 * the fallback verdict is determined by the <b>first rule</b> in the list:
 *
 * <ul>
 *   <li>First rule is {@code profiled} (allowlist): unmatched classes default to {@code compact}.</li>
 *   <li>First rule is {@code compact} or {@code ignored} (blocklist): unmatched classes default to
 *       {@code profiled}.</li>
 *   <li>Empty rule list: all classes are {@code profiled} (no filtering).</li>
 * </ul>
 *
 * <h2>Class Name Matching</h2>
 *
 * <p>Patterns match dotted fully qualified class names (e.g.
 * {@code org.springframework.web.servlet.DispatcherServlet}). Patterns without wildcards match by
 * <b>prefix</b>; patterns containing {@code *} (any sequence) or {@code ?} (single character) match
 * the full class name via globbing. Matching is case-sensitive.
 */
public final class MethodFilter {

    private static final String LEGACY_UNWIND_PREFIX = "vlx.\u6808\u56de\u6eaf\u5931\u8d25";
    private static final String UNWIND_PREFIX = "vlx.Unwind";

    /** Filter rule action; see class Javadoc for full semantics. */
    public enum Type {
        /** Expand every method call normally. */
        PROFILED,
        /** Collapse contiguous calls into the entry frame of the region. */
        COMPACT,
        /** Omit from the tree and attribute self time to the nearest surviving caller. */
        IGNORED
    }

    /**
     * A single method filter rule.
     *
     * @param pattern dotted class name pattern; prefix-matched when no wildcards are present
     */
    public record Rule(Type type, String pattern) {

        public Rule {
            if (type == null) {
                throw new IllegalArgumentException("Filter rule type must not be null");
            }
            if (pattern == null || pattern.isBlank()) {
                throw new IllegalArgumentException("Filter rule class pattern must not be blank");
            }
            pattern = normalizeLegacyUnwind(pattern.trim());
        }

        /** Returns {@code true} if this rule matches {@code dottedClassName}. */
        public boolean matches(String dottedClassName) {
            return MethodFilter.matches(pattern, normalizeLegacyUnwind(dottedClassName));
        }
    }

    private static String normalizeLegacyUnwind(String name) {
        if (name != null && name.startsWith(LEGACY_UNWIND_PREFIX)) {
            return UNWIND_PREFIX + name.substring(LEGACY_UNWIND_PREFIX.length());
        }
        return name;
    }

    /** Empty filter that leaves all frames profiled. */
    private static final MethodFilter NONE = new MethodFilter(List.of());

    private final List<Rule> rules;
    private final Type fallback;

    private MethodFilter(List<Rule> rules) {
        this.rules = List.copyOf(rules);
        this.fallback = defaultVerdict(this.rules);
    }

    /** Returns an inactive filter where every class is profiled. */
    public static MethodFilter none() {
        return NONE;
    }

    public static MethodFilter of(List<Rule> rules) {
        if (rules == null || rules.isEmpty()) {
            return NONE;
        }
        return new MethodFilter(rules);
    }

    /**
     * Parses a serialized filter specification of the form {@code type:pattern}, with rules
     * separated by semicolons or newlines.
     *
     * <p>Example: {@code profiled:com.example;compact:org.springframework;ignored:vlx.Unwind}
     *
     * <p>Designed to fit cleanly in URL query parameters so page state can be restored and shared
     * from the URL alone. Shorthand single-letter types {@code p}, {@code c}, and {@code i} are
     * also accepted.
     */
    public static MethodFilter parse(String text) {
        if (text == null || text.isBlank()) {
            return NONE;
        }
        List<Rule> parsed = new ArrayList<>();
        for (String piece : text.split("[;\\n]")) {
            String item = piece.trim();
            if (item.isEmpty()) {
                continue;
            }
            int colon = item.indexOf(':');
            if (colon <= 0 || colon == item.length() - 1) {
                throw new IllegalArgumentException(
                        "Filter rule must be formatted as 'type:pattern', got: " + item);
            }
            Type type = parseType(item.substring(0, colon).trim());
            parsed.add(new Rule(type, item.substring(colon + 1).trim()));
        }
        return of(parsed);
    }

    private static Type parseType(String text) {
        return switch (text.toLowerCase()) {
            case "p", "profiled" -> Type.PROFILED;
            case "c", "compact" -> Type.COMPACT;
            case "i", "ignored" -> Type.IGNORED;
            default -> throw new IllegalArgumentException(
                    "Filter type must be profiled, compact, or ignored, got: " + text);
        };
    }

    /** Serializes this filter back into the canonical text accepted by {@link #parse(String)}. */
    public String toText() {
        StringBuilder sb = new StringBuilder();
        for (Rule rule : rules) {
            if (sb.length() > 0) {
                sb.append(';');
            }
            sb.append(switch (rule.type()) {
                case PROFILED -> "profiled";
                case COMPACT -> "compact";
                case IGNORED -> "ignored";
            }).append(':').append(rule.pattern());
        }
        return sb.toString();
    }

    public List<Rule> rules() {
        return rules;
    }

    /** Verdict applied when no rule matches; see first-rule fallback semantics in class Javadoc. */
    public Type fallback() {
        return fallback;
    }

    public boolean isActive() {
        return !rules.isEmpty();
    }

    /** Evaluates the filter verdict for {@code dottedClassName}. */
    public Type verdict(String dottedClassName) {
        for (Rule rule : rules) {
            if (rule.matches(dottedClassName)) {
                return rule.type();
            }
        }
        return fallback;
    }

    /** Returns the 0-based index of the first matching rule, or {@code -1} if none matched. */
    public int matchedRuleIndex(String dottedClassName) {
        for (int i = 0; i < rules.size(); i++) {
            if (rules.get(i).matches(dottedClassName)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Pre-resolves verdicts into a {@code byte[]} indexed by method ID, storing
     * {@link Type#ordinal()}.
     *
     * <p>Precomputing verdicts once per distinct class reduces hot-loop stack filtering across
     * millions of samples to a single array lookup per frame.
     */
    public byte[] resolve(MethodTable methods) {
        int n = methods.size();
        byte[] out = new byte[n];
        if (!isActive()) {
            return out;   // Type.PROFILED.ordinal() == 0, so a zeroed array is already all-profiled.
        }
        // Cache per class name so classes with dozens of methods only run pattern matching once.
        java.util.HashMap<String, Byte> byClass = new java.util.HashMap<>();
        for (int m = 0; m < n; m++) {
            String cls = methods.dottedClassName(m);
            Byte cached = byClass.get(cls);
            if (cached == null) {
                cached = (byte) verdict(cls).ordinal();
                byClass.put(cls, cached);
            }
            out[m] = cached;
        }
        return out;
    }

    /**
     * Rewrites a raw call stack into the filtered root-to-leaf path retained in CPU views.
     *
     * <p>Shared by Call Tree, Hot Spots, Call Graph, and Outliers so all four views observe the
     * exact same filtered stack projection.
     *
     * @param verdictByMethod lookup table produced by {@link #resolve(MethodTable)}
     * @param framesTopFirst  raw stack frames with index 0 at the leaf (top of stack)
     * @param depth           number of valid frames in {@code framesTopFirst}
     * @param outRootFirst    output buffer receiving surviving method IDs ordered <b>root-first</b>
     * @return number of surviving frames written to {@code outRootFirst} ({@code 0} if all ignored)
     */
    public static int applyToStack(byte[] verdictByMethod, int[] framesTopFirst, int depth,
                                   int[] outRootFirst) {
        int out = 0;
        boolean inCompact = false;
        // Walk from root to leaf so the first frame entering a compact region becomes its entry node.
        for (int f = depth - 1; f >= 0; f--) {
            int method = framesTopFirst[f];
            byte v = verdictByMethod[method];
            if (v == (byte) Type.IGNORED.ordinal()) {
                // Skip ignored frames; their self time naturally rolls up to the preceding frame.
                continue;
            }
            if (v == (byte) Type.COMPACT.ordinal()) {
                if (inCompact) {
                    continue;   // Already inside a compact region; fold into its entry node.
                }
                inCompact = true;
            } else {
                inCompact = false;   // Callback into profiled code ends the compact region.
            }
            outRootFirst[out++] = method;
        }
        return out;
    }

    /** First-rule fallback: allowlist defaults to compact; blocklist defaults to profiled. */
    private static Type defaultVerdict(List<Rule> rules) {
        if (rules.isEmpty()) {
            return Type.PROFILED;
        }
        return rules.get(0).type() == Type.PROFILED ? Type.COMPACT : Type.PROFILED;
    }

    /**
     * Matches {@code name} against {@code pattern}: prefix match without wildcards, full-string
     * glob match when {@code *} or {@code ?} is present.
     */
    static boolean matches(String pattern, String name) {
        if (name == null) {
            return false;
        }
        if (pattern.indexOf('*') < 0 && pattern.indexOf('?') < 0) {
            return name.startsWith(pattern);
        }
        return glob(pattern, 0, name, 0);
    }

    /**
     * Iterative linear-scan glob matcher where {@code *} matches zero or more characters and
     * {@code ?} matches a single character, bounded to {@code O(|pattern| * |name|)} worst-case
     * without catastrophic regex backtracking.
     */
    private static boolean glob(String pattern, int pStart, String name, int nStart) {
        int p = pStart;
        int n = nStart;
        int starP = -1;
        int starN = -1;
        while (n < name.length()) {
            if (p < pattern.length() && (pattern.charAt(p) == '?' || pattern.charAt(p) == name.charAt(n))) {
                p++;
                n++;
            } else if (p < pattern.length() && pattern.charAt(p) == '*') {
                starP = p++;
                starN = n;
            } else if (starP >= 0) {
                p = starP + 1;
                n = ++starN;
            } else {
                return false;
            }
        }
        while (p < pattern.length() && pattern.charAt(p) == '*') {
            p++;
        }
        return p == pattern.length();
    }

    /**
     * Preset compact blocklist collapsing standard JDK and common framework packages while keeping
     * application classes expanded. Provided as an opt-in UI starter preset rather than a default.
     */
    public static List<Rule> commonCompactPreset() {
        List<Rule> rules = new ArrayList<>();
        for (String pkg : new String[]{
                "java.", "javax.", "jdk.", "sun.", "com.sun.", "kotlin.", "scala.",
                "org.springframework.", "org.apache.", "org.hibernate.", "io.netty.",
                "ch.qos.logback.", "org.slf4j.", "com.fasterxml.jackson."}) {
            rules.add(new Rule(Type.COMPACT, pkg));
        }
        return Collections.unmodifiableList(rules);
    }

    @Override
    public String toString() {
        return "MethodFilter{" + toText() + ", fallback=" + fallback + '}';
    }
}
