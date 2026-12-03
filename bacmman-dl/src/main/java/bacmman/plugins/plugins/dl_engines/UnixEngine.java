package bacmman.plugins.plugins.dl_engines;

import bacmman.configuration.parameters.*;
import bacmman.core.Core;
import bacmman.core.ProgressCallback;
import bacmman.dl.ServerPrediction;
import bacmman.dl.unix.UnixInstallation;
import bacmman.dl.unix.UnixPredictionServer;
import bacmman.github.gist.DLModelMetadata;
import bacmman.image.Image;
import bacmman.plugins.DLEngine;
import bacmman.plugins.Hint;
import bacmman.plugins.PlatformSpecific;
import bacmman.plugins.PluginWithActions;
import bacmman.ui.PropertyUtils;
import bacmman.utils.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Deep learning engine for Linux and macOS: predictions run with TensorFlow (python) in a local python environment,
 * without Docker. The environment (one per TensorFlow version, see {@link UnixInstallation}) is installed automatically at
 * first use, without administrator rights. On Linux, TensorFlow comes with its CUDA libraries, only the NVIDIA driver is
 * needed to run on the GPU. On macOS with Apple silicon, TensorFlow runs on the GPU through the tensorflow-metal plugin
 * (only TensorFlow versions with a compatible tensorflow-metal release are allowed).
 * The model is loaded through its "serving_default" signature, as with TF2Engine (same input / output names and order).
 * Images are streamed to the python process through a pipe, and the next batch is sent while the previous one is processed.
 * The python process runs in its own process group, which is terminated when the engine is closed (releasing the GPU memory).
 */
@PlatformSpecific({PlatformSpecific.OS.LINUX, PlatformSpecific.OS.MAC})
public class UnixEngine implements DLEngine, Hint, DLMetadataConfigurable, PluginWithActions {
    private static final Logger logger = LoggerFactory.getLogger(UnixEngine.class);
    public static final String DEFAULT_TENSORFLOW_VERSION = UnixInstallation.defaultVersion(WSLEngine.DEFAULT_TENSORFLOW_VERSION);
    // environments verified during this session: root/version
    static final Set<String> VERIFIED = ConcurrentHashMap.newKeySet();
    // installations that failed during this session: root/version -> error (not retried automatically)
    static final Map<String, String> FAILED = new ConcurrentHashMap<>();
    static final Object INSTALL_LOCK = new Object();

