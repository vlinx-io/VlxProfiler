package io.vlinx.profiler.snapshot;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;

/**
 * Eagerly unmaps a {@code MappedByteBuffer} without waiting for garbage collection.
 *
 * <p>On Windows, a memory-mapped file cannot be deleted or overwritten while any mapping remains
 * active. Re-recording to the same snapshot output path fails if the previous snapshot mapping is
 * still held until GC runs. POSIX systems allow unlinking an active mapping, hiding this issue on
 * macOS and Linux.
 *
 * <p>Observed on a Windows 10 x64 host during unit test runs: eight test cases failed with
 * {@code Failed to delete temp directory ... heap.vlxsnap}, all caused by lingering mappings.
 *
 * <p>JDK 21 has no standard public unmap API on {@code MappedByteBuffer} ({@code java.lang.foreign}
 * was still a preview API in JDK 21 requiring {@code --enable-preview}). We therefore look up
 * {@code sun.misc.Unsafe.invokeCleaner}, exported by module {@code jdk.unsupported} without extra
 * JVM flags.
 *
 * <p><b>Callers must guarantee no concurrent or subsequent reads against the unmapped buffer</b>,
 * because reading unmapped memory crashes the JVM process. {@link MappedRecordArray} satisfies this
 * precondition by keeping the {@code MappedByteBuffer} private and exposing only {@code getInt} and
 * {@code getLong}.
 */
final class Unmapper {

    /** Null when {@code invokeCleaner} is unavailable, falling back to releasing references for GC. */
    private static final Method INVOKE_CLEANER;
    private static final Object UNSAFE;

    static {
        Method m = null;
        Object u = null;
        try {
            Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
            Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
            theUnsafe.setAccessible(true);
            u = theUnsafe.get(null);
            m = unsafeClass.getMethod("invokeCleaner", ByteBuffer.class);
        } catch (Throwable ignored) {
            // Fall back to GC-driven unmapping rather than failing snapshot opening.
            m = null;
            u = null;
        }
        INVOKE_CLEANER = m;
        UNSAFE = u;
    }

    private Unmapper() {
    }

    /** Returns true if eager unmapping is supported on the current JVM. */
    static boolean available() {
        return INVOKE_CLEANER != null;
    }

    /**
     * Unmaps {@code buffer}. No-op if {@code buffer} is null, non-direct, or eager unmapping is unavailable.
     *
     * <p>Exceptions are swallowed so closing a snapshot never fails if unmapping cannot complete.
     */
    static void unmap(ByteBuffer buffer) {
        if (buffer == null || !buffer.isDirect() || INVOKE_CLEANER == null) {
            return;
        }
        try {
            INVOKE_CLEANER.invoke(UNSAFE, buffer);
        } catch (Throwable ignored) {
            // Swallow errors during close; see method Javadoc.
        }
    }
}
