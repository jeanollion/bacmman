package bacmman.ui.gui;

import bacmman.data_structure.DiskBackedImageManagerProvider;
import bacmman.core.AbstractDatasetExportTask;
import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.Structure;
import bacmman.configuration.parameters.*;
import bacmman.core.*;
import bacmman.data_structure.*;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.data_structure.dao.SelectionDAO;
import bacmman.github.gist.DLModelMetadata;
import bacmman.github.gist.GistRepository;
import bacmman.image.BlankMask;
import bacmman.image.BoundingBox;
import bacmman.plugins.DLEngine;
import bacmman.plugins.DLTrainer;
import bacmman.core.training.TrainingContainer;
import bacmman.core.training.Run;
import bacmman.core.training.RunFile;
import bacmman.core.training.RunFollower;
import bacmman.core.training.AbstractRun;
import bacmman.core.training.DockerTrainingContainer;
import bacmman.dl.training.TrainingContainerParameter;
import bacmman.plugins.Tracker;
import bacmman.plugins.plugins.trackers.ObjectOrderTracker;
import bacmman.py_dataset.HDF5IO;
import bacmman.ui.GUI;
import bacmman.ui.PropertyUtils;
import bacmman.ui.gui.configuration.ConfigurationTreeGenerator;
import bacmman.ui.gui.configurationIO.DLModelsLibrary;
import bacmman.ui.gui.objects.CollapsiblePanel;
import bacmman.ui.logger.ProgressDisplay;
import bacmman.utils.*;
import bacmman.utils.Utils;
import ch.systemsx.cisd.hdf5.IHDF5Reader;
import com.intellij.uiDesigner.core.GridConstraints;
import com.intellij.uiDesigner.core.GridLayoutManager;
import ij.ImagePlus;
import org.apache.commons.io.FileUtils;
import org.json.simple.JSONAware;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.json.simple.parser.ParseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.*;
import javax.swing.border.TitledBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.awt.*;
import java.awt.event.*;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static bacmman.core.DockerGateway.formatDockerTag;
import static bacmman.core.DockerGateway.parseProgress;
import static bacmman.plugins.plugins.trackers.ObjectOrderTracker.IndexingOrder.IDX;
import static bacmman.utils.Utils.format;
import static bacmman.utils.Utils.promptBoolean;

public class TrainingWindow implements ProgressDisplay {
    private Frame parent;
    private JPanel mainPanel;
    private JPanel configurationPanel;
    private JPanel actionPanel;
    private JScrollPane configurationJSP;
    private JPanel directoryPanel;
    private JPanel datasetPanel;
    private JPanel trainingPanel;
    private JButton extractButton;
    private JPanel trainingCommandPanel;
    private JProgressBar trainingProgressBar;
    private JButton startTrainingButton;
    private JButton stopTrainingButton;
    private JButton saveModelButton;
    private JPanel extractDSNamePanel;
    private JTextField datasetNameTextField;
    private JButton uploadModelButton;
    private JScrollPane extractDatasetConfigurationJSP;
    private JProgressBar stepProgressBar;
    private JLabel epochLabel;
    private JLabel stepLabel;
    private JLabel lossJLabel;
    private JButton testAugButton;
    private JTextField modelDestinationTextField;
    private JButton moveModelButton;
    private JLabel timeLabel;
    private JLabel learningRateLabel;
    private JPanel dockerOptionPanel;
    private JScrollPane dockerOptionJSP;
    private JButton computeMetricsButton;
    private JButton plotButton;
    private Dial dia;
    protected final Color textFG;
    private WorkingDirPanel workingDirPanel;
    static String WD_ID = "docker_training_working_dir";
    static String MD_ID = "docker_training_move_dir";
    private static final Logger logger = LoggerFactory.getLogger(TrainingWindow.class);
    final protected DockerGateway dockerGateway;
    protected ConfigurationTreeGenerator config, configRef, extractConfig, dockerOptions, dockerOptionsRef;

    protected PluginParameter<DLTrainer> trainerParameter = new PluginParameter<>("Method", DLTrainer.class, false)
            .addNewInstanceConfiguration(i -> {
                if (workingDirPanel.getCurrentWorkingDirectory() != null)
                    i.getConfiguration().setReferencePathFunction(() -> Paths.get(workingDirPanel.getCurrentWorkingDirectory()));
                if (i.getConfiguration().getTrainingParameters() != null) i.getConfiguration().getTrainingParameters().setDockerGatewaySupplier(this::imageGateway); // versions listed: images of the selected host (every instance, e.g. after a configuration is loaded)
            }).addListener(tp -> {
                updateExtractDatasetConfiguration();
                updateDisplayRelatedToWorkingDir();
                if (TrainingWindow.this.hostChoice != null) refreshDockerImages(); // images of the selected host
            });
    protected final TrainingContainerParameter containerParameter = new TrainingContainerParameter(CONTAINER_PROPERTY);
    static final String CONTAINER_PROPERTY = "training_container";
    static final String HOST_PROPERTY = "docker_training_host";
    protected final JComboBox<String> hostChoice = new JComboBox<>();
    protected final JButton hostsButton = new JButton("Hosts…");
    protected volatile DockerGateway activeGateway; // gateway of the running container if not the local one (remote host)
    //protected FloatParameter dockerMemorySizeGb = new FloatParameter("Memory Limit", 0).setLowerBound(0).setHint("Memory Limit (GB). Set zero to set no limit");

    protected PluginParameter<DLTrainer> trainerParameterRef = trainerParameter.duplicate();

    protected FileIO.TextFile pythonConfig, pythonConfigTest, javaConfig, javaExtractConfig, dockerConfig;
    protected DefaultWorker runner;
    protected volatile TrainingContainer.Session currentContainer;
    protected volatile Run currentRun; // command running in the container, followed by this window
    protected volatile RunFollower currentFollower;
    protected volatile boolean detaching; // the run continues without this window (BACMMAN closed): the container is not stopped
    protected boolean needUpdate = false;
    protected bacmman.hitl.HITLSession hitlSession;
    final protected ActionListener moveDirPersistence;
    protected JProgressBar currentProgressBar = trainingProgressBar;
    protected double minLoss = Double.POSITIVE_INFINITY, maxLoss = Double.NEGATIVE_INFINITY;
    protected long lastStepTime = 0, lastEpochTime = 0, trainStartTime = 0;
    protected double stepDuration = Double.NaN, epochDuration = Double.NaN, elapsedSteps = Double.NaN;
    protected int startEpoch = 0;

    List<List<ImagePlus>> displayedImages = new ArrayList<>();
    ProgressCallback bacmmanLogger;

