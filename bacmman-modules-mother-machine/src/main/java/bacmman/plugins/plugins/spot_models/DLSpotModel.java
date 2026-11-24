package bacmman.plugins.plugins.spot_models;

import bacmman.configuration.parameters.*;
import bacmman.data_structure.SegmentedObject;
import bacmman.image.Image;
import bacmman.plugins.DLEngine;
import bacmman.plugins.Hint;
import bacmman.plugins.SpotPositionProjection;
import bacmman.plugins.SpotProbabilityModel;
import bacmman.plugins.plugins.segmenters.BackgroundEstimation;
import bacmman.plugins.plugins.spot_projection.BacteriaSpineProjection;
import bacmman.processing.spot_dnn.SpotCropExtractor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Spot classifier DNN (trained with SpotClassTraining, python module spot_class): predicts for each spot a calibrated log-odds of being a true spot and, optionally, a vector (embedding) of the spot.
 * Input: crops centred on the spot (see {@link SpotCropExtractor}), built by the same code as the training dataset (SpotCandidateCrops).
 * Model outputs: calibrated logit, shape (N, 1, 1, 1), and optionally the vector, shape (N, 1, 1, D)
 */
public class DLSpotModel implements SpotProbabilityModel, Hint {
    public static final Logger logger = LoggerFactory.getLogger(DLSpotModel.class);
    public enum SOURCE {PRE_FILTERED, RAW}

