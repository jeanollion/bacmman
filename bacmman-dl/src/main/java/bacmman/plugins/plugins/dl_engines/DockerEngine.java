package bacmman.plugins.plugins.dl_engines;

import bacmman.data_structure.DiskBackedImageManagerProvider;
import bacmman.core.ProgressCallback;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.parameters.*;
import bacmman.core.Core;
import bacmman.core.DockerGateway;
import bacmman.data_structure.dao.UUID;
import bacmman.dl.PredictionServer;
import bacmman.dl.ServerPrediction;
import bacmman.dl.SocketPredictionServer;
import bacmman.github.gist.DLModelMetadata;
import bacmman.image.Image;
import bacmman.image.LazyImage5D;
import bacmman.image.LazyImage5DStack;
import bacmman.plugins.DLEngine;
import bacmman.plugins.DockerComplient;
import bacmman.plugins.Hint;
import bacmman.processing.ResizeUtils;
import bacmman.py_dataset.HDF5IO;
import bacmman.ui.PropertyUtils;
import bacmman.utils.*;
import ch.systemsx.cisd.hdf5.IHDF5Reader;
import ch.systemsx.cisd.hdf5.IHDF5Writer;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.ParseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static bacmman.core.DockerGateway.formatDockerTag;

public class DockerEngine implements DLEngine, DLMetadataConfigurable, Hint {
    private static final Logger logger = LoggerFactory.getLogger(DockerEngine.class);
    MLModelFileParameter modelFile = new MLModelFileParameter("Model").setValidDirectory(MLModelFileParameter.containsTensorflowModel).setEmphasized(true).setHint("Select the folder containing the saved model");
    BoundedNumberParameter batchSize = new BoundedNumberParameter("Batch Size", 0, 0, 0, null).setHint("Size of the mini batches. Reduce to limit out-of-memory errors, and optimize according to the device. O : process all samples");
    DockerImageParameter dockerImage = new DockerImageParameter("Docker Image");
    protected TextParameter dockerVisibleGPUList = new TextParameter("Visible GPU List", "-1", true, true).setEmphasized(true).setHint("Comma-separated list of GPU ids that determines the <em>visible</em> to <em>virtual</em> mapping of GPU devices. <br>GPU order identical as given by nvidia-smi command.<br/>Leave blank to run on CPU, set -1 to use default GPU (from Option menu)");
    protected FloatParameter dockerShmSizeGb = new FloatParameter("Shared Memory Size", 0).setLowerBound(1).setHint("Shared Memory Size (GB). Set 0 to use default value (set in Option menu)"); //.setUpperBound(0.5 * ((1024 * 1024 / (1000d * 1000d)) * (Utils.getTotalMemory() / (1000d * 1000))) / 1000d)
    FloatParameter initTimeout = new FloatParameter("Init TimeOut", 60).setHint("Maximum time (in s) to initialize the engine.");
    FloatParameter processTimeout = new FloatParameter("Processing TimeOut", 480).setHint("Maximum time (in s) for the engine to process each batch");
    EnumChoiceParameter<Z_AXIS> zAxis = new EnumChoiceParameter<>("Z-Axis", Z_AXIS.values(), Z_AXIS.Z)
            .setHint("Choose how to handle Z axis: <ul><li>Z_AXIS: treated as 3rd space dimension.</li><li>CHANNEL: Z axis will be considered as channel axis. In case the tensor has several channels, the channel defined in <em>Channel Index</em> parameter will be used</li><li>BATCH: tensor are treated as 2D images </li></ul>");
    BoundedNumberParameter channelIdx = new BoundedNumberParameter("Channel Index", 0, 0, 0, null).setHint("Channel Used when Z axis is transposed to channel axis");
    ConditionalParameter<Z_AXIS> zAxisCond = new ConditionalParameter<>(zAxis)
            .setActionParameters(Z_AXIS.CHANNEL, channelIdx)
            .setLegacyParameter((p, a) -> a.setActionValue( ((BooleanParameter)p[0]).getSelected()? Z_AXIS.CHANNEL : Z_AXIS.Z), new BooleanParameter("Z as Channel", false));
    GroupParameter dockerParameters = new GroupParameter("Docker Parameters", dockerVisibleGPUList, initTimeout, processTimeout);
    BooleanParameter hitl = new BooleanParameter("Human-in-the-loop", false).setHint("If true, predictions are performed by the model currently trained in a human-in-the-loop session (started from the training tab), in the training container. Model, Docker image and Docker parameters are then ignored");
    public enum TRANSFER {STREAM, FILES}
    EnumChoiceParameter<TRANSFER> transfer = new EnumChoiceParameter<>("Data Transfer", TRANSFER.values(), TRANSFER.STREAM)
            .setHint("How images are exchanged with the container. <ul><li>STREAM: images are streamed through a network connection on this computer (fast): the prediction server bundled with BACMMAN runs in the container. The model is called through its <em>serving_default</em> signature, as with TF2Engine</li><li>FILES: images are exchanged through HDF5 files, read by the prediction script of the docker image (slower, former behavior)</li></ul>");
    BooleanParameter halfPrecision = new BooleanParameter("Half Precision", false).setHint("Predictions are transferred in float 16 precision: halves transfer time and memory usage");
    ArrayNumberParameter flip = InputShapesParameter.getInputShapeParameter(false, true, new int[]{0, 0}, 1).setName("Average Flipped predictions").setHint("If 1 is set to an axis, flipped image will be predicted and averaged with original image. If 1 is set to X and Y axis, 3 flips are performed (X, Y and XY) which results in a 4-fold prediction number");
    ConditionalParameter<TRANSFER> transferCond = new ConditionalParameter<>(transfer).setActionParameters(TRANSFER.STREAM, halfPrecision, flip);
    Parameter[] parameters = {modelFile, dockerImage, dockerParameters, batchSize, zAxisCond, transferCond, hitl};
    static final int loopFreqMs = 100;

