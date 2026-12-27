package io.vlinx.profiler.snapshot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests prefix sharing and frame reconstruction order in {@link StackTree}. */
class StackTreeTest {

    @TempDir
    Path tempDir;

    @Test
    void sharedBottomPrefixIsStoredOnlyOnce() throws IOException {
        Path file = tempDir.resolve("stacks.vlxsnap");
        int s1;
        int s2;
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            int a = w.internMethod("A", "a", "()V", null, 0);
            int b = w.internMethod("B", "b", "()V", null, 0);
            int c = w.internMethod("C", "c", "()V", null, 0);
            int d = w.internMethod("D", "d", "()V", null, 0);
            // Both stacks share the bottom two frames: [.., b, a]
            s1 = w.internStack(new int[]{c, b, a}, null);
            s2 = w.internStack(new int[]{d, b, a}, null);
            // Two 3-frame stacks share a and b, yielding 4 nodes rather than 6.
            assertEquals(4, w.stackNodeCount());
            assertNotEquals(s1, s2);
        }
        try (SnapshotReader r = SnapshotReader.open(file)) {
            StackTree tree = r.stacks();
            assertEquals(4, tree.nodeCount());
            assertEquals(3, tree.depth(s1));
            assertEquals(3, tree.depth(s2));
            assertEquals(3, tree.maxDepth());
        }
    }

    @Test
    void walkedStackOrderIsTopToBottom() throws IOException {
        Path file = tempDir.resolve("order.vlxsnap");
        int stack;
        int top;
        int bottom;
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            bottom = w.internMethod("com/example/App", "main", "()V", null, 0);
            int mid = w.internMethod("com/example/Service", "handle", "()V", null, 0);
            top = w.internMethod("com/example/Repo", "query", "()V", null, 0);
            stack = w.internStack(new int[]{top, mid, bottom}, new int[]{11, 22, 33});
        }
        try (SnapshotReader r = SnapshotReader.open(file)) {
            StackTree tree = r.stacks();
            int[] frames = tree.walkStack(stack);
            assertEquals(3, frames.length);
            assertEquals(top, frames[0], "First frame must be the top of stack (currently executing method)");
            assertEquals(bottom, frames[2], "Last frame must be the bottom of stack");
            assertEquals(top, tree.topMethod(stack));
            assertEquals(11, tree.lineOf(stack));
            assertTrue(tree.containsMethod(stack, bottom));

            // Reusable buffer variant must yield the exact same frames.
            int[] buffer = new int[8];
            assertEquals(3, tree.walkInto(stack, buffer));
            assertArrayEquals(frames, java.util.Arrays.copyOf(buffer, 3));
        }
    }

    @Test
    void emptyStackHandling() throws IOException {
        Path file = tempDir.resolve("emptystack.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            assertEquals(-1, w.internStack(new int[0], null));
            assertEquals(-1, w.internStack(null, null));
        }
        try (SnapshotReader r = SnapshotReader.open(file)) {
            assertEquals(0, r.stacks().depth(-1));
            assertEquals(-1, r.stacks().topMethod(-1));
            assertEquals(0, r.stacks().walkStack(-1).length);
        }
    }

    @Test
    void frameByFramePushMatchesWholeStackIntern() throws IOException {
        Path file = tempDir.resolve("push.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            int a = w.internMethod("A", "a", "()V", null, 0);
            int b = w.internMethod("B", "b", "()V", null, 0);
            int viaPush = w.pushFrame(w.pushFrame(-1, a, 1, 0), b, 2, 0);
            int viaIntern = w.internStack(new int[]{b, a}, new int[]{2, 1});
            assertEquals(viaPush, viaIntern, "Identical frame sequences must intern to the same tree node");
        }
    }
}
