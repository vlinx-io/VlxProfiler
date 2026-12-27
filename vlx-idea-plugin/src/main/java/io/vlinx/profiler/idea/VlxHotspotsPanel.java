package io.vlinx.profiler.idea;

import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.ActionToolbar;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.DefaultActionGroup;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.NlsSafe;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.table.JBTable;
import com.intellij.util.ui.JBUI;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.ListSelectionModel;
import javax.swing.SwingConstants;
import javax.swing.table.AbstractTableModel;
import java.awt.BorderLayout;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Hot Spots table panel: one method per row, double-click to jump to its source declaration.
 *
 * <p>All metrics come directly from {@code vlx export --view hotspots}; this class handles only
 * table rendering and navigation.
 */
public final class VlxHotspotsPanel {

    private final Project project;
    private final JPanel root = new JPanel(new BorderLayout());
    private final Model model = new Model();
    private final JBTable table = new JBTable(model);
    private final JBLabel status = new JBLabel("No snapshot loaded. Run \"Profile Once with vlx\" or open an existing snapshot.");
    private @Nullable Path snapshot;

    public VlxHotspotsPanel(@NotNull Project project) {
        this.project = project;

        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setShowGrid(false);
        table.getEmptyText().setText("No CPU samples in this snapshot");
        table.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2) {
                    jumpToSelected();
                }
            }
        });

        status.setBorder(JBUI.Borders.empty(4, 8));
        status.setHorizontalAlignment(SwingConstants.LEFT);

        root.add(toolbar(), BorderLayout.WEST);
        root.add(new JScrollPane(table), BorderLayout.CENTER);
        root.add(status, BorderLayout.SOUTH);
    }

    private JComponent toolbar() {
        DefaultActionGroup group = new DefaultActionGroup();
        group.add(new AnAction("Jump to Source", "Open the source file containing this method", null) {
            @Override
            public void actionPerformed(@NotNull AnActionEvent e) {
                jumpToSelected();
            }
        });
        group.add(new AnAction("Open Snapshot in Browser", "Start a local server and view the full snapshot in the browser", null) {
            @Override
            public void actionPerformed(@NotNull AnActionEvent e) {
                if (snapshot != null) {
                    VlxServerLauncher.openInBrowser(project, snapshot);
                }
            }
        });
        ActionToolbar bar = ActionManager.getInstance()
                .createActionToolbar("vlx.hotspots", group, false);
        bar.setTargetComponent(root);
        return bar.getComponent();
    }

    public @NotNull JComponent component() {
        return root;
    }

    /** Populates the table with Hot Spots from a snapshot. Must be called on the EDT. */
    public void show(@NotNull Path snapshotPath, @NotNull String title,
                     @NotNull List<HotSpotRow> rows) {
        this.snapshot = snapshotPath;
        model.replace(rows);
        status.setText(title + " - " + rows.size() + " methods from " + snapshotPath);
    }

    /** Displays the failure reason directly in the status bar instead of leaving a silent empty table. */
    public void showError(@NotNull String message) {
        model.replace(List.of());
        status.setText(message);
    }

    private void jumpToSelected() {
        int row = table.getSelectedRow();
        if (row < 0) {
            return;
        }
        HotSpotRow spot = model.at(table.convertRowIndexToModel(row));
        String message = VlxSourceNavigator.jump(project, spot);
        if (message != null) {
            status.setText(message);
        }
    }

    /** Backing table model for Hot Spots rows. */
    private static final class Model extends AbstractTableModel {

        private static final String[] COLUMNS = {"Rank", "Method", "Self Time", "Self %", "Samples"};
        private final List<HotSpotRow> rows = new ArrayList<>();

        void replace(List<HotSpotRow> newRows) {
            rows.clear();
            rows.addAll(newRows);
            fireTableDataChanged();
        }

        HotSpotRow at(int index) {
            return rows.get(index);
        }

        @Override
        public int getRowCount() {
            return rows.size();
        }

        @Override
        public int getColumnCount() {
            return COLUMNS.length;
        }

        @Override
        public @NlsSafe String getColumnName(int column) {
            return COLUMNS[column];
        }

        @Override
        public Object getValueAt(int rowIndex, int columnIndex) {
            HotSpotRow row = rows.get(rowIndex);
            return switch (columnIndex) {
                case 0 -> row.rank();
                case 1 -> row.method();
                case 2 -> row.selfTimeText();
                case 3 -> String.format("%.1f%%", row.selfPercent());
                case 4 -> row.samples();
                default -> "";
            };
        }
    }
}
