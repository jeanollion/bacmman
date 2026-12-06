package bacmman.ui.gui;

import bacmman.ui.gui.objects.CollapsiblePanel;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.ProcessingChain;
import bacmman.configuration.parameters.*;
import bacmman.core.Core;
import bacmman.core.remote.RemoteHost;
import bacmman.core.remote.RemoteHosts;
import bacmman.core.remote.RemoteInstaller;
import bacmman.data_structure.Selection;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.plugins.OptimizationProblem;
import bacmman.plugins.ParameterSearch;
import bacmman.processing.optimization.*;
import bacmman.ui.GUI;
import bacmman.ui.gui.configuration.ConfigurationTreeGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.*;
import javax.swing.table.AbstractTableModel;
import java.awt.*;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.List;
import java.util.*;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Parameter Tuning tab: optimization of the processing parameters of an object class on curated data, in the background (locally or on a remote host over ssh), and library of the runs of the dataset (apply / revert).
 * Settings (problem type, search, budget, parameter selection and ranges) are stored in the processing chain of the object class ({@link OptimizationSettings}), so they are saved with the configuration.
 */
public class ParameterTuningPanel {
    static final Logger logger = LoggerFactory.getLogger(ParameterTuningPanel.class);
    static final String LOCAL = "Local";
    final JPanel mainPanel = new JPanel(new BorderLayout());
    final JComboBox<String> objectClass = new JComboBox<>();
    // settings
    /** settings of one stage of the optimization (segmentation, tracking, or joint) */
    static class StageParameters {
        PluginParameter problem;
        PluginParameter<ParameterSearch> search;
        BoundedNumberParameter evaluations;
    }
    final Map<OptimizationHint.STAGE, StageParameters> stageParameters = new EnumMap<>(OptimizationHint.STAGE.class);
    final JComboBox<String> stageChoice = new JComboBox<>();
    static final String STAGE_SEG = "Segmentation stage", STAGE_TRACK = "Tracking stage", STAGE_BOTH = "Segmentation then tracking", STAGE_JOINT = "Joint segmentation and tracking";
    final JComboBox<String> executor = new JComboBox<>(new String[]{LOCAL});
    BooleanParameter cache = cacheParameter(true);
    GroupParameter settingsRoot;
    ConfigurationTreeGenerator settingsTree;
    final JScrollPane settingsScroll = new JScrollPane();
    boolean updatingSettings;
    // parameters
    final ParameterTableModel parameterModel = new ParameterTableModel();
    final FitTableModel fitModel = new FitTableModel();
    final JTable fitTable = new JTable(fitModel) {
        @Override
        public String getToolTipText(java.awt.event.MouseEvent e) {
            int r = rowAtPoint(e.getPoint());
            if (r < 0 || r >= fitModel.fits.size()) return null;
            OptimizationSettings.Fit f = fitModel.fits.get(r);
            return "<html><b>" + String.join(" / ", f.path) + "</b><br>" + (f.status == null ? "fitted for the current settings" : f.status) + "</html>";
        }
    };
    final JTable parameterTable = new JTable(parameterModel) {
        @Override
        public javax.swing.table.TableCellEditor getCellEditor(int row, int column) {
            if (column == 3 && parameterModel.res(row) != null) {
                ParameterSpec s = parameterModel.res(row).spec;
                ProcessingChain pc = chain();
                if (pc != null && s.isActive(pc) && s.isChoice(pc)) return new DefaultCellEditor(new JComboBox<>(s.getChoices(pc).toArray(new String[0]))); // value among the selected choices
            }
            return super.getCellEditor(row, column);
        }

        @Override
        public Component prepareRenderer(javax.swing.table.TableCellRenderer renderer, int row, int column) {
            if (parameterModel.res(row) == null && row < parameterModel.items.size()) { // plugin header row: label over the whole row
                JLabel l = new JLabel(column == 1 ? "<html><b>" + parameterModel.items.get(row) + "</b></html>" : "");
                l.setOpaque(true);
                l.setBackground(new Color(225, 230, 240));
                return l;
            }
            return super.prepareRenderer(renderer, row, column);
        }

        @Override
        public String getToolTipText(java.awt.event.MouseEvent e) {
            int row = rowAtPoint(e.getPoint());
            if (parameterModel.res(row) == null) return row >= 0 && row < parameterModel.items.size() ? "<html>Plugin <b>" + parameterModel.items.get(row) + "</b><br>" + parameterModel.headerPaths.getOrDefault(row, "") + "</html>" : null;
            return parameterHint(parameterModel.res(row));
        }
    };
    final JLabel staleLabel = new JLabel();
    // curated sets
    final CuratedSetTableModel setModel = new CuratedSetTableModel();
    final JTable setTable = new JTable(setModel);
    // run
    final JButton run = new JButton("Run"), pause = new JButton("Pause"), cancel = new JButton("Cancel"), addTask = new JButton("Add to task list");
    final JLabel status = new JLabel("idle");
    final ScorePlot plot = new ScorePlot();
    OptimizationJob job;
    Future<OptimizationRun> future;
    SshOptimizationExecutor.RemoteRun remoteRun;
    final OptimizationExecutor.Local localExecutor = new OptimizationExecutor.Local();
    // human in the loop
    final JCheckBox hitl = new JCheckBox("HITL mode");
    final JComboBox<String> frameAction = new JComboBox<>(new String[]{"Seg. + track", "Segment", "Track"});
    final JSpinner windowSize = new JSpinner(new SpinnerNumberModel(10, 1, 100000, 1)), contextFrames = new JSpinner(new SpinnerNumberModel(1, 0, 1000, 1));
    final JButton nextFrames = new JButton("Start"), stopFrames = new JButton("Stop");
    final JLabel nextFramesStatus = new JLabel();
    // annotation review
    final JButton review = new JButton("Review annotations");
    final JComboBox<String> reviewMode = new JComboBox<>(new String[]{"Current model", "Cross-validated"});
    final JSpinner reviewFolds = new JSpinner(new SpinnerNumberModel(0, 0, 100, 1)), reviewThreshold = new JSpinner(new SpinnerNumberModel(0.2, 0.01, 0.5, 0.05));
    final JCheckBox reviewMissed = new JCheckBox("missed objects");
    final JLabel reviewStatus = new JLabel();
    volatile Thread reviewThread;
    NextFramesProcessing nextFramesProcessing;
    /** best score copied to the processing chain, by stage (HITL mode) */
    final Map<String, Double> copiedBest = new HashMap<>();
    bacmman.processing.optimization.ProcessingOptimizer.Progress pendingBest;
    final javax.swing.Timer copyTimer = new javax.swing.Timer(2000, e -> copyPendingBest());
    final javax.swing.Timer restartTimer = new javax.swing.Timer(10000, e -> restartHITL());
    boolean restartPending, hitlRunStarted;
    /** reason of the pending restart of the HITL optimization (logged) */
    String restartReason = "curated data changed";
    /** configuration of the running optimization (object class, copy of its processing chain, updated by the HITL copies): changes made by the user during the run are detected by comparison */
    int runObjectClass = -1;
    Object runReference;
    boolean configurationWarned;
    final javax.swing.Timer configurationTimer = new javax.swing.Timer(2000, e -> checkConfiguration());
    bacmman.data_structure.SelectionTracker.Listener curationListener;
    // library
    final JPanel libraryContainer = new JPanel(new BorderLayout());
    bacmman.ui.gui.configurationIO.ConfigurationLibrary configurationLibrary;

