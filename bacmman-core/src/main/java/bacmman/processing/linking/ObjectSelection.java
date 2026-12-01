package bacmman.processing.linking;

import bacmman.configuration.parameters.*;
import bacmman.plugins.SpotProbabilityModel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Optional selection of objects by a linking algorithm (e.g. faint spots discarded unless they continue a track), shared by the linkers that support it ({@link bacmman.plugins.Linker#getObjectSelection()}).
 * The linker holds the choice and its parameters; the tracker computes the score of each object (its quality, or the log-odds of a probability model) and, with a link model, the features of the candidate links.
 * <ul>
 *     <li>NONE: all objects are kept</li>
 *     <li>QUALITY: the quality of the objects given by the tracker (e.g. by the segmenter)</li>
 *     <li>PROBABILITY_MODEL: calibrated log-odds that an object is true, given by a model plugin (e.g. a logistic model of spot features, or a neural network)</li>
 * </ul>
 * When objects are selected, the <em>Selection Rules</em> group holds the rules of the linker on the objects of each track and the secondary objects.
 * Linkers that use link probabilities (ILPLinker) also get a link model ({@link #getLinkModelParameter()}, placed by the linker with its linking parameters), whose features are restricted by the mode: the probabilities of the objects are only available with a probability model.
 */
public class ObjectSelection {
    public enum MODE {NONE, QUALITY, PROBABILITY_MODEL}
    public enum LINK_MODEL {NONE, DISTANCE, DISTANCE_PROBABILITY, DISTANCE_PROBABILITY_VECTOR}
    public enum VECTOR_DIFFERENCE {NORM, PER_COMPONENT}
    public enum SECONDARY {NONE, GAP_FILL, CONTINUATION, POST_STEP}
    public enum SECONDARY_REFERENCE {ALL, MEDIUM}

    final EnumChoiceParameter<MODE> mode = new EnumChoiceParameter<>("Object Selection", MODE.values(), MODE.NONE).setEmphasized(true).setHint("Whether the linking algorithm may discard objects, e.g. faint spots that are probably noise. With a selection, an uncertain object is kept only if it fits well in a track (e.g. it is linked to reliable objects), so that false detections are removed while faint true objects are kept.<ul><li>NONE: all objects are kept</li><li>QUALITY: uses the quality of the objects given by the tracker (e.g. computed by the segmenter)</li><li>PROBABILITY_MODEL: uses the probability that an object is a true object, given by a model (e.g. LogisticSpotModel: model of spot features fitted on curated data; DLSpotModel: neural network). Thresholds are then in log-odds units (0: probability 0.5)</li></ul>");
    // QUALITY
    final NumberParameter minQuality = new NumberParameter<>("Min. Quality", 3, 0).setEmphasized(true).setHint("Objects whose quality is below this value are always discarded. Lower it to give faint objects a chance to be kept (slower, as more objects are considered).<br />Technical: objects below this value are removed before linking");
    final PluginParameter<bacmman.plugins.ObjectQualityComputation> qualityComputation = new PluginParameter<>("Quality Computation", bacmman.plugins.ObjectQualityComputation.class, true).setHint("Optional computation of the quality of the objects by the tracker (e.g. SpotQualityComputation), instead of the quality given by the segmenter");
    final NumberParameter qualityThreshold = new NumberParameter<>("Quality Threshold", 3, 3.5).setEmphasized(true).setHint("Objects whose quality is at least this value are considered reliable. Objects between the minimal quality and this value are uncertain: they are kept only if the linking algorithm finds it worthwhile (e.g. they are linked to reliable objects). Raise it to be stricter with faint objects.<br />Technical: high-quality objects (quality &ge; threshold) and low-quality objects; used by the object rewards and the selection rules");
    // PROBABILITY_MODEL
    final PluginParameter<SpotProbabilityModel> model = new PluginParameter<>("Model", SpotProbabilityModel.class, false).setEmphasized(true).setHint("Model giving the probability that each object is a true object (e.g. LogisticSpotModel, fitted on curated data)");
    final NumberParameter minLogOdds = new NumberParameter<>("Min. Log-Odds", 3, -5).setEmphasized(true).setHint("Objects less likely than this are always discarded (-5: probability 0.007). Lower it to give very faint objects a chance (slower).<br />Technical: log-odds log(p / (1 - p)); objects below are removed before linking");
    final NumberParameter logOddsThreshold = new NumberParameter<>("Log-Odds Threshold", 3, 0).setEmphasized(true).setHint("Objects at least this likely are considered reliable (0: probability 0.5). Raise it to be stricter with uncertain objects.<br />Technical: log-odds of the high-quality objects, used by the object rewards and the selection rules");
    // secondary objects
    final EnumChoiceParameter<SECONDARY> secondary = new EnumChoiceParameter<>("Secondary Objects", SECONDARY.values(), SECONDARY.NONE).setHint("Gives a second chance to some objects that are below the minimal quality (the best of them, see <em>Secondary Ratio</em>): they can only be used to complete a track, e.g. to fill a frame where a cell was missed. Useful when true objects are sometimes very faint.<ul>" +
            "<li>NONE: not used</li>" +
            "<li>GAP_FILL: a secondary object is kept only if it fills a gap of a track (linked to a previous and to a next object)</li>" +
            "<li>CONTINUATION: a secondary object is kept only if it is linked to another object (it fills a gap or extends a track). Uncertain objects that continue a track are rewarded (see <em>Continuation Bonus</em>)</li>" +
            "<li>POST_STEP: after the linking, gaps of tracks are filled and tracks are extended with objects that were not kept (see <em>Max. Extension</em>). Faster: the secondary objects are not part of the optimization</li></ul>" +
            "Valid with both selection modes (quality and probability model)");
    final BoundedNumberParameter secondaryRatio = new BoundedNumberParameter("Secondary Ratio", 3, 0.5, 0, null).setHint("How many objects get a second chance, relative to the number of objects above the minimal quality (see <em>Ratio Reference</em>): e.g. 0.5: half as many. Higher values recover more faint objects but may add false ones and slow down the linking.<br />Technical: per parent track (e.g. a microchannel); the secondary objects are those of highest quality below the minimal quality. A number of objects is easier to set than a threshold, whose effect depends on the distribution of the qualities");
    final EnumChoiceParameter<SECONDARY_REFERENCE> secondaryReference = new EnumChoiceParameter<>("Ratio Reference", SECONDARY_REFERENCE.values(), SECONDARY_REFERENCE.ALL).setHint("Reference number of the <em>Secondary Ratio</em>. ALL: objects above the minimal quality. MEDIUM: only the uncertain ones (between the minimal quality and the quality threshold)");
    final BoundedNumberParameter continuationBonus = new BoundedNumberParameter("Continuation Bonus", 3, 0, 0, null).setHint("Encourages keeping uncertain objects that continue a track: an uncertain object linked to other objects is more likely true than an isolated one. Higher values keep more of them.<br />Technical: reward of each link of an object below the quality threshold (low-quality and secondary objects)");
    final BoundedNumberParameter maxExtension = new BoundedNumberParameter("Max. Extension", 0, 3, 0, null).setHint("Maximal number of frames added at the start and at the end of a track with objects that were not kept.<br />Technical: links between successive frames within the maximal distance");
    final ConditionalParameter<SECONDARY> secondaryCond = new ConditionalParameter<>(secondary)
            .setActionParameters(SECONDARY.GAP_FILL, secondaryRatio, secondaryReference)
            .setActionParameters(SECONDARY.CONTINUATION, secondaryRatio, secondaryReference, continuationBonus)
            .setActionParameters(SECONDARY.POST_STEP, secondaryRatio, secondaryReference, maxExtension);
    final ConditionalParameter<MODE> cond = new ConditionalParameter<>(mode);
    final GroupParameter rules;
    final LinkModel linkModel;
    final boolean withLinkModel, withSecondary;

    /**
     * Link model: one choice, restricted to the available features
     */
    class LinkModel {
        final EnumChoiceParameter<LINK_MODEL> linkModel;
        final java.util.EnumMap<LINK_MODEL, bacmman.processing.optimization.LogisticModelParameter> models = new java.util.EnumMap<>(LINK_MODEL.class);
        final BoundedNumberParameter weight = new BoundedNumberParameter("Link Probability Weight", 3, 1, 0, null).setHint("Importance of the link probability compared to the other costs. Higher values: links follow the model more closely.<br />Technical: a link of probability P costs weight × (-log-odds of P), clipped to ± the maximal log-odds, + <em>Link Cost Bias</em>: a likely link has a negative cost, on the same scale as the log-odds object reward. The link probability can replace the distance cost, the gap cost and the gap distance penalty (set them to 0)");
        final BoundedNumberParameter bias = new BoundedNumberParameter("Link Cost Bias", 4, 0, null, null).setHint("Added to the cost of every link: positive values make links less frequent (more track starts and ends), negative values more frequent.<br />Technical: constant added to the cost of each link");
        final EnumChoiceParameter<VECTOR_DIFFERENCE> vectorDifference = new EnumChoiceParameter<>("Vector Difference", VECTOR_DIFFERENCE.values(), VECTOR_DIFFERENCE.NORM).setHint("How the two objects of a link are compared. NORM: a single dissimilarity value. PER_COMPONENT: one value per feature (more flexible, needs more curated data).<br />Technical: NORM: norm of the difference of the vectors and its square (2 features whatever the vector dimension); PER_COMPONENT: absolute difference of each component");
        final TextParameter vectorProjection = new TextParameter("Vector Projection", "", true, true).setHint("Learned combination of object features used to compare the two objects of a link, set by the processing optimization. Empty: vector given by the model, or default vector of the tracker.<br />Technical: JSON: mean, sd, W; v = W (f - mean) / sd");
        final ConditionalParameter<LINK_MODEL> cond;

        LinkModel() {
            linkModel = new EnumChoiceParameter<>("Link Model", LINK_MODEL.values(), LINK_MODEL.NONE).setHint("Probability that each possible link is correct, given by a model fitted on curated data (Parameter Tuning tab, or right-click on the model to fit it on the default dataset). It replaces or complements the distance cost: e.g. with DISTANCE_PROBABILITY, a link between two very likely objects is favored.<ul><li>NONE: no link model: links are scored by their distance</li><li>DISTANCE: from the distance and the number of missing frames</li><li>DISTANCE_PROBABILITY: also from the probabilities of the two objects (requires <em>Object Selection</em>: PROBABILITY_MODEL)</li><li>DISTANCE_PROBABILITY_VECTOR: also from the similarity of the two objects (requires <em>Object Selection</em>: PROBABILITY_MODEL)</li></ul>Technical: logistic model of features computed by the tracker: distance (in units of the distance scale), its square and the number of missing frames; then the log-odds of the two objects and the lower of the two; then the differences of the vectors of the two objects (see <em>Vector Projection</em>)");
            linkModel.addValidationFunction(p -> isAvailable(p.getSelectedEnum()));
            for (LINK_MODEL m : new LINK_MODEL[]{LINK_MODEL.DISTANCE, LINK_MODEL.DISTANCE_PROBABILITY, LINK_MODEL.DISTANCE_PROBABILITY_VECTOR}) models.put(m, new bacmman.processing.optimization.LogisticModelParameter("Link Logistic Model", "Model of the probability that a link is correct, from: the distance (in units of the distance scale), its square and the number of missing frames" + (LINK_MODEL.DISTANCE.equals(m) ? "" : ", then the log-odds of the source and target objects and the lower of the two" + (LINK_MODEL.DISTANCE_PROBABILITY_VECTOR.equals(m) ? ", then the differences of the vectors of the two objects (see <em>Vector Difference</em>)" : ""))));
            cond = new ConditionalParameter<>(linkModel)
                    .setActionParameters(LINK_MODEL.DISTANCE, models.get(LINK_MODEL.DISTANCE).getParameter(), weight, bias)
                    .setActionParameters(LINK_MODEL.DISTANCE_PROBABILITY, models.get(LINK_MODEL.DISTANCE_PROBABILITY).getParameter(), weight, bias)
                    .setActionParameters(LINK_MODEL.DISTANCE_PROBABILITY_VECTOR, models.get(LINK_MODEL.DISTANCE_PROBABILITY_VECTOR).getParameter(), weight, bias, vectorDifference, vectorProjection);
        }
    }

    /**
     * @param withLinkModel whether the linker uses link probabilities (link model, see {@link #getLinkModelParameter()})
     * @param withSecondary whether the linker supports secondary objects
     * @param selectionParameters additional parameters of the linker shown when objects are selected (e.g. rewards of the objects)
     */
    public ObjectSelection(boolean withLinkModel, boolean withSecondary, Parameter... selectionParameters) {
        this(withLinkModel, withSecondary, Arrays.asList(selectionParameters), java.util.Collections.emptyList());
    }

    /**
     * @param withLinkModel whether the linker uses link probabilities (link model, see {@link #getLinkModelParameter()})
     * @param withSecondary whether the linker supports secondary objects
     * @param selectionParameters additional parameters of the linker shown when objects are selected (e.g. rewards of the objects)
     * @param ruleParameters rules of the linker on the selected objects (e.g. on the objects of each track), shown in the <em>Selection Rules</em> group with the secondary objects
     */
    public ObjectSelection(boolean withLinkModel, boolean withSecondary, List<Parameter> selectionParameters, List<Parameter> ruleParameters) {
        this.withLinkModel = withLinkModel;
        this.withSecondary = withSecondary;
        List<Parameter> r = new ArrayList<>(ruleParameters);
        if (withSecondary) r.add(secondaryCond);
        rules = r.isEmpty() ? null : new GroupParameter("Selection Rules", r).setHint("Rules on the selected objects: which uncertain objects can be kept, and how. Only used when objects are selected");
        for (MODE m : MODE.values()) {
            List<Parameter> params = new ArrayList<>();
            switch (m) {
                case QUALITY:
                    params.add(qualityComputation);
                    params.add(minQuality);
                    params.add(qualityThreshold);
                    break;
                case PROBABILITY_MODEL:
                    params.add(model);
                    params.add(minLogOdds);
                    params.add(logOddsThreshold);
                    break;
                default:
            }
            if (m != MODE.NONE) {
                params.addAll(selectionParameters);
                if (rules != null) params.add(rules);
            }
            if (!params.isEmpty()) cond.setActionParameters(m, params);
        }
        linkModel = withLinkModel ? new LinkModel() : null;
    }

    /** @return the parameter to include in the parameters of the linker */
    public ConditionalParameter<MODE> getParameter() {
        return cond;
    }

    /** @return the link model parameter, to include in the linking parameters of the linker (null if the linker does not use link probabilities) */
    public ConditionalParameter<LINK_MODEL> getLinkModelParameter() {
        return linkModel == null ? null : linkModel.cond;
    }

    public MODE getMode() {
        return mode.getSelectedEnum();
    }

    public ObjectSelection setMode(MODE m) {
        mode.setSelectedEnum(m);
        return this;
    }

    public boolean selectsObjects() {
        return !MODE.NONE.equals(getMode());
    }

    /** @return objects below this score are discarded before linking (-∞ if no selection) */
    public double getMinScore() {
        switch (getMode()) {
            case QUALITY: return minQuality.getDoubleValue();
            case PROBABILITY_MODEL: return minLogOdds.getDoubleValue();
            default: return Double.NEGATIVE_INFINITY;
        }
    }

    /** @return objects with a score at least this value are high-quality objects (-∞ if no selection) */
    public double getScoreThreshold() {
        switch (getMode()) {
            case QUALITY: return qualityThreshold.getDoubleValue();
            case PROBABILITY_MODEL: return logOddsThreshold.getDoubleValue();
            default: return Double.NEGATIVE_INFINITY;
        }
    }

    public ObjectSelection setMinScore(double value) {
        if (MODE.QUALITY.equals(getMode())) minQuality.setValue(value);
        else minLogOdds.setValue(value);
        return this;
    }

    public ObjectSelection setScoreThreshold(double value) {
        if (MODE.QUALITY.equals(getMode())) qualityThreshold.setValue(value);
        else logOddsThreshold.setValue(value);
        return this;
    }

    /** @return the computation of the quality of the objects (QUALITY mode), null if the quality given by the segmenter is used */
    public bacmman.plugins.ObjectQualityComputation getQualityComputation() {
        return MODE.QUALITY.equals(getMode()) && qualityComputation.isOnePluginSet() ? qualityComputation.instantiatePlugin() : null;
    }

    public PluginParameter<bacmman.plugins.ObjectQualityComputation> getQualityComputationParameter() {
        return qualityComputation;
    }

    /** @return the probability model (PROBABILITY_MODEL mode), null otherwise */
    public SpotProbabilityModel getModel() {
        return MODE.PROBABILITY_MODEL.equals(getMode()) ? model.instantiatePlugin() : null;
    }

    public PluginParameter<SpotProbabilityModel> getModelParameter() {
        return model;
    }

    public SECONDARY getSecondary() {
        return withSecondary && selectsObjects() ? secondary.getSelectedEnum() : SECONDARY.NONE;
    }

    public ObjectSelection setSecondary(SECONDARY s, double ratio, SECONDARY_REFERENCE reference) {
        secondary.setSelectedEnum(s);
        secondaryRatio.setValue(ratio);
        secondaryReference.setSelectedEnum(reference);
        return this;
    }

    public double getSecondaryRatio() {
        return secondaryRatio.getDoubleValue();
    }

    public SECONDARY_REFERENCE getSecondaryReference() {
        return secondaryReference.getSelectedEnum();
    }

    public double getContinuationBonus() {
        return SECONDARY.CONTINUATION.equals(getSecondary()) ? continuationBonus.getDoubleValue() : 0;
    }

    public ObjectSelection setContinuationBonus(double bonus) {
        continuationBonus.setValue(bonus);
        return this;
    }

    public ObjectSelection setMaxExtension(int maxExtension) {
        this.maxExtension.setValue(maxExtension);
        return this;
    }

    public int getMaxExtension() {
        return maxExtension.getIntValue();
    }

    LinkModel linkModel() {
        return linkModel;
    }

    /** @return whether link model {@param m} is available in the current mode: the probabilities of the objects are only given by a probability model */
    public boolean isAvailable(LINK_MODEL m) {
        if (!withLinkModel) return LINK_MODEL.NONE.equals(m);
        return MODE.PROBABILITY_MODEL.equals(getMode()) || LINK_MODEL.NONE.equals(m) || LINK_MODEL.DISTANCE.equals(m);
    }

    /** @return the link model (a link model that is not available in the current mode is replaced by DISTANCE; the parameter is then invalid) */
    public LINK_MODEL getLinkModel() {
        LinkModel lm = linkModel();
        if (lm == null) return LINK_MODEL.NONE;
        LINK_MODEL m = lm.linkModel.getSelectedEnum();
        return isAvailable(m) ? m : LINK_MODEL.DISTANCE;
    }

    /** @throws IllegalArgumentException if {@param m} is not available in the current mode (see {@link #isAvailable}) */
    public ObjectSelection setLinkModel(LINK_MODEL m) {
        LinkModel lm = linkModel();
        if (lm == null || !isAvailable(m)) throw new IllegalArgumentException("Link model " + m + " is not available with object selection " + getMode() + (withLinkModel ? " (the probabilities of the objects require a probability model)" : ""));
        lm.linkModel.setSelectedEnum(m);
        return this;
    }

    /**
     * @param featureNames names of the link features computed by the tracker
     * @return the logistic model of the current link model, stored in the configuration; null if none, or if it is not fitted for these features (see {@link #getLinkModelStatus})
     */
    public bacmman.processing.optimization.LogisticModel getLinkLogisticModel(String[] featureNames) {
        LinkModel lm = linkModel();
        LINK_MODEL m = getLinkModel();
        if (lm == null || LINK_MODEL.NONE.equals(m)) return null;
        return lm.models.get(m).getModel(featureNames);
    }

    /** @return null if the logistic model of the current link model is fitted for the link features {@param featureNames}, otherwise the reason why it is not; null if there is no link model */
    public String getLinkModelStatus(String[] featureNames) {
        LinkModel lm = linkModel();
        LINK_MODEL m = getLinkModel();
        if (lm == null || LINK_MODEL.NONE.equals(m)) return null;
        return lm.models.get(m).getStatus(featureNames);
    }

    /** @return the parameter storing the logistic model of the current link model, null if there is no link model */
    public bacmman.processing.optimization.LogisticModelParameter getLinkLogisticModelParameter() {
        LinkModel lm = linkModel();
        LINK_MODEL m = getLinkModel();
        if (lm == null || LINK_MODEL.NONE.equals(m)) return null;
        return lm.models.get(m);
    }

    /**
     * @param expectedFeatures names of the link features computed by the tracker for each link model (validation of the stored models: a model is not fitted if it does not have these features)
     */
    public ObjectSelection setExpectedLinkFeatures(java.util.function.Function<LINK_MODEL, String[]> expectedFeatures) {
        if (linkModel != null) linkModel.models.forEach((m, p) -> p.setExpectedFeatures(() -> expectedFeatures.apply(m)));
        return this;
    }

    public ObjectSelection setLinkLogisticModel(bacmman.processing.optimization.LogisticModel model) {
        LINK_MODEL m = getLinkModel();
        if (LINK_MODEL.NONE.equals(m)) throw new IllegalArgumentException("No link model");
        linkModel().models.get(m).setModel(model);
        return this;
    }

    /**
     * Sets the default models given by the tracker in the link models that are empty (all modes)
     * @param defaults default model of each link model (null if none)
     */
    public ObjectSelection setDefaultLinkModels(java.util.function.Function<LINK_MODEL, bacmman.processing.optimization.LogisticModel> defaults) {
        if (linkModel != null) linkModel.models.forEach((m, p) -> {
            if (!p.isEmpty()) return;
            bacmman.processing.optimization.LogisticModel d = defaults.apply(m);
            if (d != null) p.setModel(d);
        });
        return this;
    }

    public double getLinkWeight() {
        LinkModel lm = linkModel();
        return lm == null || LINK_MODEL.NONE.equals(getLinkModel()) ? 0 : lm.weight.getDoubleValue();
    }

    public double getLinkBias() {
        LinkModel lm = linkModel();
        return lm == null || LINK_MODEL.NONE.equals(getLinkModel()) ? 0 : lm.bias.getDoubleValue();
    }

    public ObjectSelection setLinkWeightAndBias(double weight, double bias) {
        linkModel().weight.setValue(weight);
        linkModel().bias.setValue(bias);
        return this;
    }

    public VECTOR_DIFFERENCE getVectorDifference() {
        LinkModel lm = linkModel();
        return lm == null ? VECTOR_DIFFERENCE.NORM : lm.vectorDifference.getSelectedEnum();
    }

    public String getVectorProjectionJSON() {
        LinkModel lm = linkModel();
        return lm == null ? "" : lm.vectorProjection.getValue();
    }

    public ObjectSelection setVectorProjectionJSON(String json) {
        linkModel().vectorProjection.setValue(json);
        return this;
    }

    /** parameters of the current mode that can be optimized: minimal score, secondary ratio, continuation bonus, link weight and bias */
    public List<Parameter> tunableParameters() {
        List<Parameter> res = new ArrayList<>();
        switch (getMode()) {
            case QUALITY: res.add(minQuality); break;
            case PROBABILITY_MODEL: res.add(minLogOdds); break;
            default:
        }
        if (!SECONDARY.NONE.equals(getSecondary())) res.add(secondaryRatio);
        if (SECONDARY.CONTINUATION.equals(getSecondary())) res.add(continuationBonus);
        if (!LINK_MODEL.NONE.equals(getLinkModel())) {
            res.add(linkModel().weight);
            res.add(linkModel().bias);
        }
        return res;
    }
}
