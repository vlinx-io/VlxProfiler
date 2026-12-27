package io.vlinx.profiler.agent.instrument;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Class filter for full method instrumentation mode ({@code mode=instrument}).
 *
 * <p>Unlike statistical sampling, bytecode instrumentation records exact invocation counts
 * and sub-microsecond methods by inserting entry and exit hooks into every matched method,
 * at a cost of tens of nanoseconds per call. Filtering to target application packages is
 * therefore essential to keep startup time and runtime overhead practical.
 *
 * <h2>Alignment with Engine {@code MethodFilter}</h2>
 *
 * <p>Rule syntax, prefix/wildcard matching, and the "first rule determines fallback" semantics
 * mirror {@code io.vlinx.profiler.engine.MethodFilter} identically so the same Method Filters
 * configuration behaves consistently during recording and snapshot analysis. Kept as a
 * standalone class in {@code vlx-agent-java} (targeting JDK 11) to avoid depending on
 * {@code vlx-engine} (targeting JDK 21).
 *
 * <h2>How Verdicts Map to Instrumentation Actions</h2>
 *
 * <ul>
 *   <li><b>profiled</b> -> {@link Action#PROFILED}: instrument every method as an individual
 *       Call Tree node.</li>
 *   <li><b>compact</b> (explicit user rule, e.g. {@code compact:org.springframework}) ->
 *       {@link Action#COMPACT}: instrument so only the first boundary entry from profiled code
 *       creates a Call Tree node while deeper calls inside the compact region fold into it
 *       (callbacks into profiled code expand again).</li>
 *   <li><b>compact</b> (implicit fallback when the first rule is {@code profiled:...}) ->
 *       {@link Action#SKIP}: do not instrument unmatched external classes, preserving the
 *       narrow scope of an inclusive filter.</li>
 *   <li><b>ignored</b> -> {@link Action#SKIP}: do not instrument.</li>
 * </ul>
 *
 * <h2>Fallback Ignore List</h2>
 *
 * <p>When no user rule matches a class, classes matching {@link #ALWAYS_IGNORED} (JDK internals,
 * the profiler itself, bytecode libraries, language runtimes, and high-call-density frameworks)
 * are skipped even if the fallback verdict is {@link Type#PROFILED}. Explicit user rules take
 * precedence over {@link #ALWAYS_IGNORED}.
 */
public final class InstrumentFilter {

    /** Filter verdict aligned with {@code io.vlinx.profiler.engine.MethodFilter.Type}. */
    public enum Type {
        /** Expand every call into its own Call Tree node. */
        PROFILED,
        /** Fold an entire region into its boundary entry node. */
        COMPACT,
        /** Exclude from the Call Tree. */
        IGNORED
    }

    /**
     * Recording-time instrumentation action derived from a rule match or fallback verdict.
     */
    public enum Action {
        /** Instrument every method normally. */
        PROFILED,
        /** Instrument in compact mode (record boundary entry, fold inner calls). */
        COMPACT,
        /** Do not instrument. */
        SKIP
    }

    /**
     * Default dotted class-name prefixes excluded when no explicit user rule matches.
     */
    public static final String[] ALWAYS_IGNORED = {
            // Core JDK packages
            "java.", "javax.", "jdk.", "sun.", "com.sun.", "jrt.",
            // Profiler classes (instrumenting them would cause infinite recursion in onEnter)
            "io.vlinx.profiler.",
            // Bytecode manipulation libraries on the class-loading path
            "org.objectweb.asm.", "net.bytebuddy.", "javassist.", "org.aspectj.",
            // JVM language runtimes
            "kotlin.", "scala.", "groovy.", "org.codehaus.groovy.",
            // High-call-density frameworks and libraries
            "org.springframework.", "org.apache.", "org.hibernate.", "io.netty.",
            "ch.qos.logback.", "org.slf4j.", "org.jboss.", "org.eclipse.",
            "com.fasterxml.jackson.", "com.google.common.", "org.junit.",
            "reactor.", "io.reactivex.", "org.reactivestreams.",
    };

    /** A single Method Filters rule. */
    public static final class Rule {
        private final Type type;
        private final String pattern;

        public Rule(Type type, String pattern) {
            if (type == null) {
                throw new IllegalArgumentException("Filter rule type must not be null");
            }
            if (pattern == null || pattern.trim().isEmpty()) {
                throw new IllegalArgumentException("Filter rule class pattern must not be empty");
            }
            this.type = type;
            this.pattern = pattern.trim();
        }

        public Type type() {
            return type;
        }

        public String pattern() {
            return pattern;
        }

        boolean matches(String dottedClassName) {
            return InstrumentFilter.matches(pattern, dottedClassName);
        }
    }

    private static final InstrumentFilter NONE = new InstrumentFilter(new ArrayList<Rule>());

    private final List<Rule> rules;
    private final Type fallback;

    private InstrumentFilter(List<Rule> rules) {
        this.rules = new ArrayList<>(rules);
        this.fallback = defaultVerdict(this.rules);
    }

    /** Returns an empty filter where only {@link #ALWAYS_IGNORED} exclusions apply. */
    public static InstrumentFilter none() {
        return NONE;
    }

    public static InstrumentFilter of(List<Rule> rules) {
        if (rules == null || rules.isEmpty()) {
            return NONE;
        }
        return new InstrumentFilter(rules);
    }

    /**
     * Parses a semicolon- or newline-delimited filter string of {@code type:pattern} rules.
     *
     * <p>Example: {@code profiled:com.example;compact:org.springframework}
     *
     * <p>Accepts single-letter type shorthands {@code p}, {@code c}, and {@code i}.
     */
    public static InstrumentFilter parse(String text) {
        if (text == null || text.trim().isEmpty()) {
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
                        "Filter rule must be formatted as '<type>:<pattern>', got: " + item);
            }
            parsed.add(new Rule(parseType(item.substring(0, colon).trim()),
                    item.substring(colon + 1).trim()));
        }
        return of(parsed);
    }

    private static Type parseType(String text) {
        String lower = text.toLowerCase();
        if ("p".equals(lower) || "profiled".equals(lower)) {
            return Type.PROFILED;
        }
        if ("c".equals(lower) || "compact".equals(lower)) {
            return Type.COMPACT;
        }
        if ("i".equals(lower) || "ignored".equals(lower)) {
            return Type.IGNORED;
        }
        throw new IllegalArgumentException(
                "Filter type must be profiled, compact, or ignored, got: " + text);
    }

    /** Serializes rules back into canonical {@link #parse(String)} format for snapshot META. */
    public String toText() {
        StringBuilder sb = new StringBuilder();
        for (Rule rule : rules) {
            if (sb.length() > 0) {
                sb.append(';');
            }
            switch (rule.type()) {
                case PROFILED: sb.append("profiled"); break;
                case COMPACT: sb.append("compact"); break;
                default: sb.append("ignored"); break;
            }
            sb.append(':').append(rule.pattern());
        }
        return sb.toString();
    }

    public List<Rule> rules() {
        return rules;
    }

    /** Fallback verdict applied when no user rule or {@link #ALWAYS_IGNORED} entry matches. */
    public Type fallback() {
        return fallback;
    }

    public boolean isActive() {
        return !rules.isEmpty();
    }

    /**
     * Evaluates the logical filter verdict for a dotted fully qualified class name.
     *
     * <p>First matching user rule wins; unmatched classes in {@link #ALWAYS_IGNORED} resolve
     * to {@link Type#IGNORED}, and all remaining classes use {@link #fallback()}.
     */
    public Type verdict(String dottedClassName) {
        for (int i = 0; i < rules.size(); i++) {
            if (rules.get(i).matches(dottedClassName)) {
                return rules.get(i).type();
            }
        }
        if (isAlwaysIgnored(dottedClassName)) {
            return Type.IGNORED;
        }
        return fallback;
    }

    /**
     * Determines the recording-time instrumentation action for a dotted class name.
     *
     * <p>Explicit {@code compact} rules return {@link Action#COMPACT}, whereas implicit
     * fallback {@code COMPACT} resolves to {@link Action#SKIP}.
     */
    public Action actionFor(String dottedClassName) {
        for (int i = 0; i < rules.size(); i++) {
            if (rules.get(i).matches(dottedClassName)) {
                switch (rules.get(i).type()) {
                    case PROFILED:
                        return Action.PROFILED;
                    case COMPACT:
                        return Action.COMPACT;
                    default:
                        return Action.SKIP;
                }
            }
        }
        if (isAlwaysIgnored(dottedClassName)) {
            return Action.SKIP;
        }
        return fallback == Type.PROFILED ? Action.PROFILED : Action.SKIP;
    }

    /** Returns {@code true} if the class should be instrumented (either profiled or explicit compact). */
    public boolean shouldInstrument(String dottedClassName) {
        return actionFor(dottedClassName) != Action.SKIP;
    }

    /** Returns {@code true} if {@code dottedClassName} starts with any {@link #ALWAYS_IGNORED} prefix. */
    public static boolean isAlwaysIgnored(String dottedClassName) {
        if (dottedClassName == null) {
            return true;
        }
        for (int i = 0; i < ALWAYS_IGNORED.length; i++) {
            if (dottedClassName.startsWith(ALWAYS_IGNORED[i])) {
                return true;
            }
        }
        return false;
    }

    /** First rule determines fallback: inclusive filters default to COMPACT; exclusive filters default to PROFILED. */
    private static Type defaultVerdict(List<Rule> rules) {
        if (rules.isEmpty()) {
            return Type.PROFILED;
        }
        return rules.get(0).type() == Type.PROFILED ? Type.COMPACT : Type.PROFILED;
    }

    /**
     * Matches {@code name} by prefix when {@code pattern} contains no wildcards, or by full-string
     * glob when {@code *} or {@code ?} is present (avoiding regex compilation on class loading).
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
     * Linear/quadratic-bounded iterative glob matcher ({@code *} matches zero or more chars,
     * {@code ?} matches one char) without exponential backtracking on repeated wildcards.
     */
    private static boolean glob(String pattern, int pStart, String name, int nStart) {
        int p = pStart;
        int n = nStart;
        int starP = -1;
        int starN = -1;
        while (n < name.length()) {
            if (p < pattern.length()
                    && (pattern.charAt(p) == '?' || pattern.charAt(p) == name.charAt(n))) {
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

    @Override
    public String toString() {
        return "InstrumentFilter{" + toText() + ", default=" + fallback
                + ", alwaysIgnored=" + Arrays.asList(ALWAYS_IGNORED).size() + "}";
    }
}
