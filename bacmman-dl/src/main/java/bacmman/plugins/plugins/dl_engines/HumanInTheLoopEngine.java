package bacmman.plugins.plugins.dl_engines;

import bacmman.configuration.parameters.*;
import bacmman.core.Core;
import bacmman.core.DockerGateway;
import bacmman.core.ProgressCallback;
import bacmman.data_structure.dao.UUID;
import bacmman.image.Image;
import bacmman.image.LazyImage5D;
import bacmman.image.LazyImage5DStack;
import bacmman.plugins.DLEngine;
import bacmman.plugins.Hint;
import bacmman.processing.ResizeUtils;
import bacmman.py_dataset.HDF5IO;
import bacmman.utils.FileIO;
import bacmman.utils.JSONUtils;
import ch.systemsx.cisd.hdf5.IHDF5Reader;
import ch.systemsx.cisd.hdf5.IHDF5Writer;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.ParseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Predictions of the model trained in a human-in-the-loop session (started from the training tab).
 * Prediction requests are written in the exchange directory of the active session (HDF5 files) and processed by the training
 * process between training steps, whatever runs it: docker container or python environment, on this computer or on a
 * remote host (the session relays requests and answers over ssh, see {@link bacmman.hitl.ExchangeRelay}).
 * Neither docker nor a model file is needed on this computer.
 */
public class HumanInTheLoopEngine implements DLEngine, Hint {
    private static final Logger logger = LoggerFactory.getLogger(HumanInTheLoopEngine.class);
    static final int LOOP_MS = 50;
    BoundedNumberParameter batchSize = new BoundedNumberParameter("Batch Size", 0, 0, 0, null).setHint("Number of images sent together in a prediction request. Reduce it if predictions fail for lack of memory. 0: all images at once");
    EnumChoiceParameter<Z_AXIS> zAxis = new EnumChoiceParameter<>("Z-Axis", Z_AXIS.values(), Z_AXIS.BATCH)
            .setHint("How Z planes are handled: <ul><li>BATCH: each plane is predicted as a 2D image (models trained in 2D)</li><li>Z: Z is the 3rd dimension of the images</li><li>CHANNEL: Z planes are used as channels (see <em>Channel Index</em>)</li></ul>");
    BoundedNumberParameter channelIdx = new BoundedNumberParameter("Channel Index", 0, 0, 0, null).setHint("Channel used when Z planes are used as channels");
    ConditionalParameter<Z_AXIS> zAxisCond = new ConditionalParameter<>(zAxis).setActionParameters(Z_AXIS.CHANNEL, channelIdx);
    FloatParameter initTimeout = new FloatParameter("Model Wait TimeOut", 60).setLowerBound(1).setHint("Maximum time (in s) to wait for the model when predicting for the first time. The model is available after the first training epoch, which starts when there are enough annotations");
    FloatParameter processTimeout = new FloatParameter("Processing TimeOut", 120).setLowerBound(1).setHint("Maximum time (in s) to wait for the result of a prediction request. Predictions are made between training steps; with a remote host, add the transfer time");
    Parameter[] parameters = {batchSize, zAxisCond, initTimeout, processTimeout};

    // state
    String[] inputNames, outputNames;
    Path exchangeDir;

    public HumanInTheLoopEngine setZAxis(Z_AXIS z) {
        zAxisCond.setActionValue(z);
        return this;
    }

    public Z_AXIS getZAxis() {
        return zAxisCond.getActionValue();
    }

    public HumanInTheLoopEngine setBatchSize(int batchSize) {
        this.batchSize.setValue(batchSize);
        return this;
    }

    public HumanInTheLoopEngine setChannelIndex(int channelIdx) {
        this.channelIdx.setValue(channelIdx);
        return this;
    }

    public HumanInTheLoopEngine setTimeouts(double initTimeoutS, double processTimeoutS) {
        this.initTimeout.setValue(initTimeoutS);
        this.processTimeout.setValue(processTimeoutS);
        return this;
    }

