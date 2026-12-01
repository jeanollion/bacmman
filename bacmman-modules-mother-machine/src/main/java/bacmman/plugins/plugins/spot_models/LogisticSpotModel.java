package bacmman.plugins.plugins.spot_models;

import bacmman.configuration.parameters.*;
import bacmman.data_structure.SegmentedObject;
import bacmman.plugins.Hint;
import bacmman.plugins.SpotPositionProjection;
import bacmman.plugins.SpotProbabilityModel;
import bacmman.plugins.plugins.segmenters.BackgroundEstimation;
import bacmman.plugins.plugins.trackers.DistanceTracker;
import bacmman.plugins.plugins.trackers.nested_spot_tracker.SpotFeatures;
import bacmman.processing.optimization.LogisticModel;
import bacmman.processing.optimization.LogisticModelParameter;

import java.util.List;
import java.util.Map;

/**
 * Logistic model of spot features (calibrated log-odds that a spot candidate is a true spot): intensity features at several scales (see {@link SpotFeatures}), normalized by the background of the bacterium that contains the spot, and optionally features of the spots of the previous and next frames.
 * The features are computed by the tracker (DistanceTracker), which knows the bacteria and the distances between spots: this plugin holds the settings of the features and the model (stored in the configuration)
 */
public class LogisticSpotModel implements SpotProbabilityModel, Hint {
    public enum TRANSFORM {GAUSSIAN, LAPLACIAN, HESSIAN_SHAPE_INDEX}
    public enum VALUES {CENTER, MEDIAN, CENTER_AND_MEDIAN}
    final MultipleEnumChoiceParameter<TRANSFORM> transforms = (MultipleEnumChoiceParameter<TRANSFORM>) new MultipleEnumChoiceParameter<>("Transforms", TRANSFORM.values(), Enum::name, TRANSFORM.GAUSSIAN, TRANSFORM.LAPLACIAN).setHint("Transforms of the pre-filtered image whose values are features:<ul><li>GAUSSIAN: brightness of the spot</li><li>LAPLACIAN: contrast of the spot with its surroundings, and blob scale (scale at which the scale-normalized laplacian is maximal)</li><li>HESSIAN_SHAPE_INDEX: shape of the intensity profile (shape index of the hessian, from its two eigenvalues): -1 for a round spot, -0.5 for an elongated structure (e.g. the bright border of a cell). Independent of the intensity: complements the laplacian, which is the sum of the eigenvalues</li></ul>");
    final ArrayNumberParameter featureScales = new ArrayNumberParameter("Feature Scales", 0, new BoundedNumberParameter("Scale", 2, 2, 0.5, 10)).setSorted(true).setValue(1, 1.5, 2, 2.5, 3).setHint("Sizes (in pixels) at which the spot is observed: small scales capture the center of the spot, large scales its surroundings. More scales give the model more information but need more curated data to be fitted. Changing them requires fitting the model again (possible on the default dataset for scales between 1 and 4 in steps of 0.5).<br />Technical: scales of the gaussian / laplacian / hessian transforms whose values are features of the model; the blob scale is computed among them");
    final EnumChoiceParameter<VALUES> values = new EnumChoiceParameter<>("Values", VALUES.values(), VALUES.CENTER).setHint("Which values are measured at each scale: at the CENTER of the spot, the MEDIAN over the spot, or both. The median is less sensitive to noise and to the exact position of the center, but depends on the contour of the spot");
    final BoundedNumberParameter gaussianScale = new BoundedNumberParameter("Reference Smooth Scale", 1, 1, 0, 10).setHint("Size (pixels) of the smoothing used for the reference brightness of the spot (median and maximal values over the spot). Changing it requires fitting the model again.<br />Technical: scale of the gaussian transform of the features G median s and G max s (the scale is part of their name)");
    final BoundedNumberParameter laplacianScale = new BoundedNumberParameter("Reference Laplacian Scale", 1, 2, 1, 10).setHint("Size (pixels) of the contrast filter used for the reference contrast of the spot (median value over the spot). Changing it requires fitting the model again (e.g. on the default dataset: right-click on the model).<br />Technical: scale of the laplacian transform of the feature L median s (the scale is part of its name)");
    final BackgroundEstimation background = new BackgroundEstimation().setMethod(BackgroundEstimation.METHOD.MODE_FIT);
    final BooleanParameter temporalFeatures = new BooleanParameter("Temporal Features", false).setHint("If set, the probability of a spot also depends on the spots of the previous and next frames (a spot with a bright neighbour in the next frame is more likely true).<br />Off by default: the probability of a spot then depends only on the spot itself, and temporal consistency is given by the linking algorithm (link costs). With temporal features, the evidence of the neighbouring spots is also in the probability of the spot, i.e. counted twice by a linking algorithm that rewards links.<br />Technical: whether a spot can be linked, the highest median gaussian value of these spots and the distance to the closest one (in units of the distance scale of the linking algorithm)");
    final LogisticModelParameter model = new LogisticModelParameter("Logistic Model", "Logistic model of the spot features. Features, in this order: " + featureDescription());

    public LogisticSpotModel() {
        LogisticModel def = DistanceTracker.defaultLogisticModel("default_spot_model.json");
        if (def != null) model.setModel(def).setSettings(featureSettings()); // fitted with the default settings
        model.setExpectedFeatures(this::featureNames).setExpectedSettings(this::featureSettings);
    }

