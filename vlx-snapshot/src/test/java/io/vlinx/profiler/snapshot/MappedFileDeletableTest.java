package io.vlinx.profiler.snapshot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that memory-mapped files can be deleted and overwritten immediately after closing.
 *
 * <p>POSIX allows unlinking an active mapping, so forgetting explicit unmapping passes on macOS
 * and Linux while failing on Windows 10 x64 hosts where mapped files remain locked against
 * deletion and truncation until unmapped.
 */
class MappedFileDeletableTest {

    @TempDir
    Path dir;

    /** Creates a file with {@code n} little-endian 8-byte records containing {@code 0..n-1}. */
    private Path makeFile(String name, int n) throws IOException {
        Path file = dir.resolve(name);
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
            for (int i = 0; i < n; i++) {
                raf.writeLong(Long.reverseBytes(i)); // Little-endian, matching MappedRecordArray
            }
        }
        return file;
    }

    @Test
    void mappedFileCanBeDeletedAfterClose() throws Exception {
        Path file = makeFile("a.bin", 64);
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ);
             MappedRecordArray arr = new MappedRecordArray(ch, 0, 64, 8)) {
            assertTrue(arr.getLong(7, 0) == 7, "Unexpected value read from mapped record");
        }
        assertTrue(Files.deleteIfExists(file),
                "Mapped file could not be deleted after close; re-recording over the same path would fail on Windows");
        assertFalse(Files.exists(file));
    }

    @Test
    void mappedFileCanBeOverwrittenAfterClose() throws Exception {
        Path file = makeFile("b.bin", 32);
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ);
             MappedRecordArray arr = new MappedRecordArray(ch, 0, 32, 8)) {
            arr.getLong(0, 0);
        }
        // Re-recording a snapshot truncates and overwrites the existing file path.
        Files.write(file, new byte[]{1, 2, 3});
        assertTrue(Files.size(file) == 3, "Expected overwritten file size to be 3 bytes");
    }

    @Test
    void explicitUnmapIsAvailableOnCurrentJvm() {
        assertTrue(Unmapper.available(),
                "sun.misc.Unsafe.invokeCleaner is unavailable; explicit unmapping is required on Windows");
    }
}
