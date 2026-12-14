package bacmman.ui.gui.configurationIO;

import bacmman.configuration.experiment.ConfigIDAware;
import bacmman.configuration.experiment.ConfigurationMapping;
import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.Position;
import bacmman.configuration.experiment.Structure;
import bacmman.configuration.parameters.ContainerParameter;
import bacmman.configuration.parameters.ListParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.ParameterUtils;
import bacmman.core.RepositoryGateway;
import bacmman.core.localcopy.LocalCopies;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.github.gist.*;
import bacmman.ui.GUI;
import bacmman.ui.PropertyUtils;
import bacmman.ui.gui.MappingPanel;
import bacmman.ui.gui.configuration.ConfigurationTreeGenerator;
import bacmman.ui.gui.image_interaction.ImageWindowManagerFactory;
import bacmman.ui.gui.objects.CollapsiblePanel;
import bacmman.ui.gui.objects.ConfigurationGistTreeGenerator;
import bacmman.ui.logger.ProgressDisplay;
import bacmman.utils.IconUtils;
import bacmman.utils.JSONUtils;
import bacmman.utils.Pair;
import bacmman.utils.Utils;
import com.intellij.uiDesigner.core.GridConstraints;
import com.intellij.uiDesigner.core.GridLayoutManager;
import com.intellij.uiDesigner.core.Spacer;
import ij.ImagePlus;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.JSONValue;
import org.json.simple.parser.ParseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.*;
import javax.swing.border.TitledBorder;
import javax.swing.tree.DefaultTreeModel;
import java.io.IOException;
import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.util.*;
import java.util.List;
import java.util.stream.Collectors;

import static bacmman.github.gist.GistConfiguration.TYPE.PROCESSING;
import static bacmman.plugins.Hint.formatHint;
import static bacmman.ui.gui.Utils.getDisplayedImage;

public class ConfigurationLibrary {
    private JComboBox stepJCB;
    private JScrollPane localConfigJSP;
    private JScrollPane remoteConfigJSP;
    private JSplitPane configSP;
    private JPanel nodePanel;
    private JSplitPane selectorSP;
    private JScrollPane remoteSelectorJSP;
    private JSplitPane mainSP;
    private JComboBox localSelectorJCB;
    private JPanel localSelectorPanel;
    private JButton copyToLocal;
    private JButton copyToRemote;
    // A vs B mode: copy the displayed configuration as a new configuration of the other repository
    private final JButton copyNewToA = new JButton("◀ Copy B to A"), copyNewToB = new JButton("Copy A to B ▶");
    private JButton saveToRemote;
    private JPanel mainPanel;
    private JButton deleteRemote;
    private JButton duplicateRemote;
    private JPanel credentialPanel;
    private JButton setThumbnailButton;
    private JPanel actionPanel;
    private JComboBox modeJCB;
    private JScrollPane localGistSelectorJSP;
    private JPanel credentialsContainer;
    private JPanel credentialPanelA;
    private JButton saveLocalChanges;
    private JButton saveRemoteChanges;
    private JPanel leftActionPanel;
    private JPanel middleActionPanel;
    private JPanel rightActionPanel;
    private JButton setThumbnailA;
    private JButton duplicateA;
    private JButton deleteA;
    private final RepositoryCredentialPanel repositoryCredentialPanel;
    private final RepositoryCredentialPanel repositoryCredentialPanelA; // repository A (repository vs repository mode)
    boolean repoMode; // false: current dataset vs repository, true: repository A vs repository B
    boolean originalMode; // local copy (left) vs its original (right). The original is displayed with the paths of the local copy (see LocalCopies.readOriginalConfiguration)
    static final String[] MODE_ITEMS = new String[]{"Current Dataset vs Repository", "Repository A vs Repository B", "Local Copy vs Original"};
    static final String MODE_KEY = "CONFIG_LIBRARY_MODE";
    static final int MODE_DATASET = 0, MODE_REPOSITORIES = 1, MODE_ORIGINAL = 2;
    LocalCopies.LocalCopy localCopy; // local copy of the current dataset, null if the current dataset is not a local copy
    LocalCopies.OriginalConfiguration originalConfiguration; // as read from the original
    Experiment originalXP; // configuration of the original displayed on the right side (original mode): modifications are kept when another item is displayed, until they are saved or the original is reloaded
    GistConfiguration.TYPE originalItemsMode; // scope of the items of originalSelectorJCB
    final JComboBox<String> originalSelectorJCB = new JComboBox<>();
    final JLabel originalPathLabel = new JLabel();
    final JPanel originalSelectorPanel = new JPanel(new BorderLayout());
    final JButton reloadOriginal = new JButton("Reload Original");
    boolean updatingOriginalSelector;
    final Set<String> decidedModelLinks = new HashSet<>(); // models presented when a configuration was copied to a local library (kept linked or not stored): not presented again when it is saved
    List<GistConfiguration> gistsA; // null: not loaded yet
    ConfigurationGistTreeGenerator localSelector; // selector of repository A
    boolean loggedInA = false;
    private static final Logger logger = LoggerFactory.getLogger(ConfigurationLibrary.class);
    Experiment xp;
    MasterDAO db;
    GistConfiguration.TYPE currentMode;
    ConfigurationTreeGenerator localConfig, remoteConfig;
    ConfigurationGistTreeGenerator remoteSelector;
    List<GistConfiguration> gists; // null: not loaded yet. Public configurations of remote repositories are loaded only on user request (see fetchGists)
    JFrame displayingFrame;
    boolean loggedIn = false;
    RepositoryGateway gateway;
    Runnable onClose, configurationChanged;
    ProgressDisplay bacmmanLogger;
    JDialog dia;

    public ConfigurationLibrary(MasterDAO mDAO, RepositoryGateway gateway, Runnable onClose, Runnable configurationChanged, ProgressDisplay bacmmanLogger) {
        this(mDAO, null, gateway, onClose, configurationChanged, bacmmanLogger);
    }

    /**
     * @param localCopy local copy of the current dataset ({@param mDAO}), if it is a local copy: the mode <em>Local Copy vs Original</em> is available
     */
    public ConfigurationLibrary(MasterDAO mDAO, LocalCopies.LocalCopy localCopy, RepositoryGateway gateway, Runnable onClose, Runnable configurationChanged, ProgressDisplay bacmmanLogger) {
        this.db = mDAO;
        this.localCopy = mDAO == null ? null : localCopy;
        this.bacmmanLogger = bacmmanLogger;
        this.xp = mDAO == null ? null : mDAO.getExperiment();
        this.gateway = gateway;
        this.onClose = onClose;
        this.configurationChanged = configurationChanged;
        this.repositoryCredentialPanel = new RepositoryCredentialPanel(gateway, () -> {
            gists = null;
            updateRemoteSelector();
        }, "Configurations", bacmmanLogger);
        this.repositoryCredentialPanelA = new RepositoryCredentialPanel(gateway, () -> {
            gistsA = null;
            updateLocalGistSelector();
        }, "Configurations", bacmmanLogger, "_LIBRARY_A");
        $$$setupUI$$$();
        setInitialDivider(mainSP, 0.33); // selectors take one third of the height, configuration trees the rest
        setInitialDivider(selectorSP, 0.5);
        setInitialDivider(configSP, 0.5);
        updateEnableButtons();
        stepJCB.addItemListener(e -> {
            if (e.getStateChange() != ItemEvent.SELECTED || revertingSelection) return;
            int idx = stepJCB.getSelectedIndex();
            if (currentMode != null && !stepType(idx).equals(currentMode) && !confirmDiscardChanges(originalMode ? sideA : null, "Change scope")) { // original mode: modifications of the original are kept for all scopes
                GistConfiguration.TYPE cur = currentMode;
                revert(() -> stepJCB.setSelectedIndex(stepIndex(cur)));
                return;
            }
            switch (idx) {
                case 0:
                default:
                    setWholeConfig();
                    break;
                case 1:
                    setPreProcessing();
                    break;
                case 2:
                    setProcessing(null);
                    break;
                case 3:
                    setMeasurements();
                    break;
            }
        });
        localSelectorJCB.addItemListener(e -> {
            updateLocalSelector();
        });

        saveToRemote.addActionListener(e -> {
            if (repoMode || remoteSelector == null || !loggedIn || localConfig == null) return;
            // check if a folder is selected
            String currentFolder = remoteSelector.getSelectedFolder();
            SaveGistForm form = new SaveGistForm().setExistingFolders(() -> foldersOf(getRepository()));
            if (currentFolder != null) form.setFolder(currentFolder);
            form.display(displayingFrame, "Save the local configuration as a new configuration of the repository...");
            if (form.canceled) return;
            // check that name does not already exists
            boolean exists = gists.stream().anyMatch(g -> g.folder().equals(form.folder()) && g.name().equals(form.name()) && g.getType().equals(currentMode));
            if (exists) {
                GUI.log("Configuration already exists.");
                return;
            }
            if (!Utils.isValid(form.name(), false)) {
                GUI.log("Invalid name");
                return;
            }
            if (!Utils.isValid(form.folder(), false) || form.folder().contains("_")) {
                GUI.log("Invalid folder name");
                return;
            }
            JSONObject content;
            if (localConfig.getRoot() instanceof Experiment) {
                Experiment xp = ((Experiment) localConfig.getRoot()).duplicate();
                xp.getPositionParameter().removeAllElements();
                xp.setNote("");
                content = xp.toJSONEntry();
            } else content = (JSONObject) localConfig.getRoot().toJSONEntry();
            LocalLinks.resolveAll(content, xp == null ? null : xp.getPath()); // links to local repositories are relative to the dataset folder
            GistConfiguration.convertLinks(content, null, getRepository()); // links of the dataset are external links
            GistConfiguration toSave = new GistConfiguration(form.folder(), form.name(), form.description(), content, currentMode).setVisible(form.visible());
            if (!createNewGist(toSave, getRepository())) return;
            addToList(sideB, toSave);
            silently(() -> remoteSelector.addGist(toSave));
            remoteSelector.setSelectedGist(toSave, -1);
        });
        // actions specific to each repository
        saveLocalChanges.addActionListener(e -> saveChanges(sideA));
        saveRemoteChanges.addActionListener(e -> {
            if (originalMode) saveOriginal();
            else saveChanges(sideB);
        });
        reloadOriginal.addActionListener(e -> {
            if (!originalMode) return;
            checkModified();
            if (sideB.modified && !confirmDiscardChanges(sideB, "Reload the original")) return;
            loadOriginal();
        });
        originalSelectorJCB.addItemListener(e -> {
            if (e.getStateChange() == ItemEvent.SELECTED && !updatingOriginalSelector) updateOriginalConfigTree();
        });
        originalSelectorPanel.add(originalSelectorJCB, BorderLayout.NORTH);
        originalSelectorPanel.add(originalPathLabel, BorderLayout.CENTER);
        originalPathLabel.setVerticalAlignment(SwingConstants.TOP);
        duplicateA.addActionListener(e -> duplicate(sideA, sideA.repository(), sideA));
        duplicateRemote.addActionListener(e -> duplicate(sideB, sideB.repository(), sideB));
        deleteA.addActionListener(e -> delete(sideA));
        deleteRemote.addActionListener(e -> delete(sideB));
        setThumbnailA.addActionListener(e -> setThumbnail(sideA, false));
        setThumbnailButton.addActionListener(e -> setThumbnail(sideB, false));
        addThumbnailMenu(setThumbnailA, sideA);
        addThumbnailMenu(setThumbnailButton, sideB);
        // copy actions between left and right sides
        copyToLocal.addActionListener(e -> copyRightToLeft(GistConfiguration.LINK_MODE.NONE));
        addCopyMenu(copyToLocal, this::copyRightToLeft);
        copyNewToA.addActionListener(e -> duplicate(sideB, sideA.repository(), sideA));
        copyNewToB.addActionListener(e -> duplicate(sideA, sideB.repository(), sideB));
        copyToRemote.addActionListener(e -> copyLeftToRight(GistConfiguration.LINK_MODE.NONE));
        addCopyMenu(copyToRemote, this::copyLeftToRight);
        setWholeConfig();

        // tool tips
        stepJCB.setToolTipText(formatHint("Scope: part of the configuration displayed on both sides:<ul><li><em>Whole configuration</em>: whole configurations</li>" +
                "<li><em>Pre-processing</em>: pre-processing pipelines. In <em>Current Dataset vs Repository</em> mode, the pre-processing template or the pre-processing pipeline of a position of the dataset can be selected</li>" +
                "<li><em>Processing</em>: processing pipelines of object classes</li>" +
                "<li><em>Measurements</em>: measurement lists</li></ul>" +
                "Repository entries can be standalone blocks or blocks of whole configurations", true));
        remoteSelectorJSP.setToolTipText(formatHint("Choose the configuration to display, edit or copy. <br/>The first level of the tree represents the folders. <br/>When the Scope is not set to <em>Whole configuration</em>, entries can be either standalone blocks or part of a complete configuration entry. A suffix is added to the name to indicate the type of configuration block: <ul> <li>[PP] for a pre-processing block</li> <li>[P] for a processing block</li> <li>[M] for a measurement block</li> <li>If the scope is <em>Pre-Processing</em> or <em>Measurement</em>, the mapped block from <em>Whole configuration</em> entries is added without a suffix.</li> <li>If the scope is <em>Processing</em>, for each object class of each <em>Whole configuration</em> entry, a processing block is added with the name of the object class as a suffix.</li> </ul> <br/>Without password, the public configurations of an account are loaded with <em>Load Public Configurations</em>, and they cannot be modified.", true));
        localGistSelectorJSP.setToolTipText(formatHint("Choose the configuration of repository A to display, edit or copy. See the hint of the configuration selector of repository B", true));
        modeJCB.setToolTipText(formatHint("<em>Current Dataset vs Repository</em>: compare / copy the configuration of the current dataset (left) with configurations of a repository (right)<br/><em>Repository A vs Repository B</em>: compare / copy configurations of two repositories (or of the same repository)<br/><em>Local Copy vs Original</em> (when a local copy is open): compare / copy the configuration of the local copy (left) with the configuration of its original (right). The configuration of the original is displayed with the paths of the local copy", true));
        updateOriginalModeItem();
        PropertyUtils.setPersistent(modeJCB, MODE_KEY, MODE_ITEMS[MODE_DATASET]);
        modeJCB.addItemListener(e -> {
            if (e.getStateChange() != ItemEvent.SELECTED || revertingSelection) return;
            int newMode = getSelectedLibraryMode();
            if (newMode != getLibraryMode() && !confirmDiscardChanges(null, "Change mode")) {
                int cur = getLibraryMode();
                revert(() -> modeJCB.setSelectedItem(MODE_ITEMS[cur]));
                return;
            }
            setLibraryMode(newMode);
        });
        setLibraryMode(getSelectedLibraryMode());
    }

    protected int getLibraryMode() {
        return repoMode ? MODE_REPOSITORIES : (originalMode ? MODE_ORIGINAL : MODE_DATASET);
    }

    protected int getSelectedLibraryMode() {
        int idx = Arrays.asList(MODE_ITEMS).indexOf((String) modeJCB.getSelectedItem());
        return idx < 0 ? MODE_DATASET : idx;
    }

