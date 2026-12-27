package io.vlinx.profiler.engine;

import io.vlinx.profiler.engine.MethodFilter.Rule;
import io.vlinx.profiler.engine.MethodFilter.Type;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link MethodFilter} integration with {@link CallTreeBuilder} and {@link HotSpotAnalyzer}
 * on deep framework call stacks.
 */
class FilteredCallTreeTest {

    /** Builds samples with an 8-frame Spring framework prefix leading into application methods. */
    private static CpuFixture thickFramework() {
        CpuFixture f = new CpuFixture();
        int main = f.method("com.example.app.Application.main");
        int[] framework = new int[8];
        String[] frameworkNames = {
                "org.springframework.boot.SpringApplication.run",
                "org.springframework.web.servlet.DispatcherServlet.doDispatch",
                "org.springframework.web.servlet.HandlerAdapter.handle",
                "org.springframework.web.method.InvocableHandlerMethod.invoke",
                "org.springframework.aop.framework.CglibAopProxy.intercept",
                "org.springframework.aop.framework.ReflectiveMethodInvocation.proceed",
                "org.springframework.transaction.interceptor.TransactionInterceptor.invoke",
                "org.springframework.data.repository.core.support.QueryExecutorMethodInterceptor.invoke",
        };
        for (int i = 0; i < framework.length; i++) {
            framework[i] = f.method(frameworkNames[i]);
        }
        int mine = f.method("com.example.app.OrderService.settle");
        int alsoMine = f.method("com.example.app.PriceCalculator.compute");
        int bridge = f.method("vlx.Unwind.unknownJavaState");

        // Root -> leaf: main, 8 framework frames, application method, nested application method
        int[] deep = new int[framework.length + 3];
        deep[0] = main;
        System.arraycopy(framework, 0, deep, 1, framework.length);
        deep[framework.length + 1] = mine;
        deep[framework.length + 2] = alsoMine;
        int s1 = f.stack(deep);

        // Second sample traverses only the first 4 framework frames to verify compact entry keeps the first frame
        int s2 = f.stack(main, framework[0], framework[1], framework[2], framework[3], mine);

        // Third sample ends in a sampler unwind pseudo-frame to verify ignored frames credit time to their caller
        int s3 = f.stack(main, framework[0], mine, bridge);

        f.sample(10_000_000L, 0, s1, 10_000_000L);
        f.sample(20_000_000L, 0, s2, 20_000_000L);
        f.sample(30_000_000L, 0, s3, 30_000_000L);
        return f;
    }

    @Test
    void unfilteredTreeBuriesApplicationCodeUnderEightFrameworkFrames() {
        CallTree tree = thickFramework().tree(CallTreeOptions.defaults().metric(TimeMetric.TOTAL));
        int mine = CpuFixture.nodeOf(tree, "com.example.app.OrderService.settle()");
        assertTrue(mine >= 0);
        assertEquals(9, tree.depthOf(mine), "main plus 8 framework frames places application code at depth 9");
        assertEquals(60_000_000L, tree.totalTime(), "three samples total 60ms");
    }

    @Test
    void compactsUnlistedFrameworkFramesIntoSingleEntryNode() {
        MethodFilter filter = MethodFilter.of(List.of(
                new Rule(Type.PROFILED, "com.example"),
                new Rule(Type.IGNORED, "vlx.Unwind")));
        CallTree tree = thickFramework().tree(CallTreeOptions.defaults()
                .metric(TimeMetric.TOTAL).methodFilter(filter));

        // Leading PROFILED rule makes unlisted org.springframework.* classes default to COMPACT
        assertEquals(Type.COMPACT, filter.verdict("org.springframework.web.servlet.DispatcherServlet"));

        int mine = CpuFixture.nodeOf(tree, "com.example.app.OrderService.settle()");
        assertTrue(mine >= 0);
        assertEquals(2, tree.depthOf(mine), "main -> compacted framework entry -> application method");

        int entry = tree.parentOf(mine);
        assertEquals("org.springframework.boot.SpringApplication.run()", tree.label(entry),
                "compacted region retains the outermost entry method into the framework");
        assertEquals(1, CpuFixture.countOf(tree, "org.springframework.boot.SpringApplication.run()"),
                "all 8 framework frames collapse into a single node");

        for (String label : CpuFixture.labels(tree)) {
            assertTrue(label.startsWith("com.example")
                            || label.equals("org.springframework.boot.SpringApplication.run()"),
                    "expected only application frames and single framework entry, but saw " + label);
        }
        assertEquals(60_000_000L, tree.totalTime(), "compacting preserves total time");
    }

