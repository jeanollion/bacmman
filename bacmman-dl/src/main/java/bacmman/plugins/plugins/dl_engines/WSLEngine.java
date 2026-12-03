package bacmman.plugins.plugins.dl_engines;

import bacmman.configuration.parameters.*;
import bacmman.core.Core;
import bacmman.core.ProgressCallback;
import bacmman.dl.ServerPrediction;
import bacmman.dl.wsl.WSLInstallation;
import bacmman.dl.wsl.WSLPredictionServer;
import bacmman.github.gist.DLModelMetadata;
import bacmman.image.Image;
import bacmman.plugins.DLEngine;
import bacmman.plugins.Hint;
import bacmman.plugins.PlatformSpecific;
import bacmman.plugins.PluginWithActions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Deep learning engine for Windows: predictions run with TensorFlow (python) on the GPU, inside a dedicated WSL
 * distribution. Useful when Docker cannot be used.
 * When the distribution is missing, or its TensorFlow version differs from the "TensorFlow Version" parameter, the
 * installer (bundled with BACMMAN, resource /wsl/install-bacmman-wslengine.ps1) is run automatically, as missing DL
 * models are downloaded.
 * The model is loaded through its "serving_default" signature, as with TF2Engine (same input / output names and order).
 * Images are streamed to the server through a pipe, and the next batch is sent while the previous one is processed.
 */
@PlatformSpecific(PlatformSpecific.OS.WINDOWS)
public class WSLEngine implements DLEngine, Hint, DLMetadataConfigurable, PluginWithActions {
    private static final Logger logger = LoggerFactory.getLogger(WSLEngine.class);
    public static final String DEFAULT_DISTRIBUTION = "BACMMAN-WSLEngine";
    public static final String DEFAULT_TENSORFLOW_VERSION = "2.18.0"; // same as TF2Engine (tensorflow-java 1.1.0)
    // environments checked during this session: distribution/version
    static final Set<String> VERIFIED = ConcurrentHashMap.newKeySet();
    // installations that failed during this session: distribution/version -> error (not retried automatically)
    static final Map<String, String> FAILED = new ConcurrentHashMap<>();
    static final Object INSTALL_LOCK = new Object();

