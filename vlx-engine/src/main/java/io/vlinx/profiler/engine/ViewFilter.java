package io.vlinx.profiler.engine;

/**
 * View-level filter: controls which rows are visible in the current view without changing how
 * underlying profiling data is aggregated.
 *
 * <p>This is distinct from {@link MethodFilter}. A method filter transforms the <b>Call Tree
 * itself</b> — collapsed framework frames merge into a single node, ignored methods disappear,
 * and self/total times are re-attributed accordingly. A view filter merely selects matching rows
 * from an already computed view; none of the numbers change.
 *
 * <p>They are kept separate because their lifecycles differ. Method filters are part of session
 * analysis configuration and are reused across analyses, whereas a view filter is an interactive
 * search ("show me methods matching {@code parse}") discarded right after inspection. Combining
 * them would force rebuilding a multi-million-node Call Tree on every keystroke.
 *
 * <p>The four matching modes match JProfiler's view filters: contains, starts with, ends with,
 * and equals. Matching is always case-insensitive.
 */
public final class ViewFilter {

    /** String matching mode. */
    public enum Mode {
        /** Substring match. */
        CONTAINS,
        /** Prefix match. */
        STARTS_WITH,
        /** Suffix match. */
        ENDS_WITH,
        /** Exact case-insensitive match. */
        EQUALS
    }

    private static final ViewFilter NONE = new ViewFilter(Mode.CONTAINS, "");

    private final Mode mode;
    private final String text;
    /** Pre-lowercased filter string to avoid per-candidate conversion. */
    private final String lowered;

    private ViewFilter(Mode mode, String text) {
        this.mode = mode;
        this.text = text;
        this.lowered = text.toLowerCase();
    }

    /** Returns an inactive filter that matches everything. */
    public static ViewFilter none() {
        return NONE;
    }

    public static ViewFilter of(Mode mode, String text) {
        if (text == null || text.isBlank()) {
            return NONE;
        }
        return new ViewFilter(mode == null ? Mode.CONTAINS : mode, text.trim());
    }

    /** Parses a matching mode from its API contract string: contains / starts / ends / equals. */
    public static Mode parseMode(String text) {
        if (text == null || text.isBlank()) {
            return Mode.CONTAINS;
        }
        return switch (text.trim().toLowerCase()) {
            case "contains" -> Mode.CONTAINS;
            case "starts", "startswith", "starts_with" -> Mode.STARTS_WITH;
            case "ends", "endswith", "ends_with" -> Mode.ENDS_WITH;
            case "equals", "equal", "eq" -> Mode.EQUALS;
            default -> throw new IllegalArgumentException(
                    "View filter mode must be contains, starts, ends, or equals; got: " + text);
        };
    }

    public Mode mode() {
        return mode;
    }

    public String text() {
        return text;
    }

    /** Returns whether filtering is active; callers can skip filtering entirely when false. */
    public boolean isActive() {
        return !text.isEmpty();
    }

    /** Returns true if {@code name} matches this filter (always true when inactive). */
    public boolean matches(String name) {
        if (!isActive()) {
            return true;
        }
        if (name == null) {
            return false;
        }
        String candidate = name.toLowerCase();
        return switch (mode) {
            case CONTAINS -> candidate.contains(lowered);
            case STARTS_WITH -> candidate.startsWith(lowered);
            case ENDS_WITH -> candidate.endsWith(lowered);
            case EQUALS -> candidate.equals(lowered);
        };
    }

    @Override
    public String toString() {
        return isActive() ? "ViewFilter{" + mode + " '" + text + "'}" : "ViewFilter{none}";
    }
}
