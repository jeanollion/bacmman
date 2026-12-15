package bacmman.plugins.plugins.spot_models;

import bacmman.configuration.parameters.*;
import bacmman.data_structure.SegmentedObject;
import bacmman.plugins.Hint;
import bacmman.plugins.SpotPositionProjection;
import bacmman.plugins.SpotProbabilityModel;
import bacmman.plugins.plugins.segmenters.BackgroundEstimation;
import bacmman.plugins.plugins.trackers.GenericTracker;
import bacmman.plugins.plugins.trackers.nested_spot_tracker.SpotFeatures;
import bacmman.processing.optimization.LogisticModel;
import bacmman.processing.optimization.LogisticModelParameter;

import java.util.List;
import java.util.Map;

/**
 * Logistic model of spot features (calibrated log-odds that a spot candidate is a true spot): intensity features at several scales (see {@link SpotFeatures}), normalized by the background of the bacterium that contains the spot. Every statistic is measured at every scale (no reference scale); the scale-space features summarize them at the scale of each spot.
 * The features are computed by the tracker (GenericTracker), which knows the bacteria and the distances between spots: this plugin holds the settings of the features and the model (stored in the configuration)
 * <br>Findings (2026-12, SpotFeatureStudy: 213,448 candidate spots, 25,959 curated, of fluo151127, fluo160428 (long) and 63ME121R (short, spots only), SubtractBackground pre-filter, candidates of the spot segmenter with seed thresholds x0.7; 5 folds of whole link components; held-out mean log-likelihood, AUC saturates at ≈ 0.99):
 * <ul>
 *     <li>Noise normalization of the maps (correlated noise model, see SpotFeatures): +0.003 for every feature set (e.g. G Hs Hw ratio + slog G + sq size, scales 1–4: -0.0664 vs -0.0694 with the theoretical white-noise scale factors)</li>
 *     <li>Signed log of the gaussian scale-space maxima: the largest gain (+0.0037 on G Hs Hw ratio, stable sign over folds); the raw maxima must be kept with it (slog only: -0.0025). Square of the log size: +0.0003</li>
 *     <li>Transforms (with the two inputs above, scales 1–4): G L -0.0680, G L SI -0.0669, G Hs Hw -0.0669, G Hs Hw ratio -0.0664, + Hgeo -0.0662, + RS -0.0660, all -0.0657: the hessian eigenvalues and their ratio carry the shape information; Hgeo and RS add ≤ 0.0004 for 24 features</li>
 *     <li>Scales: 1–4 -0.0664, 1–3 -0.0675, 1–2.5 -0.0689</li>
 *     <li>Other derived inputs on G Hs Hw ratio (blob / RS / G scale and values at these scales, scale-space min / max of Hs, Hw, Hratio, SI, SI x L, slog of the laplacian maximum, size relative to the blob scale): none adds more than 0.0001, all together +0.0003; size hinges extrapolate to infinite log-odds</li>
 *     <li>Defaults chosen from these results: GAUSSIAN, HESSIAN_EIGENVALUES, HESSIAN_RATIO at scales 1–4 by 0.5, with the scale-space features, the signed log of the gaussian scale-space maxima and the square of the log size (91 features); the default model is fitted on all the data above (L2 = 1; in sample log-likelihood -0.066 / -0.074 / -0.060, see DefaultModelsFromExport)</li>
 *     <li>Sliding-window estimation of the intensity noise (per-cell SD replaced by the median over neighbouring frames): no gain in spot detection (spot segmenter benchmark), not used</li>
 * </ul>
 */
