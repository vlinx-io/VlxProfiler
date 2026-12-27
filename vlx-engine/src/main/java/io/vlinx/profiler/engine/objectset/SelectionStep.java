package io.vlinx.profiler.engine.objectset;

import java.util.ArrayList;
import java.util.List;

/**
 * One step in a Heap Walker selection chain.
 *
 * <h2>Text Serialization for URLs</h2>
 *
 * <p>Entire selection chains are serialized into URL query parameters so refreshing or sharing a
 * link reproduces the exact view without relying on mutable server-side UI state. Steps are joined
 * with {@code |}:
 *
 * <pre>{@code class:12|in|ofclass:45|retained}</pre>
 *
 * <p>Meaning: "all instances of class 12 -> objects referencing them -> narrow to class 45 ->
 * everything retained by those objects". Backtracking simply truncates trailing segments.
 *
 * <h2>Absolute vs. Relative Steps</h2>
 *
 * <p>The first step must be <b>absolute</b> (selecting an initial object set by class, object IDs,
 * class loader, mark status, or inspection finding). All subsequent steps must be <b>relative</b>,
 * transforming the previous step's object set.
 */
public final class SelectionStep {

    /** Selection step kinds; kinds with {@code absolute == true} are valid only as the first step. */
    public enum Kind {
        /** All instances of a given class ID. */
        CLASS("class", true, true),
        /** All instances matching a display or JVM class name (stable across snapshots). */
        CLASS_NAME("classname", true, false),
        /** Explicitly listed object IDs. */
        OBJECTS("objects", true, false),
        /** All instances of classes loaded by a named class loader. */
        LOADER("loader", true, false),
        /**
         * Objects reported by an inspection finding, parameterized as {@code <inspection-id>/<index>}.
         *
         * <p>Keeps URLs compact instead of inlining tens of thousands of raw object IDs, and
         * requires a {@link HeapWalker.FindingResolver} configured on {@link HeapWalker}.
         */
        INSPECTION("inspection", true, false),
        /**
         * Objects allocated since the heap was marked.
         *
         * <p>Valid only on snapshots captured after a {@code markHeap} trigger/command; throws on
         * unmarked snapshots rather than returning the entire heap.
         */
        NEW("new", true, false),
        /** Objects referencing the current set, optionally filtered by referrer class ID. */
        IN("in", false, true),
        /** Objects referenced by the current set, optionally filtered by target class ID. */
        OUT("out", false, true),
        /** Immediate dominators of objects in the current set, optionally filtered by class ID. */
        DOM("dom", false, true),
        /** {@code java.lang.Class} objects of instances in the current set. */
        TYPE("type", false, false),
        /** Full retained object set (union of dominator subtrees) of the current set. */
        RETAINED("retained", false, false),
        /** Payload elements stored inside collections/containers in the current set. */
        ELEMENTS("elements", false, false),
        /** Narrows the current set to instances of a specific class ID. */
        OF_CLASS("ofclass", false, true);

        private final String tag;
        private final boolean absolute;
        private final boolean classArg;

        Kind(String tag, boolean absolute, boolean classArg) {
            this.tag = tag;
            this.absolute = absolute;
            this.classArg = classArg;
        }

        public String tag() {
            return tag;
        }

        /** Returns {@code true} if this step selects an initial set independent of any prior step. */
        public boolean absolute() {
            return absolute;
        }

        /** Returns {@code true} if this step's argument is an integer class ID. */
        public boolean classArg() {
            return classArg;
        }

        static Kind byTag(String tag) {
            for (Kind k : values()) {
                if (k.tag.equals(tag)) {
                    return k;
                }
            }
            throw new IllegalArgumentException("Unknown selection step kind: " + tag);
        }
    }

    private final Kind kind;
    private final String arg;

    private SelectionStep(Kind kind, String arg) {
        this.kind = kind;
        this.arg = arg;
    }

    public static SelectionStep of(Kind kind, String arg) {
        return new SelectionStep(kind, arg == null ? "" : arg);
    }

    public static SelectionStep ofClassId(Kind kind, int classId) {
        return new SelectionStep(kind, classId < 0 ? "" : Integer.toString(classId));
    }

    public Kind kind() {
        return kind;
    }

    /** Raw argument string, or {@code ""} when omitted. */
    public String arg() {
        return arg;
    }

    /** Parses the argument as a class ID, returning {@code -1} when omitted ("no class filter"). */
    public int classId() {
        if (arg.isEmpty()) {
            return -1;
        }
        try {
            return Integer.parseInt(arg.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "Expected class ID argument for step " + kind.tag() + ": " + arg);
        }
    }

    /** Parses the argument as a comma-separated list of object IDs. */
    public int[] objectIds() {
        if (arg.isEmpty()) {
            return new int[0];
        }
        String[] parts = arg.split(",");
        int[] ids = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                ids[i] = Integer.parseInt(parts[i].trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Object ID is not an integer: " + parts[i]);
            }
        }
        return ids;
    }

    /** Serializes this step back to text, inverse of {@link #parse(String)}. */
    public String toSpec() {
        return arg.isEmpty() ? kind.tag() : kind.tag() + ":" + arg;
    }

    /**
     * Parses a pipe-delimited selection chain, enforcing that the first step is absolute and all
     * following steps are relative. An empty or blank string returns an empty list.
     */
    public static List<SelectionStep> parse(String spec) {
        List<SelectionStep> steps = new ArrayList<>();
        if (spec == null || spec.isBlank()) {
            return steps;
        }
        for (String part : spec.split("\\|")) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int colon = trimmed.indexOf(':');
            String tag = colon < 0 ? trimmed : trimmed.substring(0, colon);
            String arg = colon < 0 ? "" : trimmed.substring(colon + 1);
            Kind kind = Kind.byTag(tag);
            boolean first = steps.isEmpty();
            if (first && !kind.absolute()) {
                throw new IllegalArgumentException(
                        "First step must select an initial object set; '" + tag
                                + "' operates on an existing selection");
            }
            if (!first && kind.absolute()) {
                throw new IllegalArgumentException(
                        "Step '" + tag + "' can only appear as the first step because it does not depend on a previous selection");
            }
            steps.add(new SelectionStep(kind, arg));
        }
        return steps;
    }

    /** Joins a list of steps into a pipe-delimited specification string. */
    public static String toSpec(List<SelectionStep> steps) {
        StringBuilder sb = new StringBuilder();
        for (SelectionStep step : steps) {
            if (sb.length() > 0) {
                sb.append('|');
            }
            sb.append(step.toSpec());
        }
        return sb.toString();
    }

    @Override
    public String toString() {
        return toSpec();
    }
}
