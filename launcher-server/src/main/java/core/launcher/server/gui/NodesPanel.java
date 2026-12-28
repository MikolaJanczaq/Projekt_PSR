package core.launcher.server.gui;

import core.launcher.common.model.NodeInfo;
import core.launcher.server.console.TableFormatter;
import core.launcher.server.registry.NodeEntry;

import javax.swing.BorderFactory;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTextArea;
import javax.swing.ListCellRenderer;
import javax.swing.ListSelectionModel;
import javax.swing.SwingConstants;
import javax.swing.border.EmptyBorder;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Left rail displaying connected execution nodes (with status dot, slots, CPU, heartbeat age)
 * and a quiet chronological event log below.
 */
public final class NodesPanel extends JPanel {

    private static final String CARD_EMPTY = "empty";
    private static final String CARD_LIST = "list";
    private static final int MAX_LOG_CHARS = 80_000;

    private final ServerGuiController controller;
    private final Consumer<String> onNodeSelected;

    private final DefaultListModel<NodeEntry> nodeListModel = new DefaultListModel<>();
    private final JList<NodeEntry> nodeList = new JList<>(nodeListModel);
    private final JLabel countLabel = MinimalTheme.mutedLabel("0");
    private final CardLayout nodesCardLayout = new CardLayout();
    private final JPanel nodesBody = new JPanel(nodesCardLayout);

    private final JTextArea eventLogArea = new JTextArea();

    public NodesPanel(ServerGuiController controller, Consumer<String> onNodeSelected) {
        this.controller = controller;
        this.onNodeSelected = onNodeSelected;

        setLayout(new BorderLayout());
        setBackground(MinimalTheme.BG_CANVAS);

        JPanel nodesCard = buildNodesCard();
        JPanel eventsCard = buildEventsCard();

        JSplitPane split = MinimalTheme.cleanSplitPane(JSplitPane.VERTICAL_SPLIT, nodesCard, eventsCard, 360);
        split.setResizeWeight(0.55);
        add(split, BorderLayout.CENTER);

        refreshNodes();
    }