    // stateful attributes
    String[] inputNames, outputNames;
    DockerGateway dockerGateway;
    String containerID;
    Path dataDir;
    DiskBackedImageManagerProvider.OwnedDirectory ownedDataDir;
    SocketPredictionServer server;
    Closeable containerLogs;

    public DockerEngine() {
        modelFile.setIgnored(hitl::getSelected); // human-in-the-loop: the model is served by the training process
        dockerImage.setIgnored(hitl::getSelected);
        dockerGateway = Core.getCore().getDockerGateway();
        if (dockerGateway == null) throw new RuntimeException("Docker Gateway could not be initialized. Is bacmman-docker installed ? ");
        DockerComplient dc = ParameterUtils.getFirstParameterFromParents(DockerComplient.class, dockerImage, false);
        if (dc != null) dockerImage.setImageRequirement(dc.getDockerImageName(), dc.getVersionPrefix(), dc.minimalVersion(), dc.maximalVersion());
        else dockerImage.setImageRequirement("predict_dnn", null, null, null);
        // docker is not contacted here: the engine is instantiated in many contexts (e.g. at startup as default engine) and contacting docker can be slow when it is not started. Image is selected when the engine is used (see ensureImage)
    }

    /**
     * Selects an installed image (or an image that can be built) if no image is selected
     */
    protected void selectDefaultImageIfNecessary() {
        if (dockerImage.getValue() != null) return;
        DockerGateway.DockerImage im = dockerImage.getAllImages()
                .filter(DockerGateway.DockerImage::isInstalled).sorted().findFirst()
                .orElse(dockerImage.getAllImages().sorted().findFirst().orElse(null));
        if (im != null) dockerImage.setValue(im);
    }

    @Override
    public int[] getGPUs() {
        int[] gpus = DLEngine.parseGPUList(Core.getCore().tfVisibleDeviceList);
        if (gpus.length==1 && gpus[0] == -1) {
            return DLEngine.parseGPUList(PropertyUtils.get(PropertyUtils.DOCKER_GPU_LIST, ""));
        } else return gpus;
    }

    public boolean isHumanInTheLoop() {
        return hitl.getSelected();
    }

    public Z_AXIS getZAxis() {
        return zAxisCond.getActionValue();
    }

