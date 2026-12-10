package bacmman.plugins.plugins.docker_dl_trainers;

import bacmman.configuration.parameters.*;
import bacmman.core.AbstractDatasetExportTask;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.github.gist.DLModelMetadata;
import bacmman.plugins.DLTrainer;
import bacmman.plugins.Hint;
import bacmman.plugins.SpotPositionProjection;
import bacmman.plugins.plugins.segmenters.BackgroundEstimation;
import bacmman.plugins.plugins.spot_models.DLSpotModel;
import bacmman.processing.optimization.ObjectMatcherParameter;
import bacmman.processing.spot_dnn.PythonGroupParameter;
import bacmman.processing.spot_dnn.SpotCandidateExportTask;
import bacmman.processing.spot_dnn.SpotCropExtractor;
import bacmman.processing.tracking_evaluation.ObjectMatcher;
import bacmman.ui.PropertyUtils;

import java.util.Arrays;
import java.util.List;

/**
 * Trainer of the spot classifier DNN (python module spot_class, docker image "spotclass"): predicts a calibrated probability that a spot candidate is a true spot, and optionally a vector of the spot (used by the link probability model of DistanceTracker). Inference: {@link DLSpotModel}.
 * <br>Dataset: candidates of the curated parent tracks (segmentation of the spot object class with the processing pipeline of the dataset, as the processing optimization), labelled by matching with the curated spots, and links of the curated spots (see {@link bacmman.processing.spot_dnn.SpotCandidateExporter}).
 * <br>Training modes: SPOT (crops only, label: matched to a curated spot), SPOT_AND_PAIRS (also pairs of candidates linked / not linked in the curation, balanced batches, auxiliary loss on the vectors) and RANKING (also ranking of the linked spot among the other curated spots nearby, by vector distance).
 * <br>Note: on curated mother machine data (2026-12), vectors trained in any mode did not add linking information beyond distance and intensity, so the vector is off by default.
 */
public class SpotClassTraining implements DLTrainer, DLTrainer.MixedPrecision, DLTrainer.TestPredict, Hint {
    public enum SPLIT_MODE {ALTERNATE_TRACKS, SELECTION_NAME}
    public enum MODE {SPOT, SPOT_AND_PAIRS, RANKING}
    public enum PAIR_LOSS {PAIR_LOGISTIC, CONTRASTIVE}
    public enum CALIBRATION {PLATT, TEMPERATURE, NONE}
    public enum NORM {BATCH_NORM, NONE}

