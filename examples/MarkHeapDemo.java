/**
 * Heap-marking demo workload.
 *
 * <p>This program demonstrates a specific guarantee: heap marking identifies <b>which individual
 * object instances</b> are newly allocated, rather than merely subtracting per-class instance
 * counts.
 *
 * <p>After marking, the total number of live {@link Widget} instances remains <b>unchanged</b>,
 * while {@link #WIDGETS_REPLACED} of them are replaced with newly allocated instances and the
 * previous ones become unreachable. An implementation that only diffs class histograms reports
 * 0 new instances; an implementation that tracks object identity reports exactly
 * {@link #WIDGETS_REPLACED}.
 *
 * <p>A second class, {@link Gadget}, has zero instances at mark time and verifies the baseline
 * case where all newly created instances of a class must be recognized.
 *
 * <p>Four empty marker methods define the exact lifecycle points: {@link #markNow()},
 * {@link #dumpNow()}, {@link #unmarkNow()}, and {@link #dumpAgainNow()}. The last two are no-ops
 * unless an {@code unmarkHeap} trigger is configured. Using method-call triggers instead of timers
 * avoids sleep-based timing races and allows exact instance count assertions.
 *
 * <p>Usage:
 * <pre>
 * java -agentpath:libvlxagent.dylib=cpu=false,telemetry=false,\
 * trigger=name=mark;on=methodCall;method=MarkHeapDemo.markNow;do=markHeap,\
 * trigger=name=dump;on=methodCall;method=MarkHeapDemo.dumpNow;do=heapDump|saveSnapshot(/tmp/a.vlxsnap) \
 *      MarkHeapDemo
 * </pre>
 */
public final class MarkHeapDemo {

    /** Number of Widget instances created before marking, retained in a static array. */
    public static final int WIDGETS_BEFORE = 30_000;

    /**
     * Number of Widget instances replaced after marking.
     *
     * <p>Each replaced slot is overwritten with a newly allocated Widget, dropping references to
     * the previous instance. Total live Widget count remains {@link #WIDGETS_BEFORE}, while the
     * number of newly allocated instances is exactly this constant.
     */
    public static final int WIDGETS_REPLACED = 12_000;

    /** Number of Widget instances present at mark time and still live at heap dump time. */
    public static final int WIDGETS_KEPT = WIDGETS_BEFORE - WIDGETS_REPLACED;

    /** Number of Gadget instances created after marking (zero exist at mark time). */
    public static final int GADGETS_AFTER = 5_000;

    /** Retained Widget array preventing GC collection. */
    static Widget[] widgets;

    /** Retained Gadget array allocated after marking. */
    static Gadget[] gadgets;

    private MarkHeapDemo() {
    }

    public static void main(String[] args) throws Exception {
        widgets = new Widget[WIDGETS_BEFORE];
        for (int i = 0; i < WIDGETS_BEFORE; i++) {
            widgets[i] = new Widget(i);
        }
        System.out.println("Created " + WIDGETS_BEFORE + " Widget instances before marking");

        markNow();

        replaceWidgets();
        gadgets = new Gadget[GADGETS_AFTER];
        for (int i = 0; i < GADGETS_AFTER; i++) {
            gadgets[i] = new Gadget(i);
        }
        System.out.println("Replaced " + WIDGETS_REPLACED + " Widget instances after marking (total still "
                + WIDGETS_BEFORE + "), and created " + GADGETS_AFTER + " Gadget instances");

        dumpNow();

        // Clear the heap mark and take a second dump (no-op unless an unmarkHeap trigger is configured).
        unmarkNow();
        dumpAgainNow();

        // Snapshot capture runs synchronously on this thread; pause briefly so logs flush cleanly.
        Thread.sleep(200);
        System.out.println("Live Widgets: " + count(widgets) + ", live Gadgets: " + count(gadgets));
    }

    /**
     * Replaces the first {@link #WIDGETS_REPLACED} array slots with newly allocated instances.
     *
     * <p>Isolated in its own method so no local variable on {@code main}'s stack retains a
     * reference to any replaced Widget, keeping the exact live object count deterministic.
     */
    private static void replaceWidgets() {
        for (int i = 0; i < WIDGETS_REPLACED; i++) {
            widgets[i] = new Widget(1_000_000 + i);
        }
    }

    /** Empty hook method targeted by the markHeap trigger. */
    public static void markNow() {
    }

    /** Empty hook method targeted by the heapDump trigger. */
    public static void dumpNow() {
    }

    /** Empty hook method targeted by the unmarkHeap trigger. */
    public static void unmarkNow() {
    }

    /** Empty hook method targeted by the post-unmark heapDump trigger. */
    public static void dumpAgainNow() {
    }

    private static int count(Object[] array) {
        int n = 0;
        for (Object o : array) {
            if (o != null) {
                n++;
            }
        }
        return n;
    }

    /** Class present both before and after marking with constant total count but replaced instances. */
    public static final class Widget {
        final int id;
        final long stamp;

        Widget(int id) {
            this.id = id;
            this.stamp = id * 31L;
        }
    }

    /** Class with zero instances at mark time. */
    public static final class Gadget {
        final int id;

        Gadget(int id) {
            this.id = id;
        }
    }
}
