package io.vlinx.profiler.gate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for agent JVM argument construction.
 *
 * <p>Even a single typo in the option string prevents the agent from attaching or causes an empty
 * capture, often surfacing only as an inconspicuous line in build logs.
 */
class CaptureSpecTest {

    @TempDir
    Path tempDir;

    /** Creates the dummy agent library file once so multiple specs can be built in a single test. */
    private CaptureSpec base() throws IOException {
        Path lib = tempDir.resolve("libvlxagent.dylib");
        if (!Files.exists(lib)) {
            Files.createFile(lib);
        }
        return new CaptureSpec()
                .agentLibrary(lib)
                .output(tempDir.resolve("tests.vlxsnap"))
                .sampler("signal");
    }

    @Test
    void sampleModeProducesSingleAgentpathArgument() throws IOException {
        CaptureSpec spec = base();
        String options = spec.agentOptionString();
        assertTrue(options.contains("output=" + tempDir.resolve("tests.vlxsnap")), options);
        assertTrue(options.contains("cpu=true"), options);
        assertTrue(options.contains("sampler=signal"), options);
        assertTrue(options.contains("interval=10ms"), options);
        assertTrue(options.contains("log=warn"),
                "Native log verbosity must also be lowered so capture config does not pollute test output");
        assertFalse(options.contains("mode="), "Sampling is the default and should not emit mode=");
        assertFalse(options.contains("duration="),
                "Omitting duration keeps capture running until the target JVM exits");

        assertFalse(spec.needsJavaAgent(), "Pure sampling does not require the Java agent JAR");
        assertEquals(1, spec.jvmArguments().size());
        assertTrue(spec.jvmArguments().get(0).startsWith("-agentpath:"));
    }

    @Test
    void writesOnlyEnabledCollectors() throws IOException {
        String options = base().alloc(true).locks(true).telemetry(true).heap(true)
                .interval("5ms").agentOptionString();
        assertTrue(options.contains("alloc=true"), options);
        assertTrue(options.contains("locks=true"), options);
        assertTrue(options.contains("telemetry=true"), options);
        assertTrue(options.contains("heap=true"), options);
        assertTrue(options.contains("interval=5ms"), options);

        String off = base().agentOptionString();
        assertFalse(off.contains("alloc"), off);
        assertFalse(off.contains("heap"), off);
    }

    @Test
    void instrumentModeProducesBothArgumentsWithFilter() throws IOException {
        Path jar = tempDir.resolve("vlx-agent.jar");
        if (!Files.exists(jar)) {
            Files.createFile(jar);
        }
        CaptureSpec spec = base()
                .mode(CaptureSpec.MODE_INSTRUMENT)
                .instrumentFilter("profiled:com.example")
                .javaAgentJar(jar);

        String options = spec.agentOptionString();
        assertTrue(options.contains("mode=instrument"), options);
        assertTrue(options.contains("instrfilter=profiled:com.example"), options);

        assertTrue(spec.needsJavaAgent());
        List<String> args = spec.jvmArguments();
        assertEquals(2, args.size());
        assertTrue(args.get(0).startsWith("-agentpath:"), "Native agent must precede Java agent");
        assertTrue(args.get(1).startsWith("-javaagent:" + jar), args.get(1));
        assertTrue(args.get(1).contains("probes=none"),
                "Probes must be explicitly disabled when unset so all 13 built-in probes do not turn on");
    }

    @Test
    void instrumentModeWithoutFilterFailsImmediately() throws IOException {
        CaptureSpec spec = base().mode(CaptureSpec.MODE_INSTRUMENT);
        IllegalStateException e =
                assertThrows(IllegalStateException.class, spec::agentOptionString);
        assertTrue(e.getMessage().contains("instrumentFilter"), e.getMessage());
    }

    @Test
    void instrumentModeWithoutJarExplainsMissingAgentJar() throws IOException {
        CaptureSpec spec = base()
                .mode(CaptureSpec.MODE_INSTRUMENT)
                .instrumentFilter("profiled:com.example");
        IllegalStateException e = assertThrows(IllegalStateException.class, spec::jvmArguments);
        assertTrue(e.getMessage().contains("vlx-agent.jar"), e.getMessage());
    }

    @Test
    void explicitProbesArePassedToJavaAgent() throws IOException {
        Path jar = tempDir.resolve("vlx-agent.jar");
        if (!Files.exists(jar)) {
            Files.createFile(jar);
        }
        CaptureSpec spec = base().probes("jdbc:http").javaAgentJar(jar);
        assertTrue(spec.needsJavaAgent(), "Probes require the Java agent for bytecode transformation");
        String javaAgent = spec.jvmArguments().get(1);
        assertTrue(javaAgent.contains("probes=jdbc:http"), javaAgent);
        assertTrue(javaAgent.contains("log=warn"), javaAgent);
    }

    @Test
    void modeRejectsUnsupportedValues() throws IOException {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> base().mode("unsupported"));
        assertTrue(e.getMessage().contains("sample"), e.getMessage());
    }

    @Test
    void quotesPathsContainingSpaces() throws IOException {
        Path dir = Files.createDirectories(tempDir.resolve("dir with spaces"));
        Path lib = Files.createFile(dir.resolve("libvlxagent.dylib"));
        CaptureSpec spec = new CaptureSpec()
                .agentLibrary(lib)
                .output(dir.resolve("tests.vlxsnap"))
                .sampler("signal");
        String arg = spec.jvmArguments().get(0);
        assertTrue(arg.startsWith("\"") && arg.endsWith("\""),
                "Surefire splits argLine on spaces unless quoted: " + arg);
    }

    @Test
    void appendsExtraAgentOptionsVerbatim() throws IOException {
        String options = base().extraAgentOptions("probestack=0").agentOptionString();
        assertTrue(options.endsWith(",probestack=0"), options);
    }
}