    /**
     * The mode <em>Local Copy vs Original</em> is proposed only when the current dataset is a local copy. If it is displayed and is no longer available, the mode <em>Current Dataset vs Repository</em> is set
     */
    protected void updateOriginalModeItem() {
        boolean available = localCopy != null;
        boolean present = ((DefaultComboBoxModel) modeJCB.getModel()).getIndexOf(MODE_ITEMS[MODE_ORIGINAL]) >= 0;
        if (available == present) return;
        String persisted = PropertyUtils.get(MODE_KEY, MODE_ITEMS[MODE_DATASET]);
        if (available) {
            modeJCB.addItem(MODE_ITEMS[MODE_ORIGINAL]);
            if (MODE_ITEMS[MODE_ORIGINAL].equals(persisted) && getLibraryMode() != MODE_ORIGINAL) modeJCB.setSelectedItem(persisted); // mode chosen last time a local copy was open
            return;
        }
        boolean prev = revertingSelection;
        revertingSelection = true; // mode set below
        try {
            if (originalMode) modeJCB.setSelectedItem(MODE_ITEMS[MODE_DATASET]);
            modeJCB.removeItem(MODE_ITEMS[MODE_ORIGINAL]);
        } finally {
            revertingSelection = prev;
        }
        PropertyUtils.set(MODE_KEY, persisted); // proposed again when a local copy is open
        if (originalMode) setLibraryMode(MODE_DATASET);
    }

    static GistConfiguration.TYPE stepType(int stepIdx) {
        switch (stepIdx) {
            case 1:
                return GistConfiguration.TYPE.PRE_PROCESSING;
            case 2:
                return PROCESSING;
            case 3:
                return GistConfiguration.TYPE.MEASUREMENTS;
            case 0:
            default:
                return GistConfiguration.TYPE.WHOLE;
        }
    }

    static int stepIndex(GistConfiguration.TYPE type) {
        switch (type) {
            case PRE_PROCESSING:
                return 1;
            case PROCESSING:
                return 2;
            case MEASUREMENTS:
                return 3;
            case WHOLE:
            default:
                return 0;
        }
    }

    /**
     * One side of the library: repository A (left, repository vs repository mode) or the repository B (right)
     */
    class Side {
        final boolean a;
        String reference; // displayed configuration when it was loaded: to detect modifications
        boolean modified;
        GistConfiguration displayed;
        int displayedOC = -1;

        Side(boolean a) {
            this.a = a;
        }

        ConfigurationGistTreeGenerator selector() {
            return a ? (repoMode ? localSelector : null) : remoteSelector;
        }

        List<GistConfiguration> gists() {
            return a ? gistsA : gists;
        }

        ConfigurationTreeGenerator config() {
            return a ? (repoMode ? localConfig : null) : remoteConfig;
        }

        boolean loggedIn() {
            return a ? repoMode && loggedInA : loggedIn;
        }

        UserAuth auth() {
            return a ? getAuthA() : getAuth();
        }

        GistRepository repository() {
            return a ? repositoryCredentialPanelA.getRepository() : getRepository();
        }

        void reload(GistConfiguration gist, int objectClass) {
            if (a) updateLocalConfigTree(gist, objectClass);
            else updateRemoteConfigTree(gist, objectClass);
        }

        String name() {
            return a ? "A" : (repoMode ? "B" : (originalMode ? "original" : "remote"));
        }

        Side other() {
            return a ? sideB : sideA;
        }
    }

    final Side sideA = new Side(true), sideB = new Side(false);
    boolean revertingSelection, silentSelection;
    static final String MODIFIED = " (modified, not saved)";

    /**
     * Runs a programmatic change of selection without asking to discard modifications
     */
    protected void silently(Runnable r) {
        boolean prev = silentSelection;
        silentSelection = true;
        try {
            r.run();
        } finally {
            silentSelection = prev;
        }
    }

    /**
     * Restores a selection after the user refused to discard modifications. The listeners ignore the events of the restoration
     */
    protected void revert(Runnable restore) {
        revertingSelection = true;
        SwingUtilities.invokeLater(() -> {
            try {
                restore.run();
            } finally {
                revertingSelection = false;
            }
        });
    }

    protected void addToList(Side side, GistConfiguration gist) {
        List<GistConfiguration> l = side.gists();
        if (l == null) return;
        try {
            l.add(gist);
        } catch (UnsupportedOperationException e) { // immutable empty list
            List<GistConfiguration> nl = new ArrayList<>(l);
            nl.add(gist);
            if (side.a) gistsA = nl;
            else gists = nl;
        }
    }

    /**
     * Called when a configuration is selected in the configuration selector of a side
     */
    protected void onSelect(Side side, GistConfiguration gist, int objectClass) {
        if (revertingSelection) return; // restoration of the previous selection
        if (!silentSelection && side.config() != null && !(gist == side.displayed && objectClass == side.displayedOC)) {
            checkModified();
            if (side.modified && !confirmDiscardChanges(side, "Display another configuration")) {
                GistConfiguration prev = side.displayed;
                int prevOC = side.displayedOC;
                ConfigurationGistTreeGenerator selector = side.selector();
                revert(() -> {
                    if (selector != null && (prev == null || !selector.setSelectedGist(prev, prevOC)))
                        selector.getTree().clearSelection();
                });
                return;
            }
        }
        side.reload(gist, objectClass);
    }

    static String jsonString(ContainerParameter root) {
        return root == null ? null : JSONValue.toJSONString(root.toJSONEntry());
    }

    /**
     * Records the displayed configuration of a side, to detect its modifications
     */
    protected void startTracking(Side side, GistConfiguration gist, int objectClass) {
        side.displayed = gist;
        side.displayedOC = objectClass;
        side.reference = jsonString(trackedRoot(side));
        side.modified = false;
        updateTitles();
    }

    /**
     * Updates the modification state of the configurations of the repositories (configurations that were modified in the tree and not saved)
     */
    protected void checkModified() {
        boolean change = false;
        for (Side side : new Side[]{sideA, sideB}) {
            boolean m = hasModification(side);
            if (m != side.modified) {
                side.modified = m;
                change = true;
            }
        }
        if (change) {
            updateTitles();
            updateEnableButtons();
        }
    }

    public boolean hasUnsavedModifications() {
        checkModified();
        return sideB.modified || (repoMode && sideA.modified);
    }

