package io.vlx.bench;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * I/O-bound workload: positional reads and writes against a pre-allocated file, keeping the
 * thread inside system calls for most of its runtime.
 *
 * <p>What this workload actually measures: the file is only 64 MB, so after a few iterations it
 * resides almost entirely in the OS page cache. It therefore stresses syscall round-trips and
 * kernel-to-user memory copies rather than physical disk throughput. This is intentional: hitting
 * actual storage would let SSD write amplification and internal scheduling swamp the agent's
 * small overhead, making the numbers meaningless.
 *
 * <p>For the agent, the key property of this workload is that threads spend substantial time
 * blocked or in kernel space: a signal sampler either cannot interrupt the thread while in the
 * kernel or interrupts it when no walkable Java frame sits on top, exercising a completely
 * different unwinding path from a pure CPU loop.
 */
public final class IoWorkload implements Workload {

    private static final int BLOCK = 4096;

    private Path file;
    private FileChannel channel;
    private ByteBuffer writeBuf;
    private ByteBuffer readBuf;
    private long fileBlocks;
    private long cursor = 1;
    private final Histogram latency = new Histogram();

    @Override
    public String name() {
        return "io";
    }

    @Override
    public void setup(Options options) throws IOException {
        long fileBytes = options.num("io-file-bytes", 64L * 1024 * 1024);
        fileBlocks = fileBytes / BLOCK;
        Path dir = Path.of(options.str("scratch-dir", System.getProperty("java.io.tmpdir")));
        Files.createDirectories(dir);
        file = Files.createTempFile(dir, "vlxbench-io-", ".bin");
        channel = FileChannel.open(file,
                StandardOpenOption.READ, StandardOpenOption.WRITE);

        writeBuf = ByteBuffer.allocateDirect(BLOCK);
        readBuf = ByteBuffer.allocateDirect(BLOCK);
        for (int i = 0; i < BLOCK; i++) writeBuf.put(i, (byte) i);

        // Pre-fill the entire file so measurement runs do not pay file-extension costs unrelated to I/O.
        for (long b = 0; b < fileBlocks; b++) {
            writeBuf.clear();
            channel.write(writeBuf, b * BLOCK);
        }
        channel.force(true);
    }

    @Override
    public long run(long ops) throws IOException {
        long sum = 0;
        long c = cursor;
        for (long i = 0; i < ops; i++) {
            // Large-stride LCG walk produces a pseudo-random yet reproducible block access order.
            c = c * 6364136223846793005L + 1442695040888963407L;
            long block = Math.floorMod(c >>> 20, fileBlocks);

            long t0 = System.nanoTime();
            writeBuf.clear();
            writeBuf.put(0, (byte) i);
            channel.write(writeBuf, block * BLOCK);
            readBuf.clear();
            channel.read(readBuf, block * BLOCK);
            long t1 = System.nanoTime();

            latency.record(t1 - t0);
            sum += readBuf.get(0);
        }
        cursor = c;
        return sum;
    }

    @Override
    public void teardown() throws IOException {
        if (channel != null) channel.close();
        if (file != null) Files.deleteIfExists(file);
    }

    @Override
    public Histogram opLatency() {
        return latency;
    }

    @Override
    public long bytesPerOp() {
        return BLOCK * 2L;
    }

    @Override
    public String description() {
        return "Single-threaded 4 KB positional write + positional read on a 64 MB file; one op = one write + one read";
    }
}
