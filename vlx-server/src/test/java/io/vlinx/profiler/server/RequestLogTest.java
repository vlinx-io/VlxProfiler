package io.vlinx.profiler.server;

import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import static org.junit.jupiter.api.Assertions.*;

class RequestLogTest {
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory;

    public static class EnvironmentProbe {
        public static void main(String[] args) {
            try (Log.RequestContext ignored = Log.request("env-check")) {
                Log.debug("debug-hidden");
                Log.info("info-hidden");
                Log.warn("event={} status={}", "verify", "warning");
                Log.error("event={} status={}", "verify", "error");
            }
        }
    }

    @Test void environmentVariablesControlLevelAndFileWithIdenticalFormat() throws Exception {
        java.nio.file.Path file = directory.resolve("nested/server.log");
        ProcessBuilder builder = new ProcessBuilder(
                java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), EnvironmentProbe.class.getName());
        builder.environment().put("VLX_LOG_LEVEL", "WARN");
        builder.environment().put("VLX_DEBUG", "true");
        builder.environment().put("VLX_LOG_FILE", file.toString());
        Process process = builder.redirectErrorStream(true).start();
        assertTrue(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
        String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0, process.exitValue(), output);
        assertEquals(java.nio.file.Files.readString(file), output);
        assertFalse(output.contains("hidden"));
        assertEquals(2, output.lines().count());
        assertTrue(output.contains("[WARN ] [env-check] event=verify status=warning"));
        assertTrue(output.contains("[ERROR] [env-check] event=verify status=error"));
    }

    @Test void validRequestIdRestoresOnExitAndSanitizesNewlines() throws Exception {
        assertEquals("system", Log.requestId());
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream original = System.out;
        try (PrintStream capture = new PrintStream(bytes)) {
            System.setOut(capture);
            try (Log.RequestContext context = Log.request("request-123")) {
                Log.info("event={} path={}", "read", "/api/test\nforged");
                assertEquals("request-123", Log.requestId());
            }
            try (Log.RequestContext context = Log.request("bad\r\nrequest")) {
                assertTrue(Log.requestId().matches("[A-Za-z0-9._-]{1,64}"));
                assertFalse(Log.requestId().contains("bad"));
            }
        } finally { System.setOut(original); }
        assertEquals("system", Log.requestId());
        String line = bytes.toString();
        assertTrue(line.contains("[INFO ] [request-123] event=read path=/api/test forged"));
        assertEquals(1, line.lines().count());
    }
}
