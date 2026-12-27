package io.vlinx.profiler.cli;

import io.vlinx.profiler.protocol.TokenFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AttachOptionsTest {
    @TempDir Path temporary;

    @Test void preservesRepeatedOptionsInInputOrder() {
        assertEquals(List.of("mode=instrument", "instrfilter=profiled:App", "cpu=false"),
                AttachCommand.extraOptions(new String[]{"--option", "mode=instrument", "1234",
                        "--option", "instrfilter=profiled:App", "--option", "cpu=false"}));
    }

    @Test void preservesExtraOptionsAndTokenFileWhileRedactingLogs() {
        String options = AttachCommand.buildOptions(new String[]{"--option", "mode=instrument"},
                "/tmp/result.vlxsnap", "30s", "jvmti", "10ms", "127.0.0.1:21129", "@/tmp/private-token");
        assertTrue(options.endsWith(",mode=instrument"));
        assertTrue(options.contains("token=@/tmp/private-token"));
        assertFalse(options.contains("duration="));
        assertFalse(TokenFiles.redact(options).contains("/tmp/private-token"));
    }

    @Test void buildsDefaultOfflineCaptureOptionsWhenNoExtraOptionsGiven() {
        assertEquals("output=/tmp/result.vlxsnap,duration=30s,sampler=jvmti,interval=10ms",
                AttachCommand.buildOptions(new String[0], "/tmp/result.vlxsnap", "30s", "jvmti", "10ms", null, null));
    }

    @Test void doesNotTreatOptionValuesAsPositionalPid() {
        assertEquals("1234", VlxCli.positional(new String[]{"--option", "mode=instrument",
                "--java-agent", "/tmp/agent.jar", "--java-option", "trace=true", "1234"}, "--option", "--java-agent", "--java-option"));
    }

    @Test void rejectsMissingOptionValueImmediately() {
        assertThrows(IllegalArgumentException.class, () -> AttachCommand.extraOptions(new String[]{"--option"}));
        assertThrows(IllegalArgumentException.class, () -> AttachCommand.extraOptions(new String[]{"--option", "--heap"}));
    }

    @Test void rejectsInvalidKeyValueCommasAndNewlinesWithoutEchoingSecrets() {
        for (String value : List.of("mode", "=instrument", "token =private", "mode=instrument,cpu=false",
                "mode=instrument\ncpu=false", "mode=instrument\rcpu=false", "log=warn\0")) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> AttachCommand.extraOptions(new String[]{"--option", value}));
            assertFalse(error.getMessage().contains(value));
        }
    }

    @Test void rejectsConnectionAndTokenKeysInExtraOptions() {
        for (String key : List.of("token", "server", "host", "port")) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> AttachCommand.extraOptions(new String[]{"--option", key + "=private-value"}));
            assertFalse(error.getMessage().contains("private-value"));
        }
    }

    @Test void preservesEmptyValueAndDottedOptionKeys() {
        assertEquals(List.of("classloadingprefix=", "heap.primitives=true"),
                AttachCommand.extraOptions(new String[]{"--option", "classloadingprefix=",
                        "--option", "heap.primitives=true"}));
    }

    @Test void returnsNullJavaAgentWhenNotSpecified() {
        assertNull(AttachCommand.javaAgent(new String[]{"1234"}));
    }

    @Test void requiresJavaAgentPathToBeExistingRegularFile() throws Exception {
        Path jar = Files.write(temporary.resolve("agent.jar"), new byte[]{1});
        assertEquals(jar.toAbsolutePath(), AttachCommand.javaAgent(new String[]{"--java-agent", jar.toString()}));
        assertThrows(IllegalArgumentException.class,
                () -> AttachCommand.javaAgent(new String[]{"--java-agent", temporary.toString()}));
        assertThrows(IllegalArgumentException.class,
                () -> AttachCommand.javaAgent(new String[]{"--java-agent", temporary.resolve("missing.jar").toString()}));
    }

    @Test void rejectsMissingOrDuplicateJavaAgentOption() throws Exception {
        Path jar = Files.write(temporary.resolve("agent.jar"), new byte[]{1});
        assertThrows(IllegalArgumentException.class, () -> AttachCommand.javaAgent(new String[]{"--java-agent"}));
        assertThrows(IllegalArgumentException.class,
                () -> AttachCommand.javaAgent(new String[]{"--java-agent", "--heap"}));
        assertThrows(IllegalArgumentException.class, () -> AttachCommand.javaAgent(new String[]{
                "--java-agent", jar.toString(), "--java-agent", jar.toString()}));
    }

    @Test void preservesJavaOptionsInOrderWithoutLeakingIntoNativeOptions() {
        String[] args = {"--java-option", "trace=true", "--option", "cpu=false",
                "--java-option", "traceinject=off", "--java-option", "probes=grpc:grpcclient",
                "--java-option", "trace=false"};
        assertEquals("trace=true,traceinject=off,probes=grpc:grpcclient,trace=false",
                AttachCommand.javaOptions(args, true));
        assertEquals("output=/tmp/result.vlxsnap,duration=30s,sampler=jvmti,interval=10ms,cpu=false",
                AttachCommand.buildOptions(args, "/tmp/result.vlxsnap", "30s", "jvmti", "10ms", null, null));
    }

    @Test void returnsNullJavaOptionsWhenOmitted() {
        assertNull(AttachCommand.javaOptions(new String[]{"--option", "cpu=false"}, true));
        assertNull(AttachCommand.javaOptions(new String[]{"1234"}, false));
    }

    @Test void requiresJavaAgentForJavaOptionsBeforeOpeningConnection() throws Exception {
        String[] args = {"--host", "unreachable.invalid", "--pid", "1234", "--java-option", "trace=true"};
        assertThrows(IllegalArgumentException.class, () -> AttachCommand.javaOptions(args, false));
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> AttachCommand.run(args));
        assertTrue(error.getMessage().contains("--java-agent"));
    }

    @Test void rejectsMissingOrInvalidJavaOptionsWithoutEchoingInput() {
        assertThrows(IllegalArgumentException.class, () -> AttachCommand.javaOptions(new String[]{"--java-option"}, true));
        assertThrows(IllegalArgumentException.class, () -> AttachCommand.javaOptions(new String[]{"--java-option", "--heap"}, true));
        for (String value : List.of("trace", "=true", "trace =true", "trace=true,probes=grpc",
                "trace=true\n", "trace=true\r", "trace=true\0")) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> AttachCommand.javaOptions(new String[]{"--java-option", value}, true));
            assertFalse(error.getMessage().contains(value));
        }
    }

    @Test void rejectsConnectionAndTokenKeysInJavaOptions() {
        for (String key : List.of("token", "server", "host", "port")) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> AttachCommand.javaOptions(new String[]{"--java-option", key + "=private-value"}, true));
            assertFalse(error.getMessage().contains("private-value"));
        }
    }

    @Test void preservesEmptyValueEmbeddedEqualsAndDottedJavaOptionKeys() {
        assertEquals("classloadingprefix=,heap.primitives=true,label=a=b",
                AttachCommand.javaOptions(new String[]{"--java-option", "classloadingprefix=",
                        "--java-option", "heap.primitives=true", "--java-option", "label=a=b"}, true));
    }
}