    public TrainingWindow(DockerGateway dockerGateway, ProgressCallback bacmmanLogger) {
        this.dockerGateway = dockerGateway;
        bacmman.hitl.HITLParameters.setExperimentSupplier(() -> GUI.getDBConnection() == null ? null : GUI.getDBConnection().getExperiment()); // selections of the human-in-the-loop parameters
        this.bacmmanLogger = bacmmanLogger;
        containerParameter.getContainer(DockerTrainingContainer.class).setGatewaySupplier(() -> dockerGateway);
        String defWD;
        if (GUI.hasInstance()) {
            if (GUI.getDBConnection() != null) defWD = GUI.getDBConnection().getDatasetDir().toString();
            else defWD = GUI.getInstance().getWorkingDirectory();
        } else defWD = "";
        Runnable setLoadButton = () -> {
            setWorkingDirectory();
            try {
                setConfigurationFile(true, true, true);
                setWorkingDirectory();
                updateDisplayRelatedToWorkingDir();
            } catch (IOException e) {
                Core.userLog("Could not set directory: " + e.getMessage());
                logger.error("Error setting directory", e);
            }
        };
        Supplier<JPopupMenu> setLoadMenu = () -> {
            List<Pair<String, Path>> modelConf = listModelTrainingConfigFile();
            if (!modelConf.isEmpty()) {
                JPopupMenu menu = new JPopupMenu();
                for (Pair<String, Path> p : modelConf) {
                    Action load = new AbstractAction("Load: " + p.key) {
                        @Override
                        public void actionPerformed(ActionEvent e) {
                            setWorkingDirectory();
                            boolean notLoaded = javaConfig == null;
                            try {
                                setConfigurationFile(true, notLoaded, notLoaded);
                                FileIO.TextFile f = new FileIO.TextFile(p.value.toString(), false, false);
                                loadConfigFile(false, true, f);
                                f.close();
                                setWorkingDirectory();
                                updateDisplayRelatedToWorkingDir();
                            } catch (IOException ex) {
                                Core.userLog("Could not load file" + p.value.toString());
                            }
                        }
                    };
                    menu.add(load);
                }
                return menu;
            } else return null;
        };
        Runnable setWriteButton = () -> {
            setWorkingDirectory();
            try {
                setConfigurationFile(false, false, false);
                setWorkingDirectory();
                writeConfigFile(true, true, true, true);
                updateDisplayRelatedToWorkingDir();
                config.getTree().updateUI();
            } catch (IOException e) {
                logger.error("Error writing configuration ", e);
                Core.userLog("Could not write configuration file " + e.getMessage());
            }
        };
        Supplier<JPopupMenu> setWriteMenu = () -> {
            JPopupMenu menu = new JPopupMenu();
            Action write = new AbstractAction("Write current model configuration") {
                @Override
                public void actionPerformed(ActionEvent e) {
                    writeModelTrainConfigFile();
                }
            };
            menu.add(write);
            return menu;
        };
        Runnable updateDisplayWD = () -> {
            updateExtractDisplay();
            updateTrainingDisplay();
        };
        workingDirPanel = new WorkingDirPanel(updateDisplayWD, defWD, WD_ID, setLoadButton, setLoadMenu, setWriteButton, setWriteMenu);

        $$$setupUI$$$();

        config = new ConfigurationTreeGenerator(null, trainerParameter, this::updateTrainingDisplay, (s, l) -> {
        }, s -> {
        }, null, null);
        configRef = new ConfigurationTreeGenerator(null, trainerParameterRef, v -> {
        }, (s, l) -> {
        }, s -> {
        }, null, null);
        config.setCompareTree(configRef.getTree(), false);
        config.expandAll(1);
        configurationJSP.setViewportView(config.getTree());
        textFG = new Color(datasetNameTextField.getForeground().getRGB());


        updateDockerOptions();
        containerParameter.addListener(c -> refreshDockerImages()); // versions listed depend on the type of container
        initHostChoice();

        datasetNameTextField.getDocument().addDocumentListener(getDocumentListener(this::updateExtractDisplay));
        modelDestinationTextField.getDocument().addDocumentListener(getDocumentListener(this::updateTrainingDisplay));

        extractButton.addActionListener(ae -> {
            updateExtractDisplay(); // in case dataset has be closed
            if (!extractButton.isEnabled()) return;
            extractCurrentDataset(Paths.get(workingDirPanel.getCurrentWorkingDirectory()), null, true, null, new boolean[1]);
        });
        extractButton.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent evt) {
                if (SwingUtilities.isRightMouseButton(evt)) {
                    JPopupMenu menu = new JPopupMenu();
                    Action appendTask = new AbstractAction("Append extraction task") {
                        @Override
                        public void actionPerformed(ActionEvent e) {
                            AbstractDatasetExportTask<?> t = getDatasetExportTask(Paths.get(workingDirPanel.getCurrentWorkingDirectory()), null, new ArrayList<>());
                            GUI.getInstance().appendTask(t);
                        }
                    };
                    menu.add(appendTask);
                    menu.show(extractButton, evt.getX(), evt.getY());
                }
            }
        });
        startTrainingButton.addActionListener(ae -> {
            bacmman.core.remote.RemoteHost host = getSelectedHost();
            if (host == null && !isLocalSelected()) {
                setMessage("Host " + hostChoice.getSelectedItem() + " is not configured any more (Hosts…)");
                return;
            }
            if (host != null && hasDataset()) {
                currentProgressBar = trainingProgressBar;
                startEpoch = 0;
                promptSaveConfig();
                writeConfigFile(false, true, false, false);
                writeModelTrainConfigFile();
                startRemoteTraining(host);
                return;
            }
            if (!hasDataset()) { // valid configuration without dataset: only human-in-the-loop training (right-click menu)
                setMessage("Training requires at least one dataset in the Dataset List. Without dataset, only human-in-the-loop training can be started (right-click on Start)");
                return;
            }
            currentProgressBar = trainingProgressBar;
            startEpoch = 0;
            promptSaveConfig();
            writeConfigFile(false, true, false, false);
            writeModelTrainConfigFile();
            if (GUI.hasInstance() && GUI.getDBConnection() != null) {
                GUI.getDBConnection().getExperiment().getDLengineProvider().closeAllEngines();
            }
            runLater(() -> {
                DLTrainer trainer = trainerParameter.instantiatePlugin();
                currentContainer = getContainer(trainer, false, null, false);
                if (currentContainer != null) {
                    try {
                        boolean exportModel = trainer.getConfiguration().exportWithTrainingVersion();
                        String[] cmds = exportModel ? new String[]{"python", "train.py", currentContainer.workDir(), "--min_script_version", trainer.minimalScriptVersion()} : new String[]{"python", "train.py", currentContainer.workDir(), "--train_only", "--min_script_version", trainer.minimalScriptVersion()};
                        if (trainer instanceof DLTrainer.MixedPrecision) {
                            if (((DLTrainer.MixedPrecision)trainer).mixedPrecision()) cmds = ArrayUtil.append(cmds, "--mixed_precision");
                            if (((DLTrainer.MixedPrecision)trainer).exportFP16()) cmds = ArrayUtil.append(cmds, "--export_fp16");
                        }
                        runJob(this::parseTrainingProgress, true, cmds);
                        if (needUpdate) {
                            if (currentContainer != null) currentContainer.stop();
                            trainer = trainerParameter.instantiatePlugin(); // re-init trainer because dir are modified by create container / fixDirectories
                            currentContainer = getContainer(trainer, false, null, false);
                            if (currentContainer != null) runJob(this::parseTrainingProgress, true, cmds);
                        }
                    } catch (InterruptedException e) {
                        //logger.debug("interrupted exception", e);
                    } finally {
                        currentContainer = null;
                    }
                }
            });
        });
        startTrainingButton.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent evt) {
                if (SwingUtilities.isRightMouseButton(evt)) {
                    JPopupMenu menu = new JPopupMenu();
                    boolean enabled = runner == null && workingDirPanel.getCurrentWorkingDirectory() != null && getHITLSection() != null && Boolean.TRUE.equals(getHITLSection().getActionValue());
                    String disabledReason = getHITLSection() != null && !Boolean.TRUE.equals(getHITLSection().getActionValue()) ? "Enable the Human-in-the-loop section of the configuration first" : null;
                    bacmman.core.remote.RemoteHost host = getSelectedHost();
                    boolean hostValid = host != null || isLocalSelected();
                    Action startHITL = new AbstractAction("Start Human-in-the-loop training" + (host != null ? " on " + host.getName() : "")) {
                        @Override
                        public void actionPerformed(ActionEvent e) {
                            startHITL(getSelectedHost());
                        }
                    };
                    startHITL.setEnabled(enabled && hostValid);
                    startHITL.putValue(Action.SHORT_DESCRIPTION, disabledReason != null ? disabledReason : (!hostValid ? "Host " + hostChoice.getSelectedItem() + " is not configured any more (Hosts…)" : (host == null ? "Training runs on this computer, in the selected container (Docker or Python Environment). To run it on a remote host (ssh), choose it in Run on" : "Training runs in a docker container of " + host + " (ssh). Change it in Run on")));
                    menu.add(startHITL);
                    Action appendTraining = new AbstractAction("Append training task" + (host != null ? " (on " + host.getName() + ")" : "")) {
                        @Override
                        public void actionPerformed(ActionEvent e) {
                            if (!hasDataset()) {
                                setMessage("Training requires at least one dataset in the Dataset List");
                                return;
                            }
                            String model = getTrainingParameter().getModelName();
                            if (model == null || model.isEmpty()) {
                                setMessage("Set the model name first");
                                return;
                            }
                            bacmman.dl.training.TrainingTask queued = getQueuedTrainingTask(model);
                            if (queued != null) { // its configuration file would be replaced
                                setMessage("The task list already contains a training of model " + model + " from this working directory: change the model name to queue another training, or remove that task from the task list");
                                return;
                            }
                            promptSaveConfig();
                            writeConfigFile(true, true, false, false);
                            writeModelTrainConfigFile(); // the task trains this configuration (<model name>.training_jconfiguration.json): it is not affected by later changes in the training tab
                            bacmman.dl.training.TrainingTask t = new bacmman.dl.training.TrainingTask().setWorkDir(workingDirPanel.getCurrentWorkingDirectory()).setModel(model).setHost(host == null ? null : host.getName()).setContainer(containerParameter);
                            GUI.getInstance().appendTask(t);
                            setMessage("Training task added to the task list: " + t);
                        }
                    };
                    appendTraining.setEnabled(hostValid && GUI.hasInstance() && workingDirPanel.getCurrentWorkingDirectory() != null && trainerParameter.isOnePluginSet() && config.getRoot().isValid());
                    appendTraining.putValue(Action.SHORT_DESCRIPTION, "Adds training of the current configuration to the task list (main tab), to run it after other tasks (e.g. dataset extraction). Several trainings can be queued from the same working directory if their model names differ: the configuration of each model is saved in its own file. It runs in the selected container" + (host != null ? ", on " + host.getName() : ", on this computer") + "; the training tab can attach to it while it runs (right-click on Start > Attach)");
                    menu.add(appendTraining);
                    RunFile attachable = getAttachableRun();
                    Action attach = new AbstractAction("Attach to the running " + (attachable == null ? "training" : attachable.kind + (attachable.host != null ? " on " + attachable.host : "") + " (" + attachable.container + ", started " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm").format(new java.util.Date(attachable.startTime)) + ")")) {
                        @Override
                        public void actionPerformed(ActionEvent e) {
                            attachRun();
                        }
                    };
                    attach.setEnabled(runner == null && attachable != null);
                    attach.putValue(Action.SHORT_DESCRIPTION, attachable == null ? "No training started from this working directory is running" : "Follows again a training that continued after BACMMAN was closed: its progress is displayed, it can be stopped, and results are copied at the end (remote host)");
                    menu.add(attach);
                    menu.show(startTrainingButton, evt.getX(), evt.getY());
                }
            }
        });
        stopTrainingButton.addActionListener(ae -> {
            if (hitlSession != null && currentContainer != null) { // graceful stop: weights are saved by the training process
                stopHITLTraining();
                return;
            }
            stopRunner();
        });
        computeMetricsButton.addActionListener(ae -> {
            updateExtractDisplay(); // in case dataset has be closed
            if (!computeMetricsButton.isEnabled()) return;
            // extract current dataset to temp file
            // set temps dataset to python config
            // compute loss
            // erase temp dataset
            String tempDatasetName = "temp_dataset.h5";
            Path datasetDir = getTempDirectory(); // Paths.get(workingDirPanel.getCurrentWorkingDirectory())
            File tempDatasetFile = datasetDir.resolve(tempDatasetName).toFile();
            DLTrainer trainer = trainerParameter.instantiatePlugin();
            SimpleListParameter<? extends TrainingConfigurationParameter.DatasetParameter> dsList = trainer.getConfiguration().getDatasetList();
            // first activated dataset -> replace dataset file by temp dataset
            if (dsList.getChildCount() > 1) {
                int idx = 0;
                for (int i = 0; i < dsList.getChildCount(); ++i) {
                    if (dsList.getChildAt(i).isActivated()) {
                        idx = i;
                        break;
                    }
                }
                for (int i = dsList.getChildCount() - 1; i > idx; --i) dsList.remove(i);
                if (idx > 0) for (int i = 0; i < idx; ++i) dsList.remove(0);
            }
            TrainingConfigurationParameter.DatasetParameter dataset = dsList.getChildAt(0);
            dataset.setActivated(true);
            dataset.setRefPathFun(() -> null); // absolute
            dataset.setFilePath(tempDatasetFile.getAbsolutePath());
            Map<String, String> mounts = fixDirectories(trainer);
            pythonConfig.write(JSONUtils.toJSONString(trainer.getConfiguration().getPythonConfiguration()), false); // dataset has been replaced so manually save configuration
            runLater(() -> {
                List<String> selections = new ArrayList<>();
                boolean[] timelapseDataset = new boolean[1];
                boolean extracted = extractCurrentDataset(datasetDir, tempDatasetName, false, selections, timelapseDataset);
                if (!extracted) return;
                if (selections.isEmpty() || !tempDatasetFile.isFile()) {
                    logger.error("no dataset could be extracted");
                    if (bacmmanLogger != null) bacmmanLogger.log("Dataset could not be extracted");
                    return;
                }
                if (selections.size() > 1) {
                    if (bacmmanLogger != null) bacmmanLogger.log("Only one selection allowed");
                    logger.debug("Only one selection allowed");
                    return;
                }

                String[] dataTemp = new String[1];
                currentContainer = getContainer(trainer, true, dataTemp, mounts, false);
                File outputFile = Paths.get(dataTemp[0], "metrics.csv").toFile();
                if (currentContainer != null) {
                    try {
                        if (outputFile.exists()) outputFile.delete();
                        String[] cmds = new String[]{"python", "train.py", currentContainer.workDir(), "--compute_metrics", "--min_script_version", trainer.minimalScriptVersion()};
                        if (trainer instanceof DLTrainer.MixedPrecision) {
                            if (((DLTrainer.MixedPrecision)trainer).mixedPrecision()) cmds = ArrayUtil.append(cmds, "--mixed_precision");
                            if (((DLTrainer.MixedPrecision)trainer).exportFP16()) cmds = ArrayUtil.append(cmds, "--export_fp16");
                        }
                        runJob(this::parseTestDataAugProgress, false, cmds);
                        if (needUpdate) {
                            if (currentContainer != null) currentContainer.stop();
                            currentContainer = getContainer(trainer, true, dataTemp, mounts, false);
                            if (currentContainer != null) runJob(this::parseTestDataAugProgress, false, cmds);
                        }
                        logger.debug("metrics file found: {}", outputFile.isFile());
                        if (outputFile.exists()) { // read metrics and set metrics as measurement
                            String[] header = new String[1];
                            List<double[]> metrics = FileIO.readFromFile(outputFile.getAbsolutePath(), s -> Arrays.stream(s.split(";"))
                                    .map(TrainingWindow::pythonToJavaDouble).mapToDouble(Double::parseDouble).toArray(), header, s -> s.startsWith("# "), null);
                            header = header[0] != null ? header[0].replace("# ", "").split(";") : (metrics.isEmpty() ? new String[0] : IntStream.range(0, metrics.get(0).length).mapToObj(i -> "metric_" + i).toArray(String[]::new));
                            int[] tileIdx = null;
                            String[] metricsNames;
                            if (header[header.length-1].equals("Tile")) {
                                tileIdx = metrics.stream().mapToInt(m -> (int)m[m.length-1]).toArray();
                                metricsNames = Arrays.copyOf(header, header.length-1);
                                logger.debug("tile idx: {}", tileIdx);
                            } else metricsNames = header;

                            logger.debug("found metrics: {} for : {} samples", metricsNames, metrics.size());
                            if (bacmmanLogger != null) bacmmanLogger.log("found metrics: "+Utils.toStringArray(metricsNames) + " for "+metrics.size() + " samples");
                            SelectionDAO selDAO = GUI.getDBConnection().getSelectionDAO();
                            Selection sel = selDAO.getOrCreate(selections.get(0), false);
                            int tileOC;
                            logger.debug("selection has: {} samples", sel.count());
                            if (tileIdx != null) { // HSM was performed on tiles: create tile objects and assign metrics to them
                                int[] tileDimensions = ArrayUtil.reverse(trainer.getConfiguration().getGlobalDatasetParameters().getInputShape(), true);
                                tileOC = createTiles(GUI.getDBConnection(), sel, timelapseDataset[0], tileIdx, tileDimensions);
                                if (tileOC < 0) {
                                    if (bacmmanLogger != null) bacmmanLogger.log("Invalid tile indices");
                                    return;
                                }
                            } else tileOC = -2;
                            int objectCount = tileOC>=0 ? sel.getAllElements().stream().mapToInt(o -> (int)o.getChildren(tileOC).count()).sum() : sel.count();
                            if (objectCount == metrics.size()) { // assign metrics values to samples
                                int[] counter = new int[1];
                                Consumer<SegmentedObject> assignMetric = o -> {
                                    double[] values = metrics.get(counter[0]++);
                                    for (int i = 0; i < metricsNames.length; ++i) {
                                        o.getMeasurements().setValue(metricsNames[i], values[i]);
                                    }
                                };
                                List<String> positions = sel.getAllPositions().stream().sorted().collect(Collectors.toList());
                                //if (bacmmanLogger != null) bacmmanLogger.log("all positions: "+Utils.toStringList(positions));
                                for (String p : positions) {
                                    List<List<SegmentedObject>> sortedElems = sel.getSortedElements(p, timelapseDataset[0]);
                                    for (List<SegmentedObject> track : sortedElems) {
                                        //if (bacmmanLogger != null) bacmmanLogger.log("assigning values for track: "+track.get(0) + " (size "+track.size()+")");
                                        track.stream().sorted().forEach(o -> {
                                            if (tileOC >= 0) o.getChildren(tileOC).sorted().forEach(assignMetric); // assign to tiles
                                            else assignMetric.accept(o);
                                        });
                                    }
                                    //logger.debug("storing: {} measurements at position: {}", metrics.size(), p);
                                    if (bacmmanLogger != null) bacmmanLogger.log("storing: "+metrics.size() + " measurements at position: " + p + "....");
                                    Collection<SegmentedObject> toStore = tileOC >= 0 ? sel.getElements(p).stream().flatMap(o -> o.getChildren(tileOC)).collect(Collectors.toList()) : sel.getElements(p);
                                    GUI.getDBConnection().getDao(p).store(toStore);
                                }
                                HardSampleMiningParameter p = trainer.getConfiguration().getTrainingParameters().getParameter(HardSampleMiningParameter.class, null);
                                if (p != null) {
                                    double minQuantile = p.getMinQuantile();
                                    if (objectCount * minQuantile < 1 ) minQuantile = 1. / objectCount;
                                    // create selections of hard samples
                                    Set<SegmentedObject> allHS = new HashSet<>();
                                    for (int i = 0; i < metricsNames.length; ++i) {
                                        int ii = i;
                                        Selection selHS = selDAO.getOrCreate(selections.get(0) + "_HSM_" + metricsNames[i], true);
                                        selHS.setObjectClassIdx(tileOC >= 0 ? tileOC : sel.getObjectClassIdx()); // in case sel was previously existing and filled with another object class.
                                        double[] values = metrics.stream().mapToDouble(v -> v[ii]).toArray();
                                        double[] quantiles = ArrayUtil.quantiles(values, minQuantile, 0, 1);
                                        double threshold = quantiles[0];
                                        if (bacmmanLogger != null) bacmmanLogger.log("Metric: "+metricsNames[i]+ " threshold: "+threshold+ " quantile: "+minQuantile+ " range:["+quantiles[1]+"; "+quantiles[2]+"]");
                                        if (!Double.isNaN(threshold)) {
                                            Stream<SegmentedObject> objStream = tileOC >= 0 ? sel.getAllElementsAsStream().flatMap(o -> o.getChildren(tileOC)) : sel.getAllElementsAsStream();
                                            List<SegmentedObject> objects = objStream.filter(o -> o.getMeasurements().getValueAsDouble(metricsNames[ii]) <= threshold).collect(Collectors.toList());
                                            logger.debug("metric: #{}={} threshold: {} quantile: {} range: [{}; {}] nobjects: {}", i, metricsNames[i], threshold, minQuantile, quantiles[1], quantiles[2], objects.size());
                                            selHS.addElements(objects);

                                            //if (bacmmanLogger != null) bacmmanLogger.log("Metric: "+metricsNames[i]+ " #objects: "+objects.size());
                                            selDAO.store(selHS);
                                            allHS.addAll(objects);
                                        }
                                    }
                                    Selection selHS = selDAO.getOrCreate(selections.get(0) + "_HSM", true);
                                    selHS.setObjectClassIdx(tileOC >= 0 ? tileOC : sel.getObjectClassIdx());
                                    selHS.addElements(allHS);
                                    selDAO.store(selHS);
                                    GUI.getInstance().populateSelections();
                                    GUI.getInstance().updateConfigurationTree();
                                    GUI.getInstance().loadObjectTrees();
                                } else {
                                    logger.debug("No Hard sample mining parameter found");
                                    if (bacmmanLogger != null) bacmmanLogger.log("No Hard sample mining parameter found");
                                }
                            } else {
                                if (bacmmanLogger != null) bacmmanLogger.log("Selection "+ selections.get(0) + " has "+objectCount+ " entries whereas "+metrics.size()+ " where computed");
                            }
                        } else {
                            if (bacmmanLogger!=null) bacmmanLogger.log("Metric File not found at "+outputFile.getAbsolutePath());
                        }
                    } catch (InterruptedException ignored) { //InterruptedException

                    } catch (Exception e) {
                        logger.debug("error computing hard samples", e);
                    } finally {
                        tempDatasetFile.delete();
                        outputFile.delete();
                        if (currentContainer != null) currentContainer.stop();
                        currentContainer = null;
                    }
                }
            });
        });
        testAugButton.addActionListener(ae -> {
            currentProgressBar = trainingProgressBar;
            writeConfigFile(false, false, true, false); // save only python config in case
            runLater(() -> {
                DLTrainer trainer = trainerParameter.instantiatePlugin();
                String[] dataTemp = new String[1];
                currentContainer = getContainer(trainer, true, dataTemp, false);
                File outputFile = Paths.get(dataTemp[0], "test_data_augmentation.h5").toFile();
                if (currentContainer != null) {
                    try {
                        if (outputFile.exists()) outputFile.delete();
                        String[] cmds = new String[]{"python", "train.py", currentContainer.workDir(), "--test_data_augmentation", "--min_script_version", trainer.minimalScriptVersion()};
                        if (trainer instanceof DLTrainer.MixedPrecision) {
                            if (((DLTrainer.MixedPrecision)trainer).mixedPrecision()) cmds = ArrayUtil.append(cmds, "--mixed_precision");
                            if (((DLTrainer.MixedPrecision)trainer).exportFP16()) cmds = ArrayUtil.append(cmds, "--export_fp16");
                        }
                        runJob(this::parseTestDataAugProgress, false, cmds);
                        if (needUpdate) {
                            logger.debug("stopping container: {}", currentContainer);
                            if (currentContainer != null) currentContainer.stop();
                            trainer = trainerParameter.instantiatePlugin(); // re-init trainer because dir are modified by create container / fixDirectories
                            currentContainer = getContainer(trainer, true, dataTemp, false);
                            logger.debug("new container: {}",  currentContainer);
                            if (currentContainer == null) return;
                            runJob(this::parseTestDataAugProgress, false, cmds);
                        }
                        logger.debug("data aug file found: {}", outputFile.isFile());
                        if (outputFile.exists()) {
                            List<ImagePlus> images = new ArrayList<>();
                            IHDF5Reader reader = HDF5IO.getReader(outputFile);
                            for (String s : HDF5IO.getAllDatasets(reader, "/data_aug")) {
                                ImagePlus ip = HDF5IO.readDataset(reader, s);
                                String[] split = s.split("/");
                                ip.setTitle(split[split.length - 1]);
                                ip.show();
                                images.add(ip);
                            }
                            displayedImages.add(images);
                        }
                    } catch (InterruptedException ignored) { //InterruptedException

                    } catch (Exception e) {
                        logger.debug("error reading augmented data", e);
                    } finally {

                        if (!outputFile.delete()) {
                            /*if (Utils.isUnix()) { // file may be in /dev/shm -> ask container to remove it
                                try {
                                    logger.debug("ask docker to remove {} -> {}", outputFile.toString(), "/dataTemp/" + outputFile.getName());
                                    currentContainer.exec(this::parseTestDataAugProgress, this::printError, false, "rm", "/dataTemp/" + outputFile.getName());
                                } catch (InterruptedException e) {

                                }
                            }*/
                        }
                        if (currentContainer != null) currentContainer.stop();
                        currentContainer = null;
                    }
                }
            });
        });
        testAugButton.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent evt) {
                if (SwingUtilities.isRightMouseButton(evt) && testAugButton.isEnabled()) { // disabled e.g. without dataset
                    JPopupMenu menu = new JPopupMenu();
                    Action testPredict = new AbstractAction("Test Predict") {
                        @Override
                        public void actionPerformed(ActionEvent ae) {
                            currentProgressBar = trainingProgressBar;
                            writeConfigFile(false, false, true, false); // save only python config in case
                            runLater(() -> {
                                                DLTrainer trainer = trainerParameter.instantiatePlugin();
                                String[] dataTemp = new String[1];
                                currentContainer = getContainer(trainer, true, dataTemp, false);
                                File outputFile = Paths.get(dataTemp[0], "test_data_augmentation.h5").toFile();
                                if (currentContainer != null) {
                                    try {
                                        if (outputFile.exists()) outputFile.delete();
                                        String[] cmds = new String[]{"python", "train.py", currentContainer.workDir(), "--test_predict", "--min_script_version", trainer.minimalScriptVersion()};
                                        if (trainer instanceof DLTrainer.MixedPrecision) {
                                            if (((DLTrainer.MixedPrecision)trainer).mixedPrecision()) cmds = ArrayUtil.append(cmds, "--mixed_precision");
                                            if (((DLTrainer.MixedPrecision)trainer).exportFP16()) cmds = ArrayUtil.append(cmds, "--export_fp16");
                                        }
                                        runJob(TrainingWindow.this::parseTestDataAugProgress, false, cmds);
                                        if (needUpdate) {
                                            if (currentContainer != null) currentContainer.stop();
                                            trainer = trainerParameter.instantiatePlugin(); // re-init trainer because dir are modified by create container / fixDirectories
                                            currentContainer = getContainer(trainer, true, dataTemp, false);
                                            if (currentContainer != null) runJob(TrainingWindow.this::parseTestDataAugProgress, false, cmds);
                                        }
                                        logger.debug("data aug file found: {}", outputFile.isFile());
                                        if (outputFile.exists()) {
                                            List<ImagePlus> images = new ArrayList<>();
                                            IHDF5Reader reader = HDF5IO.getReader(outputFile);
                                            for (String s : HDF5IO.getAllDatasets(reader, "/data_aug")) {
                                                ImagePlus ip = HDF5IO.readDataset(reader, s);
                                                String[] split = s.split("/");
                                                ip.setTitle(split[split.length - 1]);
                                                ip.show();
                                                images.add(ip);
                                            }
                                            displayedImages.add(images);
                                        }
                                    } catch (InterruptedException ignored) { //InterruptedException

                                    } catch (Exception e) {
                                        logger.debug("error reading augmented data", e);
                                    } finally {
                                        if (currentContainer != null) currentContainer.stop();
                                        currentContainer = null;
                                    }
                                }
                            });
                        }
                    };
                    menu.add(testPredict);
                    testPredict.setEnabled(DLTrainer.TestPredict.class.isAssignableFrom(trainerParameter.getSelectedPluginClass()));
                    Action closeAll = new AbstractAction("Close All Images") {
                        @Override
                        public void actionPerformed(ActionEvent e) {
                            displayedImages.forEach(il -> il.forEach(ImagePlus::close));
                            displayedImages.clear();
                        }
                    };
                    menu.add(closeAll);
                    Action closeLast = new AbstractAction("Close Last Images") {
                        @Override
                        public void actionPerformed(ActionEvent e) {
                            if (displayedImages.isEmpty()) return;
                            List<ImagePlus> images = displayedImages.remove(displayedImages.size() - 1);
                            images.forEach(ImagePlus::close);
                        }
                    };
                    menu.add(closeLast);
                    menu.show(testAugButton, evt.getX(), evt.getY());
                }
            }
        });
        saveModelButton.addActionListener(ae -> {
            currentProgressBar = trainingProgressBar;
            promptSaveConfig();
            writeConfigFile(false, true, false, false);
            runLater(() -> {
                DLTrainer trainer = trainerParameter.instantiatePlugin();
                currentContainer = getContainer(trainer, false, null, true);
                if (currentContainer != null) {
                    try {
                        String[] cmds = new String[]{"python", "train.py", currentContainer.workDir(), "--export_only", "--min_script_version", trainer.minimalScriptVersion()};
                        if (trainer instanceof DLTrainer.MixedPrecision) {
                            if (((DLTrainer.MixedPrecision)trainer).mixedPrecision()) cmds = ArrayUtil.append(cmds, "--mixed_precision");
                            if (((DLTrainer.MixedPrecision)trainer).exportFP16()) cmds = ArrayUtil.append(cmds, "--export_fp16");
                        }
                        runJob(this::parseTrainingProgress, true, cmds);
                        if (needUpdate) {
                            if (currentContainer != null) currentContainer.stop();
                            trainer = trainerParameter.instantiatePlugin(); // re-init trainer because dir are modified by create container / fixDirectories
                            currentContainer = getContainer(trainer, false, null, true);
                            if (currentContainer != null) runJob(this::parseTrainingProgress, true, cmds);
                        }
                        updateTrainingDisplay();
                    } catch (InterruptedException e) {
                        //logger.debug("interrupted exception", e);
                    } finally {
                        currentContainer = null;
                        stopTrainingButton.setEnabled(false);
                    }
                }
            });

        });
        uploadModelButton.addActionListener(ae -> {
            promptSaveConfig();
            DLTrainer trainer = getTrainerFromTrainingConfig();  // get trainer from config used for training and not current config.
            if (trainer == null) trainer = trainerParameter.instantiatePlugin();
            else logger.debug("train config loaded");
            RepositoryGateway repositoryGateway = Core.getCore().getGithubGateway();
            if (repositoryGateway == null) {
                setMessage("Repositories not reachable");
                return;
            }
            DLModelsLibrary library = getDLModelLibrary(repositoryGateway, null);
            // the model is saved when the "Store Model From Training" button of the library is clicked: the library repository and the optional model file account can be set before
            library.requestModelUpload(trainer.getDLModelMetadata(workingDirPanel.getCurrentWorkingDirectory()).setDLTrainer(trainer), getSavedModelPath());
        });
        uploadModelButton.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent evt) {
                if (SwingUtilities.isRightMouseButton(evt)) {
                    JPopupMenu menu = new JPopupMenu();
                    Action downloadConfiguration = new AbstractAction("Configure Training Configuration From Library...") {
                        @Override
                        public void actionPerformed(ActionEvent e) {
                            RepositoryGateway repositoryGateway = Core.getCore().getGithubGateway();
                            if (repositoryGateway == null) {
                                setMessage("Repositories not reachable");
                                return;
                            }
                            DLModelsLibrary dlModelLibrary = getDLModelLibrary(repositoryGateway, (id, dl) -> {
                                DLTrainer newTrainer = dl.getDLTrainer();
                                if (newTrainer != null) {
                                    trainerParameter.setPlugin(newTrainer);
                                    config.expandAll(1);
                                }
                            });
                            // set back properties
                            if (GUI.hasInstance()) dlModelLibrary.setProgressLogger(GUI.getInstance());
                        }
                    };
                    menu.add(downloadConfiguration);
                    menu.show(uploadModelButton, evt.getX(), evt.getY());
                }
            }
        });
        plotButton.addActionListener(e -> {
            File f = getSavedWeightFile();
            if (f != null) {
                Path p = Paths.get(f.getAbsolutePath());
                GUI.getInstance().displayPlotPanel(0, 0, p.getParent().toString(), Utils.removeExtension(p.getFileName().toString()));
            }
        });
        plotButton.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent evt) {
                if (SwingUtilities.isRightMouseButton(evt)) {
                    File f = getSavedWeightFile();
                    if (f != null) {
                        Path p = Paths.get(f.getAbsolutePath());
                        JPopupMenu menu = new JPopupMenu();
                        for (int i = 0; i < 50; ++i) {
                            final int idx = i;
                            String name = PlotPanel.getPlotName(GUI.getInstance().getWorkingDirectory(), i);
                            Action plot = new AbstractAction("Add to Plot: " + name) {
                                @Override
                                public void actionPerformed(ActionEvent e) {
                                    GUI.getInstance().displayPlotPanel(idx, idx, p.getParent().toString(), Utils.removeExtension(p.getFileName().toString()));
                                }
                            };
                            menu.add(plot);
                        }
                        MenuScroller.setScrollerFor(menu, 15, 125);
                        menu.show(plotButton, evt.getX(), evt.getY());
                    }
                }
            }
        });

        if (workingDirPanel.workingDirectoryIsValid()) {
            setWorkingDirectory();
            try {
                setConfigurationFile(true, true, true);
                updateDisplayRelatedToWorkingDir();
            } catch (IOException e) {
                logger.error("Error setting working dir", e);
                Core.userLog("Could not set working directory " + e.getMessage());
            }
        }
        Action chooseFileMD = new AbstractAction("Choose model destination folder") {
            @Override
            public void actionPerformed(ActionEvent e) {
                String path = PropertyUtils.get(MD_ID, defWD);
                File f = FileChooser.chooseFile("Choose model destination folder", path, FileChooser.FileChooserOption.DIRECTORIES_ONLY, (Frame) (dia != null ? dia.getParent() : parent));
                if (f != null) {
                    modelDestinationTextField.setText(f.getAbsolutePath());
                    moveDirPersistence.actionPerformed(e);
                }
            }
        };
        moveDirPersistence = PropertyUtils.setPersistent(modelDestinationTextField, MD_ID, defWD, true, chooseFileMD);
        moveModelButton.addActionListener(ae -> {
            Path source = getSavedModelPath().toPath();
            Path dest = getMoveModelDestinationDir().toPath().resolve(source.getFileName());
            if (Files.exists(dest)) {
                if (promptBoolean("Model already exists at destination, overwrite ?", this.parent)) {
                    if (!Utils.deleteDirectory(dest.toFile())) {
                        setMessage("File "+dest.toFile()+" could not be deleted");
                        return;
                    }
                } else return;
            }
            try {
                //Files.move(source, dest, StandardCopyOption.REPLACE_EXISTING);
                FileUtils.moveDirectory(source.toFile(), dest.toFile());
            } catch (IOException e) {
                setMessage("Error moving model: " + e.getMessage());
                logger.error("Error moving model", e);
            }
            updateTrainingDisplay();
        });
        this.focusGained();
    }

    /**
     * @return gateway of the current container (remote host or local)
     */
    static final String LOCAL = "This computer";

    /**
     * Fills the execution host choice: this computer and the remote hosts (Hosts…), and selects the last used one
     */
    protected void initHostChoice() {
        JPanel hostRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        hostRow.add(new JLabel("Run on:"));
        hostRow.add(hostChoice);
        hostRow.add(hostsButton);
        rearrangeLayout(hostRow);
        hostChoice.setToolTipText("<html>Computer that runs training and human-in-the-loop training: this computer, or a remote computer reached over ssh (e.g. a GPU server).<br>With a remote host, the training directory (and datasets outside it) is copied to the host (only modified files, and only their modified parts, are sent), training runs there in the selected container (Docker: docker image of the host, a local image missing on the host is copied there; Python Environment: installed on the host, in its python environments folder, see Hosts…), and the results (weights, exported model) are copied back when it ends. During training, the output and the loss file are copied regularly.<br>Visible GPU List refers to the GPUs of the host. Other commands (test data augmentation, test predict, compute metrics, export) run on this computer</html>");
        hostsButton.setToolTipText("Remote hosts (ssh, key authentication): add, edit, check (shared with the Parameter Tuning tab)");
        hostsButton.addActionListener(e -> {
            ParameterTuningPanel.editHosts(mainPanel, () -> GUI.getDBConnection());
            refreshHostChoice();
        });
        refreshHostChoice();
        hostChoice.addActionListener(e -> {
            if (updatingHostChoice) return;
            String sel = (String)hostChoice.getSelectedItem();
            PropertyUtils.set(HOST_PROPERTY, sel == null || LOCAL.equals(sel) ? "" : sel);
            hostChanged();
        });
    }

    boolean updatingHostChoice;
    /**
     * Layout: configuration on the right; on the left, from top to bottom: working directory, container (where training runs: host, container type and its parameters), training, extraction of the dataset (foldable).
     * Components are created by the form designer ($$$setupUI$$$) and placed here.
     */
    protected void rearrangeLayout(JPanel hostRow) {
        JSplitPane split = null;
        for (Component c : mainPanel.getComponents()) if (c instanceof JSplitPane) split = (JSplitPane) c;
        if (split == null) return;
        if (dockerOptionPanel.getParent() != null) dockerOptionPanel.getParent().remove(dockerOptionPanel);
        if (actionPanel.getParent() != null) actionPanel.getParent().remove(actionPanel);
        actionPanel.removeAll();
        JPanel containerPanel = new JPanel(new BorderLayout());
        containerPanel.setBorder(BorderFactory.createTitledBorder("Container"));
        containerPanel.setToolTipText("Where training runs: computer (Run on) and type of container, with its parameters. The version of the software is set in the Training section of the configuration");
        containerPanel.add(hostRow, BorderLayout.NORTH);
        containerPanel.add(dockerOptionJSP, BorderLayout.CENTER);
        dockerOptionJSP.setPreferredSize(new Dimension(300, 150));
        dockerOptionJSP.setMinimumSize(new Dimension(100, 120)); // container type and its parameters stay visible when the window is small
        containerPanel.setMinimumSize(new Dimension(100, 120 + hostRow.getPreferredSize().height + 30));
        datasetPanel.setBorder(null);
        CollapsiblePanel extractPanel = new CollapsiblePanel("Extract Dataset", datasetPanel);
        actionPanel.setLayout(new GridBagLayout());
        GridBagConstraints c = new GridBagConstraints();
        c.gridx = 0;
        c.fill = GridBagConstraints.BOTH;
        c.weightx = 1;
        c.gridy = 0;
        c.weighty = 0;
        actionPanel.add(directoryPanel, c);
        c.gridy = 1;
        c.weighty = 0.3;
        actionPanel.add(containerPanel, c);
        c.gridy = 2;
        c.weighty = 0;
        actionPanel.add(trainingPanel, c);
        c.gridy = 3;
        c.weighty = 0.7;
        actionPanel.add(extractPanel, c);
        split.setLeftComponent(actionPanel);
        split.setRightComponent(configurationPanel);
        split.setResizeWeight(0); // extra space for the configuration
        split.setDividerLocation(480);
    }

    protected void refreshHostChoice() {
        updatingHostChoice = true;
        try {
            String sel = PropertyUtils.get(HOST_PROPERTY, "");
            hostChoice.removeAllItems();
            hostChoice.addItem(LOCAL);
            bacmman.core.remote.RemoteHosts.list().forEach(h -> hostChoice.addItem(h.getName()));
            if (sel.isEmpty() || bacmman.core.remote.RemoteHosts.get(sel) == null) hostChoice.setSelectedItem(LOCAL);
            else hostChoice.setSelectedItem(sel);
        } finally {
            updatingHostChoice = false;
        }
        hostChanged();
    }

    protected boolean isLocalSelected() {
        return hostChoice.getSelectedItem() == null || LOCAL.equals(hostChoice.getSelectedItem());
    }

    /**
     * @return selected remote host, null if this computer
     */
    protected bacmman.core.remote.RemoteHost getSelectedHost() {
        return isLocalSelected() ? null : bacmman.core.remote.RemoteHosts.get((String)hostChoice.getSelectedItem());
    }

    /**
     * Docker images of the training configuration are those of the selected host: its docker daemon is connected in the background, then the image list is refreshed
     */
    protected void hostChanged() {
        bacmman.core.remote.RemoteHost host = getSelectedHost();
        if (host == null || bacmman.core.remote.RemoteDocker.getIfConnected(host.getName()) != null) {
            refreshDockerImages();
            return;
        }
        setMessage("Connecting to the docker daemon of " + host.getName() + "...");
        Thread t = new Thread(() -> {
            try {
                bacmman.core.remote.RemoteDocker.connect(host, dockerGateway);
                SwingUtilities.invokeLater(() -> {
                    setMessage("Docker images of " + host.getName() + " are listed in the training configuration");
                    refreshDockerImages();
                });
            } catch (Exception ex) {
                logger.error("Could not connect to docker of {}", host.getName(), ex);
                SwingUtilities.invokeLater(() -> {
                    setMessage("Could not connect to the docker daemon of " + host.getName() + ": " + ex.getMessage());
                    refreshDockerImages();
                });
            }
        }, "RemoteDockerConnection");
        t.setDaemon(true);
        t.start();
    }

    /**
     * @return gateway listing the docker images of the training configuration: that of the selected host (null if not connected yet), or the local one; null with a python environment
     */
    protected DockerGateway imageGateway() {
        if (!containerParameter.isDocker()) return null; // python environment: versions shipped with BACMMAN (their dockerfile defines the content of the environment)
        bacmman.core.remote.RemoteHost host = getSelectedHost();
        if (host == null) return isLocalSelected() ? dockerGateway : null;
        bacmman.core.remote.RemoteDocker c = bacmman.core.remote.RemoteDocker.getIfConnected(host.getName());
        return c == null ? null : c.getGateway();
    }

    protected void refreshDockerImages() {
        TrainingConfigurationParameter.TrainingParameter tp = trainerParameter.isOnePluginSet() ? getTrainingParameter() : null;
        if (tp != null) tp.setDockerGatewaySupplier(this::imageGateway);
        if (config != null) config.getTree().updateUI();
    }

    protected DockerGateway gateway() {
        DockerGateway g = activeGateway;
        return g != null ? g : dockerGateway;
    }

    protected void stopRunner() {
        if (runner != null) {
            logger.debug("stopping runner");
            runner.cancelSilently();
            runner = null;
        }
        Run run = currentRun;
        if (currentContainer != null) {
            logger.debug("stopping container: {}", currentContainer);
            currentContainer.stop();
            currentContainer = null;
        } else if (run != null) { // attached run (no session)
            Thread t = new Thread(run::stop);
            t.setDaemon(true);
            t.start();
        }
        if (hitlSession != null) {
            stopHITLSession(hitlSession);
            hitlSession = null;
        }
        updateTrainingDisplay();
    }

    /**
     * Starts a human-in-the-loop session: annotations (fg / bg selections) are exported in the background to the training container, that trains continuously and serves predictions to the manual segmenter (create objects command)
     */
    /**
     * @return human-in-the-loop section of the displayed configuration, or null if the method does not support human-in-the-loop training
     */
    protected bacmman.hitl.HITLParameters.HITLConditional getHITLSection() {
        if (trainerParameter.getSelectedPluginClass() == null || !bacmman.hitl.HumanInTheLoopTrainer.class.isAssignableFrom(trainerParameter.getSelectedPluginClass())) return null;
        for (Parameter p : trainerParameter.getParameters()) if (p instanceof bacmman.hitl.HITLParameters.HITLConditional) return (bacmman.hitl.HITLParameters.HITLConditional)p;
        return null;
    }

    /**
     * @param host remote host (ssh) running the training container, null: this computer
     */
    protected void startHITL(bacmman.core.remote.RemoteHost host) {
        startHITL(host, null);
    }

    /**
     * @param attach run of human-in-the-loop training started earlier: the annotation session is restarted with the same exchange directory, and BACMMAN attaches to the run instead of starting a new one
     */
    protected void startHITL(bacmman.core.remote.RemoteHost host, RunFile attach) {
        bacmman.hitl.HITLParameters.HITLConditional section = getHITLSection();
        if (section == null || !Boolean.TRUE.equals(section.getActionValue())) {
            setMessage("Human-in-the-loop training: enable the Human-in-the-loop section of the configuration first");
            return;
        }
        MasterDAO mDAO = GUI.hasInstance() ? GUI.getDBConnection() : null;
        if (mDAO == null) {
            setMessage("Human-in-the-loop training: open the dataset to annotate first");
            return;
        }
        if (attach == null) {
            promptSaveConfig();
            writeConfigFile(false, true, false, false);
            writeModelTrainConfigFile();
        }
        bacmman.hitl.HumanInTheLoopTrainer trainer = (bacmman.hitl.HumanInTheLoopTrainer)trainerParameter.instantiatePlugin();
        if (extractConfig == null) {
            setMessage("Human-in-the-loop training: set extraction parameters (channels, classes) first");
            return;
        }
        // extraction parameters (channels, classes, parent class) are configured in the extraction panel
        ParameterUtils.setContent(trainer.getDatasetExtractionParameters(), ((ContainerParameter<Parameter, ?>) extractConfig.getRoot()).getChildren().toArray(new Parameter[0]));
        for (Parameter p : trainer.getDatasetExtractionParameters()) p.setParent(mDAO.getExperiment());
        Path wd = Paths.get(workingDirPanel.getCurrentWorkingDirectory());
        Path exchange = attach != null && attach.run.get("exchange") != null ? Paths.get(attach.run.get("exchange").toString()) : (DockerGateway.hasShm() ? Paths.get("/dev/shm", "bacmman_hitl_" + bacmman.data_structure.dao.UUID.get().toHexString()) : wd.resolve(bacmman.hitl.HITLSession.HITL_DIR).resolve("exchange"));
        bacmman.hitl.HITLSession session;
        try {
            session = new bacmman.hitl.HITLSession(mDAO, trainer, wd, exchange, trainer.getConfiguration().getGlobalDatasetParameters().getInputShape());
            session.setConfigurationUpdater(r -> SwingUtilities.invokeLater(() -> { // manual segmenter is replaced when the model is available
                r.run();
                if (GUI.hasInstance()) GUI.getInstance().updateConfigurationTree();
            }));
            session.start();
        } catch (Exception e) {
            setMessage("Could not start human-in-the-loop session: " + e.getMessage());
            logger.error("Error starting HITL session", e);
            return;
        }
        hitlSession = session;
        // selections not set: the default selections have been created, they are set in the configuration
        if (bacmman.hitl.HITLParameters.setSelectionNames(section, session.getFgSelectionName(), session.getBckSelectionName())) {
            config.getTree().updateUI();
            updateTrainingDisplay();
        }
        GUI.getInstance().populateSelections(); // HITL selections may have been created
        session.setSelectionState(GUI.getInstance().getSelections());
        GUI.getInstance().updateConfigurationTree(); // manual segmenter has been replaced
        GUI.getInstance().updateSelectionListUI();
        GUI.updateRoiDisplayForSelections();
        currentProgressBar = trainingProgressBar;
        if (host != null) {
            startRemoteHITL(trainer, session, wd, exchange, host, attach);
            return;
        }
        detaching = false;
        runLater(() -> {
            try {
                if (attach != null) {
                    TrainingContainer c = containerParameter.getContainer(attach.container);
                    Run run = c == null ? null : c.attach(attach.run, null);
                    if (run == null) {
                        setMessage("The human-in-the-loop training has ended");
                        RunFile.delete(wd);
                        return;
                    }
                    setMessage("Attached to human-in-the-loop training (" + c.getName() + ")");
                    currentRunInfo.put("exchange", exchange.toString());
                    followRun(run, this::parseHITLProgress, null, wd);
                    return;
                }
                Map<String, String> mounts = fixDirectories(trainer);
                if (containerParameter.getContainer().mapsPaths()) mounts.put(exchange.toString(), "/hitl_exchange");
                currentContainer = getContainer(trainer, false, null, mounts, false);
                if (currentContainer == null) return;
                String[] cmds = new String[]{"python", "train.py", currentContainer.workDir(), "--hitl", "--hitl_exchange", currentContainer.path(exchange.toString()), "--min_script_version", trainer.minimalScriptVersion()};
                if (trainer instanceof DLTrainer.MixedPrecision && ((DLTrainer.MixedPrecision)trainer).mixedPrecision()) cmds = ArrayUtil.append(cmds, "--mixed_precision");
                currentRunInfo.put("exchange", exchange.toString());
                runJob(this::parseHITLProgress, true, cmds);
            } catch (InterruptedException e) {
                // stopped
            } catch (IOException e) {
                setMessage("Could not attach to the human-in-the-loop training: " + e.getMessage());
            } finally {
                currentContainer = null;
                currentRunInfo.clear();
                if (!detaching) {
                    stopHITLSession(session);
                    if (hitlSession == session) hitlSession = null;
                    if (exchange.startsWith("/dev/shm")) Utils.deleteDirectory(exchange.toFile());
                }
            }
        });
    }

    /**
     * Training in a docker container of a remote host (ssh): the training directory and the files it uses outside it (datasets, model to load) are copied to the host, the results are copied back at the end
     */
    protected void startRemoteTraining(bacmman.core.remote.RemoteHost host) {
        Path wd = Paths.get(workingDirPanel.getCurrentWorkingDirectory());
        boolean docker = containerParameter.isDocker();
        detaching = false;
        runLater(() -> {
            DLTrainer trainer = trainerParameter.instantiatePlugin();
            Path curPath = wd.normalize().toAbsolutePath();
            List<Path> outside = new ArrayList<>(); // files outside the training directory
            trainer.getConfiguration().getDatasetList().getActivatedChildren().forEach(ds -> {
                if (ds.getFilePath() == null) return;
                Path p = curPath.resolve(ds.getFilePath()).normalize().toAbsolutePath();
                if (!p.startsWith(curPath)) outside.add(p);
            });
            String loadModel = trainer.getConfiguration().getTrainingParameters().getLoadModelFile().getSelectedPath();
            if (loadModel != null) {
                Path p = curPath.resolve(loadModel).normalize().toAbsolutePath();
                if (!p.startsWith(curPath)) outside.add(p);
            }
            Map<String, List<Path>> outsideByDir = new LinkedHashMap<>();
            for (Path p : outside) outsideByDir.computeIfAbsent(p.getParent().toString(), d -> new ArrayList<>()).add(p);
            bacmman.core.remote.RemoteDockerExecution remote = new bacmman.core.remote.RemoteDockerExecution(host, dockerGateway, wd, m -> SwingUtilities.invokeLater(() -> setMessage(m))).setUseDocker(docker);
            try {
                remote.connect();
                currentHost = host.getName();
                String[] cmds;
                if (docker) {
                    Map<String, String> localMounts = fixDirectories(trainer); // local parent directory -> container directory
                    activeGateway = remote.getGateway();
                    remote.pushWorkingDirectory(Collections.emptyList());
                    for (Map.Entry<String, String> e : localMounts.entrySet()) remote.addMount(e.getValue(), Paths.get(e.getKey()), outsideByDir.getOrDefault(e.getKey(), Collections.emptyList()));
                    String image = ensureRemoteImage(trainer, remote, false);
                    if (image == null) return;
                    boolean exportModel = trainer.getConfiguration().getSelectedDockerImage(false, remote.getGateway()).equals(trainer.getConfiguration().getSelectedDockerImage(true, remote.getGateway()));
                    cmds = trainCommand(trainer, "/data", exportModel);
                    setMessage("Starting training on " + host.getName());
                    currentContainer = remoteSession(remote, image);
                } else { // python environment of the host: files outside the training directory are copied to the host, the configuration gets their paths on the host
                    bacmman.dl.training.PythonTrainingContainer.RemotePlatform platform = new bacmman.dl.training.PythonTrainingContainer.RemotePlatform(remote);
                    for (Map.Entry<String, List<Path>> e : outsideByDir.entrySet()) platform.addDirectory(e.getKey(), remote.pushFiles(Paths.get(e.getKey()), e.getValue()));
                    DLTrainer remoteTrainer = trainerParameter.instantiatePlugin();
                    fixDirectories(remoteTrainer, false, platform::path);
                    pythonConfig.write(JSONUtils.toJSONString(remoteTrainer.getConfiguration().getPythonConfiguration()), false);
                    try {
                        remote.pushWorkingDirectory(Collections.emptyList());
                    } finally {
                        DLTrainer localTrainer = trainerParameter.instantiatePlugin(); // local configuration restored
                        fixDirectories(localTrainer);
                        pythonConfig.write(JSONUtils.toJSONString(localTrainer.getConfiguration().getPythonConfiguration()), false);
                    }
                    TrainingContainer.Environment env = new TrainingContainer.Environment(trainer.getClass(), trainer.getConfiguration().getPythonEnvironmentImage(false), needUpdate);
                    bacmman.dl.training.PythonTrainingContainer pc = containerParameter.getContainer(bacmman.dl.training.PythonTrainingContainer.class);
                    TrainingContainer.Session session = withBuildProgress(() -> {
                        try {
                            return pc.start(platform, env, wd, null, containerLog());
                        } catch (IOException e) {
                            setMessage("Could not prepare the python environment on " + host.getName() + ": " + e.getMessage());
                            logger.error("Error preparing remote python environment", e);
                            return null;
                        }
                    });
                    if (session == null) return;
                    needUpdate = false;
                    boolean exportModel = trainer.getConfiguration().exportWithTrainingVersion();
                    cmds = trainCommand(trainer, session.workDir(), exportModel);
                    setMessage("Starting training on " + host.getName());
                    currentContainer = session;
                }
                if (currentContainer == null) return;
                runJob(this::parseTrainingProgress, true, cmds);
            } catch (InterruptedException e) {
                // stopped
            } catch (Exception e) {
                setMessage("Training on " + host.getName() + ": " + e.getMessage());
                logger.error("Error during remote training", e);
            } finally {
                boolean interrupted = Thread.interrupted(); // cleanup (ssh / rsync) must run when the worker is cancelled
                TrainingContainer.Session container = currentContainer;
                currentContainer = null;
                if (!detaching) {
                    if (container != null) {
                        try {
                            container.stop();
                        } catch (Exception e) {
                            logger.debug("could not stop container", e);
                        }
                    }
                    try {
                        if (remote.getRemoteWorkingDirectory() != null) remote.pullResults();
                    } catch (Exception e) {
                        setMessage("Could not copy training results from " + host.getName() + ": " + e.getMessage());
                        logger.error("Error copying results from remote host", e);
                    }
                }
                remote.close();
                activeGateway = null;
                currentHost = null;
                if (interrupted) Thread.currentThread().interrupt();
            }
        });
    }

    /**
     * @return command of training
     * @param exportModel the model is exported at the end of training (same version for training and export)
     */
    protected static String[] trainCommand(DLTrainer trainer, String workDir, boolean exportModel) {
        return bacmman.dl.training.TrainingSupport.trainCommand(trainer, workDir, exportModel);
    }

    /**
     * Human-in-the-loop training in a docker container of a remote host: annotation and predictions stay on this computer, files are relayed by {@link bacmman.hitl.RemoteHITLExecution}
     */
    protected void startRemoteHITL(bacmman.hitl.HumanInTheLoopTrainer trainer, bacmman.hitl.HITLSession session, Path wd, Path exchange, bacmman.core.remote.RemoteHost host, RunFile attach) {
        DLTrainer dTrainer = (DLTrainer)trainer;
        // files outside the training directory (model to load) and extracted datasets (not used in human-in-the-loop mode, not copied)
        Path curPath = wd.normalize().toAbsolutePath();
        List<String> excludes = new ArrayList<>();
        dTrainer.getConfiguration().getDatasetList().getChildren().forEach(ds -> {
            if (ds.getFilePath() == null) return;
            Path p = curPath.resolve(ds.getFilePath()).normalize().toAbsolutePath();
            if (p.startsWith(curPath)) excludes.add(curPath.relativize(p).toString());
        });
        String loadModel = dTrainer.getConfiguration().getTrainingParameters().getLoadModelFile().getSelectedPath();
        Path loadModelPath = loadModel == null ? null : curPath.resolve(loadModel).normalize().toAbsolutePath();
        boolean docker = attach != null ? DockerTrainingContainer.NAME.equals(attach.container) : containerParameter.isDocker();
        Map<String, String> localMounts = docker && attach == null ? fixDirectories(dTrainer) : new HashMap<>(); // local parent directory -> container directory
        detaching = false;
        runLater(() -> {
            bacmman.hitl.RemoteHITLExecution remote = new bacmman.hitl.RemoteHITLExecution(host, dockerGateway, wd, m -> SwingUtilities.invokeLater(() -> setMessage(m)));
            remote.setUseDocker(docker);
            if (attach != null && attach.run.get("remoteExchange") != null) remote.setRemoteExchange(attach.run.get("remoteExchange").toString());
            try {
                remote.connect();
                currentHost = host.getName();
                if (attach != null) { // run started earlier: the relay is restarted and the run followed
                    TrainingContainer c = containerParameter.getContainer(attach.container);
                    Run run = c == null ? null : c.attach(attach.run, remote);
                    if (run == null) {
                        setMessage("The human-in-the-loop training on " + host.getName() + " has ended");
                        RunFile.delete(wd);
                        return;
                    }
                    session.setRelay(remote);
                    remote.startRelay(docker ? (String) attach.run.get("container") : null, exchange);
                    currentRunInfo.put("exchange", exchange.toString());
                    currentRunInfo.put("remoteExchange", remote.getRemoteExchange());
                    setMessage("Attached to human-in-the-loop training on " + host.getName());
                    if (docker) activeGateway = remote.getGateway();
                    followRun(run, this::parseHITLProgress, null, wd);
                    return;
                }
                if (docker) {
                    activeGateway = remote.getGateway();
                    remote.pushWorkingDirectory(excludes);
                    for (Map.Entry<String, String> e : localMounts.entrySet()) {
                        List<Path> files = new ArrayList<>();
                        if (loadModelPath != null && loadModelPath.getParent().toString().equals(e.getKey())) files.add(loadModelPath);
                        remote.addMount(e.getValue(), Paths.get(e.getKey()), files);
                    }
                    String image = ensureRemoteImage(dTrainer, remote, false);
                    if (image == null) return;
                    setMessage("Starting human-in-the-loop training on " + host.getName());
                    currentContainer = remoteSession(remote, image);
                } else { // python environment of the host
                    bacmman.dl.training.PythonTrainingContainer.RemotePlatform platform = new bacmman.dl.training.PythonTrainingContainer.RemotePlatform(remote);
                    if (loadModelPath != null && !loadModelPath.startsWith(curPath)) platform.addDirectory(loadModelPath.getParent().toString(), remote.pushFiles(loadModelPath.getParent(), Collections.singletonList(loadModelPath)));
                    DLTrainer remoteTrainer = trainerParameter.instantiatePlugin();
                    fixDirectories(remoteTrainer, false, platform::path);
                    pythonConfig.write(JSONUtils.toJSONString(remoteTrainer.getConfiguration().getPythonConfiguration()), false);
                    try {
                        remote.pushWorkingDirectory(excludes);
                    } finally { // local configuration restored
                        DLTrainer localTrainer = trainerParameter.instantiatePlugin();
                        fixDirectories(localTrainer);
                        pythonConfig.write(JSONUtils.toJSONString(localTrainer.getConfiguration().getPythonConfiguration()), false);
                    }
                    TrainingContainer.Environment env = new TrainingContainer.Environment(dTrainer.getClass(), dTrainer.getConfiguration().getPythonEnvironmentImage(false), needUpdate);
                    bacmman.dl.training.PythonTrainingContainer pc = containerParameter.getContainer(bacmman.dl.training.PythonTrainingContainer.class);
                    currentContainer = withBuildProgress(() -> {
                        try {
                            return pc.start(platform, env, wd, null, containerLog());
                        } catch (IOException e) {
                            setMessage("Could not prepare the python environment on " + host.getName() + ": " + e.getMessage());
                            return null;
                        }
                    });
                    if (currentContainer == null) return;
                    needUpdate = false;
                    setMessage("Starting human-in-the-loop training on " + host.getName());
                }
                if (currentContainer == null) return;
                session.setRelay(remote);
                remote.startRelay(docker ? currentContainer.getId() : null, exchange);
                currentRunInfo.put("exchange", exchange.toString());
                currentRunInfo.put("remoteExchange", remote.getRemoteExchange());
                String[] cmds = new String[]{"python", "train.py", currentContainer.workDir(), "--hitl", "--hitl_exchange", remote.getExchangeDirectory(), "--min_script_version", trainer.minimalScriptVersion()};
                if (trainer instanceof DLTrainer.MixedPrecision && ((DLTrainer.MixedPrecision)trainer).mixedPrecision()) cmds = ArrayUtil.append(cmds, "--mixed_precision");
                runJob(this::parseHITLProgress, true, cmds);
            } catch (InterruptedException e) {
                // stopped
            } catch (Exception e) {
                setMessage("Human-in-the-loop training on " + host.getName() + ": " + e.getMessage());
                logger.error("Error during remote human-in-the-loop training", e);
            } finally {
                boolean interrupted = Thread.interrupted(); // cleanup (ssh / rsync) must run when the worker is cancelled
                session.setRelay(null);
                remote.stopRelay();
                currentRunInfo.clear();
                currentHost = null;
                TrainingContainer.Session container = currentContainer;
                currentContainer = null;
                if (!detaching) {
                    if (container != null) {
                        try {
                            container.stop();
                        } catch (Exception e) {
                            logger.debug("could not stop container", e);
                        }
                    }
                    stopHITLSession(session);
                    if (hitlSession == session) hitlSession = null;
                    try {
                        if (remote.getRemoteWorkingDirectory() != null) remote.pullResults();
                    } catch (Exception e) {
                        setMessage("Could not copy training results from " + host.getName() + ": " + e.getMessage());
                        logger.error("Error copying results from remote host", e);
                    }
                    remote.close();
                    if (exchange.startsWith("/dev/shm")) Utils.deleteDirectory(exchange.toFile());
                } else remote.stopRelay(); // the exchange directory of the host is kept: the run continues
                activeGateway = null;
                if (interrupted) Thread.currentThread().interrupt();
            }
        });
    }

    /**
     * Called before the dataset is closed: the human-in-the-loop session (if any) restores the manual segmenter and stops tracking annotations, training continues
     */
    public void datasetClosing(MasterDAO mDAO) {
        bacmman.hitl.HITLSession session = hitlSession;
        if (session == null || session.getMasterDAO() != mDAO) return;
        if (GUI.hasInstance()) session.restoreSelectionState(GUI.getInstance().getSelections());
        session.detach();
    }

    /**
     * Called when a dataset is opened: if a human-in-the-loop session is running on this dataset, annotation tracking is resumed
     */
    public void datasetOpened(MasterDAO mDAO) {
        bacmman.hitl.HITLSession session = hitlSession;
        if (session == null || mDAO == null || !session.isRunning()) return;
        if (!session.isAttached() && !session.isSameDataset(mDAO)) { // another dataset: annotations cannot be resumed
            String message = "Human-in-the-loop training stopped: another dataset (" + mDAO.getDBName() + ") has been opened";
            Core.userLog(message);
            stopHITLTraining();
            setMessage(message);
            return;
        }
        if (!session.attach(mDAO)) return;
        if (!GUI.hasInstance()) return;
        GUI.getInstance().populateSelections();
        session.setSelectionState(GUI.getInstance().getSelections());
        GUI.getInstance().updateConfigurationTree();
        GUI.getInstance().updateSelectionListUI();
        GUI.updateRoiDisplayForSelections();
    }

    /**
     * Graceful stop of human-in-the-loop training: the training process is asked to stop (weights are saved), the container is stopped after at most 60s
     */
    protected void stopHITLTraining() {
        bacmman.hitl.HITLSession session = hitlSession;
        TrainingContainer.Session container = currentContainer;
        if (session == null) return;
        if (container == null) {
            stopRunner();
            return;
        }
        session.sendCommand("stop");
        setMessage("Stopping human-in-the-loop training...");
        stopTrainingButton.setEnabled(false);
        Thread t = new Thread(() -> {
            long t0 = System.currentTimeMillis();
            while (System.currentTimeMillis() - t0 < 60000 && currentContainer != null && container.isRunning()) {
                try {Thread.sleep(500);} catch (InterruptedException e) {break;}
            }
            SwingUtilities.invokeLater(this::stopRunner);
        });
        t.setDaemon(true);
        t.start();
    }

    /**
     * Stops the session and restores the state of selections (active groups, display)
     */
    protected void stopHITLSession(bacmman.hitl.HITLSession session) {
        session.stop();
        Runnable restore = () -> {
            if (!GUI.hasInstance() || GUI.getDBConnection() == null || GUI.getDBConnection() != session.getMasterDAO() && session.getMasterDAO() != null) return;
            session.restoreSelectionState(GUI.getInstance().getSelections());
            GUI.getInstance().updateConfigurationTree(); // manual segmenter has been restored
            GUI.getInstance().updateSelectionListUI();
            GUI.updateRoiDisplayForSelections();
        };
        if (SwingUtilities.isEventDispatchThread()) restore.run();
        else SwingUtilities.invokeLater(restore);
    }

    protected void parseHITLProgress(String message) {
        if (message == null || message.isEmpty()) return;
        if (message.contains("HITL:")) {
            setMessage(message.substring(message.indexOf("HITL:")).replace("HITL:", "Human-in-the-loop:"));
            if (message.contains("model available")) Core.userLog("Human-in-the-loop: model available, create objects with ctrl + C on points");
        } else if (message.startsWith("Epoch ")) { // continuous training: "Epoch N/N" at the start of each epoch -> number of elapsed epochs in the epoch bar
            Matcher m = Pattern.compile("^Epoch (\\d+)").matcher(message.trim());
            if (m.find()) {
                int elapsed = Integer.parseInt(m.group(1)) - 1;
                if (currentProgressBar.isIndeterminate()) currentProgressBar.setIndeterminate(false);
                currentProgressBar.setMaximum(1);
                currentProgressBar.setValue(0);
                currentProgressBar.setString(elapsed + (elapsed == 1 ? " epoch" : " epochs"));
            }
        } else parseTrainingProgress(message);
    }

    protected AbstractDatasetExportTask<?> getDatasetExportTask(Path dir, String fileName, List<String> selectionList) {
        MasterDAO mDAO = GUI.getDBConnection();
        DLTrainer trainer = trainerParameter.instantiatePlugin();
        ParameterUtils.setContent(trainer.getDatasetExtractionParameters(), ((ContainerParameter<Parameter, ?>) extractConfig.getRoot()).getChildren().toArray(new Parameter[0]));
        for (Parameter p : trainer.getDatasetExtractionParameters()) p.setParent(mDAO.getExperiment());
        String extractFileName = fileName == null ? datasetNameTextField.getText().contains(".") ? datasetNameTextField.getText() : datasetNameTextField.getText() + ".h5" : fileName;
        return trainer.getDatasetExportTask(mDAO, dir.resolve(extractFileName).toString(), selectionList).setCompression(GUI.getInstance().getExtractedDSCompressionFactor());
    }

    protected boolean extractCurrentDataset(Path dir, String fileName, boolean background, List<String> sel, boolean[] timelapseDatasetBucket) {
        if (sel == null) sel = new ArrayList<>();
        AbstractDatasetExportTask<?> t = getDatasetExportTask(dir, fileName, sel).setDB(GUI.getDBConnection());
        timelapseDatasetBucket[0] = t.isTimelapse();
        // progress is displayed on the main progress bars of the GUI, like other tasks
        ProgressDisplay display = GUI.hasInstance() ? GUI.getInstance() : this;
        if (background) Task.executeTask(t, display, 1); // running state is handled by the worker, as for other tasks
        else {
            display.setRunning(true);
            try {
                Task.executeTaskInForeground(t, display, 1);
            } finally {
                display.setRunning(false);
            }
        }
        if (!t.getErrors().isEmpty()) {
            t.publishErrors();
            return false;
        } else return true;
    }

    protected void promptSaveConfig() {
        loadConfigFile(true, false, javaConfig);
        config.getTree().updateUI();
        if (!config.getRoot().sameContent(configRef.getRoot())) {
            if (promptBoolean("Current configuration has unsaved changes. Save them ?", dia)) {
                writeConfigFile(true, true, true, true);
                config.getTree().updateUI();
            }
        }
    }

    protected DLModelsLibrary getDLModelLibrary(RepositoryGateway repositoryGateway, BiConsumer<String, DLModelMetadata> configureCB) {
        boolean fromGUI = GUI.hasInstance();
        int tabIdx = fromGUI ? GUI.getInstance().getCurrentTab() : -1;
        DLModelsLibrary dlModelLibrary;
        if (fromGUI) {
            dlModelLibrary = GUI.getInstance().displayOnlineDLModelLibrary()
                    .setWorkingDirectory(workingDirPanel.getCurrentWorkingDirectory());
        } else {
            dlModelLibrary = new DLModelsLibrary(repositoryGateway, workingDirPanel.getCurrentWorkingDirectory(), () -> {
                epochLabel.setText("Epoch:");
                if (currentProgressBar != null) {
                    currentProgressBar.setValue(currentProgressBar.getMinimum());
                    currentProgressBar.setString("");
                }
            }, this);
            dlModelLibrary.display(dia.getParent() instanceof JFrame ? (JFrame) dia.getParent() : null);
            currentProgressBar = trainingProgressBar;
            epochLabel.setText("Upload:");
        }
        if (configureCB == null) { // not called to configure a parameter: the callback of the library is left unchanged
            dlModelLibrary.connect();
            return dlModelLibrary;
        }
        BiConsumer<String, DLModelMetadata> newConfigureCB;
        if (!fromGUI) {
            newConfigureCB = (s, m) -> {
                configureCB.accept(s, m);
                dlModelLibrary.close();
            };
        } else {
            newConfigureCB = (s, m) -> {
                configureCB.accept(s, m);
                GUI.getInstance().setSelectedTab(tabIdx);
                dlModelLibrary.setConfigureParameterCallback(null);
            };
        }
        dlModelLibrary.setConfigureParameterCallback(newConfigureCB);
        dlModelLibrary.connect();
        return dlModelLibrary;
    }

    /**
     * Image on a remote host: a locally installed image missing on the host is copied there; otherwise the image of the host is used, or built there
     * @return tag (or id) of the image on the host, null if not available
     */
    protected String ensureRemoteImage(DLTrainer trainer, bacmman.core.remote.RemoteDockerExecution remote, boolean export) throws IOException {
        DockerGateway.DockerImage local = dockerGateway == null ? null : trainer.getConfiguration().getSelectedDockerImage(export, dockerGateway);
        if (local != null && local.isInstalled() && !needUpdate) {
            if (!remote.ensureImage(local.getTag())) {
                setMessage("Docker image " + local.getTag() + " could not be copied to " + remote.getHost().getName());
                return null;
            }
            return local.getTag();
        }
        TrainingContainer.Environment env = new TrainingContainer.Environment(trainer.getClass(), trainer.getConfiguration().getSelectedDockerImage(export, remote.getGateway()), needUpdate);
        String image = withBuildProgress(() -> DockerTrainingContainer.ensureImage(remote.getGateway(), env, containerLog())); // installed on the host, or built there
        if (image != null) needUpdate = false;
        return image;
    }

    /**
     * @return docker container of a remote host, with the docker options (GPUs, shared memory) of this window
     */
    protected TrainingContainer.Session remoteSession(bacmman.core.remote.RemoteDockerExecution remote, String image) {
        DockerTrainingContainer docker = containerParameter.getContainer(DockerTrainingContainer.class);
        String id = remote.getGateway().createContainer(image, docker.getShmSizeGb(), docker.getGPUs(), null, remote.getContainerUser(), remote.getMounts().toArray(new UnaryPair[0]));
        if (id == null) return null;
        return new DockerTrainingContainer.DockerSession(remote.getGateway(), id, remote.getLocalWorkingDirectory(), Collections.emptyMap(), bacmman.core.remote.RemoteDockerExecution.CONTAINER_DATA, null).setRemote(remote);
    }

    // ---------- runs: commands run detached in the container, followed through their log file; BACMMAN can attach to them later ----------
    protected final Map<String, Object> currentRunInfo = new HashMap<>(); // stored in the run file with the run (e.g. exchange directory of human-in-the-loop training)
    protected volatile String currentHost; // remote host of the current container, null: this computer

    /**
     * @return kind of a run from its command (name of its log file)
     */
    protected static String jobName(String... cmd) {
        List<String> c = Arrays.asList(cmd);
        for (String k : new String[]{"hitl", "export_only", "test_data_augmentation", "test_predict", "compute_metrics"}) if (c.contains("--" + k)) return k.equals("export_only") ? "export" : k;
        return "train";
    }

    /**
     * @return files of the working directory copied from a remote host once per epoch during training: loss file (log dir / model name .csv)
     */
    protected List<String> resultFiles() {
        return bacmman.dl.training.TrainingSupport.resultFiles(trainerParameter.isOnePluginSet() ? getTrainingParameter() : null);
    }

    /**
     * Runs a command in the current container (detached, see {@link Run}) and follows it until its end; a run file is written in the working directory so that BACMMAN can attach to it later
     * @param stopAfter the container is stopped at the end of the command
     */
    protected void runJob(Consumer<String> out, boolean stopAfter, String... cmd) throws InterruptedException {
        TrainingContainer.Session session = currentContainer;
        if (session == null) return;
        detaching = false;
        Path wd = Paths.get(workingDirPanel.getCurrentWorkingDirectory());
        String name = jobName(cmd);
        Run run;
        try {
            run = session.start(name, cmd);
        } catch (IOException e) {
            printError("Could not start " + name + ": " + e.getMessage());
            logger.error("Error starting run", e);
            if (stopAfter) session.stop();
            return;
        }
        if (run instanceof AbstractRun) ((AbstractRun) run).setResultFiles(resultFiles());
        try {
            JSONObject json = run.toJSON();
            json.putAll(currentRunInfo);
            new RunFile(containerParameter.getContainer().getName(), currentHost, name, json, System.currentTimeMillis()).write(wd);
        } catch (IOException e) {
            logger.error("Could not write run file", e);
        }
        followRun(run, out, stopAfter ? session : null, wd);
    }

    /**
     * Follows a run until its end (or until BACMMAN detaches from it): output sent to {@code out}, remote files copied at a pace adapted to the duration of steps and epochs
     * @param stopAfter stopped at the end of the run (null: nothing)
     * @return exit code, null if detached
     */
    protected Integer followRun(Run run, Consumer<String> out, TrainingContainer.Session stopAfter, Path wd) throws InterruptedException {
        RunFollower follower = new RunFollower(run, out).setDurations(() -> stepDuration, () -> epochDuration);
        currentRun = run;
        currentFollower = follower;
        boolean detached = false;
        try {
            Integer code = follower.follow();
            if (code == null) {
                detached = true;
                return null;
            }
            if (code != 0) printError("Process exited with code " + code);
            return code;
        } catch (InterruptedException e) {
            if (!detaching) run.stop();
            throw e;
        } finally {
            currentRun = null;
            currentFollower = null;
            if (!detached && !detaching) {
                RunFile.delete(wd);
                if (stopAfter != null) stopAfter.stop();
            }
        }
    }

    /**
     * BACMMAN stops following the current run, which continues (its container is not stopped): it can be attached later
     */
    protected void detachRun() {
        detaching = true;
        currentContainer = null; // not stopped by the flows
        RunFollower f = currentFollower;
        if (f != null) f.detach();
        if (hitlSession != null) { // annotations are not exported any more; training continues with the existing samples
            bacmman.hitl.HITLSession s = hitlSession;
            hitlSession = null;
            try {
                s.stop();
            } catch (Exception e) {
                logger.debug("error stopping session", e);
            }
        }
    }

    /**
     * @return run started from the current working directory that BACMMAN can attach to, null if none
     */
    protected RunFile getAttachableRun() {
        if (workingDirPanel.getCurrentWorkingDirectory() == null) return null;
        return RunFile.read(Paths.get(workingDirPanel.getCurrentWorkingDirectory()));
    }

    /**
     * Attaches to the run of the working directory (started earlier, possibly by another BACMMAN session): its output is displayed, it can be stopped, and for a remote run the results are copied at the end
     */
    protected void attachRun() {
        RunFile rf = getAttachableRun();
        if (rf == null) {
            setMessage("No run to attach to in this working directory");
            return;
        }
        Path wd = Paths.get(workingDirPanel.getCurrentWorkingDirectory());
        TrainingContainer container = containerParameter.getContainer(rf.container);
        if (container == null) {
            setMessage("Unknown container type: " + rf.container);
            return;
        }
        currentProgressBar = trainingProgressBar;
        startEpoch = 0;
        detaching = false;
        if ("hitl".equals(rf.kind)) { // annotation session restarted
            bacmman.core.remote.RemoteHost host = rf.host == null ? null : bacmman.core.remote.RemoteHosts.get(rf.host);
            if (rf.host != null && host == null) {
                setMessage("Host " + rf.host + " is not configured any more (Hosts…)");
                return;
            }
            startHITL(host, rf);
            return;
        }
        runLater(() -> {
            bacmman.core.remote.RemoteDockerExecution remote = null;
            try {
                if (rf.host != null) {
                    bacmman.core.remote.RemoteHost host = bacmman.core.remote.RemoteHosts.get(rf.host);
                    if (host == null) {
                        setMessage("Host " + rf.host + " is not configured any more (Hosts…)");
                        return;
                    }
                    remote = new bacmman.core.remote.RemoteDockerExecution(host, dockerGateway, wd, m -> SwingUtilities.invokeLater(() -> setMessage(m))).setUseDocker(container instanceof DockerTrainingContainer);
                    remote.connect();
                }
                Run run = container.attach(rf.run, remote);
                if (run == null) { // container stopped (docker)
                    if (remote != null) remote.pullResults();
                    setMessage("The run has ended" + (remote != null ? ": results copied from " + rf.host : ""));
                    RunFile.delete(wd);
                    SwingUtilities.invokeLater(this::updateTrainingDisplay);
                    return;
                }
                currentHost = rf.host;
                setMessage("Attached to " + rf.kind + (rf.host != null ? " on " + rf.host : "") + " (" + container.getName() + ")");
                Consumer<String> out = "hitl".equals(rf.kind) ? this::parseHITLProgress : ("train".equals(rf.kind) || "export".equals(rf.kind) ? this::parseTrainingProgress : this::parseTestDataAugProgress);
                Integer code = followRun(run, out, null, wd);
                if (code != null && remote != null) remote.pullResults(); // weights, exported model, logs
                if (code != null) {
                    setMessage(rf.kind + " ended" + (code == 0 ? "" : " (exit code " + code + ")"));
                    if (!"hitl".equals(rf.kind) && !"train".equals(rf.kind) && !"export".equals(rf.kind)) return;
                    SwingUtilities.invokeLater(this::updateTrainingDisplay);
                }
            } catch (InterruptedException e) {
                // stopped
            } catch (Exception e) {
                setMessage("Could not attach to the run: " + e.getMessage());
                logger.error("Error attaching to run", e);
            } finally {
                currentHost = null;
            }
        });
    }


    /**
     * @return messages and progress of the preparation of containers (build of docker images, installation of python environments), displayed in this window
     */
    protected TrainingContainer.Log containerLog() {
        return new TrainingContainer.Log() {
            @Override
            public void message(String message) {
                setMessage(message);
            }
            @Override
            public void output(String line) {
                parseBuildProgress(line);
            }
            @Override
            public void error(String line) {
                printError(line);
            }
            @Override
            public void progress(int step, int totalSteps) {
                if (totalSteps > 0) setStepProgress(step, totalSteps);
            }
        };
    }

    protected <T> T withBuildProgress(Supplier<T> build) {
        epochLabel.setText("Build:");
        try {
            return build.get();
        } finally {
            epochLabel.setText("Epoch:");
            if (currentProgressBar != null) {
                currentProgressBar.setValue(currentProgressBar.getMinimum());
                currentProgressBar.setString("");
            }
        }
    }

    protected Path getTempDirectory() {
        if (DockerGateway.hasShm()) {
            return Paths.get("/dev/shm");
        } else {
            Path wd = Paths.get(workingDirPanel.getCurrentWorkingDirectory());
            Path dataTemp = dockerGateway != null ? dockerGateway.getDataDirectory(wd) : wd.resolve("dataTemp"); // local directory for temporary files if set
            if (!Files.exists(dataTemp)) {
                try {
                    Files.createDirectories(dataTemp);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }
            return dataTemp;
        }
    }

    /**
     * Prepares and starts the selected container (docker container, python environment...)
     * @param mountTempData the temporary directory is given to the container (its local path is put in tempMount[0])
     * @param dirMapMountDir other directories (local -> path in a docker container), null: computed from the configuration of the trainer (see {@link #fixDirectories(DLTrainer)})
     * @param export environment used to export the model
     * @return the started container, null if it could not be started
     */
    protected TrainingContainer.Session getContainer(DLTrainer trainer, boolean mountTempData, String[] tempMount, boolean export) {
        return getContainer(trainer, mountTempData, tempMount, null, export);
    }

    protected TrainingContainer.Session getContainer(DLTrainer trainer, boolean mountTempData, String[] tempMount, Map<String, String> dirMapMountDir, boolean export) {
        TrainingContainer container = containerParameter.getContainer();
        Path dataTemp = null;
        if (mountTempData) {
            dataTemp = getTempDirectory();
            if (tempMount != null) tempMount[0] = dataTemp.toString();
        }
        if (dirMapMountDir == null) dirMapMountDir = fixDirectories(trainer);
        logger.debug("container: {} additional directories: {}", container.getName(), Utils.toStringList(dirMapMountDir.entrySet(), e->e.getKey()+"->"+e.getValue()));
        DockerGateway.DockerImage image = container instanceof DockerTrainingContainer ? trainer.getConfiguration().getSelectedDockerImage(export, dockerGateway) : trainer.getConfiguration().getPythonEnvironmentImage(export);
        TrainingContainer.Environment env = new TrainingContainer.Environment(trainer.getClass(), image, needUpdate);
        Path dt = dataTemp;
        Map<String, String> dirs = dirMapMountDir;
        TrainingContainer.Session session = withBuildProgress(() -> {
            try {
                return container.start(env, Paths.get(workingDirPanel.getCurrentWorkingDirectory()), dt, dirs, containerLog());
            } catch (IOException e) {
                setMessage("Could not start " + container.getName() + ": " + e.getMessage());
                logger.error("Error starting container", e);
                return null;
            }
        });
        if (session != null) needUpdate = false;
        logger.debug("container started: {}", session == null ? null : session.getId());
        return session;
    }

    /**
     * Datasets and model file outside the working directory: with docker, their parent directories are mounted in the
     * container (/data0, /data1...) and their paths in the configuration of the trainer are replaced by the paths in the
     * container; with other containers, their absolute paths (as seen by the container, e.g. in WSL) are set.
     * @return local directory -> directory in the container (empty if the container does not map paths)
     */
    protected Map<String, String> fixDirectories(DLTrainer trainer) {
        TrainingContainer container = containerParameter.getContainer();
        return fixDirectories(trainer, container.mapsPaths(), container::translatePath);
    }

    /**
     * @param mount docker: directories are mounted at /data0, /data1...
     * @param translate if not mount: path seen by the container of a local path
     */
    protected Map<String, String> fixDirectories(DLTrainer trainer, boolean mount, java.util.function.Function<String, String> translate) {
        return bacmman.dl.training.TrainingSupport.fixDirectories(trainer, Paths.get(workingDirPanel.getCurrentWorkingDirectory()), mount, translate);
    }

    public static int createTiles(MasterDAO mDAO, Selection parentSelection, boolean timelapseDataset, int[] tileIdx, int[] tileDimensions) {
        // split tile idx at zeros
        int[] parentIdx = ArrayUtil.indicesOf(tileIdx, 0).toArray();
        if (parentIdx.length != parentSelection.count()) return -2;
        Experiment xp = mDAO.getExperiment();
        int[] childOC = xp.experimentStructure.getAllDirectChildStructuresAsArray(parentSelection.getObjectClassIdx());
        String[] childOCNames = xp.experimentStructure.getObjectClassesNames(childOC);
        int tileOC = ArrayUtil.indexOf(childOCNames, "HSMTiles")>=0 ? childOC[ArrayUtil.indexOf(childOCNames, "HSMTiles")] : xp.experimentStructure.getObjectClassNumber();
        if (tileOC == xp.experimentStructure.getObjectClassNumber()) {
            Structure tilesObjectClass = xp.getStructures().createChildInstance("HSMTiles");
            tilesObjectClass.setParentStructure(parentSelection.getObjectClassIdx());
            tilesObjectClass.setChannelImage(xp.getChannelImageIdx(parentSelection.getObjectClassIdx()));
            xp.getStructures().insert(tilesObjectClass);
        }

        SegmentedObjectFactory factory = getFactory(tileOC);
        TrackLinkEditor editor = getEditor(tileOC);
        Tracker tracker = new ObjectOrderTracker().setIndexingOrder(IDX);
        int pIdx = 0;
        for (String p : parentSelection.getAllPositions().stream().sorted().collect(Collectors.toList())) {
            List<List<SegmentedObject>> sortedParents = parentSelection.getSortedElements(p, timelapseDataset);
            for (List<SegmentedObject> track : sortedParents) {
                for (SegmentedObject parent : track) {
                    BoundingBox pBds = parent.getBounds();
                    List<BoundingBox> tiles = BoundingBox.tile(pBds, tileDimensions);
                    int expectedNTiles = (pIdx<parentIdx.length-1 ? parentIdx[pIdx+1] : tileIdx.length)  - parentIdx[pIdx];
                    if (expectedNTiles != tiles.size()) {
                        logger.warn("Wrong tile number @{} expected: {} actual: {}, parent size: {} tile size: {}", parent, expectedNTiles, tiles.size(), parent.getBounds().dimensions(), tileDimensions);
                        return -2;
                    }
                    int[] oIdx = new int[1];
                    List<SegmentedObject> tileO = tiles.stream().map(bds -> new SegmentedObject(parent.getFrame(), tileOC, oIdx[0]++, new Region(new BlankMask(bds, parent.getScaleXY(), parent.getScaleZ()), oIdx[0], true).setIsAbsoluteLandmark(true), parent)).collect(Collectors.toList());
                    Stream<SegmentedObject> existingTiles = parent.getChildren(tileOC);
                    if (existingTiles != null) mDAO.getDao(p).delete(existingTiles.collect(Collectors.toList()), false, false, false);
                    factory.setChildren(parent, tileO);
                    ++pIdx;
                }
                if (track.size()>1) tracker.track(tileOC, track, editor);
            }
        }
        return tileOC;
    }

    private static SegmentedObjectFactory getFactory(int objectClassIdx) {
        try {
            Constructor<SegmentedObjectFactory> constructor = SegmentedObjectFactory.class.getDeclaredConstructor(int.class);
            constructor.setAccessible(true);
            return constructor.newInstance(objectClassIdx);
        } catch (InstantiationException | IllegalAccessException | NoSuchMethodException | InvocationTargetException e) {
            throw new RuntimeException("Could not create track link editor", e);
        }
    }

    private static TrackLinkEditor getEditor(int objectClassIdx) {
        try {
            Constructor<TrackLinkEditor> constructor = TrackLinkEditor.class.getDeclaredConstructor(int.class);
            constructor.setAccessible(true);
            return constructor.newInstance(objectClassIdx);
        } catch (InstantiationException | IllegalAccessException | NoSuchMethodException | InvocationTargetException e) {
            throw new RuntimeException("Could not create track link editor", e);
        }
    }

    @Override
    public void setProgress(int i) {
        setProgress(currentProgressBar, i, currentProgressBar.getMaximum());
    }

    protected void setProgress(JProgressBar progressBar, int step, int maxStep) {
        if (step > 0 && progressBar.isIndeterminate()) progressBar.setIndeterminate(false);
        if (maxStep > 0 && progressBar.getMaximum() != maxStep) progressBar.setMaximum(maxStep);
        progressBar.setValue(step);
        progressBar.setString(step + "/" + progressBar.getMaximum());
    }

    protected void setStepProgress(int c, int t) {
        if (c > 0 && stepProgressBar.isIndeterminate()) stepProgressBar.setIndeterminate(false);
        stepProgressBar.setString(c + "/" + t);
        stepProgressBar.setMaximum(t);
        stepProgressBar.setValue(c);
    }

    @Override
    public void setMessage(String message) {
        if (GUI.hasInstance()) {
            GUI.getInstance().setMessage(message);
        }
    }

    public void setRunning(boolean running) {
        if (!running) {
            currentProgressBar.setString("");
            stepProgressBar.setString("");
            stepProgressBar.setValue(stepProgressBar.getMinimum());
            currentProgressBar.setValue(currentProgressBar.getMinimum());
        } else {
            learningRateLabel.setText("LR: "); // reset learning rate display
        }
        currentProgressBar.setIndeterminate(running);
        this.directoryPanel.setEnabled(!running);
        this.datasetPanel.setEnabled(!running);
        minLoss = Double.POSITIVE_INFINITY;
        maxLoss = Double.NEGATIVE_INFINITY;
        lastEpochTime = 0;
        lastStepTime = 0;
        trainStartTime = 0;
        stepDuration = Double.NaN;
        epochDuration = Double.NaN;
        elapsedSteps = Double.NaN;
        updateTrainingDisplay();
    }

    @Override
    public boolean isGUI() {
        return true;
    }

    static Pattern epochProgressPattern = Pattern.compile("Epoch (\\d+)/(\\d+)");
    static Pattern epochEndPattern = Pattern.compile("(\\n*Epoch \\d+):");
    static Pattern stepProgressPattern = Pattern.compile("^(\\n*\\s*\\d+)/(\\d+)");
    static Pattern numberPattern = Pattern.compile("[+-]?\\d+(\\.\\d*)?([eE][+-]?\\d+)?");

    protected String parseLoss(String message) {
        int i = message.toLowerCase().indexOf("loss:");
        if (i >= 0) {
            Matcher m = numberPattern.matcher(message);
            if (m.find(i)) return m.group();
            else return null;
        } else return null;
    }

    protected String parseLearningRate(String message) {
        if (message == null || message.isEmpty()) return null;
        int i = message.toLowerCase().indexOf("lr: ");
        if (i >= 0) {
            Matcher m = numberPattern.matcher(message);
            if (m.find(i)) return m.group();
            else return null;
        } else return null;
    }

    protected String parseEpsilon(String message) {
        if (message == null || message.isEmpty()) return null;
        int i = message.toLowerCase().indexOf("epsilon: ");
        if (i < 0) i = message.toLowerCase().indexOf("eps: ");
        if (i >= 0) {
            Matcher m = numberPattern.matcher(message);
            if (m.find(i)) return m.group();
            else return null;
        } else return null;
    }

    protected void displayLoss(String message, boolean minMax) {
        String loss = parseLoss(message);
        if (loss == null) return;
        double value = loss.equalsIgnoreCase("nan") ? Double.NaN : Double.parseDouble(loss);
        if (minMax) {
            if (value < minLoss) minLoss = value;
            if (value > maxLoss) maxLoss = value;
        }
        String lossMessage = "Loss: " + format(value, 5);
        if (Double.isFinite(minLoss)) {
            lossMessage += " - Min/Max: [ " + format(minLoss, 5) + "; " + format(maxLoss, 5) + " ]";
        }
        lossJLabel.setText(lossMessage);
    }

    protected void parseTrainingProgress(String message) {
        if (message == null || message.isEmpty()) return;
        Matcher m = epochProgressPattern.matcher(message);
        if (m.find()) {
            int[] prog = parseProgress(message.substring(message.indexOf("Epoch")));
            setProgress(currentProgressBar, prog[0], prog[1]);
            displayTime(false);
        } else {
            m = stepProgressPattern.matcher(message);
            if (m.find()) {
                int[] prog = parseProgress(message);
                setProgress(stepProgressBar, prog[0], prog[1]);
                displayTime(true);
                if (!currentProgressBar.isIndeterminate())
                    displayLoss(message, prog[0] == prog[1]); // epoch bar = indeterminate -> first epoch has not started (hard sample mining phase..)

            } else { //Epoch 00002: loss improved from 0.78463 to 0.54376, saving model to /data/test.h5
                m = epochEndPattern.matcher(message);
                if (m.find()) {
                    //setMessage(message);
                } else setMessage(message); // other message
            }
        }
        String lr = parseLearningRate(message);
        if (lr != null) lr = "LR: " + lr;
        String eps = parseEpsilon(message);
        if (eps != null) {
            if (lr != null) lr += " | ";
            else lr = "";
            lr += " Ɛ: " + eps;
        }
        if (lr != null) learningRateLabel.setText(lr);

        //step:
        //201/201 [==============================] - 89s 425ms/step - loss: 0.5438 - lr: 2.0000e-04
        //logger.debug("train progress: {}", message);
    }

    protected synchronized void displayTime(boolean isStep) {
        int currentEpoch = currentProgressBar.isIndeterminate() ? 0 : currentProgressBar.getValue();
        int maxEpoch = currentProgressBar.getMaximum();
        int currentStep = stepProgressBar.getValue();
        int maxStep = stepProgressBar.getMaximum();
        boolean firstEpoch = startEpoch <=0;
        if (firstEpoch) {
            startEpoch = currentEpoch;
            trainStartTime = System.currentTimeMillis();
            elapsedSteps = Double.NaN;
            stepDuration = Double.NaN;
        }
        if (!isStep) {
            if (firstEpoch) {
                lastEpochTime = System.currentTimeMillis();
            } else if (currentEpoch > 1) {
                long currentEpochTime = System.currentTimeMillis();
                double diff = currentEpochTime - lastEpochTime;
                if (Double.isNaN(epochDuration)) epochDuration = diff;
                else epochDuration += diff;
                lastEpochTime = currentEpochTime;
            }
        } else {
            if (Double.isNaN(elapsedSteps)) elapsedSteps = 0;
            ++elapsedSteps;
            if (currentStep <= 1) lastStepTime = System.currentTimeMillis();
            else {
                long currentStepTime = System.currentTimeMillis();
                double diff = currentStepTime - lastStepTime;
                if (Double.isNaN(stepDuration)) stepDuration = diff;
                else stepDuration += diff;
                lastStepTime = currentStepTime;
            }
        }
        String stepTime, epochTime, trainingTime;
        if (!Double.isNaN(stepDuration) && !Double.isNaN(elapsedSteps)) {
            double avgTimeMS = stepDuration / elapsedSteps;
            stepTime = Utils.formatDuration((long) avgTimeMS) + "/step";
        } else {
            stepTime = "     /step";
        }
        if (currentEpoch >= 1 && !currentProgressBar.isIndeterminate() && (!Double.isNaN(epochDuration) || (!Double.isNaN(stepDuration) && !Double.isNaN(elapsedSteps)))) {
            double avgEpochTimeMS = Double.isNaN(epochDuration) ? (stepDuration / elapsedSteps) * maxStep : epochDuration / (currentEpoch - startEpoch);
            long avgEpochTimeMSL = (long) avgEpochTimeMS;
            long elapsedEpoch = System.currentTimeMillis() - lastEpochTime;
            long elapsedTraining = System.currentTimeMillis() - trainStartTime;
            long totalTraining = (long) (avgEpochTimeMS * maxEpoch);
            epochTime = Utils.formatDuration(elapsedEpoch) + " / " + Utils.formatDuration(avgEpochTimeMSL);
            trainingTime = Utils.formatDuration(elapsedTraining) + " / " + Utils.formatDuration(totalTraining);
        } else {
            epochTime = "      /      ";
            trainingTime = "      /      ";
        }
        timeLabel.setText(stepTime + " | Epoch: " + epochTime + " | Total: " + trainingTime);
    }

    protected void parseTestDataAugProgress(String message) {
        if (message == null || message.isEmpty()) return;
        Matcher m = stepProgressPattern.matcher(message);
        if (m.find()) {
            int[] prog = parseProgress(message);
            setProgress(stepProgressBar, prog[0], prog[1]);
        } else {
            setMessage(message);
        }
    }

    protected void parseBuildProgress(String message) {
        int[] prog = DockerGateway.parseBuildProgress(message);
        if (prog != null) {
            if (currentProgressBar.getMaximum() != prog[1]) currentProgressBar.setMaximum(prog[1]);
            setProgress(prog[0]);
        }
    }

    String[] ignoreError = new String[]{"Skipping loop optimization for Merge node with control input", "WARNING: All log messages before absl::InitializeLog() is called are written to STDERR", "WARNING:tensorflow:Skipping full serialization of TF-Keras","WARNING:tensorflow:Skipping full serialization of Keras layer", "Type inference failed", "Skipping the delay kernel, measurement accuracy will be reduced", "Matplotlib created a temporary cache directory", "TransposeNHWCToNCHW-LayoutOptimizer", "XLA will be used", "disabling MLIR crash reproducer", "Compiled cluster using XLA", "oneDNN custom operations are on", "Attempting to register factory for plugin cuBLAS when one has already been registered", "TensorFloat-32 will be used for the matrix multiplication", "successful NUMA node", "TensorFlow binary is optimized", "Loaded cuDNN version", "could not open file to read NUMA", "`on_train_batch_end` is slow compared", "rebuild TensorFlow with the appropriate compiler flags", "Sets are not currently considered sequences", "Input with unsupported characters which will be renamed to input in the SavedModel", "Found untraced functions such as"};
    String[] isInfo = new String[]{"Created device"};

    protected void printError(String message) {
        if (message == null || message.isEmpty()) return;
        if (message.contains("ERROR: Script requirements not met") || message.contains("unrecognized arguments: --min_script_version")) {
            logger.debug(message);
            setMessage("Image is out-of-date and will be updated.");
            needUpdate = true;
            return;
        }
        for (String ignore : ignoreError) if (message.contains(ignore)) return;
        setMessage(message);
        for (String info : isInfo) {
            if (message.contains(info)) {
                logger.info("{}", message);
                return;
            }
        }
        logger.error("{}", message);
    }

    protected void updateExtractDatasetConfiguration() {
        Experiment currentXP = GUI.getDBConnection() == null ? null : GUI.getDBConnection().getExperiment();
        if (!trainerParameter.isOnePluginSet() || currentXP == null) {
            extractConfig = null;
            extractDatasetConfigurationJSP.setViewportView(null);
            updateExtractDisplay();
        } else {
            logger.debug("creating extract config with experiment = {}, trainer type: {}", currentXP == null ? "false" : "true", trainerParameter.getSelectedPluginClass());
            GroupParameter grp = new GroupParameter("Configuration", trainerParameter.instantiatePlugin().getDatasetExtractionParameters());
            grp.setParent(currentXP);
            if (extractConfig != null) extractConfig.unRegister();
            extractConfig = new ConfigurationTreeGenerator(currentXP, grp, v -> updateExtractDisplay(), (s, l) -> {
            }, s -> {
            }, null, null).rootVisible(false);
            extractConfig.expandAll();
            extractDatasetConfigurationJSP.setViewportView(extractConfig.getTree());
            loadExtractConfig();
        }
    }

    protected void updateDockerOptions() {
        GroupParameter grp = new GroupParameter("DockerOptions", containerParameter);
        dockerOptions = new ConfigurationTreeGenerator(null, grp, null, (s, l) -> {
        }, s -> {
        }, null, null).rootVisible(false);
        dockerOptionsRef = new ConfigurationTreeGenerator(null, grp.duplicate(), null, (s, l) -> {
        }, s -> {
        }, null, null).rootVisible(false);
        dockerOptions.setCompareTree(dockerOptionsRef.getTree(), false);
        dockerOptions.expandAll();
        dockerOptionJSP.setViewportView(dockerOptions.getTree());
    }

    protected void setWorkingDirectory() {
        workingDirPanel.setWorkingDirectory();
    }

    protected void setConfigurationFile(boolean loadJavaConf, boolean loadextractConf, boolean loadDockerConf) throws IOException {
        if (workingDirPanel.getCurrentWorkingDirectory() == null)
            throw new RuntimeException("Working Directory is not set");
        closeFiles();
        boolean lock = !Utils.isWindows();
        pythonConfig = new FileIO.TextFile(Paths.get(workingDirPanel.getCurrentWorkingDirectory(), "training_configuration.json").toString(), true, lock);
        pythonConfigTest = new FileIO.TextFile(Paths.get(workingDirPanel.getCurrentWorkingDirectory(), "test_configuration.json").toString(), true, lock);
        Path jConfigPath = Paths.get(workingDirPanel.getCurrentWorkingDirectory(), "training_jconfiguration.json");
        boolean canLoad = jConfigPath.toFile().isFile();
        javaConfig = new FileIO.TextFile(jConfigPath.toString(), true, lock);
        Path jExtractConfigPath = Paths.get(workingDirPanel.getCurrentWorkingDirectory(), "extract_jconfiguration.json");
        javaExtractConfig = new FileIO.TextFile(jExtractConfigPath.toString(), true, lock);
        Path dockerConfigPath = Paths.get(workingDirPanel.getCurrentWorkingDirectory(), "docker_options.json");
        dockerConfig = new FileIO.TextFile(dockerConfigPath.toString(), true, lock);
        if (loadJavaConf && canLoad) loadConfigFile(true, true, javaConfig);
        if (loadextractConf) loadExtractConfig();
        if (loadDockerConf) loadDockerConfigFile(false);
    }

    protected void loadConfigFile(boolean ref, boolean displayed, FileIO.TextFile javaConfig) {
        if (javaConfig == null) throw new RuntimeException("Load file first");
        String configS = javaConfig.read();
        logger.debug("loaded config locked: {} file = {} -> {}", javaConfig.locked(), javaConfig.getFile().toString(), javaConfig.readLines());
        if (!configS.isEmpty()) {
            JSONObject config = null;
            try {
                config = JSONUtils.parse(configS);
            } catch (ParseException e) {
                setMessage("Error parsing java configuration file:" + e.toString() + " content: " + configS);
                return;
            }
            if (ref) trainerParameterRef.initFromJSONEntry(config);
            if (displayed) {
                trainerParameter.initFromJSONEntry(config);
                this.config.expandAll(1);
                updateExtractDatasetConfiguration();
            }
        }
    }

    protected DLTrainer getTrainerFromTrainingConfig() {
        FileIO.TextFile javaConfig = null;
        try {
            javaConfig = new FileIO.TextFile(getModelTrainConfigFile(), false, false);
        } catch (IOException e) {
            return null;
        }
        String configS = javaConfig.read();
        javaConfig.close();
        if (!configS.isEmpty()) {
            JSONObject config = null;
            try {
                config = JSONUtils.parse(configS);
            } catch (ParseException e) {
                return null;
            }
            PluginParameter<DLTrainer> pp = trainerParameter.duplicate();
            pp.initFromJSONEntry(config);
            return pp.instantiatePlugin();
        } else return null;
    }

    protected void loadDockerConfigFile(boolean refOnly) {
        String configDockerS = dockerConfig.read();
        if (!configDockerS.isEmpty()) {
            JSONAware dockerConf = null;
            try {
                dockerConf = JSONUtils.parseJSON(configDockerS);
                if (!refOnly) {
                    dockerOptions.getRoot().initFromJSONEntry(dockerConf);
                    dockerOptions.getTree().updateUI();
                }
                dockerOptionsRef.getRoot().initFromJSONEntry(dockerConf);
            } catch (ParseException e) {
                setMessage("Error parsing docker configuration file: " + e.toString() + " content: " + configDockerS);
                dockerConfig.clear();
            }
        }
    }

    protected void loadExtractConfig() {
        if (extractConfig != null) {
            List<String> exConfigS = javaExtractConfig.readLines();
            if (!exConfigS.isEmpty()) {
                try {
                    extractConfig.getRoot().initFromJSONEntry(new JSONParser().parse(exConfigS.get(0)));
                    extractConfig.expandAll(1);
                    if (exConfigS.size() > 1) { // second line is last extracted file name
                        datasetNameTextField.setText(exConfigS.get(1));
                    }
                } catch (Exception e) {
                    logger.error("error init extract config", e);
                }
            }
        }
    }

    /** @return training task of the task list for the model {@code model} of the current working directory, or null */
    protected bacmman.dl.training.TrainingTask getQueuedTrainingTask(String model) {
        if (!GUI.hasInstance() || model == null || workingDirPanel.getCurrentWorkingDirectory() == null) return null;
        Path wd = Paths.get(workingDirPanel.getCurrentWorkingDirectory()).toAbsolutePath().normalize();
        for (Task t : GUI.getInstance().getTaskList()) {
            if (!(t instanceof bacmman.dl.training.TrainingTask)) continue;
            bacmman.dl.training.TrainingTask tt = (bacmman.dl.training.TrainingTask) t;
            if (tt.getWorkDir() == null || !Paths.get(tt.getWorkDir()).toAbsolutePath().normalize().equals(wd)) continue;
            if (model.equals(tt.getModel())) return tt;
        }
        return null;
    }

    protected String getModelTrainConfigFile() {
        return getSavedModelPath().toString() + ".training_jconfiguration.json";
    }

    protected List<Pair<String, Path>> listModelTrainingConfigFile() {
        try {
            return Files.list(Paths.get(workingDirPanel.getWorkingDirectory()))
                    .filter(p -> p.getFileName().toString().endsWith(".training_jconfiguration.json"))
                    .map(p -> new Pair<>(p.getFileName().toString().replace(".training_jconfiguration.json", ""), p))
                    .sorted(Comparator.comparing(p -> p.key))
                    .collect(Collectors.toList());
        } catch (IOException e) {
            return Collections.emptyList();
        }
    }

    protected void writeModelTrainConfigFile() {
        FileIO.TextFile configFile = null;
        try {
            boolean lock = !Utils.isWindows();
            configFile = new FileIO.TextFile(getModelTrainConfigFile(), true, lock);
            JSONObject config = trainerParameter.toJSONEntry();
            configFile.write(config.toJSONString(), false);
            configFile.close();
        } catch (IOException e) {
            logger.error("Error writing model config file", e);
            Core.userLog("Could not write model train config file " + e.getMessage());
        }
    }

    protected void writeConfigFile(boolean javaTrain, boolean pythonTrain, boolean pythonTest, boolean extract) {
        if (javaConfig == null) throw new RuntimeException("Load file first");
        if (!trainerParameter.isOnePluginSet()) throw new RuntimeException("Set trainer first");
        if (javaTrain) {
            JSONObject config = trainerParameter.toJSONEntry();
            javaConfig.write(config.toJSONString(), false);
            try {
                config = JSONUtils.parse(javaConfig.read());
                trainerParameterRef.initFromJSONEntry(config);
            } catch (ParseException e) {
                setMessage("Error writing java configuration: " + e.toString() + "content: " + javaConfig.read());
            }
        }
        if (javaTrain || pythonTrain) { // docker options
            JSONAware dockerConf = (JSONAware) dockerOptions.getRoot().toJSONEntry();
            dockerConfig.write(dockerConf.toJSONString(), false);
            try {
                dockerConf = JSONUtils.parseJSON(dockerConfig.read());
                dockerOptions.getRoot().initFromJSONEntry(dockerConf);
                dockerOptionsRef.getRoot().initFromJSONEntry(dockerConf);
            } catch (ParseException e) {
                setMessage("Error writing docker options: " + e.toString() + " content: " + dockerConfig.read());
            }
        }
        if (pythonTrain) {
            DLTrainer trainer = trainerParameter.instantiatePlugin();
            fixDirectories(trainer);
            pythonConfig.write(JSONUtils.toJSONString(trainer.getConfiguration().getPythonConfiguration()), false);
        }
        if (pythonTest) {
            DLTrainer trainer = trainerParameter.instantiatePlugin();
            fixDirectories(trainer);
            pythonConfigTest.write(JSONUtils.toJSONString(trainer.getConfiguration().getPythonConfiguration()), false);
        }
        if (extract) {
            if (extractConfig != null && extractConfig.getRoot().isValid()) {
                javaExtractConfig.write(JSONUtils.toJSONString(extractConfig.getRoot().toJSONEntry()), false);
                String extractName = datasetNameTextField.getText();
                if (!extractName.isEmpty()) javaExtractConfig.write(extractName, true);
            }
        }
    }

    protected void updateDisplayRelatedToWorkingDir() {
        workingDirPanel.updateDisplayRelatedToWorkingDir();
        RunFile attachable = runner == null ? getAttachableRun() : null;
        if (attachable != null) setMessage("A " + attachable.kind + " run started from this working directory may still be running" + (attachable.host != null ? " on " + attachable.host : "") + ": right-click on Start > Attach to follow it");
        updateExtractDisplay();
        updateTrainingDisplay();

    }

    protected void updateExtractDisplay() {
        boolean enable = workingDirPanel.getCurrentWorkingDirectory() != null;
        String name = datasetNameTextField.getText();
        if (enable && name.isEmpty()) enable = false;
        if (enable && (extractConfig == null || !extractConfig.getRoot().isValid())) enable = false;
        extractButton.setEnabled(enable);
        computeMetricsButton.setEnabled(enable && startTrainingButton.isEnabled() && DLTrainer.ComputeMetrics.class.isAssignableFrom(trainerParameter.getSelectedPluginClass()));
        datasetNameTextField.setForeground(containsIllegalCharacters(name) ? Color.red : textFG);
    }

    protected void updateTrainingDisplay() {
        updateTrainingDisplay(config != null && config.getRoot().isValid());
    }

    protected void updateTrainingDisplay(boolean configIsValid) {
        boolean enable = configIsValid && workingDirPanel.getCurrentWorkingDirectory() != null;
        boolean dataset = hasDataset(); // the configuration can be valid without dataset (human-in-the-loop training only)
        startTrainingButton.setEnabled(enable && dataset && runner == null); // a disabled button still receives right-clicks: human-in-the-loop training can be started without dataset
        startTrainingButton.setToolTipText(enable && !dataset ? "Training requires a dataset in the Dataset List. Right-click: human-in-the-loop training (no dataset needed)" : null);
        computeMetricsButton.setEnabled(enable && dataset && runner == null && extractButton.isEnabled() && DLTrainer.ComputeMetrics.class.isAssignableFrom(trainerParameter.getSelectedPluginClass()));
        testAugButton.setEnabled(enable && dataset && runner == null);
        //taskButton.setEnabled(enable && runner == null);
        stopTrainingButton.setEnabled(runner != null);
        boolean saveModelEnable = enable && runner == null;
        if (saveModelEnable) {
            File savedWeight = getSavedWeightFile();
            saveModelEnable = savedWeight != null && savedWeight.isFile();
        }
        saveModelButton.setEnabled(saveModelEnable);
        boolean uploadModelEnable = enable;
        if (enable) {
            File savedWeight = getSavedModelPath();
            uploadModelEnable = savedWeight != null && savedWeight.isDirectory();
        }
        uploadModelButton.setEnabled(uploadModelEnable);
        boolean moveDirIsValid = getMoveModelDestinationDir().isDirectory();
        modelDestinationTextField.setForeground(moveDirIsValid ? textFG : Color.red.darker());
        moveModelButton.setEnabled(uploadModelEnable && moveDirIsValid);
    }

    /**
     * @return whether the dataset list of the displayed configuration contains at least one activated dataset (required for all commands except human-in-the-loop training)
     */
    protected boolean hasDataset() {
        if (!trainerParameter.isOnePluginSet()) return false;
        for (Parameter p : trainerParameter.getParameters()) {
            if (p instanceof SimpleListParameter && p.getName().equals("Dataset List")) return !((SimpleListParameter<?>)p).getActivatedChildren().isEmpty();
        }
        return true;
    }

    protected TrainingConfigurationParameter.TrainingParameter getTrainingParameter() {
        return ParameterUtils.getParameter(TrainingConfigurationParameter.TrainingParameter.class, trainerParameter.getParameters(), null);
    }

    protected File getMoveModelDestinationDir() {
        return new File(modelDestinationTextField.getText());
    }

    protected File getSavedWeightFile() {
        String rel = getSavedWeightRelativePath();
        if (rel == null) return null;
        File res = Paths.get(workingDirPanel.getCurrentWorkingDirectory(), rel).toFile();
        //logger.debug("saved w file: {} exists: {}", res, res.isFile());
        if (res.isFile()) return res;
        // extension may be missing -> search
        File[] allFiles = res.getParentFile().listFiles();
        //logger.debug("looking for saved weight @ {} within {}", res.getParentFile(), allFiles);
        if (allFiles == null) return null;
        for (File f : allFiles) {
            if (f.isFile() && f.getName().startsWith(res.getName())) return f;
        }
        return null;
    }

    protected String getSavedWeightRelativePath() {
        if (!trainerParameter.isOnePluginSet()) return null;
        return getTrainingParameter().getModelWeightFileName();
    }

    protected File getSavedModelPath() {
        if (!trainerParameter.isOnePluginSet() || workingDirPanel.getCurrentWorkingDirectory() == null) return null;
        String relPath = getTrainingParameter().getModelName();
        return Paths.get(workingDirPanel.getCurrentWorkingDirectory(), relPath).toFile();
    }

    public JPanel getMainPanel() {
        return mainPanel;
    }

    public TrainingWindow setParent(Frame parent) {
        this.parent = parent;
        return this;
    }

    public void focusGained() {
        Experiment currentXP = GUI.getDBConnection() == null ? null : GUI.getDBConnection().getExperiment();
        if (extractConfig != null && currentXP != null) { // xp may have changed
            if (extractConfig.getExperiment() == null || !extractConfig.getExperiment().equals(currentXP)) {
                extractConfig.unRegister();
                extractConfig.setExperiment(currentXP);
                extractConfig.getRoot().setParent(currentXP);
                logger.debug("xp changed, setting new xp to extract module");
            }
            extractConfig.getTree().updateUI();
            updateExtractDisplay();
        } else updateExtractDatasetConfiguration();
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
        mainPanel.setLayout(new GridLayoutManager(1, 1, new Insets(0, 0, 0, 0), -1, -1));
        final JSplitPane splitPane1 = new JSplitPane();
        splitPane1.setContinuousLayout(true);
        splitPane1.setDividerLocation(400);
        splitPane1.setLastDividerLocation(400);
        splitPane1.setResizeWeight(1.0);
        mainPanel.add(splitPane1, new GridConstraints(0, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_WANT_GROW, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_WANT_GROW, null, null, null, 0, false));
        configurationPanel = new JPanel();
        configurationPanel.setLayout(new GridLayoutManager(1, 1, new Insets(0, 0, 0, 0), -1, -1));
        splitPane1.setLeftComponent(configurationPanel);
        configurationPanel.setBorder(BorderFactory.createTitledBorder(null, "Configuration", TitledBorder.DEFAULT_JUSTIFICATION, TitledBorder.DEFAULT_POSITION, null, null));
        configurationJSP = new JScrollPane();
        configurationPanel.add(configurationJSP, new GridConstraints(0, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_WANT_GROW, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_WANT_GROW, new Dimension(200, -1), new Dimension(400, -1), null, 0, false));
        actionPanel = new JPanel();
        actionPanel.setLayout(new GridLayoutManager(3, 1, new Insets(0, 0, 0, 0), -1, -1));
        actionPanel.setMaximumSize(new Dimension(600, 2147483647));
        splitPane1.setRightComponent(actionPanel);
        actionPanel.add(directoryPanel, new GridConstraints(0, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, 1, null, null, null, 0, false));
        datasetPanel = new JPanel();
        datasetPanel.setLayout(new GridLayoutManager(2, 3, new Insets(0, 0, 0, 0), -1, -1));
        actionPanel.add(datasetPanel, new GridConstraints(1, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, null, null, null, 0, false));
        datasetPanel.setBorder(BorderFactory.createTitledBorder(null, "Extract Dataset", TitledBorder.DEFAULT_JUSTIFICATION, TitledBorder.DEFAULT_POSITION, null, null));
        extractDSNamePanel = new JPanel();
        extractDSNamePanel.setLayout(new GridLayoutManager(1, 1, new Insets(0, 0, 0, 0), -1, -1));
        datasetPanel.add(extractDSNamePanel, new GridConstraints(1, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, null, null, null, 0, false));
        extractDSNamePanel.setBorder(BorderFactory.createTitledBorder(null, "File Name", TitledBorder.DEFAULT_JUSTIFICATION, TitledBorder.DEFAULT_POSITION, null, null));
        datasetNameTextField = new JTextField();
        datasetNameTextField.setToolTipText("Name of the extracted dataset file");
        extractDSNamePanel.add(datasetNameTextField, new GridConstraints(0, 0, 1, 1, GridConstraints.ANCHOR_WEST, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_WANT_GROW, GridConstraints.SIZEPOLICY_FIXED, null, new Dimension(150, -1), null, 0, false));
        extractDatasetConfigurationJSP = new JScrollPane();
        datasetPanel.add(extractDatasetConfigurationJSP, new GridConstraints(0, 0, 1, 3, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_WANT_GROW, new Dimension(-1, 70), new Dimension(-1, 90), null, 0, false));
        final JPanel panel1 = new JPanel();
        panel1.setLayout(new GridLayoutManager(2, 1, new Insets(0, 0, 0, 0), -1, -1));
        datasetPanel.add(panel1, new GridConstraints(1, 1, 1, 2, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, null, null, null, 0, false));
        extractButton = new JButton();
        extractButton.setText("Extract");
        panel1.add(extractButton, new GridConstraints(0, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        computeMetricsButton = new JButton();
        computeMetricsButton.setText("Compute Hard Samples");
        computeMetricsButton.setToolTipText("Compute metrics on all samples of the current dataset (defined in the Extract Dataset Panel), stores them as measurements and generates selection of the hardest samples (with lowest metrics values). Use this command to inspect samples that are not well processed by the current model. It is critical to curate hardest samples when using Hard Sample Mining during training. This option is only available on methods that can compute metrics. Dataset to be extracted must contain only one Selection, and all samples must have same size");
        panel1.add(computeMetricsButton, new GridConstraints(1, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        trainingPanel = new JPanel();
        trainingPanel.setLayout(new GridLayoutManager(6, 2, new Insets(0, 0, 0, 0), -1, -1));
        actionPanel.add(trainingPanel, new GridConstraints(2, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, 1, null, null, null, 0, false));
        trainingPanel.setBorder(BorderFactory.createTitledBorder(null, "Training", TitledBorder.DEFAULT_JUSTIFICATION, TitledBorder.DEFAULT_POSITION, null, null));
        trainingCommandPanel = new JPanel();
        trainingCommandPanel.setLayout(new GridLayoutManager(2, 3, new Insets(0, 0, 0, 0), -1, -1));
        trainingPanel.add(trainingCommandPanel, new GridConstraints(0, 0, 1, 2, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, null, null, null, 0, false));
        startTrainingButton = new JButton();
        startTrainingButton.setText("Start");
        trainingCommandPanel.add(startTrainingButton, new GridConstraints(0, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        stopTrainingButton = new JButton();
        stopTrainingButton.setText("Stop");
        trainingCommandPanel.add(stopTrainingButton, new GridConstraints(0, 1, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        saveModelButton = new JButton();
        saveModelButton.setText("Save Model");
        trainingCommandPanel.add(saveModelButton, new GridConstraints(1, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        uploadModelButton = new JButton();
        uploadModelButton.setText("Export To Library");
        trainingCommandPanel.add(uploadModelButton, new GridConstraints(1, 1, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        testAugButton = new JButton();
        testAugButton.setText("Test Data Aug");
        testAugButton.setToolTipText("Generates samples of augmented images");
        trainingCommandPanel.add(testAugButton, new GridConstraints(1, 2, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        plotButton = new JButton();
        plotButton.setText("Plot");
        trainingCommandPanel.add(plotButton, new GridConstraints(0, 2, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        final JPanel panel2 = new JPanel();
        panel2.setLayout(new GridLayoutManager(1, 2, new Insets(0, 0, 0, 0), -1, -1));
        trainingPanel.add(panel2, new GridConstraints(1, 0, 1, 2, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, null, null, null, 0, false));
        final JPanel panel3 = new JPanel();
        panel3.setLayout(new GridLayoutManager(2, 1, new Insets(0, 0, 0, 0), -1, -1));
        panel2.add(panel3, new GridConstraints(0, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, 1, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, null, null, null, 0, false));
        epochLabel = new JLabel();
        epochLabel.setText("Epoch:");
        panel3.add(epochLabel, new GridConstraints(0, 0, 1, 1, GridConstraints.ANCHOR_WEST, GridConstraints.FILL_NONE, GridConstraints.SIZEPOLICY_FIXED, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        stepLabel = new JLabel();
        stepLabel.setText("Step:");
        panel3.add(stepLabel, new GridConstraints(1, 0, 1, 1, GridConstraints.ANCHOR_WEST, GridConstraints.FILL_NONE, GridConstraints.SIZEPOLICY_FIXED, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        final JPanel panel4 = new JPanel();
        panel4.setLayout(new GridLayoutManager(2, 1, new Insets(0, 0, 0, 0), -1, -1));
        panel2.add(panel4, new GridConstraints(0, 1, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, null, null, null, 0, false));
        trainingProgressBar = new JProgressBar();
        trainingProgressBar.setStringPainted(true);
        panel4.add(trainingProgressBar, new GridConstraints(0, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_WANT_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        stepProgressBar = new JProgressBar();
        stepProgressBar.setStringPainted(true);
        panel4.add(stepProgressBar, new GridConstraints(1, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_WANT_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        lossJLabel = new JLabel();
        lossJLabel.setText("                                                                   ");
        trainingPanel.add(lossJLabel, new GridConstraints(2, 0, 1, 1, GridConstraints.ANCHOR_WEST, GridConstraints.FILL_NONE, GridConstraints.SIZEPOLICY_FIXED, GridConstraints.SIZEPOLICY_FIXED, new Dimension(70, 20), null, null, 0, false));
        final JPanel panel5 = new JPanel();
        panel5.setLayout(new GridLayoutManager(1, 2, new Insets(0, 0, 0, 0), -1, -1));
        trainingPanel.add(panel5, new GridConstraints(4, 0, 1, 2, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, null, null, null, 0, false));
        modelDestinationTextField = new JTextField();
        panel5.add(modelDestinationTextField, new GridConstraints(0, 0, 1, 1, GridConstraints.ANCHOR_WEST, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_WANT_GROW, GridConstraints.SIZEPOLICY_FIXED, null, new Dimension(150, -1), null, 0, false));
        moveModelButton = new JButton();
        moveModelButton.setText("Move Model");
        panel5.add(moveModelButton, new GridConstraints(0, 1, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_HORIZONTAL, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_FIXED, null, null, null, 0, false));
        timeLabel = new JLabel();
        timeLabel.setText("                                                                                   ");
        trainingPanel.add(timeLabel, new GridConstraints(3, 0, 1, 2, GridConstraints.ANCHOR_WEST, GridConstraints.FILL_NONE, GridConstraints.SIZEPOLICY_FIXED, GridConstraints.SIZEPOLICY_FIXED, new Dimension(-1, 20), null, null, 0, false));
        learningRateLabel = new JLabel();
        learningRateLabel.setText("                          ");
        trainingPanel.add(learningRateLabel, new GridConstraints(2, 1, 1, 1, GridConstraints.ANCHOR_WEST, GridConstraints.FILL_NONE, GridConstraints.SIZEPOLICY_FIXED, GridConstraints.SIZEPOLICY_FIXED, new Dimension(-1, 20), null, null, 0, false));
        dockerOptionPanel = new JPanel();
        dockerOptionPanel.setLayout(new GridLayoutManager(1, 1, new Insets(0, 0, 0, 0), -1, -1));
        trainingPanel.add(dockerOptionPanel, new GridConstraints(5, 0, 1, 2, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_CAN_GROW, null, null, null, 0, false));
        dockerOptionPanel.setBorder(BorderFactory.createTitledBorder(null, "Container", TitledBorder.DEFAULT_JUSTIFICATION, TitledBorder.DEFAULT_POSITION, null, null));
        dockerOptionJSP = new JScrollPane();
        dockerOptionPanel.add(dockerOptionJSP, new GridConstraints(0, 0, 1, 1, GridConstraints.ANCHOR_CENTER, GridConstraints.FILL_BOTH, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_WANT_GROW, GridConstraints.SIZEPOLICY_CAN_SHRINK | GridConstraints.SIZEPOLICY_WANT_GROW, new Dimension(-1, 40), new Dimension(-1, 70), null, 0, false));
    }

    /**
     * @noinspection ALL
     */
    public JComponent $$$getRootComponent$$$() {
        return mainPanel;
    }

    private void createUIComponents() {
        directoryPanel = new CollapsiblePanel("Working Directory", workingDirPanel.getPanel());
    }

    private class Dial extends JDialog {
        Dial(JFrame parent, String title) {
            super(parent, title, false);
            getContentPane().add(mainPanel);
            getContentPane().setFocusTraversalPolicy(new LayoutFocusTraversalPolicy());
            setDefaultCloseOperation(DISPOSE_ON_CLOSE);
            pack();
            addWindowListener(new WindowAdapter() {
                @Override
                public void windowClosing(WindowEvent evt) {
                    close();
                    dia = null;
                    logger.debug("Docker Training Window");
                }
            });
            addWindowFocusListener(new WindowFocusListener() {
                @Override
                public void windowGainedFocus(WindowEvent focusEvent) {
                    focusGained();
                }

                @Override
                public void windowLostFocus(WindowEvent focusEvent) {

                }
            });
        }

    }

    public static void main(String[] args) {
        Core.getCore();
        TrainingWindow win = new TrainingWindow(Core.getCore().getDockerGateway(), null);
        win.display(null);
    }

    public void display(JFrame parent) {
        dia = new Dial(parent, "DL Model Trainer");
        dia.setVisible(true);
    }

    protected void closeFiles() {
        if (javaConfig != null) {
            if (javaConfig.isEmpty()) javaConfig.delete();
            else javaConfig.close();
            javaConfig = null;
        }
        if (javaExtractConfig != null) {
            if (javaExtractConfig.isEmpty()) javaExtractConfig.delete();
            else javaExtractConfig.close();
            javaExtractConfig = null;
        }
        if (dockerConfig != null) {
            if (dockerConfig.isEmpty()) dockerConfig.delete();
            else dockerConfig.close();
            dockerConfig = null;
        }
        if (pythonConfig != null) {
            if (pythonConfig.isEmpty()) pythonConfig.delete();
            else pythonConfig.close();
            pythonConfig = null;
        }
        if (pythonConfigTest != null) {
            if (pythonConfigTest.isEmpty()) pythonConfigTest.delete();
            else pythonConfigTest.close();
            pythonConfigTest = null;
        }
    }

    /**
     * If a run is in progress, asks whether it should keep running (BACMMAN can attach to it later) or be stopped
     * @return false if closing is cancelled
     */
    public boolean confirmClose() {
        if (currentRun == null && currentContainer == null) return true;
        String[] options = currentRun != null ? new String[]{"Keep running", "Stop it", "Cancel"} : new String[]{"Stop it", "Cancel"};
        String message = currentRun != null ? "Training is in progress" + (currentHost != null ? " on " + currentHost : "") + ".\nKeep running: it continues without BACMMAN; to follow it again, open this working directory in the Training tab, then right-click on Start > Attach.\nStop it: it is stopped now." : "A task is in progress (e.g. building the environment): it will be stopped.";
        int choice = JOptionPane.showOptionDialog(parent, message, "Close", JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE, null, options, options[0]);
        String c = choice < 0 ? "Cancel" : options[choice];
        if (c.equals("Cancel")) return false;
        if (c.equals("Keep running")) {
            detachRun();
            if (runner != null) runner.cancelSilently();
            runner = null;
        } else stopRunner();
        return true;
    }

    public boolean close() {
        if (!confirmClose()) return false;
        closeFiles();
        if (extractConfig != null) extractConfig.unRegister();
        if (dia != null) dia.dispose();
        if (runner != null) runner.cancelSilently();
        if (currentContainer != null) {
            currentContainer.stop();
            currentContainer = null;
        }
        bacmman.core.remote.RemoteDocker.closeAll(); // ssh connections to docker daemons of remote hosts
        return true;
    }

    // helper methods
    private static final char[] ILLEGAL_CHARACTERS = {'/', '\n', '\r', '\t', '\0', '\f', '`', '?', '*', '\\', '<', '>', '|', '\"', ':', ';', ',', ' ', '-'};

    public static boolean containsIllegalCharacters(String s) {
        if (s.isEmpty()) return false;
        for (char c : s.toCharArray()) if (isIllegalChar(c)) return true;
        return false;
    }

    public static boolean isIllegalChar(char c) {
        for (int i = 0; i < ILLEGAL_CHARACTERS.length; i++) {
            if (c == ILLEGAL_CHARACTERS[i])
                return true;
        }
        return false;
    }

    static DocumentListener getDocumentListener(Runnable function) {
        return new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                function.run();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                function.run();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                function.run();
            }
        };
    }

    protected void runLater(Runnable action) {
        runner = new DefaultWorker(i -> {
            setRunning(true);
            action.run();
            return "";
        }, 1, null)
                .appendEndOfWork(() -> runner = null)
                .appendEndOfWork(() -> setRunning(false));
        runner.execute();
    }

    public static String pythonToJavaDouble(String s) {
        if (s.equalsIgnoreCase("nan")) return "Nan";
        else if (s.toLowerCase().contains("inf")) {
            if (s.contains("-")) return "-Infinity";
            else return "Infinity";
        } else return s;
    }
}