    /**
     * @return names of the features of the model: intensity features (see {@link SpotFeatures}) then, if <em>Temporal Features</em> is selected, temporal features ({@link DistanceTracker#TEMPORAL_FEATURES})
     */
    public String[] featureNames() {
        java.util.List<String> f = new java.util.ArrayList<>(java.util.Arrays.asList(SpotFeatures.featureNames(getFeatureConfig())));
        if (temporalFeatures()) f.addAll(java.util.Arrays.asList(DistanceTracker.TEMPORAL_FEATURES));
        return f.toArray(new String[0]);
    }

    /** @return settings of the computation of the features that are not given by their names: background estimation (the scales are in the names) */
    public String featureSettings() {
        return "Background=" + background.describe();
    }

    /** @return null if the stored model is fitted for the features of the current settings, otherwise the reason why it is not */
    public String getModelStatus() {
        return model.getStatus(featureNames());
    }

    public LogisticModelParameter getModelParameter() {
        return model;
    }

    static String featureDescription() {
        return "median gaussian (G median s), median laplacian (L median s) and maximal gaussian (G max s) values at the reference scales s, logarithm of the size, blob scale among the feature scales, then for each scale: gaussian, laplacian and hessian shape index values at the center (G s, L s, SI s) and medians (G median s, L median s, SI median s), according to <em>Transforms</em> and <em>Values</em>; then the temporal features if set (has previous, previous G median, previous distance, has next, next G median, next distance)";
    }

    /** @return the settings of the spot features */
    public SpotFeatures.Config getFeatureConfig() {
        SpotFeatures.Config c = new SpotFeatures.Config();
        List<TRANSFORM> t = transforms.getSelectedItems();
        c.gaussian = t.contains(TRANSFORM.GAUSSIAN);
        c.laplacian = t.contains(TRANSFORM.LAPLACIAN);
        c.hessian = t.contains(TRANSFORM.HESSIAN_SHAPE_INDEX);
        VALUES v = values.getSelectedEnum();
        c.center = !VALUES.MEDIAN.equals(v);
        c.median = !VALUES.CENTER.equals(v);
        c.scales = featureScales.getArrayDouble();
        c.gaussianScale = gaussianScale.getDoubleValue();
        c.laplacianScale = laplacianScale.getDoubleValue();
        c.background = background;
        return c;
    }

    public LogisticSpotModel setFeatures(TRANSFORM[] transforms, VALUES values, double... scales) {
        this.transforms.setSelectedItems(transforms);
        this.values.setSelectedEnum(values);
        featureScales.setValue(scales);
        return this;
    }

    /** @param smooth scale of the gaussian transform of the reference values (G median, G max)
     * @param laplacian scale of the laplacian transform of the reference value (L median) */
    public LogisticSpotModel setReferenceScales(double smooth, double laplacian) {
        gaussianScale.setValue(smooth);
        laplacianScale.setValue(laplacian);
        return this;
    }

    public boolean temporalFeatures() {
        return temporalFeatures.getSelected();
    }

    public LogisticSpotModel setTemporalFeatures(boolean temporal) {
        temporalFeatures.setSelected(temporal);
        return this;
    }

    /**
     * @param featureNames names of the features computed by the tracker
     * @return the model stored in the configuration, null if it is not fitted for these features
     */
    public LogisticModel getModel(String[] featureNames) {
        return model.getModel(featureNames);
    }

    public LogisticSpotModel setModel(LogisticModel m) {
        model.setModel(m);
        return this;
    }

    @Override
    public Map<SegmentedObject, Prediction> predict(int spotObjectClass, List<SegmentedObject> parentTrack, SpotPositionProjection defaultProjection) {
        throw new UnsupportedOperationException("LogisticSpotModel: the spot features are computed by the tracker (DistanceTracker)");
    }

    @Override
    public int vectorDimension() {
        return 0;
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{transforms, featureScales, values, gaussianScale, laplacianScale, background.getParameter(), temporalFeatures, model.getParameter()};
    }

    @Override
    public String getHintText() {
        return "Gives the probability that each detected spot is a true spot, from measurements of the spot (brightness, contrast with its surroundings, size, shape, at several scales). It is used by the linking algorithm to remove false spots while keeping faint true ones (<em>Object Selection</em>: PROBABILITY_MODEL).<br />" +
                "A model fitted on curated spots of reference mother-machine datasets is provided. For other data, fit it on your curated data (Parameter Tuning tab), or on the default dataset (right-click on <em>Logistic Model</em>). When the measurements are changed (transforms, scales, values, background), the model must be fitted again: it is shown as invalid until then.<br />" +
                "<br />Technical: logistic model giving the calibrated log-odds that a spot candidate is a true spot. Features: " + featureDescription() + ". Intensity values are normalized by the background of the bacterium that contains the spot (no position feature, and not the quality given by the segmenter: the model replaces it). The features are computed by DistanceTracker; the settings that change a feature are part of its name (scales), except the background estimation, stored with the fitted model. A model fitted on a part of the features (e.g. on the default dataset, which does not contain all scales) is a fallback model: usable, the other features are ignored";
    }
}