    // extraction
    ObjectClassParameter spotClass = new ObjectClassParameter("Spot Class", -1, false, false).setHint("Object class of the curated spots. Candidates are segmented with the processing pipeline of this class (segmentation step only), on in-memory copies of the curated parent tracks");
    SelectionParameter selections = new SelectionParameter("Curated Selections", false, true).setHint("Selections of curated parent tracks (e.g. microchannels or bacteria): all spots of these tracks are curated");
    EnumChoiceParameter<SPLIT_MODE> splitMode = new EnumChoiceParameter<>("Split", SPLIT_MODE.values(), SPLIT_MODE.ALTERNATE_TRACKS).setHint("ALTERNATE_TRACKS: tracks of each selection are alternately put in groups <em>train</em> and <em>test</em> (same halves as the processing optimization benchmark). SELECTION_NAME: the group of a track is the name of its selection");
    ObjectMatcherParameter matcher = new ObjectMatcherParameter(ObjectMatcher.MODE.OVERLAP, 3);
    BoundedNumberParameter minQualityOverride = new BoundedNumberParameter("Min. Quality Override", 3, Double.NaN, null, null).setHint("If set (not NaN), the parameter <em>Min. Spot Quality</em> of the pipeline is set to this value for the extraction, so that more candidates are kept. NaN: pipeline as configured");
    EnumChoiceParameter<DLSpotModel.SOURCE> source = new EnumChoiceParameter<>("Input Image", DLSpotModel.SOURCE.values(), DLSpotModel.SOURCE.PRE_FILTERED).setHint("Image cropped around each spot: pre-filtered image of the spot class (default) or raw image of its channel");
    ChannelImageParameter otherChannels = new ChannelImageParameter("Additional Channels", new int[0]).setHint("Raw images of these channels are added as input channels");
    ObjectClassParameter compartment = new ObjectClassParameter("Normalization Compartment", -1, true, false).setHint("Object class of the compartments (e.g. bacteria) inside which the background intensity is estimated for normalization; if none, the parent of the spots is used");
    BackgroundEstimation background = new BackgroundEstimation().setMethod(BackgroundEstimation.METHOD.MODE_FIT);
    BoundedNumberParameter cropSize = new BoundedNumberParameter("Crop Size", 0, 16, 8, 64).setHint("Input size of the model (pixels). Multiple of 4").addValidationFunction(b -> b.getIntValue() % 4 == 0);
    BoundedNumberParameter margin = new BoundedNumberParameter("Crop Margin", 0, 4, 0, 32).setHint("The exported crops are larger by this margin on each side, so that random rotations and shifts can be applied during training before the central crop");
    BooleanParameter temporal = new BooleanParameter("Temporal Channels", false).setHint("Crops at t-1 and t+1 centred on the position of the spot projected into these frames are added as channels");
    PluginParameter<SpotPositionProjection> projection = new PluginParameter<>("Projection", SpotPositionProjection.class, new bacmman.plugins.plugins.spot_projection.BacteriaSpineProjection(), false).setHint("Projection of the spot position into the neighbouring frames (at inference with DistanceTracker, the projection of the tracker can be used instead: set the same growth mode)");
    BooleanParameter availability = new BooleanParameter("Availability Channels", false).setHint("One constant channel per neighbouring frame (1 if the spot could be projected, 0 otherwise)");
    ConditionalParameter<Boolean> temporalCond = new ConditionalParameter<>(temporal).setActionParameters(true, projection, availability);
    BooleanParameter exportLinks = new BooleanParameter("Export Links", true).setHint("Exports the links of the curated spots (PreviousLinks), required by the SPOT_AND_PAIRS and RANKING modes");
    GroupParameter extractionParameters = new GroupParameter("Extraction Parameters", spotClass, selections, splitMode, matcher.getParameter(), minQualityOverride, source, otherChannels, compartment, background.getParameter(), cropSize, margin, temporalCond, exportLinks);

    // model and training
    EnumChoiceParameter<MODE> mode = new EnumChoiceParameter<>("Mode", MODE.values(), MODE.SPOT).setHint("SPOT: crops of the candidates, label: matched to a curated spot. SPOT_AND_PAIRS: also pairs of candidates linked / not linked in the curation (balanced), with an auxiliary loss on the vectors so that the vectors of linked spots are similar. RANKING: for each curated link, the linked spot must be closer in vector space to the spot of the previous frame than the other curated spots nearby (softmax cross-entropy), with the spot loss on the candidates; useful only where curated spots are often close to each other");
    BoundedNumberParameter nInputs = new BoundedNumberParameter("Input Channels", 0, 1, 1, null).setHint("Number of input channels: (1 + additional channels) x (3 if temporal channels, else 1) + (2 if availability channels). Must be consistent with the extraction");
    ArrayNumberParameter filters = new ArrayNumberParameter("Filters", 2, new BoundedNumberParameter("Filters", 0, 32, 4, 1024)).setValue(32, 64, 128).setHint("Number of filters of the 3 levels of the encoder (two downsamplings)");
    BoundedNumberParameter denseUnits = new BoundedNumberParameter("Dense Units", 0, 128, 8, 2048).setHint("Units of the dense layer after the encoder");
    BoundedNumberParameter vectorDim = new BoundedNumberParameter("Vector Dimension", 0, 0, 0, 256).setHint("Dimension of the similarity vector of the spot returned as second output, e.g. for the link model (0: no vector output, default). Required by the SPOT_AND_PAIRS and RANKING modes");
    BoundedNumberParameter nHead = new BoundedNumberParameter("Head Layers", 0, 0, 0, 8).setHint("Number of dense layers before the logit (with a vector: between the vector layer and the logit; 0: the logit is linear in the vector)");
    BoundedNumberParameter headUnits = new BoundedNumberParameter("Head Units", 0, 32, 4, 1024);
    BooleanParameter circularMask = new BooleanParameter("Circular Mask", true).setHint("The input is multiplied by a disk of diameter the crop size (circular context)");
    EnumChoiceParameter<NORM> normalization = new EnumChoiceParameter<>("Normalization", NORM.values(), NORM.BATCH_NORM);
    TrainingConfigurationParameter.ActivationParameter activation = TrainingConfigurationParameter.getActivationParameter();
    PythonGroupParameter architecture = new PythonGroupParameter("Architecture", "model_architecture", nInputs, filters, denseUnits, vectorDim, nHead, headUnits, circularMask, normalization, activation);

