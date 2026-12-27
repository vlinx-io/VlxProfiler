package io.vlinx.profiler.idea;

import com.intellij.execution.application.ApplicationConfiguration;
import com.intellij.execution.configurations.JavaParameters;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.psi.PsiFile;
import com.intellij.testFramework.LoggedErrorProcessor;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import io.vlinx.profiler.gate.CaptureSpec;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * End-to-end tests running the plugin inside a real IntelliJ Platform fixture.
 *
 * <p>Tests execute against real PSI, real editors, and real run configuration parameters supplied
 * by the IntelliJ Platform test framework rather than mocks, verifying actual IDE integration.
 *
 * <p>External inputs passed from Gradle:
 * <ul>
 *   <li>{@code -PvlxTestSnapshot} path to a real {@code .vlxsnap} snapshot</li>
 *   <li>{@code -PvlxTestDistDir} path to the {@code dist/} directory containing the agent and JARs</li>
 * </ul>
 * When an external input is omitted, the corresponding test logs a skip notice explicitly.
 */
public class VlxPluginTest extends BasePlatformTestCase {

    /** Target source file where slowHash is the top hot spot and navigation must land on its declaration. */
    private static final String DEMO_SOURCE = """
            package com.example;

            public final class DemoApp {

                public static void main(String[] args) {
                    long total = 0;
                    for (int i = 0; i < 10; i++) {
                        total += slowHash(i);
                    }
                    System.out.println(total);
                }

                static long slowHash(int seed) {
                    long h = seed;
                    for (int i = 0; i < 20000; i++) {
                        h = h * 31 + i;
                    }
                    return h;
                }
            }
            """;

    /**
     * Suppresses an unrelated bundled-plugin error during fixture teardown.
     *
     * <p>IntelliJ Ultimate loads bundled plugins in the test fixture; the Vue LSP activation rule
     * registers a VFS listener that throws on temp file cleanup without a frontend runtime, which
     * the platform test logger otherwise turns into a test failure. Only that specific message is
     * ignored; all other errors fail the test as usual.
     */
    @Override
    protected void tearDown() throws Exception {
        LoggedErrorProcessor.executeWith(new LoggedErrorProcessor() {
            @Override
            public Set<Action> processError(String category, String message, String[] details,
                                            Throwable throwable) {
                String text = message == null ? "" : message;
                if (text.contains("VueLspServerActivationRule")) {
                    return Set.of();
                }
                return super.processError(category, message, details, throwable);
            }
        }, super::tearDown);
    }

    private static Path snapshot() {
        String value = System.getProperty("vlx.test.snapshot", "");
        return value.isBlank() ? null : Path.of(value);
    }

    private static String distDir() {
        return System.getProperty("vlx.test.distDir", "");
    }

    /** Agent discovery reuses vlx-gate, shared with the Maven and Gradle build plugins. */
    public void testFindsAgentThroughGate() {
        if (distDir().isBlank()) {
            System.out.println("Skipped: -PvlxTestDistDir was not provided");
            return;
        }
        VlxSettings.of(getProject()).settings().distDir = distDir();
        Path library = VlxPaths.agentLibrary(getProject());
        assertNotNull("Agent native library not found in " + distDir(), library);
        assertTrue("Resolved agent path is not a regular file: " + library, Files.isRegularFile(library));

        Path cli = VlxPaths.cliJar(getProject());
        assertNotNull("vlx-cli.jar not found in " + distDir(), cli);
        System.out.println("Found agent: " + library);
        System.out.println("Found CLI: " + cli);
    }