public class LogisticSpotModel implements SpotProbabilityModel, Hint {
    public enum TRANSFORM {GAUSSIAN, LAPLACIAN, HESSIAN_SHAPE_INDEX, RADIAL_SYMMETRY, HESSIAN_EIGENVALUES, HESSIAN_PRODUCT, HESSIAN_RATIO}
    public enum STATISTIC {CENTER, MEDIAN, MAX}
    final MultipleEnumChoiceParameter<TRANSFORM> transforms = (MultipleEnumChoiceParameter<TRANSFORM>) new MultipleEnumChoiceParameter<>("Transforms", TRANSFORM.values(), Enum::name, TRANSFORM.GAUSSIAN, TRANSFORM.HESSIAN_EIGENVALUES, TRANSFORM.HESSIAN_RATIO).setHint("Transforms of the pre-filtered image whose values are features:<ul><li>GAUSSIAN: brightness of the spot</li><li>LAPLACIAN: contrast of the spot with its surroundings, and blob scale (scale at which the scale-normalized laplacian is maximal)</li><li>HESSIAN_SHAPE_INDEX: shape of the intensity profile (shape index of the hessian, from its two eigenvalues): -1 for a round spot, -0.5 for an elongated structure (e.g. the bright border of a cell). Independent of the intensity: complements the laplacian, which is the sum of the eigenvalues</li><li>RADIAL_SYMMETRY: how much the intensity gradients around the spot point to its center (round spots stand out, edges and noise less). Technical: fast radial symmetry transform at the radius that matches the scale (r = s / √0.75), scale-normalized</li><li>HESSIAN_EIGENVALUES: how sharply the intensity falls off from the spot in its steepest (Hs) and flattest (Hw) directions. Hw is high only for round spots, not for elongated structures such as the bright border of a cell. Technical: eigenvalues of the scale-normalized hessian with the sign of the laplacian (Hs + Hw = L)</li><li>HESSIAN_PRODUCT: high only when the intensity falls off in all directions (round, bright spot). Technical: √(Hs Hw) (positive parts): square root of the scale-normalized determinant of the hessian</li><li>HESSIAN_RATIO: roundness of the spot, independent of its brightness: 1 round, 0 elongated. Technical: Hw / Hs in [-1, 1] (-1 if Hs &le; 0)</li></ul>");
    final ArrayNumberRangeParameter featureScales = new ArrayNumberRangeParameter("Feature Scales", 2, 1, 4, 0.5, 0.5, 10).setHint("Sizes (in pixels) at which the spot is observed, from <em>Min</em> to <em>Max</em> by <em>Step</em>: small scales capture the center of the spot, large scales its surroundings. More scales give the model more information but need more curated data to be fitted. Changing them requires fitting the model again (possible on the default dataset for scales between 1 and 4 in steps of 0.5).<br />Technical: scales of the gaussian / laplacian / hessian transforms whose values are features of the model; the blob scale is computed among them. Configurations saved with an explicit list of scales are converted to the range that contains them");
    final MultipleEnumChoiceParameter<STATISTIC> statistics = (MultipleEnumChoiceParameter<STATISTIC>) new MultipleEnumChoiceParameter<>("Statistics", STATISTIC.values(), Enum::name, STATISTIC.values()).setHint("What is measured on the spot, at every scale:<ul><li>CENTER: value at the center of the spot</li><li>MEDIAN: median over the spot: less sensitive to noise and to the exact position of the center, but depends on the contour of the spot</li><li>MAX: maximal value over the spot: robust when the center is not at the brightest point</li></ul>More statistics give the model more information but need more curated data to be fitted. Changing them requires fitting the model again.<br />Technical: computed for each feature scale and each transform (the hessian shape index has no maximum)");
    final BooleanParameter scaleSpace = new BooleanParameter("Scale-Space Features", true).setHint("Adds measurements taken at the size of each spot: the strongest response over all scales, and the brightness and shape at the scale that best matches the spot. They let the model compare small and large spots fairly, which per-scale measurements alone cannot do. Changing this option requires fitting the model again.<br />Technical: for each statistic, maximum over the feature scales of the laplacian (blob response) and of the gaussian (signal-to-noise ratio, maximal at the size of the spot), with the signed logarithm of the latter (sign(x) log(1 + |x|): with the maximum itself, a saturating function of the signal-to-noise ratio), and gaussian / shape index at the blob scale. Non-linear functions of the per-scale features that a logistic model cannot compute itself; computed from them, so they are available in the default dataset for any range of scales it contains");
    final BackgroundEstimation background = new BackgroundEstimation().setMethod(BackgroundEstimation.METHOD.MODE_FIT);
    final LogisticModelParameter model = new LogisticModelParameter("Logistic Model", "Logistic model of the spot features. Features, in this order: " + featureDescription());

    public LogisticSpotModel() {
        LogisticModel def = GenericTracker.defaultLogisticModel("default_spot_model.json");
        if (def != null) model.setModel(def).setSettings(featureSettings()); // fitted with the default settings
        model.setExpectedFeatures(this::featureNames).setExpectedSettings(this::featureSettings);
    }

