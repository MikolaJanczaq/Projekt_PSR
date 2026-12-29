package core.launcher.server.gui;

import core.launcher.common.model.OutputStreamType;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JSplitPane;
import javax.swing.Timer;
import javax.swing.WindowConstants;
import javax.swing.border.EmptyBorder;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Main minimalist desktop operator window for the PSR Distributed Application Launcher server.
 * Structured into a thin top status bar, left node/event rail, top task composer with
 * drag-and-drop file attachments, and bottom task table + live output inspector.
 */
public final class ServerGuiFrame extends JFrame implements ServerGuiController.GuiViewListener {

    private final ServerGuiController controller;
    private final NodesPanel nodesPanel;
    private final TaskComposerPanel composerPanel;
    private final TasksInspectorPanel tasksPanel;

    private final JLabel statusSummaryLabel = new JLabel();
    private final Timer periodicRefreshTimer;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public ServerGuiFrame(ServerGuiController controller) {
        super("PSR Launcher");
        this.controller = controller;

        setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        setMinimumSize(new Dimension(980, 640));
        setSize(new Dimension(1280, 820));
        setLocationRelativeTo(null);

        JPanel root = new JPanel(new BorderLayout());
        root.setBackground(MinimalTheme.BG_CANVAS);
        setContentPane(root);

        this.tasksPanel = new TasksInspectorPanel(controller);
        this.composerPanel = new TaskComposerPanel(controller, tasksPanel::selectTask);
        this.nodesPanel = new NodesPanel(controller, composerPanel::setTarget);

        root.add(buildHeaderBar(), BorderLayout.NORTH);

        JPanel rightWorkspace = new JPanel(new BorderLayout(0, 10));
        rightWorkspace.setBackground(MinimalTheme.BG_CANVAS);
        rightWorkspace.add(composerPanel, BorderLayout.NORTH);
        rightWorkspace.add(tasksPanel, BorderLayout.CENTER);

        JSplitPane mainSplit = MinimalTheme.cleanSplitPane(
                JSplitPane.HORIZONTAL_SPLIT,
                nodesPanel,
                rightWorkspace,
                320
        );
        mainSplit.setBorder(new EmptyBorder(12, 12, 12, 12));
        root.add(mainSplit, BorderLayout.CENTER);

        controller.addViewListener(this);
        updateHeaderStatus();

        // Lightweight 1s refresh for heartbeat ages and live durations of running tasks
        this.periodicRefreshTimer = new Timer(1000, e -> {
            nodesPanel.refreshNodes();
            if (controller.runningTaskCount() > 0) {
                tasksPanel.refreshTasks(null);
            }
            updateHeaderStatus();
        });
        this.periodicRefreshTimer.start();

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                shutdownAndClose();
            }
        });
    }

    private JPanel buildHeaderBar() {
        JPanel bar = new JPanel(new BorderLayout(12, 0));
        bar.setBackground(MinimalTheme.BG_SURFACE);
        bar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, MinimalTheme.BORDER),
                new EmptyBorder(8, 16, 8, 16)
        ));

        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 2));
        left.setOpaque(false);

        JLabel title = new JLabel("PSR Launcher");
        title.setFont(MinimalTheme.FONT_TITLE);
        title.setForeground(MinimalTheme.TEXT_PRIMARY);

        JLabel endpoint = MinimalTheme.monoLabel(
                controller.config().bindHost() + ":" + controller.config().port(),
                MinimalTheme.TEXT_SECONDARY
        );
        endpoint.setOpaque(true);
        endpoint.setBackground(MinimalTheme.BG_SUBTLE);
        endpoint.setBorder(new EmptyBorder(3, 8, 3, 8));

        statusSummaryLabel.setFont(MinimalTheme.FONT_SMALL);
        statusSummaryLabel.setForeground(MinimalTheme.TEXT_SECONDARY);
        statusSummaryLabel.setIconTextGap(6);

        left.add(title);
        left.add(endpoint);
        left.add(statusSummaryLabel);

        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        right.setOpaque(false);

        JButton saveAllBtn = MinimalTheme.secondaryButton("Save all");
        saveAllBtn.setFont(MinimalTheme.FONT_SMALL);
        saveAllBtn.setBorder(new EmptyBorder(5, 11, 5, 11));
        saveAllBtn.addActionListener(e -> controller.saveAllResults());

        JButton stopBtn = MinimalTheme.dangerButton("Stop server");
        stopBtn.setFont(MinimalTheme.FONT_SMALL);
        stopBtn.setBorder(new EmptyBorder(5, 11, 5, 11));
        stopBtn.addActionListener(e -> shutdownAndClose());

        right.add(saveAllBtn);
        right.add(stopBtn);

        bar.add(left, BorderLayout.WEST);
        bar.add(right, BorderLayout.EAST);
        return bar;
    }

    private void updateHeaderStatus() {
        long activeNodes = controller.activeNodeCount();
        long runningTasks = controller.runningTaskCount();
        statusSummaryLabel.setIcon(MinimalTheme.statusDot(
                activeNodes > 0 ? MinimalTheme.STATUS_OK : MinimalTheme.STATUS_NEUTRAL
        ));
        String nodesWord = activeNodes == 1 ? "node" : "nodes";
        statusSummaryLabel.setText(activeNodes + " active " + nodesWord + "  ·  " + runningTasks + " running");
    }

    public NodesPanel nodesPanel() {
        return nodesPanel;
    }

    public TaskComposerPanel composerPanel() {
        return composerPanel;
    }

    public TasksInspectorPanel tasksPanel() {
        return tasksPanel;
    }

    public void closeWithoutTriggeringShutdown() {
        if (closed.compareAndSet(false, true)) {
            periodicRefreshTimer.stop();
            dispose();
        }
    }

    private void shutdownAndClose() {
        if (closed.compareAndSet(false, true)) {
            periodicRefreshTimer.stop();
            dispose();
            controller.requestShutdown();
        }
    }

    // --- GuiViewListener ---

    @Override
    public void onNodesChanged() {
        nodesPanel.refreshNodes();
        composerPanel.refreshTargets();
        updateHeaderStatus();
    }

    @Override
    public void onTasksChanged(String focusTaskId) {
        tasksPanel.refreshTasks(focusTaskId);
        updateHeaderStatus();
    }

    @Override
    public void onTaskOutputAppended(String taskId, OutputStreamType streamType, String chunk) {
        tasksPanel.appendLiveOutput(taskId, streamType, chunk);
    }

    @Override
    public void onEventLogged(String formattedLine) {
        nodesPanel.appendEvent(formattedLine);
    }
}