    private JPanel buildNodesCard() {
        JPanel card = MinimalTheme.cardPanel();
        card.setLayout(new BorderLayout());

        JPanel header = new JPanel(new BorderLayout());
        header.setBackground(MinimalTheme.BG_SURFACE);
        header.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, MinimalTheme.BORDER),
                new EmptyBorder(10, 12, 10, 12)
        ));
        header.add(MinimalTheme.sectionLabel("Nodes"), BorderLayout.WEST);
        header.add(countLabel, BorderLayout.EAST);
        card.add(header, BorderLayout.NORTH);

        nodeList.setBackground(MinimalTheme.BG_SURFACE);
        nodeList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        nodeList.setCellRenderer(new NodeCellRenderer());
        nodeList.setFixedCellHeight(56);
        nodeList.setBorder(BorderFactory.createEmptyBorder());
        nodeList.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        nodeList.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                int idx = nodeList.locationToIndex(e.getPoint());
                if (idx >= 0 && idx < nodeListModel.size()) {
                    NodeEntry entry = nodeListModel.get(idx);
                    if (onNodeSelected != null) {
                        onNodeSelected.accept(entry.nodeId());
                    }
                }
            }
        });

        JPanel emptyState = new JPanel(new BorderLayout());
        emptyState.setBackground(MinimalTheme.BG_SURFACE);
        emptyState.setBorder(new EmptyBorder(24, 16, 24, 16));
        JLabel emptyLabel = new JLabel(
                "<html><div style='color:#6B7280;'>No agents connected.<br>"
                        + "<span style='color:#8A94A6;'>Listening on port "
                        + controller.config().port() + "</span></div></html>");
        emptyLabel.setFont(MinimalTheme.FONT_SMALL);
        emptyLabel.setVerticalAlignment(SwingConstants.TOP);
        emptyState.add(emptyLabel, BorderLayout.NORTH);

        nodesBody.setBackground(MinimalTheme.BG_SURFACE);
        nodesBody.add(emptyState, CARD_EMPTY);
        nodesBody.add(MinimalTheme.cleanScrollPane(nodeList, false), CARD_LIST);
        card.add(nodesBody, BorderLayout.CENTER);
        return card;
    }

    private JPanel buildEventsCard() {
        JPanel card = MinimalTheme.cardPanel();
        card.setLayout(new BorderLayout());

        JPanel header = new JPanel(new BorderLayout());
        header.setBackground(MinimalTheme.BG_SURFACE);
        header.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, MinimalTheme.BORDER),
                new EmptyBorder(8, 12, 8, 10)
        ));
        header.add(MinimalTheme.sectionLabel("Events"), BorderLayout.WEST);

        JButton clearBtn = MinimalTheme.subtleButton("Clear");
        clearBtn.setFont(MinimalTheme.FONT_SMALL);
        clearBtn.setBorder(new EmptyBorder(3, 8, 3, 8));
        clearBtn.addActionListener(e -> eventLogArea.setText(""));
        header.add(clearBtn, BorderLayout.EAST);
        card.add(header, BorderLayout.NORTH);

        eventLogArea.setEditable(false);
        eventLogArea.setFont(MinimalTheme.FONT_MONO_SMALL);
        eventLogArea.setForeground(MinimalTheme.TEXT_SECONDARY);
        eventLogArea.setBackground(MinimalTheme.BG_OUTPUT);
        eventLogArea.setLineWrap(true);
        eventLogArea.setWrapStyleWord(true);
        eventLogArea.setBorder(new EmptyBorder(8, 10, 8, 10));

        JScrollPane scroll = MinimalTheme.cleanScrollPane(eventLogArea, false);
        card.add(scroll, BorderLayout.CENTER);
        return card;
    }

    public void refreshNodes() {
        List<NodeEntry> nodes = controller.listNodes();
        String selectedId = nodeList.getSelectedValue() != null ? nodeList.getSelectedValue().nodeId() : null;

        nodeListModel.clear();
        int active = 0;
        int restoreIdx = -1;
        for (int i = 0; i < nodes.size(); i++) {
            NodeEntry entry = nodes.get(i);
            nodeListModel.addElement(entry);
            if (entry.status() == core.launcher.common.model.NodeStatus.ACTIVE) {
                active++;
            }
            if (entry.nodeId().equals(selectedId)) {
                restoreIdx = i;
            }
        }
        if (restoreIdx >= 0) {
            nodeList.setSelectedIndex(restoreIdx);
        }

        countLabel.setText(active + " / " + nodes.size() + " active");
        nodesCardLayout.show(nodesBody, nodes.isEmpty() ? CARD_EMPTY : CARD_LIST);
        nodeList.repaint();
    }

    public void appendEvent(String formattedLine) {
        if (eventLogArea.getDocument().getLength() > MAX_LOG_CHARS) {
            eventLogArea.setText("");
        }
        eventLogArea.append(formattedLine + "\n");
        eventLogArea.setCaretPosition(eventLogArea.getDocument().getLength());
    }

    private static final class NodeCellRenderer extends JPanel implements ListCellRenderer<NodeEntry> {

        private final JLabel idLabel = new JLabel();
        private final JLabel metaLabel = new JLabel();
        private final JLabel slotsLabel = MinimalTheme.mutedLabel("");
        private final JLabel hbLabel = new JLabel();

        NodeCellRenderer() {
            setLayout(new BorderLayout(8, 2));
            setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(0, 0, 1, 0, MinimalTheme.BORDER),
                    new EmptyBorder(8, 12, 8, 12)
            ));

            idLabel.setFont(MinimalTheme.FONT_UI_MEDIUM);
            idLabel.setForeground(MinimalTheme.TEXT_PRIMARY);
            idLabel.setIconTextGap(8);

            metaLabel.setFont(MinimalTheme.FONT_SMALL);
            metaLabel.setForeground(MinimalTheme.TEXT_MUTED);

            slotsLabel.setFont(MinimalTheme.FONT_SMALL);
            slotsLabel.setForeground(MinimalTheme.TEXT_SECONDARY);
            slotsLabel.setHorizontalAlignment(SwingConstants.RIGHT);

            hbLabel.setFont(MinimalTheme.FONT_SMALL);
            hbLabel.setForeground(MinimalTheme.TEXT_MUTED);
            hbLabel.setHorizontalAlignment(SwingConstants.RIGHT);

            JPanel left = new JPanel(new BorderLayout(0, 2));
            left.setOpaque(false);
            left.add(idLabel, BorderLayout.NORTH);
            left.add(metaLabel, BorderLayout.SOUTH);

            JPanel right = new JPanel(new BorderLayout(0, 2));
            right.setOpaque(false);
            right.add(slotsLabel, BorderLayout.NORTH);
            right.add(hbLabel, BorderLayout.SOUTH);

            add(left, BorderLayout.CENTER);
            add(right, BorderLayout.EAST);
        }

        @Override
        public Component getListCellRendererComponent(
                JList<? extends NodeEntry> list,
                NodeEntry entry,
                int index,
                boolean isSelected,
                boolean cellHasFocus
        ) {
            setBackground(isSelected ? MinimalTheme.BG_SELECTED : MinimalTheme.BG_SURFACE);

            NodeInfo info = entry.nodeInfo();
            idLabel.setIcon(MinimalTheme.statusDot(MinimalTheme.colorForNodeStatus(entry.status())));
            idLabel.setText(entry.nodeId());

            String osName = info.osName().replace(" (amd64)", "").replace(" (x86_64)", "");
            String osShort = TableFormatter.truncate(osName, 16);
            metaLabel.setText(osShort + " · " + info.ipAddress());

            int maxSlots = info.maxConcurrentTasks();
            int busy = Math.max(0, Math.min(maxSlots, maxSlots - entry.freeSlots()));
            String cpuStr = entry.systemCpuLoad() >= 0
                    ? String.format(Locale.ROOT, " · %.0f%%", entry.systemCpuLoad())
                    : "";
            slotsLabel.setText(busy + "/" + maxSlots + " slots" + cpuStr);

            String hbAge = TableFormatter.formatAge(entry.lastHeartbeatEpochMs(), System.currentTimeMillis());
            hbLabel.setText(entry.status().name().toLowerCase(Locale.ROOT) + " · " + hbAge);
            return this;
        }

        @Override
        public Dimension getPreferredSize() {
            return new Dimension(270, 56);
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g;
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            super.paintComponent(g);
        }
    }
}