    EnumChoiceParameter<PAIR_LOSS> pairLoss = new EnumChoiceParameter<>("Pair Loss", PAIR_LOSS.values(), PAIR_LOSS.PAIR_LOGISTIC).setHint("SPOT_AND_PAIRS mode. PAIR_LOGISTIC: P(link) = sigmoid(w0 - w1 x |va - vb|²), binary cross-entropy on the pair label (same form as the link model). CONTRASTIVE: contrastive loss with margin on L2-normalized vectors");
    BoundedNumberParameter pairWeight = new BoundedNumberParameter("Pair Loss Weight", 3, 1, 0, null).setHint("SPOT_AND_PAIRS and RANKING modes: weight of the vector loss relative to the spot loss");
    BoundedNumberParameter contrastiveMargin = new BoundedNumberParameter("Contrastive Margin", 3, 1, 0, null).setHint("CONTRASTIVE only");
    BoundedNumberParameter maxGap = new BoundedNumberParameter("Max Gap", 0, 3, 0, null).setHint("SPOT_AND_PAIRS and RANKING modes: maximal number of missing frames between the two spots of a pair / link");
    BoundedNumberParameter negativeRadius = new BoundedNumberParameter("Negative Radius", 2, 15, 0, null).setHint("Non-linked pairs: maximal distance (pixels) between the two candidates");
    ArrayNumberParameter negativeProportions = new ArrayNumberParameter("Negative Proportions", 2, new BoundedNumberParameter("Proportion", 3, 1, 0, null)).setValue(0.5, 0.3, 0.2).setHint("Proportions of the non-linked pairs: true-true (two curated spots of different tracks), true-false, false-false");
    BoundedNumberParameter rankRadius = new BoundedNumberParameter("Rank Radius", 2, 12, 0, null).setHint("RANKING mode: competitors of a link are the other curated spots within this distance (pixels) of the spot of the previous frame, plus <em>Rank Radius Per Gap</em> per missing frame");
    BoundedNumberParameter rankRadiusPerGap = new BoundedNumberParameter("Rank Radius Per Gap", 2, 6, 0, null).setHint("RANKING mode: added to <em>Rank Radius</em> for each missing frame of the link");
    BoundedNumberParameter rankMaxCompetitors = new BoundedNumberParameter("Rank Max Competitors", 0, 4, 1, null).setHint("RANKING mode: maximal number of competitors per link (drawn at random at each batch when there are more)");
    BoundedNumberParameter rankGroupBatchSize = new BoundedNumberParameter("Rank Group Batch Size", 0, 64, 1, null).setHint("RANKING mode: number of links (with their competitors) per batch, in addition to the candidate batch");
    EnumChoiceParameter<CALIBRATION> calibration = new EnumChoiceParameter<>("Calibration", CALIBRATION.values(), CALIBRATION.PLATT).setHint("Calibration of the logit on the validation candidates, included in the exported model: PLATT: a x logit + b; TEMPERATURE: logit / T");
    BoundedNumberParameter validationFraction = new BoundedNumberParameter("Validation Fraction", 3, 0.15, 0, 0.9).setHint("Fraction of the training tracks used for validation (early stopping and calibration)");
    BooleanParameter rotate = new BooleanParameter("Rotate", true).setHint("Random rotations (any angle, then central crop) and flips");
    BoundedNumberParameter shift = new BoundedNumberParameter("Shift", 2, 0.5, 0, null).setHint("Maximal random shift (pixels) of the crop center");
    BoundedNumberParameter normJitter = new BoundedNumberParameter("Normalization Jitter", 3, 0.1, 0, null).setHint("Random relative perturbation of the background normalization: I' = I x (1 + e1) + e2, e1, e2 uniform in [-v, v]");
    BoundedNumberParameter noise = new BoundedNumberParameter("Noise", 3, 0.05, 0, null).setHint("Standard deviation of additive gaussian noise (normalized units)");
    BooleanParameter balancePositives = new BooleanParameter("Balance Classes", false).setHint("SPOT mode: over-samples positives so that batches are balanced (the calibration corrects the prior)");
    PythonGroupParameter spotParameters = new PythonGroupParameter("Spot Class Parameters", "spot_parameters", mode, pairLoss, pairWeight, contrastiveMargin, maxGap, negativeRadius, negativeProportions, rankRadius, rankRadiusPerGap, rankMaxCompetitors, rankGroupBatchSize, calibration, validationFraction, balancePositives, rotate, shift, normJitter, noise);

