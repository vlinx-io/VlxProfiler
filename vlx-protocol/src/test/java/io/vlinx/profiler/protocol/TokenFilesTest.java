package io.vlinx.profiler.protocol;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import static org.junit.jupiter.api.Assertions.*;

class TokenFilesTest {
    @TempDir Path dir;
    @Test void tokenFileIsOwnerOnlyAndLogsRedactTokens() throws Exception {
        Path token = TokenFiles.create(dir, "test-secret-value");
        assertEquals("test-secret-value", TokenFiles.read(token));
        if (Files.getFileStore(dir).supportsFileAttributeView("posix"))
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(token)));
        assertEquals("cpu=true,token=<redacted>,output=x", TokenFiles.redact(
                "cpu=true,token=test-secret-value,output=x"));
        assertEquals("token=<redacted>", TokenFiles.redact("token=@/private/file"));
        Files.writeString(token, "bad,token");
        assertThrows(java.io.IOException.class, () -> TokenFiles.read(token));
    }
}
