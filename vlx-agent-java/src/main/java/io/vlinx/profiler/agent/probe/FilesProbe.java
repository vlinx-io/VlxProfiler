package io.vlinx.profiler.agent.probe;

/**
 * File I/O probe: records disk read and write operations grouped by normalized file path.
 *
 * <p>Payloads have the form {@code read /var/log/app/{}/access.log}. File paths are normalized via
 * {@link PathNormalizer} so randomized temporary file names do not cause template cardinality explosion.
 *
 * <h2>Why instrumenting {@code FileInputStream} alone is insufficient</h2>
 *
 * <p>JDK module class loading reads from the memory-mapped {@code jimage} container rather than
 * {@code FileInputStream}, and modern Java applications perform most file I/O through NIO
 * {@code FileChannel} ({@code Files.readAllBytes}, {@code Files.newByteChannel},
 * {@code FileInputStream.getChannel()}). Both {@code java.io.File*Stream} and
 * {@code sun.nio.ch.FileChannelImpl} must therefore be instrumented together.
 *
 * <h2>Capturing file paths</h2>
 *
 * <p>{@code read(byte[], int, int)} only has {@code this}, and JPMS encapsulation prevents
 * reflecting on private path fields inside {@code java.base}. Instead, the path is attached when
 * the stream or channel is opened:
 *
 * <ul>
 *   <li>{@code FileInputStream.open(String name)} and
 *       {@code FileOutputStream.open(String name, boolean append)} receive the path in parameter 0
 *       and attach it to {@code this}.</li>
 *   <li>{@code FileChannelImpl.open(FileDescriptor, String path, ...)} is a static factory receiving
 *       the path in parameter 1 and returning the channel, so the path is attached to the return value.</li>
 * </ul>
 *
 * <p>Attaching the path does not emit a probe event; otherwise opening a file would inflate read/write counts.
 *
 * <h2>Disabled by default</h2>
 *
 * <p>Instrumenting {@code java.base} classes requires installing {@link BootstrapLayer}, which adds
 * startup overhead and cannot be undone without restarting the JVM. Enable explicitly via
 * {@code probes=...:files}.
 */
final class FilesProbe implements Probe, ProbeRegistry.PrefixHinted,
        ProbeRegistry.BootstrapZoned {

    static final int EVENT_READ = 0;
    static final int EVENT_WRITE = 1;

    private static final String FILE_INPUT_STREAM = "java/io/FileInputStream";
    private static final String FILE_OUTPUT_STREAM = "java/io/FileOutputStream";
    private static final String FILE_CHANNEL = "sun/nio/ch/FileChannelImpl";

    @Override
    public String name() {
        return "files";
    }

    @Override
    public String displayName() {
        return "File I/O";
    }

    @Override
    public int payloadKind() {
        return ProbePayloadCache.KIND_PATH;
    }

    @Override
    public String[] classPrefixes() {
        return new String[]{FILE_INPUT_STREAM, FILE_OUTPUT_STREAM, FILE_CHANNEL};
    }

    @Override
    public boolean matchesClass(String internalClassName) {
        return FILE_INPUT_STREAM.equals(internalClassName)
                || FILE_OUTPUT_STREAM.equals(internalClassName)
                || FILE_CHANNEL.equals(internalClassName);
    }

    @Override
    public InterceptPlan planFor(String internalClassName, String methodName, String descriptor,
                                 int access) {
        if (FILE_INPUT_STREAM.equals(internalClassName)) {
            if ("open".equals(methodName) && "(Ljava/lang/String;)V".equals(descriptor)) {
                // Attach path to receiver without emitting an event
                return attachToReceiver();
            }
            // Instrument only the overloads that issue actual syscalls; read(byte[]) delegates
            // to read(b, 0, len) and would otherwise incur redundant reentry checks.
            if ("read".equals(methodName)
                    && ("([BII)I".equals(descriptor) || "()I".equals(descriptor))) {
                return lookupPayload(EVENT_READ);
            }
            return null;
        }
        if (FILE_OUTPUT_STREAM.equals(internalClassName)) {
            if ("open".equals(methodName) && "(Ljava/lang/String;Z)V".equals(descriptor)) {
                return attachToReceiver();
            }
            if ("write".equals(methodName)
                    && ("([BII)V".equals(descriptor) || "(I)V".equals(descriptor))) {
                return lookupPayload(EVENT_WRITE);
            }
            return null;
        }
        if (FILE_CHANNEL.equals(internalClassName)) {
            // Static factory where parameter 1 is the path and the return value is the FileChannel.
            // Match prefix/suffix rather than the full descriptor because trailing boolean flags
            // vary across JDK releases.
            if ("open".equals(methodName)
                    && descriptor.startsWith("(Ljava/io/FileDescriptor;Ljava/lang/String;")
                    && descriptor.endsWith(")Ljava/nio/channels/FileChannel;")) {
                return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_READ, 1, -1,
                        InterceptPlan.ATTACH_STORE);
            }
            if ("read".equals(methodName) && "(Ljava/nio/ByteBuffer;)I".equals(descriptor)) {
                return lookupPayload(EVENT_READ);
            }
            if ("write".equals(methodName) && "(Ljava/nio/ByteBuffer;)I".equals(descriptor)) {
                return lookupPayload(EVENT_WRITE);
            }
            return null;
        }
        return null;
    }

    private static InterceptPlan attachToReceiver() {
        return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_READ, 0, -1,
                InterceptPlan.ATTACH_STORE_RECEIVER);
    }

    private static InterceptPlan lookupPayload(int eventType) {
        return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, eventType, -1, -1,
                InterceptPlan.ATTACH_LOOKUP);
    }
}
