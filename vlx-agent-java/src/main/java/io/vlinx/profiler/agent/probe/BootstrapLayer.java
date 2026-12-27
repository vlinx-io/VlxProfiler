package io.vlinx.profiler.agent.probe;

import io.vlinx.profiler.agent.AgentLog;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.instrument.Instrumentation;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.jar.JarFile;

/**
 * Installs the minimal probe runtime onto the bootstrap class loader search path so whitelisted
 * JDK classes (such as {@code java.io.FileInputStream}) can be safely instrumented.
 *
 * <h2>Why a Separate Bootstrap Jar Is Required</h2>
 *
 * <p>Classes loaded by the bootstrap class loader cannot see types on the agent's application
 * class loader. Directly injecting calls to {@code ProbeRuntime.onEnter} into {@code java.base}
 * classes would fail with {@link NoClassDefFoundError} (or abort the VM with exit code 134 if
 * thrown inside {@code FileOutputStream.write} on {@code stderr}). Appending
 * {@code vlx-agent-boot.jar} (which contains only {@code io.vlinx.profiler.boot.*} and zero
 * agent-classloader references) via {@link Instrumentation#appendToBootstrapClassLoaderSearch}
 * makes the bootstrap probe hooks resolvable from any JDK module.
 *
 * <h2>Required Installation Ordering</h2>
 *
 * <ol>
 *   <li>Call {@code appendToBootstrapClassLoaderSearch} before registering transformers.</li>
 *   <li>Eagerly initialize {@code BootProbeRuntime} on the bootstrap loader rather than letting
 *       {@code <clinit>} run mid-flight inside an instrumented JDK I/O method.</li>
 *   <li>Add JPMS module read edges from target JDK modules to the bootstrap unnamed module via
 *       {@code redefineModule}, while preloading all whitelisted classes so retransformation covers
 *       the full whitelist immediately.</li>
 *   <li>Wire {@link BootSinkBridge} as the event sink before registering transformers and
 *       retransforming already-loaded target classes.</li>
 * </ol>
 *
 * <h2>Lifecycle</h2>
 *
 * <p>{@code appendToBootstrapClassLoaderSearch} cannot be undone once appended; stopping recording
 * toggles {@code BootProbeRuntime.setRecording(false)}, reducing each hook to a fast volatile
 * boolean check that the JIT compiler folds away.
 */
public final class BootstrapLayer {

    /** Classpath resource path where {@code vlx-agent-boot.jar} is embedded inside the agent jar. */
    private static final String EMBEDDED_RESOURCE =
            "io/vlinx/profiler/agent/boot/vlx-agent-boot.jar";

    private static volatile boolean installed;
    private static volatile String failure;

    private BootstrapLayer() {
    }

    /** Returns {@code true} if the bootstrap layer is installed; when {@code false}, no JDK classes are instrumented. */
    public static boolean isInstalled() {
        return installed;
    }

    /** Returns the installation failure reason, or {@code null} if installed or not yet attempted. */
    public static String failure() {
        return failure;
    }

    /**
     * Installs {@code vlx-agent-boot.jar} onto the bootstrap class loader search path and wires
     * {@link BootSinkBridge}.
     *
     * @param instrumentation JVM instrumentation handle
     * @return {@code true} if installed successfully
     */
    public static synchronized boolean install(Instrumentation instrumentation) {
        if (installed) {
            return true;
        }
        try {
            Path jar = locateBootJar();
            if (jar == null) {
                return fail("Could not locate vlx-agent-boot.jar (expected embedded in the agent "
                        + "jar or placed alongside it)");
            }
            long t0 = System.nanoTime();
            instrumentation.appendToBootstrapClassLoaderSearch(new JarFile(jar.toFile()));
            long appendMicros = (System.nanoTime() - t0) / 1000;

            // Eagerly initialize BootProbeRuntime and verify it resolved on the bootstrap loader (null).
            Class<?> runtime = Class.forName("io.vlinx.profiler.boot.BootProbeRuntime",
                    true, null);
            ClassLoader loader = (ClassLoader) runtime.getMethod("loadedBy").invoke(null);
            if (loader != null) {
                return fail("BootProbeRuntime was loaded by " + loader
                        + " instead of the bootstrap class loader; aborting JDK instrumentation");
            }

            addReadEdges(instrumentation, runtime);

            // Register the agent-side sink implementation against the bootstrap-loaded interface.
            Class<?> sinkInterface = Class.forName("io.vlinx.profiler.boot.BootProbeSink",
                    false, null);
            Object bridge = Class.forName(
                    "io.vlinx.profiler.agent.probe.BootSinkBridge")
                    .getDeclaredConstructor().newInstance();
            runtime.getMethod("setSink", sinkInterface).invoke(null, bridge);

            installed = true;
            AgentLog.info("Bootstrap layer installed (" + jar
                    + "), appendToBootstrapClassLoaderSearch took " + appendMicros + " us");
            return true;
        } catch (Throwable t) {
            return fail("Failed to install bootstrap layer: " + t);
        }
    }

    /** Synchronizes the bootstrap probe recording flag with the master recording switch. */
    public static void setRecording(boolean on) {
        if (!installed) {
            return;
        }
        try {
            Class.forName("io.vlinx.profiler.boot.BootProbeRuntime", false, null)
                    .getMethod("setRecording", boolean.class).invoke(null, on);
        } catch (Throwable t) {
            AgentLog.debug("Failed to update bootstrap layer recording state: " + t);
        }
    }

