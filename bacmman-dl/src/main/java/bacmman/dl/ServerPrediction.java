package bacmman.dl;

import bacmman.configuration.parameters.ArrayNumberParameter;
import bacmman.core.ProgressCallback;
import bacmman.dl.wsl.ArrayCodec;
import bacmman.dl.wsl.ArrayCodec.ArraySpec;
import bacmman.dl.wsl.ArrayCodec.DType;
import bacmman.image.Image;
import bacmman.plugins.DLEngine;
import bacmman.processing.ImageOperations;
import bacmman.processing.ResizeUtils;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Predictions with a {@link PredictionServer}, shared by the engines that use it (WSLEngine, UnixEngine, DockerEngine).
 * Batches are sent by another thread, so that the next batch is transferred while the current one is processed.
 */
public class ServerPrediction {
    private static final Logger logger = LoggerFactory.getLogger(ServerPrediction.class);
    public static final long MAX_REQUEST_BYTES = 1L << 30; // batches are split so that a request stays below 1 GiB

    public static class LoadedModel {
        public final String[] inputNames, outputNames;
        public final JSONObject header;
        LoadedModel(String[] inputNames, String[] outputNames, JSONObject header) {
            this.inputNames = inputNames;
            this.outputNames = outputNames;
            this.header = header;
        }
    }

    /**
     * Sends the load command and waits for the model signature
     * @param modelPath path of the model as seen by the server
     */
    public static LoadedModel loadModel(PredictionServer server, String modelPath, double timeoutSeconds) throws java.io.IOException {
        JSONObject load = new JSONObject();
        load.put("cmd", "load");
        load.put("model", modelPath);
        server.send(load, null, null);
        PredictionServer.Message m = server.receive(timeoutSeconds, "loading the model");
        String[] inputNames = toStringArray(m.header.get("inputs"));
        String[] outputNames = toStringArray(m.header.get("outputs"));
        if (inputNames.length == 0 || outputNames.length == 0) throw new RuntimeException("invalid model signature: no input or output");
        return new LoadedModel(inputNames, outputNames, m.header);
    }

    static String[] toStringArray(Object jsonArray) {
        if (jsonArray == null) return new String[0];
        JSONArray a = (JSONArray) jsonArray;
        String[] res = new String[a.size()];
        for (int i = 0; i < res.length; ++i) res[i] = String.valueOf(a.get(i));
        return res;
    }

    /**
     * Z-axis handling, inputs batch size, then prediction, as in TF2Engine
     * @param onError called when an error occurred (e.g. to close the server so that it restarts at next call)
     */
    public static Image[][][] process(PredictionServer server, String[] inputNames, String[] outputNames, Image[][][] inputNC,
                                      DLEngine.Z_AXIS zAxis, int channelIdx, int batchSize, List<boolean[]> flips, boolean halfPrecision,
                                      double timeoutSeconds, ProgressCallback.SubProgress progress, double steps, Runnable onError) {
        if (inputNC.length != inputNames.length) throw new IllegalArgumentException("Invalid number of inputs. Expected: " + inputNames.length + " provided: " + inputNC.length);
        int nSamples = inputNC[0].length;
        for (int i = 1; i < inputNC.length; ++i) {
            if (inputNC[i].length != nSamples) throw new IllegalArgumentException("Input #" + i + " has #" + inputNC[i].length + " samples whereas input 0 has #" + nSamples + " samples");
        }
        int sizeZ = DLEngine.getSizeZ(inputNC);
        switch (zAxis) {
            case Z:
            default:
                break;
            case CHANNEL:
                for (int i = 0; i < inputNC.length; ++i) inputNC[i] = ResizeUtils.setZtoChannel(inputNC[i], channelIdx);
                break;
            case BATCH:
                if (sizeZ > 1) {
                    for (int i = 0; i < inputNC.length; ++i) inputNC[i] = ResizeUtils.setZtoBatch(inputNC[i]);
                    nSamples = inputNC[0].length;
                }
                break;
        }
        Image[][][] res = predict(server, inputNames, outputNames, inputNC, nSamples, batchSize, flips, halfPrecision, timeoutSeconds, progress, steps, onError);
        switch (zAxis) {
            case Z:
            default:
                break;
            case CHANNEL:
                for (int i = 0; i < res.length; ++i) {
                    if (res[i][0].length > 1) res[i] = ResizeUtils.setChanneltoZ(res[i]);
                }
                break;
            case BATCH:
                if (sizeZ > 1) {
                    for (int o = 0; o < res.length; ++o) res[o] = ResizeUtils.setBatchToZ(res[o], sizeZ);
                }
                break;
        }
        return res;
    }

    static class Job {
        final int id, from, to;
        final boolean[] flipXYZ;
        final boolean lastOfBatch;
        Job(int id, int from, int to, boolean[] flipXYZ, boolean lastOfBatch) {
            this.id = id;
            this.from = from;
            this.to = to;
            this.flipXYZ = flipXYZ;
            this.lastOfBatch = lastOfBatch;
        }
    }

