package bacmman.ui.gui.objects;
import javax.swing.*;
import javax.swing.border.TitledBorder;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;

public class CollapsiblePanel extends JPanel {
    private JPanel contentPanel;
    private JLabel toggleLabel, titleLabel;
    private boolean isCollapsed;
    private final java.util.List<Runnable> toggleListeners = new java.util.ArrayList<>();

    public CollapsiblePanel(String title, JPanel content) {
        this(title, content, false);
    }

    /**
     * @param fill if true, the content fills the height given to this panel (header on top); otherwise the content keeps its preferred height
     */
    public CollapsiblePanel(String title, JPanel content, boolean fill) {
        setLayout(new BorderLayout());
        // Toggle label with arrow icon
        toggleLabel = new JLabel(createIcon(" ▼"));
        toggleLabel.setPreferredSize(new Dimension(20, 20));
        // Title label
        titleLabel = new JLabel(title);
        titleLabel.setFont(titleLabel.getFont().deriveFont(Font.BOLD));
        JPanel header = this;
        if (fill) {
            header = new JPanel(new BorderLayout());
            add(header, BorderLayout.NORTH);
        }
        header.add(toggleLabel, BorderLayout.WEST);
        header.add(titleLabel, BorderLayout.CENTER);

        // Content panel
        contentPanel = content;
        contentPanel.setBorder(BorderFactory.createTitledBorder(null, "", TitledBorder.DEFAULT_JUSTIFICATION, TitledBorder.DEFAULT_POSITION, null, null));
        contentPanel.setVisible(true); // Initially shown
        isCollapsed = false;
        add(contentPanel, fill ? BorderLayout.CENTER : BorderLayout.SOUTH);

        // Mouse listener to toggle the panel
        toggleLabel.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                toggle();
            }
        });
        titleLabel.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                toggle();
            }
        });
    }

    public void setTitle(String title) {
        titleLabel.setText(title);
    }

    public void toggle() {
        isCollapsed = !isCollapsed;
        contentPanel.setVisible(!isCollapsed);
        toggleLabel.setIcon(createIcon(isCollapsed ? " ▶" : " ▼"));
        toggleListeners.forEach(Runnable::run);
        revalidate();
        repaint();
    }

    public void setCollapsed(boolean collapsed) {
        if (collapsed != isCollapsed) toggle();
    }

    public boolean isCollapsed() {
        return isCollapsed;
    }

    /** @param listener called after each fold / unfold */
    public void addToggleListener(Runnable listener) {
        toggleListeners.add(listener);
    }

    // Helper method to create an icon from a string
    private Icon createIcon(String text) {
        return new Icon() {
            @Override
            public void paintIcon(Component c, Graphics g, int x, int y) {
                g.setColor(Color.BLACK);
                g.drawString(text, x, y + g.getFontMetrics().getAscent());
            }

            @Override
            public int getIconWidth() {
                return 20;
            }

            @Override
            public int getIconHeight() {
                return 20;
            }
        };
    }
}