    /**
     * Retransforms whitelisted JDK classes that were already loaded prior to transformer
     * registration (required in both {@code premain} and dynamic attach modes because core classes
     * like {@code java.io.FileInputStream} load during early VM startup).
     *
     * @return number of classes successfully retransformed
     */
    public static int retransformCovered(Instrumentation instrumentation,
                                         ProbeRegistry registry) {
        if (!installed || !instrumentation.isRetransformClassesSupported()) {
            return 0;
        }
        Set<String> wanted = new LinkedHashSet<>();
        for (String internalName : coveredByEnabled(registry)) {
            wanted.add(internalName.replace('/', '.'));
        }
        int count = 0;
        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
            if (!wanted.contains(loaded.getName())) {
                continue;
            }
            if (!instrumentation.isModifiableClass(loaded)) {
                AgentLog.debug("Bootstrap target class " + loaded.getName()
                        + " is not modifiable, skipping");
                continue;
            }
            try {
                instrumentation.retransformClasses(loaded);
                count++;
            } catch (Throwable t) {
                AgentLog.warn("Failed to retransform " + loaded.getName() + ": " + t);
            }
        }
        AgentLog.info("Bootstrap layer retransformed " + count + " loaded JDK class(es)");
        return count;
    }

    /**
     * Returns the subset of {@link BootstrapWhitelist#coveredClasses()} claimed by currently
     * enabled bootstrap-zoned probes so disabled probes do not trigger unnecessary retransforms.
     */
    public static Set<String> coveredByEnabled(ProbeRegistry registry) {
        Set<String> wanted = new LinkedHashSet<>();
        for (String internalName : BootstrapWhitelist.coveredClasses()) {
            for (Probe probe : registry.enabledProbes()) {
                if (probe instanceof ProbeRegistry.BootstrapZoned
                        && probe.matchesClass(internalName)) {
                    wanted.add(internalName);
                    break;
                }
            }
        }
        return wanted;
    }

    /**
     * Grants JPMS read edges from all modules containing whitelisted JDK classes (plus
     * {@code java.base}) to the bootstrap unnamed module.
     *
     * <p>Calling {@code Class.forName(..., false, null)} across all whitelisted classes also
     * intentionally ensures those classes are loaded before {@link #retransformCovered} runs, so
     * startup self-checks comparing expected vs. instrumented bootstrap method counts are exact.
     */
    private static void addReadEdges(Instrumentation instrumentation, Class<?> runtime) {
        Module bootModule = runtime.getModule();
        Set<Module> modules = new LinkedHashSet<>();
        modules.add(Object.class.getModule());
        for (String internalName : BootstrapWhitelist.coveredClasses()) {
            try {
                Class<?> target = Class.forName(internalName.replace('/', '.'), false, null);
                modules.add(target.getModule());
            } catch (Throwable ignored) {
                // Class is not present in this JDK image; java.base is already included above.
            }
        }
        for (Module module : modules) {
            try {
                instrumentation.redefineModule(module, Collections.singleton(bootModule),
                        Collections.emptyMap(), Collections.emptyMap(),
                        Collections.emptySet(), Collections.emptyMap());
            } catch (Throwable t) {
                AgentLog.debug("Failed to add read edge to module " + module.getName() + ": " + t);
            }
        }
    }

    private static boolean fail(String reason) {
        failure = reason;
        AgentLog.warn(reason + ". Skipping JDK class instrumentation; "
                + "files / sockets / processes / jndi / rmi probes will produce no events");
        return false;
    }

    /**
     * Locates {@code vlx-agent-boot.jar}, preferring the embedded resource inside the agent jar
     * (extracted to a temporary file deleted on exit) and falling back to a sibling jar during
     * local development builds.
     */
    private static Path locateBootJar() throws IOException, URISyntaxException {
        URL embedded = BootstrapLayer.class.getClassLoader().getResource(EMBEDDED_RESOURCE);
        if (embedded != null) {
            Path extracted = Files.createTempFile("vlx-agent-boot", ".jar");
            extracted.toFile().deleteOnExit();
            try (InputStream in = embedded.openStream();
                 OutputStream out = Files.newOutputStream(extracted)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    out.write(buffer, 0, read);
                }
            }
            return extracted;
        }
        Path beside = besideAgentJar();
        return beside != null && Files.isRegularFile(beside) ? beside : null;
    }

    /** Resolves {@code vlx-agent-boot.jar} next to the agent jar or in the reactor sibling module. */
    private static Path besideAgentJar() throws URISyntaxException {
        java.security.CodeSource source =
                BootstrapLayer.class.getProtectionDomain().getCodeSource();
        if (source == null || source.getLocation() == null) {
            return null;
        }
        File location = Paths.get(source.getLocation().toURI()).toFile();
        File dir = location.isDirectory() ? location : location.getParentFile();
        if (dir == null) {
            return null;
        }
        Path direct = dir.toPath().resolve("vlx-agent-boot.jar");
        if (Files.isRegularFile(direct)) {
            return direct;
        }
        Path sibling = dir.toPath().getParent();
        if (sibling == null) {
            return null;
        }
        Path fromReactor = sibling.getParent();
        if (fromReactor == null) {
            return null;
        }
        Path candidate = fromReactor.resolve("vlx-agent-boot").resolve("target");
        if (!Files.isDirectory(candidate)) {
            return null;
        }
        try (java.util.stream.Stream<Path> files = Files.list(candidate)) {
            return files.filter(p -> p.getFileName().toString().startsWith("vlx-agent-boot")
                            && p.getFileName().toString().endsWith(".jar"))
                    .findFirst().orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    /** Test-only helper to clear installation state. */
    static void resetForTest() {
        installed = false;
        failure = null;
    }

    /** Test-only helper to simulate an installed bootstrap layer. */
    static void markInstalledForTest() {
        installed = true;
        failure = null;
    }
}
