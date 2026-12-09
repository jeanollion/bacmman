package bacmman.ui.gui;

import bacmman.configuration.experiment.ConfigurationMapping;
import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.MeasurementList;
import bacmman.configuration.parameters.Parameter;
import bacmman.plugins.Hint;
import bacmman.utils.IndexMapping;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.*;
import java.awt.*;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

/**
 * Edition of {@link IndexMapping}s: for each key, a choice among the candidates (or none).
 * Can be embedded in a dialog ({@link #addChangeListener(Runnable)}, {@link #errors()}), or displayed with {@link #showDialog(Component, String, String, List, String)}
 */
public class MappingPanel extends JPanel {
    static final Logger logger = LoggerFactory.getLogger(MappingPanel.class);
    public static final String NONE = "(none)", CHOOSE = "(choose)";
    static final int MIN_WIDTH = 450, MIN_HEIGHT = 400;
    final List<IndexMapping> mappings;
    final List<Runnable> listeners = new ArrayList<>();

    public MappingPanel(List<IndexMapping> mappings) {
        super(new GridBagLayout());
        this.mappings = mappings;
        GridBagConstraints g = new GridBagConstraints();
        g.insets = new Insets(2, 4, 2, 4);
        g.fill = GridBagConstraints.HORIZONTAL;
        g.anchor = GridBagConstraints.WEST;
        g.gridy = 0;
        for (IndexMapping c : mappings) {
            if (c.isEmpty()) continue;
            g.gridx = 0;
            g.gridwidth = 3;
            add(new JLabel("<html><b>" + c.title + "</b></html>"), g);
            g.gridy++;
            if (c.getNote() != null) {
                add(new JLabel("<html><i>" + c.getNote() + "</i></html>"), g);
                g.gridy++;
            }
            g.gridwidth = 1;
            String[] items = new String[c.getCandidates().size() + 1];
            items[0] = c.isAllowNone() ? NONE : CHOOSE;
            for (int i = 0; i < c.getCandidates().size(); ++i) items[i + 1] = c.getCandidates().get(i);
            for (int r : c.getRows()) {
                JComboBox<String> combo = new JComboBox<>(items);
                Integer m = c.get(r);
                combo.setSelectedIndex(m == null || m >= c.getCandidates().size() ? 0 : m + 1);
                combo.addActionListener(e -> {
                    c.set(r, combo.getSelectedIndex() <= 0 ? null : combo.getSelectedIndex() - 1);
                    fireChange();
                });
                JLabel label = new JLabel(c.getLabel(r));
                String hint = c.getHint(r);
                if (hint != null) {
                    label.setToolTipText(Hint.formatHint(hint));
                    combo.setToolTipText(Hint.formatHint(hint));
                }
                g.gridx = 0;
                g.weightx = 0;
                add(label, g);
                g.gridx = 1;
                add(new JLabel(c.getArrow()), g);
                g.gridx = 2;
                g.weightx = 1;
                add(combo, g);
                g.gridy++;
            }
        }
    }

    public List<IndexMapping> getMappings() {
        return mappings;
    }

    /**
     * @param listener called each time a mapping is modified
     */
    public MappingPanel addChangeListener(Runnable listener) {
        listeners.add(listener);
        return this;
    }

    void fireChange() {
        listeners.forEach(Runnable::run);
    }

    /**
     * @return errors of all mappings, empty if valid
     */
    public List<String> errors() {
        List<String> res = new ArrayList<>();
        for (IndexMapping c : mappings) res.addAll(c.errors());
        return res;
    }

    /**
     * Mapping of the object classes and channels used by {@param sources} (parameters of another configuration) to those of {@param target}, to be applied to the copies with {@link ConfigurationMapping.CopyMapping#apply(List, List)}.
     * Object classes are those selected by the {@link bacmman.configuration.parameters.ObjectClassParameterAbstract} contained in {@param sources}, channels those selected by the {@link bacmman.configuration.parameters.ChannelImageParameter}.
     * If {@param ui} is not null, the user reviews the mapping each time {@param sources} select object classes or channels (default: same name, or same index without names). For a measurement block, the user can choose to remove the measurements that select an object class / channel without mapping.
     * If {@param ui} is null, the default mapping is applied when all object classes / channels are matched by name, otherwise indices are kept
     * @param what what is copied, for the dialog (see {@link ConfigurationMapping#describe(Parameter)})
     * @return the mapping (possibly empty: indices are kept), null if the user cancelled
     */
    public static ConfigurationMapping.CopyMapping forCopy(Component ui, Collection<? extends Parameter> sources, Experiment target, String what) {
        return forCopy(ui, sources, target, what, null);
    }