    /**
     * @param side side whose modifications would be lost (null: both sides)
     * @return true if there are no unsaved modifications or the user accepts to discard them
     */
    protected boolean confirmDiscardChanges(Side side, String action) {
        checkModified();
        List<String> names = new ArrayList<>();
        if ((side == null || side == sideA) && repoMode && sideA.modified)
            names.add("A" + (sideA.displayed == null ? "" : " (" + sideA.displayed.folder() + "/" + sideA.displayed.name() + ")"));
        if ((side == null || side == sideB) && sideB.modified)
            names.add(sideB.name() + (sideB.displayed == null ? "" : " (" + sideB.displayed.folder() + "/" + sideB.displayed.name() + ")"));
        if (names.isEmpty()) return true;
        int res = JOptionPane.showConfirmDialog(mainPanel, "Modifications of configuration " + String.join(" and ", names) + " are not saved: they will be lost.\n" + action + " anyway ?", "Unsaved modifications", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
        return res == JOptionPane.YES_OPTION;
    }

    protected void updateTitles() {
        boolean mA = repoMode && sideA.modified;
        setTitle(localConfigJSP, (repoMode ? "Configuration A" : (originalMode ? "Local Copy Configuration" : "Local Configuration")) + (mA ? MODIFIED : ""), mA);
        setTitle(remoteConfigJSP, (repoMode ? "Configuration B" : (originalMode ? "Original Configuration" : "Library Configuration")) + (sideB.modified ? MODIFIED : ""), sideB.modified);
    }

    /**
     * Reloads the configurations of the sides displaying a repository that was modified (e.g. when A and B display the same repository), except a side that is already up to date
     */
    protected void refreshSidesShowing(GistRepository repository, Side upToDate) {
        if (!repoMode || repository == null) return;
        for (Side s : new Side[]{sideA, sideB}) {
            if (s == upToDate || s.selector() == null || s.repository() == null || !s.repository().getKey().equals(repository.getKey()))
                continue;
            refresh(s);
        }
    }

    /**
     * Reloads the list of configurations of a side and the displayed configuration. Unsaved modifications of the displayed configuration are kept
     */
    protected void refresh(Side side) {
        GistConfiguration displayed = side.displayed;
        int oc = side.displayedOC;
        boolean keepTree = side.modified || hasModification(side);
        GistConfiguration newDisplayed;
        boolean prev = revertingSelection;
        revertingSelection = true; // selection events are ignored: the tree is reloaded below if needed
        try {
            if (side.a) {
                gistsA = null;
                updateLocalGistSelector();
            } else {
                gists = null;
                updateRemoteSelector();
            }
            ConfigurationGistTreeGenerator selector = side.selector();
            if (selector == null || side.gists() == null) return;
            newDisplayed = displayed == null ? null : side.gists().stream().filter(g -> g.getID().equals(displayed.getID())).findFirst().orElse(null);
            if (newDisplayed != null) selector.setSelectedGist(newDisplayed, oc);
        } finally {
            revertingSelection = prev;
        }
        if (keepTree) {
            if (newDisplayed != null) side.displayed = newDisplayed;
        } else side.reload(newDisplayed, newDisplayed == null ? -1 : oc);
    }

    protected boolean hasModification(Side side) {
        ContainerParameter root = trackedRoot(side);
        return side.reference != null && root != null && !side.reference.equals(jsonString(root));
    }

    /**
     * @return configuration whose modifications are tracked for {@param side}: the displayed configuration, or in original mode the whole configuration of the original (modifications are kept when another item is displayed)
     */
    protected ContainerParameter trackedRoot(Side side) {
        if (!side.a && originalMode) return originalXP;
        ConfigurationTreeGenerator config = side.config();
        return config == null ? null : config.getRoot();
    }

    protected void saveChanges(Side side) {
        ConfigurationGistTreeGenerator selector = side.selector();
        ConfigurationTreeGenerator config = side.config();
        if (selector == null || config == null || !side.loggedIn()) return;
        GistConfiguration gist = selector.getSelectedGist();
        if (gist == null) return;
        int oc = selector.getSelectedGistNode().getObjectClassIdx();
        if (saveChanges(gist, oc, config.getRoot(), side.auth())) {
            silently(() -> selector.updateGist(gist));
            side.reload(gist, oc);
            refreshSidesShowing(side.repository(), side);
        }
    }

    /**
     * Replaces the configuration displayed on a side by a configuration. The modification is stored with <em>Save changes</em>
     *
     * @param sourceRepository repository of the source (null: the current dataset)
     */
    protected void copyTree(ContainerParameter source, GistRepository sourceRepository, Side to, String description) {
        copyTree(source, sourceRepository, to, description, GistConfiguration.LINK_MODE.NONE);
    }

    /**
     * @param linkMode NONE: copy without link (the copied blocks are not linked). LINK / LINK_AUTO_UPDATE: the configuration receiving the copy is linked to the configuration the source is linked to (the displayed configuration of a library), with or without auto update
     */
    protected void copyTree(ContainerParameter source, GistRepository sourceRepository, Side to, String description, GistConfiguration.LINK_MODE linkMode) {
        ConfigurationTreeGenerator target = to.config();
        if (source == null || target == null) return;
        ContainerParameter dest = target.getRoot();
        if (!source.getClass().equals(dest.getClass())) {
            if (bacmmanLogger != null) bacmmanLogger.setMessage("Configurations are not of the same type");
            return;
        }
        ConfigurationMapping.CopyMapping mapping = ConfigurationMapping.CopyMapping.none(); // blocks: object classes and channels selected by the copied parameters are converted
        if (!(source instanceof Experiment)) {
            mapping = MappingPanel.forCopy(mainPanel, Collections.singletonList(source), ParameterUtils.getExperiment(dest), ConfigurationMapping.describe(source), mappingMemory(to == sideA));
            if (mapping == null) {
                if (bacmmanLogger != null) bacmmanLogger.setMessage("Copy cancelled");
                return;
            }
        }
        Object json;
        if (source instanceof Experiment && sourceRepository == null) { // dataset: positions and notes are not copied
            Experiment xp = ((Experiment) source).duplicate();
            xp.getPositionParameter().removeAllElements();
            xp.setNote("");
            json = xp.toJSONEntry();
        } else json = source.toJSONEntry();
        json = JSONValue.parse(JSONValue.toJSONString(json)); // copy
        if (sourceRepository == null) LocalLinks.resolveAll(json, xp == null ? null : xp.getPath()); // dataset: links to local repositories are relative to the dataset folder
        Object destJSON = dest.toJSONEntry();
        boolean link = GistConfiguration.LINK_MODE.LINK.equals(linkMode) || GistConfiguration.LINK_MODE.LINK_AUTO_UPDATE.equals(linkMode);
        boolean linkedToSource = link && json instanceof JSONObject && ((JSONObject) json).get(ConfigIDAware.key) instanceof String;
        if (json instanceof JSONObject) {
            JSONObject root = (JSONObject) json;
            if (linkedToSource) root.put(ConfigIDAware.autoUpdateKey, String.valueOf(GistConfiguration.LINK_MODE.LINK_AUTO_UPDATE.equals(linkMode))); // linked to the configuration the source is linked to
            else { // the displayed configuration keeps its own link
                for (String k : LINK_KEYS) root.remove(k);
                if (destJSON instanceof JSONObject) for (String k : LINK_KEYS)
                    if (((JSONObject) destJSON).containsKey(k)) root.put(k, ((JSONObject) destJSON).get(k));
            }
        }
        if (!link) removeNestedLinks(json, true); // copy without link: the blocks of the copy are not linked
        if (link && !linkedToSource && bacmmanLogger != null) bacmmanLogger.setMessage("The copied configuration is not linked to a library configuration: it is copied without link");
        GistConfiguration.convertLinks(json, sourceRepository, to.repository());
        GistRepository targetRepository = to.repository();
        if (json instanceof JSONObject && targetRepository != null && GistRepository.TYPE.LOCAL.equals(targetRepository.getType())) { // DL models used by the configuration: stored in the library now (before Save changes)
            JSONObject jo = (JSONObject) json;
            GistConfiguration.toStoredForm(jo, targetRepository);
            GistConfiguration.TYPE type = source instanceof Experiment ? GistConfiguration.TYPE.WHOLE : currentMode;
            LinkCheckDialog.Result r = LinkCheckDialog.check(jo, type, targetRepository, mainPanel, bacmmanLogger, null, null, sourceRepository == null && xp != null ? xp.getPath() : null, decidedModelLinks);
            if (r.cancelled) {
                if (bacmmanLogger != null) bacmmanLogger.setMessage("Copy cancelled");
                return;
            }
            GistConfiguration.toExternalForm(jo, targetRepository, false); // as displayed
        }
        javax.swing.tree.TreeModel treeModel = target.getTree().getModel();
        List<String> removed = Collections.emptyList();
        try {
            dest.initFromJSONEntry(json);
            removed = mapping.apply(Collections.singletonList(source), Collections.singletonList(dest));
        } catch (RuntimeException e) {
            logger.error("Error copying configuration", e);
            dest.initFromJSONEntry(destJSON);
            if (bacmmanLogger != null) bacmmanLogger.setMessage("Could not copy configuration: " + e.getMessage());
        }
        if (treeModel instanceof bacmman.ui.gui.configuration.ConfigurationTreeModel) ((bacmman.ui.gui.configuration.ConfigurationTreeModel) treeModel).resetLinkedBlocks(dest); // copied content: auto update of linked blocks is kept
        ((DefaultTreeModel) treeModel).nodeStructureChanged(dest);
        updateCompareParameters();
        checkModified();
        if (bacmmanLogger != null) bacmmanLogger.setMessage(description + ". Click <Save changes> to store it");
        if (!removed.isEmpty() && bacmmanLogger != null) bacmmanLogger.setMessage("Measurements removed (object class / channel without mapping): " + String.join(", ", removed));
    }

    /**
     * @param type type of a block of the current dataset
     * @return link to the library configuration displayed on the right, and index of the object class in it (whole configuration linked by a processing pipeline, -1 otherwise), if a block of type {@param type} can be linked to it, null otherwise
     */
    public bacmman.utils.Pair<String, Integer> getDisplayedLink(GistConfiguration.TYPE type) {
        if (repoMode || originalMode || remoteSelector == null || type == null) return null;
        GistConfiguration gist = remoteSelector.getSelectedGist();
        if (gist == null || gist.getType() == null || gist.getRepository() == null) return null;
        int idx = -1;
        if (!gist.getType().equals(type)) {
            if (!GistConfiguration.TYPE.WHOLE.equals(gist.getType()) || GistConfiguration.TYPE.WHOLE.equals(type)) return null;
            if (GistConfiguration.TYPE.PROCESSING.equals(type)) {
                idx = remoteSelector.getSelectedGistNode() == null ? -1 : remoteSelector.getSelectedGistNode().getObjectClassIdx();
                if (idx < 0) return null; // object class of the whole configuration not selected
            }
        }
        return new bacmman.utils.Pair<>(GistConfiguration.externalLink(gist.getRepository(), gist.getID()), idx);
    }

    /**
     * @return "folder/name" of the library configuration displayed on the right, or null
     */
    public String getDisplayedName() {
        GistConfiguration gist = remoteSelector == null ? null : remoteSelector.getSelectedGist();
        return gist == null ? null : gist.folder() + "/" + gist.name();
    }

    /**
     * Copies the configuration displayed on the right (library) to the left (dataset, or configuration A)
     * @param linkMode see {@link GistConfiguration.LINK_MODE}
     */
    protected void copyRightToLeft(GistConfiguration.LINK_MODE linkMode) {
        if (remoteConfig == null) return;
        if (originalMode) {
            copyBetweenLocalCopyAndOriginal(true);
            return;
        }
        if (repoMode) {
            copyTree(remoteConfig.getRoot(), sideB.repository(), sideA, "Configuration B copied to A", linkMode);
            return;
        }
        datasetConfigurationReloaded(); // the copy must modify the current configuration of the dataset
        if (localConfig == null) return;
        String remoteID = remoteSelector.getSelectedGist().getID();
        int remoteIdx = remoteSelector.getSelectedGistNode().getObjectClassIdx();
        if (!GistConfiguration.copyRemoteToLocal(xp, this.localSelectorJCB.getSelectedIndex(), currentMode, remoteConfig.getRoot(), remoteID, remoteIdx, remoteSelector.getSelectedGist().getRepository().withAuth(getAuth()), this.mainPanel, true, linkMode, mappingMemory(true))) {
            if (bacmmanLogger != null) bacmmanLogger.setMessage("Copy cancelled");
            return;
        }
        javax.swing.tree.TreeModel model = localConfig.getTree().getModel();
        if (model instanceof bacmman.ui.gui.configuration.ConfigurationTreeModel) ((bacmman.ui.gui.configuration.ConfigurationTreeModel) model).resetLinkedBlocks(localConfig.getRoot()); // copied content: not a modification of linked blocks
        updateCompareParameters();
        localConfig.getTree().updateUI();
        remoteConfig.getTree().updateUI();
        if (configurationChanged != null) configurationChanged.run();
        if (bacmmanLogger != null) bacmmanLogger.setMessage("Library configuration copied to the dataset" + (GistConfiguration.LINK_MODE.NONE.equals(linkMode) ? "" : GistConfiguration.LINK_MODE.LINK.equals(linkMode) ? ", linked to it" : ", linked to it with auto-update"));
    }

    /**
     * Copies the configuration displayed on the left (dataset, or configuration A) to the right (library)
     * @param linkMode see {@link GistConfiguration.LINK_MODE}
     */
    protected void copyLeftToRight(GistConfiguration.LINK_MODE linkMode) {
        datasetConfigurationReloaded(); // the copied configuration must be the current configuration of the dataset
        if (localConfig == null || remoteConfig == null) return;
        if (originalMode) {
            copyBetweenLocalCopyAndOriginal(false);
            return;
        }
        copyTree(localConfig.getRoot(), repoMode ? sideA.repository() : null, sideB, repoMode ? "Configuration A copied to B" : "Dataset configuration copied to the library configuration", linkMode);
    }

    /**
     * Removes the links of the configuration blocks contained in {@param json}
     * @param root whether {@param json} is the root (its link is not removed)
     */
    static void removeNestedLinks(Object json, boolean root) {
        if (json instanceof JSONObject) {
            if (!root) for (String k : LINK_KEYS) ((JSONObject) json).remove(k);
            for (Object v : ((JSONObject) json).values()) removeNestedLinks(v, false);
        } else if (json instanceof JSONArray) for (Object v : (JSONArray) json) removeNestedLinks(v, false);
    }

    /**
     * Right-click menu of a copy button: copy without link (as a click), copy and link, copy and link with auto update
     */
    protected void addCopyMenu(JButton button, java.util.function.Consumer<GistConfiguration.LINK_MODE> copy) {
        button.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override public void mousePressed(java.awt.event.MouseEvent e) {show(e);}
            @Override public void mouseReleased(java.awt.event.MouseEvent e) {show(e);}
            void show(java.awt.event.MouseEvent e) {
                if (!e.isPopupTrigger() || !button.isEnabled() || originalMode) return;
                JPopupMenu menu = new JPopupMenu();
                JMenuItem plain = new JMenuItem("Copy");
                plain.setToolTipText("Copies the content, without link to the library configuration (as a click on the button)");
                plain.addActionListener(a -> copy.accept(GistConfiguration.LINK_MODE.NONE));
                JMenuItem linked = new JMenuItem("Copy and link");
                linked.setToolTipText("The copy is linked to the library configuration: it can be updated from it on request (right-click on the block > Update from configuration library)");
                linked.addActionListener(a -> copy.accept(GistConfiguration.LINK_MODE.LINK));
                JMenuItem auto = new JMenuItem("Copy and link with auto-update");
                auto.setToolTipText("The copy is linked to the library configuration and replaced by it each time the configuration is loaded");
                auto.addActionListener(a -> copy.accept(GistConfiguration.LINK_MODE.LINK_AUTO_UPDATE));
                menu.add(plain);
                menu.add(linked);
                menu.add(auto);
                menu.show(button, e.getX(), e.getY());
            }
        });
    }

    /**
     * Duplicates the configuration displayed on a side (with its modifications)
     *
     * @param target     repository where the copy is created
     * @param targetSide side that displays the target repository, if any
     */
    /**
     * @return folders of the configurations of {@param repository}: from the list of a side that displays it, otherwise listed from the repository
     */
    protected java.util.Collection<String> foldersOf(GistRepository repository) {
        if (repository == null) return java.util.Collections.emptyList();
        List<GistConfiguration> list = null;
        for (Side s : new Side[]{sideA, sideB}) {
            if (s.repository() != null && s.repository().getKey().equals(repository.getKey())) list = s.a ? gistsA : gists;
            if (list != null) break;
        }
        if (list == null) list = GistConfiguration.getConfigurations(repository, bacmmanLogger);
        return list.stream().map(GistConfiguration::folder).collect(Collectors.toSet());
    }

    protected void duplicate(Side side, GistRepository target, Side targetSide) {
        ConfigurationTreeGenerator config = side.config();
        ConfigurationGistTreeGenerator selector = side.selector();
        GistConfiguration gist = selector == null ? null : selector.getSelectedGist();
        if (config == null || gist == null || target == null) return;
        boolean displayed = targetSide != null && targetSide.selector() != null && RepositoryPrompt.same(target, targetSide.repository());
        String folder = gist.folder();
        if (targetSide != null && targetSide != side && targetSide.selector() != null && targetSide.selector().getSelectedFolder() != null) folder = targetSide.selector().getSelectedFolder(); // folder selected in the other repository
        SaveGistForm form = new SaveGistForm().setExistingFolders(() -> foldersOf(target));
        form.setFolder(folder)
                .setName(gist.name())
                .setDescription(gist.getDescription())
                .setVisible(gist.isVisible());
        form.display(displayingFrame, "Duplicate configuration " + side.name() + (targetSide == side || targetSide == null ? "..." : " to repository " + targetSide.name() + "..."));
        if (form.canceled) return;
        if (!Utils.isValid(form.name(), false)) {
            if (bacmmanLogger != null) bacmmanLogger.setMessage("Invalid name");
            return;
        }
        if (!Utils.isValid(form.folder(), false) || form.folder().contains("_")) {
            if (bacmmanLogger != null) bacmmanLogger.setMessage("Invalid folder name");
            return;
        }
        List<GistConfiguration> existing = displayed ? targetSide.gists() : GistConfiguration.getConfigurations(target, bacmmanLogger);
        if (existing != null && existing.stream().anyMatch(g -> g.folder().equals(form.folder()) && g.name().equals(form.name()) && g.getType().equals(currentMode))) {
            if (bacmmanLogger != null) bacmmanLogger.setMessage("Configuration already exists.");
            return;
        }
        JSONObject content = (JSONObject) config.getRoot().toJSONEntry();
        for (String k : LINK_KEYS) content.remove(k);
        GistConfiguration.convertLinks(content, gist.getRepository(), target);
        GistConfiguration toSave = new GistConfiguration(form.folder(), form.name(), form.description(), content, currentMode).setVisible(form.visible());
        if (currentMode.equals(PROCESSING) && gist.getType().equals(GistConfiguration.TYPE.WHOLE)) {
            List<BufferedImage> otherThumb = gist.getThumbnail(selector.getSelectedGistOC());
            if (otherThumb != null) for (BufferedImage t : otherThumb) toSave.appendThumbnail(t);
        } else {
            List<BufferedImage> otherThumb = gist.getThumbnail();
            if (otherThumb != null) for (BufferedImage t : otherThumb) toSave.appendThumbnail(t);
            if (gist.getType().equals(GistConfiguration.TYPE.WHOLE)) {
                for (int ocIdx = 0; ocIdx < gist.getObjectClassCount(); ++ocIdx) {
                    otherThumb = gist.getThumbnail(ocIdx);
                    if (otherThumb != null) for (BufferedImage t : otherThumb) toSave.appendThumbnail(t, ocIdx);
                }
            }
        }
        if (!createNewGist(toSave, target)) return;
        if (displayed) {
            addToList(targetSide, toSave);
            ConfigurationGistTreeGenerator targetSelector = targetSide.selector();
            silently(() -> {
                targetSelector.addGist(toSave);
                if (targetSide == side) targetSelector.setSelectedGist(toSave, -1);
            });
        }
        refreshSidesShowing(target, displayed ? targetSide : null);
        if (bacmmanLogger != null)
            bacmmanLogger.setMessage("Configuration duplicated: " + toSave.folder() + "/" + toSave.name());
    }

    protected void delete(Side side) {
        ConfigurationGistTreeGenerator selector = side.selector();
        if (selector == null || !side.loggedIn() || side.gists() == null) return;
        GistConfiguration gist = selector.getSelectedGist();
        List<GistConfiguration> toRemove = new ArrayList<>();
        if (gist == null) {
            String folder = selector.getSelectedFolder();
            if (folder == null) return;
            if (!Utils.promptBoolean("Delete all configuration files from folder " + folder + " of repository " + side.name() + " ? ", mainPanel))
                return;
            side.gists().stream().filter(g -> folder.equals(g.folder())).collect(Collectors.toList()).forEach(g -> {
                side.gists().remove(g);
                g.delete(side.auth());
                toRemove.add(g);
            });
        } else {
            if (!Utils.promptBoolean("Delete configuration " + gist.folder() + "/" + gist.name() + " of repository " + side.name() + " ? ", mainPanel))
                return;
            gist.delete(side.auth());
            side.gists().remove(gist);
            toRemove.add(gist);
        }
        silently(() -> selector.removeGist(toRemove.toArray(new GistConfiguration[0])));
        if (side.displayed != null && toRemove.contains(side.displayed)) side.reload(null, -1);
        refreshSidesShowing(side.repository(), side);
    }

    protected void setThumbnail(Side side, boolean append) {
        ConfigurationGistTreeGenerator selector = side.selector();
        if (selector == null || !side.loggedIn() || selector.getSelectedGist() == null) return;
        Object image = ImageWindowManagerFactory.getImageManager().getDisplayer().getCurrentDisplayedImage();
        if (image instanceof ImagePlus) {
            BufferedImage bimage = getDisplayedImage((ImagePlus) image);
            bimage = IconUtils.zoomToSize(bimage, 128);
            if (append) selector.appendIconToCurrentlySelectedGist(bimage);
            else selector.setIconToCurrentlySelectedGist(bimage);
            selector.getSelectedGist().uploadThumbnail(side.auth());
            refreshSidesShowing(side.repository(), side);
        } else if (bacmmanLogger != null)
            bacmmanLogger.setMessage("No image displayed: open an image to use it as thumbnail");
    }

    protected void addThumbnailMenu(JButton button, Side side) {
        button.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent evt) {
                if (!SwingUtilities.isRightMouseButton(evt)) return;
                JPopupMenu menu = new JPopupMenu();
                Action append = new AbstractAction("Append Thumbnail") {
                    @Override
                    public void actionPerformed(ActionEvent e) {
                        setThumbnail(side, true);
                    }
                };
                append.setEnabled(side.loggedIn() && side.selector() != null && side.selector().getTree().getSelectionCount() == 1);
                menu.add(append);
                menu.show(button, evt.getX(), evt.getY());
            }
        });
    }

    /**
     * @param mode {@link #MODE_REPOSITORIES}: compare configurations of two repositories (A on the left, B on the right). {@link #MODE_DATASET}: compare the current dataset (left) with a repository (right). {@link #MODE_ORIGINAL}: compare the current dataset, a local copy (left), with its original (right)
     */
    protected void setLibraryMode(int mode) {
        boolean wasOriginal = originalMode;
        this.repoMode = mode == MODE_REPOSITORIES;
        this.originalMode = mode == MODE_ORIGINAL && localCopy != null;
        if (wasOriginal != originalMode) { // right side: repository or original
            if (remoteConfig != null) remoteConfig.unRegister();
            remoteConfig = null;
            remoteConfigJSP.setViewportView(null);
            if (remoteSelector != null) remoteSelector.flush();
            remoteSelector = null; // created again when the repository is displayed
            originalConfiguration = null;
            originalXP = null;
            originalItemsMode = null;
            if (originalMode) {
                readOriginal();
                remoteSelectorJSP.setViewportView(originalSelectorPanel);
            }
            startTracking(sideB, null, -1);
        }
        credentialsContainer.setVisible(!originalMode);
        setThumbnailButton.setVisible(!originalMode);
        duplicateRemote.setVisible(!originalMode);
        deleteRemote.setVisible(!originalMode);
        reloadOriginal.setVisible(originalMode);
        credentialPanelA.setVisible(repoMode);
        ((CollapsiblePanel) credentialPanel).setTitle(repoMode ? "Repository B" : "Repository");
        localSelectorJCB.setVisible(!repoMode);
        localGistSelectorJSP.setVisible(repoMode);
        leftActionPanel.setVisible(repoMode);
        saveToRemote.setVisible(!repoMode && !originalMode);
        layoutActionAndCredentialPanels(repoMode);
        String sA = " (A)", sB = repoMode ? " (B)" : "";
        saveLocalChanges.setText("Save changes" + sA);
        setThumbnailA.setText("Set Thumbnail" + sA);
        duplicateA.setText("Duplicate" + sA);
        deleteA.setText("Delete" + sA);
        saveRemoteChanges.setText("Save changes" + (originalMode ? " (original)" : sB));
        setThumbnailButton.setText("Set Thumbnail" + sB);
        duplicateRemote.setText("Duplicate" + sB);
        deleteRemote.setText("Delete" + sB);
        setTitle(remoteSelectorJSP, repoMode ? "Configuration File B" : (originalMode ? "Original Item" : "Library Configuration File"));
        setTitle(localSelectorPanel, repoMode ? "Configuration File A" : "Local Item");
        copyToLocal.setText(repoMode ? "◀ Overwrite B to A" : (originalMode ? "◀ Copy to local copy" : "◀ Copy to current dataset"));
        copyToRemote.setText(repoMode ? "Overwrite A to B ▶" : (originalMode ? "Copy to original ▶" : "Copy to library ▶"));
        copyNewToA.setVisible(repoMode);
        copyNewToB.setVisible(repoMode);
        copyNewToA.setToolTipText(formatHint("Creates a new configuration in repository A, copy of configuration B (including unsaved modifications). The folder selected in repository A, if any, is proposed as folder of the new configuration", true));
        copyNewToB.setToolTipText(formatHint("Creates a new configuration in repository B, copy of configuration A (including unsaved modifications). The folder selected in repository B, if any, is proposed as folder of the new configuration", true));
        String left = repoMode ? "configuration A (left)" : "the configuration of the current dataset (left)";
        String right = repoMode ? "configuration B (right)" : "the library configuration (right)";
        String linkHint = "<br/>The copy is not linked to the configuration it comes from. <b>Right-click</b>: copy and link (with or without auto-update)";
        copyToLocal.setToolTipText(formatHint((repoMode ? "Replaces configuration A (left) by configuration B (right).<br/>The copy is only made in the tree of A: click <em>Save changes (A)</em> to store it" : "Copies the displayed library configuration to the current dataset") + linkHint, true));
        copyToRemote.setToolTipText(formatHint("Replaces " + right + " by " + left + (repoMode ? "" : ", except positions and notes") + ".<br/>The copy is only made in the tree: click <em>Save changes" + (repoMode ? " (B)" : "") + "</em> to store it" + linkHint, true));
        saveToRemote.setToolTipText(formatHint("Saves the configuration of the current dataset as a new configuration of the repository.<br />A password must be provided to perform this action", true));
        for (Side side : new Side[]{sideA, sideB}) {
            String repo = side.a ? "repository A" : (repoMode ? "repository B" : "the repository");
            JButton save = side.a ? saveLocalChanges : saveRemoteChanges, thumb = side.a ? setThumbnailA : setThumbnailButton, dup = side.a ? duplicateA : duplicateRemote, del = side.a ? deleteA : deleteRemote;
            save.setToolTipText(formatHint("Stores the modifications of the configuration tree (edition, drag and drop, copy) in the selected configuration of " + repo + ". Configurations with unsaved modifications are indicated in the title of their tree.<br />A password must be provided to perform this action", true));
            thumb.setToolTipText(formatHint("Sets the active image as thumbnail of the selected configuration of " + repo + " and uploads it. Right click: append a thumbnail", true));
            dup.setToolTipText(formatHint("Creates a copy of the displayed configuration (including unsaved modifications) in " + repo, true));
            del.setToolTipText(formatHint("Deletes the selected configuration from " + repo + ". If a folder is selected: deletes all its configurations", true));
        }
        if (originalMode) {
            copyToLocal.setToolTipText(formatHint("Replaces the displayed configuration of the local copy (left) by the displayed configuration of the original (right). Whole configuration: positions are not copied.<br/>The configuration of the local copy is modified as when it is edited: it is saved with the dataset", true));
            copyToRemote.setToolTipText(formatHint("Replaces the displayed configuration of the original (right) by the displayed configuration of the local copy (left). Whole configuration: positions are not copied.<br/>The copy is only made in the tree: click <em>Save changes (original)</em> to write it to the original", true));
            saveRemoteChanges.setToolTipText(formatHint("Writes the modifications of the configuration of the original (edition, drag and drop, copy, for all displayed items) to the original. Paths are re-written for the original, as when the local copy is sent.<br/>The original must not be open elsewhere. Its configuration is then modified since the last synchronization: at the next synchronization it is copied to the local copy, or it is a conflict if the configuration of the local copy was also modified", true));
            reloadOriginal.setToolTipText(formatHint("Reads the configuration of the original again. Unsaved modifications of the original are lost", true));
            originalSelectorJCB.setToolTipText(formatHint("Item of the configuration of the original to display. It follows the item selected for the local copy, when the original has an item with the same name", true));
        }
        String dnd = "<br/>Parameters can be dragged from the other tree and dropped in this tree: items of a list are added when dropped on a list of the same kind (e.g. object classes, transformations), other parameters replace the content of the compatible parameter they are dropped on (e.g. an object class on an object class, a list of transformations on a list of transformations). Incompatible drops are not allowed";
        localConfigJSP.setToolTipText(formatHint((repoMode ? "Configuration selected in repository A. Differences with configuration B are displayed in blue. Modifications are indicated in the title and stored with <em>Save changes (A)</em>" : (originalMode ? "Configuration tree of the local copy (current dataset). Differences with the configuration of the original are displayed in blue" : "Configuration tree of the current dataset. Differences with the selected library configuration are displayed in blue (particular case: processing pipeline of each position is compared to the processing pipeline template of the library configuration)")) + dnd, true));
        if (originalMode) remoteConfigJSP.setToolTipText(formatHint("Configuration of the original of the local copy, displayed with the paths of the local copy. Differences with the configuration of the local copy are displayed in blue. Modifications are indicated in the title and written to the original with <em>Save changes (original)</em>" + dnd, true));
        else remoteConfigJSP.setToolTipText(formatHint("Configuration selected in " + (repoMode ? "repository B" : "the repository") + ". Differences with the configuration displayed on the left are displayed in blue. Modifications are indicated in the title and stored with <em>Save changes" + (repoMode ? " (B)" : "") + "</em>" + dnd, true));
        // reset left side
        if (localConfig != null) localConfig.unRegister();
        localConfig = null;
        localConfigJSP.setViewportView(null);
        startTracking(sideA, null, -1);
        if (currentMode != null) {
            GistConfiguration.TYPE cur = currentMode;
            currentMode = null;
            setMode(cur);
        }
        if (repoMode) updateLocalGistSelector();
        if (originalMode) startTracking(sideB, null, -1);
        updateCompareParameters();
        updateEnableButtons();
        updateTitles();
        mainPanel.revalidate();
        mainPanel.repaint();
    }

    /**
     * A vs B mode: repository panels side by side, buttons of each repository in a 2x2 grid on each side, copy buttons in the middle.
     * Current dataset vs repository mode: a single repository panel on one line over the whole width, buttons on a single line
     */
    protected void layoutActionAndCredentialPanels(boolean repoMode) {
        int CS = GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW;
        repositoryCredentialPanel.setSingleLine(!repoMode);
        credentialsContainer.removeAll(); // A and B of same width in A vs B mode. Current dataset mode: B over the whole width (same size must be off: it would count the spanned width for each column)
        credentialsContainer.setLayout(new GridLayoutManager(1, 2, new Insets(0, 0, 0, 0), -1, -1, repoMode, false));
        credentialsContainer.add(credentialPanelA, new GridConstraints(0, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, CS, CS, null, null, null, 0, false));
        credentialsContainer.add(credentialPanel, new GridConstraints(0, repoMode ? 1 : 0, 1, repoMode ? 1 : 2, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, CS, CS, null, null, null, 0, false));
        java.util.function.BiConsumer<JPanel, JButton[][]> grid = (panel, buttons) -> { // null: cell spanned by the previous button
            panel.removeAll();
            int cols = buttons[0].length;
            panel.setLayout(new GridLayoutManager(buttons.length, cols, new Insets(0, 0, 0, 0), -1, -1, true, false));
            for (int r = 0; r < buttons.length; ++r) {
                for (int c = 0; c < cols; ++c) {
                    if (buttons[r][c] == null) continue;
                    int span = 1;
                    while (c + span < cols && buttons[r][c + span] == null) ++span;
                    panel.add(buttons[r][c], new GridConstraints(r, c, 1, span, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, CS, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
                }
            }
        };
        actionPanel.removeAll();
        if (originalMode) {
            grid.accept(middleActionPanel, new JButton[][]{{copyToLocal, copyToRemote}});
            grid.accept(rightActionPanel, new JButton[][]{{saveRemoteChanges, reloadOriginal}});
            actionPanel.setLayout(new GridLayoutManager(1, 4, new Insets(0, 0, 0, 0), -1, -1));
            actionPanel.add(leftActionPanel, new GridConstraints(0, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, CS, CS, null, null, null, 0, false)); // hidden
            actionPanel.add(middleActionPanel, new GridConstraints(0, 1, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, CS, CS, null, null, null, 0, false));
            actionPanel.add(rightActionPanel, new GridConstraints(0, 2, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, CS, CS, null, null, null, 0, false));
            actionPanel.add(new Spacer(), new GridConstraints(0, 3, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_WANT_GROW, 1, null, null, null, 0, false));
        } else if (repoMode) {
            grid.accept(middleActionPanel, new JButton[][]{{copyToLocal, copyToRemote}, {copyNewToA, copyNewToB}});
            grid.accept(rightActionPanel, new JButton[][]{{saveRemoteChanges, setThumbnailButton}, {duplicateRemote, deleteRemote}});
            actionPanel.setLayout(new GridLayoutManager(1, 5, new Insets(0, 0, 0, 0), -1, -1));
            actionPanel.add(leftActionPanel, new GridConstraints(0, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, CS, CS, null, null, null, 0, false));
            actionPanel.add(new Spacer(), new GridConstraints(0, 1, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_WANT_GROW, 1, null, null, null, 0, false));
            actionPanel.add(middleActionPanel, new GridConstraints(0, 2, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, CS, CS, null, null, null, 0, false));
            actionPanel.add(new Spacer(), new GridConstraints(0, 3, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_WANT_GROW, 1, null, null, null, 0, false));
            actionPanel.add(rightActionPanel, new GridConstraints(0, 4, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, CS, CS, null, null, null, 0, false));
        } else {
            grid.accept(middleActionPanel, new JButton[][]{{copyToLocal, copyToRemote, saveToRemote}});
            grid.accept(rightActionPanel, new JButton[][]{{setThumbnailButton, saveRemoteChanges, duplicateRemote, deleteRemote}});
            actionPanel.setLayout(new GridLayoutManager(1, 4, new Insets(0, 0, 0, 0), -1, -1));
            actionPanel.add(leftActionPanel, new GridConstraints(0, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, CS, CS, null, null, null, 0, false)); // hidden
            actionPanel.add(middleActionPanel, new GridConstraints(0, 1, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, CS, CS, null, null, null, 0, false));
            actionPanel.add(rightActionPanel, new GridConstraints(0, 2, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, CS, CS, null, null, null, 0, false));
            actionPanel.add(new Spacer(), new GridConstraints(0, 3, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_WANT_GROW, 1, null, null, null, 0, false));
        }
        credentialsContainer.revalidate();
        actionPanel.revalidate();
    }

    protected static void setTitle(JComponent c, String title) {
        setTitle(c, title, false);
    }

    /**
     * @param highlight displays the title in red
     */
    protected static void setTitle(JComponent c, String title, boolean highlight) {
        if (c.getBorder() instanceof TitledBorder) {
            TitledBorder b = (TitledBorder) c.getBorder();
            b.setTitle(title);
            b.setTitleColor(highlight ? Color.RED.darker() : UIManager.getColor("TitledBorder.titleColor"));
        }
        c.repaint();
    }

    protected UserAuth getAuthA() {
        return repositoryCredentialPanelA.getAuth();
    }

    protected void updateLocalGistSelector() {
        if (!repoMode || currentMode == null) return;
        if (gistsA == null) fetchGistsA();
        if (localSelector == null) {
            localSelector = new ConfigurationGistTreeGenerator(gistsA, currentMode, (g, oc) -> onSelect(sideA, g, oc)).setContextMenu((n, menu) -> addLibraryItemMenu(sideA, menu));
            localGistSelectorJSP.setViewportView(localSelector.getTree());
            updateLocalConfigTree(null, -1);
        } else {
            silently(() -> localSelector.updateTree(gistsA, currentMode, false));
        }
    }

    private void fetchGistsA() {
        GistRepository repo = repositoryCredentialPanelA.getRepository();
        if (repo == null || !repositoryCredentialPanelA.loadAllowed(repo.getAuth())) { // public items of remote repositories are loaded only on user request
            gistsA = new ArrayList<>();
            loggedInA = false;
        } else {
            gistsA = new ArrayList<>(GistConfiguration.getConfigurations(repo, bacmmanLogger));
            loggedInA = repo.isWritable();
            repositoryCredentialPanelA.persistUsername();
        }
        updateEnableButtons();
    }

    /**
     * Displays a configuration of repository A in the left tree (repository vs repository mode)
     */
    public void updateLocalConfigTree(GistConfiguration gist, int objectClass) {
        if (localConfig != null) localConfig.unRegister();
        localConfig = null;
        if (gist != null) {
            Experiment xpA = gist.getExperiment(null, false);
            if (xpA != null) {
                ContainerParameter root = GistConfiguration.getParameter(gist, objectClass, currentMode, null);
                localConfig = new ConfigurationTreeGenerator(xpA, root, v -> checkModified(), (s, l) -> {
                }, s -> {
                }, null, null).rootVisible(false).setRepository(gist.getRepository());
            }
        }
        localConfigJSP.setViewportView(localConfig == null ? null : localConfig.getTree());
        startTracking(sideA, gist, objectClass);
        updateCompareParameters();
        updateEnableButtons();
    }

    static final String[] LINK_KEYS = new String[]{ConfigIDAware.key, ConfigIDAware.idxKey, ConfigIDAware.autoUpdateKey};

    protected static JSONObject withoutLinkKeys(JSONObject o) {
        JSONObject res = new JSONObject(o);
        for (String k : LINK_KEYS) res.remove(k);
        return res;
    }

    protected static JSONObject copy(JSONObject o) {
        try {
            return JSONUtils.parse(o.toJSONString());
        } catch (ParseException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * @return experiment of a whole configuration as stored (linked blocks are not updated from their linked configurations)
     */
    protected static Experiment storedExperiment(GistConfiguration whole) {
        Experiment res = new Experiment("");
        res.initFromJSONEntry(copy(whole.getContent()));
        return res;
    }

    protected static ConfigIDAware block(Experiment xp, GistConfiguration.TYPE type, int objectClass) {
        switch (type) {
            case PRE_PROCESSING:
                return xp.getPreProcessingTemplate();
            case MEASUREMENTS:
                return xp.getMeasurements();
            case PROCESSING:
                return objectClass >= 0 && objectClass < xp.getStructureCount() ? xp.getStructure(objectClass).getProcessingPipelineParameter() : null;
            default:
                return null;
        }
    }

    protected static String describe(GistConfiguration.TYPE type, int objectClass, Experiment xp) {
        switch (type) {
            case PRE_PROCESSING:
                return "Pre-processing";
            case MEASUREMENTS:
                return "Measurements";
            case PROCESSING:
                return "Processing of object class " + (xp != null && objectClass < xp.getStructureCount() ? "'" + xp.getStructure(objectClass).getName() + "'" : "#" + objectClass);
            default:
                return type.name();
        }
    }

    /**
     * A block of the configuration being saved, that is linked with auto update to another configuration and that was modified
     */
    protected static class EditedLinkedBlock {
        final GistConfiguration.TYPE type;
        final int objectClass;
        final JSONObject edited;
        final ConfigIDAware block; // block of the experiment that will be saved
        final GistConfiguration linked;
        final int linkedObjectClass;

        EditedLinkedBlock(GistConfiguration.TYPE type, int objectClass, JSONObject edited, ConfigIDAware block, GistConfiguration linked, int linkedObjectClass) {
            this.type = type;
            this.objectClass = objectClass;
            this.edited = edited;
            this.block = block;
            this.linked = linked;
            this.linkedObjectClass = linkedObjectClass;
        }
    }

    /**
     * @return the edited block if it is linked with auto update to another configuration and differs from the content of the linked configuration, null otherwise
     */
    protected EditedLinkedBlock checkLinkedBlock(GistConfiguration gist, GistConfiguration.TYPE type, int objectClass, JSONObject edited, ConfigIDAware block) {
        if (block == null || block.getConfigID() == null || GistConfiguration.sameLink(block.getConfigID(), gist.getID())) return null;
        if (block.getAutoUpdate() == null || !block.getAutoUpdate().getSelected()) return null;
        if (edited == null)
            edited = (JSONObject) ((Parameter) block).toJSONEntry(); // linked blocks are serialized as objects
        try {
            GistRepository repo = GistConfiguration.resolveLink(gist.getRepository(), block.getConfigID());
            GistConfiguration linked = new GistConfiguration(repo, block.getConfigID());
            int linkedIdx = GistConfiguration.TYPE.WHOLE.equals(linked.getType()) && GistConfiguration.TYPE.PROCESSING.equals(type) ? block.getConfigItemIdx() : -1;
            ContainerParameter linkedBlock = GistConfiguration.getParameter(linked, linkedIdx, type, null);
            if (linkedBlock == null) return null;
            if (withoutLinkKeys(edited).equals(withoutLinkKeys((JSONObject) linkedBlock.toJSONEntry())))
                return null; // not modified
            return new EditedLinkedBlock(type, objectClass, edited, block, linked, linkedIdx);
        } catch (IOException | RuntimeException e) {
            logger.debug("Could not retrieve linked configuration {}", block.getConfigID(), e);
            if (bacmmanLogger != null)
                bacmmanLogger.setMessage("Could not check linked configuration " + block.getConfigID() + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * Stores the modifications made in a configuration tree to its configuration.
     * If a block linked with auto update to another configuration was modified (its modifications would be replaced by the linked configuration when loaded), the user can store the modifications in the linked configuration, unlink the block, or cancel.
     *
     * @param root        root of the tree, obtained from the configuration (for a whole configuration displayed as a whole, the tree is the configuration's experiment)
     * @param objectClass object class of the block (processing step), -1 otherwise
     * @return true if modifications were stored
     */
    protected boolean saveChanges(GistConfiguration gist, int objectClass, ContainerParameter root, UserAuth auth) {
        if (gist == null || root == null) return false;
        List<EditedLinkedBlock> linkedEdits = new ArrayList<>();
        Experiment toSave = null; // experiment to save for whole configurations
        if (GistConfiguration.TYPE.WHOLE.equals(gist.getType())) {
            if (GistConfiguration.TYPE.WHOLE.equals(currentMode)) { // the tree is the whole experiment: its blocks keep their links
                toSave = (Experiment) root;
                List<Pair<GistConfiguration.TYPE, Integer>> blocks = new ArrayList<>();
                blocks.add(new Pair<>(GistConfiguration.TYPE.PRE_PROCESSING, -1));
                blocks.add(new Pair<>(GistConfiguration.TYPE.MEASUREMENTS, -1));
                for (int oc = 0; oc < toSave.getStructureCount(); ++oc)
                    blocks.add(new Pair<>(GistConfiguration.TYPE.PROCESSING, oc));
                for (Pair<GistConfiguration.TYPE, Integer> b : blocks) {
                    ConfigIDAware block = block(toSave, b.key, b.value);
                    EditedLinkedBlock e = checkLinkedBlock(gist, b.key, b.value, null, block);
                    if (e != null) linkedEdits.add(e);
                }
            } else { // a block of the whole configuration is displayed: its link was replaced by a link to the configuration itself. It is applied to the stored configuration, that has the actual link
                toSave = storedExperiment(gist);
                ConfigIDAware block = block(toSave, currentMode, objectClass);
                if (block == null) return false;
                JSONObject edited = (JSONObject) root.toJSONEntry();
                block.initFromJSONEntry(withoutLinkKeys(edited));
                EditedLinkedBlock e = checkLinkedBlock(gist, currentMode, objectClass, edited, block);
                if (e != null) linkedEdits.add(e);
            }
        }
        if (!linkedEdits.isEmpty()) {
            Experiment xpForNames = toSave;
            String blocks = linkedEdits.stream().map(e -> describe(e.type, e.objectClass, xpForNames) + " (linked to " + e.linked.folder() + "/" + e.linked.name() + ")").collect(Collectors.joining("\n - ", " - ", ""));
            String[] options = new String[]{"Save to linked configuration" + (linkedEdits.size() > 1 ? "s" : ""), "Unlink block" + (linkedEdits.size() > 1 ? "s" : ""), "Cancel"};
            int choice = JOptionPane.showOptionDialog(mainPanel, "Modified block(s) linked to another configuration with auto update:\n" + blocks + "\n\nWhen the configuration is loaded, these blocks are replaced by the linked configurations, so the modifications would be lost.\n\n"
                            + "Save to linked configuration: the modifications are stored in the linked configuration (and in all configurations that link it)\n"
                            + "Unlink block: the link to the other configuration is removed, the modifications are stored in this configuration only",
                    "Modified linked block", JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE, null, options, options[0]);
            if (choice == 0) {
                for (EditedLinkedBlock e : linkedEdits) {
                    if (!saveToLinked(e, auth)) return false;
                }
            } else if (choice == 1) {
                for (EditedLinkedBlock e : linkedEdits) bacmman.ui.gui.configuration.ConfigurationTreeGenerator.removeLink(e.block);
            } else return false;
        }
        JSONObject content = toSave != null ? toSave.toJSONEntry() : (JSONObject) root.toJSONEntry();
        if (!checkLinks(content, gist.getType(), gist.getRepository())) return false;
        removeSelfReferences(content, gist.getID(), gist.getRepository());
        JSONObject original = gist.getContent();
        if (content.equals(original)) {
            if (bacmmanLogger != null)
                bacmmanLogger.setMessage("No modification to save for " + gist.folder() + "/" + gist.name());
            return false;
        }
        gist.setJsonContent(content).uploadIfNecessary(auth);
        if (bacmmanLogger != null)
            bacmmanLogger.setMessage("Modifications saved: " + gist.folder() + "/" + gist.name());
        checkPrivateLinks(gist);
        return true;
    }

    /**
     * Stores an edited block in the configuration it is linked to
     */
    protected boolean saveToLinked(EditedLinkedBlock e, UserAuth auth) {
        GistConfiguration linked = e.linked;
        if (!linked.getRepository().isWritable()) {
            if (bacmmanLogger != null)
                bacmmanLogger.setMessage("Cannot modify linked configuration " + linked.folder() + "/" + linked.name() + ": its repository is not writable (connect with a token)");
            return false;
        }
        JSONObject content;
        if (GistConfiguration.TYPE.WHOLE.equals(linked.getType())) {
            Experiment base = storedExperiment(linked);
            ConfigIDAware block = block(base, e.type, e.linkedObjectClass);
            if (block == null) return false;
            block.initFromJSONEntry(withoutLinkKeys(e.edited));
            content = base.toJSONEntry();
        } else {
            content = withoutLinkKeys(e.edited);
            JSONObject stored = linked.getContent();
            for (String k : LINK_KEYS)
                if (stored.containsKey(k)) content.put(k, stored.get(k)); // keep links of the linked configuration
        }
        if (!checkLinks(content, linked.getType(), linked.getRepository())) return false;
        removeSelfReferences(content, linked.getID(), linked.getRepository());
        linked.setJsonContent(content).uploadIfNecessary(null); // repository of the linked configuration, with its credentials
        if (bacmmanLogger != null)
            bacmmanLogger.setMessage("Modifications saved in linked configuration: " + linked.folder() + "/" + linked.name());
        checkPrivateLinks(linked);
        return true;
    }

    /**
     * Removes links of configuration blocks to the configuration itself (set when the configuration is displayed)
     */
    protected static void removeSelfReferences(Object json, String id, GistRepository repository) {
        if (id == null) return;
        removeSelfReferences(json, id, repository == null ? null : repository.toURL(id));
    }

    /**
     * Removes links of configuration blocks to the configuration itself (set when the configuration is displayed)
     *
     * @param url url of the configuration (self links can also be stored as urls, e.g. after a copy from a dataset)
     */
    protected static void removeSelfReferences(Object json, String id, String url) {
        if (id == null) return;
        if (json instanceof JSONObject) {
            JSONObject o = (JSONObject) json;
            Object link = o.get(ConfigIDAware.key);
            if (id.equals(link) || (url != null && url.equals(link))) {
                o.remove(ConfigIDAware.key);
                o.remove(ConfigIDAware.idxKey);
                o.remove(ConfigIDAware.autoUpdateKey);
            }
            for (Object v : o.values()) removeSelfReferences(v, id, url);
        } else if (json instanceof JSONArray) {
            for (Object v : (JSONArray) json) removeSelfReferences(v, id, url);
        }
    }

    /**
     * Collects the links of the blocks of a configuration that are updated automatically (auto update): the linked configurations of the other blocks are read only on request (no query)
     */
    protected static void collectLinks(Object json, Set<String> res) {
        if (json instanceof JSONObject) {
            JSONObject o = (JSONObject) json;
            Object id = o.get(ConfigIDAware.key);
            if (id instanceof String && "true".equals(String.valueOf(o.get(ConfigIDAware.autoUpdateKey)))) res.add((String) id); // stored as "true" (choice parameter)
            for (Object v : o.values()) collectLinks(v, res);
        } else if (json instanceof JSONArray) {
            for (Object v : (JSONArray) json) collectLinks(v, res);
        }
    }

    /**
     * Before a configuration is stored in {@param target}: links are converted to their stored form (see {@link GistConfiguration#toStoredForm}), and links that the users of {@param target} cannot read (configurations of this computer) can be replaced by copies, by existing configurations, or removed. {@param content} is modified accordingly
     * @return false if the user cancelled: the configuration must not be stored
     */
    protected boolean checkLinks(JSONObject content, GistConfiguration.TYPE type, GistRepository target) {
        // remote repository: links to local repositories that are kept are relative to the dataset folder, or in repository A vs B mode to the folder of the local library of the other side
        java.nio.file.Path base = null;
        String baseName = null;
        if (target != null && !GistRepository.TYPE.LOCAL.equals(target.getType())) {
            if (!repoMode) {
                base = xp == null ? null : xp.getPath();
                baseName = "dataset";
            } else {
                for (Side s : new Side[]{sideA, sideB}) {
                    GistRepository r = s.repository();
                    if (r instanceof bacmman.github.gist.LocalRepository && GistRepository.TYPE.LOCAL.equals(r.getType()) && !r.getKey().equals(target.getKey())) {
                        base = ((bacmman.github.gist.LocalRepository) r).getFolder().toPath();
                        baseName = "local library";
                    }
                }
            }
        }
        if (base != null) LocalLinks.resolveAll(content, base); // links stored relative to this folder, e.g. by a previous save or copy
        GistConfiguration.toStoredForm(content, target); // links to the repository relative to it, links to other local repositories relative to its folder
        java.nio.file.Path datasetDir = !repoMode && xp != null ? xp.getPath() : null; // configuration of the dataset: its model files can be stored in the repository
        LinkCheckDialog.Result r = LinkCheckDialog.check(content, type, target, mainPanel, bacmmanLogger, base, baseName, datasetDir, GistRepository.TYPE.LOCAL.equals(target.getType()) ? decidedModelLinks : null);
        if (!r.cancelled) decidedModelLinks.clear();
        if (r.copied > 0) SwingUtilities.invokeLater(() -> { // copies are new configurations of the target repository
            for (Side s : new Side[]{sideA, sideB}) {
                if (s != null && s.selector() != null && s.repository() != null && s.repository().getKey().equals(target.getKey())) refresh(s);
            }
        });
        return !r.cancelled;
    }

    /**
     * If the configuration is public and its repository does not allow reading private items with their url (GitLab), checks that the configurations it links (recursively) are public, and offers to make them public
     */
    protected void checkPrivateLinks(GistConfiguration gist) {
        GistRepository repo = gist.getRepository();
        if (repo == null || repo.privateItemsAccessibleByURL() || !gist.isVisible() || !repo.isWritable()) return;
        Set<String> visited = new HashSet<>();
        List<GistItem> privateItems = new ArrayList<>();
        Deque<String> queue = new ArrayDeque<>();
        Set<String> l = new HashSet<>();
        collectLinks(gist.getContent(), l);
        queue.addAll(l);
        while (!queue.isEmpty()) {
            String link = queue.poll();
            if (!visited.add(link) || GistConfiguration.sameLink(link, gist.getID())) continue;
            String id = repo.idFromURL(link) != null ? repo.idFromURL(link) : (link.contains("/") ? null : link);
            if (id == null) continue; // other repository
            try {
                GistItem item = repo.get(id);
                if (!item.isVisible()) privateItems.add(item);
                GistConfiguration c = new GistConfiguration(item);
                Set<String> sub = new HashSet<>();
                if (c.getType() != null) collectLinks(c.getContent(), sub);
                queue.addAll(sub);
            } catch (IOException | RuntimeException e) {
                logger.debug("Could not check linked configuration {}", link, e);
            }
        }
        if (privateItems.isEmpty()) return;
        String names = privateItems.stream().map(i -> {
            GistConfiguration c = new GistConfiguration(i);
            return c.getType() == null ? i.getID() : c.folder() + "/" + c.name();
        }).collect(Collectors.joining(", "));
        if (Utils.promptBoolean("Public configuration " + gist.folder() + "/" + gist.name() + " links private configuration(s): " + names + ".\nOn " + repo.getKey() + " private items cannot be read without a token: users would get the copy stored in the configuration, without updates.\nMake them public ?", mainPanel)) {
            for (GistItem i : privateItems) {
                try {
                    repo.update(i.getID(), null, true, null);
                } catch (IOException e) {
                    if (bacmmanLogger != null)
                        bacmmanLogger.setMessage("Could not make " + i.getID() + " public: " + e.getMessage());
                }
            }
        }
    }

    public void updateLocalSelector() {
        if (repoMode) return; // left side displays a configuration of repository A
        if (db == null || currentMode == null || localSelectorJCB.getSelectedIndex() < 0) {
            localConfigJSP.setViewportView(null);
            localConfig = null;
            updateCompareParameters();
            return;
        }
        ContainerParameter root;
        switch (currentMode) {
            case WHOLE:
            default:
                root = xp;
                break;
            case PROCESSING:
                root = xp.getStructure(localSelectorJCB.getSelectedIndex()).getProcessingPipelineParameter();
                break;
            case PRE_PROCESSING: {
                int idx = localSelectorJCB.getSelectedIndex() - 1;
                if (idx < 0) root = xp.getPreProcessingTemplate();
                else root = xp.getPosition(idx).getPreProcessingChain();
                break;
            }
            case MEASUREMENTS: {
                root = xp.getMeasurements();
                break;
            }
        }
        //ConfigurationTreeModel.SaveExpandState expState = localConfig == null || !localConfig.getRoot().equals(root) ? null : new ConfigurationTreeModel.SaveExpandState(localConfig.getTree());
        if (localConfig != null) localConfig.unRegister();
        localConfig = new ConfigurationTreeGenerator(xp, root, v -> {
        }, (s, l) -> {
        }, s -> {
        }, db, null).rootVisible(false);
        //if (expState != null) expState.setTree(remoteConfig.getTree()).restoreExpandedPaths(); // not working as tree changed // TODO make it work
        localConfigJSP.setViewportView(localConfig.getTree());
        startTracking(sideA, null, -1); // modifications of the dataset are saved with the dataset
        if (originalMode) syncOriginalSelection();
        updateCompareParameters();
        updateEnableButtons();
        logger.debug("set local tree: {}", currentMode);
    }

    // ------------------------------------------------------------------ local copy vs original

    /**
     * Reads the configuration of the original of the local copy (original mode). Does not update the display
     */
    protected void readOriginal() {
        originalConfiguration = null;
        originalXP = null;
        originalItemsMode = null;
        originalPathLabel.setText(localCopy == null ? "" : "<html>Original: " + localCopy.original + "</html>");
        if (localCopy == null) return;
        try {
            originalConfiguration = LocalCopies.readOriginalConfiguration(localCopy);
            originalXP = originalConfiguration.getExperiment();
        } catch (IOException | RuntimeException e) {
            logger.error("Could not read the configuration of the original: {}", localCopy.original, e);
            originalConfiguration = null;
            originalXP = null;
            if (bacmmanLogger != null) bacmmanLogger.setMessage("Could not read the configuration of the original: " + e.getMessage());
        }
    }

    /**
     * Reads the configuration of the original again and displays it. Unsaved modifications are lost
     */
    protected void loadOriginal() {
        readOriginal();
        updateOriginalSelector();
        startTracking(sideB, null, -1);
        updateEnableButtons();
    }

    /**
     * Items of the configuration of the original for the current scope (same as items of the current dataset)
     */
    protected void updateOriginalSelector() {
        updatingOriginalSelector = true;
        try {
            originalSelectorJCB.removeAllItems();
            originalItemsMode = currentMode;
            if (originalXP != null && currentMode != null) {
                switch (currentMode) {
                    case WHOLE:
                    case MEASUREMENTS:
                    default:
                        originalSelectorJCB.addItem("Original Dataset");
                        break;
                    case PRE_PROCESSING:
                        originalSelectorJCB.addItem("Template");
                        for (Position p : originalXP.getPositionParameter().getChildren()) originalSelectorJCB.addItem(p.getName()); // not toString: images of the original would be opened
                        break;
                    case PROCESSING:
                        for (Structure s : originalXP.getStructures().getChildren()) originalSelectorJCB.addItem(s.getName());
                        break;
                }
            }
            originalSelectorJCB.setSelectedIndex(-1);
            selectOriginalItemOfLocalItem();
        } finally {
            updatingOriginalSelector = false;
        }
        updateOriginalConfigTree();
    }

    /**
     * Selects the item of the original that has the name of the item selected in the current dataset, otherwise the item with the same index
     */
    protected void selectOriginalItemOfLocalItem() {
        int n = originalSelectorJCB.getItemCount();
        if (n == 0) return;
        int localIdx = localSelectorJCB.getSelectedIndex();
        String localItem = null; // name of the item of the current dataset
        if (xp != null && localIdx >= 0) {
            if (GistConfiguration.TYPE.PROCESSING.equals(currentMode) && localIdx < xp.getStructureCount()) localItem = xp.getStructure(localIdx).getName();
            else if (GistConfiguration.TYPE.PRE_PROCESSING.equals(currentMode)) localItem = localIdx == 0 ? "Template" : (localIdx - 1 < xp.getPositionCount() ? xp.getPosition(localIdx - 1).getName() : null);
        }
        int idx = -1;
        if (localItem != null) idx = ((DefaultComboBoxModel) originalSelectorJCB.getModel()).getIndexOf(localItem);
        if (idx < 0 && (GistConfiguration.TYPE.WHOLE.equals(currentMode) || GistConfiguration.TYPE.MEASUREMENTS.equals(currentMode))) idx = 0;
        if (idx < 0 && localIdx >= 0 && localIdx < n) idx = localIdx;
        if (idx < 0) idx = 0;
        originalSelectorJCB.setSelectedIndex(idx);
    }

    /**
     * Called when the item of the current dataset changes: the mapped item of the original is displayed
     */
    protected void syncOriginalSelection() {
        if (!originalMode || originalItemsMode == null || !originalItemsMode.equals(currentMode)) return; // items of the original are being updated
        int prevIdx = originalSelectorJCB.getSelectedIndex();
        updatingOriginalSelector = true;
        try {
            selectOriginalItemOfLocalItem();
        } finally {
            updatingOriginalSelector = false;
        }
        if (originalSelectorJCB.getSelectedIndex() != prevIdx || remoteConfig == null) updateOriginalConfigTree();
    }

    /**
     * @return block of the configuration {@param xp} mapped to the item {@param itemIdx} of the scope {@param mode}
     */
    protected static ContainerParameter getItem(Experiment xp, GistConfiguration.TYPE mode, int itemIdx) {
        if (xp == null || mode == null || itemIdx < 0) return null;
        switch (mode) {
            case WHOLE:
            default:
                return xp;
            case MEASUREMENTS:
                return xp.getMeasurements();
            case PROCESSING:
                return itemIdx < xp.getStructureCount() ? xp.getStructure(itemIdx).getProcessingPipelineParameter() : null;
            case PRE_PROCESSING:
                if (itemIdx == 0) return xp.getPreProcessingTemplate();
                return itemIdx - 1 < xp.getPositionCount() ? xp.getPosition(itemIdx - 1).getPreProcessingChain() : null;
        }
    }

    /**
     * Displays the selected item of the configuration of the original in the right tree. Modifications are kept in the configuration of the original (see {@link #trackedRoot(Side)})
     */
    protected void updateOriginalConfigTree() {
        if (remoteConfig != null) remoteConfig.unRegister();
        remoteConfig = null;
        ContainerParameter root = originalItemsMode != null && originalItemsMode.equals(currentMode) ? getItem(originalXP, currentMode, originalSelectorJCB.getSelectedIndex()) : null;
        if (root != null) {
            remoteConfig = new ConfigurationTreeGenerator(originalXP, root, v -> checkModified(), (s, l) -> {
            }, s -> {
            }, null, null).rootVisible(false);
        }
        remoteConfigJSP.setViewportView(remoteConfig == null ? null : remoteConfig.getTree());
        updateCompareParameters();
        checkModified();
        updateTitles();
        updateEnableButtons();
    }

    /**
     * Original mode: replaces the displayed configuration of one side by the displayed configuration of the other side. Both are configurations of the same dataset with the paths of the local copy: they are copied as they are, except positions (whole configuration) and output folders, that are those of the target
     *
     * @param toLocal true: from the original to the local copy
     */
    protected void copyBetweenLocalCopyAndOriginal(boolean toLocal) {
        ConfigurationTreeGenerator source = toLocal ? remoteConfig : localConfig, target = toLocal ? localConfig : remoteConfig;
        if (source == null || target == null) return;
        ContainerParameter src = source.getRoot(), dest = target.getRoot();
        if (!src.getClass().equals(dest.getClass())) {
            if (bacmmanLogger != null) bacmmanLogger.setMessage("Configurations are not of the same type");
            return;
        }
        ConfigurationMapping.CopyMapping mapping = ConfigurationMapping.CopyMapping.none(); // blocks: object classes and channels selected by the copied parameters are converted
        if (!(src instanceof Experiment)) {
            mapping = MappingPanel.forCopy(mainPanel, Collections.singletonList(src), ParameterUtils.getExperiment(dest), ConfigurationMapping.describe(src), mappingMemory(toLocal));
            if (mapping == null) {
                if (bacmmanLogger != null) bacmmanLogger.setMessage("Copy cancelled");
                return;
            }
        }
        Object json = JSONValue.parse(JSONValue.toJSONString(src.toJSONEntry())); // copy
        Object destJSON = dest.toJSONEntry();
        if (src instanceof Experiment && json instanceof JSONObject && destJSON instanceof JSONObject) {
            JSONObject jo = (JSONObject) json;
            jo.remove("positions");
            for (String k : new String[]{"outputPath", "imagePath"}) {
                if (((JSONObject) destJSON).containsKey(k)) jo.put(k, ((JSONObject) destJSON).get(k));
                else jo.remove(k);
            }
        }
        javax.swing.tree.TreeModel treeModel = target.getTree().getModel();
        List<String> removed = Collections.emptyList();
        try {
            dest.initFromJSONEntry(json);
            removed = mapping.apply(Collections.singletonList(src), Collections.singletonList(dest));
        } catch (RuntimeException e) {
            logger.error("Error copying configuration", e);
            dest.initFromJSONEntry(destJSON);
            if (bacmmanLogger != null) bacmmanLogger.setMessage("Could not copy configuration: " + e.getMessage());
            return;
        }
        if (treeModel instanceof bacmman.ui.gui.configuration.ConfigurationTreeModel) ((bacmman.ui.gui.configuration.ConfigurationTreeModel) treeModel).resetLinkedBlocks(dest);
        ((DefaultTreeModel) treeModel).nodeStructureChanged(dest);
        updateCompareParameters();
        localConfig.getTree().updateUI();
        remoteConfig.getTree().updateUI();
        checkModified();
        if (toLocal) {
            if (configurationChanged != null) configurationChanged.run();
            if (bacmmanLogger != null) bacmmanLogger.setMessage("Configuration of the original copied to the local copy");
        } else if (bacmmanLogger != null) bacmmanLogger.setMessage("Configuration of the local copy copied to the configuration of the original. Click <Save changes (original)> to write it to the original");
        if (!removed.isEmpty() && bacmmanLogger != null) bacmmanLogger.setMessage("Measurements removed (object class / channel without mapping): " + String.join(", ", removed));
    }

    /**
     * Writes the modified configuration of the original to the original
     *
     * @return true if it was written
     */
    protected boolean saveOriginal() {
        if (!originalMode || localCopy == null || originalXP == null || originalConfiguration == null) return false;
        checkModified();
        if (!sideB.modified) {
            if (bacmmanLogger != null) bacmmanLogger.setMessage("No modification to save in the original");
            return false;
        }
        try {
            LocalCopies.writeOriginalConfiguration(localCopy, originalXP.toJSONEntry(), originalConfiguration.stored, bacmmanLogger);
        } catch (IOException | RuntimeException e) {
            logger.error("Could not write the configuration of the original: {}", localCopy.original, e);
            JOptionPane.showMessageDialog(mainPanel, "The configuration of the original could not be written:\n" + e.getMessage(), "Save changes (original)", JOptionPane.ERROR_MESSAGE);
            return false;
        }
        if (bacmmanLogger != null) bacmmanLogger.setMessage("Configuration of the original saved: " + localCopy.original);
        loadOriginal();
        return true;
    }

    /**
     * Before the current dataset is closed: if the configuration of the original was modified and not saved, the user can save it
     */
    public void promptSaveOriginal() {
        if (!originalMode) return;
        checkModified();
        if (!sideB.modified) return;
        if (Utils.promptBoolean("The configuration of the original (Configuration Library) has unsaved modifications. Write them to the original ?", mainPanel)) saveOriginal();
    }

    public void focusGained() {
        datasetConfigurationReloaded();
        if (PROCESSING.equals(currentMode))
            setProcessing((String) localSelectorJCB.getSelectedItem()); // update object class list
    }

    /**
     * To be called when the configuration of the dataset may have been re-read from file (e.g. after running tasks: new instance): otherwise the library would display and modify the previous instance.
     * The dataset side is re-displayed, the library side and its unsaved modifications are kept
     */
    public void datasetConfigurationReloaded() {
        if (db == null || db.getExperiment() == xp) return;
        logger.warn("configuration of the dataset was re-read: update the library");
        if (bacmmanLogger != null) bacmmanLogger.setMessage("Configuration library: the configuration of the dataset was re-read, the dataset side is updated");
        xp = db.getExperiment();
        if (!repoMode) updateLocalSelector();
    }

    public void focusLost() {
        if (configurationChanged != null) configurationChanged.run();
    }

    public void display(JFrame parent) {
        dia = new Dial(parent, "Configuration Library");
        dia.setVisible(true);
        if (parent != null) { // in case configuration is modified by drag and drop -> update the configuration tree in the main window
            dia.addWindowFocusListener(new WindowFocusListener() {
                @Override
                public void windowGainedFocus(WindowEvent focusEvent) {
                    focusGained();
                }

                @Override
                public void windowLostFocus(WindowEvent focusEvent) {
                    focusLost();
                }
            });
        }
    }

    public void toFront() {
        dia.toFront();
    }

    /**
     * @return whether the window of the library is displayed
     */
    public boolean isDisplayed() {
        return dia != null && dia.isDisplayable() && dia.isVisible();
    }

    public void setDB(MasterDAO db) {
        setDB(db, null);
    }

    /**
     * @param localCopy local copy of {@param db}, if it is a local copy
     */
    public void setDB(MasterDAO db, LocalCopies.LocalCopy localCopy) {
        this.db = db;
        this.xp = db == null ? null : db.getExperiment();
        LocalCopies.LocalCopy prevCopy = this.localCopy;
        this.localCopy = db == null ? null : localCopy;
        updateOriginalModeItem();
        if (originalMode) {
            if (prevCopy != null && sideB.modified && bacmmanLogger != null) bacmmanLogger.setMessage("Unsaved modifications of the configuration of the original were discarded");
            readOriginal();
        }
        if (currentMode == null) {
            setWholeConfig();
        } else {
            GistConfiguration.TYPE cur = currentMode;
            currentMode = null;
            setMode(cur);
        }
        if (originalMode) startTracking(sideB, null, -1);
    }

    protected void setMode(GistConfiguration.TYPE cur) {
        switch (cur) {
            case WHOLE:
            default:
                setWholeConfig();
                break;
            case PRE_PROCESSING:
                setPreProcessing();
                break;
            case MEASUREMENTS:
                setMeasurements();
                break;
            case PROCESSING:
                setProcessing(null);
                break;
        }
    }

    /**
     * Method generated by IntelliJ IDEA GUI Designer
     * >>> IMPORTANT!! <<<
     * DO NOT edit this method OR call it in your code!
     *
     * @noinspection ALL
     */
    private void $$$setupUI$$$() {
        createUIComponents();
        mainPanel = new JPanel();
        mainPanel.setLayout(new GridLayoutManager(4, 1, new Insets(0, 0, 0, 0), -1, -1));
        nodePanel = new JPanel();
        nodePanel.setLayout(new GridLayoutManager(1, 4, new Insets(0, 0, 0, 0), -1, -1));
        mainPanel.add(nodePanel, new GridConstraints(0, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, null, null, null, 0, false));
        final JLabel label1 = new JLabel();
        label1.setText("Mode:");
        nodePanel.add(label1, new GridConstraints(0, 0, 1, 1, GridConstraints.ANCHOR_WEST, GridConstraints.FILL_NONE, GridConstraints.SIZEPOLICY_FIXED, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        final JLabel label2 = new JLabel();
        label2.setText("Scope:");
        nodePanel.add(label2, new GridConstraints(0, 2, 1, 1, GridConstraints.ANCHOR_WEST, GridConstraints.FILL_NONE, GridConstraints.SIZEPOLICY_FIXED, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        stepJCB = new JComboBox();
        final DefaultComboBoxModel defaultComboBoxModel1 = new DefaultComboBoxModel();
        defaultComboBoxModel1.addElement("Whole Configuration");
        defaultComboBoxModel1.addElement("Pre-processing");
        defaultComboBoxModel1.addElement("Processing");
        defaultComboBoxModel1.addElement("Measurements");
        stepJCB.setModel(defaultComboBoxModel1);
        nodePanel.add(stepJCB, new GridConstraints(0, 3, 1, 1, GridConstraints.ANCHOR_WEST, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        modeJCB = new JComboBox();
        final DefaultComboBoxModel defaultComboBoxModel2 = new DefaultComboBoxModel();
        defaultComboBoxModel2.addElement("Current Dataset vs Repository");
        defaultComboBoxModel2.addElement("Repository A vs Repository B");
        modeJCB.setModel(defaultComboBoxModel2);
        modeJCB.setToolTipText("<html>Current Dataset vs Repository: compare / copy the configuration of the current dataset with configurations of a repository<br />Repository A vs Repository B: compare / copy configurations of two repositories (or of the same repository)</html>");
        nodePanel.add(modeJCB, new GridConstraints(0, 1, 1, 1, GridConstraints.ANCHOR_WEST, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        mainSP = new JSplitPane();
        mainSP.setDividerLocation(255);
        mainSP.setOrientation(0);
        mainPanel.add(mainSP, new GridConstraints(3, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, new Dimension(300, 300), new Dimension(800, 800), null, 0, false));
        configSP = new JSplitPane();
        configSP.setDividerLocation(400);
        mainSP.setRightComponent(configSP);
        localConfigJSP = new JScrollPane();
        configSP.setLeftComponent(localConfigJSP);
        localConfigJSP.setBorder(BorderFactory.createTitledBorder(null, "Local Configuration", TitledBorder.DEFAULT_JUSTIFICATION, TitledBorder.DEFAULT_POSITION, null, null));
        remoteConfigJSP = new JScrollPane();
        configSP.setRightComponent(remoteConfigJSP);
        remoteConfigJSP.setBorder(BorderFactory.createTitledBorder(null, "Library Configuration", TitledBorder.DEFAULT_JUSTIFICATION, TitledBorder.DEFAULT_POSITION, null, null));
        selectorSP = new JSplitPane();
        selectorSP.setDividerLocation(180);
        mainSP.setLeftComponent(selectorSP);
        remoteSelectorJSP = new JScrollPane();
        selectorSP.setRightComponent(remoteSelectorJSP);
        remoteSelectorJSP.setBorder(BorderFactory.createTitledBorder(null, "Library Configuration File", TitledBorder.DEFAULT_JUSTIFICATION, TitledBorder.DEFAULT_POSITION, null, null));
        localSelectorPanel = new JPanel();
        localSelectorPanel.setLayout(new GridLayoutManager(2, 1, new Insets(0, 0, 0, 0), -1, -1));
        selectorSP.setLeftComponent(localSelectorPanel);
        localSelectorPanel.setBorder(BorderFactory.createTitledBorder(null, "Local Item", TitledBorder.DEFAULT_JUSTIFICATION, TitledBorder.DEFAULT_POSITION, null, null));
        localSelectorJCB = new JComboBox();
        localSelectorPanel.add(localSelectorJCB, new GridConstraints(0, 0, 1, 1, GridConstraints.ANCHOR_WEST, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        localGistSelectorJSP = new JScrollPane();
        localSelectorPanel.add(localGistSelectorJSP, new GridConstraints(1, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_WANT_GROW, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_WANT_GROW, null, null, null, 0, false));
        credentialsContainer = new JPanel();
        credentialsContainer.setLayout(new GridLayoutManager(1, 2, new Insets(0, 0, 0, 0), -1, -1, true, false));
        mainPanel.add(credentialsContainer, new GridConstraints(1, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, null, null, null, 0, false));
        credentialsContainer.add(credentialPanelA, new GridConstraints(0, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, null, null, null, 0, false));
        credentialsContainer.add(credentialPanel, new GridConstraints(0, 1, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, null, null, null, 0, false));
        actionPanel = new JPanel();
        actionPanel.setLayout(new GridLayoutManager(1, 5, new Insets(0, 0, 0, 0), -1, -1));
        mainPanel.add(actionPanel, new GridConstraints(2, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, null, null, null, 0, false));
        leftActionPanel = new JPanel();
        leftActionPanel.setLayout(new GridLayoutManager(2, 2, new Insets(0, 0, 0, 0), -1, -1, true, false));
        actionPanel.add(leftActionPanel, new GridConstraints(0, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, null, null, null, 0, false));
        saveLocalChanges = new JButton();
        saveLocalChanges.setText("Save changes");
        leftActionPanel.add(saveLocalChanges, new GridConstraints(0, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        setThumbnailA = new JButton();
        setThumbnailA.setText("Set Thumbnail");
        leftActionPanel.add(setThumbnailA, new GridConstraints(0, 1, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        duplicateA = new JButton();
        duplicateA.setText("Duplicate");
        leftActionPanel.add(duplicateA, new GridConstraints(1, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        deleteA = new JButton();
        deleteA.setText("Delete");
        leftActionPanel.add(deleteA, new GridConstraints(1, 1, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        final Spacer spacer1 = new Spacer();
        actionPanel.add(spacer1, new GridConstraints(0, 1, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_WANT_GROW, 1, null, null, null, 0, false));
        middleActionPanel = new JPanel();
        middleActionPanel.setLayout(new GridLayoutManager(2, 2, new Insets(0, 0, 0, 0), -1, -1, true, false));
        actionPanel.add(middleActionPanel, new GridConstraints(0, 2, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, null, null, null, 0, false));
        copyToLocal = new JButton();
        copyToLocal.setText("◀ Copy B to A");
        middleActionPanel.add(copyToLocal, new GridConstraints(0, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        copyToRemote = new JButton();
        copyToRemote.setText("Copy A to B ▶");
        middleActionPanel.add(copyToRemote, new GridConstraints(0, 1, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        saveToRemote = new JButton();
        saveToRemote.setText("Save to library (new) ▶");
        middleActionPanel.add(saveToRemote, new GridConstraints(1, 0, 1, 2, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        final Spacer spacer2 = new Spacer();
        actionPanel.add(spacer2, new GridConstraints(0, 3, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_WANT_GROW, 1, null, null, null, 0, false));
        rightActionPanel = new JPanel();
        rightActionPanel.setLayout(new GridLayoutManager(2, 2, new Insets(0, 0, 0, 0), -1, -1, true, false));
        actionPanel.add(rightActionPanel, new GridConstraints(0, 4, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, null, null, null, 0, false));
        saveRemoteChanges = new JButton();
        saveRemoteChanges.setText("Save changes");
        rightActionPanel.add(saveRemoteChanges, new GridConstraints(0, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        setThumbnailButton = new JButton();
        setThumbnailButton.setText("Set Thumbnail");
        rightActionPanel.add(setThumbnailButton, new GridConstraints(0, 1, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        duplicateRemote = new JButton();
        duplicateRemote.setText("Duplicate");
        rightActionPanel.add(duplicateRemote, new GridConstraints(1, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        deleteRemote = new JButton();
        deleteRemote.setText("Delete");
        rightActionPanel.add(deleteRemote, new GridConstraints(1, 1, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
    }

    /**
     * @noinspection ALL
     */
    public JComponent $$$getRootComponent$$$() {
        return mainPanel;
    }

    private void createUIComponents() {
        credentialPanel = new CollapsiblePanel("Repository", repositoryCredentialPanel.getPanel());
        credentialPanelA = new CollapsiblePanel("Repository A", repositoryCredentialPanelA.getPanel());
    }

    private class Dial extends JDialog {
        Dial(JFrame parent, String title) {
            super(parent, title, false);
            getContentPane().add(mainPanel);
            getContentPane().setFocusTraversalPolicy(new LayoutFocusTraversalPolicy());
            setDefaultCloseOperation(DO_NOTHING_ON_CLOSE); // closing can be canceled if there are unsaved modifications
            pack();
            addWindowListener(new WindowAdapter() {
                @Override
                public void windowClosing(WindowEvent evt) {
                    if (close()) logger.debug("Configuration Library closed successfully");
                }
            });
        }

    }

    /**
     * Sets the divider at a proportion of the split pane size once the split pane is displayed (proportional locations cannot be set before), and keeps that proportion when the split pane is resized
     */
    static void setInitialDivider(JSplitPane sp, double proportion) {
        sp.setResizeWeight(proportion);
        sp.addComponentListener(new ComponentAdapter() {
            @Override
            public void componentResized(ComponentEvent e) {
                int size = sp.getOrientation() == JSplitPane.HORIZONTAL_SPLIT ? sp.getWidth() : sp.getHeight();
                if (size <= 0) return;
                sp.removeComponentListener(this);
                SwingUtilities.invokeLater(() -> sp.setDividerLocation(proportion));
            }
        });
    }

    public JPanel getMainPanel() {
        return mainPanel;
    }

    /**
     * Closes the library. If configurations have unsaved modifications, the user is asked to confirm
     *
     * @return false if the user canceled
     */
    public boolean close() {
        return close(true);
    }

    /**
     * @return true if there are no unsaved modifications, or if the user accepts to lose them
     */
    public boolean confirmClose(String action) {
        return confirmDiscardChanges(null, action);
    }

    /**
     * @param confirm whether the user is asked to confirm if configurations have unsaved modifications
     * @return false if the user canceled
     */
    public boolean close(boolean confirm) {
        if (confirm && !confirmDiscardChanges(null, "Close the configuration library")) return false;
        if (localSelector != null) localSelector.flush();
        if (remoteConfig != null) remoteConfig.unRegister();
        if (localConfig != null) localConfig.unRegister();
        if (onClose != null) onClose.run();
        if (dia != null) dia.dispose();
        dia = null;
        return true;
    }

    private void setWholeConfig() {
        if (GistConfiguration.TYPE.WHOLE.equals(currentMode)) return;
        currentMode = null;
        localSelectorJCB.removeAllItems();
        if (xp != null && !repoMode) {
            localSelectorJCB.addItem("Current Dataset");
            currentMode = GistConfiguration.TYPE.WHOLE;
            localSelectorJCB.setSelectedIndex(-1);
            localSelectorJCB.setSelectedIndex(0); //trigger item listener to update the tree
            updateRemoteSelector();
            updateEnableButtons();
            ((TitledBorder) this.localSelectorPanel.getBorder()).setTitle("Local Dataset");
        } else {
            currentMode = GistConfiguration.TYPE.WHOLE;
            updateRemoteSelector();
            updateEnableButtons();
        }
        updateLocalGistSelector();
        if (stepJCB.getSelectedIndex() != 0) stepJCB.setSelectedIndex(0);
    }

    private void setMeasurements() {
        if (GistConfiguration.TYPE.MEASUREMENTS.equals(currentMode)) return;
        currentMode = null;
        localSelectorJCB.removeAllItems();
        if (xp != null && !repoMode) {
            localSelectorJCB.addItem("Current Dataset");
            currentMode = GistConfiguration.TYPE.MEASUREMENTS;
            localSelectorJCB.setSelectedIndex(-1);
            localSelectorJCB.setSelectedIndex(0); //trigger item listener to update the tree
            updateRemoteSelector();
            updateEnableButtons();
            ((TitledBorder) this.localSelectorPanel.getBorder()).setTitle("Local Dataset");
        } else {
            currentMode = GistConfiguration.TYPE.MEASUREMENTS;
            updateRemoteSelector();
            updateEnableButtons();
        }
        updateLocalGistSelector();
        if (stepJCB.getSelectedIndex() != 3) stepJCB.setSelectedIndex(3);
    }

    private void setPreProcessing() {
        if (GistConfiguration.TYPE.PRE_PROCESSING.equals(currentMode)) return;
        currentMode = null;
        localSelectorJCB.removeAllItems();
        if (xp != null && !repoMode) {
            localSelectorJCB.addItem("Template");
            for (Position p : xp.getPositionParameter().getChildren()) localSelectorJCB.addItem(p.toString());
            currentMode = GistConfiguration.TYPE.PRE_PROCESSING;
            localSelectorJCB.setSelectedIndex(-1);
            localSelectorJCB.setSelectedIndex(0); // select template by default
            updateRemoteSelector();
            updateEnableButtons();
            ((TitledBorder) this.localSelectorPanel.getBorder()).setTitle("Local Template / Position");
        } else {
            currentMode = GistConfiguration.TYPE.PRE_PROCESSING;
            updateRemoteSelector();
            updateEnableButtons();
        }
        updateLocalGistSelector();
        if (stepJCB.getSelectedIndex() != 1) stepJCB.setSelectedIndex(1);
    }

    private void setProcessing(String selectedItem) {
        if (PROCESSING.equals(currentMode) && selectedItem == null) return;
        currentMode = null;
        localSelectorJCB.removeAllItems();
        if (xp != null && !repoMode) {
            List<String> ocNames = xp.getStructures().getChildren().stream().map(Structure::getName).collect(Collectors.toList());
            ;
            for (String s : ocNames) localSelectorJCB.addItem(s);
            currentMode = PROCESSING;
            localSelectorJCB.setSelectedIndex(-1);
            if (localSelectorJCB.getItemCount() > 0) {
                if (selectedItem != null && ocNames.contains(selectedItem))
                    localSelectorJCB.setSelectedIndex(ocNames.indexOf(selectedItem));
                else localSelectorJCB.setSelectedIndex(0);
            }
            updateRemoteSelector();
            updateEnableButtons();
            ((TitledBorder) this.localSelectorPanel.getBorder()).setTitle("Local Object Class");
        } else {
            currentMode = PROCESSING;
            updateRemoteSelector();
            updateEnableButtons();
        }
        updateLocalGistSelector();
        if (stepJCB.getSelectedIndex() != 2) stepJCB.setSelectedIndex(2);
    }

    private void updateRemoteSelector() {
        if (originalMode) {
            updateOriginalSelector();
            return;
        }
        if (currentMode == null) {
            if (remoteSelectorJSP != null) remoteSelectorJSP.setViewportView(null);
            if (remoteSelector != null) remoteSelector.flush();
            remoteSelector = null;
            updateRemoteConfigTree(null, -1);
            return;
        }
        if (gists == null) fetchGists();
        //if (remoteSelector != null) remoteSelector.flush();
        if (remoteSelector == null) {
            remoteSelector = new ConfigurationGistTreeGenerator(gists, currentMode, (g, oc) -> onSelect(sideB, g, oc)).setContextMenu((n, menu) -> addLibraryItemMenu(sideB, menu));
            if (remoteSelectorJSP != null) remoteSelectorJSP.setViewportView(remoteSelector.getTree());
            updateRemoteConfigTree(null, -1);
        } else {
            silently(() -> remoteSelector.updateTree(gists, currentMode, false));
        }
    }

    public boolean selectGist(GistConfiguration gist, GistConfiguration.TYPE configType, int remoteObjectClass) {
        if (originalMode) return false; // the right side displays the original
        if (!configType.equals(currentMode)) setMode(configType);
        return remoteSelector.setSelectedGist(gist, remoteObjectClass);
    }

    /**
     * @param idOrURL link to a configuration: url of a configuration of any repository (GitHub, GitLab, local) or GitHub gist id (legacy)
     * @return the configuration among the configurations displayed by the library (remote side), with the repository and credentials of the library. null if the library does not display the repository that contains it
     */
    public GistConfiguration getDisplayedConfiguration(String idOrURL) {
        GistRepository repo = getRepository();
        if (repo == null || gists == null || idOrURL == null) return null;
        GistRepository linkRepo = gateway.getRepository(idOrURL);
        if (linkRepo == null || !linkRepo.getType().equals(repo.getType())) return null;
        String id = repo.idFromURL(idOrURL); // null if the url is not an url of this repository (other server or folder)
        if (id == null) {
            if (!GistRepository.TYPE.GITHUB.equals(repo.getType()) || idOrURL.contains("/")) return null;
            id = idOrURL; // bare GitHub gist id (legacy)
        }
        String fid = id;
        return gists.stream().filter(g -> fid.equals(g.getID())).findAny().orElse(null);
    }

    public void setLocalItemIdx(int idx) {
        if (currentMode.equals(GistConfiguration.TYPE.PRE_PROCESSING))
            localSelectorJCB.setSelectedIndex(idx + 1); // zero is template
        else if (currentMode.equals(PROCESSING)) localSelectorJCB.setSelectedIndex(idx);
    }

    public void updateRemoteConfigTree(GistConfiguration gist, int objectClass) {
        if (gist != null) {
            UserAuth auth = getAuth();
            Experiment xp = gist.getExperiment(auth, false);
            if (xp != null) {
                ContainerParameter root = GistConfiguration.getParameter(gist, objectClass, currentMode, auth);
                //ConfigurationTreeModel.SaveExpandState expState = remoteConfig == null || !remoteConfig.getRoot().equals(root) ? null : new ConfigurationTreeModel.SaveExpandState(remoteConfig.getTree());
                if (remoteConfig != null) remoteConfig.unRegister();
                remoteConfig = new ConfigurationTreeGenerator(xp, root, v -> checkModified(), (s, l) -> {
                }, s -> {
                }, null, null).rootVisible(false).setRepository(gist.getRepository());
                //if (expState != null) expState.setTree(remoteConfig.getTree()).restoreExpandedPaths(); // TODO make it work
                updateCompareParameters();
                remoteConfigJSP.setViewportView(remoteConfig.getTree());
            } else {
                remoteConfig = null;
                remoteConfigJSP.setViewportView(null);
                updateCompareParameters();
            }
        } else {
            remoteConfig = null;
            if (remoteConfigJSP != null) remoteConfigJSP.setViewportView(null);
            updateCompareParameters();
        }
        startTracking(sideB, remoteConfig == null ? null : gist, objectClass);
        updateEnableButtons();
    }

    private void fetchGists() {
        String account = repositoryCredentialPanel.getUsername();
        if (account.isEmpty() || !repositoryCredentialPanel.loadAllowed(getAuth())) { // public items of remote repositories are loaded only on user request
            gists = Collections.emptyList();
            loggedIn = false;
        } else if (!GistRepository.TYPE.GITHUB.equals(repositoryCredentialPanel.getRepositoryType())) { // GitLab or local
            GistRepository repo = repositoryCredentialPanel.getRepository();
            gists = repo == null ? Collections.emptyList() : GistConfiguration.getConfigurations(repo, bacmmanLogger);
            loggedIn = repo != null && repo.isWritable();
            repositoryCredentialPanel.persistUsername();
        } else {
            UserAuth auth = getAuth();
            if (auth instanceof NoAuth) {
                gists = GistConfiguration.getPublicConfigurations(account, bacmmanLogger);
                loggedIn = false;
            } else {
                gists = GistConfiguration.getConfigurations(auth, bacmmanLogger);
                if (gists == null) {
                    gists = GistConfiguration.getPublicConfigurations(account, bacmmanLogger);
                    loggedIn = false;
                    GUI.log("Could authenticate. Wrong username / password / token ?");
                } else loggedIn = true;
            }
            if (loggedIn) repositoryCredentialPanel.persistUsername();
        }
        if (gists == null) gists = new ArrayList<>();
        else gists = new ArrayList<>(gists);
        logger.debug("fetched gists: {} -> {}", gists.size(), Utils.toStringList(gists, g -> g.folder() + "/" + g.name() + " [" + g.getType() + "]"));
        updateEnableButtons();
    }

    private void updateEnableButtons() {
        if (copyToLocal == null) return; // before ui setup
        boolean local = currentMode != null && localConfig != null;
        boolean remote = remoteConfig != null;
        boolean oneSelected = remoteSelector != null && remoteSelector.getTree().getSelectionCount() == 1;
        boolean gistSelected = remote && remoteSelector != null && remoteSelector.getSelectedGist() != null;
        boolean oneSelectedA = repoMode && localSelector != null && localSelector.getTree().getSelectionCount() == 1;
        boolean gistSelectedA = repoMode && local && localSelector != null && localSelector.getSelectedGist() != null;
        boolean readOnly = !repoMode && db != null && db.isConfigurationReadOnly(); // dataset open in read-only mode: its configuration (and in local copy vs original mode, the original) cannot be modified
        copyToLocal.setEnabled(local && remote && !readOnly);
        copyToRemote.setEnabled(local && remote && !(readOnly && originalMode));
        copyNewToA.setEnabled(repoMode && gistSelected && loggedInA);
        copyNewToB.setEnabled(gistSelectedA && loggedIn);
        saveToRemote.setEnabled(!repoMode && local && loggedIn);
        saveRemoteChanges.setEnabled(gistSelected && loggedIn);
        duplicateRemote.setEnabled(gistSelected && loggedIn);
        deleteRemote.setEnabled(oneSelected && loggedIn);
        setThumbnailButton.setEnabled(gistSelected && loggedIn);
        saveLocalChanges.setEnabled(gistSelectedA && loggedInA);
        duplicateA.setEnabled(gistSelectedA && loggedInA);
        deleteA.setEnabled(oneSelectedA && loggedInA);
        setThumbnailA.setEnabled(gistSelectedA && loggedInA);
        if (originalMode) {
            saveRemoteChanges.setEnabled(originalXP != null && sideB.modified && !readOnly);
            reloadOriginal.setEnabled(localCopy != null);
        }
    }

    // last choices of the user for the mapping of object classes / channels of copies between two configurations (index 0: copies to the left, 1: to the right), for each pair of displayed configurations (kept while the library is open)
    final java.util.Map<List<Object>, ConfigurationMapping.MappingMemory[]> mappingMemories = new java.util.HashMap<>();

    /**
     * @return identifies the configuration displayed on {@param side}: library item, or dataset / original configuration
     */
    Object displayedKey(Side side) {
        ConfigurationTreeGenerator g = side.a ? localConfig : remoteConfig;
        if (g == null) return null;
        if (side.displayed != null) return "item:" + side.displayed.getID();
        return g.getExperiment() != null ? new IdentityKey(g.getExperiment()) : new IdentityKey(g.getRoot());
    }
    static class IdentityKey {
        final Object o;
        IdentityKey(Object o) {this.o = o;}
        @Override public boolean equals(Object other) {return other instanceof IdentityKey && ((IdentityKey) other).o == o;}
        @Override public int hashCode() {return System.identityHashCode(o);}
    }

    /**
     * @param toLeft direction of the copy
     * @return last choices of the user for copies between the displayed configurations in this direction, null if no configuration is displayed on one side
     */
    ConfigurationMapping.MappingMemory mappingMemory(boolean toLeft) {
        if (localConfig == null || remoteConfig == null) return null;
        Object a = displayedKey(sideA), b = displayedKey(sideB);
        if (a == null || b == null) return null;
        ConfigurationMapping.MappingMemory[] m = mappingMemories.computeIfAbsent(Arrays.asList(a, b), k -> new ConfigurationMapping.MappingMemory[]{new ConfigurationMapping.MappingMemory(), new ConfigurationMapping.MappingMemory()});
        return m[toLeft ? 0 : 1];
    }

    /**
     * Matches of object classes / channels between the two displayed configurations, given by the user in the last copies (see {@link #mappingMemory(boolean)}): used to compare the lists of object classes and channels
     * @return index in {@param x} → index in {@param y} (-1: no equivalent), null if {@param x} and {@param y} are not corresponding lists of object classes or channels of the displayed configurations
     */
    java.util.Map<Integer, Integer> forcedMatches(ListParameter<?, ?> x, ListParameter<?, ?> y) {
        if (localConfig == null || remoteConfig == null) return null;
        Experiment lx = localConfig.getExperiment(), rx = remoteConfig.getExperiment(); // whole configurations, or configurations of the displayed blocks
        if (lx == null || rx == null || lx == rx) return null;
        boolean xLeft;
        if (ParameterUtils.getExperiment(x) == lx && ParameterUtils.getExperiment(y) == rx) xLeft = true;
        else if (ParameterUtils.getExperiment(x) == rx && ParameterUtils.getExperiment(y) == lx) xLeft = false;
        else return null;
        ListParameter<?, ?> left = xLeft ? x : y, right = xLeft ? y : x;
        String title;
        int offL = 0, offR = 0; // channel indices: channels then duplicated channels
        if (left == lx.getStructures() && right == rx.getStructures()) title = ConfigurationMapping.OBJECT_CLASSES;
        else if (left == lx.getChannelImages() && right == rx.getChannelImages()) title = ConfigurationMapping.CHANNELS;
        else if (left == lx.getChannelImagesDuplicated() && right == rx.getChannelImagesDuplicated()) {
            title = ConfigurationMapping.CHANNELS;
            offL = lx.getChannelImages().getChildCount();
            offR = rx.getChannelImages().getChildCount();
        } else return null;
        int nL = left.getChildCount(), nR = right.getChildCount();
        java.util.Map<Integer, Integer> lr = new java.util.HashMap<>();
        java.util.Set<Integer> takenR = new java.util.HashSet<>();
        ConfigurationMapping.MappingMemory toRight = mappingMemory(false), toLeft = mappingMemory(true);
        if (toRight != null) { // copies from left to right: left index → right index
            for (java.util.Map.Entry<Integer, Integer> e : toRight.getChoices(title).entrySet()) {
                int l = e.getKey() - offL;
                if (l < 0 || l >= nL || lr.containsKey(l)) continue;
                if (e.getValue() == null) {
                    lr.put(l, -1);
                    continue;
                }
                int r = e.getValue() - offR;
                if (r < 0 || r >= nR || takenR.contains(r)) continue;
                lr.put(l, r);
                takenR.add(r);
            }
        }
        if (toLeft != null) { // copies from right to left: right index → left index
            for (java.util.Map.Entry<Integer, Integer> e : toLeft.getChoices(title).entrySet()) {
                int r = e.getKey() - offR;
                if (r < 0 || r >= nR || takenR.contains(r) || e.getValue() == null) continue;
                int l = e.getValue() - offL;
                if (l < 0 || l >= nL || lr.containsKey(l)) continue;
                lr.put(l, r);
                takenR.add(r);
            }
        }
        if (xLeft) return lr;
        java.util.Map<Integer, Integer> rl = new java.util.HashMap<>();
        lr.forEach((l, r) -> { if (r >= 0) rl.put(r, l); });
        return rl;
    }

    /**
     * Right-click menu of an item of the library (displayed on {@param side})
     */
    void addLibraryItemMenu(Side side, javax.swing.JPopupMenu menu) {
        javax.swing.JMenuItem matching = new javax.swing.JMenuItem("Object Class / Channel Matching...");
        matching.setToolTipText(bacmman.plugins.Hint.formatHint("Choose which object class / channel of the other configuration corresponds to each object class / channel of this item. The choices are used to compare the two configurations (corresponding items are compared with each other, instead of items at the same position) and are proposed when copying from one configuration to the other.<br />By default: same name, or same index without names", true));
        ConfigurationTreeGenerator self = side.a ? localConfig : remoteConfig, other = side.a ? remoteConfig : localConfig;
        matching.setEnabled(self != null && other != null && self.getExperiment() != null && other.getExperiment() != null && self.getExperiment() != other.getExperiment());
        matching.addActionListener(ae -> editMatching(side));
        menu.add(matching);
    }

    /**
     * Dialog to choose the object classes / channels of the configuration displayed on the other side that correspond to those of the configuration displayed on {@param side}. Choices are stored in the mapping memories of copies (both directions)
     */
    void editMatching(Side side) {
        ConfigurationTreeGenerator self = side.a ? localConfig : remoteConfig, other = side.a ? remoteConfig : localConfig;
        if (self == null || other == null) return;
        Experiment source = self.getExperiment(), target = other.getExperiment();
        if (source == null || target == null) return;
        ConfigurationMapping.MappingMemory out = mappingMemory(!side.a), in = mappingMemory(side.a); // copies from this side / to this side
        if (out == null || in == null) return;
        List<bacmman.utils.IndexMapping> mappings = new ArrayList<>(2);
        int nOC = source.getStructureCount(), nC = source.getChannelImageCount(true);
        if (nOC > 0) mappings.add(ConfigurationMapping.objectClasses(source, target, java.util.stream.IntStream.range(0, nOC).boxed().collect(Collectors.toList())));
        if (nC > 0) mappings.add(ConfigurationMapping.channels(source, target, java.util.stream.IntStream.range(0, nC).boxed().collect(Collectors.toList())));
        if (mappings.isEmpty()) return;
        // current choices: those of copies from this side, then the inverse of those of copies to this side
        for (bacmman.utils.IndexMapping m : mappings) {
            for (java.util.Map.Entry<Integer, Integer> e : in.getChoices(m.title).entrySet()) {
                Integer s = e.getValue();
                if (s != null && m.getRows().contains(s) && e.getKey() < m.getCandidates().size()) m.set(s, e.getKey());
            }
        }
        out.restore(new ConfigurationMapping.CopyMapping(mappings));
        String thisName = side.displayed != null ? side.displayed.name() : "the dataset";
        String message = "Choose the object class / channel of the other configuration that corresponds to each object class / channel of " + thisName + " (by default: same name).<br>"
                + "Corresponding items are compared with each other in the library, and the choices are proposed when copying from one configuration to the other.";
        if (!MappingPanel.showDialog(mainPanel, "Matching of object classes and channels", message, mappings, "OK")) return;
        for (bacmman.utils.IndexMapping m : mappings) {
            for (java.util.Map.Entry<Integer, Integer> e : m.getMapping().entrySet()) {
                int s = e.getKey();
                Integer t = e.getValue();
                out.setChoice(m.title, s, t);
                in.removeTarget(m.title, s);
                if (t != null) in.setChoice(m.title, t, s);
            }
        }
        updateCompareParameters();
        if (localConfig != null) localConfig.getTree().repaint();
        if (remoteConfig != null) remoteConfig.getTree().repaint();
        if (bacmmanLogger != null) bacmmanLogger.setMessage("Matching of object classes / channels set");
    }

    private void updateCompareParameters() {
        if (localConfig != null) localConfig.setForcedMatches(this::forcedMatches);
        if (remoteConfig != null) remoteConfig.setForcedMatches(this::forcedMatches);
        if (localConfig != null) localConfig.setMappingMemory(source -> remoteConfig != null && source == remoteConfig ? mappingMemory(true) : null);
        if (remoteConfig != null) remoteConfig.setMappingMemory(source -> localConfig != null && source == localConfig ? mappingMemory(false) : null);
        if (localConfig == null || remoteConfig == null || !localConfig.getRoot().getClass().equals(remoteConfig.getRoot().getClass())) {
            if (localConfig != null) localConfig.setCompareTree(null, false);
            if (remoteConfig != null) remoteConfig.setCompareTree(null, false);
        } else {
            localConfig.setCompareTree(remoteConfig.getTree(), true);
            remoteConfig.setCompareTree(localConfig.getTree(), false);
        }
    }

    public UserAuth getAuth() {
        return repositoryCredentialPanel.getAuth();
    }

    /**
     * @return repository selected in the credential panel
     */
    public GistRepository getRepository() {
        return repositoryCredentialPanel.getRepository();
    }

    /**
     * Creates the configuration in the selected repository
     *
     * @return true if successful
     */
    protected boolean createNewGist(GistConfiguration toSave, GistRepository repo) {
        if (repo == null) return false;
        if (!checkLinks(toSave.getContent(), toSave.getType(), repo)) return false;
        try {
            toSave.createNewGist(repo);
            checkPrivateLinks(toSave);
            return true;
        } catch (IOException e) {
            if (bacmmanLogger != null) bacmmanLogger.setMessage("Error saving configuration: " + e.getMessage());
            logger.error("Error saving configuration", e);
            return false;
        }
    }
}