    /**
     * @return names of the features of the model (see {@link SpotFeatures})
     */
    public String[] featureNames() {
        return SpotFeatures.featureNames(getFeatureConfig());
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
        return "logarithm of the size and its square, blob scale among the feature scales (scale of maximal laplacian), scale-space features (for each statistic: maximum over the scales of the gaussian and laplacian, signed logarithm of the gaussian maximum, gaussian and shape index at the blob scale), then for each scale: gaussian, laplacian and hessian shape index values at the center (G s, L s, SI s), medians over the spot (G median s, L median s, SI median s) and maxima over the spot (G max s, L max s), radial symmetry (RS s, RS median s, RS max s), according to <em>Transforms</em> and <em>Statistics</em>";
    }

    /** @return the settings of the spot features */
    public SpotFeatures.Config getFeatureConfig() {
        SpotFeatures.Config c = new SpotFeatures.Config();
        List<TRANSFORM> t = transforms.getSelectedItems();
        c.gaussian = t.contains(TRANSFORM.GAUSSIAN);
        c.laplacian = t.contains(TRANSFORM.LAPLACIAN);
        c.hessian = t.contains(TRANSFORM.HESSIAN_SHAPE_INDEX);
        c.radialSymmetry = t.contains(TRANSFORM.RADIAL_SYMMETRY);
        c.eigenvalues = t.contains(TRANSFORM.HESSIAN_EIGENVALUES);
        c.hessianProduct = t.contains(TRANSFORM.HESSIAN_PRODUCT);
        c.hessianRatio = t.contains(TRANSFORM.HESSIAN_RATIO);
        List<STATISTIC> st = statistics.getSelectedItems();
        c.center = st.contains(STATISTIC.CENTER);
        c.median = st.contains(STATISTIC.MEDIAN);
        c.max = st.contains(STATISTIC.MAX);
        c.scales = featureScales.getArrayDouble();
        c.scaleSpace = scaleSpace.getSelected();
        c.background = background;
        return c;
    }

    /** @param scales feature scales: replaced by the range that contains them (from the smallest to the largest value, by the largest step that produces all of them) */
    public LogisticSpotModel setFeatures(TRANSFORM[] transforms, STATISTIC[] statistics, double... scales) {
        this.transforms.setSelectedItems(transforms);
        this.statistics.setSelectedItems(statistics);
        featureScales.setFromValues(scales);
        return this;
    }

    /**
     * @param featureNames names of the features computed by the tracker
     * @return the model stored in the configuration, null if it is not fitted for these features
     */
    public LogisticModel getModel(String[] featureNames) {
        return model.getModel(featureNames);
    }

    public LogisticSpotModel setScaleSpaceFeatures(boolean scaleSpace) {
        this.scaleSpace.setSelected(scaleSpace);
        return this;
    }

    public LogisticSpotModel setModel(LogisticModel m) {
        model.setModel(m);
        return this;
    }

    @Override
    public Map<SegmentedObject, Prediction> predict(int spotObjectClass, List<SegmentedObject> parentTrack, SpotPositionProjection defaultProjection) {
        throw new UnsupportedOperationException("LogisticSpotModel: the spot features are computed by the tracker (GenericTracker)");
    }

    @Override
    public int vectorDimension() {
        return 0;
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{transforms, featureScales, statistics, scaleSpace, background.getParameter(), model.getParameter()};
    }

    @Override
    public String getHintText() {
        return "Gives the probability that each detected spot is a true spot, from measurements of the spot (brightness, contrast with its surroundings, size, shape, at several scales). It is used by the linking algorithm to remove false spots while keeping faint true ones (<em>Object Score</em>: PROBABILITY_MODEL).<br />" +
                "A model fitted on curated spots of reference mother-machine datasets is provided. For other data, fit it on your curated data (Parameter Tuning tab), or on the default dataset (right-click on <em>Logistic Model</em>). When the measurements are changed (transforms, scales, statistics, background), the model must be fitted again: it is shown as invalid until then.<br />" +
                "<br />Technical: logistic model giving the calibrated log-odds that a spot candidate is a true spot. Features: " + featureDescription() + ". Every statistic is measured at every scale (no reference scale); the scale-space features summarize them at the scale of each spot. Intensity values are signal-to-noise ratios: the intensity is normalized by the background of the bacterium that contains the spot, and each transform at each scale by its own noise, predicted from the spatial correlation of the background noise estimated on all the bacteria of the track (no position feature, and not the quality given by the segmenter: the model replaces it). The features are computed by GenericTracker; the settings that change a feature are part of its name (transform, statistic, scale), except the background estimation, stored with the fitted model. A model fitted on a part of the features (e.g. on the default dataset, which does not contain all scales) is a fallback model: usable, the other features are ignored";
    }
}
