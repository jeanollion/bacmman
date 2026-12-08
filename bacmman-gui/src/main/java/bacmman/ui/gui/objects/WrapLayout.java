package bacmman.ui.gui.objects;

import javax.swing.*;
import java.awt.*;

/**
 * Flow layout whose preferred size accounts for wrapping: components go to the next line when the container is too narrow, and the container gets the height of all lines (a plain {@link FlowLayout} keeps the height of one line, hiding the wrapped components)
 */
public class WrapLayout extends FlowLayout {
    public WrapLayout(int align, int hgap, int vgap) {
        super(align, hgap, vgap);
    }

    @Override
    public Dimension preferredLayoutSize(Container target) {
        return layoutSize(target, true);
    }

    @Override
    public Dimension minimumLayoutSize(Container target) {
        return layoutSize(target, false);
    }

    @Override
    public void layoutContainer(Container target) {
        super.layoutContainer(target);
        Dimension pref = preferredLayoutSize(target);
        if (target.getWidth() > 0 && pref.height != target.getHeight()) SwingUtilities.invokeLater(target::revalidate); // number of lines changed with the width: the parent gives the new height
    }

    /**
     * @param preferred preferred size (lines filled up to the width of the container), otherwise minimum size (width of the widest component, so that the container can shrink down to it)
     */
    Dimension layoutSize(Container target, boolean preferred) {
        synchronized (target.getTreeLock()) {
            int targetWidth = target.getWidth();
            if (targetWidth == 0) targetWidth = Integer.MAX_VALUE; // not laid out yet: one line
            Insets insets = target.getInsets();
            int hgap = getHgap(), vgap = getVgap();
            int maxWidth = targetWidth - (insets.left + insets.right + hgap * 2);
            Dimension res = new Dimension(0, 0);
            int rowWidth = 0, rowHeight = 0, widest = 0;
            for (Component c : target.getComponents()) {
                if (!c.isVisible()) continue;
                Dimension d = preferred ? c.getPreferredSize() : c.getMinimumSize();
                widest = Math.max(widest, d.width);
                if (rowWidth > 0 && rowWidth + hgap + d.width > maxWidth) { // next line
                    res.width = Math.max(res.width, rowWidth);
                    res.height += rowHeight + vgap;
                    rowWidth = 0;
                    rowHeight = 0;
                }
                if (rowWidth > 0) rowWidth += hgap;
                rowWidth += d.width;
                rowHeight = Math.max(rowHeight, d.height);
            }
            res.width = Math.max(res.width, rowWidth);
            res.height += rowHeight;
            if (!preferred) res.width = widest;
            res.width += insets.left + insets.right + hgap * 2;
            res.height += insets.top + insets.bottom + vgap * 2;
            return res;
        }
    }
}