    BooleanParameter mixedPrecision = TrainingConfigurationParameter.getMixedPrecisionParameter(false);
    EnumChoiceParameter<TrainingConfigurationParameter.EXPORT_PRECISION> exportPrecision = TrainingConfigurationParameter.getExportPrecisionParameter();
    Parameter[] trainingParameters = new Parameter[]{TrainingConfigurationParameter.getStartEpochParameter(), TrainingConfigurationParameter.getValidationStepParameter(50), TrainingConfigurationParameter.getValidationFreqParameter(1), mixedPrecision, exportPrecision};
    TrainingConfigurationParameter configuration = new TrainingConfigurationParameter("Configuration", false, false, false, false, trainingParameters, new Parameter[0], null, new Parameter[0], new Parameter[]{architecture, spotParameters}, new Parameter[0])
            .setEpochNumber(100).setStepNumber(200).setDockerImageRequirements(getDockerImageName(), null, null, null);

    public SpotClassTraining() {
        // keep the input number consistent with the extraction
        nInputs.addValidationFunction(n -> n.getIntValue() == expectedInputChannels());
    }

    public int expectedInputChannels() {
        return SpotCropExtractor.channelNumber(1 + otherChannels.getSelectedIndices().length, temporal.getSelected(), availability.getSelected());
    }

    public String getDockerImageName() {
        return "spotclass";
    }

    @Override
    public String minimalScriptVersion() {
        return "0.1.0";
    }

    @Override
    public TrainingConfigurationParameter getConfiguration() {
        return configuration;
    }

    @Override
    public Parameter[] getParameters() {
        return getConfiguration().getChildParameters();
    }

    @Override
    public Parameter[] getDatasetExtractionParameters() {
        return extractionParameters.getChildren().toArray(new Parameter[0]);
    }

    public GroupParameter getExtractionParameterGroup() {
        return extractionParameters;
    }

    @Override
    public AbstractDatasetExportTask<?> getDatasetExportTask(MasterDAO mDAO, String outputFile, List<String> selectionContainer) {
        List<String> sel = Arrays.asList(selections.getSelectedItems());
        if (selectionContainer != null) selectionContainer.addAll(sel);
        int compression = PropertyUtils.get("extract_DS_compression", 0);
        return new SpotCandidateExportTask(mDAO).setParameters(outputFile, extractionParameters.toJSONEntry(), compression);
    }