    MLModelFileParameter modelFile = new MLModelFileParameter("Model").setValidDirectory(MLModelFileParameter.containsTensorflowModel).setEmphasized(true).setHint("Select the folder containing the saved model");
    FileChooser environmentDirectory = new FileChooser("Installation Folder", FileChooser.FileChooserOption.DIRECTORIES_ONLY, true).setRelativePath(false).mustExist(false).setProposedPaths(UnixEngine::installationFolders).setHint("Folder where BACMMAN installs TensorFlow (the software that runs neural networks) for this engine. It needs several GB of free space (about 3 GB per TensorFlow version).<br/>" +
            "Leave empty to use the folder used last time on this computer, or, the first time, the default folder: " + UnixInstallation.DEFAULT_ROOT + "<br/>" +
            "BACMMAN records all the folders used on this computer: they are proposed in the right-click menu of this parameter, the most recently used first.<br/>" +
            "Choose a folder on a disk with more free space if needed: TensorFlow is installed there at next use, and this folder becomes the one used by default on this computer. Choosing a folder where TensorFlow is already installed re-uses that installation. Deleting the folder removes everything that was installed (it is re-installed automatically if needed).<br/>" +
            "As the folder is specific to a computer, it is better to leave this parameter empty in configurations that are shared or used on several computers.<br/>" +
            "Technical: one python virtual environment per TensorFlow version (sub-folders tensorflow-&lt;version&gt;), installed with uv, which also downloads python itself. The folders used are stored, most recent first, under the keys " + PropertyUtils.UNIX_ENGINE_DIR + "_0, _1... of BACMMAN's settings file.");
    TextParameter tensorflowVersion = new TextParameter("TensorFlow Version", DEFAULT_TENSORFLOW_VERSION, true, false).setHint("Version of TensorFlow, the software that runs the neural network. The default version is the one used by BACMMAN's other engines and suits most models.<br/>" +
            "A version that is not installed is installed automatically the first time it is used (several hundred MB to 3 GB downloaded, several minutes, done once). Several versions can be installed side by side. Right-click on the engine > Installation Status shows what is installed.<br/>" +
            "Changing the version rarely changes the results. Choose another version if the model cannot be loaded (e.g. a model saved with a more recent TensorFlow).<br/>" +
            "<b>Mac with an Apple processor (M1, M2, M3...)</b>: predictions run on the graphics processor (GPU), through Apple's plugin tensorflow-metal, which only works with some TensorFlow versions. Tested versions: " + String.join(", ", UnixInstallation.METAL_VERSIONS.keySet()) + ". " +
            "More recent versions can be chosen: they are kept only if a check, run after the installation, gives the same results on the GPU as on the CPU.<br/>" +
            "<b>Mac with an Intel processor</b>: predictions run on the processor (CPU), with versions up to " + UnixInstallation.MAC_INTEL_MAX_VERSION + ".<br/>" +
            "<b>Linux</b>: versions " + UnixInstallation.LINUX_MIN_VERSION + " and more recent (a model saved with an older version can be loaded by a more recent one; use DockerEngine if an older version is really needed).<br/>" +
            "Technical: on Linux, TensorFlow is installed with its CUDA libraries, so only the NVIDIA driver is needed to use the GPU; older versions are not supported because they do not install their CUDA libraries. The tested pairs of TensorFlow / tensorflow-metal versions are listed in the file unix/tensorflow-metal-versions.txt of BACMMAN (from Apple's table on the PyPI page of tensorflow-metal).")
            .addValidationFunction(t -> UnixInstallation.checkVersion(t.getValue()) == null);
    TextParameter visibleGPUList = new TextParameter("Visible GPU List", "-1", true, true).setEmphasized(true).setHint("Graphics processor(s) (GPU) used for predictions. Predictions are much faster on a GPU than on the processor (CPU).<br/>" +
            "Leave blank to run on the CPU (slower, but works without GPU). Set -1 to use the GPUs chosen in the Tensorflow options (Option menu).<br/>" +
            "Linux: comma-separated list of GPU numbers, in the order shown by the nvidia-smi command (e.g. 0, or 0,1).<br/>" +
            "Mac with an Apple processor: any value other than blank uses the GPU (-1 included).");
    FloatParameter initTimeout = new FloatParameter("Init TimeOut", 180).setHint("Maximum time (in s) to start the engine and load the model");
    FloatParameter processTimeout = new FloatParameter("Processing TimeOut", 480).setHint("Maximum time (in s) for the engine to process each batch");
    GroupParameter pythonParameters = new GroupParameter("Python Environment", environmentDirectory, tensorflowVersion, visibleGPUList, initTimeout, processTimeout);
    BoundedNumberParameter batchSize = new BoundedNumberParameter("Batch Size", 0, 0, 0, null).setEmphasized(true).setHint("Size of the mini batches. Reduce to limit out-of-memory errors, and optimize according to the device. Set 0 to process all samples at once (batches are limited to 1 GB of data)");
    ArrayNumberParameter flip = InputShapesParameter.getInputShapeParameter(false, true, new int[]{0, 0}, 1).setName("Average Flipped predictions").setHint("If 1 is set to an axis, flipped image will be predicted and averaged with original image. If 1 is set to X and Y axis, 3 flips are performed (X, Y and XY) which results in a 4-fold prediction number");
    EnumChoiceParameter<Z_AXIS> zAxis = new EnumChoiceParameter<>("Z-Axis", Z_AXIS.values(), Z_AXIS.BATCH)
            .setHint("Choose how to handle Z axis: <ul><li>Z_AXIS: treated as 3rd space dimension.</li><li>CHANNEL: Z axis will be considered as channel axis. In case the tensor has several channels, the channel defined in <em>Channel Index</em> parameter will be used</li><li>BATCH: tensor are treated as 2D images </li></ul>");
    BoundedNumberParameter channelIdx = new BoundedNumberParameter("Channel Index", 0, 0, 0, null).setHint("Channel Used when Z axis is transposed to channel axis");
    ConditionalParameter<Z_AXIS> zAxisCond = new ConditionalParameter<>(zAxis).setActionParameters(Z_AXIS.CHANNEL, channelIdx);
    BooleanParameter halfPrecision = new BooleanParameter("Half Precision", false).setEmphasized(true).setHint("Predictions are transferred and stored in float 16 precision: halves transfer time and memory usage");
    Parameter[] parameters = {modelFile, pythonParameters, batchSize, flip, zAxisCond, halfPrecision};