    @Test
    void ignoredPseudoFrameCreditsTimeToCaller() {
        MethodFilter filter = MethodFilter.of(List.of(
                new Rule(Type.IGNORED, "vlx.Unwind")));
        CallTree tree = thickFramework().tree(CallTreeOptions.defaults()
                .metric(TimeMetric.TOTAL).methodFilter(filter));

        assertEquals(-1, CpuFixture.nodeOf(tree, "vlx.Unwind.unknownJavaState()"),
                "ignored pseudo-frame must not appear in tree");

        CallTree unfiltered = thickFramework().tree(CallTreeOptions.defaults().metric(TimeMetric.TOTAL));
        // Sample #3's 30ms self time moves from the ignored pseudo-frame to its caller OrderService.settle()
        assertEquals(20_000_000L, selfOf(unfiltered, "com.example.app.OrderService.settle()"),
                "unfiltered self time includes only sample #2 (20ms)");
        assertEquals(50_000_000L, selfOf(tree, "com.example.app.OrderService.settle()"),
                "30ms from ignored pseudo-frame is credited to caller");
        assertEquals(60_000_000L, tree.totalTime(), "total tree weight remains unchanged");
    }

    /** Sums selfTime across all tree nodes matching {@code label}. */
    private static long selfOf(CallTree tree, String label) {
        long sum = 0;
        for (int n = 0; n < tree.nodeCount(); n++) {
            if (tree.label(n).equals(label)) {
                sum += tree.selfTime(n);
            }
        }
        return sum;
    }

    @Test
    void hotSpotsAndCallTreeReflectIdenticalFilteredStacks() {
        MethodFilter filter = MethodFilter.of(List.of(new Rule(Type.PROFILED, "com.example")));
        CallTreeOptions options = CallTreeOptions.defaults()
                .metric(TimeMetric.TOTAL).methodFilter(filter);
        CpuFixture f = thickFramework();

        CallTree tree = f.tree(options);
        List<HotSpot> spots = new HotSpotAnalyzer(f.methods(), f.stacks())
                .analyze(f.samples(), options, 0);

        long treeTotal = tree.totalTime();
        HotSpot entry = spots.stream()
                .filter(h -> h.label().equals("org.springframework.boot.SpringApplication.run()"))
                .findFirst().orElseThrow();
        assertEquals(treeTotal, entry.totalTime(), "framework entry total time must match across views");

        long selfSum = spots.stream().mapToLong(HotSpot::selfTime).sum();
        assertEquals(treeTotal, selfSum, "sum of self times equals filtered total weight");
    }

    @Test
    void sampleWithEntireStackIgnoredDisappearsFromTotalAndFilteredWeight() {
        CpuFixture f = new CpuFixture();
        int a = f.method("com.example.A.run");
        int noise = f.method("vlx.noise.X.y");
        f.sample(10_000_000L, 0, f.stack(a), 10_000_000L);
        f.sample(20_000_000L, 0, f.stack(noise), 20_000_000L);

        CallTreeOptions options = CallTreeOptions.defaults().metric(TimeMetric.TOTAL)
                .methodFilter(MethodFilter.of(List.of(new Rule(Type.IGNORED, "vlx."))));
        CallTree tree = f.tree(options);

        assertEquals(10_000_000L, tree.totalTime(), "fully ignored 20ms sample is dropped");
        assertEquals(10_000_000L,
                new CallTreeBuilder(f.methods(), f.stacks()).filteredWeight(f.samples(), options),
                "percentage denominator shrinks accordingly");
    }
}
