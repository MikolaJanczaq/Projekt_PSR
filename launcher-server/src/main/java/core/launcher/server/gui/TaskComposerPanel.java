package core.launcher.server.gui;

import core.launcher.server.registry.NodeEntry;
import core.launcher.server.tasks.TaskManager;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.DefaultComboBoxModel;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.TransferHandler;
import javax.swing.border.EmptyBorder;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.RenderingHints;
import java.awt.datatransfer.DataFlavor;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Compact, keyboard-friendly task composer card.
 * Supports target selection, command input, first-class multi-file attachment (file chooser
 * and drag-and-drop with removable chips and click-to-insert filename), and inline run options.
 */
public final class TaskComposerPanel extends JPanel {

    private final ServerGuiController controller;
    private final Consumer<String> onTaskSubmitted;

    private final DefaultComboBoxModel<String> targetModel = new DefaultComboBoxModel<>();
    private final JComboBox<String> targetCombo = new JComboBox<>(targetModel);
    private final JTextField commandField = MinimalTheme.textField("java PrimeWorker.java 1 1000000", true);
    private final JButton runButton = MinimalTheme.primaryButton("Run");

    private final Map<Path, Long> attachedFiles = new LinkedHashMap<>();
    private final JPanel chipsContainer = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
    private final JButton addFilesButton = MinimalTheme.secondaryButton("Add files");
    private final JButton clearFilesButton = MinimalTheme.subtleButton("Clear");

    private final JCheckBox shellCheckBox = new JCheckBox("Shell");
    private final JTextField timeoutField = MinimalTheme.textField("60s", true);
    private final JTextField workingDirField = MinimalTheme.textField("auto (staged workspace)", false);
    private final JTextField envField = MinimalTheme.textField("KEY=VALUE; KEY2=VALUE2", true);

    private final JLabel feedbackLabel = new JLabel();
    private File lastChooserDir = new File(System.getProperty("user.dir"));

