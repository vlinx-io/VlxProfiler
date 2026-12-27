package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.HeapGraph;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Finds shortest reference paths from GC roots to a target heap object.
 *
 * <p>Performs a backward breadth-first search from the target object along incoming edges until
 * reaching one or more GC roots, ensuring human-readable minimum-hop retention chains.
 *
 * <p>Work arrays are allocated once at construction time and reused across queries via a
 * monotonically increasing generation stamp to avoid clearing multi-million-element arrays on each
 * lookup. Instances are therefore not thread-safe.
 */
public final class GcRootPathFinder {

    /**
     * A reference path from a GC root to a target object.
     *
     * @param objectIds object IDs ordered from GC root (index 0) to target object (last index)
     * @param edges     reference edge index between each adjacent pair ({@code length == objectIds.length - 1}),
     *                  or -1 if no matching edge was found
     */
    public record Path(int[] objectIds, long[] edges) {

        public int length() {
            return objectIds.length;
        }

        public int rootObject() {
            return objectIds[0];
        }

        public int targetObject() {
            return objectIds[objectIds.length - 1];
        }
    }

    private final HeapGraph graph;
    private final ReverseRefIndex reverse;
    private final int[] visitStamp;
    private final int[] cameFrom;
    private int[] queue;
    private int stamp;

    public GcRootPathFinder(HeapGraph graph) {
        this(graph, ReverseRefIndex.build(graph));
    }

    public GcRootPathFinder(HeapGraph graph, ReverseRefIndex reverse) {
        this.graph = graph;
        this.reverse = reverse;
        int n = graph.objectCount();
        this.visitStamp = new int[n];
        this.cameFrom = new int[n];
        this.queue = new int[Math.min(Math.max(1024, n / 16), Math.max(1, n))];
    }

    /** Returns the single shortest path to a GC root, or {@code null} if unreachable. */
    public Path shortestPathToRoot(int objectId) {
        List<Path> paths = shortestPathsToRoot(objectId, 1);
        return paths.isEmpty() ? null : paths.get(0);
    }

    /**
     * Returns up to {@code limit} shortest paths to distinct GC roots ordered by increasing length,
     * showing when an object is kept alive via multiple independent root chains.
     */
    public List<Path> shortestPathsToRoot(int objectId, int limit) {
        List<Path> result = new ArrayList<>();
        if (objectId < 0 || objectId >= graph.objectCount() || limit <= 0) {
            return result;
        }
        stamp++;
        int head = 0;
        int tail = 0;
        queue = ensureCapacity(queue, 1);
        queue[tail++] = objectId;
        visitStamp[objectId] = stamp;
        cameFrom[objectId] = -1;

        while (head < tail) {
            int node = queue[head++];
            if (graph.isGcRoot(node)) {
                result.add(buildPath(node));
                if (result.size() >= limit) {
                    break;
                }
                // Continue expanding to discover paths from additional GC roots.
            }
            // Use 64-bit indices for predecessor ranges so heaps with >2B edges remain safe.
            long from = reverse.predecessorStart(node);
            long to = reverse.predecessorEnd(node);
            for (long i = from; i < to; i++) {
                int pred = reverse.predecessorAt(i);
                if (visitStamp[pred] == stamp) {
                    continue;
                }
                visitStamp[pred] = stamp;
                cameFrom[pred] = node;
                queue = ensureCapacity(queue, tail + 1);
                queue[tail++] = pred;
            }
        }
        return result;
    }

    /**
     * Reconstructs the forward path from {@code rootNode} to the target object by following
     * {@code cameFrom} pointers established during backward BFS.
     */
    private Path buildPath(int rootNode) {
        int count = 0;
        for (int node = rootNode; node != -1; node = cameFrom[node]) {
            count++;
        }
        int[] objects = new int[count];
        int i = 0;
        for (int node = rootNode; node != -1; node = cameFrom[node]) {
            objects[i++] = node;
        }
        long[] edges = new long[Math.max(0, count - 1)];
        for (int k = 0; k < edges.length; k++) {
            edges[k] = graph.findEdge(objects[k], objects[k + 1]);
        }
        return new Path(objects, edges);
    }

    private static int[] ensureCapacity(int[] array, int needed) {
        if (needed <= array.length) {
            return array;
        }
        return Arrays.copyOf(array, Math.max(needed, array.length + (array.length >> 1) + 16));
    }

    /**
     * Formats {@code path} as human-readable text:
     * <pre>
     * com.example.Cache @12  ← GC root
     *   ↓ entries
     * java.util.HashMap @13
     * </pre>
     */
    public String describe(Path path) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < path.objectIds().length; i++) {
            if (i > 0) {
                long edge = path.edges()[i - 1];
                // Resolve via refNameAt so snapshots without recorded field names yield an empty string cleanly
                String field = edge < 0 ? "?" : graph.refNameAt(edge);
                sb.append("  ↓ ").append(field.isEmpty() ? "[array element]" : field).append('\n');
            }
            sb.append(graph.describe(path.objectIds()[i]));
            if (i == 0) {
                sb.append("  ← GC root");
            }
            sb.append('\n');
        }
        return sb.toString();
    }
}
