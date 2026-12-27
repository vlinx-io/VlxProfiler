package io.vlinx.profiler.idea;

import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import com.intellij.openapi.project.Project;
import com.intellij.util.xmlb.XmlSerializerUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Per-project profiler settings: agent location, capture options, and viewer preferences.
 *
 * <p>Stored at project level rather than globally because different projects may point to
 * different {@code dist/} installations or local source builds.
 */
@Service(Service.Level.PROJECT)
@State(name = "VlxProfilerSettings", storages = @Storage("vlx-profiler.xml"))
public final class VlxSettings implements PersistentStateComponent<VlxSettings.State> {

    /** Persisted XML state fields (public as required by IntelliJ's XML serializer). */
    public static class State {
        /** Path to dist directory; blank enables auto-detection via VLX_AGENT_HOME and upward search. */
        public String distDir = "";
        /** Attach the agent on every run. Disabled by default so only "Profile Once with vlx" attaches. */
        public boolean alwaysOn = false;
        /** Sampling interval. */
        public String interval = "10ms";
        /** Record memory allocations. */
        public boolean alloc = false;
        /** Record lock contention. */
        public boolean locks = false;
        /** Record telemetry timelines. */
        public boolean telemetry = true;
        /** Capture a heap snapshot on JVM exit. */
        public boolean heap = false;
        /**
         * Pass {@code -Djava.awt.headless=true} to the target JVM.
         *
         * <p>Enabled by default: on macOS, initializing AWT spawns a Dock icon and may steal
         * keyboard focus even for non-GUI workloads. Disable this in settings when profiling
         * Swing or JavaFX applications.
         */
        public boolean headless = true;
        /** Open the Hot Spots panel automatically when the profiled process finishes. */
        public boolean openAfterRun = true;
        /** Also launch vlx-server and open the snapshot in the browser after the run. */
        public boolean openInBrowser = false;
        /** Port for vlx-server (bound to 127.0.0.1 only). */
        public int serverPort = 19882;
        /** Maximum number of rows shown in the Hot Spots table. */
        public int hotspotLimit = 200;
    }

    private State state = new State();

    public static VlxSettings of(@NotNull Project project) {
        return project.getService(VlxSettings.class);
    }

    @Override
    public @Nullable State getState() {
        return state;
    }

    @Override
    public void loadState(@NotNull State loaded) {
        XmlSerializerUtil.copyBean(loaded, state);
    }

    // ---------------- Ephemeral state (not persisted to XML) ----------------

    /**
     * One-shot flag indicating whether the next launch should attach the profiler agent.
     *
     * <p>Set by "Profile Once with vlx" and cleared as soon as the process starts, so subsequent
     * normal runs are unaffected.
     */
    private volatile boolean armedOnce = false;

    public void armOnce() {
        armedOnce = true;
    }

    /** Returns whether the next launch should attach the agent; caller clears {@code armedOnce}. */
    public boolean isArmed() {
        return armedOnce || state.alwaysOn;
    }

    /** Clears the one-shot flag after consumption without affecting {@code alwaysOn} mode. */
    public void consumeArmed() {
        armedOnce = false;
    }

    public State settings() {
        return state;
    }
}