    MLModelFileParameter modelFile = new MLModelFileParameter("Model").setValidDirectory(MLModelFileParameter.containsTensorflowModel).setEmphasized(true).setHint("Select the folder containing the saved model. It must be on a local drive (C:, D:...)");
    TextParameter distribution = new TextParameter("WSL Distribution", DEFAULT_DISTRIBUTION, true, false).setHint("Name of the small Linux system (WSL distribution) in which TensorFlow runs. It is created and installed automatically at first use; the default name suits most uses.<br/>" +
            "Changing the name makes BACMMAN create a new distribution at next use (about 6 GB). Right-click on the engine to see what is installed, to install or update it.");
    TextParameter tensorflowVersion = new TextParameter("TensorFlow Version", DEFAULT_TENSORFLOW_VERSION, true, false).setHint("Version of TensorFlow, the software that runs the neural network. The default version is the one used by BACMMAN's other engines and suits most models.<br/>" +
            "A version that is not installed is installed automatically the first time it is used (about 3 GB downloaded, several minutes, done once). Several versions can be installed side by side, and different modules can use different versions. Right-click on the engine > Installation Status shows what is installed.<br/>" +
            "Changing the version rarely changes the results. Choose another version if the model cannot be loaded (e.g. a model saved with a more recent TensorFlow). Versions " + bacmman.dl.unix.UnixInstallation.LINUX_MIN_VERSION + " and more recent are supported (a model saved with an older version can be loaded by a more recent one).<br/>" +
            "Technical: each version has its own python environment in the distribution (/opt/bacmman-dl/tensorflow-&lt;version&gt;), with its CUDA libraries; python and the downloaded packages are shared between versions. Older versions are not supported because they do not install their CUDA libraries (use DockerEngine).")
            .addValidationFunction(t -> t.getValue().trim().matches("2\\.\\d+\\.\\d+") && bacmman.dl.unix.UnixInstallation.compareVersions(t.getValue().trim(), bacmman.dl.unix.UnixInstallation.LINUX_MIN_VERSION) >= 0);
    TextParameter visibleGPUList = new TextParameter("Visible GPU List", "-1", true, true).setEmphasized(true).setHint("Comma-separated list of GPU ids (same order as the nvidia-smi command).<br/>-1 (default): use the GPU(s) chosen in the menu Option > Python Engine Options > Visible GPU List, which applies to all python engines of this computer. Leave blank to run on the CPU");
    FloatParameter initTimeout = new FloatParameter("Init TimeOut", 180).setHint("Maximum time (in s) to start the engine and load the model. The first start can be slow (WSL start, GPU initialization)");
    FloatParameter processTimeout = new FloatParameter("Processing TimeOut", 480).setHint("Maximum time (in s) for the engine to process each batch");
    GroupParameter wslParameters = new GroupParameter("WSL Parameters", distribution, tensorflowVersion, visibleGPUList, initTimeout, processTimeout);
    BoundedNumberParameter batchSize = new BoundedNumberParameter("Batch Size", 0, 0, 0, null).setEmphasized(true).setHint("Size of the mini batches. Reduce to limit out-of-memory errors, and optimize according to the device. Set 0 to process all samples at once (batches are limited to 1 GB of data)");
    ArrayNumberParameter flip = InputShapesParameter.getInputShapeParameter(false, true, new int[]{0, 0}, 1).setName("Average Flipped predictions").setHint("If 1 is set to an axis, flipped image will be predicted and averaged with original image. If 1 is set to X and Y axis, 3 flips are performed (X, Y and XY) which results in a 4-fold prediction number");
    EnumChoiceParameter<Z_AXIS> zAxis = new EnumChoiceParameter<>("Z-Axis", Z_AXIS.values(), Z_AXIS.BATCH)
            .setHint("Choose how to handle Z axis: <ul><li>Z_AXIS: treated as 3rd space dimension.</li><li>CHANNEL: Z axis will be considered as channel axis. In case the tensor has several channels, the channel defined in <em>Channel Index</em> parameter will be used</li><li>BATCH: tensor are treated as 2D images </li></ul>");
    BoundedNumberParameter channelIdx = new BoundedNumberParameter("Channel Index", 0, 0, 0, null).setHint("Channel Used when Z axis is transposed to channel axis");
    ConditionalParameter<Z_AXIS> zAxisCond = new ConditionalParameter<>(zAxis).setActionParameters(Z_AXIS.CHANNEL, channelIdx);
    BooleanParameter halfPrecision = new BooleanParameter("Half Precision", false).setEmphasized(true).setHint("Predictions are transferred and stored in float 16 precision: halves transfer time and memory usage");
    Parameter[] parameters = {modelFile, wslParameters, batchSize, flip, zAxisCond, halfPrecision};

    // state
    WSLPredictionServer server;
    String[] inputNames, outputNames;

    @Override
    public int[] getGPUs() {
        return DLEngine.parseGPUList(getGPUListString());
    }

    String getGPUListString() {
        String list = visibleGPUList.getValue().trim();
        if (list.equals("-1")) return bacmman.dl.unix.UnixInstallation.getGPUList();
        return list;
    }

    @Override
    public synchronized void init() {
        if (server != null && server.isAlive() && inputNames != null) return;
        close();
        if (!devMode()) ensureInstallation(false);
        Core.userLog("Starting WSL prediction engine (" + distribution.getValue() + ", TensorFlow " + tensorflowVersion.getValue().trim() + ")...");
        try {
            String modelPath = modelFile.getModelFile().getAbsolutePath();
            server = new WSLPredictionServer(distribution.getValue().trim(), tensorflowVersion.getValue().trim(), getGPUListString(), Core.getCore().tfSetAllowGrowth);
            ServerPrediction.LoadedModel m = ServerPrediction.loadModel(server, server.translatePath(modelPath), initTimeout.getDoubleValue());
            inputNames = m.inputNames;
            outputNames = m.outputNames;
            logger.debug("WSL engine: model loaded. inputs: {} outputs: {} tensorflow: {} gpus: {} environment: {}", inputNames, outputNames, m.header.get("tf_version"), m.header.get("gpus"), m.header.get("env_version"));
        } catch (IOException | RuntimeException e) {
            close();
            logger.error("Error initializing WSL engine", e);
            Core.userLog("WSL engine: " + e.getMessage());
            throw e instanceof RuntimeException ? (RuntimeException) e : new RuntimeException(e);
        }
    }