    // state
    UnixPredictionServer server;
    String[] inputNames, outputNames;

    @Override
    public int[] getGPUs() {
        return DLEngine.parseGPUList(getGPUListString());
    }

    String getGPUListString() {
        String list = visibleGPUList.getValue().trim();
        if (list.equals("-1")) {
            if (Utils.isMac()) return "0"; // single Metal device (the GPU list of the options is for CUDA GPUs)
            return Core.getCore().tfVisibleDeviceList == null ? "" : Core.getCore().tfVisibleDeviceList;
        }
        return list;
    }

    /**
     * @return the installation folder: the one chosen in the parameter, otherwise the last one used on this computer
     * (BACMMAN settings), otherwise the default one
     */
    String root() {
        String r = environmentDirectory.getFirstSelectedFilePath();
        if (r != null && !r.trim().isEmpty()) return r.trim();
        List<String> used = PropertyUtils.getStrings(PropertyUtils.UNIX_ENGINE_DIR);
        return used.isEmpty() ? UnixInstallation.DEFAULT_ROOT : used.get(0);
    }

    /**
     * @return installation folders used on this computer (BACMMAN settings), most recent first, followed by the
     * default folder if it is not among them
     */
    static List<String> installationFolders() {
        List<String> res = new ArrayList<>(PropertyUtils.getStrings(PropertyUtils.UNIX_ENGINE_DIR));
        if (!res.contains(UnixInstallation.DEFAULT_ROOT)) res.add(UnixInstallation.DEFAULT_ROOT);
        return res;
    }

    static void setVerified(String root, String version) {
        VERIFIED.add(root + "/" + version);
        List<String> used = PropertyUtils.getStrings(PropertyUtils.UNIX_ENGINE_DIR);
        if (used.isEmpty() || !used.get(0).equals(root)) PropertyUtils.addFirstStringToList(PropertyUtils.UNIX_ENGINE_DIR, root); // most recent first
    }

    String version() {
        return tensorflowVersion.getValue().trim();
    }

    @Override
    public synchronized void init() {
        if (server != null && server.isAlive() && inputNames != null) return;
        close();
        ensureInstallation();
        Core.userLog("Starting python prediction engine (TensorFlow " + version() + ")...");
        try {
            String modelPath = modelFile.getModelFile().getAbsolutePath();
            server = new UnixPredictionServer(UnixInstallation.getPythonLauncher(root(), version()), getGPUListString(), Core.getCore().tfSetAllowGrowth);
            ServerPrediction.LoadedModel m = ServerPrediction.loadModel(server, modelPath, initTimeout.getDoubleValue());
            inputNames = m.inputNames;
            outputNames = m.outputNames;
            logger.debug("Unix engine: model loaded. inputs: {} outputs: {} tensorflow: {} gpus: {}", inputNames, outputNames, m.header.get("tf_version"), m.header.get("gpus"));
        } catch (IOException | RuntimeException e) {
            close();
            logger.error("Error initializing Unix engine", e);
            Core.userLog("Unix engine: " + e.getMessage());
            throw e instanceof RuntimeException ? (RuntimeException) e : new RuntimeException(e);
        }
    }