    public DockerEngine setZAxis(Z_AXIS zAxis) {
        zAxisCond.setActionValue(zAxis);
        return this;
    }

    public DockerEngine setHumanInTheLoop(boolean hitl) {
        this.hitl.setSelected(hitl);
        return this;
    }

    /**
     * Human-in-the-loop mode: prediction requests are written in the exchange directory of the active session, and processed by the training process
     */
    protected synchronized void initHITL() {
        bacmman.hitl.HITLSession session = bacmman.hitl.HITLSession.getActive();
        if (session == null || !session.isRunning()) throw new RuntimeException("No active human-in-the-loop session: start it from the training tab");
        dataDir = session.getExchangeDir();
        Path model_specs = dataDir.resolve("model_specs.json");
        Path model_specs_lock = dataDir.resolve("model_specs.lock");
        int nIterMax = (int)Math.ceil(1000 * initTimeout.getDoubleValue() / (double)loopFreqMs);
        for (int i = 0; i<nIterMax; ++i) {
            if (Files.exists(model_specs) && !Files.exists(model_specs_lock)) {
                List<String> lines = FileIO.readFromFile(model_specs.toString(), s->s, null);
                if (!lines.isEmpty()) {
                    try {
                        JSONObject o = JSONUtils.parse(lines.get(0));
                        this.inputNames = ((Stream<String>) ((JSONArray)o.get("inputs")).stream()).toArray(String[]::new);
                        this.outputNames = ((Stream<String>) ((JSONArray)o.get("outputs")).stream()).toArray(String[]::new);
                        return; // model specs are not deleted: shared by all engines
                    } catch (ParseException e) {
                        logger.debug("could not parse model specs", e);
                    }
                }
            }
            if (i == 0) Core.userLog("Waiting for the human-in-the-loop model (training must have started)...");
            try {
                Thread.sleep(loopFreqMs);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }
        throw new RuntimeException("Timeout: human-in-the-loop model not available. Training starts when there are enough annotations");
    }

    @Override
    public synchronized void init() {
        if (hitl.getSelected()) {
            if (inputNames == null) initHITL();
            return;
        }
        if (stream()) {
            initStream();
            return;
        }
        if (containerID != null) return;
        containerID = getContainer();
        if (containerID == null) throw new RuntimeException("Container could not be initialized");
        int i = 0;
        int nIterMax = (int)Math.ceil(1000 * initTimeout.getDoubleValue() / (double)loopFreqMs);
        Path model_specs = dataDir.resolve("model_specs.json");
        Path model_specs_lock = dataDir.resolve("model_specs.lock");
        Path model_error = dataDir.resolve("load_model.error");
        while(i++ < nIterMax) {
            if (Files.exists(model_error)) {
                List<String> error = FileIO.readFromFile(model_error.toString(), s->s, null);
                if (!error.isEmpty()) {
                    deleteSilently(model_error);
                    close();
                    throw new RuntimeException(String.join("\n", error));
                }
            }
            if (Files.exists(model_specs) && !Files.exists(model_specs_lock)) {
                List<String> lines = FileIO.readFromFile(model_specs.toString(), s->s, null);
                if (!lines.isEmpty()) {
                    try {
                        logger.debug("model specs: {}", lines.get(0));
                        JSONObject o = JSONUtils.parse(lines.get(0));
                        this.inputNames = ((Stream<String>) ((JSONArray)o.get("inputs")).stream()).toArray(String[]::new);
                        this.outputNames = ((Stream<String>) ((JSONArray)o.get("outputs")).stream()).toArray(String[]::new);
                        Files.delete(model_specs);
                    } catch (ParseException | IOException e) {
                        throw new RuntimeException(e);
                    }
                    break;
                }
            }
            try {
                Thread.sleep(loopFreqMs);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }
        logger.debug("inputs: {} outputs: {}", inputNames, outputNames);
        if (inputNames == null || outputNames == null) {
            close();
            if (i == nIterMax) throw new RuntimeException("Timeout Error while initializing");
            else throw new RuntimeException("Engine not initialized (model not loaded properly)");
        }
    }

    boolean stream() {
        return TRANSFER.STREAM.equals(transfer.getSelectedEnum());
    }

    /**
     * Starts the container running the prediction server bundled with BACMMAN, connects to it and loads the model
     */
    protected void initStream() {
        if (server != null && containerID != null && inputNames != null && server.isAlive()) return;
        close();
        String image = ensureImage();
        try {
            dataDir = getDataDirectory();
            PredictionServer.extractScript(dataDir, false);
            int port = SocketPredictionServer.findFreePort();
            int[] gpus = DLEngine.parseGPUList(dockerVisibleGPUList.getValue());
            int[] effectiveGPUs = gpus.length == 1 && gpus[0] == -1 ? DLEngine.parseGPUList(PropertyUtils.get(PropertyUtils.DOCKER_GPU_LIST, "")) : gpus;
            String[] command = new String[]{"python", "/data/" + PredictionServer.SCRIPT_NAME, "--listen=0.0.0.0:" + port,
                    "--gpus=" + (effectiveGPUs.length > 0 ? "all" : ""), // GPUs are selected by docker
                    "--allow-growth", "--label=docker"};
            List<UnaryPair<String>> mounts = new ArrayList<>();
            mounts.add(new UnaryPair<>(modelFile.getModelFile().getAbsolutePath(), "/model"));
            mounts.add(new UnaryPair<>(dataDir.toString(), "/data"));
            logger.debug("starting docker prediction server: image: {} port: {} command: {}", image, port, command);
            containerID = dockerGateway.createContainer(image, dockerShmSizeGb.getDoubleValue(), gpus, Collections.singletonList(new UnaryPair<>(port, port)), true, null, command, mounts.toArray(new UnaryPair[0]));
            String cid = containerID;
            server = new SocketPredictionServer("docker prediction server", () -> dockerGateway.isContainerRunning(cid), () -> dockerGateway.stopContainer(cid));
            SocketPredictionServer s = server;
            containerLogs = dockerGateway.followContainerLogs(cid, s::log);
            server.connect("127.0.0.1", port, initTimeout.getDoubleValue());
            ServerPrediction.LoadedModel m = ServerPrediction.loadModel(server, "/model", initTimeout.getDoubleValue());
            inputNames = m.inputNames;
            outputNames = m.outputNames;
            logger.debug("docker engine: model loaded. inputs: {} outputs: {} tensorflow: {} gpus: {}", inputNames, outputNames, m.header.get("tf_version"), m.header.get("gpus"));
        } catch (IOException | RuntimeException e) {
            close();
            String message = e.getMessage() == null ? e.toString() : e.getMessage();
            if (message.toLowerCase().contains("permission denied")) Core.userLog("Error trying to start container: permission denied. On linux try to run : >sudo chmod 666 /var/run/docker.sock");
            else Core.userLog("Docker engine: " + message);
            logger.error("Error initializing docker engine", e);
            throw e instanceof RuntimeException ? (RuntimeException) e : new RuntimeException(e);
        }
    }

    @Override
    public Image[][][] process(Image[][]... inputNC) {
        return process(null, 0, inputNC);
    }

    @Override
    public synchronized Image[][][] process(ProgressCallback.SubProgress progress, double steps, Image[][]... inputNC) {
        if (hitl.getSelected()) {
            if (inputNames == null || bacmman.hitl.HITLSession.getActive() == null || !bacmman.hitl.HITLSession.getActive().getExchangeDir().equals(dataDir)) {
                inputNames = null;
                initHITL();
            }
        } else {
            if (stream()) {
                initStream(); // (re)starts the container if necessary
                return ServerPrediction.process(server, inputNames, outputNames, inputNC, zAxis.getSelectedEnum(), channelIdx.getValue().intValue(),
                        batchSize.getValue().intValue(), ServerPrediction.getFlipVariants(flip), halfPrecision.getSelected(),
                        processTimeout.getDoubleValue(), progress, steps, this::close); // on error the container is stopped; it is restarted at next call
            }
            if (containerID == null) throw new RuntimeException("Engine not initialized (no container)");
            if (!dockerGateway.isContainerRunning(containerID)) { // restart container
                containerID = null;
                init();
            }
        }

        if (inputNames == null || outputNames == null) throw new RuntimeException("Engine not initialized (model not loaded properly)");
        if (inputNC.length != inputNames.length) {
            throw new RuntimeException("Provided input number is: " + inputNC.length + " while model expects : " + inputNames.length + " inputs");
        }
        int batchSize = this.batchSize.getValue().intValue();
        int nSamples = inputNC[0].length;
        for (int i = 1; i < inputNC.length; ++i) {
            if (inputNC[i].length != nSamples)
                throw new IllegalArgumentException("Input #" + i + " has #" + inputNC[i].length + " samples whereas input 0 has #" + nSamples + " samples");
        }
        int sizeZ = DLEngine.getSizeZ(inputNC);
        switch (zAxis.getSelectedEnum()) {
            case Z:
            default: {
                break;
            }
            case CHANNEL: {
                for (int i = 0; i < inputNC.length; ++i) {
                    inputNC[i] = ResizeUtils.setZtoChannel(inputNC[i], channelIdx.getValue().intValue());
                }
                break;
            }
            case BATCH: {
                if (sizeZ > 1) {
                    for (int idx = 0; idx < inputNC.length; ++idx) {
                        //logger.debug("before Z to batch : input: {} N batch: {}, N chan: {}, shape: X={}, Y={}, Z={}", idx, inputNC[idx].length, inputNC[idx][0].length, inputNC[idx][0][0].sizeX(), inputNC[idx][0][0].sizeY(), inputNC[idx][0][0].sizeZ());
                        inputNC[idx] = ResizeUtils.setZtoBatch(inputNC[idx]);
                        //logger.debug("after Z to batch input: {} N batch: {}, N chan: {}, shape: X={}, Y={}, Z={}", idx, inputNC[idx].length, inputNC[idx][0].length, inputNC[idx][0][0].sizeX(), inputNC[idx][0][0].sizeY(), inputNC[idx][0][0].sizeZ());
                        nSamples = inputNC[0].length;
                    }
                }
                break;
            }
        }
        int increment = batchSize==0? nSamples : (int) Math.max(1, Math.ceil(nSamples / Math.ceil((double) nSamples / batchSize)));
        Image[][][] res = new Image[getNumOutputArrays()][nSamples][];
        for (int idx = 0; idx < nSamples; idx += increment) {
            int idxMax = Math.min(idx + increment, nSamples);
            Image[][][] inputINC = new Image[inputNC.length][idxMax - idx][];
            int curIdx = 0;
            for (int i = idx; i<idxMax; ++i) {
                for (int in = 0; in<inputINC.length; ++in) {
                    inputINC[in][curIdx] = inputNC[in][i];
                }
                ++curIdx;
            }
            Image[][][] pred = predictBatch(inputINC);
            curIdx = 0;
            for (int i = idx; i<idxMax; ++i) {
                for (int out = 0; out<res.length; ++out) {
                    res[out][i] = pred[out][curIdx];
                }
                ++curIdx;
            }
            if (progress!=null) progress.increment(steps * (idxMax - idx) / nSamples);
        }
        switch (zAxis.getSelectedEnum()) {
            case Z:
            default: {
                break;
            }
            case CHANNEL: {
                for (int i = 0; i <res.length; ++i) {
                    int nC = res[i][0].length;
                    if (nC>1) res[i] = ResizeUtils.setChanneltoZ(res[i]);
                }
                break;
            }
            case BATCH: {
                if (sizeZ>1) {
                    for (int o = 0; o<res.length; ++o) {
                        logger.debug("before batch to Z : output: {} N batch: {}, N chan: {}, shape: X={}, Y={}, Z={}", o, res[o].length, res[o][0].length, res[o][0][0].sizeX(), res[o][0][0].sizeY(), res[o][0][0].sizeZ());
                        res[o] = ResizeUtils.setBatchToZ(res[o], sizeZ);
                        logger.debug("after batch to Z : output: {} N batch: {}, N chan: {}, shape: X={}, Y={}, Z={}", o, res[o].length, res[o][0].length, res[o][0][0].sizeX(), res[o][0][0].sizeY(), res[o][0][0].sizeZ());
                    }
                }
                break;
            }
        }
        return res;

    }

    protected Image[][][] predictBatch(Image[][][] inputINC) {
        String ds_name = "bdp_inputs"+UUID.get().toHexString()+".h5";
        String ds_name_out = ds_name.replace("inputs", "outputs");
        Path ds_path = dataDir.resolve(ds_name);
        // write input images to dataset
        Path ds_path_lock = dataDir.resolve(ds_name.replace("h5", "lock"));
        FileIO.writeToFile(ds_path_lock.toString(), Stream.of("").collect(Collectors.toList()), s->s);
        IHDF5Writer writer = HDF5IO.getWriter(ds_path.toFile(), false);
        for (int i = 0; i<inputNames.length; ++i) {
            LazyImage5DStack im = new LazyImage5DStack(inputNames[i], inputINC[i]);
            HDF5IO.saveImage(im, writer, "inputs/"+inputNames[i], true, DockerGateway.hasShm() ? 0 : 4);
        }
        writer.close();
        deleteSilently(ds_path_lock);
        int t=0;
        int nIterMax = (int)Math.ceil(1000 * processTimeout.getDoubleValue() / (double)loopFreqMs);
        if (hitl.getSelected()) { // training process on another computer: the request is sent and the output received by the relay of the session
            bacmman.hitl.HITLSession session = bacmman.hitl.HITLSession.getActive();
            bacmman.hitl.ExchangeRelay relay = session == null ? null : session.getRelay();
            if (relay != null) relay.requestWritten(ds_path, (long)(1000 * processTimeout.getDoubleValue()));
        }
        Path ds_path_out = dataDir.resolve(ds_name_out);
        Path ds_path_error = dataDir.resolve(ds_name.replace("h5", "error"));
        int openFailures = 0;
        int maxOpenFailures = (int)Math.ceil(10000. / loopFreqMs); // ~10s
        while(t++ < nIterMax) {
            if (Files.exists(ds_path_out)) {
                IHDF5Reader reader = null;
                try {
                    reader = HDF5IO.getReader(ds_path_out.toFile());
                } catch (Exception e) {
                    // right after the container renames the file, it can be transiently locked (e.g. Docker Desktop file sharing or antivirus on Windows -> "Permission denied"): retry
                    if (++openFailures >= maxOpenFailures || t >= nIterMax) {
                        deleteSilently(ds_path_out);
                        throw new RuntimeException(e);
                    }
                    logger.debug("could not open output file {} (attempt {}): {}, retrying", ds_path_out, openFailures, e.getMessage());
                }
                if (reader != null) {
                    try {
                        Image[][][] resONC = new Image[outputNames.length][][];
                        for (int i = 0; i < outputNames.length; ++i) {
                            LazyImage5D im = HDF5IO.readDatasetLazy(reader, "outputs/" + outputNames[i], true);
                            resONC[i] = toImageArray(im);
                        }
                        return resONC;
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    } finally {
                        reader.close();
                        deleteSilently(ds_path_out);
                    }
                }
            } else if (Files.exists(ds_path_error)) {
                List<String> error = FileIO.readFromFile(ds_path_error.toString(), s->s, null);
                if (!error.isEmpty()) {
                    deleteSilently(ds_path_error);
                    deleteSilently(ds_path);
                    deleteSilently(ds_path_out);
                    if (error.get(0).contains("No algorithm worked!")) {
                        Core.userLog("No algorithm worked error: check that selected GPU is compatible, or set no GPU to run on CPU");
                    }
                    close();
                    throw new RuntimeException(String.join("\n", error));
                }

            }
            try {
                Thread.sleep(loopFreqMs);
            } catch (InterruptedException e) {
                deleteSilently(ds_path);
                deleteSilently(ds_path_out);
                throw new RuntimeException(e);
            }
        }
        deleteSilently(ds_path);
        deleteSilently(ds_path_out);
        throw new RuntimeException("Time out error for prediction");
    }

    protected static void deleteSilently(Path p) {
        try {
            Files.delete(p);
        } catch (IOException e) {

        }
    }

    protected Image[][] toImageArray(LazyImage5D im) { // N, C
        Image[][] res = new Image[im.getSizeF()][im.getSizeC()];
        for (int c = 0; c<im.getSizeC(); ++c) {
            for (int f = 0; f<im.getSizeF(); ++f) {
                res[f][c] = im.getImage(f, c);
            }
        }
        return res;
    }
    String[] ignoreStdErr = {"WARNING", "Created device", "cpu_feature_guard", "successful NUMA node read", "Unable to register cuDNN factory", "Unable to register cuFFT factory", "Unable to register cuBLAS factory"};



    protected String parseStdError(String output, String[] error) {
        if (Arrays.stream(ignoreStdErr).anyMatch(output::contains)) return null;
        logger.debug("not ignored std error: {}", output);
        return null;
    }

    protected void parsePredictStdOut(String output) {
        logger.debug("predict output: {}", output);
    }

    protected void parseLoadModelOutput(String output) {
        String[] split = output.split("#");
        for (String s : split) {
            if (s.contains("Inputs")) {
                s = s.replace("Inputs: ", "");
                s = s.replaceAll("[\\]\\[\\'\\s]", "");
                if (s.contains(",")) inputNames = s.split(",");
                else inputNames = new String[]{s};
            } else if (s.contains("Outputs")) {
                s = s.replace("Outputs: ", "");
                s = s.replaceAll("[\\]\\[\\'\\s]", "");
                if (s.contains(",")) outputNames = s.split(",");
                else outputNames = new String[]{s};
            }
        }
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
    public String[] getOutputNames() {return outputNames;}

    @Override
    public String[] getInputNames() {return inputNames;}

    @Override
    public DLEngine setOutputNumber(int outputNumber) { // TODO can this method be removed ?
        return this;
    }

    @Override
    public DLEngine setInputNumber(int outputNumber) {
        return this;
    }

    @Override
    public synchronized void close() {
        if (hitl.getSelected()) { // container and exchange directory are managed by the human-in-the-loop session
            this.dataDir = null;
            this.inputNames = null;
            this.outputNames = null;
            return;
        }
        if (server != null) {
            try {
                server.close(); // asks the server to exit, then stops the container
            } catch (Exception e) {
                logger.debug("error closing docker prediction server", e);
            }
            server = null;
        }
        if (containerLogs != null) {
            try {
                containerLogs.close();
            } catch (Exception e) {}
            containerLogs = null;
        }
        if (containerID != null && dockerGateway != null) {
            try {
                dockerGateway.stopContainer(containerID);
            } catch (Exception e) {}
        }
        this.containerID = null;
        if (ownedDataDir != null) {
            ownedDataDir.close();
            ownedDataDir = null;
        }
        if (dataDir != null) {
            deleteSilently(dataDir.resolve(PredictionServer.SCRIPT_NAME));
            deleteSilently(dataDir);
        }
        this.dataDir = null;
        this.inputNames = null;
        this.outputNames = null;
    }

    @Override
    public String getHintText() {
        return "Deep Learning engine based on Docker. Requires Docker, see bacmman wiki install section.<br/>By default images are streamed to the container (see <em>Data Transfer</em>), and the next batch is sent while the current one is predicted.";
    }

    @Override
    public Parameter[] getParameters() {
        return parameters;
    }

    protected String getContainer() {
        String image = ensureImage();
        logger.debug("docker image: {}", image);
        try {
            List<UnaryPair<String>> mounts = new ArrayList<>();
            mounts.add(new UnaryPair<>(modelFile.getModelFile().getAbsolutePath(), "/model"));
            dataDir = getDataDirectory();
            mounts.add(new UnaryPair<>(dataDir.toString(), "/data"));
            return dockerGateway.createContainer(image, dockerShmSizeGb.getDoubleValue(), DLEngine.parseGPUList(dockerVisibleGPUList.getValue()), null, null, mounts.toArray(new UnaryPair[0]));
        } catch (RuntimeException e) {
            if (e.getMessage().toLowerCase().contains("permission denied")) {
                Core.userLog("Error trying to start container: permission denied. On linux try to run : >sudo chmod 666 /var/run/docker.sock");
                logger.error("Error trying to start container: Permission denied. On linux try to run : >sudo chmod 666 /var/run/docker.sock", e);
            } else {
                Core.userLog("Error trying to start container");
                Core.userLog(e.getMessage());
                logger.error("Error trying to start container", e);
            }
            throw e;
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    protected String ensureImage() {
        DockerComplient dc = ParameterUtils.getFirstParameterFromParents(DockerComplient.class, dockerImage, false);
        dockerImage.refreshImageList();
        selectDefaultImageIfNecessary();
        DockerGateway.DockerImage currentImage = dockerImage.getValue();
        if (currentImage == null) throw new RuntimeException("No docker image available" + (dockerGateway.dockerStarted() ? "" : ": is Docker started ?"));
        if (!currentImage.isInstalled()) { // look for dockerfile and build it
            String dockerFilePath = null;
            Path dockerDir = null;
            try {
                String dockerfileName = currentImage.getFileName();
                String tag = formatDockerTag(dockerfileName);
                dockerDir = getLocalDirectory();
                dockerFilePath = dockerDir.resolve("DockerFile").toString();
                logger.debug("will build docker image: {} from dockerfile: {} @ {}", tag, dockerfileName, dockerFilePath);
                if (dc != null) Utils.extractResourceFile(dc.getClass(), "/dockerfiles/" + dockerfileName, dockerFilePath);
                else Utils.extractResourceFile(getClass(), "/dockerfiles/" + dockerfileName, dockerFilePath);
                Core.userLog("Building docker image: " + tag);
                Consumer<String> progressParser = m -> {
                    int[] prog = DockerGateway.parseBuildProgress(m);
                    if (prog !=null) Core.userLog("Build Progress: step " + prog[0] +" / "+ prog[1]);
                };
                return dockerGateway.buildImage(tag, new File(dockerFilePath), progressParser, Core::userLog, null);
            } catch (IOException e) {
                Core.userLog("Could not build docker image");
                logger.error("Error while extracting resources", e);
                throw new RuntimeException(e);
            } catch (RuntimeException e) {
                if (e.getMessage().toLowerCase().contains("permission denied")) {
                    Core.userLog("Could not build docker image: permission denied. On linux try to run : >sudo chmod 666 /var/run/docker.sock");
                    logger.error("Error connecting with Docker: Permission denied. On linux try to run : >sudo chmod 666 /var/run/docker.sock", e);
                }
                throw e;
            } finally {
                if (dockerFilePath != null && new File(dockerFilePath).exists()) new File(dockerFilePath).delete();
            }
        } else return currentImage.getTag();
    }

    protected Path getDataDirectory() throws IOException {
        if (ownedDataDir != null) ownedDataDir.close();
        ownedDataDir = dockerGateway.createDataDirectory(getOutputImageDirectory()); // in use until closed: leftovers can be removed safely
        return ownedDataDir.dir;
    }

    protected Path getOutputImageDirectory() {
        Experiment xp = ParameterUtils.getExperiment(modelFile); // any parameter should be in Experiment tree
        if (xp == null) throw new RuntimeException("No XP in parameter tree");
        return Paths.get(xp.getOutputImageDirectory());
    }

    protected Path getLocalDirectory() {
        Path dataDir = dockerGateway.getDataDirectory(getOutputImageDirectory()); // in the local directory for temporary files if set
        if (!Files.exists(dataDir)) {
            try {
                Files.createDirectories(dataDir);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
        return dataDir;
    }

    @Override
    public void configureFromMetadata(DLModelMetadata metadata) {
        String exportLib = metadata.getExportLibrary();
        if (exportLib!= null && !exportLib.isEmpty()) {
            try {
                Pair<String, int[]> tag = DockerGateway.parseVersion(exportLib);
                dockerImage.setImageRequirement(dockerImage.getImageName(), tag.key, tag.value, tag.value);
                DockerGateway.DockerImage im = dockerImage.getAllImages().filter(DockerGateway.DockerImage::isInstalled).findFirst().orElse(dockerImage.getAllImages().findFirst().orElse(null));
                dockerImage.setValue(im);
            } catch (Exception e) {}
        }
    }

}