    static boolean devMode() { // python started by another command (see WSLPredictionServer): no installation check
        String command = System.getProperty(WSLPredictionServer.COMMAND_PROPERTY);
        return command != null && !command.trim().isEmpty();
    }

    /**
     * Checks that the distribution is installed with the required TensorFlow version, and otherwise installs it, as DL
     * models are downloaded when they are missing: the installer opens in a new window, where the user can follow it.
     * An installation that failed is not retried automatically during the session (use the action "Check / Install
     * WSL Environment" to retry).
     * @param keepWindowOpen the installer window stays open at the end (installation started by the user)
     * @throws RuntimeException if the environment is not installed at the end
     */
    void ensureInstallation(boolean keepWindowOpen) {
        String distro = distribution.getValue().trim(), version = tensorflowVersion.getValue().trim();
        String key = distro + "/" + version;
        if (VERIFIED.contains(key)) return;
        synchronized (INSTALL_LOCK) { // engines can be initialized in parallel: only one installation at a time
            if (VERIFIED.contains(key)) return;
            String failure = FAILED.get(key);
            if (failure != null) throw new RuntimeException(failure + " (right-click on WSLEngine > Check / Install WSL Environment to retry)");
            Core.userLog("WSL engine: checking the WSL distribution " + distro + "...");
            WSLInstallation.Status status = WSLInstallation.getStatus(distro);
            logger.debug("WSL distribution {}: {}", distro, status);
            if (status.isInstalled(version)) {
                VERIFIED.add(key);
                return;
            }
            switch (status.state) {
                case NO_WSL:
                    Core.userLog("WSL engine: WSL is not installed: installing WSL (administrator rights are requested, then Windows must be restarted). Follow the installation in the installer window.");
                    break;
                case NOT_INSTALLED:
                    Core.userLog("WSL engine: installing TensorFlow " + version + " in the WSL distribution " + distro + " (done once, about 6 GB downloaded, several minutes). Follow the installation in the installer window.");
                    break;
                case OK:
                    Core.userLog("WSL engine: installing TensorFlow " + version + " in the WSL distribution " + distro + (status.tensorflowVersions.isEmpty() ? "" : ", next to the installed version(s) " + String.join(", ", status.tensorflowVersions) + ", which are kept") + " (about 3 GB downloaded, several minutes). Follow the installation in the installer window.");
                    break;
                case ERROR:
                default:
                    throw new RuntimeException("WSL engine: could not check the WSL distribution " + distro + ": " + status.message);
            }
            try {
                runInstaller(distro, version, false, !keepWindowOpen);
            } catch (RuntimeException e) {
                FAILED.put(key, e.getMessage());
                throw e;
            }
        }
    }

