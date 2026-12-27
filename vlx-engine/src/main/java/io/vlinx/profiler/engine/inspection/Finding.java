package io.vlinx.profiler.engine.inspection;

import java.util.Arrays;

/**
 * A single inspection finding representing a group of problematic objects discovered in the heap.
 *
 * <p>Every finding provides four essential pieces of information:
 *
 * <ol>
 *   <li><b>Human-readable summary</b> ({@link #title}): states clearly what was found rather than
 *       dumping raw object IDs;
 *   <li><b>Estimated savings</b> ({@link #savingsBytes}): quantifies potential memory reduction so
 *       findings can be prioritized, accompanied by {@link #savingsBasis} explaining the formula;
 *   <li><b>Target object IDs</b> ({@link #objectIds}): allows seamless drill-down in the Heap Walker;
 *   <li><b>Retained size</b> ({@link #retainedBytes}): provides a uniform metric across different
 *       inspections with nested dominator overlap deduplicated.
 * </ol>
 *
 * @param inspectionId  identifier of the inspection that produced this finding
 * @param index         0-based index within the inspection, forming the Heap Walker step
 *                      {@code inspection:<id>/<index>} (e.g. {@code inspection:large-arrays/0})
 * @param title         concise summary of the finding
 * @param detail        explanation of the detection criteria and remediation guidance
 * @param objectCount   total number of matching objects (may exceed {@code objectIds.length}; see {@link #truncated})
 * @param shallowBytes  sum of shallow sizes of the listed objects
 * @param retainedBytes combined retained size of the listed objects without double-counting nested subtrees
 * @param savingsBytes  estimated reclaimable bytes according to this inspection's metric
 * @param savingsBasis  one-sentence explanation of how {@code savingsBytes} is calculated
 * @param truncated     whether {@code objectIds} was capped at {@link #MAX_OBJECTS}
 */
public record Finding(String inspectionId, int index, String title, String detail,
                      long objectCount, long shallowBytes, long retainedBytes,
                      long savingsBytes, String savingsBasis,
                      int[] objectIds, boolean truncated) {

    /** Maximum number of object IDs retained per finding to bound memory and payload size. */
    public static final int MAX_OBJECTS = 50_000;

    /** Returns the Heap Walker selection step specification for this finding. */
    public String walkerSpec() {
        return "inspection:" + inspectionId + "/" + index;
    }

    /** Returns a copy of this finding with {@code newIndex} assigned after sorting by savings. */
    public Finding withIndex(int newIndex) {
        return new Finding(inspectionId, newIndex, title, detail, objectCount, shallowBytes,
                retainedBytes, savingsBytes, savingsBasis, objectIds, truncated);
    }

    @Override
    public String toString() {
        return inspectionId + "/" + index + " " + title
                + " (" + objectCount + " objects, saves " + savingsBytes + " bytes)";
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Finding f && f.inspectionId.equals(inspectionId) && f.index == index
                && Arrays.equals(f.objectIds, objectIds);
    }

    @Override
    public int hashCode() {
        return inspectionId.hashCode() * 31 + index;
    }
}