    /**
     * Installs the environment of the required TensorFlow version if it is not installed, as DL models are downloaded
     * when they are missing. An installation that failed is not retried automatically during the session (use the
     * action "Check / Install Python Environment" to retry).
     */
    void ensureInstallation() {
        String root = root(), version = version();
        String versionError = UnixInstallation.checkVersion(version);
        if (versionError != null) throw new RuntimeException("Unix engine: " + versionError);
        String key = root + "/" + version;
        if (VERIFIED.contains(key)) return;
        synchronized (INSTALL_LOCK) { // engines can be initialized in parallel: only one installation at a time
            if (VERIFIED.contains(key)) return;
            if (UnixInstallation.isInstalled(root, version)) {
                setVerified(root, version);
                return;
            }
            if (UnixInstallation.isUntestedVersion(version)) Core.userLog("Unix engine: TensorFlow " + version + " has not been tested with the GPU of Apple processors: it is installed with the most recent tensorflow-metal plugin, and kept only if the GPU gives the same results as the CPU");
            String failure = FAILED.get(key);
            if (failure != null) throw new RuntimeException(failure + " (right-click on UnixEngine > Check / Install Python Environment to retry)");
            Core.userLog("Unix engine: installing TensorFlow " + version + " in " + UnixInstallation.getEnvironmentDirectory(root, version) + " (done once, about 3 GB downloaded, several minutes)");
            try {
                runInstaller(root, version, false);
            } catch (RuntimeException e) {
                FAILED.put(key, e.getMessage());
                throw e;
            }
        }
    }

    void runInstaller(String root, String version, boolean update) {
        String key = root + "/" + version;
        VERIFIED.remove(key);
        int code;
        try {
            code = UnixInstallation.runInstaller(root, version, update, Core::userLog);
        } catch (IOException e) {
            throw new RuntimeException("Unix engine: could not run the installer: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Unix engine: interrupted while installing", e);
        }
        if (code == 0 && UnixInstallation.isInstalled(root, version)) {
            setVerified(root, version);
            FAILED.remove(key);
            Core.userLog("Unix engine: TensorFlow " + version + " is installed");
        } else {
            throw new RuntimeException("Unix engine: the installation of TensorFlow " + version + " did not complete (installer exit code " + code + ", see messages above)");
        }
    }

    @Override
    public List<PluginAction> getActions() {
        Runnable check = () -> {
            String root = root(), version = version();
            VERIFIED.remove(root + "/" + version);
            FAILED.remove(root + "/" + version);
            try {
                ensureInstallation();
                Core.userLog("Unix engine: TensorFlow " + version + " is installed in " + UnixInstallation.getEnvironmentDirectory(root, version));
            } catch (RuntimeException e) {
                logger.error("Unix engine installation check", e);
                Core.userLog(e.getMessage());
            }
        };
        Runnable update = () -> {
            String root = root(), version = version();
            Boolean ok = Core.userPrompt("Re-install the python environment of TensorFlow " + version + " (latest compatible packages)? Running python engines are stopped.");
            if (ok == null || !ok) return;
            try {
                close();
                UnixPredictionServer.closeAll(); // engines restart at next use
                runInstaller(root, version, true);
            } catch (RuntimeException e) {
                logger.error("Unix engine update", e);
                Core.userLog(e.getMessage());
            }
        };
        Runnable status = () -> {
            String chosen = environmentDirectory.getFirstSelectedFilePath();
            boolean fromParameter = chosen != null && !chosen.trim().isEmpty();
            Core.userLog("Unix engine: installation folder " + root() + (fromParameter ? " (chosen in the parameter Installation Folder)" : (PropertyUtils.getStrings(PropertyUtils.UNIX_ENGINE_DIR).isEmpty() ? " (default folder)" : " (last folder used on this computer)")));
            List<String> others = installationFolders();
            others.remove(root());
            if (!others.isEmpty()) Core.userLog("Other installation folders used on this computer: " + String.join(", ", others));
            for (String line : UnixInstallation.describeInstallations(root(), version()).split("\n")) Core.userLog(line);
        };
        Runnable stop = () -> {
            close();
            int n = UnixPredictionServer.closeAll();
            Core.userLog("Unix engine: python prediction server(s) stopped (GPU memory released)" + (n > 0 ? ": " + n + " other server(s) stopped" : ""));
        };
        return Arrays.asList(
                new PluginAction("Installation Status (" + UnixInstallation.shortStatus(root(), version()) + ")", "Shows, in the log, the TensorFlow versions installed for this engine, and whether the selected version is installed", status),
                new PluginAction("Check / Install Python Environment", "Checks that the python environment of the required TensorFlow version is installed, and installs it otherwise", check),
                new PluginAction("Update Python Environment", "Re-installs the python environment of the required TensorFlow version, with the latest compatible packages", update),
                new PluginAction("Stop Prediction Servers", "Stops all running python prediction servers, which releases the GPU memory. They are restarted at next use", stop));
    }

