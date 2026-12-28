package core.launcher.server.gui;

import core.launcher.common.model.FileReference;
import core.launcher.common.model.OutputStreamType;
import core.launcher.common.model.TaskResult;
import core.launcher.common.model.TaskSpec;
import core.launcher.common.model.TaskStatus;
import core.launcher.server.console.TableFormatter;
import core.launcher.server.files.FileTransferService;
import core.launcher.server.tasks.TaskEntry;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.ListSelectionModel;
import javax.swing.SwingConstants;
import javax.swing.border.EmptyBorder;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.JTableHeader;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Filterable tasks table paired with a live-streaming Stdout / Stderr / Details inspector.
 */
public final class TasksInspectorPanel extends JPanel {

    public enum InspectorTab {
        STDOUT, STDERR, DETAILS
    }

    private final ServerGuiController controller;

    private final TasksTableModel tableModel = new TasksTableModel();
    private final JTable tasksTable = new JTable(tableModel);
    private final JComboBox<String> statusFilterCombo = new JComboBox<>(
            new String[]{"All statuses", "Running", "Completed", "Failed / Lost", "Queued"});
    private final JButton cancelButton = MinimalTheme.dangerButton("Cancel");
    private final JButton saveButton = MinimalTheme.secondaryButton("Save");

    private final CardLayout inspectorCards = new CardLayout();
    private final JPanel inspectorBody = new JPanel(inspectorCards);
    private final JTextArea stdoutArea = createOutputTextArea(MinimalTheme.TEXT_PRIMARY);
    private final JTextArea stderrArea = createOutputTextArea(MinimalTheme.STATUS_ERROR);
    private final JTextArea detailsArea = createOutputTextArea(MinimalTheme.TEXT_PRIMARY);

    private final TabButton stdoutTab = new TabButton("Stdout");
    private final TabButton stderrTab = new TabButton("Stderr");
    private final TabButton detailsTab = new TabButton("Details");
    private final JLabel selectedTaskMeta = MinimalTheme.mutedLabel("No task selected");
    private final JButton copyButton = MinimalTheme.subtleButton("Copy");

    private String selectedTaskId = null;
    private InspectorTab activeTab = InspectorTab.STDOUT;

    public TasksInspectorPanel(ServerGuiController controller) {
        this.controller = controller;

        setLayout(new BorderLayout());
        setBackground(MinimalTheme.BG_CANVAS);

        JPanel tableCard = buildTasksTableCard();
        JPanel inspectorCard = buildInspectorCard();

        JSplitPane split = MinimalTheme.cleanSplitPane(JSplitPane.VERTICAL_SPLIT, tableCard, inspectorCard, 270);
        split.setResizeWeight(0.48);
        add(split, BorderLayout.CENTER);

        selectTab(InspectorTab.STDOUT);
        refreshTasks(null);
    }