    PluginParameter<DLEngine> dlEngine = new PluginParameter<>("DLEngine", DLEngine.class, false).setEmphasized(true).addNewInstanceConfiguration(dle -> dle.setInputNumber(1).setOutputNumber(2)).setHint("Deep learning engine that runs the spot classifier (model exported by the SpotClassTraining trainer)");
    EnumChoiceParameter<SOURCE> source = new EnumChoiceParameter<>("Input Image", SOURCE.values(), SOURCE.PRE_FILTERED).setHint("Image cropped around each spot: PRE_FILTERED: pre-filtered image of the spot object class (the pre-filters must be those used when the training dataset was extracted); RAW: raw image of the channel of the spot object class");
    ChannelImageParameter otherChannels = new ChannelImageParameter("Additional Channels", new int[0]).setHint("Raw images of these channels are added as input channels, after the input image");
    ObjectClassParameter compartment = new ObjectClassParameter("Normalization Compartment", -1, true, false).setHint("Object class of the compartments (e.g. bacteria) inside which the background intensity is estimated for normalization; if none, the parent of the spots is used");
    BackgroundEstimation background = new BackgroundEstimation().setMethod(BackgroundEstimation.METHOD.MODE_FIT);
    BoundedNumberParameter cropSize = new BoundedNumberParameter("Crop Size", 0, 16, 4, 128).setHint("Size (pixels) of the crops: must be the input size of the model");
    BooleanParameter temporal = new BooleanParameter("Temporal Channels", false).setHint("Crops at t-1 and t+1 centred on the position of the spot projected into these frames are added (the model must have been trained with them)");
    PluginParameter<SpotPositionProjection> projection = new PluginParameter<>("Projection", SpotPositionProjection.class, true).setHint("Projection of the spot position into the neighbouring frames. If none is set, the projection of the tracker is used (NestedSpotTracker: along the bacteria spine, with the tracker's growth mode)");
    BooleanParameter availability = new BooleanParameter("Availability Channels", false).setHint("One constant channel per neighbouring frame (1 if the spot could be projected, 0 otherwise) is added after the crops");
    ConditionalParameter<Boolean> temporalCond = new ConditionalParameter<>(temporal).setActionParameters(true, projection, availability);
    BooleanParameter vectorOutput = new BooleanParameter("Vector Output", false).setHint("If the model has a second output (similarity vector of the spot), it is read and can be used by the link model (link features DISTANCE_PROBABILITY_VECTOR). Disabled by default");
    BoundedNumberParameter batchSize = new BoundedNumberParameter("Batch Size", 0, 4096, 1, null).setHint("Number of spots given to the engine at once");

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{dlEngine, source, otherChannels, compartment, background.getParameter(), cropSize, temporalCond, vectorOutput, batchSize};
    }

    int vectorDim = -1;

    @Override
    public int vectorDimension() {
        return vectorOutput.getSelected() ? Math.max(0, vectorDim) : 0;
    }

    public DLSpotModel setEngine(DLEngine engine) {
        dlEngine.setPlugin(engine);
        return this;
    }
    public DLSpotModel setCropSize(int size) {
        cropSize.setValue(size);
        return this;
    }
    public DLSpotModel setCompartment(int objectClassIdx) {
        compartment.setSelectedClassIdx(objectClassIdx);
        return this;
    }
    public DLSpotModel setSource(SOURCE s) {
        source.setSelectedEnum(s);
        return this;
    }
    public DLSpotModel setTemporal(boolean temporal, SpotPositionProjection projection, boolean availabilityChannels) {
        this.temporal.setSelected(temporal);
        if (projection != null) this.projection.setPlugin(projection);
        this.availability.setSelected(availabilityChannels);
        return this;
    }

    /**
     * @return crop extractor of this model for spots of class {@param spotObjectClass} (same parameters as the training dataset extraction)
     */
    public SpotCropExtractor cropExtractor(int spotObjectClass, List<SegmentedObject> parentTrack, SpotPositionProjection defaultProjection) {
        return cropExtractor(spotObjectClass, parentTrack, source.getSelectedEnum(), otherChannels.getSelectedIndices(), compartment.getSelectedClassIdx(), background, cropSize.getIntValue(), temporal.getSelected() ? (projection.isOnePluginSet() ? projection.instantiatePlugin() : defaultProjection) : null, availability.getSelected());
    }

    public static SpotCropExtractor cropExtractor(int spotObjectClass, List<SegmentedObject> parentTrack, SOURCE source, int[] otherChannels, int compartmentIdx, BackgroundEstimation background, int cropSize, SpotPositionProjection projection, boolean availability) {
        List<Function<SegmentedObject, Image>> sources = new ArrayList<>();
        if (SOURCE.PRE_FILTERED.equals(source)) sources.add(p -> p.getPreFilteredImage(spotObjectClass));
        else sources.add(p -> p.getRawImage(spotObjectClass));
        if (otherChannels != null) for (int c : otherChannels) sources.add(p -> p.getRawImageByChannel(c));
        Function<SegmentedObject, SegmentedObject> comp = compartmentIdx < 0 ? null : s -> BacteriaSpineProjection.containingCompartment(s.getParent(), SpotCropExtractor.center(s), s.getRegion(), compartmentIdx);
        if (projection != null) projection.configure(spotObjectClass, parentTrack);
        return new SpotCropExtractor(cropSize, sources, background, comp, projection, availability);
    }

    @Override
    public Map<SegmentedObject, Prediction> predict(int spotObjectClass, List<SegmentedObject> parentTrack, SpotPositionProjection defaultProjection) {
        List<SegmentedObject> spots = parentTrack.stream().flatMap(p -> {
            java.util.stream.Stream<SegmentedObject> s = p.getChildren(spotObjectClass);
            return s == null ? java.util.stream.Stream.empty() : s;
        }).collect(Collectors.toList());
        Map<SegmentedObject, Prediction> res = new HashMap<>(spots.size());
        if (spots.isEmpty()) return res;
        if (temporal.getSelected() && !projection.isOnePluginSet() && defaultProjection == null) throw new IllegalArgumentException("DLSpotModel: temporal channels require a projection");
        // during a parameter optimization, predictions (that only depend on the spots and on the parameters of this model) and the engine are cached
        String config = configKey(spotObjectClass, defaultProjection);
        Map<Object, Prediction> cache = bacmman.processing.optimization.OptimizationContext.isActive() ? bacmman.processing.optimization.OptimizationContext.get(Arrays.asList("DLSpotModel", config), java.util.concurrent.ConcurrentHashMap::new) : null;
        List<SegmentedObject> toPredict = new ArrayList<>();
        for (SegmentedObject o : spots) {
            Prediction p = cache == null ? null : cache.get(o.getRegion());
            if (p != null) {
                res.put(o, p);
                if (p.vector != null) vectorDim = p.vector.length;
            } else toPredict.add(o);
        }
        if (toPredict.isEmpty()) return res;
        SpotCropExtractor extractor = cropExtractor(spotObjectClass, parentTrack, defaultProjection);
        DLEngine engine = bacmman.processing.optimization.OptimizationContext.get(Arrays.asList("DLSpotModel engine", config), () -> {
            DLEngine e = dlEngine.instantiatePlugin();
            if (e == null) throw new IllegalArgumentException("DLSpotModel: no DL engine set");
            e.init();
            return e;
        }); // the engine is not closed (as DLObjectClassifier): engines may be shared and kept between calls
        int bs = batchSize.getIntValue();
        for (int start = 0; start < toPredict.size(); start += bs) {
            List<SegmentedObject> batch = toPredict.subList(start, Math.min(toPredict.size(), start + bs));
            Image[][] inputNC = batch.parallelStream().map(extractor::extract).toArray(Image[][]::new);
            Image[][][] out;
            synchronized (engine) {
                out = engine.process(inputNC);
            }
            if (out == null || out.length == 0 || out[0].length != batch.size()) throw new RuntimeException("DLSpotModel: invalid model output");
            int vIdx = vectorOutput.getSelected() && out.length > 1 ? 1 : -1;
            for (int i = 0; i < batch.size(); ++i) {
                double logit = out[0][i][0].getPixel(0, 0, 0);
                double[] v = null;
                if (vIdx > 0) {
                    Image[] vc = out[vIdx][i];
                    v = new double[vc.length];
                    for (int c = 0; c < vc.length; ++c) v[c] = vc[c].getPixel(0, 0, 0);
                    vectorDim = v.length;
                }
                Prediction p = new Prediction(logit, v);
                res.put(batch.get(i), p);
                if (cache != null) cache.put(batch.get(i).getRegion(), p);
            }
        }
        return res;
    }

    String configKey(int spotObjectClass, SpotPositionProjection defaultProjection) {
        StringBuilder sb = new StringBuilder().append(spotObjectClass);
        for (Parameter p : getParameters()) sb.append(';').append(p.toJSONEntry());
        if (temporal.getSelected() && !projection.isOnePluginSet() && defaultProjection != null) for (Parameter p : defaultProjection.getParameters()) sb.append(';').append(p.toJSONEntry());
        return sb.toString();
    }

    @Override
    public String getHintText() {
        return "Spot classifier DNN (trained with the <em>SpotClassTraining</em> trainer): predicts for each spot a calibrated log-odds of being a true spot (used as spot quality, e.g. by NestedSpotTracker with ILPLinker: quality threshold 0, slope 1), and optionally a vector of the spot used by the link probability model.<br />The input crops are centred on the spot center and normalized by the background intensity (MEAN, SD) of the compartment (e.g. bacterium) that contains the spot. All parameters must be those of the extraction of the training dataset";
    }
}