    /**
     * @param memory last choices of the user for copies between the same configurations: proposed instead of the default mapping, and updated with the new choices. null: none
     * @see #forCopy(Component, Collection, Experiment, String)
     */
    public static ConfigurationMapping.CopyMapping forCopy(Component ui, Collection<? extends Parameter> sources, Experiment target, String what, ConfigurationMapping.MappingMemory memory) {
        ConfigurationMapping.CopyMapping res = ConfigurationMapping.forCopy(sources, target);
        if (res.isEmpty()) return res;
        if (ui == null || GraphicsEnvironment.isHeadless()) {
            if (ConfigurationMapping.isIdentity(res.mappings)) return res;
            if (ConfigurationMapping.matchedByName(res.mappings)) {
                logger.info("Copy of {}: object classes / channels converted (same name, or same index without name): {}", what, res);
                return res;
            }
            logger.warn("Copy of {}: object classes / channels differ and could not all be matched by name: indices are kept ({})", what, res);
            return ConfigurationMapping.CopyMapping.none();
        }
        for (IndexMapping c : res.mappings) {
            String prefix = ConfigurationMapping.OBJECT_CLASSES.equals(c.title) ? ConfigurationMapping.OBJECT_CLASS_PLACEHOLDER : ConfigurationMapping.CHANNEL_PLACEHOLDER;
            boolean unnamedSource = c.getRows().stream().anyMatch(r -> c.getKeys().get(r).equals(prefix + r));
            boolean unnamedTarget = IndexMapping.placeholders(c.getCandidates(), prefix);
            if (unnamedSource || unnamedTarget) c.setNote((unnamedSource ? "The copied configuration" : "The destination configuration") + " has no " + c.title.toLowerCase() + " names: default mapping by index");
        }
        if (memory != null) memory.restore(res);
        boolean measurementBlock = sources.size() == 1 && sources.iterator().next() instanceof MeasurementList;
        JCheckBox remove = null;
        if (measurementBlock) {
            remove = new JCheckBox("Remove the measurements that select an object class / channel without mapping");
            remove.setSelected(res.isRemoveUnmapped());
            remove.setToolTipText(Hint.formatHint("If checked, the measurements of the copied block that use an object class or a channel mapped to <em>(none)</em> are not copied. Otherwise they are copied without selection for this object class / channel (they are invalid until it is chosen)"));
        }
        String message = "Copy of " + what + ": choose the object class / channel of the destination configuration to which each one selected in the copied configuration is mapped (by default: same name).<br>"
                + (measurementBlock ? "Measurements whose object class / channel has no mapping are removed or left without selection (see option below)." : "Parameters whose object class / channel has no mapping are left without selection.");
        if (!showDialog(ui, "Mapping of object classes and channels", message, res.mappings, "Copy", remove)) return null;
        if (remove != null) res.setRemoveUnmapped(remove.isSelected());
        if (memory != null) memory.store(res);
        return res;
    }

    /**
     * Modal dialog to review / edit {@param mappings}. OK is enabled when they have no error
     * @param message displayed above the mappings (html allowed), null: none
     * @param okText text of the OK button
     * @return true if validated (the mappings hold the user choices), false if cancelled
     */
    public static boolean showDialog(Component parent, String title, String message, List<IndexMapping> mappings, String okText) {
        return showDialog(parent, title, message, mappings, okText, null);
    }

    /**
     * @param options displayed below the mappings (e.g. options of the copy), null: none
     * @see #showDialog(Component, String, String, List, String)
     */
    public static boolean showDialog(Component parent, String title, String message, List<IndexMapping> mappings, String okText, JComponent options) {
        Window owner = parent == null ? null : (parent instanceof Window ? (Window) parent : SwingUtilities.getWindowAncestor(parent));
        JDialog dialog = new JDialog(owner, title, Dialog.ModalityType.APPLICATION_MODAL);
        JPanel content = new JPanel(new BorderLayout(4, 4));
        content.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        if (message != null) content.add(new JLabel("<html>" + message.replace("<html>", "").replace("</html>", "") + "</html>"), BorderLayout.NORTH);
        MappingPanel panel = new MappingPanel(mappings);
        JScrollPane scroll = new JScrollPane(panel);
        scroll.setBorder(BorderFactory.createEmptyBorder());
        content.add(scroll, BorderLayout.CENTER);
        JLabel status = new JLabel(" ");
        status.setForeground(Color.red.darker());
        JButton ok = new JButton(okText == null ? "OK" : okText), cancel = new JButton("Cancel");
        JPanel south = new JPanel(new BorderLayout());
        if (options != null) south.add(options, BorderLayout.NORTH);
        south.add(status, BorderLayout.CENTER);
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        buttons.add(ok);
        buttons.add(cancel);
        south.add(buttons, BorderLayout.SOUTH);
        content.add(south, BorderLayout.SOUTH);
        Runnable validate = () -> {
            List<String> errors = panel.errors();
            status.setText(errors.isEmpty() ? " " : "<html>" + String.join("<br>", errors) + "</html>");
            ok.setEnabled(errors.isEmpty());
            dialog.pack();
        };
        panel.addChangeListener(validate);
        boolean[] accepted = new boolean[1];
        ok.addActionListener(e -> {
            accepted[0] = true;
            dialog.dispose();
        });
        cancel.addActionListener(e -> dialog.dispose());
        dialog.setContentPane(content);
        dialog.getRootPane().setDefaultButton(ok);
        validate.run();
        dialog.setMinimumSize(new Dimension(MIN_WIDTH, MIN_HEIGHT)); // also when the dialog is packed again
        Dimension d = dialog.getPreferredSize();
        dialog.setSize(new Dimension(Math.max(MIN_WIDTH, Math.min(d.width, 900)), Math.max(MIN_HEIGHT, Math.min(d.height, 700))));
        dialog.setLocationRelativeTo(parent);
        dialog.setVisible(true);
        return accepted[0];
    }
}
