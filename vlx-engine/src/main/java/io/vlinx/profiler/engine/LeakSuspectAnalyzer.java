package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.HeapGraph;

import java.util.ArrayList;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.IntFunction;

/**
 * Leak Suspects analyzer: detects objects retaining an unusually large fraction of the live heap
 * and pinpoints their internal accumulation structures.
 *
 * <p>Live memory in a healthy heap is distributed across independent subsystems; when a single
 * dominator retains a large chunk of the heap, it typically indicates an unbounded or leaking
 * container. Analysis proceeds in three steps:
 *
 * <ol>
 *   <li><b>Find suspects:</b> select top-level dominators whose retained size exceeds the
 *       threshold (10% of reachable heap by default). If no top-level object qualifies, fall back
 *       to global top dominators so leaks rooted deeper beneath thread objects are still caught.</li>
 *   <li><b>Locate the accumulation point:</b> walk down the dominator tree as long as a single
 *       child accounts for at least {@link #ACCUMULATION_SHARE} (80%) of its parent's retained
 *       size, stopping where memory fans out across multiple children (typically a backing array
 *       or linked-node chain). Reporting both the outer suspect and the inner accumulation point
 *       distinguishes "which component owns the leak" from "which data structure holds the items".</li>
 *   <li><b>Summarize subtree composition:</b> aggregate shallow sizes and instance counts by class
 *       within the accumulation point's dominated subtree and report the top classes.</li>
 * </ol>
 */
public final class LeakSuspectAnalyzer {

    /** Default retained-size share threshold (10% of live reachable heap). */
    public static final double DEFAULT_THRESHOLD = 0.10;

    /** Concentration ratio required to keep descending toward an accumulation point. */
    private static final double ACCUMULATION_SHARE = 0.8;

    /** Maximum number of top classes reported per suspect subtree. */
    private static final int TOP_CLASS_COUNT = 5;

    /** Class breakdown entry within an accumulation point's dominated subtree. */
    public record ClassShare(String className, long retainedBytes, long instanceCount) {
    }

    /**
     * A detected memory leak suspect.
     *
     * @param objectId             suspect dominator object ID
     * @param retainedSize         retained size in bytes
     * @param shareOfHeap          fraction of total reachable heap size in {@code [0, 1]}
     * @param accumulationObjectId object ID where retained memory actually fans out (may equal {@code objectId})
     * @param topClasses           largest classes by bytes inside the accumulation subtree
     * @param summary              single-paragraph human-readable diagnosis
     */
    public record Suspect(int objectId, String description, long retainedSize, double shareOfHeap,
                          int accumulationObjectId, String accumulationDescription,
                          List<ClassShare> topClasses, String summary) {
    }

    private final HeapGraph graph;
    private final DominatorTree dominators;
    private IntFunction<String> describer;

    public LeakSuspectAnalyzer(HeapGraph graph, DominatorTree dominators) {
        this.graph = graph;
        this.dominators = dominators;
        this.describer = graph::describe;
    }

    /**
     * Overrides how objects are formatted in descriptions and summaries.
     *
     * <p>By default {@link HeapGraph#describe(int)} renders class objects as
     * {@code java.lang.Class @37631}; callers with a class-object reverse lookup table can supply
     * a richer describer so static-field leaks name the owning class directly.
     */
    public LeakSuspectAnalyzer describer(IntFunction<String> describer) {
        this.describer = describer;
        return this;
    }

    private String describe(int objectId) {
        return describer.apply(objectId);
    }

    public List<Suspect> analyze() {
        return analyze(DEFAULT_THRESHOLD, 5);
    }

    public List<Suspect> analyze(double thresholdShare, int maxSuspects) {
        long total = dominators.totalReachableSize();
        List<Suspect> suspects = new ArrayList<>();
        if (total <= 0 || maxSuspects <= 0) {
            return suspects;
        }
        long threshold = (long) Math.ceil(total * thresholdShare);

        int[] candidates = dominators.topLevelObjects();
        boolean anyTopLevelOverThreshold = candidates.length > 0
                && dominators.retainedSize(candidates[0]) >= threshold;
        if (!anyTopLevelOverThreshold) {
            // No single top-level root crossed the threshold; search deeper global top dominators.
            candidates = dominators.topDominators(Math.max(16, maxSuspects * 8));
        }

        Set<Integer> reported = new HashSet<>();
        for (int candidate : candidates) {
            if (suspects.size() >= maxSuspects) {
                break;
            }
            long retainedSize = dominators.retainedSize(candidate);
            if (retainedSize < threshold) {
                continue;
            }
            if (hasReportedAncestor(candidate, reported)) {
                continue;   // Already covered by an ancestor dominator; skip duplicate reporting.
            }
            reported.add(candidate);

            int accumulation = findAccumulationPoint(candidate);
            List<ClassShare> topClasses = topClassesOfSubtree(accumulation);
            double share = (double) retainedSize / total;
            String summary = buildSummary(candidate, retainedSize, share, accumulation, topClasses);
            suspects.add(new Suspect(candidate, describe(candidate), retainedSize, share,
                    accumulation, describe(accumulation), topClasses, summary));
        }
        return suspects;
    }

