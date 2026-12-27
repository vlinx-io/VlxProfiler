package io.vlinx.profiler.cli.remote;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Binary exec stream transfer with an overall deadline and bounded stderr diagnostic capture. */
final class BinaryTransfer {
    private BinaryTransfer() { }

    static void transfer(Process process, Path source, Path destination, long timeoutSeconds)
            throws IOException, InterruptedException {
        CompletableFuture<Void> input = task(() -> {
            try (OutputStream stream = process.getOutputStream()) {
                if (source != null) try (InputStream file = Files.newInputStream(source)) {
                    file.transferTo(stream);
                }
            }
        });
        CompletableFuture<Void> output = task(() -> {
            try (InputStream stream = process.getInputStream();
                 OutputStream file = destination == null ? OutputStream.nullOutputStream()
                         : Files.newOutputStream(destination)) {
                stream.transferTo(file);
            }
        });
        ByteArrayOutputStream diagnostic = new ByteArrayOutputStream();
        CompletableFuture<Void> error = task(() -> {
            try (InputStream stream = process.getErrorStream()) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = stream.read(buffer)) != -1) {
                    int retained = Math.min(count, 16384 - diagnostic.size());
                    if (retained > 0) diagnostic.write(buffer, 0, retained);
                }
            }
        });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS))
                throw new IOException("Container file transfer timed out (" + timeoutSeconds + " s)");
            await(error, deadline);
            if (process.exitValue() != 0)
                throw new IOException("Container file transfer failed with exit code "
                        + process.exitValue() + ": "
                        + diagnostic.toString(StandardCharsets.UTF_8).trim());
            await(input, deadline);
            await(output, deadline);
        } finally {
            // Destroy the process first to unblock any transfer thread stuck writing to stdin.
            if (process.isAlive()) process.destroyForcibly();
            process.waitFor(2, TimeUnit.SECONDS);
        }
    }

    private static void await(CompletableFuture<Void> task, long deadline)
            throws IOException, InterruptedException {
        try { task.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS); }
        catch (ExecutionException e) { throw new IOException("Container file stream transfer failed", e.getCause()); }
        catch (TimeoutException e) { throw new IOException("Container file stream did not complete before deadline", e); }
    }

    private interface Action { void run() throws IOException; }

    private static CompletableFuture<Void> task(Action action) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        Thread reader = new Thread(() -> {
            try { action.run(); result.complete(null); }
            catch (IOException | RuntimeException e) { result.completeExceptionally(e); }
        }, "vlx-binary-transfer");
        reader.setDaemon(true);
        reader.start();
        return result;
    }
}
