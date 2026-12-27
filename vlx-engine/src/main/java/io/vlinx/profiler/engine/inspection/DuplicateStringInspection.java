package io.vlinx.profiler.engine.inspection;

import io.vlinx.profiler.engine.DominatorTree;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.HeapPrimitives;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Duplicate Strings inspection: identifies distinct {@code java.lang.String} instances carrying
 * identical character content in separate memory allocations.
 *
 * <h2>Memory Cost</h2>
 *
 * <p>A 23-character Latin-1 string occupies 24 bytes for the {@code String} wrapper plus 40 bytes
 * for its backing {@code byte[]} (64 bytes total). Storing 10,000 copies of the same status code,
 * type tag, or tenant name wastes ~640 KB, yet a class histogram only shows total {@code String}
 * instance counts without revealing duplicate values.
 *
 * <h2>Grouping Criterion</h2>
 *
 * <p>Strings are grouped by {@code (contentHash64, charLength)}, where the 64-bit FNV-1a hash and
 * character length were recorded at capture time in {@link HeapPrimitives}. Combining 64-bit hash
 * with exact length avoids hash-collision false positives even when sample text was not retained.
 *
 * <h2>Estimated Savings</h2>
 *
 * <p>Deduplicating a group to a single canonical instance saves the group's total retained size
 * minus one instance's retained size. Using retained size rather than shallow size accounts for
 * both the backing {@code byte[]} and cases where multiple {@code String} wrappers already share
 * the same backing array (whose retained size is just the 24-byte wrapper).
 */
public final class DuplicateStringInspection implements Inspection {

    private static final String STRING = "java/lang/String";

    /** Minimum duplicate copies in a group before reporting. */
    private static final int MIN_GROUP = 3;

    @Override
    public String id() {
        return "duplicate-strings";
    }

    @Override
    public String title() {
        return "Duplicate Strings";
    }

    @Override
    public String summary() {
        return "Distinct String instances with identical content each occupying separate memory. "
                + "Class histograms only report total String counts without revealing duplicates.";
    }

    @Override
    public String unavailableReason(InspectionContext context) {
        if (context.classIdOf(STRING) < 0) {
            return "No java.lang.String instances in this heap";
        }
        if (context.primitives().isEmpty()) {
            return "String content hashes were not recorded in this snapshot. Re-record with "
                    + "heap.primitives=true in the agent options";
        }
        return "";
    }

    /** A group of String object IDs sharing identical hash and character length. */
    private static final class Group {
        int[] ids = new int[4];
        int size;
        int length;
        long hash;

        void add(int oid) {
            if (size == ids.length) {
                ids = Arrays.copyOf(ids, ids.length * 2);
            }
            ids[size++] = oid;
        }
    }

    @Override
    public List<Finding> run(InspectionContext context) {
        int stringClass = context.classIdOf(STRING);
        HeapPrimitives primitives = context.primitives();
        if (stringClass < 0 || primitives.isEmpty()) {
            return List.of();
        }
        HeapGraph graph = context.graph();
        DominatorTree dominators = context.dominators();
        int objectCount = context.objectCount();

        // Key combines 64-bit content hash and length so different-length strings cannot collide.
        Map<Long, Group> groups = new HashMap<>();
        for (int oid = 0; oid < objectCount; oid++) {
            if (graph.classIdOf(oid) != stringClass) {
                continue;
            }
            int length = primitives.valueOf(oid);
            if (length == HeapPrimitives.NOT_RECORDED) {
                continue;
            }
            long hash = primitives.hashOf(oid);
            long key = hash * 31 + length;
            Group group = groups.get(key);
            if (group == null) {
                group = new Group();
                group.hash = hash;
                group.length = length;
                groups.put(key, group);
            }
            group.add(oid);
        }

        List<Finding> findings = new ArrayList<>();
        for (Group group : groups.values()) {
            if (group.size < MIN_GROUP) {
                continue;
            }
            int[] ids = Arrays.copyOf(group.ids, Math.min(group.size, Finding.MAX_OBJECTS));
            long shallow = context.shallowOf(ids);
            long retained = context.retainedOf(ids);
            // Keep one canonical instance and deduplicate the remaining copies
            long keepOne = dominators.retainedSize(ids[0]);
            // Scale retained bytes proportionally when object IDs were truncated at MAX_OBJECTS
            double scale = (double) group.size / ids.length;
            long savings = Math.max(0, Math.round((retained - keepOne) * scale));

            String sample = primitives.sampleOf(group.hash);
            String quoted = sample == null ? "(text not recorded)" : "\"" + shorten(sample) + "\"";
            String title = quoted + " has " + group.size + " copies, saving "
                    + LargeArrayInspection.human(savings);
            String detail = "Length: " + group.length
                    + " characters. Keeping one canonical instance and deduplicating the rest saves this memory. "
                    + (sample == null
                            ? "Sample text is recorded only for the highest-frequency strings; "
                              + "open this finding to inspect the individual String objects."
                            : "Consider replacing repeated values at parse time with an enum or "
                              + "canonical lookup table, or using String.intern().");
            findings.add(new Finding(id(), 0, title, detail, group.size, shallow, retained,
                    savings,
                    "Keep one canonical instance and deduplicate the rest: group retained size minus one instance's retained size",
                    ids, group.size > ids.length));
        }
        return findings;
    }

    /** Truncates multi-line or long string previews for single-line table display. */
    private static String shorten(String text) {
        String oneLine = text.replace('\n', ' ').replace('\r', ' ');
        return oneLine.length() <= 40 ? oneLine : oneLine.substring(0, 40) + "...";
    }
}