    /** Returns {@code true} if any strict dominator of {@code objectId} was already reported. */
    private boolean hasReportedAncestor(int objectId, Set<Integer> reported) {
        int node = dominators.idomOf(objectId);
        while (node >= 0) {
            if (reported.contains(node)) {
                return true;
            }
            node = dominators.idomOf(node);
        }
        return false;
    }

    /** Walks down the dominator tree from {@code objectId} to the deepest single-child bottleneck. */
    private int findAccumulationPoint(int objectId) {
        int node = objectId;
        while (true) {
            long parentRetained = dominators.retainedSize(node);
            int best = -1;
            long bestRetained = 0;
            for (int i = dominators.childRangeStart(node); i < dominators.childRangeEnd(node); i++) {
                int child = dominators.childAt(i);
                long r = dominators.retainedSize(child);
                if (r > bestRetained) {
                    bestRetained = r;
                    best = child;
                }
            }
            if (best < 0 || bestRetained < parentRetained * ACCUMULATION_SHARE) {
                return node;
            }
            node = best;
        }
    }

    /** Aggregates shallow bytes and instance counts by class within {@code rootObject}'s subtree. */
    private List<ClassShare> topClassesOfSubtree(int rootObject) {
        int classCount = graph.classes().size();
        long[] bytes = new long[classCount];
        long[] instances = new long[classCount];
        dominators.forEachInSubtree(rootObject, oid -> {
            int classId = graph.classIdOf(oid);
            if (classId >= 0 && classId < classCount) {
                bytes[classId] += graph.shallowSizeOf(oid);
                instances[classId]++;
            }
        });
        List<ClassShare> shares = new ArrayList<>();
        for (int classId = 0; classId < classCount; classId++) {
            if (instances[classId] > 0) {
                shares.add(new ClassShare(graph.classes().displayName(classId),
                        bytes[classId], instances[classId]));
            }
        }
        shares.sort(Comparator.comparingLong(ClassShare::retainedBytes).reversed());
        return List.copyOf(shares.subList(0, Math.min(TOP_CLASS_COUNT, shares.size())));
    }

    private String buildSummary(int objectId, long retainedSize, double share,
                                int accumulation, List<ClassShare> topClasses) {
        StringBuilder sb = new StringBuilder();
        sb.append(describe(objectId))
                .append(" retains ").append(formatBytes(retainedSize))
                .append(" (").append(formatPercent(share)).append(" of live heap).");
        if (accumulation != objectId) {
            sb.append(" Accumulated in ").append(describe(accumulation)).append('.');
        }
        if (!topClasses.isEmpty()) {
            ClassShare top = topClasses.get(0);
            sb.append(" Largest class: ").append(top.className())
                    .append(" (").append(top.instanceCount()).append(" instances, ")
                    .append(formatBytes(top.retainedBytes())).append(").");
        }
        return sb.toString();
    }

    static String formatBytes(long bytes) {
        String[] units = {"B", "KB", "MB", "GB", "TB"};
        double value = bytes;
        int unit = 0;
        while (value >= 1024 && unit < units.length - 1) {
            value /= 1024;
            unit++;
        }
        return unit == 0 ? bytes + " B" : String.format("%.1f %s", value, units[unit]);
    }

    static String formatPercent(double share) {
        return String.format("%.1f%%", share * 100);
    }

    /** Formats leak suspects into a plain-text diagnostic report. */
    public String report(List<Suspect> suspects) {
        if (suspects.isEmpty()) {
            return "No objects with abnormally concentrated retained size found.";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("Found ").append(suspects.size()).append(" leak suspect(s):\n");
        int index = 1;
        for (Suspect s : suspects) {
            sb.append('\n').append(index++).append(". ").append(s.summary()).append('\n');
            for (ClassShare c : s.topClasses()) {
                sb.append("   - ").append(c.className()).append(": ")
                        .append(c.instanceCount()).append(" instances, ")
                        .append(formatBytes(c.retainedBytes())).append('\n');
            }
        }
        return sb.toString();
    }
}