    public ParameterTuningPanel() {
        objectClass.setToolTipText("Object class whose processing parameters are optimized");
        executor.setToolTipText("Local: background thread of this application. A remote host (see Hosts…): the job runs over ssh on that host and survives this application");
        JButton hosts = new JButton("Hosts…");
        hosts.setToolTipText("Remote hosts (ssh): add, edit, install bacmman, check");
        hosts.addActionListener(e -> editHosts());
        objectClass.addActionListener(e -> loadObjectClass());

        // left: settings + parameters + curated sets
        JPanel left = new JPanel(new BorderLayout());
        left.setPreferredSize(new Dimension(640, 600));
        settingsScroll.setMinimumSize(new Dimension(200, 60));
        JPanel selectors = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        selectors.add(new JLabel("Object class:"));
        selectors.add(objectClass);
        selectors.add(new JLabel("Optimize:"));
        selectors.add(stageChoice);
        left.add(selectors, BorderLayout.NORTH);
        JPanel params = new JPanel(new BorderLayout());
        parameterTable.setAutoCreateRowSorter(false);
        parameterTable.getTableHeader().setToolTipText("<html><em>Opt.</em>: optimized. <em>Value</em>: current value in the processing chain (editable). <em>Min / Max / Log</em>: range of the search.<br><em>Choices</em>: choices tried for a choice parameter (double-click to edit). Hover a row for the help of the parameter</html>");
        parameterTable.getColumnModel().getColumn(0).setMaxWidth(40);
        parameterTable.getColumnModel().getColumn(1).setPreferredWidth(300);
        parameterTable.getColumnModel().getColumn(2).setPreferredWidth(90);
        for (int c = 3; c <= 5; ++c) parameterTable.getColumnModel().getColumn(c).setPreferredWidth(60);
        parameterTable.getColumnModel().getColumn(6).setMaxWidth(40);
        JScrollPane parameterScroll = new JScrollPane(parameterTable);
        parameterScroll.setMinimumSize(new Dimension(200, 90));
        fitTable.getColumnModel().getColumn(0).setMaxWidth(40);
        fitTable.getColumnModel().getColumn(1).setPreferredWidth(300);
        fitTable.getColumnModel().getColumn(2).setPreferredWidth(200);
        fitTable.getTableHeader().setToolTipText("<html>Models stored in the processing chain that are <b>fitted</b> on the curated data (not tuned): selected models are fitted first, before the parameters are optimized,<br>then they are used by the optimization of the parameters. The object model is fitted before the link model (link features may use the object model).<br>A run with only models selected fits them and ends. By default, a model is selected if it is not fitted for the current settings</html>");
        JScrollPane fitScroll = new JScrollPane(fitTable);
        fitScroll.setPreferredSize(new Dimension(380, 80));
        fitScroll.setMinimumSize(new Dimension(200, 70));
        JSplitPane fitParams = new JSplitPane(JSplitPane.VERTICAL_SPLIT, titled(fitScroll, "Fitted models (fitted first)"), parameterScroll);
        fitParams.setResizeWeight(0.2);
        fitParams.setContinuousLayout(true);
        params.add(fitParams, BorderLayout.CENTER);
        JPanel paramButtons = new JPanel(new FlowLayout(FlowLayout.LEFT));
        JButton prune = new JButton("Prune stale entries");
        prune.setToolTipText("<html>Removes the optimization settings of parameters that do not exist anymore in the processing chain<br>(e.g. after a change of plugin), and of plugins whose optimization parameters are not used anymore</html>");
        prune.addActionListener(e -> {
            ProcessingChain pc = chain();
            if (pc == null) return;
            int n = pc.getOptimizationSettings().prune(pc);
            log("removed " + n + " stale optimization entries");
            refreshParameters();
        });
        JButton resetEntry = new JButton("Reset selected to hint");
        resetEntry.setToolTipText("<html>Removes the user settings (selection, range, log scale, choices) of the selected rows:<br>the hints of the plugins apply again</html>");
        resetEntry.addActionListener(e -> {
            ProcessingChain pc = chain();
            if (pc == null) return;
            for (int r : parameterTable.getSelectedRows()) if (parameterModel.res(r) != null) pc.getOptimizationSettings().removeEntry(parameterModel.res(r).spec.getPath());
            refreshParameters();
        });
        paramButtons.add(prune);
        paramButtons.add(resetEntry);
        paramButtons.add(staleLabel);
        params.add(paramButtons, BorderLayout.SOUTH);
        JPanel sets = new JPanel(new BorderLayout());
        JScrollPane setScroll = new JScrollPane(setTable);
        setScroll.setMinimumSize(new Dimension(200, 60));
        sets.add(setScroll, BorderLayout.CENTER);
        JPanel setButtons = new JPanel(new FlowLayout(FlowLayout.LEFT));
        JButton addSel = new JButton("Selection…"), addPos = new JButton("Positions…"), addOther = new JButton("Other dataset…"), removeSet = new JButton("Remove");
        addSel.setToolTipText("<html>Adds a selection of the dataset as curated data: whole parent tracks (e.g. microchannels / bacteria)<br>or objects of a class containing the curated objects. Their objects and links are considered ground truth</html>");
        addPos.setToolTipText("Adds positions of the dataset whose objects are all curated");
        addOther.setToolTipText("<html>Adds curated data from another dataset (additional training set): a selection or all positions.<br>Object classes of the other dataset are mapped to those of this dataset, and the curated tracks are extracted<br>(objects, links and images of the curated frames only) to a small dataset in Optimization/training_sets</html>");
        removeSet.setToolTipText("Removes the selected curated data from the list (nothing is deleted)");
        setTable.setToolTipText("<html>Curated data. <em>Use</em>: stage(s) that use it (segmentation, tracking, both). <em>Excluded frames</em>: e.g. 0-4,10 (ignored by the evaluation).<br><em>Role</em>:<ul><li>TRAIN: parameters are optimized on it</li><li>TEST: only used to evaluate the optimized parameters</li><li>SPLIT: parent tracks alternate between optimization and evaluation</li></ul></html>");
        setTable.getColumnModel().getColumn(4).setCellEditor(new DefaultCellEditor(new JComboBox<>(Arrays.stream(CuratedSetReference.ROLE.values()).map(Enum::name).toArray(String[]::new))));
        addSel.addActionListener(e -> addSelection());
        addPos.addActionListener(e -> addPositions());
        addOther.addActionListener(e -> addOtherDataset());
        removeSet.addActionListener(e -> {
            int[] rows = setTable.getSelectedRows();
            for (int i = rows.length - 1; i >= 0; --i) setModel.sets.remove(rows[i]);
            setModel.fireTableDataChanged();
        });
        setButtons.add(addSel);
        setButtons.add(addPos);
        setButtons.add(addOther);
        setButtons.add(removeSet);
        sets.add(setButtons, BorderLayout.SOUTH);
        JPanel settingsPanel = new JPanel(new BorderLayout());
        settingsPanel.add(settingsScroll, BorderLayout.CENTER);
        CollapsiblePanel settingsFold = new CollapsiblePanel("Settings", settingsPanel, true);
        CollapsiblePanel setsFold = new CollapsiblePanel("Curated data", sets, true);
        JPanel leftStack = stack(new JComponent[]{settingsFold, titled(params, "Parameters (hints of the plugins; edits are stored in the processing chain)"), setsFold}, new double[]{0.25, 0.5, 0.25});
        left.add(scrollable(leftStack), BorderLayout.CENTER);
        parameterTable.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override
            public void mouseClicked(java.awt.event.MouseEvent e) {
                int row = parameterTable.rowAtPoint(e.getPoint()), col = parameterTable.columnAtPoint(e.getPoint());
                if (e.getClickCount() == 2 && col == 7 && row >= 0) editChoices(row);
            }
        });

        // right: run + library
        JPanel right = new JPanel(new BorderLayout());
        JPanel runPanel = new JPanel(new BorderLayout());
        JPanel runButtons = new JPanel(new FlowLayout(FlowLayout.LEFT));
        run.setToolTipText("<html>Starts the optimization in the background (locally or on the selected host). The processing chain at start is stored in the library (unless already there).<br>The processing chain is copied at start: the configuration is only changed when a result is applied; changes of the processing chain during the run are not used (a warning is shown; in HITL mode the optimization restarts)</html>");
        pause.setToolTipText("Pauses / resumes the optimization after the current evaluation");
        cancel.setToolTipText("Stops the optimization after the current evaluation: the best values evaluated so far are kept and stored in the library");
        plot.setToolTipText("Score of each evaluation (dots) and best score of the current stage (line); lower is better");
        run.addActionListener(e -> startRun());
        addTask.setToolTipText("<html>Adds this optimization (object class, stage(s), curated data, settings, execution host) to the task list of the Home tab,<br>so that several optimizations are run one after the other (Run Selected Tasks)</html>");
        addTask.addActionListener(e -> addToTaskList());
        pause.addActionListener(e -> togglePause());
        cancel.addActionListener(e -> cancelRun());
        JPanel executorRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        executorRow.add(new JLabel("Run on:"));
        executorRow.add(executor);
        executorRow.add(hosts);
        runButtons.setLayout(new FlowLayout(FlowLayout.LEFT, 4, 2));
        JButton attach = new JButton("Attach remote run…");
        attach.setToolTipText("Follows a run started on a remote host (e.g. in a previous session): progress is shown and its result is added to the library when it ends");
        attach.addActionListener(e -> attachRun());
        executorRow.add(attach);
        runButtons.add(run);
        runButtons.add(addTask);
        runButtons.add(pause);
        runButtons.add(cancel);
        runButtons.add(status);
        JPanel hitlRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        hitl.setToolTipText("<html><b>Human-in-the-loop mode</b>: each new best configuration found by the running optimization is copied to the processing chain of the dataset<br>(the processing chain at the start of each run is stored in the library).<br>When the curated selections change (objects added, removed or edited), or when the processing chain is edited, the optimization restarts from the current configuration on the current curated data.<br>A new configuration also restarts the background processing of the next frames, after the frame where objects were edited last</html>");
        hitl.addActionListener(e -> setHITL(hitl.isSelected()));
        frameAction.setToolTipText("Action of the background processing of the next frames (shortcut: " + shortcut(bacmman.ui.Shortcuts.ACTION.PROCESS_NEXT_FRAMES, "ctrl + G") + ")");
        windowSize.setToolTipText("Number of frames processed (and written) at once");
        contextFrames.setToolTipText("<html>Number of frames before each window that are tracked with it: the objects of the window are linked to the objects of the previous frame (which are not modified).<br>0: windows are not linked to previous frames</html>");
        nextFrames.setToolTipText("<html>Segments and / or tracks, in the background and by windows of frames, the frames that follow:<ul><li>the displayed frame of the active hyperstack</li><li>the last selected object of the active kymograph</li></ul>until the end of the parent track. Frames containing curated objects, and frames edited during the processing, are not modified;<br>a window is computed again if objects of its frames are edited during its computation. Track post-filters are applied one window later (tracks continue in the next window).<br>Pre-filtered images are computed once (on the whole parent track if a track pre-filter requires it) and cached until stopped.<br>Shortcut: " + shortcut(bacmman.ui.Shortcuts.ACTION.PROCESS_NEXT_FRAMES, "ctrl + G") + " (stop: " + shortcut(bacmman.ui.Shortcuts.ACTION.STOP_PROCESS_NEXT_FRAMES, "alt + G") + ")</html>");
        stopFrames.setToolTipText("Stops the background processing of the next frames (frames already written are kept)");
        nextFrames.addActionListener(e -> processNextFrames());
        stopFrames.addActionListener(e -> stopNextFrames());
        for (JSpinner sp : new JSpinner[]{windowSize, contextFrames}) ((JSpinner.DefaultEditor) sp.getEditor()).getTextField().setColumns(3);
        hitlRow.add(hitl);
        hitlRow.add(new JLabel("| Next frames:"));
        hitlRow.add(frameAction);
        hitlRow.add(new JLabel("window"));
        hitlRow.add(windowSize);
        hitlRow.add(new JLabel("context"));
        hitlRow.add(contextFrames);
        hitlRow.add(nextFrames);
        hitlRow.add(stopFrames);
        hitlRow.add(nextFramesStatus);
        JPanel reviewRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2)), reviewStatusRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        review.setToolTipText("<html><b>Review of the curated data</b>: creates selections of curated objects that may be wrongly annotated, using the probabilities given by the processing pipeline (e.g. spot quality probability, link probability):<ul>"
                + "<li><em>Review &lt;class&gt; segmentation</em>: curated objects whose probability is below the threshold (curated data used for segmentation)</li>"
                + "<li><em>Review &lt;class&gt; not detected</em>: curated objects that the segmenter does not detect, even without minimal quality (often objects too faint for the segmenter rather than annotation errors)</li>"
                + "<li><em>Review &lt;class&gt; tracking</em>: both ends of curated links whose probability is below the threshold (or that are not candidate links), and of very likely links (probability above 1 - threshold) between curated objects that are not curated (curated data used for tracking)</li>"
                + "<li><em>Review &lt;class&gt; missed</em> (option <em>missed objects</em>): very likely objects (probability above 1 - threshold) that are not curated are created in the curated object class (and added to curated selections of this class): delete the wrong ones</li></ul>"
                + "The probability of each object is stored as an attribute (Review … Probability). Only processing pipelines with a plugin that gives such probabilities are supported (e.g. DistanceTracker)</html>");
        reviewMode.setToolTipText("<html><b>Current model</b>: probabilities given by the current models of the pipeline (a model trained on the curated data may have learned its errors).<br><b>Cross-validated</b>: the curated data is cut into contiguous segments of frames; each segment is scored by a model fitted on the other segments (models that are not fitted, e.g. neural networks, are only recalibrated)</html>");
        reviewFolds.setToolTipText("<html>Number of segments (models) of the cross-validation. 0: automatic, depending on the amount of curated data<br>(10 below 200 curated objects / links, 5 below 1000, 3 above: models keep enough training data and the review stays fast)</html>");
        reviewThreshold.setToolTipText("Curated objects / links with a probability below this threshold are suspicious; non-curated objects / links with a probability above 1 - threshold are possibly missing");
        reviewMissed.setToolTipText("Creates the very likely objects that are not curated (selection Review <class> missed, distinct from the other review selections)");
        ((JSpinner.DefaultEditor) reviewFolds.getEditor()).getTextField().setColumns(2);
        ((JSpinner.DefaultEditor) reviewThreshold.getEditor()).getTextField().setColumns(3);
        review.addActionListener(e -> reviewAnnotations());
        reviewRow.add(review);
        reviewRow.add(reviewMode);
        reviewRow.add(new JLabel("segments"));
        reviewRow.add(reviewFolds);
        reviewRow.add(new JLabel("threshold"));
        reviewRow.add(reviewThreshold);
        reviewRow.add(reviewMissed);
        reviewStatusRow.add(reviewStatus);
        JPanel reviewPanel = new JPanel(new GridLayout(0, 1));
        reviewPanel.add(reviewRow);
        reviewPanel.add(reviewStatusRow);
        CollapsiblePanel reviewFold = new CollapsiblePanel("Review annotations", reviewPanel, true);
        reviewFold.setCollapsed(true);
        copyTimer.setRepeats(false);
        restartTimer.setRepeats(false);
        JPanel controls = new JPanel(new GridLayout(0, 1));
        controls.add(executorRow);
        controls.add(runButtons);
        controls.add(hitlRow);
        runPanel.add(controls, BorderLayout.NORTH);
        plot.setPreferredSize(new Dimension(400, 260));
        plot.setMinimumSize(new Dimension(300, 200));
        JScrollPane plotScroll = new JScrollPane(new ScrollablePlot(plot), JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        plotScroll.setBorder(BorderFactory.createEmptyBorder());
        runPanel.add(plotScroll, BorderLayout.CENTER);
        JPanel lib = new JPanel(new BorderLayout());
        lib.add(libraryContainer, BorderLayout.CENTER);
        CollapsiblePanel runFold = new CollapsiblePanel("Run", runPanel, true);
        CollapsiblePanel libFold = new CollapsiblePanel("Library: current processing chain vs optimized processing chains (Optimization/library of the dataset)", lib, true);
        libFold.setCollapsed(true);
        right.add(scrollable(stack(new JComponent[]{runFold, reviewFold, libFold}, new double[]{1, 0, 1})), BorderLayout.CENTER);

        JSplitPane main = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, right);
        main.setResizeWeight(0.5);
        boolean[] dividerSet = new boolean[1];
        main.addHierarchyListener(e -> { // half of the width when first displayed (preferred sizes would favor the library)
            if (!dividerSet[0] && (e.getChangeFlags() & java.awt.event.HierarchyEvent.SHOWING_CHANGED) != 0 && main.isShowing()) {
                dividerSet[0] = true;
                SwingUtilities.invokeLater(() -> main.setDividerLocation(0.5));
            }
        });
        mainPanel.add(main, BorderLayout.CENTER);
        updateButtons();
    }

    /**
     * Vertical stack of panels: a panel of weight > 0 shares the height in proportion to its weight (whatever its content), a panel of weight 0 keeps its preferred height;
     * a folded {@link CollapsiblePanel} takes the height of its header
     */
    static JPanel stack(JComponent[] panels, double[] weights) {
        JPanel p = new JPanel(new GridBagLayout());
        JPanel filler = new JPanel();
        Runnable layout = () -> {
            p.removeAll();
            GridBagConstraints g = new GridBagConstraints();
            g.gridx = 0;
            g.fill = GridBagConstraints.BOTH;
            g.weightx = 1;
            double total = 0;
            for (int i = 0; i < panels.length; ++i) {
                boolean folded = panels[i] instanceof CollapsiblePanel && ((CollapsiblePanel) panels[i]).isCollapsed();
                double w = folded ? 0 : weights[i];
                total += w;
                g.gridy = i;
                g.weighty = w;
                panels[i].setPreferredSize(w > 0 ? new Dimension(100, (int) Math.round(100 * w)) : null);
                p.add(panels[i], g);
            }
            if (total == 0) {
                g.gridy = panels.length;
                g.weighty = 1;
                p.add(filler, g);
            }
            p.revalidate();
            p.repaint();
        };
        for (JComponent c : panels) if (c instanceof CollapsiblePanel) ((CollapsiblePanel) c).addToggleListener(layout);
        layout.run();
        return p;
    }

    /** scroll pane of {@param content}: it fills the viewport, and scrolls vertically when the viewport is smaller than its minimum height */
    static JScrollPane scrollable(JPanel content) {
        class Tracking extends JPanel implements Scrollable {
            Tracking() {
                super(new BorderLayout());
                add(content, BorderLayout.CENTER);
            }
            @Override
            public Dimension getPreferredSize() { // at least the minimum height: scrolled below it
                Dimension d = super.getPreferredSize();
                return new Dimension(d.width, Math.max(d.height, content.getMinimumSize().height));
            }
            public Dimension getPreferredScrollableViewportSize() { return getPreferredSize(); }
            public int getScrollableUnitIncrement(Rectangle r, int o, int d) { return 16; }
            public int getScrollableBlockIncrement(Rectangle r, int o, int d) { return Math.max(16, r.height - 16); }
            public boolean getScrollableTracksViewportWidth() { return true; }
            public boolean getScrollableTracksViewportHeight() {
                return getParent() instanceof JViewport && getParent().getHeight() >= content.getMinimumSize().height;
            }
        }
        JScrollPane sp = new JScrollPane(new Tracking(), JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        sp.setBorder(BorderFactory.createEmptyBorder());
        return sp;
    }

    static JComponent titled(JComponent c, String title) {
        c.setBorder(BorderFactory.createTitledBorder(title));
        return c;
    }

    public JPanel getMainPanel() {
        return mainPanel;
    }

    /** dataset of the tab (default: dataset opened in the GUI) */
    java.util.function.Supplier<MasterDAO<?, ?>> dbSupplier = GUI::getDBConnection;

    public ParameterTuningPanel setDatasetSupplier(java.util.function.Supplier<MasterDAO<?, ?>> dbSupplier) {
        this.dbSupplier = dbSupplier;
        return this;
    }

    MasterDAO<?, ?> db() {
        return dbSupplier.get();
    }

    int objectClassIdx() {
        MasterDAO<?, ?> db = db();
        if (db == null || objectClass.getSelectedItem() == null) return -1;
        return db.getExperiment().getStructureIdx((String) objectClass.getSelectedItem());
    }

    ProcessingChain chainOf(int oc) {
        MasterDAO<?, ?> db = db();
        return db == null || oc < 0 || oc >= db.getExperiment().getStructureCount() ? null : db.getExperiment().getStructure(oc).getProcessingPipelineParameter();
    }

    ProcessingChain chain() {
        int oc = objectClassIdx();
        return oc < 0 ? null : db().getExperiment().getStructure(oc).getProcessingPipelineParameter();
    }

    // ---------- dataset / object class ----------

    /**
     * Updates the tab for the current dataset (call when the tab gains focus or a dataset is opened)
     */
    public void focusGained() {
        MasterDAO<?, ?> db = db();
        String sel = (String) objectClass.getSelectedItem();
        List<String> names = new ArrayList<>();
        if (db != null) {
            Experiment xp = db.getExperiment();
            for (int i = 0; i < xp.getStructureCount(); ++i) names.add(xp.getStructure(i).getName());
        }
        List<String> current = new ArrayList<>();
        for (int i = 0; i < objectClass.getItemCount(); ++i) current.add(objectClass.getItemAt(i));
        if (!current.equals(names)) {
            objectClass.removeAllItems();
            names.forEach(objectClass::addItem);
            if (sel != null && names.contains(sel)) objectClass.setSelectedItem(sel);
        } else loadObjectClass();
        List<String> execs = new ArrayList<>();
        execs.add(LOCAL);
        RemoteHosts.list().forEach(h -> execs.add(h.getName()));
        String ex = (String) executor.getSelectedItem();
        executor.removeAllItems();
        execs.forEach(executor::addItem);
        executor.setSelectedItem(execs.contains(ex) ? ex : LOCAL);
        updateButtons();
    }

    /**
     * Selects an object class (e.g. from the configuration tree)
     */
    public void setObjectClass(int objectClassIdx) {
        MasterDAO<?, ?> db = db();
        if (db == null) return;
        focusGained();
        objectClass.setSelectedItem(db.getExperiment().getStructure(objectClassIdx).getName());
    }

    static BooleanParameter cacheParameter(boolean value) {
        return new BooleanParameter("Cache Pre-Filtered Images", value).setHint("Pre-filtered images, and intermediate results of plugins that support it (e.g. predictions of DiSTNet2D), are written to the cache directory of the optimization library and deleted when the optimization stops: they are computed once per parent track instead of once per evaluation");
    }

    /**
     * Settings tree: one group per stage of the pipeline (segmentation / tracking, or joint), with problem type (default given by the plugins of the pipeline), search algorithm and evaluations
     */
    void loadObjectClass() {
        ProcessingChain pc = chain();
        stageParameters.clear();
        List<Parameter> groups = new ArrayList<>();
        bacmman.data_structure.ProcessingSteps.MODE mode = null;
        try {
            if (pc != null && pc.isOnePluginSet()) mode = bacmman.data_structure.ProcessingSteps.getMode(pc.instantiatePlugin());
        } catch (RuntimeException e) {
            logger.debug("mode", e);
        }
        pipelineMode = mode;
        List<String> stages = new ArrayList<>();
        updatingSettings = true;
        try {
            if (mode == bacmman.data_structure.ProcessingSteps.MODE.SEGMENT_THEN_TRACK || mode == bacmman.data_structure.ProcessingSteps.MODE.SEGMENT_ONLY) {
                groups.add(stageGroup(pc, OptimizationHint.STAGE.SEGMENTATION, "Segmentation Stage"));
                stages.add(STAGE_SEG);
            }
            if (mode == bacmman.data_structure.ProcessingSteps.MODE.SEGMENT_THEN_TRACK) {
                groups.add(stageGroup(pc, OptimizationHint.STAGE.TRACKING, "Tracking Stage"));
                stages.add(STAGE_TRACK);
                stages.add(STAGE_BOTH);
                stages.add(STAGE_JOINT); // segmentation parameters chosen for the tracking result (tracking stage settings)
            }
            if (mode == bacmman.data_structure.ProcessingSteps.MODE.JOINT) {
                groups.add(stageGroup(pc, OptimizationHint.STAGE.TRACKING, "Joint Segmentation and Tracking Stage"));
                stages.add(STAGE_JOINT);
            }
            cache = cacheParameter(cache.getSelected());
            groups.add(cache);
        } finally {
            updatingSettings = false;
        }
        String selStage = (String) stageChoice.getSelectedItem();
        stageChoice.removeAllItems();
        stages.forEach(stageChoice::addItem);
        if (selStage != null && stages.contains(selStage)) stageChoice.setSelectedItem(selStage);
        stageChoice.setToolTipText(pc != null && mode == null ? "<html><b>The processing pipeline of this object class cannot be optimized</b>: it must have a segmenter (and optionally a tracker), or a tracker that segments</html>" : "<html>Stage(s) of the pipeline to optimize. Each stage has its own settings (problem type, search, evaluations).<br>When only the tracking stage is optimized, the segmentation uses the current parameters.<br><b>Joint segmentation and tracking</b>: segmentation and tracking parameters are optimized together, scored on the tracking result (settings of the tracking stage):<br>slower, but segmentation parameters are chosen for their effect on tracking</html>");
        settingsRoot = new GroupParameter("Settings", groups);
        if (settingsTree != null) settingsTree.flush();
        settingsTree = new ConfigurationTreeGenerator(null, settingsRoot, v -> storeSettings(), (s, l) -> {}, s -> {}, null, null).rootVisible(false);
        settingsTree.expandAll(1); // stages and their settings; details of the objectives are collapsed
        settingsScroll.setViewportView(settingsTree.getTree());
        if (pc != null && setModel.objectClass != objectClassIdx()) { // curated sets are specific to an object class
            setModel.sets.clear();
            setModel.objectClass = objectClassIdx();
            setModel.fireTableDataChanged();
        }
        updateUseEditor();
        refreshParameters();
        refreshLibrary();
    }

    GroupParameter stageGroup(ProcessingChain pc, OptimizationHint.STAGE stage, String name) {
        OptimizationSettings s = pc.getOptimizationSettings();
        StageParameters sp = new StageParameters();
        boolean seg = stage == OptimizationHint.STAGE.SEGMENTATION;
        sp.problem = seg ? new PluginParameter<>("Problem Type", bacmman.plugins.SegmentationProblem.class, false) : new PluginParameter<>("Problem Type", bacmman.plugins.TrackingProblem.class, false);
        sp.problem.setHint("Type of problem of the " + (seg ? "segmentation" : "tracking") + " stage: objective that is minimized (adjustable). The default is given by the plugins of the pipeline (e.g. a spot segmenter: spot detection, then spot tracking)");
        sp.problem.setPlugin(s.getProblem(pc, stage));
        sp.search = new PluginParameter<>("Search Algorithm", ParameterSearch.class, false).setHint("Algorithm that explores the values of the numerical parameters (choice parameters are enumerated: one search per combination of choices)");
        ParameterSearch ps = s.getSearch(stage);
        sp.search.setPlugin(ps != null ? ps : new bacmman.plugins.plugins.optimization.CompassParameterSearch());
        Integer max = s.getMaxEvaluations(stage);
        sp.evaluations = new BoundedNumberParameter("Evaluations per Combination", 0, max == null ? 60 : max, 1, null).setHint("Maximal number of evaluations of the search, for each combination of choice parameters");
        stageParameters.put(stage, sp);
        return new GroupParameter(name, sp.problem, sp.search, sp.evaluations).setHint("Settings of the " + name.toLowerCase() + ", stored in the processing chain. They are kept when another stage is optimized");
    }

    void storeSettings() {
        if (updatingSettings) return;
        ProcessingChain pc = chain();
        if (pc == null) return;
        OptimizationSettings s = pc.getOptimizationSettings();
        stageParameters.forEach((stage, sp) -> { // only values that differ from the defaults are stored
            OptimizationProblem p = sp.problem.isOnePluginSet() ? (OptimizationProblem) sp.problem.instantiatePlugin() : null;
            OptimizationProblem def = OptimizationSettings.defaultProblem(pc, stage);
            s.setProblem(stage, p == null || sameJSON(p, def) ? null : p);
            ParameterSearch search = sp.search.isOnePluginSet() ? sp.search.instantiatePlugin() : null;
            s.setSearch(stage, search == null || sameJSON(search, new bacmman.plugins.plugins.optimization.CompassParameterSearch()) ? null : search);
            s.setMaxEvaluations(stage, sp.evaluations.getIntValue() == 60 ? null : sp.evaluations.getIntValue());
        });
        updateButtons();
    }

    static boolean sameJSON(bacmman.plugins.Plugin a, bacmman.plugins.Plugin b) {
        if (a == null || b == null) return a == b;
        return new PluginParameter<>("p", bacmman.plugins.Plugin.class, a, true).toJSONEntry().toString().equals(new PluginParameter<>("p", bacmman.plugins.Plugin.class, b, true).toJSONEntry().toString());
    }

    // ---------- tooltips ----------

    /**
     * @return hint of a parameter of the table: hint of the parameter and of its plugin, stage and range of the optimization
     */
    String parameterHint(OptimizationSettings.Resolved r) {
        ProcessingChain pc = chain();
        Parameter p = pc == null ? null : r.spec.get(pc);
        StringBuilder sb = new StringBuilder("<html><b>").append(String.join(" / ", r.spec.getPath())).append("</b>");
        if (r.hint != null) sb.append("<br>hint of plugin <b>").append(r.hint.pluginName).append("</b>");
        else sb.append("<br>parameter without optimization hint (added by the user)");
        sb.append(", ").append(r.stage.name().toLowerCase()).append(" stage");
        if (r.spec.isDerived()) sb.append("<br>derived: ").append(r.spec);
        if (p != null && p.getHintText() != null) sb.append("<br><br>").append(p.getHintText());
        return sb.append("</html>").toString();
    }

    // ---------- parameters ----------

    void refreshParameters() {
        ProcessingChain pc = chain();
        parameterModel.items.clear();
        parameterModel.headerPaths.clear();
        if (pc != null && pc.isOnePluginSet()) {
            try {
                List<String> header = null;
                for (OptimizationSettings.Resolved r : pc.getOptimizationSettings().resolve(pc)) { // a header row for each plugin, then its parameters with short names
                    List<String> pp = pluginPath(pc, r);
                    if (!pp.equals(header)) {
                        header = pp;
                        parameterModel.items.add(pluginLabel(pc, pp));
                        parameterModel.headerPaths.put(parameterModel.items.size() - 1, String.join(" › ", pp));
                    }
                    parameterModel.items.add(r);
                    parameterModel.prefix.put(r, pp.size());
                }
            } catch (RuntimeException e) {
                logger.error("Could not resolve optimization parameters", e);
            }
            int stale = pc.getOptimizationSettings().staleEntries(pc).size() + pc.getOptimizationSettings().staleOptimizationParameters(pc).size();
            staleLabel.setText(stale == 0 ? "" : stale + " stale entr" + (stale > 1 ? "ies" : "y") + " (processing chain changed)");
            staleLabel.setForeground(Color.red.darker());
        }
        parameterModel.fireTableDataChanged();
        fitModel.fits.clear();
        if (pc != null && pc.isOnePluginSet()) {
            try {
                fitModel.fits.addAll(pc.getOptimizationSettings().resolveFits(pc));
            } catch (RuntimeException e) {
                logger.error("Could not resolve fitted models", e);
            }
        }
        fitModel.fireTableDataChanged();
    }

    class FitTableModel extends AbstractTableModel {
        final List<OptimizationSettings.Fit> fits = new ArrayList<>();
        @Override public int getRowCount() { return fits.size(); }
        @Override public int getColumnCount() { return 3; }
        @Override public String getColumnName(int c) { return new String[]{"Fit", "Model", "Status"}[c]; }
        @Override public Class<?> getColumnClass(int c) { return c == 0 ? Boolean.class : String.class; }
        @Override public boolean isCellEditable(int r, int c) { return c == 0; }
        @Override public Object getValueAt(int r, int c) {
            OptimizationSettings.Fit f = fits.get(r);
            switch (c) {
                case 0: return f.selected;
                case 1: return (bacmman.processing.optimization.ModelFitting.TASK.TRACK_LENGTH.equals(f.task) ? "track length: " : f.task.name().toLowerCase() + " model: ") + String.join(" › ", f.path.subList(Math.max(0, f.path.size() - 3), f.path.size()));
                default: return f.status == null ? "fitted" : f.fallback ? "fallback" : f.modified ? "modified" : "not fitted";
            }
        }
        @Override public void setValueAt(Object value, int r, int c) {
            if (c != 0) return;
            ProcessingChain pc = chain();
            if (pc == null) return;
            pc.getOptimizationSettings().setFitSelected(fits.get(r).path, Boolean.TRUE.equals(value));
            refreshParameters();
        }
    }

    /**
     * Selects only the model stored at {@param path} (path in the processing chain of the current object class) for fitting: all the parameters and other models are deselected
     */
    public void selectOnlyFit(List<String> path) {
        ProcessingChain pc = chain();
        if (pc == null) return;
        pc.getOptimizationSettings().selectOnlyFit(pc, path);
        refreshParameters();
    }

    /**
     * @return path of the plugin parameter that contains the parameter of {@param r} (closest enclosing plugin)
     */
    static List<String> pluginPath(ProcessingChain pc, OptimizationSettings.Resolved r) {
        if (r.hint != null) return r.hint.pluginPath;
        List<String> path = r.spec.getPath();
        for (int i = path.size() - 1; i > 0; --i) {
            Parameter p = new ParameterSpec(path.subList(0, i)).get(pc);
            if (p instanceof PluginParameter && ((PluginParameter<?>) p).isOnePluginSet()) return new ArrayList<>(path.subList(0, i));
        }
        return Collections.emptyList();
    }

    /**
     * @return label of a plugin header row: name of the plugin parameter and plugin (the full path is in the tooltip of the row)
     */
    static String pluginLabel(ProcessingChain pc, List<String> pluginPath) {
        Parameter p = pluginPath.isEmpty() ? pc : new ParameterSpec(pluginPath).get(pc);
        String plugin = p instanceof PluginParameter && ((PluginParameter<?>) p).isOnePluginSet() ? ((PluginParameter<?>) p).getPluginName() : "";
        return (pluginPath.isEmpty() ? "" : pluginPath.get(pluginPath.size() - 1) + ": ") + plugin;
    }

    class ParameterTableModel extends AbstractTableModel {
        /** rows: plugin header (String) or parameter */
        final List<Object> items = new ArrayList<>();
        final Map<OptimizationSettings.Resolved, Integer> prefix = new IdentityHashMap<>();
        final Map<Integer, String> headerPaths = new HashMap<>();
        final List<OptimizationSettings.Resolved> rows = new AbstractList<OptimizationSettings.Resolved>() { // parameter rows only
            @Override
            public OptimizationSettings.Resolved get(int index) {
                return items.stream().filter(o -> o instanceof OptimizationSettings.Resolved).map(o -> (OptimizationSettings.Resolved) o).skip(index).findFirst().orElseThrow(IndexOutOfBoundsException::new);
            }

            @Override
            public int size() {
                return (int) items.stream().filter(o -> o instanceof OptimizationSettings.Resolved).count();
            }
        };

        /** @return the parameter of table row {@param r}, null for a header row */
        OptimizationSettings.Resolved res(int r) {
            return r >= 0 && r < items.size() && items.get(r) instanceof OptimizationSettings.Resolved ? (OptimizationSettings.Resolved) items.get(r) : null;
        }
        final String[] columns = {"Opt.", "Parameter", "Stage", "Value", "Min", "Max", "Log", "Choices / Relation"};

        @Override
        public int getRowCount() {
            return items.size();
        }

        @Override
        public int getColumnCount() {
            return columns.length;
        }

        @Override
        public String getColumnName(int c) {
            return columns[c];
        }

        @Override
        public Class<?> getColumnClass(int c) {
            return c == 0 || c == 6 ? Boolean.class : String.class;
        }

        @Override
        public boolean isCellEditable(int r, int c) {
            if (res(r) == null) return false;
            ParameterSpec s = res(r).spec;
            if (s.isDerived()) return false;
            boolean num = s.isActive(chain()) && !s.isChoice(chain());
            boolean active = s.isActive(chain());
            return c == 0 || (active && c == 3) || (num && (c == 4 || c == 5 || c == 6));
        }

        @Override
        public Object getValueAt(int r, int c) {
            OptimizationSettings.Resolved res = res(r);
            if (res == null) return c == 1 ? "<html><b>" + items.get(r) + "</b></html>" : (c == 0 || c == 6 ? null : "");
            ParameterSpec s = res.spec;
            ProcessingChain pc = chain();
            switch (c) {
                case 0:
                    return s.isOptimized();
                case 1: {
                    List<String> path = s.getPath();
                    int k = Math.min(prefix.getOrDefault(res, 0), path.size() - 1);
                    return "    " + String.join(" › ", path.subList(k, path.size()));
                }
                case 2:
                    return res.stage.name().toLowerCase();
                case 3:
                    Object v = pc == null ? null : OptimizationRun.getValue(s.get(pc));
                    return v == null ? "" : v.toString();
                case 4:
                case 5:
                    double[] range = range(s);
                    return range == null ? (s.isChoice(pc) ? "" : "auto") : format(range[c - 4]);
                case 6:
                    return Boolean.TRUE.equals(logScale(s));
                default:
                    if (s.isDerived()) return s.toString();
                    if (s.isChoice(pc)) return String.join(", ", s.getChoices(pc)) + "  (double-click to edit)";
                    return "";
            }
        }

        @Override
        public void setValueAt(Object value, int r, int c) {
            ProcessingChain pc = chain();
            if (pc == null || res(r) == null) return;
            ParameterSpec s = res(r).spec;
            OptimizationSettings settings = pc.getOptimizationSettings();
            try {
                switch (c) {
                    case 0:
                        settings.setSelected(pc, s.getPath(), (Boolean) value);
                        break;
                    case 3: { // value of the parameter in the processing chain
                        Parameter p = s.get(pc);
                        if (p instanceof NumberParameter) ((NumberParameter<?>) p).setValue(Double.parseDouble(((String) value).trim()));
                        else if (p instanceof AbstractChoiceParameter && value != null) ((AbstractChoiceParameter<?, ?>) p).setSelectedItem((String) value);
                        if (GUI.getInstance() != null) GUI.getInstance().processingChainChanged(pc);
                        break;
                    }
                    case 4:
                    case 5: {
                        double[] range = range(s);
                        double v = Double.parseDouble(((String) value).trim());
                        double min = c == 4 ? v : (range == null ? v / 4 : range[0]);
                        double max = c == 5 ? v : (range == null ? v * 4 : range[1]);
                        settings.setRange(pc, s.getPath(), min, max, logScale(s));
                        break;
                    }
                    case 6:
                        settings.getOrCreateEntry(pc, s.getPath()).log = (Boolean) value;
                        break;
                }
            } catch (NumberFormatException e) {
                return;
            }
            refreshParameters();
        }
    }

    /**
     * Edits the choices tried for a choice parameter (at least one); the current value is set to a tried choice
     */
    void editChoices(int row) {
        ProcessingChain pc = chain();
        if (pc == null || parameterModel.res(row) == null) return;
        ParameterSpec s = parameterModel.res(row).spec;
        if (!s.isActive(pc) || !s.isChoice(pc)) return;
        AbstractChoiceParameter<?, ?> cp = s.resolveChoice(pc);
        List<String> current = s.getChoices(pc);
        JPanel p = new JPanel(new GridLayout(0, 1));
        List<JCheckBox> boxes = new ArrayList<>();
        for (String c : cp.getChoiceList()) {
            JCheckBox b = new JCheckBox(c, current.contains(c));
            boxes.add(b);
            p.add(b);
        }
        if (JOptionPane.showConfirmDialog(mainPanel, new JScrollPane(p), "Choices tried for " + s.getName(), JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
        List<String> sel = boxes.stream().filter(JCheckBox::isSelected).map(JCheckBox::getText).collect(Collectors.toList());
        if (sel.isEmpty()) {
            JOptionPane.showMessageDialog(mainPanel, "Select at least one choice");
            return;
        }
        OptimizationSettings.Entry e = pc.getOptimizationSettings().getOrCreateEntry(pc, s.getPath());
        e.choices = sel.size() == cp.getChoiceList().length ? null : sel;
        if (!sel.contains(cp.getSelectedItem())) {
            cp.setSelectedItem(sel.get(0));
            if (GUI.getInstance() != null) GUI.getInstance().processingChainChanged(pc);
        }
        pc.getOptimizationSettings().removeEmptyEntries();
        refreshParameters();
    }

    double[] range(ParameterSpec s) {
        try {
            org.json.simple.JSONObject j = s.toJSONEntry();
            if (j.containsKey("min") && j.containsKey("max")) return new double[]{((Number) j.get("min")).doubleValue(), ((Number) j.get("max")).doubleValue()};
        } catch (RuntimeException e) { }
        return null;
    }

    Boolean logScale(ParameterSpec s) {
        Object l = s.toJSONEntry().get("log");
        return l instanceof Boolean ? (Boolean) l : null;
    }

    static String format(double v) {
        return String.format(Locale.US, "%.4g", v);
    }

    // ---------- curated sets ----------

    class CuratedSetTableModel extends AbstractTableModel {
        final List<CuratedSetReference> sets = new ArrayList<>();
        int objectClass = -1;
        final String[] columns = {"Dataset", "Selection / positions", "Use", "Excluded frames", "Role"};

        @Override
        public int getRowCount() {
            return sets.size();
        }

        @Override
        public int getColumnCount() {
            return columns.length;
        }

        @Override
        public String getColumnName(int c) {
            return columns[c];
        }

        @Override
        public boolean isCellEditable(int r, int c) {
            return c >= 2 && (c != 2 || useOptions().length > 1);
        }

        @Override
        public Object getValueAt(int r, int c) {
            CuratedSetReference s = sets.get(r);
            switch (c) {
                case 0:
                    return s.dataset == null ? "(current)" : new File(s.dataset).getName();
                case 1:
                    return s.selection != null ? s.selection : (s.positions.isEmpty() ? "all positions" : String.join(", ", s.positions));
                case 2:
                    return s.use.name();
                case 3:
                    return s.excludedFrames == null ? "" : s.excludedFrames;
                default:
                    return s.role.name();
            }
        }

        @Override
        public void setValueAt(Object value, int r, int c) {
            CuratedSetReference s = sets.get(r);
            if (c == 3) {
                String v = ((String) value).trim();
                try {
                    CuratedSetReference.parseFrames(v);
                    s.excludedFrames = v.isEmpty() ? null : v;
                } catch (RuntimeException e) {
                    JOptionPane.showMessageDialog(mainPanel, "Invalid frames: " + v + " (e.g. 0-4,10)");
                }
            } else if (c == 4 && value != null) s.role = CuratedSetReference.ROLE.valueOf((String) value);
            else if (c == 2 && value != null) {
                CuratedSetReference.USE use = CuratedSetReference.USE.valueOf((String) value);
                if (use.tracking() && !s.use.tracking() && s.selection != null && s.dataset == null) { // continuity is checked for tracking
                    List<String> errors = checkSelection(s.selection, use);
                    if (!errors.isEmpty()) {
                        JOptionPane.showMessageDialog(mainPanel, "This selection cannot be used for tracking:\n" + String.join("\n", errors), "Curated data", JOptionPane.WARNING_MESSAGE);
                        return;
                    }
                }
                s.use = use;
            }
            fireTableRowsUpdated(r, r);
        }
    }

    /** how segmentation and tracking steps of the pipeline of the current object class are run (null if it cannot be optimized) */
    bacmman.data_structure.ProcessingSteps.MODE pipelineMode;

    /**
     * @return uses of curated data proposed for the pipeline: segmentation and / or tracking
     */
    CuratedSetReference.USE[] useOptions() {
        if (pipelineMode == bacmman.data_structure.ProcessingSteps.MODE.SEGMENT_ONLY) return new CuratedSetReference.USE[]{CuratedSetReference.USE.SEGMENTATION};
        if (pipelineMode == bacmman.data_structure.ProcessingSteps.MODE.JOINT) return new CuratedSetReference.USE[]{CuratedSetReference.USE.TRACKING};
        return new CuratedSetReference.USE[]{CuratedSetReference.USE.BOTH, CuratedSetReference.USE.SEGMENTATION, CuratedSetReference.USE.TRACKING};
    }

    void updateUseEditor() {
        setTable.getColumnModel().getColumn(2).setCellEditor(new DefaultCellEditor(new JComboBox<>(Arrays.stream(useOptions()).map(Enum::name).toArray(String[]::new))));
        CuratedSetReference.USE[] opts = useOptions();
        for (CuratedSetReference s : setModel.sets) if (!Arrays.asList(opts).contains(s.use)) s.use = opts[0];
        setModel.fireTableDataChanged();
    }

    /**
     * @return errors of a selection of the current dataset used as curated data (see {@link CuratedTracks#check})
     */
    List<String> checkSelection(String selectionName, CuratedSetReference.USE use) {
        MasterDAO<?, ?> db = db();
        int oc = objectClassIdx();
        Selection sel = db.getSelectionDAO().getSelections().stream().filter(x -> x.getName().equals(selectionName)).findFirst().orElse(null);
        if (sel == null) return Collections.singletonList("selection " + selectionName + " not found");
        bacmman.plugins.ProcessingPipeline.PARENT_TRACK_MODE mode = null;
        if (use.tracking()) {
            try {
                mode = bacmman.plugins.ProcessingPipeline.parentTrackMode(chain().instantiatePlugin());
            } catch (RuntimeException e) { }
        }
        return CuratedTracks.check(db, oc, sel, mode, new int[1]);
    }

    /**
     * Adds a selection of the current dataset: a selection of parent tracks (or ancestors), or a filter selection (e.g. curated objects, or objects of another class): parent tracks are generated from it. Checked: parent tracks not empty, continuity compatible with the pipeline for tracking
     */
    void addSelection() {
        MasterDAO<?, ?> db = db();
        int oc = objectClassIdx();
        if (db == null || db.getSelectionDAO() == null || oc < 0) return;
        List<Selection> sels = db.getSelectionDAO().getSelections().stream().sorted(Comparator.comparing(Selection::getName)).collect(Collectors.toList());
        if (sels.isEmpty()) {
            JOptionPane.showMessageDialog(mainPanel, "No selection in this dataset");
            return;
        }
        Experiment xp = db.getExperiment();
        String[] items = sels.stream().map(x -> x.getName() + " (" + (x.getObjectClassIdx() < 0 ? "Viewfield" : xp.getStructure(x.getObjectClassIdx()).getName()) + ")").toArray(String[]::new);
        JList<String> list = new JList<>(items);
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        list.setSelectedIndex(0);
        int parentOC = xp.experimentStructure.getParentObjectClassIdx(oc);
        list.setToolTipText("<html>A selection of " + (parentOC < 0 ? "viewfields" : xp.getStructure(parentOC).getName()) + " (parent class) defines curated parent tracks.<br>A selection of another class is a filter: parent tracks are generated from it, and only objects within the selected objects are considered</html>");
        JComboBox<String> use = new JComboBox<>(Arrays.stream(useOptions()).map(Enum::name).toArray(String[]::new));
        use.setToolTipText("<html>Stage(s) that use this curated data:<ul><li>SEGMENTATION</li><li>TRACKING: parent tracks must be continuous as required by the pipeline</li><li>BOTH</li></ul></html>");
        JComboBox<String> role = new JComboBox<>(Arrays.stream(CuratedSetReference.ROLE.values()).map(Enum::name).toArray(String[]::new));
        role.setSelectedItem(CuratedSetReference.ROLE.SPLIT.name());
        role.setToolTipText("<html>Role:<ul><li>TRAIN: parameters are optimized on it</li><li>TEST: only used to evaluate the optimized parameters</li><li>SPLIT: parent tracks alternate between optimization and evaluation</li></ul></html>");
        JPanel p = new JPanel(new BorderLayout(4, 4));
        p.add(new JScrollPane(list), BorderLayout.CENTER);
        JPanel opts = new JPanel(new GridLayout(0, 2, 4, 4));
        opts.add(new JLabel("Use"));
        opts.add(use);
        opts.add(new JLabel("Role"));
        opts.add(role);
        p.add(opts, BorderLayout.SOUTH);
        while (true) {
            if (JOptionPane.showConfirmDialog(mainPanel, p, "Add curated selection", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION || list.getSelectedIndex() < 0) return;
            Selection sel = sels.get(list.getSelectedIndex());
            CuratedSetReference.USE u = CuratedSetReference.USE.valueOf((String) use.getSelectedItem());
            List<String> errors = checkSelection(sel.getName(), u);
            if (errors.isEmpty()) {
                CuratedSetReference ref = CuratedSetReference.ofSelection(sel.getName(), CuratedSetReference.ROLE.valueOf((String) role.getSelectedItem()));
                ref.use = u;
                setModel.sets.add(ref);
                setModel.fireTableDataChanged();
                updateButtons();
                return;
            }
            JOptionPane.showMessageDialog(mainPanel, "Selection " + sel.getName() + " cannot be used" + (u.tracking() ? " for tracking" : "") + ":\n" + String.join("\n", errors), "Add curated selection", JOptionPane.WARNING_MESSAGE);
        }
    }

    void addPositions() {
        MasterDAO<?, ?> db = db();
        if (db == null) return;
        JList<String> list = new JList<>(db.getExperiment().getPositionsAsString());
        list.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        if (JOptionPane.showConfirmDialog(mainPanel, new JScrollPane(list), "Positions whose objects are all curated", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
        List<String> pos = list.getSelectedValuesList();
        if (pos.isEmpty()) return;
        CuratedSetReference ref = CuratedSetReference.ofPositions(pos, CuratedSetReference.ROLE.SPLIT);
        ref.use = useOptions()[0];
        setModel.sets.add(ref);
        setModel.fireTableDataChanged();
        updateButtons();
    }

    /**
     * Curated data of another dataset: extracted as a subset dataset with the object classes of this dataset ({@link bacmman.data_structure.SubsetDatasetExtractor}), after the user maps the object classes needed by the processing chain to object classes of the other dataset
     */
    void addOtherDataset() {
        MasterDAO<?, ?> db = db();
        int oc = objectClassIdx();
        if (db == null || oc < 0 || db.getDatasetDir() == null) return;
        JFileChooser fc = new JFileChooser(GUI.getInstance() != null && GUI.getInstance().getWorkingDirectory() != null && !GUI.getInstance().getWorkingDirectory().isEmpty() ? new File(GUI.getInstance().getWorkingDirectory()) : db.getDatasetDir().getParent().toFile());
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        fc.setDialogTitle("Dataset directory (additional curated data)");
        if (fc.showOpenDialog(mainPanel) != JFileChooser.APPROVE_OPTION) return;
        Path dir = fc.getSelectedFile().toPath();
        MasterDAO<?, ?> other;
        try {
            other = bacmman.data_structure.MasterDAOFactory.getDAO(dir);
            if (other == null) throw new IOException("not a dataset");
        } catch (Exception e) {
            JOptionPane.showMessageDialog(mainPanel, "Could not open dataset " + dir + ": " + e.getMessage());
            return;
        }
        Experiment target = db.getExperiment(), source = other.getExperiment();
        // dialog: curated data (selection or positions), object class mapping (needed classes only), name, use, role. OK only when all needed classes are mapped
        List<Integer> required = bacmman.data_structure.SubsetDatasetExtractor.requiredObjectClasses(target, oc);
        Map<Integer, Integer> defaults = bacmman.data_structure.SubsetDatasetExtractor.mappingByName(target, source, required);
        String[] sourceClasses = new String[source.getStructureCount() + 1];
        sourceClasses[0] = "(choose)";
        for (int i = 0; i < source.getStructureCount(); ++i) sourceClasses[i + 1] = source.getStructure(i).getName();
        JDialog dialog = new JDialog(SwingUtilities.getWindowAncestor(mainPanel), "Extract curated data of " + other.getDBName(), Dialog.ModalityType.APPLICATION_MODAL);
        JPanel p = new JPanel(new GridBagLayout());
        GridBagConstraints g = new GridBagConstraints();
        g.insets = new Insets(2, 4, 2, 4);
        g.fill = GridBagConstraints.HORIZONTAL;
        g.gridy = 0;
        JRadioButton bySel = new JRadioButton("Selection"), byPos = new JRadioButton("Positions");
        ButtonGroup bg = new ButtonGroup();
        bg.add(bySel);
        bg.add(byPos);
        List<Selection> otherSels = other.getSelectionDAO() == null ? Collections.emptyList() : other.getSelectionDAO().getSelections().stream().sorted(Comparator.comparing(Selection::getName)).collect(Collectors.toList());
        JComboBox<String> selection = new JComboBox<>(otherSels.stream().map(x -> x.getName() + " (" + (x.getObjectClassIdx() < 0 ? "Viewfield" : source.getStructure(x.getObjectClassIdx()).getName()) + ")").toArray(String[]::new));
        selection.setToolTipText("Curated selection of the other dataset: parent tracks, or a filter (objects of another class)");
        JList<String> posList = new JList<>(source.getPositionsAsString());
        posList.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        posList.setVisibleRowCount(4);
        posList.setToolTipText("Positions whose objects are all curated");
        (otherSels.isEmpty() ? byPos : bySel).setSelected(true);
        bySel.setEnabled(!otherSels.isEmpty());
        g.gridx = 0; p.add(bySel, g); g.gridx = 1; p.add(selection, g); g.gridy++;
        g.gridx = 0; p.add(byPos, g); g.gridx = 1; p.add(new JScrollPane(posList), g); g.gridy++;
        g.gridx = 0; g.gridwidth = 2; p.add(new JLabel("<html><b>Object classes</b> needed by the processing chain of " + target.getStructure(oc).getName() + "</html>"), g); g.gridwidth = 1; g.gridy++;
        Map<Integer, JComboBox<String>> combos = new LinkedHashMap<>();
        JButton ok = new JButton("Extract"), cancelB = new JButton("Cancel");
        JLabel status = new JLabel(" ");
        status.setForeground(Color.red.darker());
        Map<Integer, Integer> mapping = new LinkedHashMap<>();
        Runnable validate = () -> {
            mapping.clear();
            combos.forEach((t, c) -> mapping.put(t, c.getSelectedIndex() <= 0 ? null : c.getSelectedIndex() - 1));
            boolean all = mapping.values().stream().allMatch(Objects::nonNull);
            List<String> errors = all ? bacmman.data_structure.SubsetDatasetExtractor.validate(target, source, mapping) : Collections.singletonList("map all the object classes");
            boolean data = bySel.isSelected() ? selection.getSelectedIndex() >= 0 : !posList.getSelectedValuesList().isEmpty();
            if (errors.isEmpty() && !data) errors = Collections.singletonList("choose a selection or positions");
            status.setText(errors.isEmpty() ? " " : "<html>" + String.join("<br>", errors) + "</html>");
            ok.setEnabled(errors.isEmpty());
            dialog.pack();
        };
        for (int t : required) {
            JComboBox<String> c = new JComboBox<>(sourceClasses);
            Integer d = defaults.get(t);
            c.setSelectedIndex(d == null ? 0 : d + 1);
            String why = t == oc ? "curated objects" : (t == target.experimentStructure.getParentObjectClassIdx(oc) ? "parent class" : (t == target.experimentStructure.getSegmentationParentObjectClassIdx(oc) ? "segmentation parent" : "referenced by the segmenter / tracker, or ancestor"));
            c.setToolTipText("Object class of " + other.getDBName() + " that corresponds to " + target.getStructure(t).getName() + " (" + why + ")");
            c.addActionListener(e -> validate.run());
            combos.put(t, c);
            g.gridx = 0; p.add(new JLabel(target.getStructure(t).getName() + " (" + why + ") ←"), g); g.gridx = 1; p.add(c, g); g.gridy++;
        }
        JTextField name = new JTextField(OptimizationLibrarySafe.name(other.getDBName()));
        name.setToolTipText("Name of the extracted training set (sub-folder of Optimization/training_sets of this dataset)");
        JComboBox<String> use = new JComboBox<>(Arrays.stream(useOptions()).map(Enum::name).toArray(String[]::new));
        use.setToolTipText("<html>Stage(s) that use this curated data:<ul><li>SEGMENTATION</li><li>TRACKING</li><li>BOTH</li></ul></html>");
        JComboBox<String> role = new JComboBox<>(Arrays.stream(CuratedSetReference.ROLE.values()).map(Enum::name).toArray(String[]::new));
        role.setToolTipText("<html>Role:<ul><li>TRAIN: parameters are optimized on it</li><li>TEST: only used to evaluate the optimized parameters</li><li>SPLIT: parent tracks alternate between optimization and evaluation</li></ul></html>");
        g.gridx = 0; p.add(new JLabel("Training set name"), g); g.gridx = 1; p.add(name, g); g.gridy++;
        g.gridx = 0; p.add(new JLabel("Use"), g); g.gridx = 1; p.add(use, g); g.gridy++;
        g.gridx = 0; p.add(new JLabel("Role"), g); g.gridx = 1; p.add(role, g); g.gridy++;
        g.gridx = 0; g.gridwidth = 2; p.add(status, g); g.gridy++;
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        buttons.add(ok);
        buttons.add(cancelB);
        p.add(buttons, g);
        bySel.addActionListener(e -> validate.run());
        byPos.addActionListener(e -> validate.run());
        selection.addActionListener(e -> validate.run());
        posList.addListSelectionListener(e -> validate.run());
        boolean[] accepted = new boolean[1];
        ok.addActionListener(e -> {
            Path out = db.getDatasetDir().resolve(OptimizationLibrary.DIR).resolve(TRAINING_SETS).resolve(OptimizationLibrarySafe.name(name.getText().trim()));
            if (name.getText().trim().isEmpty() || java.nio.file.Files.exists(out)) {
                JOptionPane.showMessageDialog(dialog, name.getText().trim().isEmpty() ? "Name is required" : "A training set named " + name.getText().trim() + " already exists");
                return;
            }
            accepted[0] = true;
            dialog.dispose();
        });
        cancelB.addActionListener(e -> dialog.dispose());
        dialog.setContentPane(p);
        validate.run();
        dialog.setLocationRelativeTo(mainPanel);
        dialog.setVisible(true);
        if (!accepted[0]) {
            other.clearCache(true, true, true);
            return;
        }
        Path out = db.getDatasetDir().resolve(OptimizationLibrary.DIR).resolve(TRAINING_SETS).resolve(OptimizationLibrarySafe.name(name.getText().trim()));
        String sel = bySel.isSelected() ? otherSels.get(selection.getSelectedIndex()).getName() : null;
        List<String> positions = byPos.isSelected() ? posList.getSelectedValuesList() : Collections.emptyList();
        CuratedSetReference.ROLE r = CuratedSetReference.ROLE.valueOf((String) role.getSelectedItem());
        CuratedSetReference.USE u = CuratedSetReference.USE.valueOf((String) use.getSelectedItem());
        String daoType = db.getClass().getSimpleName().toLowerCase().contains("mapdb") ? "MapDB" : "ObjectBox";
        log("extracting curated data of " + other.getDBName() + " to " + out + " …");
        Thread t = new Thread(() -> {
            MasterDAO<?, ?> subset = null;
            try {
                Selection s = sel == null ? null : other.getSelectionDAO().getSelections().stream().filter(x -> x.getName().equals(sel)).findFirst().orElse(null);
                subset = bacmman.data_structure.SubsetDatasetExtractor.extract(other, s, positions, target, mapping, out, daoType, m -> SwingUtilities.invokeLater(() -> log(m)));
                CuratedSetReference ref = sel == null ? CuratedSetReference.ofPositions(positions, r) : CuratedSetReference.ofSelection(sel, r);
                ref.setDataset(out);
                ref.use = u;
                SwingUtilities.invokeLater(() -> {
                    setModel.sets.add(ref);
                    setModel.fireTableDataChanged();
                    updateButtons();
                    log("training set extracted: " + out);
                });
            } catch (Throwable e) {
                logger.error("Extraction failed", e);
                SwingUtilities.invokeLater(() -> log("extraction failed: " + e.getMessage()));
            } finally {
                if (subset != null) subset.clearCache(true, true, true);
                other.clearCache(true, true, true);
            }
        }, "TrainingSetExtraction");
        t.setDaemon(true);
        t.start();
    }

    static final String TRAINING_SETS = "training_sets";

    static class OptimizationLibrarySafe {
        static String name(String n) {
            return n.replaceAll("[\\\\/:*?\"<>|]", "_");
        }
    }

    // ---------- run ----------

    boolean running() {
        return future != null && !future.isDone();
    }

    void updateButtons() {
        boolean r = running();
        run.setEnabled(!r && chain() != null && !setModel.sets.isEmpty());
        addTask.setEnabled(chain() != null && !setModel.sets.isEmpty());
        pause.setEnabled(r);
        cancel.setEnabled(r);
        objectClass.setEnabled(!r);
    }

    void startRun() {
        MasterDAO<?, ?> db = db();
        int oc = objectClassIdx();
        if (db == null || oc < 0 || running()) return;
        if (db.getExperiment().getPath() == null) {
            JOptionPane.showMessageDialog(mainPanel, "The dataset must have a directory");
            return;
        }
        storeSettings();
        plot.clear();
        job = new OptimizationJob(db, oc, new ArrayList<>(setModel.sets), null)
                .setCachePreFilteredImages(cache.getSelected())
                .setLogger(s -> SwingUtilities.invokeLater(() -> log(s)))
                .setProgressListener(p -> SwingUtilities.invokeLater(() -> {
                    plot.add(p.evaluation, p.score.value, p.bestScore, p.stage);
                    status.setText(p.stage + " #" + p.stageEvaluation + "  best " + format(p.bestScore));
                    onProgress(p);
                }));
        if (hitl.isSelected()) {
            hitlRunStarted = true;
            copiedBest.clear();
        }
        String st = (String) stageChoice.getSelectedItem();
        if (STAGE_SEG.equals(st)) job.getRun().stages.add(OptimizationHint.STAGE.SEGMENTATION);
        else if (STAGE_TRACK.equals(st)) job.getRun().stages.add(OptimizationHint.STAGE.TRACKING);
        job.getRun().joint = STAGE_JOINT.equals(st);
        runObjectClass = oc;
        runReference = snapshot(db.getExperiment().getStructure(oc).getProcessingPipelineParameter());
        configurationWarned = false;
        configurationTimer.restart();
        job.publishInitialChain(); // processing chain at start in the library (unless already there)
        refreshLibrary();
        String exec = (String) executor.getSelectedItem();
        if (LOCAL.equals(exec)) {
            remoteRun = null;
            future = localExecutor.submit(job);
            status.setText("running (local)");
        } else {
            RemoteHost h = RemoteHosts.get(exec);
            if (h == null) {
                JOptionPane.showMessageDialog(mainPanel, "Unknown host: " + exec);
                return;
            }
            remoteRun = new SshOptimizationExecutor(h).setInstallConfirmation(msg -> confirmFromBackground(msg)).submit(job);
            future = remoteRun;
            status.setText("starting on " + h.getName());
        }
        pause.setText("Pause");
        watch(future);
        updateButtons();
    }

    /**
     * Asks the user from a background thread (waits for the answer)
     */
    boolean confirmFromBackground(String message) {
        boolean[] res = new boolean[1];
        Runnable ask = () -> res[0] = JOptionPane.showConfirmDialog(mainPanel, message, "Parameter Tuning", JOptionPane.YES_NO_OPTION) == JOptionPane.YES_OPTION;
        if (SwingUtilities.isEventDispatchThread()) ask.run();
        else try {
            SwingUtilities.invokeAndWait(ask);
        } catch (Exception e) {
            return false;
        }
        return res[0];
    }

    /**
     * Adds the current optimization request to the task list of bacmman (snapshot of the settings, curated data, stages and host)
     */
    void addToTaskList() {
        MasterDAO<?, ?> db = db();
        int oc = objectClassIdx();
        if (db == null || oc < 0 || GUI.getInstance() == null) return;
        storeSettings();
        OptimizationRun request = new OptimizationRun();
        request.objectClass = db.getExperiment().getStructure(oc).getName();
        request.objectClassIdx = oc;
        request.dataset = db.getDatasetDir().toAbsolutePath().toString();
        request.settings.setContentFrom(chain().getOptimizationSettings());
        setModel.sets.forEach(x -> request.curatedSets.add(CuratedSetReference.fromJSONEntry(x.toJSONEntry())));
        String st = (String) stageChoice.getSelectedItem();
        if (STAGE_SEG.equals(st)) request.stages.add(OptimizationHint.STAGE.SEGMENTATION);
        else if (STAGE_TRACK.equals(st)) request.stages.add(OptimizationHint.STAGE.TRACKING);
        request.joint = STAGE_JOINT.equals(st);
        String exec = (String) executor.getSelectedItem();
        OptimizationTask task = new OptimizationTask().setDir(db.getDatasetDir().toAbsolutePath().toString()).setRequest(request, LOCAL.equals(exec) ? null : exec, cache.getSelected()); // the task opens the dataset when it runs (the task runner closes the dataset of the GUI)
        GUI.getInstance().appendTask(task);
        log("added to the task list: " + task);
    }

    void watch(Future<OptimizationRun> f) {
        Thread t = new Thread(() -> {
            OptimizationRun res = null;
            String error = null;
            try {
                res = f.get();
            } catch (Exception e) {
                error = e.getMessage();
            }
            OptimizationRun fres = res;
            String ferror = error;
            SwingUtilities.invokeLater(() -> {
                status.setText(fres != null ? fres.status.name().toLowerCase() + (fres.message == null ? "" : ": " + fres.message) : "failed: " + ferror);
                updateButtons();
                if (restartPending) {
                    restartPending = false;
                    if (hitl.isSelected()) {
                        log("HITL: " + restartReason + ": the optimization restarts from the current configuration");
                        startRun();
                    }
                }
                refreshLibrary();
                if (fres != null) selectRun(fres.name);
            });
        }, "ParameterTuningWatcher");
        t.setDaemon(true);
        t.start();
    }

    void togglePause() {
        boolean pausing = pause.getText().equals("Pause");
        try {
            if (remoteRun != null) remoteRun.sendCommand(pausing ? JobControl.COMMAND.pause : JobControl.COMMAND.resume);
            else if (job != null) {
                if (pausing) job.pause();
                else job.resume();
            }
            pause.setText(pausing ? "Resume" : "Pause");
            status.setText(pausing ? "paused (after the current evaluation)" : "running");
        } catch (IOException e) {
            log("could not send command: " + e.getMessage());
        }
    }

    void cancelRun() {
        if (remoteRun != null) remoteRun.cancel(true);
        else if (job != null) job.cancel();
        status.setText("cancelling: the best values evaluated so far are kept");
    }

    void log(String s) {
        Core.userLog("[Parameter Tuning] " + s); // main log of bacmman
    }

    // ---------- library ----------

    OptimizationLibrary library() {
        MasterDAO<?, ?> db = db();
        return db == null || db.getDatasetDir() == null ? null : new OptimizationLibrary(db.getDatasetDir());
    }

    /**
     * Library of optimized processing chains of the object class: configuration library restricted to the processing chain of the object class vs the local repository of its optimization runs
     */
    void refreshLibrary() {
        MasterDAO<?, ?> db = db();
        String oc = (String) objectClass.getSelectedItem();
        OptimizationLibrary lib = library();
        libraryContainer.removeAll();
        if (configurationLibrary != null) configurationLibrary = null;
        if (db != null && oc != null && lib != null) {
            try {
                configurationLibrary = new bacmman.ui.gui.configurationIO.ConfigurationLibrary(db, Core.getCore().getGithubGateway(), null, () -> {
                    ProcessingChain pc = chain();
                    if (pc != null && GUI.getInstance() != null) GUI.getInstance().processingChainChanged(pc);
                    refreshParameters();
                }, GUI.getInstance(), "_PARAMETER_TUNING").restrict(lib.getLibraryRepository(oc), oc);
                libraryContainer.add(configurationLibrary.getMainPanel(), BorderLayout.CENTER);
            } catch (RuntimeException e) {
                logger.error("Could not display the library", e);
            }
        }
        libraryContainer.revalidate();
        libraryContainer.repaint();
    }

    void selectRun(String name) {
        if (configurationLibrary != null) configurationLibrary.reloadRepository();
    }

    static String describe(OptimizationRun r) {
        StringBuilder sb = new StringBuilder(r.name).append("  ").append(r.status.name().toLowerCase());
        if (r.remoteHost != null) sb.append(" @").append(r.remoteHost);
        r.metrics.forEach((k, m) -> {
            if (k.endsWith("/test") || k.endsWith("/train")) {
                Double i = m.get("initial"), o = m.get("optimized");
                if (o != null) sb.append("  ").append(k.replace(" stage", "")).append(": ").append(i == null ? "" : format(i) + "→").append(format(o));
            }
        });
        return sb.toString();
    }

    static String details(OptimizationRun r) {
        if (r == null) return null;
        StringBuilder sb = new StringBuilder("<html>");
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm");
        sb.append("<b>").append(r.name).append("</b> — ").append(r.status).append(r.message == null ? "" : " (" + r.message + ")").append("<br>");
        if (r.started > 0) sb.append("started ").append(f.format(new Date(r.started))).append(r.finished > 0 ? ", finished " + f.format(new Date(r.finished)) : "").append(", ").append(r.evaluations).append(" evaluations<br>");
        if (r.remoteHost != null) sb.append("host ").append(r.remoteHost).append(": ").append(r.remoteRunDir).append(" (pid ").append(r.remotePid).append(")<br>");
        sb.append("curated data: ").append(r.curatedSets.stream().map(Object::toString).collect(Collectors.joining("; "))).append("<br>");
        r.optimizedValues.forEach((p, v) -> sb.append("&nbsp;&nbsp;").append(String.join(" › ", p)).append(": ").append(r.initialValues.containsKey(p) ? bacmman.processing.optimization.OptimizationRun.describeValue(r.initialValues.get(p)) : "?").append(" → ").append(bacmman.processing.optimization.OptimizationRun.describeValue(v)).append("<br>"));
        if (r.calibrationQ50 != null) sb.append("quality calibration: q50=").append(format(r.calibrationQ50)).append(" slope=").append(format(r.calibrationSlope)).append("<br>");
        r.metrics.forEach((k, m) -> sb.append(k).append(": ").append(m.entrySet().stream().map(e -> e.getKey() + "=" + format(e.getValue())).collect(Collectors.joining(", "))).append("<br>"));
        return sb.append("</html>").toString();
    }

    /**
     * Follows a remote run started before (e.g. in a previous session of the application)
     */
    void attachRun() {
        OptimizationLibrary lib = library();
        String oc = (String) objectClass.getSelectedItem();
        if (lib == null || oc == null) return;
        if (running()) {
            JOptionPane.showMessageDialog(mainPanel, "A run is already followed");
            return;
        }
        List<OptimizationRun> remote = new ArrayList<>();
        try {
            for (String n : lib.listRuns(oc)) {
                OptimizationRun r = lib.readRun(oc, n);
                if (r.remoteHost != null && (r.status == OptimizationRun.STATUS.RUNNING || r.status == OptimizationRun.STATUS.CREATED)) remote.add(r);
            }
        } catch (IOException e) {
            logger.error("Could not list runs", e);
        }
        if (remote.isEmpty()) {
            JOptionPane.showMessageDialog(mainPanel, "No remote run in progress for " + oc);
            return;
        }
        JComboBox<String> runs = new JComboBox<>(remote.stream().map(r -> r.name + " @" + r.remoteHost).toArray(String[]::new));
        if (JOptionPane.showConfirmDialog(mainPanel, runs, "Attach remote run", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
        OptimizationRun r = remote.get(runs.getSelectedIndex());
        plot.clear();
        remoteRun = SshOptimizationExecutor.attach(r, lib, p -> SwingUtilities.invokeLater(() -> {
            plot.add(p.evaluation, p.score.value, p.bestScore, p.stage);
            status.setText(p.stage + " #" + p.stageEvaluation + "  best " + format(p.bestScore));
        }), s -> SwingUtilities.invokeLater(() -> log(s)), 3);
        if (remoteRun == null) {
            JOptionPane.showMessageDialog(mainPanel, "Host " + r.remoteHost + " is not configured");
            return;
        }
        job = null;
        future = remoteRun;
        status.setText("attached to " + r.remoteHost);
        watch(future);
        updateButtons();
    }

    // ---------- hosts ----------

    /**
     * Dialog listing the remote hosts: add, edit (also by double-click), install bacmman, check, remove
     */
    void editHosts() {
        editHosts(mainPanel, this::db);
        focusGained();
    }

    /**
     * Dialog listing the remote hosts (also used by the training tab): add, edit (also by double-click), install bacmman, check, remove
     * @param db open dataset (installation of bacmman: libraries needed by its configuration), may supply null
     */
    public static void editHosts(Component parent, java.util.function.Supplier<MasterDAO<?, ?>> db) {
        JDialog d = new JDialog(SwingUtilities.getWindowAncestor(parent), "Remote hosts (ssh, key authentication)", Dialog.ModalityType.APPLICATION_MODAL);
        DefaultListModel<RemoteHost> model = new DefaultListModel<>();
        Runnable reload = () -> {
            model.clear();
            RemoteHosts.list().forEach(model::addElement);
        };
        reload.run();
        JList<RemoteHost> list = new JList<>(model);
        list.setCellRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> l, Object value, int index, boolean isSelected, boolean cellHasFocus) {
                RemoteHost h = (RemoteHost) value;
                String text = h.getName() + "  (" + h.getDestination() + ", " + h.getWorkDir() + ")" + (h.getClasspath() == null ? "  — bacmman not installed" : "");
                return super.getListCellRendererComponent(l, text, index, isSelected, cellHasFocus);
            }
        });
        JTextArea out = new JTextArea(8, 60);
        out.setEditable(false);
        JButton add = new JButton("Add…"), edit = new JButton("Edit…"), install = new JButton("Install bacmman"), check = new JButton("Check"), remove = new JButton("Remove"), close = new JButton("Close");
        install.setToolTipText("Copies to the host the libraries of this application needed by the open dataset (core, database module, modules of its plugins and their dependencies; only missing or changed jars), sets the classpath of the host, then checks that the classes load on the host");
        check.setToolTipText("Checks ssh, work directory, java, docker, and the bacmman installation (missing or changed libraries are listed and can be synchronized)");
        Runnable enable = () -> {
            boolean sel = list.getSelectedValue() != null;
            edit.setEnabled(sel);
            install.setEnabled(sel);
            check.setEnabled(sel);
            remove.setEnabled(sel);
        };
        list.addListSelectionListener(e -> enable.run());
        Runnable doEdit = () -> {
            RemoteHost h = list.getSelectedValue();
            if (h == null) return;
            RemoteHost e = editHost(parent, h);
            if (e != null) RemoteHosts.save(e);
            reload.run();
        };
        list.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override
            public void mouseClicked(java.awt.event.MouseEvent e) {
                if (e.getClickCount() == 2) doEdit.run();
            }
        });
        add.addActionListener(e -> {
            RemoteHost h = editHost(parent, null);
            if (h != null) RemoteHosts.save(h);
            reload.run();
        });
        edit.addActionListener(e -> doEdit.run());
        remove.addActionListener(e -> {
            RemoteHost h = list.getSelectedValue();
            if (h != null && JOptionPane.showConfirmDialog(d, "Remove host " + h.getName() + "? (nothing is deleted on the host)", "Remove host", JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION) RemoteHosts.remove(h.getName());
            reload.run();
        });
        Consumer<String> print = s -> SwingUtilities.invokeLater(() -> {
            out.append(s + "\n");
            out.setCaretPosition(out.getDocument().getLength());
        });
        java.util.function.BiConsumer<String, Runnable> background = (what, task) -> {
            for (JButton b : new JButton[]{add, edit, install, check, remove, close}) b.setEnabled(false);
            print.accept(what + "…");
            Thread t = new Thread(() -> {
                try {
                    task.run();
                } catch (RuntimeException ex) {
                    print.accept("error: " + ex.getMessage());
                } finally {
                    SwingUtilities.invokeLater(() -> {
                        add.setEnabled(true);
                        close.setEnabled(true);
                        reload.run();
                        enable.run();
                    });
                }
            }, "RemoteHostTask");
            t.setDaemon(true);
            t.start();
        };
        // installation: minimal set of libraries for the open dataset, verified by loading its classes on the host
        java.util.function.BiConsumer<RemoteHost, Boolean> sync = (h, askFirst) -> {
            RemoteInstaller.LocalClasspath cp = RemoteInstaller.collect();
            RemoteInstaller.Required req = RemoteInstaller.required(cp, db.get());
            if (db.get() == null) print.accept("  no dataset open: only bacmman core and its dependencies are considered");
            RemoteInstaller.Diff diff;
            try {
                diff = RemoteInstaller.diff(h, req);
            } catch (IOException ex) {
                print.accept("  could not read the installation: " + ex.getMessage());
                return;
            }
            print.accept("  libraries needed" + (db.get() == null ? "" : " for dataset " + db.get().getDBName()) + ": " + req + "; installation: " + diff);
            diff.missing.forEach(j -> print.accept("    missing: " + j.getFileName()));
            diff.changed.forEach(j -> print.accept("    changed: " + j.getFileName()));
            boolean doInstall = !diff.upToDate() || h.getClasspath() == null;
            if (doInstall && askFirst) doInstall = confirm(d, "Synchronize " + h.getName() + ": " + diff + "?");
            try {
                if (doInstall) {
                    RemoteInstaller.install(h, req, print);
                    RemoteHosts.save(h);
                }
                if (h.getClasspath() == null) return;
                print.accept("  verifying that bacmman and the plugins of the dataset load on " + h.getName() + "…");
                List<String> errors = RemoteInstaller.verify(h, req);
                if (errors.isEmpty()) {
                    print.accept("  OK: " + req.classes.size() + " classes loaded");
                    return;
                }
                errors.forEach(err -> print.accept("    " + err));
                if (confirm(d, errors.size() + " class(es) could not be loaded on " + h.getName() + " (a dependency is missing from the minimal installation).\nInstall all the libraries of this application (" + cp + ")?")) {
                    RemoteInstaller.Required all = RemoteInstaller.all(cp, req);
                    RemoteInstaller.install(h, all, print);
                    RemoteHosts.save(h);
                    List<String> errors2 = RemoteInstaller.verify(h, all);
                    print.accept(errors2.isEmpty() ? "  OK after full installation" : "  still not loaded: " + errors2);
                }
            } catch (IOException ex) {
                print.accept("  installation failed: " + ex.getMessage());
            }
        };
        check.addActionListener(e -> {
            RemoteHost h = list.getSelectedValue();
            if (h == null) return;
            background.accept("checking " + h.getName(), () -> {
                Map<String, String> res = h.check();
                res.forEach((k, v) -> print.accept("  " + k + ": " + (v == null ? "OK" : v)));
                if (res.get("ssh") == null) sync.accept(h, true);
            });
        });
        install.addActionListener(e -> {
            RemoteHost h = list.getSelectedValue();
            if (h == null) return;
            background.accept("installing bacmman on " + h.getName(), () -> sync.accept(h, true));
        });
        close.addActionListener(e -> d.dispose());
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT));
        for (JButton b : new JButton[]{add, edit, install, check, remove, close}) buttons.add(b);
        JPanel content = new JPanel(new BorderLayout(4, 4));
        content.add(new JScrollPane(list), BorderLayout.NORTH);
        content.add(buttons, BorderLayout.CENTER);
        content.add(new JScrollPane(out), BorderLayout.SOUTH);
        d.setContentPane(content);
        enable.run();
        d.pack();
        d.setLocationRelativeTo(parent);
        d.setVisible(true);
        
    }

    /**
     * Confirmation from a background thread (shown on the event dispatch thread)
     */
    static boolean confirm(Component parent, String message) {
        boolean[] res = new boolean[1];
        try {
            SwingUtilities.invokeAndWait(() -> res[0] = JOptionPane.showConfirmDialog(parent, message, "Remote host", JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION);
        } catch (Exception e) {
            return false;
        }
        return res[0];
    }

    RemoteHost editHost(RemoteHost h) {
        return editHost(mainPanel, h);
    }

    /**
     * Dialog to add (h == null) or edit a remote host. The host is not saved
     * @return the new host configuration, or null if cancelled
     */
    public static RemoteHost editHost(Component mainPanel, RemoteHost h) {
        JTextField name = new JTextField(h == null ? "" : h.getName()), dest = new JTextField(h == null ? "" : h.getDestination()), work = new JTextField(h == null ? "" : h.getWorkDir()),
                java = new JTextField(h == null ? "java" : h.getJavaCommand()), opts = new JTextField(h == null ? "-Xmx16g" : (h.getJavaOptions() == null ? "" : h.getJavaOptions())), cp = new JTextField(h == null || h.getClasspath() == null ? "" : h.getClasspath(), 30);
        work.setToolTipText("Directory on the host where datasets and runs are copied, e.g. ~/bacmman-remote or /storage/bacmman-remote (relative paths are relative to the home directory)");
        JTextField pyEnv = new JTextField(h == null || h.getPythonEnvDir().equals(h.getDefaultPythonEnvDir()) ? "" : h.getPythonEnvDir());
        pyEnv.setToolTipText("Folder of the host where python environments are installed, when training runs without Docker (Container: Python Environment). Leave empty to use the folder " + RemoteHost.DEFAULT_PYTHON_ENV_SUBDIR + " of the Work directory (default), so that all files of BACMMAN on the host are in the same folder. Several GB per environment; downloaded packages are shared by the environments of a folder");
        cp.setToolTipText("Classpath of a bacmman installation on the host, of the same version as this one, e.g. ~/bacmman-remote/lib/*. Leave empty and use Install bacmman to copy the libraries of this application");
        JPanel p = new JPanel(new GridLayout(0, 2, 4, 4));
        p.add(new JLabel("Name *"));
        p.add(name);
        p.add(new JLabel("ssh destination (alias or user@host) *"));
        p.add(dest);
        p.add(new JLabel("Work directory on the host *"));
        p.add(work);
        p.add(new JLabel("Python environments folder (empty: dl-env in the work directory)"));
        p.add(pyEnv);
        p.add(new JLabel("Java command"));
        p.add(java);
        p.add(new JLabel("Java options"));
        p.add(opts);
        p.add(new JLabel("bacmman classpath on the host (set by Install bacmman)"));
        p.add(cp);
        while (true) {
            if (JOptionPane.showConfirmDialog(mainPanel, p, h == null ? "Add remote host" : "Edit remote host", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return null;
            List<String> missing = new ArrayList<>();
            if (name.getText().trim().isEmpty()) missing.add("name");
            if (dest.getText().trim().isEmpty()) missing.add("ssh destination");
            if (work.getText().trim().isEmpty()) missing.add("work directory");
            if (java.getText().trim().isEmpty()) java.setText("java");
            if (!missing.isEmpty()) {
                JOptionPane.showMessageDialog(mainPanel, "Required: " + String.join(", ", missing), "Remote host", JOptionPane.WARNING_MESSAGE);
                continue;
            }
            if (h == null && RemoteHosts.get(name.getText().trim()) != null) {
                JOptionPane.showMessageDialog(mainPanel, "A host named " + name.getText().trim() + " already exists", "Remote host", JOptionPane.WARNING_MESSAGE);
                continue;
            }
            break;
        }
        if (h != null && !h.getName().equals(name.getText().trim())) RemoteHosts.remove(h.getName());
        return new RemoteHost(name.getText().trim(), dest.getText().trim()).setWorkDir(work.getText().trim()).setJava(java.getText().trim(), opts.getText().trim().isEmpty() ? null : opts.getText().trim(), cp.getText().trim().isEmpty() ? null : cp.getText().trim()).setPythonEnvDir(pyEnv.getText());
    }

    // ---------- lifecycle ----------

    /**
     * @return false if the user does not want to close (a local run is running)
     */
    static String shortcut(bacmman.ui.Shortcuts.ACTION a, String defaultKey) {
        try {
            if (GUI.getInstance() != null && GUI.getInstance().getShortcuts() != null) return describe(a, GUI.getInstance().getShortcuts());
        } catch (RuntimeException e) { }
        return defaultKey;
    }

    static String describe(bacmman.ui.Shortcuts.ACTION a, bacmman.ui.Shortcuts sc) {
        KeyStroke k = sc.getKeyStroke(a);
        if (k == null) return "none";
        String m = java.awt.event.InputEvent.getModifiersExText(k.getModifiers());
        return (m.isEmpty() ? "" : m + " + ") + java.awt.event.KeyEvent.getKeyText(k.getKeyCode());
    }

    // ---------- human in the loop ----------

    void setHITL(boolean on) {
        if (hitl.isSelected() != on) hitl.setSelected(on);
        if (on) {
            copiedBest.clear();
            hitlRunStarted = running();
            trackCuratedSelections();
            if (curationListener == null) {
                curationListener = (selection, change, position, objects) -> {
                    if (nextFramesProcessing != null && nextFramesProcessing.isOwnWrite()) return; // written by the background processing
                    if (selection == null || !curatedSelectionNames().contains(selection.getName())) return;
                    SwingUtilities.invokeLater(() -> {
                        restartReason = "curated data changed";
                        restartTimer.restart();
                    });
                };
                bacmman.data_structure.SelectionTracker.addListener(curationListener);
            }
            log("HITL mode on: new best configurations are copied to the processing chain of " + objectClass.getSelectedItem());
        } else {
            copyTimer.stop();
            restartTimer.stop();
            runReference = running() ? snapshot(chainOf(runObjectClass)) : null; // HITL copies stop: later changes are user changes
            restartPending = false;
            if (curationListener != null) bacmman.data_structure.SelectionTracker.removeListener(curationListener);
            curationListener = null;
        }
    }

    /** names of the curated selections of the current dataset */
    Set<String> curatedSelectionNames() {
        return setModel.sets.stream().filter(r -> r.dataset == null && r.selection != null).map(r -> r.selection).collect(Collectors.toSet());
    }

    /** curated selections are tracked (see {@link bacmman.data_structure.SelectionTracker}) so that their modifications are notified */
    void trackCuratedSelections() {
        MasterDAO<?, ?> db = db();
        if (db == null || db.getSelectionDAO() == null) return;
        for (String name : curatedSelectionNames()) {
            Selection sel = db.getSelectionDAO().getSelections().stream().filter(x -> x.getName().equals(name)).findFirst().orElse(null);
            if (sel != null && !sel.isTracked()) {
                sel.setTracked(true);
                db.getSelectionDAO().store(sel);
            }
        }
    }

    void onProgress(bacmman.processing.optimization.ProcessingOptimizer.Progress p) {
        if (!hitl.isSelected() || p.score == null || p.score.value > p.bestScore) return;
        Double last = copiedBest.get(p.stage);
        if (last == null && p.stageEvaluation <= 1) { // first evaluation of the stage: values of the processing chain
            copiedBest.put(p.stage, p.bestScore);
            return;
        }
        if (last != null && p.bestScore >= last) return;
        copiedBest.put(p.stage, p.bestScore);
        pendingBest = p;
        copyTimer.restart(); // several improvements in a short time: only the last one is copied
    }

    void copyPendingBest() {
        bacmman.processing.optimization.ProcessingOptimizer.Progress p = pendingBest;
        pendingBest = null;
        ProcessingChain pc = chain();
        if (p == null || pc == null || !hitl.isSelected()) return;
        Map<List<String>, Object> values = p.pathValues != null ? p.pathValues : valuesByPath(p.values);
        if (values.isEmpty()) return;
        List<List<String>> unresolved = OptimizationRun.setValues(pc, values);
        if (runReference != null && pc == chainOf(runObjectClass)) runReference = snapshot(pc); // not a change of the user
        if (GUI.getInstance() != null) GUI.getInstance().processingChainChanged(pc);
        refreshParameters();
        log("HITL: best configuration of the " + p.stage + " stage (score " + format(p.bestScore) + ") copied to the processing chain" + (unresolved.isEmpty() ? "" : "; not set: " + unresolved));
        if (nextFramesProcessing != null && nextFramesProcessing.isRunning() || nextFramesProcessing != null && nextFramesProcessing.isFinished()) nextFramesProcessing.configurationChanged();
    }

    /** values by name (e.g. progress of a remote run) → values by path of the optimized parameters of the table */
    Map<List<String>, Object> valuesByPath(Map<String, Object> values) {
        Map<List<String>, Object> res = new LinkedHashMap<>();
        Map<String, List<List<String>>> byName = new HashMap<>();
        for (OptimizationSettings.Resolved r : parameterModel.rows) if (r.spec.isOptimized()) byName.computeIfAbsent(r.spec.getName(), n -> new ArrayList<>()).add(r.spec.getPath());
        values.forEach((n, v) -> {
            List<List<String>> paths = byName.get(n);
            if (paths != null && paths.size() == 1) res.put(paths.get(0), v instanceof Number ? ((Number) v).doubleValue() : v);
        });
        return res;
    }

    /** restarts the HITL optimization on the current curated data and configuration (after a change of the curated data or of the configuration, see {@link #restartReason}) */
    void restartHITL() {
        if (!hitl.isSelected() || !hitlRunStarted) return;
        if (running()) {
            if (restartPending) return;
            restartPending = true;
            log("HITL: " + restartReason + ": the optimization is stopped and will restart");
            cancelRun();
        } else {
            log("HITL: " + restartReason + ": the optimization restarts from the current configuration");
            startRun();
        }
    }

    /** JSON of the processing chain (with its optimization settings and library link), compared to detect changes */
    static Object snapshot(ProcessingChain pc) {
        return pc == null ? null : pc.toJSONEntry();
    }

    /**
     * Compares the processing chain of the running optimization with its configuration at start (or at the last HITL copy). If the user changed it:
     * a normal run is not affected (it works on a copy): a warning is shown once; in HITL mode the optimization restarts from the new configuration
     */
    void checkConfiguration() {
        MasterDAO<?, ?> db = db();
        if (!running() || runReference == null || db == null || runObjectClass < 0 || runObjectClass >= db.getExperiment().getStructureCount()) {
            if (!running()) configurationTimer.stop();
            return;
        }
        ProcessingChain pc = db.getExperiment().getStructure(runObjectClass).getProcessingPipelineParameter();
        Object current = snapshot(pc);
        if (current.equals(runReference)) return;
        runReference = current;
        if (hitl.isSelected() && hitlRunStarted) {
            restartReason = "configuration changed";
            restartTimer.restart(); // edits in a short time: one restart
        } else if (!configurationWarned) {
            configurationWarned = true;
            String msg = "The processing chain of " + db.getExperiment().getStructure(runObjectClass).getName() + " changed during the optimization: the running optimization does not use the change (it works on the configuration at start; applying its result only sets the optimized parameters)";
            log(msg);
            status.setText("configuration changed since start");
            bacmman.utils.Utils.displayTemporaryMessage(msg, 8000);
        }
    }

    /**
     * Starts the background segmentation / tracking of the frames that follow the displayed frame of the active hyperstack, or the last selected object of the active kymograph (see {@link NextFramesProcessing})
     */
    public void processNextFrames() {
        MasterDAO<?, ?> db = db();
        int oc = objectClassIdx();
        if (db == null || oc < 0) {
            bacmman.utils.Utils.displayTemporaryMessage("Next frames: select an object class in the Parameter Tuning tab", 5000);
            return;
        }
        bacmman.ui.gui.image_interaction.ImageWindowManager iwm = bacmman.ui.gui.image_interaction.ImageWindowManagerFactory.getImageManager();
        bacmman.image.Image im = iwm.getDisplayer().getCurrentImage();
        bacmman.ui.gui.image_interaction.InteractiveImage ii = im == null ? null : iwm.getInteractiveImage(im);
        if (!(ii instanceof bacmman.ui.gui.image_interaction.TimeLapseInteractiveImage)) {
            bacmman.utils.Utils.displayTemporaryMessage("Next frames: the active image must be a hyperstack or a kymograph", 5000);
            return;
        }
        List<bacmman.data_structure.SegmentedObject> parents = ii.getParents();
        int parentOC = db.getExperiment().getStructure(oc).getParentStructure();
        if (parents.isEmpty() || parents.get(0).getStructureIdx() != parentOC) {
            bacmman.utils.Utils.displayTemporaryMessage("Next frames: the active image does not display parents of " + objectClass.getSelectedItem() + " (" + (parentOC < 0 ? "root" : db.getExperiment().getStructure(parentOC).getName()) + ")", 5000);
            return;
        }
        int startFrame;
        if (ii instanceof bacmman.ui.gui.image_interaction.HyperStack) {
            int slice = iwm.getDisplayer().getFrame(im);
            startFrame = parents.get(Math.max(0, Math.min(slice, parents.size() - 1))).getFrame() + 1;
        } else {
            List<bacmman.data_structure.SegmentedObject> selected = iwm.getSelectedLabileObjects(im);
            if (selected.isEmpty()) {
                bacmman.utils.Utils.displayTemporaryMessage("Next frames: select an object on the kymograph: processing starts after the last selected object", 5000);
                return;
            }
            startFrame = selected.stream().mapToInt(bacmman.data_structure.SegmentedObject::getFrame).max().getAsInt() + 1;
        }
        List<bacmman.data_structure.SegmentedObject> track = bacmman.data_structure.SegmentedObjectUtils.getTrack(parents.get(0).getTrackHead());
        // a new start erases the state of the previous processing (edited frames included): its pending writes are discarded
        if (nextFramesProcessing != null) nextFramesProcessing.abort();
        nextFramesProcessing = null;
        bacmman.data_structure.FrameWindowProcessor.ACTION action = frameAction.getSelectedIndex() == 1 ? bacmman.data_structure.FrameWindowProcessor.ACTION.SEGMENT : (frameAction.getSelectedIndex() == 2 ? bacmman.data_structure.FrameWindowProcessor.ACTION.TRACK : bacmman.data_structure.FrameWindowProcessor.ACTION.SEGMENT_AND_TRACK);
        bacmman.data_structure.FrameWindowProcessor proc;
        try {
            proc = new bacmman.data_structure.FrameWindowProcessor(db, oc, track).setAction(action).setContextFrames((Integer) contextFrames.getValue()).setProtectedObjects(curatedObjects(db));
        } catch (RuntimeException e) {
            bacmman.utils.Utils.displayTemporaryMessage("Next frames: " + e.getMessage(), 5000);
            return;
        }
        int startIdx = proc.indexOfFrame(startFrame);
        if (startIdx >= track.size()) {
            bacmman.utils.Utils.displayTemporaryMessage("Next frames: no frame after frame " + (startFrame - 1), 5000);
            return;
        }
        String position = track.get(0).getPositionName();
        int ocIdx = oc;
        nextFramesProcessing = new NextFramesProcessing(db, proc, startIdx, (Integer) windowSize.getValue(), () -> currentPipeline(db, ocIdx),
                msg -> SwingUtilities.invokeLater(() -> {
                    log("next frames: " + msg);
                    nextFramesStatus.setText(msg);
                }),
                w -> SwingUtilities.invokeLater(() -> {
                    iwm.resetObjects(position, ocIdx);
                    GUI.updateRoiDisplayForSelections();
                    if (GUI.getInstance() != null && GUI.getInstance().getTrackTrees() != null) GUI.getInstance().getTrackTrees().updateTrackTree();
                }));
        log("next frames: " + action.name().toLowerCase().replace('_', ' ') + " of " + objectClass.getSelectedItem() + " from frame " + startFrame + " (" + track.get(0).getTrackHead() + "), windows of " + windowSize.getValue() + " frames");
        nextFramesProcessing.start();
    }

    // ---------- annotation review ----------

    /**
     * @return matching between curated and candidate objects: that of the objectives of the optimization settings (tracking, then segmentation), or of the default objectives of the pipeline
     */
    static bacmman.processing.tracking_evaluation.ObjectMatcher reviewMatcher(ProcessingChain pc) {
        java.util.List<Object> objectives = new ArrayList<>();
        bacmman.plugins.OptimizationProblem tp = pc.getOptimizationSettings().getProblem(pc, OptimizationHint.STAGE.TRACKING), sp = pc.getOptimizationSettings().getProblem(pc, OptimizationHint.STAGE.SEGMENTATION);
        if (tp instanceof bacmman.plugins.TrackingProblem) objectives.add(((bacmman.plugins.TrackingProblem) tp).getObjective());
        if (sp instanceof bacmman.plugins.SegmentationProblem) objectives.add(((bacmman.plugins.SegmentationProblem) sp).getObjective());
        bacmman.plugins.ProcessingPipeline p = pc.instantiatePlugin();
        java.util.List<Object> plugins = new ArrayList<>();
        if (p instanceof bacmman.plugins.ProcessingPipelineWithTracking) plugins.add(((bacmman.plugins.ProcessingPipelineWithTracking<?, ?>) p).getTracker());
        plugins.add(p);
        for (Object o : plugins) if (o instanceof bacmman.plugins.OptimizationObjectiveProvider) {
            objectives.add(((bacmman.plugins.OptimizationObjectiveProvider) o).getTrackingObjective());
            objectives.add(((bacmman.plugins.OptimizationObjectiveProvider) o).getSegmentationObjective());
        }
        for (Object o : objectives) {
            if (o instanceof bacmman.plugins.plugins.optimization.AOGMObjective) return ((bacmman.plugins.plugins.optimization.AOGMObjective) o).getMatcher();
            if (o instanceof bacmman.plugins.plugins.optimization.SpotDetectionObjective) return ((bacmman.plugins.plugins.optimization.SpotDetectionObjective) o).getMatcher();
        }
        throw new IllegalArgumentException("No matching between curated and candidate objects: set a spot detection or AOGM objective in the optimization settings");
    }

    /**
     * Creates selections of curated objects that may be wrongly annotated (see {@link bacmman.processing.optimization.AnnotationReview}), in the background
     */
    void reviewAnnotations() {
        MasterDAO<?, ?> db = db();
        int oc = objectClassIdx();
        ProcessingChain pc = chain();
        if (db == null || oc < 0 || pc == null) return;
        if (reviewThread != null && reviewThread.isAlive()) {
            reviewStatus.setText("a review is running");
            return;
        }
        PluginParameter<bacmman.plugins.ProcessingPipeline> pipeline = pc.duplicate();
        if (!bacmman.processing.optimization.AnnotationReview.isSupported(pipeline)) {
            JOptionPane.showMessageDialog(mainPanel, "No plugin of the processing pipeline of " + objectClass.getSelectedItem() + " gives probabilities to review curated data (e.g. DistanceTracker)", "Review annotations", JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (setModel.sets.isEmpty()) {
            JOptionPane.showMessageDialog(mainPanel, "No curated data: add curated selections or positions", "Review annotations", JOptionPane.WARNING_MESSAGE);
            return;
        }
        bacmman.processing.tracking_evaluation.ObjectMatcher matcher;
        try {
            matcher = reviewMatcher(pc);
        } catch (RuntimeException e) {
            JOptionPane.showMessageDialog(mainPanel, e.getMessage(), "Review annotations", JOptionPane.WARNING_MESSAGE);
            return;
        }
        bacmman.processing.optimization.AnnotationReview.MODE mode = reviewMode.getSelectedIndex() == 1 ? bacmman.processing.optimization.AnnotationReview.MODE.CROSS_VALIDATED : bacmman.processing.optimization.AnnotationReview.MODE.CURRENT;
        int folds = (Integer) reviewFolds.getValue();
        double threshold = ((Number) reviewThreshold.getValue()).doubleValue();
        boolean missed = reviewMissed.isSelected();
        List<bacmman.processing.optimization.CuratedSetReference> refs = new ArrayList<>(setModel.sets);
        review.setEnabled(false);
        reviewStatus.setText("reviewing…");
        java.util.function.Consumer<String> out = s -> SwingUtilities.invokeLater(() -> log(s));
        reviewThread = new Thread(() -> {
            String status;
            try {
                bacmman.plugins.ProcessingPipeline.PARENT_TRACK_MODE trackMode = bacmman.plugins.ProcessingPipeline.parentTrackMode(pipeline.instantiatePlugin());
                List<bacmman.processing.optimization.CuratedTracks.Track> seg = new ArrayList<>(), trk = new ArrayList<>();
                Map<bacmman.processing.optimization.CuratedTracks.Track, Selection> selections = new HashMap<>();
                for (bacmman.processing.optimization.CuratedSetReference ref : refs) {
                    if (ref.dataset != null) {
                        out.accept("annotation review: " + ref + " is skipped (curated data of another dataset)");
                        continue;
                    }
                    bacmman.processing.optimization.CuratedTracks ct = ref.load(db, new HashMap<>(), oc, trackMode);
                    Selection sel = ref.selection == null ? null : db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals(ref.selection)).findAny().orElse(null);
                    for (bacmman.processing.optimization.CuratedTracks.Track t : ct.getTracks()) {
                        if (ref.use.segmentation()) seg.add(t);
                        if (ref.use.tracking()) trk.add(t);
                        if (sel != null) selections.put(t, sel);
                    }
                }
                bacmman.processing.optimization.AnnotationReview.Result res = new bacmman.processing.optimization.AnnotationReview(pipeline, oc, matcher)
                        .setMode(mode).setFolds(folds).setThreshold(threshold).setMissedObjects(missed).setLogger(out)
                        .run(seg, trk);
                List<String> names = new ArrayList<>();
                SwingUtilities.invokeAndWait(() -> {
                    names.addAll(bacmman.data_structure.AnnotationReviewWriter.write(db, oc, res, !seg.isEmpty(), !trk.isEmpty(), selections::get));
                    if (GUI.getInstance() != null) GUI.getInstance().populateSelections();
                    GUI.updateRoiDisplayForSelections();
                });
                out.accept("annotation review: selections " + String.join(", ", names));
                status = res.segmentation.size() + " seg. / " + res.tracking.size() + " track." + (missed ? " / " + res.missed.size() + " missed" : "");
            } catch (Throwable e) {
                out.accept("annotation review: error: " + e.getMessage());
                logger.debug("annotation review", e);
                status = "error: " + e.getMessage();
            }
            String st = status;
            SwingUtilities.invokeLater(() -> {
                reviewStatus.setText(st);
                review.setEnabled(true);
            });
        }, "AnnotationReview");
        reviewThread.setDaemon(true);
        reviewThread.start();
    }

    public void stopNextFrames() {
        if (nextFramesProcessing != null) {
            nextFramesProcessing.stop();
            nextFramesStatus.setText("stopped");
        }
        nextFramesProcessing = null;
    }

    static bacmman.plugins.ProcessingPipeline currentPipeline(MasterDAO<?, ?> db, int objectClassIdx) {
        bacmman.plugins.ProcessingPipeline[] res = new bacmman.plugins.ProcessingPipeline[1];
        Runnable r = () -> res[0] = db.getExperiment().getStructure(objectClassIdx).getProcessingPipelineParameter().duplicate().instantiatePlugin();
        if (SwingUtilities.isEventDispatchThread()) r.run();
        else try {
            SwingUtilities.invokeAndWait(r);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return res[0];
    }

    /**
     * @return predicate: objects of the curated selections of the current dataset (curated objects, or objects within selected parents / ancestors)
     */
    java.util.function.Predicate<bacmman.data_structure.SegmentedObject> curatedObjects(MasterDAO<?, ?> db) {
        if (db.getSelectionDAO() == null) return o -> false;
        Set<String> names = curatedSelectionNames();
        List<Selection> sels = db.getSelectionDAO().getSelections().stream().filter(x -> names.contains(x.getName())).collect(Collectors.toList());
        if (sels.isEmpty()) return o -> false;
        bacmman.data_structure.ExperimentStructure xps = db.getExperiment().experimentStructure;
        return o -> {
            for (Selection sel : sels) {
                int sOC = sel.getObjectClassIdx();
                bacmman.data_structure.SegmentedObject target;
                if (sOC == o.getStructureIdx()) target = o;
                else if (sOC >= 0 && xps.isChildOf(sOC, o.getStructureIdx())) target = o.getParent(sOC);
                else continue;
                if (target != null && sel.getElementStrings(o.getPositionName()).contains(Selection.indicesString(target))) return true;
            }
            return false;
        };
    }

    public boolean close() {
        if (running() && remoteRun == null) {
            if (JOptionPane.showConfirmDialog(mainPanel, "An optimization is running: cancel it? (the best values so far are kept in the library)", "Close Parameter Tuning", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return false;
            job.cancel();
        }
        if (remoteRun != null) remoteRun.detach(); // the remote job keeps running: it can be attached again
        stopNextFrames();
        setHITL(false);
        if (settingsTree != null) settingsTree.flush();
        localExecutor.close();
        return true;
    }

    /**
     * Plot of the score of each evaluation (points) and of the best score of each stage (lines), JFreeChart
     */
    /**
     * Plot that fills the width of its viewport and its height down to the minimal height of the plot (then the viewport scrolls)
     */
    static class ScrollablePlot extends JPanel implements Scrollable {
        final JComponent plot;

        ScrollablePlot(JComponent plot) {
            super(new BorderLayout());
            this.plot = plot;
            add(plot, BorderLayout.CENTER);
        }

        @Override
        public Dimension getPreferredScrollableViewportSize() {
            return plot.getPreferredSize();
        }

        @Override
        public int getScrollableUnitIncrement(Rectangle r, int o, int d) {
            return 16;
        }

        @Override
        public int getScrollableBlockIncrement(Rectangle r, int o, int d) {
            return 64;
        }

        @Override
        public boolean getScrollableTracksViewportWidth() {
            return true;
        }

        @Override
        public boolean getScrollableTracksViewportHeight() {
            return getParent() instanceof JViewport && getParent().getHeight() >= plot.getMinimumSize().height;
        }

        @Override
        public Dimension getPreferredSize() {
            return new Dimension(plot.getMinimumSize().width, plot.getMinimumSize().height);
        }
    }

    static class ScorePlot extends JPanel {
        final org.jfree.data.xy.XYSeriesCollection data = new org.jfree.data.xy.XYSeriesCollection();
        final org.jfree.data.xy.XYSeries scores = new org.jfree.data.xy.XYSeries("score", false, true);
        final Map<String, org.jfree.data.xy.XYSeries> best = new LinkedHashMap<>();
        final org.jfree.chart.renderer.xy.XYLineAndShapeRenderer renderer = new org.jfree.chart.renderer.xy.XYLineAndShapeRenderer();

        ScorePlot() {
            super(new BorderLayout());
            data.addSeries(scores);
            org.jfree.chart.JFreeChart chart = org.jfree.chart.ChartFactory.createXYLineChart(null, "evaluation", "score (lower is better)", data, org.jfree.chart.plot.PlotOrientation.VERTICAL, true, true, false);
            org.jfree.chart.plot.XYPlot p = chart.getXYPlot();
            renderer.setSeriesLinesVisible(0, false);
            renderer.setSeriesShapesVisible(0, true);
            renderer.setSeriesShape(0, new java.awt.geom.Ellipse2D.Double(-2, -2, 4, 4));
            renderer.setSeriesPaint(0, new Color(120, 120, 200));
            p.setRenderer(renderer);
            p.setBackgroundPaint(Color.white);
            p.setDomainGridlinePaint(Color.lightGray);
            p.setRangeGridlinePaint(Color.lightGray);
            ((org.jfree.chart.axis.NumberAxis) p.getRangeAxis()).setAutoRangeIncludesZero(false);
            ((org.jfree.chart.axis.NumberAxis) p.getDomainAxis()).setStandardTickUnits(org.jfree.chart.axis.NumberAxis.createIntegerTickUnits());
            org.jfree.chart.ChartPanel cp = new org.jfree.chart.ChartPanel(chart);
            cp.setMouseWheelEnabled(true);
            add(cp, BorderLayout.CENTER);
        }

        void clear() {
            scores.clear();
            best.values().forEach(data::removeSeries);
            best.clear();
        }

        void add(int evaluation, double score, double bestScore, String stage) {
            if (Double.isFinite(score)) scores.add(evaluation, score);
            if (!Double.isFinite(bestScore)) return;
            org.jfree.data.xy.XYSeries b = best.computeIfAbsent(stage, st -> {
                org.jfree.data.xy.XYSeries ns = new org.jfree.data.xy.XYSeries("best: " + st, false, true);
                data.addSeries(ns);
                int i = data.getSeriesCount() - 1;
                renderer.setSeriesShapesVisible(i, false);
                renderer.setSeriesLinesVisible(i, true);
                renderer.setSeriesStroke(i, new BasicStroke(2f));
                return ns;
            });
            b.add(evaluation, bestScore);
        }
    }
}
