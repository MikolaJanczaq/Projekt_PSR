package core.launcher.server.gui;

import core.launcher.common.model.NodeStatus;
import core.launcher.common.model.TaskStatus;

import javax.swing.BorderFactory;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollBar;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTextField;
import javax.swing.SwingConstants;
import javax.swing.UIManager;
import javax.swing.border.Border;
import javax.swing.border.EmptyBorder;
import javax.swing.plaf.basic.BasicComboBoxUI;
import javax.swing.plaf.basic.BasicScrollBarUI;
import javax.swing.plaf.basic.BasicSplitPaneDivider;
import javax.swing.plaf.basic.BasicSplitPaneUI;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Insets;
import java.awt.RenderingHints;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.Locale;

/**
 * Restrained, minimalist neutral light theme for the PSR Launcher desktop GUI.
 * Uses pure Java 21 Swing with hairline borders, clean typography, a single cobalt accent,
 * and semantic status dots instead of heavy chrome or gradients.
 */
public final class MinimalTheme {

    // Neutral surfaces
    public static final Color BG_CANVAS = new Color(0xF6F7F9);
    public static final Color BG_SURFACE = new Color(0xFFFFFF);
    public static final Color BG_SUBTLE = new Color(0xF1F3F6);
    public static final Color BG_HOVER = new Color(0xE9EDF3);
    public static final Color BG_SELECTED = new Color(0xEAF1FD);
    public static final Color BG_OUTPUT = new Color(0xFAFBFD);
    public static final Color BG_CHIP = new Color(0xF3F5F8);
    public static final Color BG_ERROR_TINT = new Color(0xFEF2F2);

    // Hairline borders
    public static final Color BORDER = new Color(0xE2E6EC);
    public static final Color BORDER_STRONG = new Color(0xCBD2DC);
    public static final Color BORDER_ERROR = new Color(0xFCA5A5);

    // Typography inks
    public static final Color TEXT_PRIMARY = new Color(0x111827);
    public static final Color TEXT_SECONDARY = new Color(0x525B6B);
    public static final Color TEXT_MUTED = new Color(0x8A94A6);

    // Single disciplined accent
    public static final Color ACCENT = new Color(0x1F5FE0);
    public static final Color ACCENT_HOVER = new Color(0x184EC0);
    public static final Color ACCENT_PRESSED = new Color(0x1441A1);

    // Semantic status inks
    public static final Color STATUS_OK = new Color(0x15803D);
    public static final Color STATUS_INFO = new Color(0x1F5FE0);
    public static final Color STATUS_WARN = new Color(0xB45309);
    public static final Color STATUS_ERROR = new Color(0xB91C1C);
    public static final Color STATUS_NEUTRAL = new Color(0x6B7280);

    // Typography (integer point sizes to avoid Windows FontMetrics clipping)
    public static final Font FONT_TITLE = resolveUiFont(Font.BOLD, 15);
    public static final Font FONT_SECTION = resolveUiFont(Font.BOLD, 11);
    public static final Font FONT_UI = resolveUiFont(Font.PLAIN, 13);
    public static final Font FONT_UI_MEDIUM = resolveUiFont(Font.BOLD, 12);
    public static final Font FONT_SMALL = resolveUiFont(Font.PLAIN, 12);
    public static final Font FONT_MONO = resolveMonoFont(Font.PLAIN, 13);
    public static final Font FONT_MONO_SMALL = resolveMonoFont(Font.PLAIN, 12);

    private MinimalTheme() {
    }

    public static void installLookAndFeel() {
        System.setProperty("awt.useSystemAAFontSettings", "on");
        System.setProperty("swing.aatext", "true");
        try {
            UIManager.setLookAndFeel(UIManager.getCrossPlatformLookAndFeelClassName());
        } catch (Exception ignored) {
        }
        UIManager.put("Panel.background", BG_CANVAS);
        UIManager.put("ScrollPane.background", BG_SURFACE);
        UIManager.put("Viewport.background", BG_SURFACE);
        UIManager.put("Table.background", BG_SURFACE);
        UIManager.put("Table.foreground", TEXT_PRIMARY);
        UIManager.put("Table.selectionBackground", BG_SELECTED);
        UIManager.put("Table.selectionForeground", TEXT_PRIMARY);
        UIManager.put("Table.gridColor", BORDER);
        UIManager.put("TableHeader.background", BG_SUBTLE);
        UIManager.put("TableHeader.foreground", TEXT_SECONDARY);
        UIManager.put("TableHeader.font", FONT_SECTION);
        UIManager.put("SplitPane.background", BG_CANVAS);
        UIManager.put("SplitPane.border", BorderFactory.createEmptyBorder());
        UIManager.put("Label.font", FONT_UI);
        UIManager.put("Label.foreground", TEXT_PRIMARY);
        UIManager.put("TextField.font", FONT_UI);
        UIManager.put("ComboBox.font", FONT_UI);
        UIManager.put("CheckBox.font", FONT_UI);
        UIManager.put("Button.font", FONT_UI);
        UIManager.put("TabbedPane.font", FONT_UI_MEDIUM);
        UIManager.put("ToolTip.background", TEXT_PRIMARY);
        UIManager.put("ToolTip.foreground", Color.WHITE);
        UIManager.put("ToolTip.font", FONT_SMALL);
        UIManager.put("ToolTip.border", new EmptyBorder(5, 8, 5, 8));
    }