    public TaskComposerPanel(ServerGuiController controller, Consumer<String> onTaskSubmitted) {
        this.controller = controller;
        this.onTaskSubmitted = onTaskSubmitted;

        setLayout(new BorderLayout());
        setBackground(MinimalTheme.BG_SURFACE);
        setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(MinimalTheme.BORDER, 1),
                new EmptyBorder(14, 16, 12, 16)
        ));

        JPanel content = new JPanel();
        content.setLayout(new BoxLayout(content, BoxLayout.Y_AXIS));
        content.setOpaque(false);

        content.add(buildPrimaryRow());
        content.add(Box.createVerticalStrut(10));
        content.add(buildAttachmentsRow());
        content.add(Box.createVerticalStrut(10));
        content.add(buildOptionsRow());
        content.add(buildFeedbackRow());

        add(content, BorderLayout.CENTER);

        installFileDropHandler(this);
        installFileDropHandler(chipsContainer);
        refreshTargets();
        rebuildFileChips();
    }

    private JPanel buildPrimaryRow() {
        JPanel row = new JPanel(new GridBagLayout());
        row.setOpaque(false);
        row.setAlignmentX(LEFT_ALIGNMENT);

        GridBagConstraints gbc = new GridBagConstraints();
        gbc.gridy = 0;
        gbc.fill = GridBagConstraints.VERTICAL;

        targetCombo.setEditable(true);
        MinimalTheme.styleComboBox(targetCombo);
        targetCombo.setPreferredSize(new Dimension(150, 34));
        targetCombo.setMinimumSize(new Dimension(130, 34));
        targetCombo.setToolTipText("Target node: auto, all, node-1, or node-1,node-2");

        gbc.gridx = 0;
        gbc.weightx = 0;
        gbc.insets = new Insets(0, 0, 0, 8);
        row.add(targetCombo, gbc);

        commandField.setPreferredSize(new Dimension(420, 34));
        commandField.addActionListener(e -> submitNow());

        gbc.gridx = 1;
        gbc.weightx = 1.0;
        gbc.fill = GridBagConstraints.BOTH;
        gbc.insets = new Insets(0, 0, 0, 8);
        row.add(commandField, gbc);

        runButton.setPreferredSize(new Dimension(88, 34));
        runButton.addActionListener(e -> submitNow());

        gbc.gridx = 2;
        gbc.weightx = 0;
        gbc.fill = GridBagConstraints.VERTICAL;
        gbc.insets = new Insets(0, 0, 0, 0);
        row.add(runButton, gbc);

        return row;
    }

    private JPanel buildAttachmentsRow() {
        JPanel wrapper = new JPanel(new BorderLayout(8, 0));
        wrapper.setOpaque(true);
        wrapper.setBackground(MinimalTheme.BG_OUTPUT);
        wrapper.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(MinimalTheme.BORDER, 1),
                new EmptyBorder(4, 8, 4, 8)
        ));
        wrapper.setAlignmentX(LEFT_ALIGNMENT);

        addFilesButton.setFont(MinimalTheme.FONT_SMALL);
        addFilesButton.setBorder(new EmptyBorder(5, 10, 5, 10));
        addFilesButton.setToolTipText("Attach local files (uploaded in chunks and cached on agents by SHA-256)");
        addFilesButton.addActionListener(e -> openFileChooser());

        JPanel leftControls = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 2));
        leftControls.setOpaque(false);
        leftControls.add(addFilesButton);
        wrapper.add(leftControls, BorderLayout.WEST);

        chipsContainer.setOpaque(false);
        wrapper.add(chipsContainer, BorderLayout.CENTER);

        clearFilesButton.setFont(MinimalTheme.FONT_SMALL);
        clearFilesButton.setBorder(new EmptyBorder(4, 8, 4, 8));
        clearFilesButton.addActionListener(e -> {
            attachedFiles.clear();
            rebuildFileChips();
        });
        JPanel rightControls = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 2));
        rightControls.setOpaque(false);
        rightControls.add(clearFilesButton);
        wrapper.add(rightControls, BorderLayout.EAST);

        return wrapper;
    }

    private JPanel buildOptionsRow() {
        JPanel row = new JPanel(new GridBagLayout());
        row.setOpaque(false);
        row.setAlignmentX(LEFT_ALIGNMENT);

        GridBagConstraints gbc = new GridBagConstraints();
        gbc.gridy = 0;
        gbc.anchor = GridBagConstraints.WEST;

        MinimalTheme.styleCheckBox(shellCheckBox);
        shellCheckBox.setToolTipText("Execute via OS shell (cmd /c on Windows, /bin/sh -c on Linux)");
        gbc.gridx = 0;
        gbc.weightx = 0;
        gbc.insets = new Insets(0, 0, 0, 14);
        row.add(shellCheckBox, gbc);

        gbc.gridx = 1;
        gbc.insets = new Insets(0, 0, 0, 6);
        row.add(MinimalTheme.mutedLabel("Timeout"), gbc);

        timeoutField.setPreferredSize(new Dimension(74, 28));
        timeoutField.setMinimumSize(new Dimension(64, 28));
        gbc.gridx = 2;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.insets = new Insets(0, 0, 0, 14);
        row.add(timeoutField, gbc);

        gbc.gridx = 3;
        gbc.fill = GridBagConstraints.NONE;
        gbc.insets = new Insets(0, 0, 0, 6);
        row.add(MinimalTheme.mutedLabel("Working dir"), gbc);

        workingDirField.setPreferredSize(new Dimension(170, 28));
        workingDirField.setMinimumSize(new Dimension(120, 28));
        gbc.gridx = 4;
        gbc.weightx = 0.45;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.insets = new Insets(0, 0, 0, 14);
        row.add(workingDirField, gbc);

        gbc.gridx = 5;
        gbc.weightx = 0;
        gbc.fill = GridBagConstraints.NONE;
        gbc.insets = new Insets(0, 0, 0, 6);
        row.add(MinimalTheme.mutedLabel("Env"), gbc);

        envField.setPreferredSize(new Dimension(180, 28));
        gbc.gridx = 6;
        gbc.weightx = 0.55;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.insets = new Insets(0, 0, 0, 0);
        row.add(envField, gbc);

        return row;
    }

    private JPanel buildFeedbackRow() {
        JPanel row = new JPanel(new BorderLayout());
        row.setOpaque(false);
        row.setAlignmentX(LEFT_ALIGNMENT);
        row.setBorder(new EmptyBorder(6, 0, 0, 0));

        feedbackLabel.setFont(MinimalTheme.FONT_SMALL);
        feedbackLabel.setVisible(false);
        row.add(feedbackLabel, BorderLayout.WEST);
        return row;
    }

    private void openFileChooser() {
        JFileChooser chooser = new JFileChooser(lastChooserDir);
        chooser.setDialogTitle("Select file(s) to attach");
        chooser.setMultiSelectionEnabled(true);
        chooser.setFileSelectionMode(JFileChooser.FILES_ONLY);
        int result = chooser.showOpenDialog(this);
        if (result == JFileChooser.APPROVE_OPTION) {
            File[] selected = chooser.getSelectedFiles();
            if (selected != null && selected.length > 0) {
                lastChooserDir = selected[0].getParentFile();
                List<Path> paths = new ArrayList<>(selected.length);
                for (File f : selected) {
                    paths.add(f.toPath());
                }
                addFiles(paths);
            }
        }
    }

    public void addFiles(List<Path> paths) {
        if (paths == null || paths.isEmpty()) {
            return;
        }
        for (Path raw : paths) {
            if (raw == null) {
                continue;
            }
            Path normalized = raw.toAbsolutePath().normalize();
            if (!Files.isRegularFile(normalized)) {
                showFeedback("Skipped non-regular file: " + normalized.getFileName(), true);
                continue;
            }
            try {
                long size = Files.size(normalized);
                attachedFiles.put(normalized, size);
            } catch (IOException ex) {
                showFeedback("Cannot read file " + normalized.getFileName() + ": " + ex.getMessage(), true);
            }
        }
        rebuildFileChips();
    }

    public void clearFiles() {
        attachedFiles.clear();
        rebuildFileChips();
    }

    public void setTarget(String target) {
        if (target != null && !target.isBlank()) {
            targetCombo.setSelectedItem(target);
        }
    }

    public void setCommand(String command) {
        commandField.setText(command != null ? command : "");
    }

    public void setUseShell(boolean useShell) {
        shellCheckBox.setSelected(useShell);
    }

    public void setTimeoutText(String timeout) {
        timeoutField.setText(timeout != null ? timeout : "");
    }

    public void refreshTargets() {
        Object current = targetCombo.getEditor().getItem();
        String currentText = current != null ? current.toString() : "auto";

        targetModel.removeAllElements();
        targetModel.addElement("auto");
        targetModel.addElement("all");
        for (NodeEntry node : controller.listNodes()) {
            targetModel.addElement(node.nodeId());
        }
        targetCombo.setSelectedItem(currentText.isBlank() ? "auto" : currentText);
    }

    public TaskManager.SubmissionOutcome submitNow() {
        Object targetObj = targetCombo.getEditor().getItem();
        String target = targetObj != null ? targetObj.toString().trim() : "auto";
        String cmd = commandField.getText();
        boolean useShell = shellCheckBox.isSelected();
        String timeout = timeoutField.getText();
        String workingDir = workingDirField.getText();
        String env = envField.getText();
        List<Path> files = new ArrayList<>(attachedFiles.keySet());

        TaskManager.SubmissionOutcome outcome = controller.submitTask(
                target, cmd, useShell, timeout, workingDir, env, files
        );

        if (!outcome.accepted()) {
            showFeedback(outcome.errorMessage(), true);
            return outcome;
        }

        String firstTaskId = outcome.tasks().isEmpty() ? null : outcome.tasks().get(0).taskId();
        String msg;
        if (outcome.jobId() != null) {
            msg = "Submitted " + outcome.jobId() + " (" + outcome.tasks().size() + " tasks)";
        } else if (firstTaskId != null) {
            msg = "Submitted " + firstTaskId + " to " + outcome.tasks().get(0).nodeId();
        } else {
            msg = "Submitted";
        }
        if (!files.isEmpty()) {
            msg += " · " + files.size() + (files.size() == 1 ? " file attached" : " files attached");
        }
        showFeedback(msg, false);

        if (onTaskSubmitted != null && firstTaskId != null) {
            onTaskSubmitted.accept(firstTaskId);
        }
        return outcome;
    }

    private void showFeedback(String message, boolean isError) {
        feedbackLabel.setText(message);
        feedbackLabel.setForeground(isError ? MinimalTheme.STATUS_ERROR : MinimalTheme.STATUS_OK);
        feedbackLabel.setVisible(message != null && !message.isBlank());
        revalidate();
        repaint();
    }

    private void rebuildFileChips() {
        chipsContainer.removeAll();
        if (attachedFiles.isEmpty()) {
            JLabel hint = new JLabel("Drop files here or click Add files — chunked upload with SHA-256 cache");
            hint.setFont(MinimalTheme.FONT_SMALL);
            hint.setForeground(MinimalTheme.TEXT_MUTED);
            hint.setBorder(new EmptyBorder(4, 4, 4, 4));
            chipsContainer.add(hint);
            clearFilesButton.setVisible(false);
        } else {
            for (Map.Entry<Path, Long> entry : attachedFiles.entrySet()) {
                chipsContainer.add(new FileChip(entry.getKey(), entry.getValue()));
            }
            clearFilesButton.setVisible(true);
        }
        chipsContainer.revalidate();
        chipsContainer.repaint();
        revalidate();
    }

    private void insertFileNameIntoCommand(String fileName) {
        String existing = commandField.getText();
        String insertToken = fileName.contains(" ") ? "\"" + fileName + "\"" : fileName;
        if (existing.isEmpty()) {
            commandField.setText(insertToken);
        } else if (existing.endsWith(" ")) {
            commandField.setText(existing + insertToken);
        } else {
            commandField.setText(existing + " " + insertToken);
        }
        commandField.requestFocusInWindow();
    }

    private void installFileDropHandler(JPanel target) {
        target.setTransferHandler(new TransferHandler() {
            @Override
            public boolean canImport(TransferSupport support) {
                return support.isDataFlavorSupported(DataFlavor.javaFileListFlavor);
            }

            @Override
            @SuppressWarnings("unchecked")
            public boolean importData(TransferSupport support) {
                if (!canImport(support)) {
                    return false;
                }
                try {
                    List<File> dropped = (List<File>) support.getTransferable()
                            .getTransferData(DataFlavor.javaFileListFlavor);
                    List<Path> paths = new ArrayList<>(dropped.size());
                    for (File f : dropped) {
                        paths.add(f.toPath());
                    }
                    addFiles(paths);
                    return true;
                } catch (Exception ex) {
                    showFeedback("Failed to attach dropped files: " + ex.getMessage(), true);
                    return false;
                }
            }
        });
    }

    /**
     * Minimal removable file attachment chip. Clicking the label inserts the filename into the command input.
     */
    private final class FileChip extends JPanel {
        FileChip(Path path, long sizeBytes) {
            setLayout(new FlowLayout(FlowLayout.LEFT, 6, 2));
            setOpaque(false);
            setBorder(new EmptyBorder(1, 6, 1, 4));

            String fileName = path.getFileName().toString();
            setToolTipText(path.toString() + " (" + MinimalTheme.formatBytes(sizeBytes) + ") — click name to insert into command");

            JLabel nameLabel = MinimalTheme.monoLabel(fileName, MinimalTheme.TEXT_PRIMARY);
            nameLabel.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            nameLabel.addMouseListener(new MouseAdapter() {
                @Override
                public void mouseClicked(MouseEvent e) {
                    insertFileNameIntoCommand(fileName);
                }
            });

            JLabel sizeLabel = new JLabel(MinimalTheme.formatBytes(sizeBytes));
            sizeLabel.setFont(MinimalTheme.FONT_SMALL);
            sizeLabel.setForeground(MinimalTheme.TEXT_MUTED);

            JLabel removeLabel = new JLabel("×");
            removeLabel.setFont(MinimalTheme.FONT_UI_MEDIUM);
            removeLabel.setForeground(MinimalTheme.TEXT_SECONDARY);
            removeLabel.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            removeLabel.setBorder(new EmptyBorder(0, 2, 0, 2));
            removeLabel.setToolTipText("Remove attachment");
            removeLabel.addMouseListener(new MouseAdapter() {
                @Override
                public void mouseEntered(MouseEvent e) {
                    removeLabel.setForeground(MinimalTheme.STATUS_ERROR);
                }

                @Override
                public void mouseExited(MouseEvent e) {
                    removeLabel.setForeground(MinimalTheme.TEXT_SECONDARY);
                }

                @Override
                public void mouseClicked(MouseEvent e) {
                    attachedFiles.remove(path);
                    rebuildFileChips();
                }
            });

            add(nameLabel);
            add(sizeLabel);
            add(removeLabel);
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(MinimalTheme.BG_CHIP);
            g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 10, 10);
            g2.setColor(MinimalTheme.BORDER_STRONG);
            g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 10, 10);
            g2.dispose();
            super.paintComponent(g);
        }
    }
}