    @Override
    public Image[][][] process(Image[][]... inputNC) {
        return process(null, 0, inputNC);
    }

    @Override
    public synchronized Image[][][] process(ProgressCallback.SubProgress progress, double steps, Image[][]... inputNC) {
        init();
        return ServerPrediction.process(server, inputNames, outputNames, inputNC, zAxis.getSelectedEnum(), channelIdx.getValue().intValue(),
                batchSize.getValue().intValue(), ServerPrediction.getFlipVariants(flip), halfPrecision.getSelected(),
                processTimeout.getDoubleValue(), progress, steps, this::close); // on error the server is stopped; it is restarted at next call
    }

    @Override
    public int getNumOutputArrays() {
        return outputNames.length;
    }

    @Override
    public int getNumInputArrays() {
        return inputNames.length;
    }

    @Override
    public String[] getOutputNames() {
        return outputNames;
    }

    @Override
    public String[] getInputNames() {
        return inputNames;
    }

    @Override
    public DLEngine setOutputNumber(int outputNumber) {
        return this;
    }

    @Override
    public DLEngine setInputNumber(int inputNumber) {
        return this;
    }

    @Override
    public synchronized void close() { // stopping the server (and its process group) also frees the GPU memory
        if (server != null) {
            try {
                server.close();
            } catch (Exception e) {
                logger.debug("error closing python prediction server", e);
            }
        }
        server = null;
        inputNames = null;
        outputNames = null;
    }

    @Override
    public void configureFromMetadata(DLModelMetadata metadata) {
        if (!metadata.getInputs().get(0).is3D()) zAxis.setValue(Z_AXIS.BATCH);
        TextParameter zAxis = metadata.getOtherParameter("Z-Axis", TextParameter.class);
        if (zAxis != null) this.zAxis.setSelectedItem(zAxis.getValue());
    }

    @Override
    public Parameter[] getParameters() {
        return parameters;
    }

    @Override
    public String getHintText() {
        return "Runs neural network predictions on this computer, on the graphics processor (GPU) when there is one, without Docker. For Linux and macOS.<br/>" +
                "Everything it needs (TensorFlow) is installed automatically the first time it is used, without administrator rights (several hundred MB to 3 GB downloaded, several minutes, done once).<br/>" +
                "Right-click on the engine to see what is installed (Installation Status), to install or update it, or to stop the prediction servers (this releases the GPU memory).<br/>" +
                "<b>Linux</b>: uses NVIDIA GPUs; only the NVIDIA driver is needed (check with the nvidia-smi command).<br/>" +
                "<b>Mac with an Apple processor (M1, M2, M3...)</b>: uses the GPU of the processor, with the TensorFlow versions supported by Apple's plugin tensorflow-metal (see the TensorFlow Version parameter). It is recommended to compare a few predictions with those of another engine (e.g. with an empty GPU list, on the CPU) the first time.<br/>" +
                "<b>Mac with an Intel processor</b>: predictions run on the CPU.<br/>" +
                "Technical: TensorFlow runs in a python process that receives the images directly in memory (no temporary files); the next batch is sent while the current one is processed. The model is loaded through its serving_default signature, as with TF2Engine. Closing the engine stops the python process and all the processes it started.";
    }
}