    public static JLabel sectionLabel(String text) {
        JLabel label = new JLabel(text.toUpperCase(Locale.ROOT));
        label.setFont(FONT_SECTION);
        label.setForeground(TEXT_SECONDARY);
        return label;
    }

    public static JLabel mutedLabel(String text) {
        JLabel label = new JLabel(text);
        label.setFont(FONT_SMALL);
        label.setForeground(TEXT_SECONDARY);
        return label;
    }

    /**
     * Monospace label that adds a small width safety margin so antialiased monospace glyphs
     * never clip on Windows HiDPI or off-screen renders.
     */
    public static JLabel monoLabel(String text, Color foreground) {
        JLabel label = new JLabel(text) {
            @Override
            public Dimension getPreferredSize() {
                Dimension d = super.getPreferredSize();
                return new Dimension(d.width + Math.max(12, d.width / 5), d.height);
            }
        };
        label.setFont(FONT_MONO_SMALL);
        label.setForeground(foreground);
        return label;
    }

    public static JPanel cardPanel() {
        JPanel panel = new JPanel();
        panel.setBackground(BG_SURFACE);
        panel.setBorder(BorderFactory.createLineBorder(BORDER, 1));
        return panel;
    }

    public static JButton primaryButton(String text) {
        return new FlatButton(text, ACCENT, ACCENT_HOVER, ACCENT_PRESSED, Color.WHITE, null);
    }

    public static JButton secondaryButton(String text) {
        return new FlatButton(text, BG_SURFACE, BG_SUBTLE, BG_HOVER, TEXT_PRIMARY, BORDER_STRONG);
    }

    public static JButton subtleButton(String text) {
        return new FlatButton(text, BG_SUBTLE, BG_HOVER, BORDER, TEXT_PRIMARY, null);
    }

    public static JButton dangerButton(String text) {
        return new FlatButton(text, BG_SURFACE, BG_ERROR_TINT, new Color(0xFEE2E2), STATUS_ERROR, BORDER_ERROR);
    }

    public static JTextField textField(String placeholder, boolean monospace) {
        PlaceholderTextField field = new PlaceholderTextField(placeholder);
        field.setFont(monospace ? FONT_MONO : FONT_UI);
        field.setForeground(TEXT_PRIMARY);
        field.setCaretColor(TEXT_PRIMARY);
        field.setBackground(BG_SURFACE);
        field.setBorder(inputBorder());
        return field;
    }