    private JPanel buildTasksTableCard() {
        JPanel card = MinimalTheme.cardPanel();
        card.setLayout(new BorderLayout());

        JPanel header = new JPanel(new BorderLayout(8, 0));
        header.setBackground(MinimalTheme.BG_SURFACE);
        header.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, MinimalTheme.BORDER),
                new EmptyBorder(8, 12, 8, 12)
        ));

        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        left.setOpaque(false);
        left.add(MinimalTheme.sectionLabel("Tasks"));
        MinimalTheme.styleComboBox(statusFilterCombo);
        statusFilterCombo.setPreferredSize(new Dimension(132, 26));
        statusFilterCombo.setFont(MinimalTheme.FONT_SMALL);
        statusFilterCombo.addActionListener(e -> refreshTasks(null));
        left.add(statusFilterCombo);

        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        right.setOpaque(false);
        cancelButton.setFont(MinimalTheme.FONT_SMALL);
        cancelButton.setBorder(new EmptyBorder(4, 10, 4, 10));
        cancelButton.setEnabled(false);
        cancelButton.addActionListener(e -> {
            if (selectedTaskId != null) {
                controller.cancelTask(selectedTaskId);
                refreshTasks(null);
            }
        });

        saveButton.setFont(MinimalTheme.FONT_SMALL);
        saveButton.setBorder(new EmptyBorder(4, 10, 4, 10));
        saveButton.setEnabled(false);
        saveButton.addActionListener(e -> {
            if (selectedTaskId != null) {
                try {
                    controller.saveTaskResult(selectedTaskId);
                } catch (IOException ignored) {
                }
            }
        });

        right.add(cancelButton);
        right.add(saveButton);

        header.add(left, BorderLayout.WEST);
        header.add(right, BorderLayout.EAST);
        card.add(header, BorderLayout.NORTH);

        configureTable();
        JScrollPane scroll = MinimalTheme.cleanScrollPane(tasksTable, false);
        card.add(scroll, BorderLayout.CENTER);
        return card;
    }

    private void configureTable() {
        tasksTable.setRowHeight(32);
        tasksTable.setShowVerticalLines(false);
        tasksTable.setShowHorizontalLines(true);
        tasksTable.setGridColor(MinimalTheme.BORDER);
        tasksTable.setIntercellSpacing(new Dimension(0, 1));
        tasksTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        tasksTable.setFillsViewportHeight(true);
        tasksTable.setBackground(MinimalTheme.BG_SURFACE);
        tasksTable.setSelectionBackground(MinimalTheme.BG_SELECTED);
        tasksTable.setSelectionForeground(MinimalTheme.TEXT_PRIMARY);
        tasksTable.setFont(MinimalTheme.FONT_UI);

        JTableHeader header = tasksTable.getTableHeader();
        header.setReorderingAllowed(false);
        header.setBackground(MinimalTheme.BG_SUBTLE);
        header.setForeground(MinimalTheme.TEXT_SECONDARY);
        header.setFont(MinimalTheme.FONT_SECTION);
        header.setPreferredSize(new Dimension(header.getPreferredSize().width, 30));
        header.setBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, MinimalTheme.BORDER));

        DefaultTableCellRenderer headerRenderer = new DefaultTableCellRenderer() {
            @Override
            public Component getTableCellRendererComponent(
                    JTable table, Object value, boolean isSelected, boolean hasFocus, int row, int column
            ) {
                super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column);
                setBackground(MinimalTheme.BG_SUBTLE);
                setForeground(MinimalTheme.TEXT_SECONDARY);
                setFont(MinimalTheme.FONT_SECTION);
                setBorder(new EmptyBorder(0, 10, 0, 10));
                return this;
            }
        };
        header.setDefaultRenderer(headerRenderer);

        tasksTable.getColumnModel().getColumn(0).setPreferredWidth(76);
        tasksTable.getColumnModel().getColumn(1).setPreferredWidth(92);
        tasksTable.getColumnModel().getColumn(2).setPreferredWidth(106);
        tasksTable.getColumnModel().getColumn(3).setPreferredWidth(54);
        tasksTable.getColumnModel().getColumn(4).setPreferredWidth(78);
        tasksTable.getColumnModel().getColumn(5).setPreferredWidth(72);
        tasksTable.getColumnModel().getColumn(6).setPreferredWidth(340);

        tasksTable.getColumnModel().getColumn(0).setCellRenderer(new MonoCellRenderer(MinimalTheme.TEXT_PRIMARY));
        tasksTable.getColumnModel().getColumn(1).setCellRenderer(new TextCellRenderer(MinimalTheme.TEXT_PRIMARY));
        tasksTable.getColumnModel().getColumn(2).setCellRenderer(new StatusCellRenderer());
        tasksTable.getColumnModel().getColumn(3).setCellRenderer(new ExitCellRenderer());
        tasksTable.getColumnModel().getColumn(4).setCellRenderer(new MonoCellRenderer(MinimalTheme.TEXT_SECONDARY));
        tasksTable.getColumnModel().getColumn(5).setCellRenderer(new TextCellRenderer(MinimalTheme.TEXT_SECONDARY));
        tasksTable.getColumnModel().getColumn(6).setCellRenderer(new MonoCellRenderer(MinimalTheme.TEXT_PRIMARY));

        tasksTable.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                int row = tasksTable.getSelectedRow();
                if (row >= 0 && row < tableModel.entries.size()) {
                    selectTask(tableModel.entries.get(row).taskId());
                }
            }
        });
    }

    private JPanel buildInspectorCard() {
        JPanel card = MinimalTheme.cardPanel();
        card.setLayout(new BorderLayout());

        JPanel tabBar = new JPanel(new BorderLayout(8, 0));
        tabBar.setBackground(MinimalTheme.BG_SURFACE);
        tabBar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, MinimalTheme.BORDER),
                new EmptyBorder(0, 12, 0, 12)
        ));

        JPanel tabs = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        tabs.setOpaque(false);
        stdoutTab.addActionListener(e -> selectTab(InspectorTab.STDOUT));
        stderrTab.addActionListener(e -> selectTab(InspectorTab.STDERR));
        detailsTab.addActionListener(e -> selectTab(InspectorTab.DETAILS));
        tabs.add(stdoutTab);
        tabs.add(stderrTab);
        tabs.add(detailsTab);

        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 6));
        right.setOpaque(false);
        selectedTaskMeta.setFont(MinimalTheme.FONT_SMALL);
        copyButton.setFont(MinimalTheme.FONT_SMALL);
        copyButton.setBorder(new EmptyBorder(3, 9, 3, 9));
        copyButton.addActionListener(e -> copyActiveInspectorText());
        right.add(selectedTaskMeta);
        right.add(copyButton);

        tabBar.add(tabs, BorderLayout.WEST);
        tabBar.add(right, BorderLayout.EAST);
        card.add(tabBar, BorderLayout.NORTH);

        inspectorBody.setBackground(MinimalTheme.BG_OUTPUT);
        inspectorBody.add(MinimalTheme.cleanScrollPane(stdoutArea, false), InspectorTab.STDOUT.name());
        inspectorBody.add(MinimalTheme.cleanScrollPane(stderrArea, false), InspectorTab.STDERR.name());
        inspectorBody.add(MinimalTheme.cleanScrollPane(detailsArea, false), InspectorTab.DETAILS.name());
        card.add(inspectorBody, BorderLayout.CENTER);
        return card;
    }

    public void selectTab(InspectorTab tab) {
        this.activeTab = tab;
        stdoutTab.setActive(tab == InspectorTab.STDOUT);
        stderrTab.setActive(tab == InspectorTab.STDERR);
        detailsTab.setActive(tab == InspectorTab.DETAILS);
        inspectorCards.show(inspectorBody, tab.name());
    }

    public void selectTask(String taskId) {
        this.selectedTaskId = taskId;
        for (int i = 0; i < tableModel.entries.size(); i++) {
            if (tableModel.entries.get(i).taskId().equals(taskId)) {
                if (tasksTable.getSelectedRow() != i) {
                    tasksTable.setRowSelectionInterval(i, i);
                }
                break;
            }
        }
        refreshInspector();
    }

    public void refreshTasks(String focusTaskId) {
        List<TaskEntry> all = new ArrayList<>(controller.listTasks());
        Collections.reverse(all); // newest task first

        String filter = statusFilterCombo.getSelectedItem() != null
                ? statusFilterCombo.getSelectedItem().toString()
                : "All statuses";

        List<TaskEntry> filtered = new ArrayList<>();
        for (TaskEntry entry : all) {
            if (matchesFilter(entry.status(), filter)) {
                filtered.add(entry);
            }
        }

        if (focusTaskId != null) {
            selectedTaskId = focusTaskId;
        } else if (selectedTaskId == null && !filtered.isEmpty()) {
            selectedTaskId = filtered.get(0).taskId();
        }

        tableModel.setEntries(filtered);

        if (selectedTaskId != null) {
            for (int i = 0; i < filtered.size(); i++) {
                if (filtered.get(i).taskId().equals(selectedTaskId)) {
                    tasksTable.setRowSelectionInterval(i, i);
                    break;
                }
            }
        }
        refreshInspector();
    }

    public void appendLiveOutput(String taskId, OutputStreamType streamType, String chunk) {
        if (!taskId.equals(selectedTaskId)) {
            return;
        }
        JTextArea area = (streamType == OutputStreamType.STDERR) ? stderrArea : stdoutArea;
        if ("(empty)".equals(area.getText())) {
            area.setText("");
        }
        area.append(chunk);
        area.setCaretPosition(area.getDocument().getLength());
    }

    private void refreshInspector() {
        if (selectedTaskId == null) {
            cancelButton.setEnabled(false);
            saveButton.setEnabled(false);
            selectedTaskMeta.setText("No task selected");
            stdoutArea.setText("");
            stderrArea.setText("");
            detailsArea.setText("");
            return;
        }

        Optional<TaskEntry> maybe = controller.findTask(selectedTaskId);
        if (maybe.isEmpty()) {
            cancelButton.setEnabled(false);
            saveButton.setEnabled(false);
            return;
        }

        TaskEntry entry = maybe.get();
        cancelButton.setEnabled(!entry.status().isTerminal());
        saveButton.setEnabled(true);

        TaskResult res = entry.result();
        String exitPart = (res != null && res.exitCode() != null) ? " · exit " + res.exitCode() : "";
        selectedTaskMeta.setText(entry.taskId() + " · " + entry.nodeId() + " · " + entry.status() + exitPart);

        String out = controller.getStdout(selectedTaskId);
        String err = controller.getStderr(selectedTaskId);
        stdoutArea.setText(out.isEmpty() ? (entry.status().isTerminal() ? "(empty)" : "") : out);
        stderrArea.setText(err.isEmpty() ? (entry.status().isTerminal() ? "(empty)" : "") : err);

        detailsArea.setText(formatDetails(entry));
        detailsArea.setCaretPosition(0);
    }

    private String formatDetails(TaskEntry entry) {
        TaskSpec spec = entry.spec();
        TaskResult result = entry.result();
        StringBuilder sb = new StringBuilder();
        sb.append("Task          ").append(entry.taskId());
        if (entry.jobId() != null) {
            sb.append("   (job ").append(entry.jobId()).append(')');
        }
        sb.append("   on   ").append(entry.nodeId()).append('\n');

        sb.append("Status        ").append(entry.status())
          .append("   ·   Exit: ").append(result != null && result.exitCode() != null ? result.exitCode() : "N/A")
          .append("   ·   PID: ").append(entry.pid() != null ? entry.pid() : "N/A")
          .append("   ·   Duration: ").append(TableFormatter.formatDuration(entry.durationMs())).append('\n');

        sb.append("Command       ").append(formatFullCommand(spec))
          .append("   (").append(spec.useShell() ? "shell" : "direct").append(")\n");

        sb.append("Working Dir   ").append(spec.workingDir() != null && !spec.workingDir().isBlank()
                ? spec.workingDir()
                : (spec.files().isEmpty() ? "(agent default)" : "(auto staged workspace)"))
          .append("   ·   Timeout: ").append(TableFormatter.formatDuration(spec.timeoutMs())).append('\n');

        if (!spec.files().isEmpty()) {
            sb.append("\nAttached Files (").append(spec.files().size()).append(")\n");
            for (FileReference f : spec.files()) {
                sb.append("  • ").append(f.fileName())
                  .append("  (").append(MinimalTheme.formatBytes(f.sizeBytes()))
                  .append(", sha256=").append(f.shortHash()).append(")\n");
            }
            controller.transferSummary(entry.taskId()).ifPresent(summary ->
                    sb.append("Transfer      uploaded=").append(summary.uploadedFiles())
                      .append(" (").append(MinimalTheme.formatBytes(summary.bytesUploaded())).append(")")
                      .append("   ·   cacheHits=").append(summary.cacheHits())
                      .append("   ·   time=").append(TableFormatter.formatDuration(summary.durationMs())).append('\n')
            );
        }

        sb.append("\nTimestamps    created=").append(formatTs(entry.createdAtEpochMs()))
          .append("   ·   finished=").append(formatTs(entry.finishedAtEpochMs())).append('\n');

        if (entry.statusReason() != null && !entry.statusReason().isBlank()) {
            sb.append("Note / Error  ").append(entry.statusReason()).append('\n');
        }
        return sb.toString();
    }

    private void copyActiveInspectorText() {
        String text = switch (activeTab) {
            case STDOUT -> stdoutArea.getText();
            case STDERR -> stderrArea.getText();
            case DETAILS -> detailsArea.getText();
        };
        if (text != null && !text.isEmpty()) {
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null);
        }
    }

    private static boolean matchesFilter(TaskStatus status, String filter) {
        return switch (filter) {
            case "Running" -> status == TaskStatus.RUNNING || status == TaskStatus.DISPATCHED;
            case "Completed" -> status == TaskStatus.COMPLETED;
            case "Failed / Lost" -> status == TaskStatus.FAILED || status == TaskStatus.REJECTED
                    || status == TaskStatus.LOST || status == TaskStatus.TIMEOUT;
            case "Queued" -> status == TaskStatus.QUEUED || status == TaskStatus.CREATED;
            default -> true;
        };
    }

    private static String formatFullCommand(TaskSpec spec) {
        if (spec.args().isEmpty()) {
            return spec.command();
        }
        return spec.command() + " " + String.join(" ", spec.args());
    }

    private static String formatTs(long epochMs) {
        return epochMs > 0 ? Instant.ofEpochMilli(epochMs).toString() : "-";
    }

    private static JTextArea createOutputTextArea(Color foreground) {
        JTextArea area = new JTextArea();
        area.setEditable(false);
        area.setFont(MinimalTheme.FONT_MONO);
        area.setForeground(foreground);
        area.setBackground(MinimalTheme.BG_OUTPUT);
        area.setLineWrap(true);
        area.setWrapStyleWord(false);
        area.setBorder(new EmptyBorder(10, 14, 10, 14));
        return area;
    }

    private static final class TasksTableModel extends AbstractTableModel {
        private static final String[] COLUMNS = {"ID", "NODE", "STATUS", "EXIT", "DURATION", "FILES", "COMMAND"};
        private List<TaskEntry> entries = List.of();

        void setEntries(List<TaskEntry> entries) {
            this.entries = List.copyOf(entries);
            fireTableDataChanged();
        }

        @Override
        public int getRowCount() {
            return entries.size();
        }

        @Override
        public int getColumnCount() {
            return COLUMNS.length;
        }

        @Override
        public String getColumnName(int column) {
            return COLUMNS[column];
        }

        @Override
        public Object getValueAt(int rowIndex, int columnIndex) {
            TaskEntry entry = entries.get(rowIndex);
            return switch (columnIndex) {
                case 0 -> entry.taskId();
                case 1 -> entry.nodeId();
                case 2 -> entry.status();
                case 3 -> entry.result() != null ? entry.result().exitCode() : null;
                case 4 -> entry.startedAtEpochMs() > 0 ? TableFormatter.formatDuration(entry.durationMs()) : "-";
                case 5 -> {
                    int count = entry.spec().files().size();
                    yield count == 0 ? "-" : (count == 1 ? "1 file" : count + " files");
                }
                case 6 -> formatFullCommand(entry.spec());
                default -> "";
            };
        }
    }

    private static class TextCellRenderer extends DefaultTableCellRenderer {
        private final Color fg;

        TextCellRenderer(Color fg) {
            this.fg = fg;
        }

        @Override
        public Component getTableCellRendererComponent(
                JTable table, Object value, boolean isSelected, boolean hasFocus, int row, int column
        ) {
            super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column);
            setFont(MinimalTheme.FONT_UI);
            setForeground(fg);
            setBackground(isSelected ? MinimalTheme.BG_SELECTED : MinimalTheme.BG_SURFACE);
            setBorder(new EmptyBorder(0, 10, 0, 10));
            return this;
        }
    }

    private static final class MonoCellRenderer extends TextCellRenderer {
        MonoCellRenderer(Color fg) {
            super(fg);
        }

        @Override
        public Component getTableCellRendererComponent(
                JTable table, Object value, boolean isSelected, boolean hasFocus, int row, int column
        ) {
            super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column);
            setFont(MinimalTheme.FONT_MONO_SMALL);
            return this;
        }
    }

    private static final class StatusCellRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(
                JTable table, Object value, boolean isSelected, boolean hasFocus, int row, int column
        ) {
            super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column);
            TaskStatus status = (value instanceof TaskStatus ts) ? ts : null;
            Color statusColor = MinimalTheme.colorForTaskStatus(status);
            setIcon(MinimalTheme.statusDot(statusColor));
            setIconTextGap(7);
            setFont(MinimalTheme.FONT_SMALL);
            setForeground(statusColor);
            setText(status != null ? formatStatusLabel(status) : "-");
            setBackground(isSelected ? MinimalTheme.BG_SELECTED : MinimalTheme.BG_SURFACE);
            setBorder(new EmptyBorder(0, 10, 0, 10));
            return this;
        }

        private static String formatStatusLabel(TaskStatus status) {
            String lower = status.name().toLowerCase(Locale.ROOT);
            return Character.toUpperCase(lower.charAt(0)) + lower.substring(1);
        }
    }

    private static final class ExitCellRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(
                JTable table, Object value, boolean isSelected, boolean hasFocus, int row, int column
        ) {
            super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column);
            setFont(MinimalTheme.FONT_MONO_SMALL);
            setBackground(isSelected ? MinimalTheme.BG_SELECTED : MinimalTheme.BG_SURFACE);
            setBorder(new EmptyBorder(0, 10, 0, 10));
            if (value instanceof Integer code) {
                setText(String.valueOf(code));
                setForeground(code == 0 ? MinimalTheme.STATUS_OK : MinimalTheme.STATUS_ERROR);
            } else {
                setText("-");
                setForeground(MinimalTheme.TEXT_MUTED);
            }
            return this;
        }
    }

    /**
     * Minimal underline tab button (no clunky bevels or raised borders).
     */
    private static final class TabButton extends JButton {
        private boolean active = false;

        TabButton(String text) {
            super(text);
            setFont(MinimalTheme.FONT_UI_MEDIUM);
            setOpaque(false);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setHorizontalAlignment(SwingConstants.CENTER);
            setBorder(new EmptyBorder(10, 12, 10, 12));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        }

        void setActive(boolean active) {
            this.active = active;
            setForeground(active ? MinimalTheme.TEXT_PRIMARY : MinimalTheme.TEXT_SECONDARY);
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            super.paintComponent(g2);
            if (active) {
                g2.setColor(MinimalTheme.ACCENT);
                g2.fillRect(8, getHeight() - 2, getWidth() - 16, 2);
            }
            g2.dispose();
        }
    }
}