    /**
     * Reads the inputs / outputs of the model from the model specs written by the training process in the exchange directory of the active session
     */
    @Override
    public synchronized void init() {
        bacmman.hitl.HITLSession session = bacmman.hitl.HITLSession.getActive();
        if (session == null || !session.isRunning()) throw new RuntimeException("No active human-in-the-loop session: start it from the training tab");
        Path dir = session.getExchangeDir();
        if (inputNames != null && dir.equals(exchangeDir)) return;
        exchangeDir = dir;
        inputNames = null;
        outputNames = null;
        Path specs = dir.resolve("model_specs.json"), lock = dir.resolve("model_specs.lock");
        int nIterMax = (int)Math.ceil(1000 * initTimeout.getDoubleValue() / (double)LOOP_MS);
        for (int i = 0; i < nIterMax; ++i) {
            if (Files.exists(specs) && !Files.exists(lock)) {
                List<String> lines = FileIO.readFromFile(specs.toString(), s -> s, null);
                if (!lines.isEmpty()) {
                    try {
                        JSONObject o = JSONUtils.parse(lines.get(0));
                        inputNames = ((Stream<String>) ((JSONArray) o.get("inputs")).stream()).toArray(String[]::new);
                        outputNames = ((Stream<String>) ((JSONArray) o.get("outputs")).stream()).toArray(String[]::new);
                        return; // model specs are not deleted: shared by all engines
                    } catch (ParseException e) {
                        logger.debug("could not parse model specs", e);
                    }
                }
            }
            if (i == 0) Core.userLog("Waiting for the human-in-the-loop model (it is available after the first training epoch)...");
            sleep();
        }
        throw new RuntimeException("Timeout: the human-in-the-loop model is not available. Training starts when there are enough annotations, and the model is available after the first epoch");
    }

    @Override
    public Image[][][] process(Image[][]... inputNC) {
        return process(null, 0, inputNC);
    }

    @Override
    public synchronized Image[][][] process(ProgressCallback.SubProgress progress, double steps, Image[][]... inputNC) {
        init(); // the session may have changed (e.g. re-started)
        if (inputNC.length != inputNames.length) throw new RuntimeException("Provided input number is: " + inputNC.length + " while model expects : " + inputNames.length + " inputs");
        int nSamples = inputNC[0].length;
        for (int i = 1; i < inputNC.length; ++i) {
            if (inputNC[i].length != nSamples) throw new IllegalArgumentException("Input #" + i + " has #" + inputNC[i].length + " samples whereas input 0 has #" + nSamples + " samples");
        }
        int sizeZ = DLEngine.getSizeZ(inputNC);
        Z_AXIS z = zAxisCond.getActionValue();
        if (Z_AXIS.CHANNEL.equals(z)) {
            for (int i = 0; i < inputNC.length; ++i) inputNC[i] = ResizeUtils.setZtoChannel(inputNC[i], channelIdx.getIntValue());
        } else if (Z_AXIS.BATCH.equals(z) && sizeZ > 1) {
            for (int i = 0; i < inputNC.length; ++i) inputNC[i] = ResizeUtils.setZtoBatch(inputNC[i]);
            nSamples = inputNC[0].length;
        }
        int bs = batchSize.getIntValue();
        int increment = bs == 0 ? nSamples : (int) Math.max(1, Math.ceil(nSamples / Math.ceil((double) nSamples / bs)));
        Image[][][] res = new Image[outputNames.length][nSamples][];
        for (int idx = 0; idx < nSamples; idx += increment) {
            int idxMax = Math.min(idx + increment, nSamples);
            Image[][][] inputINC = new Image[inputNC.length][idxMax - idx][];
            for (int i = idx; i < idxMax; ++i) for (int in = 0; in < inputINC.length; ++in) inputINC[in][i - idx] = inputNC[in][i];
            Image[][][] pred = predict(inputINC);
            for (int i = idx; i < idxMax; ++i) for (int out = 0; out < res.length; ++out) res[out][i] = pred[out][i - idx];
            if (progress != null) progress.increment(steps * (idxMax - idx) / nSamples);
        }
        if (Z_AXIS.CHANNEL.equals(z)) {
            for (int i = 0; i < res.length; ++i) if (res[i][0].length > 1) res[i] = ResizeUtils.setChanneltoZ(res[i]);
        } else if (Z_AXIS.BATCH.equals(z) && sizeZ > 1) {
            for (int o = 0; o < res.length; ++o) res[o] = ResizeUtils.setBatchToZ(res[o], sizeZ);
        }
        return res;
    }