    public static Border inputBorder() {
        return BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(BORDER_STRONG, 1),
                new EmptyBorder(6, 10, 6, 10)
        );
    }

    public static void styleCheckBox(JCheckBox checkBox) {
        checkBox.setOpaque(false);
        checkBox.setFont(FONT_UI);
        checkBox.setForeground(TEXT_PRIMARY);
        checkBox.setFocusPainted(false);
        checkBox.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
    }

    public static void styleComboBox(JComboBox<?> combo) {
        combo.setFont(FONT_UI);
        combo.setBackground(BG_SURFACE);
        combo.setForeground(TEXT_PRIMARY);
        combo.setUI(new FlatComboBoxUI());
        combo.setBorder(BorderFactory.createLineBorder(BORDER_STRONG, 1));
        combo.setPreferredSize(new Dimension(combo.getPreferredSize().width, 32));
        if (combo.isEditable() && combo.getEditor().getEditorComponent() instanceof JTextField editorField) {
            editorField.setFont(FONT_UI);
            editorField.setForeground(TEXT_PRIMARY);
            editorField.setBackground(BG_SURFACE);
            editorField.setBorder(new EmptyBorder(4, 8, 4, 4));
        }
    }

    public static JScrollPane cleanScrollPane(Component view, boolean withBorder) {
        JScrollPane scroll = new JScrollPane(view);
        scroll.setBackground(BG_SURFACE);
        scroll.getViewport().setBackground(view.getBackground());
        scroll.setBorder(withBorder
                ? BorderFactory.createLineBorder(BORDER, 1)
                : BorderFactory.createEmptyBorder());
        scroll.getVerticalScrollBar().setUI(new MinimalScrollBarUI());
        scroll.getHorizontalScrollBar().setUI(new MinimalScrollBarUI());
        scroll.getVerticalScrollBar().setUnitIncrement(16);
        scroll.getHorizontalScrollBar().setUnitIncrement(16);
        return scroll;
    }

    public static JSplitPane cleanSplitPane(int orientation, Component left, Component right, int dividerLocation) {
        JSplitPane split = new JSplitPane(orientation, true, left, right);
        split.setDividerLocation(dividerLocation);
        split.setDividerSize(6);
        split.setBorder(BorderFactory.createEmptyBorder());
        split.setBackground(BG_CANVAS);
        split.setUI(new BasicSplitPaneUI() {
            @Override
            public BasicSplitPaneDivider createDefaultDivider() {
                return new BasicSplitPaneDivider(this) {
                    @Override
                    public void paint(Graphics g) {
                        g.setColor(BG_CANVAS);
                        g.fillRect(0, 0, getWidth(), getHeight());
                    }
                };
            }
        });
        return split;
    }

    public static Color colorForNodeStatus(NodeStatus status) {
        if (status == null) {
            return STATUS_NEUTRAL;
        }
        return switch (status) {
            case ACTIVE -> STATUS_OK;
            case SUSPECTED -> STATUS_WARN;
            case OFFLINE -> STATUS_ERROR;
            case DISCONNECTED -> STATUS_NEUTRAL;
        };
    }

    public static Color colorForTaskStatus(TaskStatus status) {
        if (status == null) {
            return STATUS_NEUTRAL;
        }
        return switch (status) {
            case COMPLETED -> STATUS_OK;
            case RUNNING, DISPATCHED -> STATUS_INFO;
            case CREATED, QUEUED, TIMEOUT -> STATUS_WARN;
            case FAILED, REJECTED, LOST -> STATUS_ERROR;
            case CANCELLED -> STATUS_NEUTRAL;
        };
    }

    public static Icon statusDot(Color color) {
        return new StatusDotIcon(color, 7);
    }

    public static String formatBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        }
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private static Font resolveUiFont(int style, int size) {
        String[] candidates = {"Segoe UI", "Inter", "SF Pro Text", "SansSerif"};
        for (String name : candidates) {
            Font f = new Font(name, style, size);
            if (f.getFamily().equalsIgnoreCase(name)) {
                return f;
            }
        }
        return new Font(Font.SANS_SERIF, style, size);
    }

    private static Font resolveMonoFont(int style, int size) {
        String[] candidates = {"Consolas", "Cascadia Mono", "JetBrains Mono", "Monospaced"};
        for (String name : candidates) {
            Font f = new Font(name, style, size);
            if (f.getFamily().equalsIgnoreCase(name)) {
                return f;
            }
        }
        return new Font(Font.MONOSPACED, style, size);
    }

    /**
     * Custom flat rounded button with clean hover/press feedback and crisp antialiased text.
     */
    private static final class FlatButton extends JButton {
        private final Color baseBg;
        private final Color hoverBg;
        private final Color pressedBg;
        private final Color borderColor;
        private boolean hovered = false;

        FlatButton(String text, Color baseBg, Color hoverBg, Color pressedBg, Color fg, Color borderColor) {
            super(text);
            this.baseBg = baseBg;
            this.hoverBg = hoverBg;
            this.pressedBg = pressedBg;
            this.borderColor = borderColor;

            setFont(FONT_UI_MEDIUM);
            setForeground(fg);
            setOpaque(false);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setHorizontalAlignment(SwingConstants.CENTER);
            setMargin(new Insets(6, 14, 6, 14));
            setBorder(new EmptyBorder(6, 14, 6, 14));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));

            addMouseListener(new MouseAdapter() {
                @Override
                public void mouseEntered(MouseEvent e) {
                    hovered = true;
                    repaint();
                }

                @Override
                public void mouseExited(MouseEvent e) {
                    hovered = false;
                    repaint();
                }
            });
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

            Color fill;
            if (!isEnabled()) {
                fill = BG_SUBTLE;
            } else if (getModel().isPressed()) {
                fill = pressedBg;
            } else if (hovered) {
                fill = hoverBg;
            } else {
                fill = baseBg;
            }

            int arc = 6;
            g2.setColor(fill);
            g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, arc, arc);

            if (borderColor != null) {
                g2.setColor(isEnabled() ? borderColor : BORDER);
                g2.setStroke(new BasicStroke(1f));
                g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, arc, arc);
            }

            g2.setFont(getFont());
            FontMetrics fm = g2.getFontMetrics();
            String label = getText();
            int textX = (getWidth() - fm.stringWidth(label)) / 2;
            int textY = (getHeight() - fm.getHeight()) / 2 + fm.getAscent();
            g2.setColor(isEnabled() ? getForeground() : TEXT_MUTED);
            g2.drawString(label, textX, textY);
            g2.dispose();
        }
    }

    /**
     * Text field that paints a subtle placeholder when empty.
     */
    private static final class PlaceholderTextField extends JTextField {
        private final String placeholder;

        PlaceholderTextField(String placeholder) {
            this.placeholder = placeholder;
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            if (placeholder != null && !placeholder.isEmpty() && getText().isEmpty()) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                g2.setColor(TEXT_MUTED);
                g2.setFont(getFont());
                Insets insets = getInsets();
                FontMetrics fm = g2.getFontMetrics();
                int y = (getHeight() - fm.getHeight()) / 2 + fm.getAscent();
                g2.drawString(placeholder, insets.left + 1, y);
                g2.dispose();
            }
        }
    }

    private record StatusDotIcon(Color color, int diameter) implements Icon {
        @Override
        public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(color);
            g2.fillOval(x, y, diameter, diameter);
            g2.dispose();
        }

        @Override
        public int getIconWidth() {
            return diameter;
        }

        @Override
        public int getIconHeight() {
            return diameter;
        }
    }

    private static final class FlatComboBoxUI extends BasicComboBoxUI {
        @Override
        protected JButton createArrowButton() {
            JButton arrow = new JButton() {
                @Override
                protected void paintComponent(Graphics g) {
                    Graphics2D g2 = (Graphics2D) g.create();
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    g2.setColor(getModel().isRollover() ? BG_SUBTLE : BG_SURFACE);
                    g2.fillRect(0, 0, getWidth(), getHeight());
                    int cx = getWidth() / 2;
                    int cy = getHeight() / 2;
                    g2.setColor(TEXT_SECONDARY);
                    g2.setStroke(new BasicStroke(1.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                    g2.drawLine(cx - 4, cy - 2, cx, cy + 2);
                    g2.drawLine(cx, cy + 2, cx + 4, cy - 2);
                    g2.dispose();
                }
            };
            arrow.setBorder(BorderFactory.createEmptyBorder());
            arrow.setContentAreaFilled(false);
            arrow.setFocusPainted(false);
            arrow.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            return arrow;
        }

        @Override
        public void paintCurrentValueBackground(Graphics g, java.awt.Rectangle bounds, boolean hasFocus) {
            g.setColor(BG_SURFACE);
            g.fillRect(bounds.x, bounds.y, bounds.width, bounds.height);
        }
    }

    /**
     * Thin, quiet scrollbar without arrows or chunky 3D track chrome.
     */
    private static final class MinimalScrollBarUI extends BasicScrollBarUI {
        @Override
        protected void configureScrollBarColors() {
            this.thumbColor = new Color(0xCFD6E0);
            this.thumbHighlightColor = new Color(0xB4BECC);
            this.trackColor = BG_SURFACE;
        }

        @Override
        protected JButton createDecreaseButton(int orientation) {
            return zeroButton();
        }

        @Override
        protected JButton createIncreaseButton(int orientation) {
            return zeroButton();
        }

        @Override
        protected void paintTrack(Graphics g, JComponent c, java.awt.Rectangle trackBounds) {
            g.setColor(trackColor);
            g.fillRect(trackBounds.x, trackBounds.y, trackBounds.width, trackBounds.height);
        }

        @Override
        protected void paintThumb(Graphics g, JComponent c, java.awt.Rectangle thumbBounds) {
            if (thumbBounds.isEmpty() || !scrollbar.isEnabled()) {
                return;
            }
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(isThumbRollover() ? thumbHighlightColor : thumbColor);
            int pad = 2;
            g2.fillRoundRect(
                    thumbBounds.x + pad,
                    thumbBounds.y + pad,
                    Math.max(4, thumbBounds.width - pad * 2),
                    Math.max(4, thumbBounds.height - pad * 2),
                    6,
                    6
            );
            g2.dispose();
        }

        @Override
        public Dimension getPreferredSize(JComponent c) {
            return scrollbar.getOrientation() == JScrollBar.VERTICAL
                    ? new Dimension(10, 48)
                    : new Dimension(48, 10);
        }

        private static JButton zeroButton() {
            JButton btn = new JButton();
            btn.setPreferredSize(new Dimension(0, 0));
            btn.setMinimumSize(new Dimension(0, 0));
            btn.setMaximumSize(new Dimension(0, 0));
            return btn;
        }
    }
}
