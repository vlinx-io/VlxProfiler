package io.vlinx.profiler.agent.probe;

import java.util.List;

/**
 * Processes probe: records every {@code ProcessBuilder.start()} call, grouped by executable
 * basename.
 *
 * <p>The payload is just the executable file name, such as {@code ffmpeg}.
 *
 * <h2>Why only the basename is recorded instead of the full command line</h2>
 *
 * <p>Command-line arguments frequently contain passwords, API tokens, or database connection URIs.
 * Recording raw arguments would leak sensitive credentials into snapshots shared in tickets or
 * archives. Just like the MongoDB probe omitting query filter values, we <b>record shape rather
 * than sensitive values</b>.
 *
 * <p>This also keeps grouping useful: running the same executable ten thousand times with varying
 * arguments produces a single aggregated row rather than ten thousand distinct entries. Directory
 * prefixes are stripped as well so {@code /usr/local/bin/ffmpeg} and
 * {@code /opt/homebrew/bin/ffmpeg} map to the same executable name across environments.
 *
 * <h2>Interception layer</h2>
 *
 * <p>{@code ProcessBuilder.start()} performs the actual OS {@code fork}/{@code exec} system call
 * whose latency matters, whereas {@code ProcessBuilder.command(...)} merely mutates an in-memory
 * {@link List}. Note that the event duration measures <b>spawning the child process</b>, not how
 * long the child process runs (which is observed only if the caller invokes
 * {@code Process.waitFor()}, and background daemon children may never exit).
 */
final class ProcessesProbe implements Probe, ProbeRegistry.PrefixHinted,
        ProbeRegistry.BootstrapZoned {

    static final int EVENT_START = 0;

    /** Matches {@code ProbeTransformer.RECEIVER_ARG}: extract the payload from {@code this}. */
    private static final int RECEIVER_ARG = -2;

    private static final String PROCESS_BUILDER = "java/lang/ProcessBuilder";

    @Override
    public String name() {
        return "processes";
    }

    @Override
    public String displayName() {
        return "Processes";
    }

    /** The payload is already an executable basename and requires no literal normalization. */
    @Override
    public int payloadKind() {
        return ProbePayloadCache.KIND_RAW;
    }

    @Override
    public String[] classPrefixes() {
        return new String[]{PROCESS_BUILDER};
    }

    @Override
    public boolean matchesClass(String internalClassName) {
        return PROCESS_BUILDER.equals(internalClassName);
    }

    @Override
    public InterceptPlan planFor(String internalClassName, String methodName, String descriptor,
                                 int access) {
        if (!PROCESS_BUILDER.equals(internalClassName)) {
            return null;
        }
        if (!"start".equals(methodName) || !"()Ljava/lang/Process;".equals(descriptor)) {
            return null;
        }
        return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_START, -1, RECEIVER_ARG);
    }

    /**
     * Extracts the executable basename from a {@link ProcessBuilder}.
     *
     * <p>Calls only {@code command()}, a side-effect-free getter returning the internal command
     * list, and inspects only element {@code 0} while ignoring all arguments.
     */
    @Override
    public String resolvePayload(Object source) {
        if (!(source instanceof ProcessBuilder)) {
            return null;
        }
        List<String> command = ((ProcessBuilder) source).command();
        if (command == null || command.isEmpty()) {
            return null;
        }
        return baseName(command.get(0));
    }

    /** Extracts the last path segment, recognizing both {@code /} and {@code \} separators. */
    static String baseName(String executable) {
        if (executable == null || executable.isEmpty()) {
            return null;
        }
        int cut = -1;
        for (int i = executable.length() - 1; i >= 0; i--) {
            char c = executable.charAt(i);
            if (c == '/' || c == '\\') {
                cut = i;
                break;
            }
        }
        String name = cut < 0 ? executable : executable.substring(cut + 1);
        return name.isEmpty() ? executable : name;
    }
}