    // setters (scripts, benchmark)
    public SpotClassTraining setSpotClass(int oc) {spotClass.setSelectedClassIdx(oc); return this;}
    public SpotClassTraining setCompartment(int oc) {compartment.setSelectedClassIdx(oc); return this;}
    public SpotClassTraining setCrop(int cropSize, int margin) {this.cropSize.setValue(cropSize); this.margin.setValue(margin); return this;}
    public SpotClassTraining setSource(DLSpotModel.SOURCE s) {source.setSelectedEnum(s); return this;}
    public SpotClassTraining setTemporal(boolean temporal, SpotPositionProjection projection, boolean availabilityChannels) {
        this.temporal.setSelected(temporal);
        if (projection != null) this.projection.setPlugin(projection);
        this.availability.setSelected(availabilityChannels);
        return this;
    }
    public SpotClassTraining setExportLinks(boolean export) {exportLinks.setSelected(export); return this;}

    // accessors used by the export task
    public int getSpotClass() {return spotClass.getSelectedClassIdx();}
    public String[] getSelections() {return selections.getSelectedItems();}
    public SPLIT_MODE getSplitMode() {return splitMode.getSelectedEnum();}
    public ObjectMatcher getMatcher() {return matcher.getMatcher();}
    public double getMinQualityOverride() {return minQualityOverride.getDoubleValue();}
    public boolean exportLinks() {return exportLinks.getSelected();}
    public int getCropSize() {return cropSize.getIntValue();}
    public int getMargin() {return margin.getIntValue();}
    public DLSpotModel.SOURCE getSource() {return source.getSelectedEnum();}
    public int getCompartment() {return compartment.getSelectedClassIdx();}
    public BackgroundEstimation getBackground() {return background;}
    public int getAvailabilityChannels() {return temporal.getSelected() && availability.getSelected() ? 2 : 0;}

    /**
     * @param exportCrop if true: crop size of the export (model size + 2 x margin), otherwise model input size
     */
    public SpotCropExtractor cropExtractor(int spotObjectClass, List<bacmman.data_structure.SegmentedObject> parentTrack, boolean exportCrop) {
        int size = cropSize.getIntValue() + (exportCrop ? 2 * margin.getIntValue() : 0);
        return DLSpotModel.cropExtractor(spotObjectClass, parentTrack, source.getSelectedEnum(), otherChannels.getSelectedIndices(), compartment.getSelectedClassIdx(), background, size, temporal.getSelected() ? projection.instantiatePlugin() : null, availability.getSelected());
    }

    @Override
    public boolean mixedPrecision() {
        return mixedPrecision.getSelected();
    }

    @Override
    public boolean exportFP16() {
        switch (exportPrecision.getSelectedEnum()) {
            case FP16: return true;
            case FP32: return false;
            case AUTO:
            default: return mixedPrecision();
        }
    }

    @Override
    public DLModelMetadata getDLModelMetadata(String workingDirectory) {
        DLModelMetadata.DLModelInputParameter input = new DLModelMetadata.DLModelInputParameter("Input")
                .setChannelNumber(nInputs.getIntValue()).setShape(cropSize.getIntValue(), cropSize.getIntValue());
        DLModelMetadata.DLModelOutputParameter logit = new DLModelMetadata.DLModelOutputParameter("logit");
        DLModelMetadata res = new DLModelMetadata().setInputs(input).setOutputs(logit);
        if (vectorDim.getIntValue() > 0) res.addOutputs(new DLModelMetadata.DLModelOutputParameter("vector"));
        // parameters of the extraction that DLSpotModel must use
        res.addMiscParameters(source.duplicate(), otherChannels.duplicate(), compartment.duplicate(), cropSize.duplicate(), temporal.duplicate(), availability.duplicate());
        return res;
    }

    @Override
    public String getHintText() {
        return "Spot classifier DNN: predicts a calibrated probability that a spot candidate is a true spot (and optionally a vector of the spot), used by <em>DLSpotModel</em> (e.g. in DistanceTracker: <em>Spot Model Plugin</em>).<br />The training dataset contains the candidates of curated parent tracks (segmentation of the spot class by the pipeline of the dataset), labelled by matching with the curated spots, and the links of the curated spots";
    }
}