    /**
     * @param batchSize 0: all samples (requests are limited to {@link #MAX_REQUEST_BYTES})
     * @param flips null (no flip) followed by flips to average (see {@link #getFlipVariants(ArrayNumberParameter)}); null: no flip
     */
    public static Image[][][] predict(PredictionServer server, String[] inputNames, String[] outputNames, Image[][][] inputNC, int nSamples,
                                      int batchSize, List<boolean[]> flips, boolean halfPrecision, double timeoutSeconds,
                                      ProgressCallback.SubProgress progress, double steps, Runnable onError) {
        if (flips == null || flips.isEmpty()) flips = Collections.singletonList(null);
        DType[] inputTypes = new DType[inputNC.length];
        long bytesPerSample = 0;
        for (int i = 0; i < inputNC.length; ++i) {
            inputTypes[i] = ArrayCodec.inputType(inputNC[i]);
            bytesPerSample += ArrayCodec.byteCountPerSample(inputNC[i], inputTypes[i]);
        }
        int increment = batchSize <= 0 ? nSamples : (int) Math.max(1, Math.ceil(nSamples / Math.ceil((double) nSamples / batchSize)));
        int maxBySize = (int) Math.max(1, MAX_REQUEST_BYTES / Math.max(1, bytesPerSample));
        if (increment > maxBySize) increment = (int) Math.max(1, Math.ceil(nSamples / Math.ceil((double) nSamples / maxBySize)));
        List<Job> jobs = new ArrayList<>();
        int id = 0;
        for (int idx = 0; idx < nSamples; idx += increment) {
            int idxMax = Math.min(idx + increment, nSamples);
            for (int f = 0; f < flips.size(); ++f) jobs.add(new Job(++id, idx, idxMax, flips.get(f), f == flips.size() - 1));
        }
        String outType = halfPrecision ? DType.FLOAT16.name : DType.FLOAT32.name;
        // requests are sent by another thread: the next batch is transferred while the current one is processed
        AtomicReference<Throwable> sendError = new AtomicReference<>();
        Thread sender = new Thread(() -> {
            try {
                for (Job job : jobs) {
                    if (Thread.currentThread().isInterrupted()) return;
                    List<ArraySpec> specs = new ArrayList<>(inputNC.length);
                    List<byte[]> data = new ArrayList<>(inputNC.length);
                    for (int i = 0; i < inputNC.length; ++i) {
                        specs.add(new ArraySpec(inputNames[i], inputTypes[i], ArrayCodec.shape(inputNC[i], job.from, job.to)));
                        data.add(ArrayCodec.encode(inputNC[i], job.from, job.to, inputTypes[i], job.flipXYZ));
                    }
                    JSONObject header = new JSONObject();
                    header.put("cmd", "predict");
                    header.put("id", job.id);
                    header.put("out_dtype", outType);
                    server.send(header, specs, data);
                }
            } catch (Throwable t) {
                sendError.set(t);
            }
        }, "PredictionServer-sender");
        sender.setDaemon(true);
        sender.start();
        Image[][][] res = new Image[outputNames.length][nSamples][];
        long t0 = System.currentTimeMillis();
        try {
            for (Job job : jobs) {
                PredictionServer.Message m;
                try {
                    m = server.receive(timeoutSeconds, "predicting samples [" + job.from + "; " + job.to + ")");
                } catch (RuntimeException e) {
                    Throwable se = sendError.get();
                    if (se != null) throw new RuntimeException("Error sending images to the prediction server: " + se.getMessage(), se);
                    throw e;
                }
                Object rid = m.header.get("id");
                if (rid == null || ((Number) rid).intValue() != job.id) throw new RuntimeException("Unexpected response from the prediction server: id " + rid + " instead of " + job.id);
                if (m.data.size() != outputNames.length) throw new RuntimeException("The prediction server returned " + m.data.size() + " outputs instead of " + outputNames.length);
                for (int o = 0; o < outputNames.length; ++o) {
                    ArraySpec spec = m.specs.get(o);
                    if (job.flipXYZ == null) {
                        Image[][] imNC = ArrayCodec.decode(m.data.get(o), spec);
                        if (imNC.length != job.to - job.from) throw new RuntimeException("output " + outputNames[o] + ": " + imNC.length + " samples instead of " + (job.to - job.from));
                        for (int i = job.from; i < job.to; ++i) res[o][i] = imNC[i - job.from];
                    } else {
                        Image[][] target = new Image[job.to - job.from][];
                        for (int i = job.from; i < job.to; ++i) target[i - job.from] = res[o][i];
                        ArrayCodec.addTo(target, m.data.get(o), spec, job.flipXYZ);
                    }
                    m.data.set(o, null); // release memory
                }
                if (job.lastOfBatch) {
                    if (flips.size() > 1) { // average of summed flipped predictions
                        double norm = flips.size();
                        for (int o = 0; o < res.length; ++o) {
                            for (int i = job.from; i < job.to; ++i) {
                                for (Image im : res[o][i]) ImageOperations.affineOpMulAdd(im, im, 1 / norm, 0);
                            }
                        }
                    }
                    if (progress != null) progress.increment(steps * (job.to - job.from) / nSamples);
                }
            }
        } catch (RuntimeException e) {
            sender.interrupt();
            if (onError != null) onError.run(); // e.g. stops the server and unblocks the sender
            throw e;
        }
        try {
            sender.join(10000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        logger.debug("{} samples predicted in {}ms ({} requests)", nSamples, System.currentTimeMillis() - t0, jobs.size());
        return res;
    }

    /**
     * @return null (no flip) followed by the flips to average, as in TF2Engine
     */
    public static List<boolean[]> getFlipVariants(ArrayNumberParameter flip) {
        boolean[] f = new boolean[flip.getChildCount()];
        for (int i = 0; i < f.length; ++i) f[i] = flip.getChildAt(i).getValue().intValue() == 1;
        List<boolean[]> res = new ArrayList<>();
        res.add(null);
        if (f.length > 0 && f[0]) res.add(new boolean[]{true, false, false});
        if (f.length > 1 && f[1]) res.add(new boolean[]{false, true, false});
        if (f.length > 1 && f[0] && f[1]) res.add(new boolean[]{true, true, false});
        if (f.length > 2 && f[2]) res.add(new boolean[]{false, false, true});
        return Collections.unmodifiableList(res);
    }
}