    /**
     * Verifies agent VM parameter injection through the real plugin path.
     *
     * <p>Exercises {@link VlxRunExtension} directly with a real run configuration and
     * {@link JavaParameters} rather than manually reconstructing strings from {@link CaptureSpec}.
     */
    public void testAttachesAgentToJavaParameters() throws Exception {
        if (distDir().isBlank()) {
            System.out.println("Skipped: -PvlxTestDistDir was not provided");
            return;
        }
        VlxSettings settings = VlxSettings.of(getProject());
        settings.settings().distDir = distDir();
        settings.settings().telemetry = true;
        settings.settings().headless = true;

        VlxRunExtension extension = new VlxRunExtension();
        ApplicationConfiguration configuration =
                new ApplicationConfiguration("HotSpotTarget", getProject());
        JavaParameters params = new JavaParameters();

        // Without arming "Profile Once with vlx", normal runs must not receive any agent arguments.
        assertFalse("Extension must stay disabled when not armed", extension.isEnabledFor(configuration, null));
        extension.updateJavaParameters(configuration, params, null);
        assertTrue("Unarmed run must not modify VM parameters: " + params.getVMParametersList().getList(),
                params.getVMParametersList().getList().isEmpty());

        settings.armOnce();
        assertTrue("Extension must be enabled after armOnce()", extension.isEnabledFor(configuration, null));
        extension.updateJavaParameters(configuration, params, null);

        List<String> vmArgs = params.getVMParametersList().getList();
        String agentPath = vmArgs.stream().filter(a -> a.startsWith("-agentpath:")).findFirst()
                .orElse(null);
        assertNotNull("Missing -agentpath argument: " + vmArgs, agentPath);
        assertTrue("-agentpath missing native library name: " + agentPath, agentPath.contains("libvlxagent"));
        assertTrue("-agentpath missing output option: " + agentPath, agentPath.contains("output="));
        assertTrue("-agentpath missing interval option: " + agentPath, agentPath.contains("interval=10ms"));
        assertTrue("-agentpath missing telemetry option: " + agentPath, agentPath.contains("telemetry=true"));
        assertTrue("Missing headless system property: " + vmArgs, vmArgs.contains("-Djava.awt.headless=true"));

        // Snapshot path must live under .vlx/ in the project directory, named after the run configuration.
        Path expected = VlxPaths.snapshotFor(getProject(), "HotSpotTarget");
        assertTrue("-agentpath output path does not match VlxPaths.snapshotFor: " + agentPath,
                agentPath.contains("output=" + expected.toAbsolutePath()));
        System.out.println("Agent VM argument: " + agentPath);
        System.out.println("Additional VM arguments: " + vmArgs.stream()
                .filter(a -> !a.startsWith("-agentpath:")).toList());
    }

    /** Verifies Hot Spots are computed via the CLI rather than parsed directly in the plugin. */
    public void testReadsHotspotsThroughCli() throws Exception {
        Path snap = snapshot();
        if (snap == null || !Files.isRegularFile(snap)) {
            System.out.println("Skipped: -PvlxTestSnapshot was not provided or does not exist");
            return;
        }
        VlxSettings.of(getProject()).settings().distDir = distDir();
        List<HotSpotRow> rows = VlxCliRunner.hotspots(getProject(), snap, 20);
        assertFalse("Expected at least one Hot Spot row", rows.isEmpty());
        System.out.println("Loaded " + rows.size() + " Hot Spot rows; top method: " + rows.get(0).method()
                + " (self time " + rows.get(0).selfTimeText()
                + ", " + rows.get(0).selfPercent() + "%)");
        assertEquals("Top Hot Spot should be the intentionally slow method in the fixture",
                "com.example.DemoApp.slowHash()", rows.get(0).method());
    }

    /** Double-clicking a Hot Spot row navigates to the method's declaration line. */
    public void testJumpsToMethodDeclaration() {
        PsiFile file = myFixture.addFileToProject("com/example/DemoApp.java", DEMO_SOURCE);
        assertNotNull(file);

        HotSpotRow row = new HotSpotRow(
                1, "com.example.DemoApp.slowHash()", 1_000_000, 1_000_000, 10, 90.0);
        String problem = VlxSourceNavigator.jump(getProject(), row);
        assertNull("Source navigation failed: " + problem, problem);

        Editor editor = FileEditorManager.getInstance(getProject()).getSelectedTextEditor();
        assertNotNull("Expected an open editor after source navigation", editor);
        int line = editor.getCaretModel().getLogicalPosition().line;
        String text = editor.getDocument().getText().lines().skip(line).findFirst().orElse("");
        System.out.println("Navigated to line " + (line + 1) + ": " + text.trim());
        // Must land specifically on the declaration line, not a call site.
        assertTrue("Caret should land on the slowHash declaration line, got: " + text.trim(),
                text.contains("static long slowHash(int seed)"));
    }

    /** Splits method labels into class and method names, including inner classes containing '$'. */
    public void testSplitsMethodLabel() {
        HotSpotRow plain = new HotSpotRow(1, "com.example.Foo.bar()", 0, 0, 0, 0);
        assertEquals("com.example.Foo", plain.className());
        assertEquals("bar", plain.methodName());

        HotSpotRow inner = new HotSpotRow(1, "com.example.Foo$Inner.bar()", 0, 0, 0, 0);
        assertEquals("com.example.Foo$Inner", inner.className());
        assertEquals("bar", inner.methodName());

        HotSpotRow ctor = new HotSpotRow(1, "com.example.Foo.<init>()", 0, 0, 0, 0);
        assertEquals("<init>", ctor.methodName());
    }

    /** Verifies the CLI subcommand inventory is populated and includes export. */
    public void testUsedCommandsAreNotEmpty() {
        assertFalse(VlxCommands.USED.isEmpty());
        assertTrue(VlxCommands.USED.contains("export"));
    }
}