    /**
     * Writes a request file (inputs/&lt;input name&gt;) in the exchange directory, waits for the output file (outputs/&lt;output name&gt;) written by the training process
     */
    protected Image[][][] predict(Image[][][] inputINC) {
        String name = "hitl_inputs" + UUID.get().toHexString() + ".h5";
        Path in = exchangeDir.resolve(name), lock = exchangeDir.resolve(name.replace("h5", "lock"));
        Path out = exchangeDir.resolve(name.replace("inputs", "outputs")), error = exchangeDir.resolve(name.replace("h5", "error"));
        FileIO.writeToFile(lock.toString(), Stream.of("").collect(Collectors.toList()), s -> s); // the request is processed once the lock is removed
        IHDF5Writer writer = HDF5IO.getWriter(in.toFile(), false);
        try {
            for (int i = 0; i < inputNames.length; ++i) HDF5IO.saveImage(new LazyImage5DStack(inputNames[i], inputINC[i]), writer, "inputs/" + inputNames[i], true, DockerGateway.hasShm() ? 0 : 4);
        } finally {
            writer.close();
        }
        deleteSilently(lock);
        bacmman.hitl.HITLSession session = bacmman.hitl.HITLSession.getActive();
        bacmman.hitl.ExchangeRelay relay = session == null ? null : session.getRelay();
        if (relay != null) relay.requestWritten(in, (long)(1000 * processTimeout.getDoubleValue())); // training process on another computer: the request is sent and the output received by the relay
        int nIterMax = (int)Math.ceil(1000 * processTimeout.getDoubleValue() / (double)LOOP_MS), openFailures = 0;
        try {
            for (int t = 0; t < nIterMax; ++t) {
                if (Files.exists(out)) {
                    IHDF5Reader reader;
                    try {
                        reader = HDF5IO.getReader(out.toFile());
                    } catch (Exception e) { // file may be transiently locked right after it is renamed
                        if (++openFailures * LOOP_MS >= 10000) throw new RuntimeException(e);
                        sleep();
                        continue;
                    }
                    try {
                        Image[][][] resONC = new Image[outputNames.length][][];
                        for (int i = 0; i < outputNames.length; ++i) resONC[i] = toImageArray(HDF5IO.readDatasetLazy(reader, "outputs/" + outputNames[i], true));
                        return resONC;
                    } finally {
                        reader.close();
                    }
                } else if (Files.exists(error)) {
                    List<String> lines = FileIO.readFromFile(error.toString(), s -> s, null);
                    throw new RuntimeException("Human-in-the-loop prediction failed: " + String.join("\n", lines));
                }
                sleep();
            }
            throw new RuntimeException("Human-in-the-loop prediction: no answer after " + processTimeout.getDoubleValue() + " s (is training running?)");
        } finally {
            deleteSilently(in);
            deleteSilently(out);
            deleteSilently(error);
        }
    }

    static Image[][] toImageArray(LazyImage5D im) { // N, C
        Image[][] res = new Image[im.getSizeF()][im.getSizeC()];
        for (int c = 0; c < im.getSizeC(); ++c) for (int f = 0; f < im.getSizeF(); ++f) res[f][c] = im.getImage(f, c);
        return res;
    }

    static void sleep() {
        try {
            Thread.sleep(LOOP_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }

    static void deleteSilently(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException e) {}
    }

    @Override
    public int getNumOutputArrays() {
        return outputNames == null ? 0 : outputNames.length;
    }

    @Override
    public int getNumInputArrays() {
        return inputNames == null ? 0 : inputNames.length;
    }

    @Override
    public String[] getOutputNames() {return outputNames;}

    @Override
    public String[] getInputNames() {return inputNames;}

    @Override
    public DLEngine setOutputNumber(int outputNumber) {
        return this;
    }

    @Override
    public DLEngine setInputNumber(int inputNumber) {
        return this;
    }

    @Override
    public synchronized void close() { // the training process and the exchange directory are managed by the session
        exchangeDir = null;
        inputNames = null;
        outputNames = null;
    }

    @Override
    public int[] getGPUs() {
        return new int[0]; // predictions run in the training process, on its GPUs
    }

    @Override
    public Parameter[] getParameters() {
        return parameters;
    }

    @Override
    public String getHintText() {
        return "Predictions of the model being trained in a human-in-the-loop session (started from the training tab, Start > Start Human-in-the-loop training). They are made by the training process itself, between training steps, wherever it runs: Docker container or Python Environment, on this computer or on a remote host. Nothing needs to be installed on this computer (no Docker, no model file). The model is available after the first training epoch.";
    }
}
