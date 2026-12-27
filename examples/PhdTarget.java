import java.util.ArrayList;
import java.util.List;

/**
 * PHD heap-dump import demo workload: runs on OpenJ9 and writes a Portable Heap Dump (PHD) on VM
 * shutdown.
 *
 * <p>Object counts are declared as public constants so automated checks can reconcile histogram
 * totals directly against the source.
 *
 * <p>Retained object shapes are deterministic for Dominator Tree verification:
 * <ul>
 *   <li>Each {@code Widget} exclusively owns a freshly constructed {@code String} (not interned),
 *       which in turn exclusively owns a {@code byte[]}. Each {@code Widget} therefore dominates
 *       three objects.</li>
 *   <li>Each {@code Gadget} exclusively owns an {@code int[64]}. Each {@code Gadget} therefore
 *       dominates two objects.</li>
 * </ul>
 * If the Dominator Tree misses or misroutes edges, retained sizes immediately fail to match.
 *
 * <p>Exporting a PHD dump (uses no OpenJ9-specific APIs and compiles on any JDK):
 * <pre>{@code
 * $SEMERU/bin/javac -d /tmp/out examples/PhdTarget.java
 * $SEMERU/bin/java -Djava.awt.headless=true \
 *     "-Xdump:heap:events=vmstop,file=/tmp/out/heap.%pid.phd" -cp /tmp/out PhdTarget
 * }</pre>
 * Installing IBM Semeru (OpenJ9): {@code brew install --cask semeru-jdk-open@21}.
 */
public class PhdTarget {

    public static final int WIDGETS = 50000;
    public static final int GADGETS = 12000;

    /** Each Widget dominates itself, its String, and the String's backing byte[]. */
    static class Widget {
        long a;
        long b;
        String name;

        Widget(String name) {
            this.name = name;
        }
    }

    /** Each Gadget dominates itself and its int[64] payload. */
    static class Gadget {
        int[] payload = new int[64];
    }

    /** Static holder; PHD dumps omit GC roots, so the importer roots class objects and their static fields. */
    static final List<Object> HELD = new ArrayList<>();

    public static void main(String[] args) {
        for (int i = 0; i < WIDGETS; i++) {
            // Construct dynamically so instances do not share a string-pool literal and retained size stays exact.
            HELD.add(new Widget("w" + (i % 97)));
        }
        for (int i = 0; i < GADGETS; i++) {
            HELD.add(new Gadget());
        }
        System.out.println("Retained " + HELD.size() + " objects (Widget=" + WIDGETS
                + ", Gadget=" + GADGETS + ")");
    }
}