    void runInstaller(String distro, String version, boolean update, boolean automatic) {
        int code;
        try {
            code = WSLInstallation.runInstaller(distro, version, update, automatic);
        } catch (IOException e) {
            throw new RuntimeException("WSL engine: could not run the installer: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("WSL engine: interrupted while installing", e);
        }
        String key = distro + "/" + version;
        VERIFIED.remove(key);
        if (code == WSLInstallation.EXIT_REBOOT) throw new RuntimeException("WSL has been installed: restart Windows, then run the task again (the TensorFlow environment will then be installed)");
        WSLInstallation.Status status = WSLInstallation.getStatus(distro);
        if (status.isInstalled(version)) {
            VERIFIED.add(key);
            Core.userLog("WSL engine: TensorFlow " + version + " is installed in " + distro);
        } else {
            throw new RuntimeException("WSL engine: the installation of TensorFlow " + version + " in " + distro + " did not complete (installer exit code " + code + ", status: " + status + ")");
        }
    }

    @Override
    public List<PluginAction> getActions() {
        Runnable check = () -> {
            try {
                VERIFIED.remove(distribution.getValue().trim() + "/" + tensorflowVersion.getValue().trim());
                FAILED.remove(distribution.getValue().trim() + "/" + tensorflowVersion.getValue().trim());
                ensureInstallation(true);
                Core.userLog("WSL engine: TensorFlow " + tensorflowVersion.getValue().trim() + " is installed in the WSL distribution " + distribution.getValue().trim());
            } catch (RuntimeException e) {
                logger.error("WSL engine installation check", e);
                Core.userLog(e.getMessage());
            }
        };
        Runnable update = () -> {
            String distro = distribution.getValue().trim(), version = tensorflowVersion.getValue().trim();
            Boolean ok = Core.userPrompt("Update the WSL distribution " + distro + " (Ubuntu packages) and re-install TensorFlow " + version + " (latest compatible packages)? The installer opens in a new window. Running WSL engines that use TensorFlow " + version + " are stopped.");
            if (ok == null || !ok) return;
            try {
                close();
                WSLPredictionServer.closeAll(distro, version); // the environment must not be in use (engines restart at next use)
                runInstaller(distro, version, true, false);
            } catch (RuntimeException e) {
                logger.error("WSL engine update", e);
                Core.userLog(e.getMessage());
            }
        };
        Runnable status = () -> {
            String distro = distribution.getValue().trim(), version = tensorflowVersion.getValue().trim();
            Core.userLog("WSL engine: reading the installation status of the WSL distribution " + distro + "...");
            WSLInstallation.Status st = WSLInstallation.getStatus(distro);
            switch (st.state) {
                case OK:
                    if (st.tensorflowVersions.isEmpty()) Core.userLog("WSL engine: the WSL distribution " + distro + " exists but no TensorFlow version is installed yet" + (st.previousLayout ? " with the current installer (a previous installation is replaced at next installation)" : "") + ": TensorFlow " + version + " will be installed automatically at next use");
                    else {
                        Core.userLog("WSL engine: TensorFlow versions installed in the WSL distribution " + distro + ":");
                        for (String v : st.tensorflowVersions) Core.userLog("  - TensorFlow " + v + (v.equals(version) ? "  <- selected" : ""));
                        if (!st.isInstalled(version)) Core.userLog("WSL engine: the selected version, TensorFlow " + version + ", is not installed: it will be installed automatically at next use (the other versions are kept)");
                    }
                    break;
                case NOT_INSTALLED:
                    Core.userLog("WSL engine: the WSL distribution " + distro + " is not installed: it will be installed automatically at next use, with TensorFlow " + version + " (or right-click > Check / Install WSL Environment)");
                    break;
                case NO_WSL:
                    Core.userLog("WSL engine: WSL is not installed or not enabled on this computer: it is installed at next use (administrator rights and a restart of Windows are needed). " + (st.message != null ? st.message : ""));
                    break;
                default:
                    Core.userLog("WSL engine: the status of the WSL distribution " + distro + " could not be read: " + st.message);
            }
            int running = WSLPredictionServer.runningCount();
            if (running > 0) Core.userLog("WSL engine: running prediction servers: " + running);
        };
        return Arrays.asList(
                new PluginAction("Installation Status", "Shows, in the log, the TensorFlow versions installed in the WSL distribution of this engine (takes a few seconds, more if WSL is not started)", status),
                new PluginAction("Check / Install WSL Environment", "Checks that the WSL distribution is installed with the required TensorFlow version, and installs it otherwise", check),
                new PluginAction("Update WSL Environment", "Updates Ubuntu packages of the WSL distribution, and re-installs the selected TensorFlow version with the latest compatible packages (the other versions are not modified)", update));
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
    public synchronized void close() { // stopping the server also frees the GPU memory
        if (server != null) {
            try {
                server.close();
            } catch (Exception e) {
                logger.debug("error closing WSL server", e);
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
        return "Runs neural network predictions on the NVIDIA graphics processor (GPU) of a Windows computer, without Docker. Requires an NVIDIA GPU and a recent NVIDIA driver installed on Windows.<br/>" +
                "Everything it needs is installed automatically the first time it is used: a small Linux system (WSL distribution) in which TensorFlow runs (about 6 GB downloaded, several minutes, done once). Several TensorFlow versions can be installed side by side.<br/>" +
                "Right-click on the engine to see what is installed (Installation Status), to install or update it. See BACMMAN wiki, Installation page.<br/>" +
                "Technical: TensorFlow runs in a python process inside WSL (Windows Subsystem for Linux), which receives the images directly in memory (no temporary files); the next batch is sent while the current one is processed.";
    }
}
