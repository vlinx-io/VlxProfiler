package io.vlinx.profiler.idea;

import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory;
import com.intellij.openapi.options.Configurable;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.TextFieldWithBrowseButton;
import com.intellij.ui.components.JBCheckBox;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBTextField;
import com.intellij.util.ui.FormBuilder;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;
import org.jetbrains.annotations.Nls;
import org.jetbrains.annotations.Nullable;

import javax.swing.JComponent;
import javax.swing.JPanel;
import java.awt.BorderLayout;
import java.nio.file.Path;

/** Settings page: Settings | Tools | vlx Profiler. */
public final class VlxConfigurable implements Configurable {

    private final Project project;

    private final TextFieldWithBrowseButton distDir = new TextFieldWithBrowseButton();
    private final JBTextField interval = new JBTextField();
    private final JBTextField serverPort = new JBTextField();
    private final JBTextField hotspotLimit = new JBTextField();
    private final JBCheckBox alwaysOn = new JBCheckBox("Attach agent on every run");
    private final JBCheckBox alloc = new JBCheckBox("Record memory allocations");
    private final JBCheckBox locks = new JBCheckBox("Record lock contention");
    private final JBCheckBox telemetry = new JBCheckBox("Record telemetry timelines");
    private final JBCheckBox heap = new JBCheckBox("Capture heap snapshot on exit");
    private final JBCheckBox headless = new JBCheckBox("Pass -Djava.awt.headless=true to target JVM");
    private final JBCheckBox openAfterRun = new JBCheckBox("Show Hot Spots after run");
    private final JBCheckBox openInBrowser = new JBCheckBox("Open snapshot in browser after run");

    private JPanel root;

    public VlxConfigurable(Project project) {
        this.project = project;
    }

    @Override
    public @Nls String getDisplayName() {
        return "vlx Profiler";
    }

    @Override
    public @Nullable JComponent createComponent() {
        distDir.addBrowseFolderListener(project, FileChooserDescriptorFactory.singleDir()
                .withTitle("Select the dist directory containing libvlxagent and vlx JARs"));

        headless.setToolTipText("Disable this option when profiling a Swing or JavaFX application, "
                + "otherwise the GUI will fail to start.");

        JPanel form = FormBuilder.createFormBuilder()
                .addLabeledComponent("dist directory", distDir)
                .addComponentToRightColumn(hint("Leave empty to auto-detect: checks VLX_AGENT_HOME first, "
                        + "then searches upward from the project directory for dist/"))
                .addLabeledComponent("Sampling interval", interval)
                .addLabeledComponent("Server port", serverPort)
                .addComponentToRightColumn(hint("vlx-server listens on 127.0.0.1 only"))
                .addLabeledComponent("Max Hot Spots rows", hotspotLimit)
                .addSeparator()
                .addComponent(alwaysOn)
                .addComponent(alloc)
                .addComponent(locks)
                .addComponent(telemetry)
                .addComponent(heap)
                .addSeparator()
                .addComponent(headless)
                .addComponent(openAfterRun)
                .addComponent(openInBrowser)
                .addComponentFillVertically(new JPanel(), 0)
                .getPanel();

        root = new JPanel(new BorderLayout());
        root.setBorder(JBUI.Borders.empty(8));
        root.add(form, BorderLayout.CENTER);
        root.add(status(), BorderLayout.SOUTH);
        return root;
    }

    /** Displays current resolution status for required artifacts so users get immediate feedback. */
    private JComponent status() {
        Path library = VlxPaths.agentLibrary(project);
        Path cli = VlxPaths.cliJar(project);
        StringBuilder sb = new StringBuilder("<html>");
        sb.append("Agent native library: ").append(library == null ? "Not found" : library).append("<br/>");
        sb.append("vlx-cli.jar: ").append(cli == null ? "Not found" : cli);
        sb.append("</html>");
        return hint(sb.toString());
    }

    private static JComponent hint(String text) {
        return new JBLabel(text, UIUtil.ComponentStyle.SMALL, UIUtil.FontColor.BRIGHTER);
    }

    @Override
    public boolean isModified() {
        VlxSettings.State s = VlxSettings.of(project).settings();
        return !distDir.getText().equals(s.distDir)
                || !interval.getText().equals(s.interval)
                || !serverPort.getText().equals(String.valueOf(s.serverPort))
                || !hotspotLimit.getText().equals(String.valueOf(s.hotspotLimit))
                || alwaysOn.isSelected() != s.alwaysOn
                || alloc.isSelected() != s.alloc
                || locks.isSelected() != s.locks
                || telemetry.isSelected() != s.telemetry
                || heap.isSelected() != s.heap
                || headless.isSelected() != s.headless
                || openAfterRun.isSelected() != s.openAfterRun
                || openInBrowser.isSelected() != s.openInBrowser;
    }

    @Override
    public void apply() {
        VlxSettings.State s = VlxSettings.of(project).settings();
        s.distDir = distDir.getText().trim();
        s.interval = interval.getText().isBlank() ? "10ms" : interval.getText().trim();
        s.serverPort = parsePort(serverPort.getText(), s.serverPort);
        s.hotspotLimit = parseInt(hotspotLimit.getText(), s.hotspotLimit);
        s.alwaysOn = alwaysOn.isSelected();
        s.alloc = alloc.isSelected();
        s.locks = locks.isSelected();
        s.telemetry = telemetry.isSelected();
        s.heap = heap.isSelected();
        s.headless = headless.isSelected();
        s.openAfterRun = openAfterRun.isSelected();
        s.openInBrowser = openInBrowser.isSelected();
        reset();
    }

    @Override
    public void reset() {
        VlxSettings.State s = VlxSettings.of(project).settings();
        distDir.setText(s.distDir);
        interval.setText(s.interval);
        serverPort.setText(String.valueOf(s.serverPort));
        hotspotLimit.setText(String.valueOf(s.hotspotLimit));
        alwaysOn.setSelected(s.alwaysOn);
        alloc.setSelected(s.alloc);
        locks.setSelected(s.locks);
        telemetry.setSelected(s.telemetry);
        heap.setSelected(s.heap);
        headless.setSelected(s.headless);
        openAfterRun.setSelected(s.openAfterRun);
        openInBrowser.setSelected(s.openInBrowser);
    }

    /** Keep the previous valid port if the input is out of range instead of persisting an invalid value. */
    private static int parsePort(String text, int fallback) {
        int value = parseInt(text, fallback);
        return value >= 1 && value <= 65535 ? value : fallback;
    }

    private static int parseInt(String text, int fallback) {
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
