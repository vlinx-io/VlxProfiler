package io.vlinx.profiler.cli;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@code vlx control} covering result formatting and injected class packaging
 * without requiring a live target JVM (live end-to-end control is covered by
 * {@code tools/checkpoint.sh}).
 */
class ControlCommandTest {

    /** Classes injected into the target JVM; control commands fail if either resource is missing. */
    private static final String[] INJECTED = {
            "io/vlinx/profiler/cli/control/ControlAgent.class",
            "io/vlinx/profiler/agent/trigger/MethodTriggerNative.class",
    };

    @Test
    void listsEachTriggerWithIndexShortNameAndTargetMethod() {
        Result result = report("status ok\ncount 2\n"
                + "trigger 0 vlx.control.save\ntrigger 1 com.example.Ops.stop\n", true);
        assertEquals(0, result.code);
        assertTrue(result.out.contains("0     save              vlx.control.save"),
                "Actual output:\n" + result.out);
        assertTrue(result.out.contains("1     stop              com.example.Ops.stop"));
        assertTrue(result.out.contains("vprof control 4321 save"), "Expected next-step example command");
    }

    @Test
    void reportsFiredTriggerMethodOnSuccess() {
        Result result = report("status ok\nfired 1 com.example.Ops.stop\n", false);
        assertEquals(0, result.code);
        assertTrue(result.out.contains("com.example.Ops.stop"));
        assertTrue(result.err.isEmpty());
    }

    @Test
    void returnsExitCodeOneWhenTargetReportsFailure() {
        Result result = report("status fail\nmessage No vlx agent is loaded in this process\n", true);
        assertEquals(1, result.code);
        assertTrue(result.out.isEmpty(), "Should not write to stdout on failure");
        assertTrue(result.err.contains("No vlx agent is loaded in this process"));
    }

    @Test
    void listsAvailableTriggersWhenCommandNameDoesNotMatch() {
        Result result = report("status fail\nmessage No trigger named restart\n"
                + "count 1\ntrigger 0 vlx.control.save\n", false);
        assertEquals(1, result.code);
        assertTrue(result.err.contains("No trigger named restart"));
        assertTrue(result.err.contains("vlx.control.save"), "Expected available triggers to be listed on error");
    }

    @Test
    void treatsEmptyOrTruncatedResultFileAsFailure() {
        // An incomplete result file written by the target process must fail rather than report false success.
        Result result = report("", false);
        assertEquals(1, result.code);
    }

    @Test
    void packagesBothInjectedClassesOnClasspath() throws IOException {
        for (String entry : INJECTED) {
            assertNotNull(read(entry), entry + " is missing from classpath; control injection would fail");
        }
    }

    @Test
    void compilesInjectedClassesForJava11() throws IOException {
        // Target JVMs may run on JDK 11; compiling these classes as Java 21 would fail with
        // UnsupportedClassVersionError on load. Guards the dedicated compiler execution in vlx-cli/pom.xml.
        for (String entry : INJECTED) {
            byte[] bytes = read(entry);
            int major = ((bytes[6] & 0xFF) << 8) | (bytes[7] & 0xFF);
            assertEquals(55, major, entry + " classfile major version should be 55 (Java 11), got " + major);
        }
    }

    private static byte[] read(String resource) throws IOException {
        try (InputStream in = ControlCommandTest.class.getClassLoader()
                .getResourceAsStream(resource)) {
            return in == null ? null : in.readAllBytes();
        }
    }

    private record Result(int code, String out, String err) {
    }

    private static Result report(String text, boolean listing) {
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        int code;
        try (PrintStream out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);
             PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8)) {
            code = ControlCommand.report(text, "4321", listing, out, err);
        }
        return new Result(code, outBytes.toString(StandardCharsets.UTF_8),
                errBytes.toString(StandardCharsets.UTF_8));
    }
}
