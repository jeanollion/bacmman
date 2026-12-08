package bacmman.plugins.plugins.trackers;

import bacmman.configuration.parameters.*;
import bacmman.core.Core;
import bacmman.core.ProgressCallback;
import bacmman.core.ProgressContext;
import bacmman.data_structure.dao.DiskBackedImageManager;
import bacmman.data_structure.*;
import bacmman.github.gist.DLModelMetadata;
import bacmman.image.*;
import bacmman.image.Image;
import bacmman.measurement.BasicMeasurements;
import bacmman.measurement.FitEllipseShape;
import bacmman.measurement.GeometricalMeasurements;
import bacmman.plugins.*;
import bacmman.plugins.plugins.manual_segmentation.WatershedObjectSplitter;
import bacmman.plugins.plugins.segmenters.EDMCellSegmenter;
import bacmman.processing.*;
import bacmman.processing.clustering.InterfaceRegionImpl;
import bacmman.processing.clustering.RegionCluster;
import bacmman.processing.matching.GraphObjectMapper;
import bacmman.processing.matching.ObjectGraph;
import bacmman.processing.split_merge.SplitAndMerge;
import bacmman.processing.split_merge.SplitAndMergeEDM;
import bacmman.processing.track_post_processing.Track;
import bacmman.processing.track_post_processing.TrackAssigner;
import bacmman.processing.track_post_processing.TrackTree;
import bacmman.processing.track_post_processing.TrackTreePopulation;
import bacmman.processing.watershed.WatershedTransform;
import bacmman.ui.gui.image_interaction.OverlayDisplayer;
import bacmman.utils.*;
import bacmman.utils.geom.Point;
import bacmman.utils.geom.Vector;
import it.unimi.dsi.fastutil.doubles.DoubleArrayList;
import it.unimi.dsi.fastutil.doubles.DoubleCollection;
import net.imglib2.RealLocalizable;
import net.imglib2.interpolation.InterpolatorFactory;
import net.imglib2.interpolation.randomaccess.NLinearInterpolatorFactory;
import org.json.simple.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.*;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.*;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.*;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static bacmman.plugins.plugins.trackers.DiSTNet2D.LINK_MULTIPLICITY.*;
import static bacmman.processing.track_post_processing.Track.getTrack;

public class DiSTNet2D implements TrackerSegmenterSteps, TestableProcessingPlugin, Hint, DLMetadataConfigurable {
    public final static Logger logger = LoggerFactory.getLogger(DiSTNet2D.class);
    // prediction
    public enum FRAME_AWARE_MODE {NORMAL, SUCCESSIVE, ZERO}
    EnumChoiceParameter<DiSTNet2D.FRAME_AWARE_MODE> faMode= new EnumChoiceParameter<>("Frame Aware Mode", DiSTNet2D.FRAME_AWARE_MODE.values(), DiSTNet2D.FRAME_AWARE_MODE.NORMAL);

    PluginParameter<DLEngine> dlEngine = new PluginParameter<>("DLEngine", DLEngine.class, "DefaultEngine", false).setEmphasized(true)
            .addNewInstanceConfiguration(dle -> {
                dle.setInputNumber(1).setOutputNumber(3);
                DLEngine.setZAxis(dle, DLEngine.Z_AXIS.BATCH);
            })
            .setHint("Deep learning engine used to run the DNN.");
    SimpleListParameter<ChannelImageParameter> additionalInputChannels = new SimpleListParameter<>("Additional Input Channels", new ChannelImageParameter("Channel", false, false)).setNewInstanceNameFunction( (l, i) -> "Channel #"+i).setHint("Additional input channel fed to the neural network. Add input to the <em>Input Size And Intensity Scaling</em> for each channel");
    SimpleListParameter<ParentObjectClassParameter> additionalInputLabels = new SimpleListParameter<>("Additional Input Labels", new ParentObjectClassParameter("Label", -1, -1, false, false)).setNewInstanceNameFunction( (l, i) -> "Label #"+i).setHint("Additional segmented object classes. The EDM and GCDM of the segmented object will be fed to the neural network.");
    DLResizeAndScale dlResizeAndScale = new DLResizeAndScale("Input Size And Intensity Scaling", false, true, true)
            .setMinInputNumber(1).setMaxOutputNumber(6).setMinOutputNumber(4).setOutputNumber(5)
            .setMode(DLResizeAndScale.MODE.TILE).setDefaultContraction(8, 8).setDefaultTargetShape(256, 256)
            .addInputNumberValidation( () -> 1 + additionalInputChannels.getActivatedChildCount() )
            .setEmphasized(true);
    BooleanParameter predictCategory = new BooleanParameter("Predict Category", false)
            .setHint("Whether the network predicts a category for each segmented objects or not");
    BooleanParameter next = new BooleanParameter("Predict Next", true)
            .setHint("Whether the network accept previous, current and next frames as input and predicts dY, dX & link multiplicity for current and next frame as well as EDM for previous current and next frame. The network has then 5 outputs (edm, dy, dx, link multiplicity for current frame, link multiplicity for next frame) that should be configured in the DLEngine. A network that also use the next frame is recommended for more complex problems.");
    BoundedNumberParameter batchSize = new BoundedNumberParameter("Frame Batch Size", 0, 4, 1, null).setEmphasized(true).setHint("Defines how many frames are predicted at the same time within the frame window");
    BoundedNumberParameter predictionFrameSegment = new BoundedNumberParameter("Frame Segment", 0, 200, 0, null).setEmphasized(true).setHint("Defines how many frames are processed (prediction + segmentation + tracking + post-processing) at the same time. O means all frames");
    BoundedNumberParameter inputWindow = new BoundedNumberParameter("Input Window", 0, 3, 1, null).setHint("Defines the number of frames fed to the network. The window is [t-N, t] or [t-N, t+N] if next==true");
    BoundedNumberParameter frameSubsampling = new BoundedNumberParameter("Frame sub-sampling", 0, 1, 1, null).setHint("When <em>Input Window</em> is greater than 1, defines the gaps between frames (except for frames adjacent to current frame for which gap is always 1). <br/>Increase this parameter to provide more temporal context to the neural network, for instance if timesteps are shorter or growth is slower than expected.");

    // segmentation
    BoundedNumberParameter edmThreshold = new BoundedNumberParameter("EDM Threshold", 5, 0, -1, null).setEmphasized(false).setHint("Threshold applied on predicted EDM to define foreground areas. Set a threshold greater than 0 to erode objects.");
    BoundedNumberParameter minMaxEDM = new BoundedNumberParameter("Min Max EDM Threshold", 5, 1, -1, null).setEmphasized(false).setHint("Segmented Object with maximal EDM value lower than this threshold are merged or filtered out");
    BoundedNumberParameter gcdmSmoothRad = new BoundedNumberParameter("GCDM Smooth", 5, 0, 0, null).setEmphasized(false).setHint("Smooth radius for GCDM image. Set 0 to skip this step, or a radius in pixel (typically 2) if predicted GCDM image is not smooth a too many centers are detected");
    BoundedNumberParameter centerLapThld = new BoundedNumberParameter("Laplacian Threshold", 8, 1e-4, 1e-8, null).setEmphasized(true).setHint("Seed threshold for center segmentation on Laplacian");
    IntervalParameter centerSizeFactor = new IntervalParameter("Size Factor", 3, 0, null, 0.25, 2).setHint("Segmented center with size outside the range (multiplied by the expected size) will be filtered out");
    GroupParameter centerParameters = new GroupParameter("Center Segmentation", gcdmSmoothRad, centerLapThld, centerSizeFactor).setEmphasized(true).setHint("Parameters controlling center segmentation");
    BoundedNumberParameter objectThickness = new BoundedNumberParameter("Object Thickness", 5, 6, 3, null).setEmphasized(true).setHint("Minimal thickness of objects to segment. Increase this parameter to reduce over-segmentation and false positives");
    BoundedNumberParameter mergeCriterion = new BoundedNumberParameter("Merge Criterion", 5, 0.001, 1e-5, 1).setEmphasized(false).setHint("Increase to reduce over-segmentation.  <br />When two objects are in contact, the intensity of their center is compared. If the ratio (max/min) is below this threshold, objects are merged.");
    BooleanParameter useGDCMGradientCriterion = new BooleanParameter("Use GDCM Gradient", false).setHint("If True, an additional constraint based on GDCM gradient is added to merge segmented regions. <br/> It can avoid under-segmentation when when DNN misses some centers (which happens for instance when the DNN hesitates on which frame a cell divides). <br/>When two segmented regions are in contact, if both or one of them do not contain a segmented center, they are merged only if the GDCM gradient of the region that do not contain a center points towards the interface between the two region. GDCM gradient is computed in the area between the interface and the center of the segmented region at a distance to the interface lower than thickness parameter.");
    BoundedNumberParameter minObjectSizeGDCMGradient = new BoundedNumberParameter("Min Object Size", 1, 100, 0, null).setEmphasized(false).setHint("Objects below this size (in pixels) will be merged to a connected neighbor or removed if there are no connected neighbor");
    ConditionalParameter<Boolean> useGDCMGradientCriterionCond = new ConditionalParameter<>(useGDCMGradientCriterion).setActionParameters(true, minObjectSizeGDCMGradient);
    BoundedNumberParameter minObjectSize = new BoundedNumberParameter("Min Object Size", 1, 10, 0, null).setEmphasized(true).setHint("GDCM gradient constraint do not apply to objects below this size (in pixels)");
    // tracking
    IntervalParameter growthRateRange = new IntervalParameter("Growth Rate range", 3, 0.1, 2, 0.8, 1.5).setEmphasized(false).setHint("if the size ratio of the next bacteria / size of current bacteria is outside this range an error will be set at the link");
    BoundedNumberParameter linkDistanceTolerance = new BoundedNumberParameter("Link Distance Tolerance", 0, 3, 0, null).setEmphasized(true).setHint("Two objects are linked if the center of one object translated by the predicted displacement falls into an object at the previous frame. This parameter allows a tolerance (in pixel units) in case the center do not fall into any object at the previous frame");

    public enum CONTACT_CRITERION {BACTERIA_POLE, CONTOUR_DISTANCE, NO_CONTACT}
    EnumChoiceParameter<CONTACT_CRITERION> contactCriterion = new EnumChoiceParameter<>("Contact Criterion", CONTACT_CRITERION.values(), CONTACT_CRITERION.BACTERIA_POLE).setHint("Criterion for contact between two cells. Contact is used to solve over/under segmentation events, and can be use to handle cell division.<ul><li>CONTOUR_DISTANCE: edge-edges distance</li><li>BACTERIA_POLE: pole-pole distance</li></ul>");
    BoundedNumberParameter lengthThld = new BoundedNumberParameter("Length Threshold", 1, 15, 1, null).setEmphasized(true).setHint("If length (estimated by Feret diameter) of object is lower than this value, poles are not computed and the whole contour is considered for distance criterion. This allows to avoid looking for poles on circular objects such as small over-segmented objects<br/>Ellipse is fitted using the normalized second central moments");

    BoundedNumberParameter eccentricityThld = new BoundedNumberParameter("Eccentricity Threshold", 5, 0.87, 0, 1).setEmphasized(true).setHint("If eccentricity of the fitted ellipse is lower than this value, poles are not computed and the whole contour is considered for distance criterion. This allows to avoid looking for poles on circular objects such as small over-segmented objects<br/>Ellipse is fitted using the normalized second central moments");
    BoundedNumberParameter alignmentThld = new BoundedNumberParameter("Alignment Threshold", 5, 45, 0, 180).setEmphasized(true).setHint("Threshold for bacteria alignment. 0 = perfect alignment, X = allowed deviation from perfect alignment in degrees. 180 = no alignment constraint (cells are side by side)");
    BoundedNumberParameter contactDistThld = new BoundedNumberParameter("Distance Threshold", 5, 3, 0, null).setEmphasized(true).setHint("If the distance between 2 objects is inferior to this threshold, a contact is considered. Distance type depends on the contact criterion");
    BoundedNumberParameter poleAngle = new BoundedNumberParameter("Pole Angle", 5, 45, 0, 90);
    ConditionalParameter<CONTACT_CRITERION> contactCriterionCond = new ConditionalParameter<>(contactCriterion).setEmphasized(true)
            .setActionParameters(CONTACT_CRITERION.BACTERIA_POLE, lengthThld, eccentricityThld, alignmentThld, poleAngle, contactDistThld)
            .setActionParameters(CONTACT_CRITERION.CONTOUR_DISTANCE, contactDistThld);

    // track post-processing
    static class TrackPostProcessing extends ConditionalParameterAbstract<TrackPostProcessing.TRACK_POST_PROCESSING, TrackPostProcessing> implements Deactivable {
        enum TRACK_POST_PROCESSING {SOLVE_SPLIT_MERGE, SOLVE_SUCCESSIVE_DIVISIONS}
        BooleanParameter solveSplit = new BooleanParameter("Solve Split events", true).setEmphasized(true).setHint("If true: tries to remove all split events either by merging downstream objects (if no gap between objects are detected) or by splitting upstream objects");
        BooleanParameter solveMerge = new BooleanParameter("Solve Merge events", true).setEmphasized(true).setHint("If true: tries to remove all merge events either by merging (if no gap between objects are detected) upstream objects or splitting downstream objects");
        IntegerParameter maxTrackLength = new IntegerParameter("Max Track Length", 0).setLowerBound(0).setEmphasized(true).setHint("Limit correction to small tracks under this limit. Set 0 for no limit.");
        BooleanParameter mergeContact = new BooleanParameter("Merge tracks in contact", false).setEmphasized(false).setHint("If true: merge tracks whose objects are in contact from one end of the movie to the end of both tracks");

        enum ALTERNATIVE_SPLIT {DISABLED, BRIGHT_OBJECTS, DARK_OBJECT}
        EnumChoiceParameter<ALTERNATIVE_SPLIT> altSPlit = new EnumChoiceParameter<>("Alternative Split Mode", ALTERNATIVE_SPLIT.values(), ALTERNATIVE_SPLIT.DISABLED).setEmphasized(false).setHint("During correction: when split on EDM fails, tries to split on intensity image. <ul><li>DISABLED: no alternative split</li><li>BRIGHT_OBJECTS: bright objects on dark background (e.g. fluorescence)</li><li>DARK_OBJECTS: dark objects on bright background (e.g. phase contrast)</li></ul>");
        enum SPLIT_MODE {FRAGMENT, SPLIT_IN_TWO}
        EnumChoiceParameter<SPLIT_MODE> splitMode= new EnumChoiceParameter<>("Split Mode", SPLIT_MODE.values(), SPLIT_MODE.FRAGMENT).setHint("FRAGMENT: apply a seeded watershed on EDM using local maxima as seeds <br/> SPLIT_IN_TWO: same as fragment but merges fragments so that only two remain. Order of merging depend on the edm median value at the interface between fragment so that the interface with the lowest value remains last");
        GroupParameter splitParameters = new GroupParameter("Split Parameters", splitMode).setHint("Parameters related to object splitting. ");

        public TrackPostProcessing() {
            super(new EnumChoiceParameter<>("Method", TRACK_POST_PROCESSING.values(), TRACK_POST_PROCESSING.SOLVE_SPLIT_MERGE).setEmphasized(true));
            setActionParameters(TRACK_POST_PROCESSING.SOLVE_SPLIT_MERGE, solveMerge, solveSplit, maxTrackLength, mergeContact, splitParameters);
        }
        // Deactivable interface
        boolean activated = true;
        @Override
        public boolean isActivated() { return activated; }
        @Override
        public void setActivated(boolean activated) { this.activated = activated; }
        @Override
        public JSONObject toJSONEntry() {
            JSONObject res= (JSONObject)super.toJSONEntry();
            if (!activated) Deactivable.appendActivated(res, activated);
            return res;
        }
        @Override
        public void initFromJSONEntry(Object jsonEntry) {
            activated = Deactivable.getActivated(jsonEntry);
            super.initFromJSONEntry(jsonEntry);
        }
        // ConditionalParameterAbstract
        @Override
        public TrackPostProcessing duplicate() {
            TrackPostProcessing res = new TrackPostProcessing(); // own parameters, referenced by its fields (which are used by the post-processing): they must not be replaced by copies
            res.getActionableParameter().setContentFrom(getActionableParameter());
            res.setContentFrom(this);
            transferStateArguments(this, res);
            return res;
        }
    }

    SimpleListParameter<TrackPostProcessing> trackPostProcessingList = new SimpleListParameter<>("Post-processing", new TrackPostProcessing()).setEmphasized(true);
    enum TRACK_POST_PROCESSING_WINDOW_MODE {WHOLE, INCREMENTAL, PER_SEGMENT}
    EnumChoiceParameter<TRACK_POST_PROCESSING_WINDOW_MODE> trackPPRange = new EnumChoiceParameter<>("Post-processing Range", TRACK_POST_PROCESSING_WINDOW_MODE.values(), TRACK_POST_PROCESSING_WINDOW_MODE.WHOLE).setEmphasized(true).setHint("WHOLE: post-processing is performed on the whole video (more precise, more time consuming). <br/>INCREMENTAL: post-processing is performed after each frame segment is processed, from the first processed frame to the last processed frame. <br/>PER_SEGMENT: post-processing is performed per window (less time consuming but less precise at segment edges)");
    IntegerParameter nGaps = new IntegerParameter("Gap Closing", 0).setLowerBound(0)
            .setHint("Maximal Gap size (in frame number) allowed in tracks, e.g. for objects that are not segmented at some frames (occlusion). Must be lower than <em>Input Window</em>.<br>Model must be exported with gap number greater or equal than this value. GREEDY: after the matching between successive frames, objects that are still not linked are matched across 1, 2, ... frames. GLOBAL: links across gaps are candidate links of the global linking (with an additional cost per missing frame). Leave 0 if no gaps are expected: gap closing can create a few wrong links")
            .addValidationFunction( g -> inputWindow.getIntValue() > g.getIntValue());

    // misc
    BoundedNumberParameter manualCurationMargin = new BoundedNumberParameter("Margin for manual curation", 0, 50, 0,  null).setHint("Semi-automatic Segmentation / Split requires prediction of EDM, which is performed in a minimal area. This parameter allows to add the margin (in pixel) around the minimal area in other to avoid side effects at prediction.");
    /** persistent cache of the predictions (see {@link #setPredictionCacheDirectory}) */
    static volatile java.nio.file.Path predictionCacheDirectory;
    GroupParameter prediction = new GroupParameter("Prediction", dlEngine, additionalInputChannels, additionalInputLabels, dlResizeAndScale, batchSize, predictionFrameSegment, inputWindow, next, frameSubsampling, predictCategory, faMode).setEmphasized(true).setHint("Parameters related to prediction by the neural network");
    GroupParameter segmentation = new GroupParameter("Segmentation", edmThreshold, minMaxEDM, objectThickness, minObjectSize, centerParameters, mergeCriterion, useGDCMGradientCriterionCond, manualCurationMargin).setEmphasized(true).setHint("Segmentation parameters");
    BooleanParameter segAlternatives = new BooleanParameter("Segmentation Alternatives", true).setHint("Each object can be kept as segmented, split, or merged with a neighbor, and the linking algorithm chooses the segmentation together with the links (replaces the SOLVE_SPLIT_MERGE post-processing). After a first linking, the segmenter (EDM) is asked for split / merge hypotheses around the objects involved in a split, a merge, a track start or a track end: the split of the object, its merges with the connected objects at the same frame; it tells whether they are possible and gives their interface value, whose calibrated log-odds give their cost. Then the linking is solved again with all hypotheses, each region being covered by at most one object");
    BoundedNumberParameter alternativeCost = new BoundedNumberParameter("Alternative Cost", 3, 0, null, null).setHint("Constant cost of changing the segmentation of an object (a merge, or a split shared by its parts), in the cost units of the linking algorithm (cost of a link at the maximal distance), added to the calibrated segmenter cost. The higher, the more the initial segmentation is preferred");
    BoundedNumberParameter segmenterCostWeight = new BoundedNumberParameter("Segmenter Cost Weight", 3, 1, 0, null).setHint("Weight of the segmenter cost of a hypothesis: - log-odds that the split / merge is correct, given the interface value of the segmenter (median EDM at the interface / median EDM of the local maxima: close to 1 inside a cell, close to 0 between cells). The log-odds are logistic in the interface value (see <em>Merge / Split Calibration</em>, estimable on curated data)");
    BoundedNumberParameter mergeQ50 = new BoundedNumberParameter("Merge Interface Value at P=0.5", 4, 0.8, null, null).setHint("Interface value at which a merge of two objects is as likely correct as not (calibration, estimable on curated data)");
    BoundedNumberParameter mergeSlope = new BoundedNumberParameter("Merge Slope", 4, 10, null, null).setHint("Log-odds that a merge is correct per unit of interface value (calibration; positive: a merge is more likely correct when the interface is inside a cell)");
    BoundedNumberParameter splitQ50 = new BoundedNumberParameter("Split Interface Value at P=0.5", 4, 0.5, null, null).setHint("Interface value at which a split of an object is as likely correct as not (calibration, estimable on curated data)");
    BoundedNumberParameter splitSlope = new BoundedNumberParameter("Split Slope", 4, -10, null, null).setHint("Log-odds that a split is correct per unit of interface value (calibration; negative: a split is more likely correct when the interface between the parts is low)");
    BoundedNumberParameter dispSplitQ50 = new BoundedNumberParameter("Displacement Split Fraction at P=0.5", 4, 0.25, null, null).setHint("Split of an object by its backward displacement (its pixels point into several objects of the previous frame): fraction of the pixels of the smallest part at which the split is as likely correct as not (calibration, estimable on curated data)");
    BoundedNumberParameter dispSplitSlope = new BoundedNumberParameter("Displacement Split Slope", 4, 20, null, null).setHint("Log-odds that a displacement split is correct per unit of fraction of the smallest part (calibration)");
    GroupParameter alternativeCalibration = new GroupParameter("Calibration", mergeQ50, mergeSlope, splitQ50, splitSlope, dispSplitQ50, dispSplitSlope).setHint("Probability that a split / merge proposed by the segmenter is correct, logistic in its interface value");
    BoundedNumberParameter alternativeRounds = new BoundedNumberParameter("Rounds", 0, 2, 1, 10).setHint("Number of rounds of hypothesis generation and linking (each round starts from the segmentation chosen by the previous one)");
    ConditionalParameter<Boolean> segAlternativesCond = new ConditionalParameter<>(segAlternatives).setActionParameters(true, alternativeCost, segmenterCostWeight, alternativeCalibration, alternativeRounds);
    BoundedNumberParameter consistencyProbability = new BoundedNumberParameter("Consistency Probability", 3, 0.9, 0, 1).setHint("The greedy matching is done first and its consistent links are kept as they are (pinned): the global linking only decides the ambiguous part, which makes the problem much smaller. A greedy link is consistent when the predictions agree with it in both directions: continuation (the centers of both objects translated by their predicted displacements fall into the other object, within <em>Link Distance Tolerance</em>; predicted single link forward for the earlier object and backward for the later one), division into two objects (several links predicted forward for the mother, single link backward for each daughter, whose translated centers fall into the mother), merge of two objects (symmetric, if merges are allowed); and no other object points to these objects. Links across gaps, objects split by their backward displacement and links whose predicted link multiplicity is below this probability are left to the global linking. 1: no link is pinned (slower)");
    BooleanParameter linkCalibration = new BooleanParameter("Calibrated Link Evidence", false).setHint("Each candidate link costs - <em>Link Evidence Weight</em> × log(probability that it is a true link), logistic in: the smallest pointing distance (forward / backward), the logit of the predicted probability of a single forward link of the source and of a single backward link of the target. It replaces the single-link probabilities of the event costs and weighs the displacement against the link multiplicity when they disagree. The coefficients can be estimated on curated data (logistic regression on candidate links)");
    BoundedNumberParameter linkEvidenceWeight = new BoundedNumberParameter("Link Evidence Weight", 3, 1, 0, null).setHint("Weight of - log(calibrated probability) of a link, in the cost units of the linking algorithm");
    BoundedNumberParameter linkCoefDistance = new BoundedNumberParameter("Pointing Distance Coefficient", 4, -1, null, null).setHint("Log-odds per pixel of pointing distance (calibration)");
    BoundedNumberParameter linkCoefFW = new BoundedNumberParameter("Forward Single-Link Coefficient", 4, 0.5, null, null).setHint("Log-odds per unit of logit of the predicted probability of a single forward link of the source (calibration)");
    BoundedNumberParameter linkCoefBW = new BoundedNumberParameter("Backward Single-Link Coefficient", 4, 0.5, null, null).setHint("Log-odds per unit of logit of the predicted probability of a single backward link of the target (calibration)");
    BoundedNumberParameter linkIntercept = new BoundedNumberParameter("Link Intercept", 4, 2, null, null).setHint("Log-odds of a link at pointing distance 0 with even single-link probabilities (calibration)");
    ConditionalParameter<Boolean> linkCalibrationCond = new ConditionalParameter<>(linkCalibration).setActionParameters(true, linkEvidenceWeight, linkCoefDistance, linkCoefFW, linkCoefBW, linkIntercept);
    BooleanParameter useSingleLinkProbability = new BooleanParameter("Use Single-Link Probability", false).setHint("If not set (default), a link between an object and its next object costs only its pointing distance: the link multiplicity is used for track starts / ends (- log(predicted probability of no link)) and divisions / merges. If set, the cost of such a link also includes - log(predicted probability of a single link) of both objects (forward for the earlier object, backward for the later one). The single-link probability is unreliable where the displacements are not, e.g. near the image edges (small edge objects are removed from the training labels): on curated nuclei, links predicted as no link while the displacements agree were all linked without it, and missed with it. Not used with <em>Calibrated Link Evidence</em> (which replaces these costs)");
    BoundedNumberParameter edgeObjectSize = new BoundedNumberParameter("Edge Object Size", 0, 0, 0, null).setHint("Edge rule. The training of the link multiplicity removes the small objects that touch the edges of the crops (<em>erase_edge_cell_size</em> of the training iterator): near the image edges, an object whose previous / next object is small and touches the edge is often predicted with no link. Objects that touch the edge of the image and whose size (pixels) is at most this value are small edge objects: the predicted probabilities of no link and single link of a small edge object, and of the objects linked to it by the displacements (in this direction), are ignored (a link costs its pointing distance, a track start / end its default cost; without <em>Use Single-Link Probability</em>, only the no-link probabilities are concerned). Set it to the training value. 0: not used");
    // linking method
    public enum LINKING_METHOD {GREEDY, GLOBAL}
    EnumChoiceParameter<LINKING_METHOD> linkingMethod = new EnumChoiceParameter<>("Linking Method", LINKING_METHOD.values(), LINKING_METHOD.GREEDY).setEmphasized(true).setHint("<ul><li>GREEDY: frame-by-frame matching (objects pointing to each other according to the predicted displacements and link multiplicity), followed by post-processing that corrects the inconsistencies (split / merge events)</li><li>GLOBAL: the greedy matching is done first and its consistent links are kept; the remaining (ambiguous) links of the whole parent track are chosen at once by integer linear programming (ILPLinker, module bacmman-ilp), using the predicted displacements (pointing distance, in pixels: links up to <em>Link Distance Tolerance</em>), link multiplicity (track start / end, division / merge; single link: see <em>Use Single-Link Probability</em>) and segmentation quality (maximal EDM value). It can also correct the segmentation (see <em>Segmentation Alternatives</em>) and replaces the post-processing. Gaps up to <em>Gap Closing</em> frames</li></ul>");
    BooleanParameter allowMerge = new BooleanParameter("Allow Merges", true).setHint("Whether two objects can be linked to the same next object (merge), e.g. an object that is under-segmented at the next frame. Divisions are always allowed");
    // legacy: before the Linking Method parameter, post-processing parameters and the linking algorithm were in the Tracking group
    final SimpleListParameter<TrackPostProcessing> legacyPostProcessing = new SimpleListParameter<>("Post-processing", new TrackPostProcessing());
    final EnumChoiceParameter<TRACK_POST_PROCESSING_WINDOW_MODE> legacyPPRange = new EnumChoiceParameter<>("Post-processing Range", TRACK_POST_PROCESSING_WINDOW_MODE.values(), TRACK_POST_PROCESSING_WINDOW_MODE.WHOLE);
    final PluginParameter<Linker> legacyLinker = new PluginParameter<>("Linking Algorithm", Linker.class, true);
    final BooleanParameter legacySegAlternatives = new BooleanParameter("Segmentation Alternatives", false);
    final ConditionalParameter<Boolean> legacySegAlternativesCond = new ConditionalParameter<>(legacySegAlternatives);
    final ConditionalParameter<Boolean> legacyLinkCalibrationCond = linkCalibrationCond.duplicate();
    ConditionalParameter<LINKING_METHOD> linkingMethodCond = new ConditionalParameter<>(linkingMethod).setEmphasized(true)
            .setActionParameters(LINKING_METHOD.GREEDY, trackPostProcessingList, trackPPRange)
            .setActionParameters(LINKING_METHOD.GLOBAL, allowMerge, segAlternativesCond, useSingleLinkProbability, edgeObjectSize, linkCalibrationCond, consistencyProbability)
            .setLegacyParameter((p, c) -> { // configurations saved before the Linking Method parameter
                trackPostProcessingList.initFromJSONEntry(legacyPostProcessing.toJSONEntry()); // (setContentFrom does not transfer the parameters of the elements)
                trackPPRange.setSelectedEnum(legacyPPRange.getSelectedEnum());
                if (legacyLinker.isOnePluginSet()) {
                    linkingMethod.setSelectedEnum(LINKING_METHOD.GLOBAL);
                    segAlternatives.setSelected(legacySegAlternatives.getSelected());
                    linkCalibrationCond.initFromJSONEntry(legacyLinkCalibrationCond.toJSONEntry());
                } else linkingMethod.setSelectedEnum(LINKING_METHOD.GREEDY);
            }, legacyPostProcessing, legacyPPRange, legacyLinker, legacySegAlternativesCond, legacyLinkCalibrationCond);
    GroupParameter tracking = new GroupParameter("Tracking", linkDistanceTolerance, nGaps, contactCriterionCond, growthRateRange, linkingMethodCond).setEmphasized(true).setHint("Link assignment parameters. Post-processing section allows to correct inconsistencies that can arise between displacement/link multiplicity/segmentation. The method SOLVE_SPLIT_MERGE only works if there are few errors, and can take a very long time otherwise. To reduce it's processing time, set the post-processing range to PER_SEGMENT");
    Parameter[] parameters = new Parameter[]{prediction, segmentation, tracking};

    // for test display
    protected final Map<SegmentedObject, Color> colorMap = new HashMapGetCreate.HashMapGetCreateRedirectedSync<>(t -> Palette.getColor(150, new Color(0, 0, 0), new Color(0, 0, 0), new Color(0, 0, 0)));
    public DiSTNet2D() {
        Consumer<BooleanParameter> lis = b -> dlResizeAndScale.setOutputNumber( 4 + (b.getSelected() ? 1 : 0) + ( next.getSelected() ? 1 : 0) ) ;
        predictCategory.addListener( lis );
        next.addListener( lis );
        dlResizeAndScale.addRankValidation( DLEngine.getRankSupplier(dlEngine, -1) );
        DLEngine.setZAxisValidation( dlEngine, dlResizeAndScale.getRankFunction() );
    }

    @Override
    public void segmentAndTrack(int objectClassIdx, List<SegmentedObject> parentTrack, TrackPreFilterSequence trackPreFilters, PostFilterSequence postFilters, SegmentedObjectFactory factory, TrackLinkEditor editor) {
        segmentTrack(objectClassIdx, parentTrack, trackPreFilters, postFilters, factory, editor, true, true);
    }

    @Override
    public void track(int objectClassIdx, List<SegmentedObject> parentTrack, TrackLinkEditor editor) {
        segmentTrack(objectClassIdx, parentTrack, null, null, null, editor, false, true);
    }

    /**
     * Segmentation step (predictions + segmentation, no links). With a prediction cache (see {@link #getPredictionCache}), predictions are stored for the tracking step
     */
    @Override
    public void segment(int objectClassIdx, List<SegmentedObject> parentTrack, TrackPreFilterSequence trackPreFilters, PostFilterSequence postFilters, SegmentedObjectFactory factory, TrackLinkEditor editor) {
        segmentTrack(objectClassIdx, parentTrack, trackPreFilters, postFilters, factory, editor, true, false);
    }

    /**
     * Tracking step (linking + post-processing) of objects segmented by {@link #segment}. Predictions are re-opened from the prediction cache if any (see {@link #getPredictionCache}), otherwise computed again (without track pre-filters)
     */
    @Override
    public void trackSegmented(int objectClassIdx, List<SegmentedObject> parentTrack, SegmentedObjectFactory factory, TrackLinkEditor editor) {
        segmentTrack(objectClassIdx, parentTrack, null, null, factory, editor, false, true);
    }

    public DiSTNet2D setLinkingMethod(LINKING_METHOD method) {
        this.linkingMethod.setSelectedEnum(method);
        return this;
    }

    /**
     * Global linking algorithm (ILPLinker, module bacmman-ilp, instantiated by name), configured from the parameters of DiSTNet2D: distances in pixels (distance scale = <em>Link Distance Tolerance</em>, links up to one scale, also across gaps), maximal gap = <em>Gap Closing</em>, divisions allowed, merges as set by <em>Allow Merges</em>, all objects kept (no object selection: segmentation errors are handled by the segmentation alternatives)
     */
    protected Linker createGlobalLinker() {
        PluginParameter<Linker> pp = new PluginParameter<>("Global Linker", Linker.class, false);
        pp.setPlugin("ILPLinker");
        if (!pp.isOnePluginSet()) throw new RuntimeException("DiSTNet2D: GLOBAL linking requires the ILPLinker plugin (module bacmman-ilp)");
        double tol = linkDistanceTolerance.getDoubleValue(), scale = Math.max(1, tol);
        setLinkerParameter(pp, "Distance Scale", scale);
        setLinkerParameter(pp, "Max. Distance", tol / scale);
        setLinkerParameter(pp, "Allow Gaps", nGaps.getIntValue() > 0);
        if (nGaps.getIntValue() > 0) {
            setLinkerParameter(pp, "Maximum Frame Gap", nGaps.getIntValue());
            setLinkerParameter(pp, "Max. Gap Distance", tol / scale);
        }
        setLinkerParameter(pp, "Distance Cost", linkCalibration.getSelected() ? 0 : 1); // the calibrated link evidence includes the pointing distance
        setLinkerParameter(pp, "Allow Splits", true);
        setLinkerParameter(pp, "Allow Merges", allowMerge.getSelected());
        setLinkerParameter(pp, "Object Selection", "NONE");
        setLinkerParameter(pp, "Time Limit", 30);
        return pp.instantiatePlugin();
    }

    static void setLinkerParameter(Parameter root, String name, Object value) {
        Parameter p = findParameter(root, name);
        if (p == null) throw new IllegalArgumentException("DiSTNet2D: parameter not found in the global linker: " + name);
        if (p instanceof ConditionalParameterAbstract) p = ((ConditionalParameterAbstract<?, ?>) p).getActionableParameter();
        if (p instanceof NumberParameter) ((NumberParameter<?>) p).setValue(((Number) value).doubleValue());
        else if (p instanceof BooleanParameter) ((BooleanParameter) p).setSelected((Boolean) value);
        else if (p instanceof AbstractChoiceParameter) ((AbstractChoiceParameter<?, ?>) p).setSelectedItem((String) value);
        else throw new IllegalArgumentException("DiSTNet2D: unsupported parameter type: " + name);
    }

    static Parameter findParameter(Parameter root, String name) {
        if (name.equals(root.getName())) return root;
        if (root instanceof ContainerParameter) for (Object c : ((ContainerParameter<?, ?>) root).getChildren()) {
            Parameter r = findParameter((Parameter) c, name);
            if (r != null) return r;
        }
        return null;
    }

    /**
     * Sets a persistent directory where the predicted maps are stored (one folder per parent object), and re-opened instead of running the network again when the prediction parameters (group <em>Prediction</em> and <em>Gap Closing</em>) are unchanged, for all DiSTNet2D instances of this JVM (e.g. benchmarks, diagnostics); null: none.
     * Track pre-filters are not checked: use another directory when they change. During a parameter optimization, predictions are cached in the cache of the run when no directory is set (see {@link bacmman.processing.optimization.PreFilterCache#pluginDirectory})
     */
    public static void setPredictionCacheDirectory(java.nio.file.Path directory) {
        predictionCacheDirectory = directory;
    }

    /**
     * @return cache of the predictions of {@param parentTrack}: the directory set by {@link #setPredictionCacheDirectory}, otherwise the cache of the optimization run of the track, otherwise null
     */
    DiSTNet2DPredictionCache getPredictionCache(List<SegmentedObject> parentTrack, DiskBackedImageManager dbim) {
        java.nio.file.Path root = predictionCacheDirectory;
        if (root == null) root = bacmman.processing.optimization.PreFilterCache.pluginDirectory(parentTrack, "DiSTNet2D");
        if (root == null || dbim == null) return null;
        StringBuilder key = new StringBuilder();
        for (Parameter p : prediction.getChildren()) key.append(p.getName()).append('=').append(p.toJSONEntry()).append(';');
        key.append("Gap Closing=").append(nGaps.getIntValue());
        return new DiSTNet2DPredictionCache(root, DiSTNet2DPredictionCache.key(key.toString()), nGaps.getIntValue(), dbim);
    }

    /**
     * Removes the objects that are not selected by the linker and adds the selected hypotheses to their parents
     * @return number of removed objects
     */
    static int applySelection(int objectClassIdx, List<SegmentedObject> parentTrack, Linker.LinkingResult<SegmentedObject> res, List<SegmentedObject> hypotheses, SegmentedObjectFactory factory) {
        int removed = 0;
        for (SegmentedObject p : parentTrack) {
            List<SegmentedObject> toRemove = p.getChildren(objectClassIdx).filter(o -> !res.isSelected(o)).collect(Collectors.toList());
            if (!toRemove.isEmpty()) {
                factory.removeFromParent(toRemove.toArray(new SegmentedObject[0]));
                removed += toRemove.size();
            }
        }
        Map<SegmentedObject, List<SegmentedObject>> added = hypotheses.stream().filter(res::isSelected).collect(Collectors.groupingBy(SegmentedObject::getParent));
        added.forEach((p, l) -> factory.addToParent(p, false, l.toArray(new SegmentedObject[0])));
        for (SegmentedObject p : parentTrack) factory.relabelChildren(p);
        return removed;
    }

    /**
     * Segmenter asked for split / merge hypotheses (as the post-processing): EDM split and merge with the interface criterion of the EDM (median EDM at the interface normalized by the median EDM of the local maxima of the regions, not inverted: close to 1 when the interface is inside a cell)
     */
    EDMCellSegmenter alternativeSegmenter() {
        return new EDMCellSegmenter<>()
                .setMinimalEDMValue(this.edmThreshold.getDoubleValue())
                .setMinSizePropagation(Math.max(4, this.objectThickness.getIntValue()/2))
                .setInterfaceParameters(SplitAndMerge.INTERFACE_VALUE.MEDIAN, true)
                .setInvert(false);
    }

    /**
     * @return interface value of the merge of {@param a} and {@param b} given by the segmenter, NaN if the merge is impossible. Objects whose regions touch: weakest interface between them. Objects in contact according to the <em>Contact Criterion</em> but separated by background: the segmenter is asked to split their union: the interface value of the split, or 1 if the union cannot be split (one object for the segmenter)
     */
    double mergeValue(EDMCellSegmenter seg, PredictionResults prediction, SegmentedObject a, SegmentedObject b, ToDoubleBiFunction<Region, Region> contact) {
        Image edm = prediction.edm.get(a.getParent());
        if (edm == null || a.getParent() != b.getParent()) return Double.NaN;
        double tol = Math.max(1, contactDistThld.getDoubleValue());
        if (!BoundingBox.intersect2D(a.getBounds(), b.getBounds(), (int) Math.ceil(tol))) return Double.NaN;
        Image edmI = edm instanceof DiskBackedImage ? ((DiskBackedImage) edm).getImage() : edm;
        // EDM cropped around the two objects (the segmenter works on the whole image it is given)
        MutableBoundingBox bds = new MutableBoundingBox(a.getBounds()).union(b.getBounds());
        int m = (int) Math.ceil(tol) + 2;
        bds.extend(new SimpleBoundingBox(-m, m, -m, m, 0, 0));
        BoundingBox inter = BoundingBox.getIntersection(bds, edmI.getBoundingBox());
        if (inter.sizeX() > 0 && inter.sizeY() > 0 && (inter.sizeX() < edmI.sizeX() || inter.sizeY() < edmI.sizeY())) edmI = edmI.cropWithOffset(inter);
        List<Region> l = new ArrayList<>(2);
        l.add(a.getRegion().duplicate());
        l.add(b.getRegion().duplicate());
        try {
            double v = seg.mergeInterfaceValue(edmI, a.getParent(), a.getStructureIdx(), l);
            if (!Double.isNaN(v)) return v;
            if (contact == null || contact.applyAsDouble(a.getRegion(), b.getRegion()) != 0) return Double.NaN;
            Region union = Region.merge(true, a.getRegion(), b.getRegion());
            List<Region> parts = new ArrayList<>();
            double vs = seg.splitInterfaceValue(edmI, a.getParent(), a.getStructureIdx(), union, parts);
            if (Double.isNaN(vs)) return 1;
            return Double.isInfinite(vs) ? 0 : vs;
        } catch (RuntimeException e) {
            return Double.NaN;
        }
    }

    /**
     * @param parts receives the parts
     * @return interface value of the split of {@param o} given by the segmenter (-∞ if the parts are not in contact), NaN if the object cannot be split
     */
    static double splitValue(EDMCellSegmenter seg, PredictionResults prediction, SegmentedObject o, List<Region> parts) {
        Image edm = prediction.edm.get(o.getParent());
        if (edm == null) return Double.NaN;
        try {
            double v = seg.splitInterfaceValue(edm instanceof DiskBackedImage ? ((DiskBackedImage) edm).getImage() : edm, o.getParent(), o.getStructureIdx(), o.getRegion().duplicate(), parts);
            if (parts.size() < 2) return Double.NaN;
            return v;
        } catch (RuntimeException e) {
            parts.clear();
            return Double.NaN;
        }
    }

    /**
     * Calibrated cost of a hypothesis: Alternative Cost - Segmenter Cost Weight × log-odds that the hypothesis is correct (logistic in the interface value, clipped to ± 5)
     */
    double alternativeCost(double interfaceValue, boolean merge) {
        double q50 = (merge ? mergeQ50 : splitQ50).getDoubleValue(), slope = (merge ? mergeSlope : splitSlope).getDoubleValue();
        double v = Double.isInfinite(interfaceValue) ? (interfaceValue > 0 ? 10 : -10) : interfaceValue;
        double logOdds = Math.max(-5, Math.min(5, slope * (v - q50)));
        return alternativeCost.getDoubleValue() - segmenterCostWeight.getDoubleValue() * logOdds;
    }

    /**
     * Sets the calibration of the hypothesis costs (see {@link #alternativeCalibrationData})
     */
    public DiSTNet2D setDisplacementSplitCalibration(double q50, double slope) {
        this.dispSplitQ50.setValue(q50);
        this.dispSplitSlope.setValue(slope);
        return this;
    }

    double displacementSplitCost(List<Region> parts) {
        double total = parts.stream().mapToDouble(Region::size).sum(), min = parts.stream().mapToDouble(Region::size).min().orElse(0);
        double logOdds = Math.max(-5, Math.min(5, dispSplitSlope.getDoubleValue() * (min / total - dispSplitQ50.getDoubleValue())));
        return alternativeCost.getDoubleValue() - segmenterCostWeight.getDoubleValue() * logOdds;
    }

    public DiSTNet2D setAlternativeCalibration(double mergeQ50, double mergeSlope, double splitQ50, double splitSlope) {
        this.mergeQ50.setValue(mergeQ50);
        this.mergeSlope.setValue(mergeSlope);
        this.splitQ50.setValue(splitQ50);
        this.splitSlope.setValue(splitSlope);
        return this;
    }

    public DiSTNet2D setLinkCalibration(double[] coefficients) {
        linkCoefDistance.setValue(coefficients[0]);
        linkCoefFW.setValue(coefficients[1]);
        linkCoefBW.setValue(coefficients[2]);
        linkIntercept.setValue(coefficients[3]);
        return this;
    }

    /**
     * Calibration data of the link evidence on curated objects: candidate links between successive frames (smallest pointing distance at most {@param maxDistance}) between the current objects, with their features (see {@link DiSTNet2DLinking#linkFeatures}) and whether they are curated links (the objects mostly overlap curated objects linked to each other). Predictions are read from the prediction cache (required, see {@link #setPredictionCacheDirectory})
     * @return features then label (1: true link) of each candidate
     */
    public List<double[]> linkCalibrationData(int objectClassIdx, List<SegmentedObject> parentTrack, Map<Integer, List<SegmentedObject>> groundTruth, double maxDistance) throws IOException {
        DiskBackedImageManager dbim = Core.getDiskBackedManager(parentTrack.get(0));
        DiSTNet2DPredictionCache cache = getPredictionCache(parentTrack, dbim);
        if (cache == null || !cache.contains(parentTrack)) throw new IllegalArgumentException("Predictions must be in the prediction cache (see DiSTNet2D.setPredictionCacheDirectory)");
        PredictionResults prediction = cache.load(parentTrack, null);
        DiSTNet2DLinking linking = new DiSTNet2DLinking(prediction, nGaps.getIntValue(), DiSTNet2DLinking.DISTANCE.MIN);
        linking.maxDistance = maxDistance;
        Map<Integer, List<SegmentedObject>> byFrame = SegmentedObjectUtils.getChildrenByFrame(parentTrack, objectClassIdx);
        Map<SegmentedObject, SegmentedObject> match = new HashMap<>();
        for (Map.Entry<Integer, List<SegmentedObject>> e : byFrame.entrySet()) {
            List<SegmentedObject> gt = groundTruth.get(e.getKey());
            if (gt == null) continue;
            for (SegmentedObject o : e.getValue()) {
                SegmentedObject b = null;
                double bo = 0.5 * o.getRegion().size();
                for (SegmentedObject g : gt) {
                    double ov = o.getRegion().getOverlapArea(g.getRegion(), null, null);
                    if (ov > bo) {
                        bo = ov;
                        b = g;
                    }
                }
                if (b != null) match.put(o, b);
            }
        }
        List<double[]> res = new ArrayList<>();
        for (int f : byFrame.keySet()) {
            List<SegmentedObject> prev = byFrame.get(f - 1), cur = byFrame.get(f);
            if (prev == null || groundTruth.get(f) == null || groundTruth.get(f - 1) == null) continue;
            for (SegmentedObject t : cur) for (SegmentedObject s : prev) {
                if (!BoundingBox.intersect2D(s.getBounds(), t.getBounds(), (int) Math.ceil(maxDistance + linking.maxDisplacement(t)))) continue;
                double[] feat = linking.linkFeatures(s, t);
                if (feat[0] > maxDistance) continue;
                SegmentedObject gs = match.get(s), gt = match.get(t);
                boolean label = gs != null && gt != null && SegmentedObjectEditor.getPrevious(gt).anyMatch(gs::equals);
                double[] r = Arrays.copyOf(feat, feat.length + 1);
                r[feat.length] = label ? 1 : 0;
                res.add(r);
            }
        }
        return res;
    }

    /**
     * Diagnostic of curated objects: their curated links, the current object that mostly overlaps them (more than half of it inside; the largest), its predicted link multiplicity at each gap (backward / forward: single, multiple, null) and the objects its displacements point to at each gap (pointing distance ≤ 20 px; curated identity frame-index when matched, otherwise s + index of the current object). Predictions are read from the prediction cache (required, see {@link #setPredictionCacheDirectory})
     * @param curated curated objects (from {@param groundTruth})
     * @return one report per curated object
     */
    public List<String> inspectCuratedObjects(int objectClassIdx, List<SegmentedObject> parentTrack, Map<Integer, List<SegmentedObject>> groundTruth, Collection<SegmentedObject> curated) throws IOException {
        DiskBackedImageManager dbim = Core.getDiskBackedManager(parentTrack.get(0));
        DiSTNet2DPredictionCache cache = getPredictionCache(parentTrack, dbim);
        if (cache == null || !cache.contains(parentTrack)) throw new IllegalArgumentException("Predictions must be in the prediction cache (see DiSTNet2D.setPredictionCacheDirectory)");
        PredictionResults prediction = cache.load(parentTrack, null);
        int ng = nGaps.getIntValue();
        DiSTNet2DLinking linking = new DiSTNet2DLinking(prediction, ng, DiSTNet2DLinking.DISTANCE.MIN);
        linking.maxDistance = 100;
        Map<Integer, List<SegmentedObject>> byFrame = SegmentedObjectUtils.getChildrenByFrame(parentTrack, objectClassIdx);
        Map<Integer, SegmentedObject> parents = parentTrack.stream().collect(Collectors.toMap(SegmentedObject::getFrame, p -> p));
        Map<SegmentedObject, SegmentedObject> gtToObject = new HashMap<>(), objectToGt = new HashMap<>();
        for (Map.Entry<Integer, List<SegmentedObject>> e : byFrame.entrySet()) {
            List<SegmentedObject> gt = groundTruth.get(e.getKey());
            if (gt == null) continue;
            for (SegmentedObject o : e.getValue()) {
                SegmentedObject b = null;
                double bo = 0.5 * o.getRegion().size();
                for (SegmentedObject g : gt) {
                    double ov = o.getRegion().getOverlapArea(g.getRegion(), null, null);
                    if (ov > bo) { bo = ov; b = g; }
                }
                if (b == null) continue;
                objectToGt.put(o, b);
                SegmentedObject cur = gtToObject.get(b);
                if (cur == null || cur.getRegion().size() < o.getRegion().size()) gtToObject.put(b, o);
            }
        }
        java.util.function.Function<SegmentedObject, String> gid = g -> g.getFrame() + "-" + g.getIdx();
        java.util.function.Function<SegmentedObject, String> oid = o -> objectToGt.containsKey(o) ? gid.apply(objectToGt.get(o)) : "s" + o.getFrame() + "-" + o.getIdx();
        java.util.function.Function<Point, String> pt = p -> p == null ? "-" : String.format("(%.0f, %.0f)", p.get(0), p.get(1));
        List<String> res = new ArrayList<>();
        for (SegmentedObject g : curated) {
            StringBuilder sb = new StringBuilder();
            Point gc = g.getRegion().getGeomCenter(false);
            sb.append(String.format("curated %s %s size %.0f prev %s next %s", gid.apply(g), pt.apply(gc), g.getRegion().size(), SegmentedObjectEditor.getPrevious(g).map(gid).collect(Collectors.toList()), SegmentedObjectEditor.getNext(g).map(gid).collect(Collectors.toList())));
            SegmentedObject o = gtToObject.get(g);
            if (o == null) {
                sb.append(" | not segmented");
                res.add(sb.toString());
                continue;
            }
            sb.append(String.format(" | object s%d-%d %s size %.0f", o.getFrame(), o.getIdx(), pt.apply(o.getRegion().getGeomCenter(false)), o.getRegion().size()));
            double[] p = linking.probabilities(o), d = linking.displacement(o);
            for (int dir = 0; dir < 2; ++dir) {
                boolean fw = dir == 1;
                sb.append(fw ? "\n    FW:" : "\n    BW:");
                for (int gap = 0; gap <= ng; ++gap) {
                    int off = 6 * gap + 3 * dir;
                    sb.append(String.format(" gap%d [s %.2f m %.2f n %.2f]", gap, p[off], p[off + 1], p[off + 2]));
                    int f2 = o.getFrame() + (fw ? gap + 1 : -gap - 1);
                    SegmentedObject p1 = parents.get(o.getFrame()), p2 = parents.get(f2);
                    if (p1 == null || p2 == null || Double.isNaN(d[off])) continue;
                    Offset trans = p2.getBounds().duplicate().translate(p1.getBounds().duplicate().reverseOffset());
                    Point c = getTranslatedCenter(o, d[off], d[off + 1], d[off + 2], trans);
                    List<String> targets = new ArrayList<>();
                    for (SegmentedObject t : byFrame.getOrDefault(f2, Collections.emptyList())) {
                        double dist = linking.pointingDistance(c, t);
                        if (dist <= 20) targets.add(String.format("%s:%.1f", oid.apply(t), dist));
                    }
                    sb.append(" -> ").append(pt.apply(c)).append(" ").append(targets);
                }
            }
            res.add(sb.toString());
        }
        return res;
    }

    /**
     * Curated single links (a -> b at successive frames, a has a single next and b a single previous) whose objects are segmented (largest current object mostly inside each curated object) and for which the predicted link multiplicity is inconsistent: "no link" is the most probable class forward for a or backward for b. Predictions are read from the prediction cache (required, see {@link #setPredictionCacheDirectory})
     * @return rows: curated a, curated b, Boolean null forward, Boolean null backward, Double forward pointing distance, Double backward pointing distance, Integer distance of a to the parent border, Double size of the object of a, Double size of the object of b, Boolean object of a touches the parent edge, Boolean object of b touches the parent edge
     */
    public List<Object[]> nullPredictedCuratedLinks(int objectClassIdx, List<SegmentedObject> parentTrack, Map<Integer, List<SegmentedObject>> groundTruth) throws IOException {
        DiskBackedImageManager dbim = Core.getDiskBackedManager(parentTrack.get(0));
        DiSTNet2DPredictionCache cache = getPredictionCache(parentTrack, dbim);
        if (cache == null || !cache.contains(parentTrack)) throw new IllegalArgumentException("Predictions must be in the prediction cache (see DiSTNet2D.setPredictionCacheDirectory)");
        PredictionResults prediction = cache.load(parentTrack, null);
        DiSTNet2DLinking linking = new DiSTNet2DLinking(prediction, nGaps.getIntValue(), DiSTNet2DLinking.DISTANCE.MIN);
        linking.maxDistance = 100;
        Map<Integer, List<SegmentedObject>> byFrame = SegmentedObjectUtils.getChildrenByFrame(parentTrack, objectClassIdx);
        Map<SegmentedObject, SegmentedObject> gtToObject = new HashMap<>();
        for (Map.Entry<Integer, List<SegmentedObject>> e : byFrame.entrySet()) {
            List<SegmentedObject> gt = groundTruth.get(e.getKey());
            if (gt == null) continue;
            for (SegmentedObject o : e.getValue()) {
                SegmentedObject b = null;
                double bo = 0.5 * o.getRegion().size();
                for (SegmentedObject g : gt) {
                    double ov = o.getRegion().getOverlapArea(g.getRegion(), null, null);
                    if (ov > bo) { bo = ov; b = g; }
                }
                if (b == null) continue;
                SegmentedObject cur = gtToObject.get(b);
                if (cur == null || cur.getRegion().size() < o.getRegion().size()) gtToObject.put(b, o);
            }
        }
        java.util.function.Predicate<double[]> isNull = p -> p != null && p[2] > p[0] && p[2] > p[1];
        List<Object[]> res = new ArrayList<>();
        for (Map.Entry<Integer, List<SegmentedObject>> e : groundTruth.entrySet()) {
            if (groundTruth.get(e.getKey() + 1) == null) continue;
            for (SegmentedObject a : e.getValue()) {
                List<SegmentedObject> next = SegmentedObjectEditor.getNext(a).collect(Collectors.toList());
                if (next.size() != 1 || next.get(0).getFrame() != a.getFrame() + 1) continue;
                SegmentedObject b = next.get(0);
                if (SegmentedObjectEditor.getPrevious(b).count() != 1) continue;
                SegmentedObject oa = gtToObject.get(a), ob = gtToObject.get(b);
                if (oa == null || ob == null) continue;
                boolean nFW = isNull.test(linking.linkMultiplicity(oa, true)), nBW = isNull.test(linking.linkMultiplicity(ob, false));
                if (!nFW && !nBW) continue;
                double[] pd = linking.pointingDistances(oa, ob);
                BoundingBox bb = a.getBounds(), pb = a.getParent().getBounds();
                if (!a.getRegion().isAbsoluteLandMark()) bb = new SimpleBoundingBox(bb).translate(pb);
                int border = Math.min(Math.min(bb.xMin() - pb.xMin(), pb.xMax() - bb.xMax()), Math.min(bb.yMin() - pb.yMin(), pb.yMax() - bb.yMax()));
                boolean touchA = touchesParentEdge(oa), touchB = touchesParentEdge(ob);
                res.add(new Object[]{a, b, nFW, nBW, pd[0], pd[1], border, oa.getRegion().size(), ob.getRegion().size(), touchA, touchB});
            }
        }
        return res;
    }

    /** whether {@param o} touches the edge of its parent (2D) */
    static boolean touchesParentEdge(SegmentedObject o) {
        BoundingBox pb = o.getParent().getBounds();
        if (!o.getRegion().isAbsoluteLandMark()) pb = new SimpleBoundingBox(pb).resetOffset();
        return BoundingBox.touchEdges2D(pb, o.getBounds());
    }

    /**
     * Calibration data of the predicted link multiplicity (gap 0) on curated objects: for each current object that mostly overlaps a curated object (more than half of it inside), in each direction where the adjacent frame has curated objects: predicted probabilities [single, multiple, null] and the curated class (0: single, 1: multiple, 2: null: number of curated links of the curated object in this direction). Predictions are read from the prediction cache (required, see {@link #setPredictionCacheDirectory})
     * @return rows: direction (0: backward, 1: forward), p single, p multiple, p null, curated class, mean intensity of the curated object (channel of the object class), distance of the curated object to the parent border, forward and backward pointing distances of the curated link when it is single and the partner is segmented (NaN otherwise)
     */
    public List<double[]> linkMultiplicityCalibrationData(int objectClassIdx, List<SegmentedObject> parentTrack, Map<Integer, List<SegmentedObject>> groundTruth) throws IOException {
        DiskBackedImageManager dbim = Core.getDiskBackedManager(parentTrack.get(0));
        DiSTNet2DPredictionCache cache = getPredictionCache(parentTrack, dbim);
        if (cache == null || !cache.contains(parentTrack)) throw new IllegalArgumentException("Predictions must be in the prediction cache (see DiSTNet2D.setPredictionCacheDirectory)");
        PredictionResults prediction = cache.load(parentTrack, null);
        DiSTNet2DLinking linking = new DiSTNet2DLinking(prediction, nGaps.getIntValue(), DiSTNet2DLinking.DISTANCE.MIN);
        linking.maxDistance = 100;
        Map<Integer, List<SegmentedObject>> byFrame = SegmentedObjectUtils.getChildrenByFrame(parentTrack, objectClassIdx);
        Map<SegmentedObject, SegmentedObject> objectToGT = new LinkedHashMap<>(), gtToObject = new HashMap<>(); // gtToObject: largest object mostly inside the curated object
        for (Map.Entry<Integer, List<SegmentedObject>> e : byFrame.entrySet()) {
            List<SegmentedObject> gt = groundTruth.get(e.getKey());
            if (gt == null) continue;
            for (SegmentedObject o : e.getValue()) {
                SegmentedObject b = null;
                double bo = 0.5 * o.getRegion().size();
                for (SegmentedObject g : gt) {
                    double ov = o.getRegion().getOverlapArea(g.getRegion(), null, null);
                    if (ov > bo) { bo = ov; b = g; }
                }
                if (b == null) continue;
                objectToGT.put(o, b);
                SegmentedObject cur = gtToObject.get(b);
                if (cur == null || cur.getRegion().size() < o.getRegion().size()) gtToObject.put(b, o);
            }
        }
        List<double[]> res = new ArrayList<>();
        for (Map.Entry<SegmentedObject, SegmentedObject> e : objectToGT.entrySet()) {
            SegmentedObject o = e.getKey(), b = e.getValue();
            int f = o.getFrame();
            double intensity = BasicMeasurements.getMeanValue(b.getRegion(), b.getParent().getRawImage(objectClassIdx));
            BoundingBox bb = b.getBounds(), pb = b.getParent().getBounds();
            if (!b.getRegion().isAbsoluteLandMark()) bb = new SimpleBoundingBox(bb).translate(pb);
            int border = Math.min(Math.min(bb.xMin() - pb.xMin(), pb.xMax() - bb.xMax()), Math.min(bb.yMin() - pb.yMin(), pb.yMax() - bb.yMax()));
            for (int dir = 0; dir <= 1; ++dir) {
                if (groundTruth.get(dir == 1 ? f + 1 : f - 1) == null) continue;
                double[] p = linking.linkMultiplicity(o, dir == 1);
                if (p == null) continue;
                List<SegmentedObject> partners = (dir == 1 ? SegmentedObjectEditor.getNext(b) : SegmentedObjectEditor.getPrevious(b)).collect(Collectors.toList());
                int n = partners.size();
                double dFW = Double.NaN, dBW = Double.NaN; // pointing distances of the curated link (single links), NaN if the partner is not segmented
                if (n == 1) {
                    SegmentedObject o2 = gtToObject.get(partners.get(0));
                    if (o2 != null) {
                        double[] pd = dir == 1 ? linking.pointingDistances(o, o2) : linking.pointingDistances(o2, o);
                        dFW = pd[0]; dBW = pd[1];
                    }
                }
                res.add(new double[]{dir, p[0], p[1], p[2], n == 1 ? 0 : (n == 0 ? 2 : 1), intensity, border, dFW, dBW});
            }
        }
        return res;
    }

    /**
     * Diagnostic of the curated divisions (curated objects with at least 2 next curated objects) with the current objects of {@param parentTrack}: current objects that mostly overlap the mother and each daughter (an object matches a curated object if more than half of it is inside), predicted link multiplicity [single, multiple, null] of the mother (forward) and of the daughters (backward), pointing distances (forward: mother to daughter, backward: daughter to mother; see {@link DiSTNet2DLinking#pointingDistances}), and the object of the mother frame that each daughter points to backward. Predictions are read from the prediction cache (required, see {@link #setPredictionCacheDirectory})
     * @return one line per curated division
     */
    public List<String> divisionDiagnostic(int objectClassIdx, List<SegmentedObject> parentTrack, Map<Integer, List<SegmentedObject>> groundTruth) throws IOException {
        DiskBackedImageManager dbim = Core.getDiskBackedManager(parentTrack.get(0));
        DiSTNet2DPredictionCache cache = getPredictionCache(parentTrack, dbim);
        if (cache == null || !cache.contains(parentTrack)) throw new IllegalArgumentException("Predictions must be in the prediction cache (see DiSTNet2D.setPredictionCacheDirectory)");
        PredictionResults prediction = cache.load(parentTrack, null);
        DiSTNet2DLinking linking = new DiSTNet2DLinking(prediction, nGaps.getIntValue(), DiSTNet2DLinking.DISTANCE.MIN);
        linking.maxDistance = 100;
        Map<Integer, List<SegmentedObject>> byFrame = SegmentedObjectUtils.getChildrenByFrame(parentTrack, objectClassIdx);
        Map<SegmentedObject, List<SegmentedObject>> gtToObjects = new HashMap<>(); // curated object -> current objects mostly inside it
        Map<SegmentedObject, SegmentedObject> objectToGT = new HashMap<>();
        for (Map.Entry<Integer, List<SegmentedObject>> e : byFrame.entrySet()) {
            List<SegmentedObject> gt = groundTruth.get(e.getKey());
            if (gt == null) continue;
            for (SegmentedObject o : e.getValue()) {
                SegmentedObject b = null;
                double bo = 0.5 * o.getRegion().size();
                for (SegmentedObject g : gt) {
                    double ov = o.getRegion().getOverlapArea(g.getRegion(), null, null);
                    if (ov > bo) { bo = ov; b = g; }
                }
                if (b != null) {
                    gtToObjects.computeIfAbsent(b, k -> new ArrayList<>()).add(o);
                    objectToGT.put(o, b);
                }
            }
        }
        java.util.function.Function<double[], String> fmt = a -> a == null ? "NA" : String.format("[%.2f %.2f %.2f]", a[0], a[1], a[2]);
        java.util.function.Function<SegmentedObject, String> c = o -> { Point p = o.getRegion().getGeomCenter(false); return String.format("(%.0f,%.0f)", p.get(0), p.get(1)); };
        List<String> res = new ArrayList<>();
        for (List<SegmentedObject> gtF : groundTruth.values()) for (SegmentedObject gm : gtF) {
            List<SegmentedObject> gd = SegmentedObjectEditor.getNext(gm).collect(Collectors.toList());
            if (gd.size() < 2) continue;
            StringBuilder sb = new StringBuilder();
            sb.append(String.format("DIV %s f=%d mother=%s", gm.getPositionName(), gm.getFrame(), c.apply(gm)));
            List<SegmentedObject> mObj = gtToObjects.getOrDefault(gm, Collections.emptyList());
            sb.append(" | mother objects=").append(mObj.size());
            SegmentedObject m = mObj.stream().max(Comparator.comparingDouble(o -> o.getRegion().size())).orElse(null);
            sb.append(String.format(" curated size=%.0f intensity=%.0f", (double) gm.getRegion().size(), BasicMeasurements.getMeanValue(gm.getRegion(), gm.getParent().getRawImage(objectClassIdx))));
            if (m != null) sb.append(String.format(" object size=%.0f", (double) m.getRegion().size())).append(" LM FW=").append(fmt.apply(linking.linkMultiplicity(m, true)));
            for (SegmentedObject g : gd) {
                List<SegmentedObject> dObj = gtToObjects.getOrDefault(g, Collections.emptyList());
                sb.append(" | daughter ").append(c.apply(g)).append(" objects=").append(dObj.size());
                SegmentedObject d = dObj.stream().max(Comparator.comparingDouble(o -> o.getRegion().size())).orElse(null);
                if (d == null) {
                    // current object containing most of the daughter (e.g. both daughters in one object: under-segmentation)
                    SegmentedObject best = null; double bo = 0;
                    for (SegmentedObject o : byFrame.getOrDefault(g.getFrame(), Collections.emptyList())) {
                        double ov = o.getRegion().getOverlapArea(g.getRegion(), null, null);
                        if (ov > bo) { bo = ov; best = o; }
                    }
                    if (best != null) sb.append(String.format(" (inside object of size %.0f covering %.2f, matched to curated %s)", (double) best.getRegion().size(), bo / g.getRegion().size(), objectToGT.containsKey(best) ? c.apply(objectToGT.get(best)) : "none"));
                    continue;
                }
                sb.append(" LM BW=").append(fmt.apply(linking.linkMultiplicity(d, false)));
                if (m != null) {
                    double[] pd = linking.pointingDistances(m, d);
                    sb.append(String.format(" dFW=%.1f dBW=%.1f", pd[0], pd[1]));
                }
                // object of the mother frame that the daughter points to backward
                SegmentedObject target = null; double bd = Double.POSITIVE_INFINITY;
                for (SegmentedObject o : byFrame.getOrDefault(gm.getFrame(), Collections.emptyList())) {
                    double dd = linking.pointingDistances(o, d)[1];
                    if (dd < bd) { bd = dd; target = o; }
                }
                if (target != null && target != m) sb.append(String.format(" BW points to %s (d=%.1f, curated %s)", c.apply(target), bd, objectToGT.containsKey(target) ? c.apply(objectToGT.get(target)) : "none"));
            }
            res.add(sb.toString());
        }
        return res;
    }

    /**
     * Calibration data of the split / merge hypotheses on curated objects: every object (split) and every pair of objects connected at the same frame (merge) of the frames that contain curated objects, with the interface value given by the segmenter and whether the hypothesis is correct (merge: both objects mostly overlap the same curated object; split: the parts mostly overlap distinct curated objects). Predictions are read from the prediction cache (required, see {@link #setPredictionCacheDirectory})
     * @param objects current objects by frame (e.g. the segmentation of the parent track)
     * @param groundTruth curated objects by frame
     * @return merge data, split data: (interface value, 1 if correct else 0), then displacement split data: (fraction of the smallest part, 1 if correct else 0)
     */
    public List<List<double[]>> alternativeCalibrationData(int objectClassIdx, List<SegmentedObject> parentTrack, Map<Integer, List<SegmentedObject>> groundTruth) throws IOException {
        DiskBackedImageManager dbim = Core.getDiskBackedManager(parentTrack.get(0));
        DiSTNet2DPredictionCache cache = getPredictionCache(parentTrack, dbim);
        if (cache == null || !cache.contains(parentTrack)) throw new IllegalArgumentException("Predictions must be in the prediction cache (see DiSTNet2D.setPredictionCacheDirectory)");
        PredictionResults prediction = cache.load(parentTrack, null);
        EDMCellSegmenter seg = alternativeSegmenter();
        ToDoubleBiFunction<Region, Region> contactF = contact(contactDistThld.getDoubleValue(), null, false);
        List<double[]> merge = new ArrayList<>(), split = new ArrayList<>(), dispSplit = new ArrayList<>();
        DiSTNet2DLinking linking = new DiSTNet2DLinking(prediction, nGaps.getIntValue(), DiSTNet2DLinking.DISTANCE.MIN);
        double minSize = Math.max(minObjectSize.getDoubleValue(), 1);
        Map<Integer, List<SegmentedObject>> byFrame = SegmentedObjectUtils.getChildrenByFrame(parentTrack, objectClassIdx);
        BiFunction<Region, List<SegmentedObject>, SegmentedObject> best = (r, gt) -> {
            SegmentedObject b = null;
            double bo = 0.5 * r.size();
            for (SegmentedObject g : gt) {
                double ov = r.getOverlapArea(g.getRegion(), null, null);
                if (ov > bo) {
                    bo = ov;
                    b = g;
                }
            }
            return b;
        };
        for (SegmentedObject p : parentTrack) {
            List<SegmentedObject> gt = groundTruth.get(p.getFrame());
            if (gt == null || gt.isEmpty()) continue;
            List<SegmentedObject> objects = p.getChildren(objectClassIdx).collect(Collectors.toList());
            Map<SegmentedObject, SegmentedObject> match = new HashMap<>();
            for (SegmentedObject o : objects) match.put(o, best.apply(o.getRegion(), gt));
            for (int i = 0; i < objects.size(); ++i) {
                SegmentedObject a = objects.get(i);
                for (int j = i + 1; j < objects.size(); ++j) {
                    double v = mergeValue(seg, prediction, a, objects.get(j), contactF);
                    if (Double.isNaN(v)) continue;
                    SegmentedObject ga = match.get(a), gb = match.get(objects.get(j));
                    merge.add(new double[]{v, ga != null && ga == gb ? 1 : 0});
                }
                List<Region> parts = new ArrayList<>();
                double v = splitValue(seg, prediction, a, parts);
                if (Double.isNaN(v)) continue;
                Set<SegmentedObject> gp = new HashSet<>();
                boolean ok = true;
                for (Region r : parts) {
                    SegmentedObject g = best.apply(r, gt);
                    if (g == null || !gp.add(g)) ok = false;
                }
                split.add(new double[]{Double.isInfinite(v) ? -10 : v, ok ? 1 : 0});
            }
            List<SegmentedObject> prevF = byFrame.get(p.getFrame() - 1);
            if (prevF != null) for (SegmentedObject a : objects) {
                int margin = (int) Math.ceil(linking.maxDisplacement(a)) + 2;
                List<SegmentedObject> near = prevF.stream().filter(q -> BoundingBox.intersect2D(a.getBounds(), q.getBounds(), margin)).collect(Collectors.toList());
                List<Region> parts = linking.displacementSplit(a, near, minSize);
                if (parts.size() < 2) continue;
                Set<SegmentedObject> gp = new HashSet<>();
                boolean ok = true;
                for (Region r : parts) {
                    SegmentedObject g = best.apply(r, gt);
                    if (g == null || !gp.add(g)) ok = false;
                }
                double total = parts.stream().mapToDouble(Region::size).sum(), min = parts.stream().mapToDouble(Region::size).min().orElse(0);
                dispSplit.add(new double[]{min / total, ok ? 1 : 0});
            }
        }
        return Arrays.asList(merge, split, dispSplit);
    }

    /**
     * Segmentation alternatives around the objects involved in an event of {@param res} (split, merge, track start or end away from the first / last frame), asked to the segmenter (see {@link #alternativeSegmenter}): split of the object, merges with the connected objects at the same frame, and merges of the objects linked to a split (resp. merge) object. The segmenter tells whether a split / merge is possible and gives its interface value, from which the cost of the hypothesis is computed (see {@link #alternativeCost}).
     * Atoms (regions that must be covered at most once) are the parts of split objects and the other objects; each atom gives a group: the objects (initial, split part, merges) that contain it
     * @param hypotheses receives the hypothesis objects (not added to their parents)
     * @param rewardScale receives the reward scale of hypotheses: number of initial objects of a merge, size proportion of a part
     * @param costOffset receives the cost of hypotheses (a split cost is shared by its parts)
     * @return cover groups
     */
    List<List<SegmentedObject>> alternatives(int objectClassIdx, List<SegmentedObject> parentTrack, Linker.LinkingResult<SegmentedObject> res, PredictionResults prediction, DiSTNet2DLinking linking, List<SegmentedObject> hypotheses, Map<SegmentedObject, Double> rewardScale, Map<SegmentedObject, Double> costOffset) {
        return alternatives(objectClassIdx, parentTrack, res, prediction, linking, hypotheses, rewardScale, costOffset, Collections.emptySet());
    }

    /**
     * @param fixed objects whose links are pinned (consistent links of a first linking): no alternative is generated for them
     */
    List<List<SegmentedObject>> alternatives(int objectClassIdx, List<SegmentedObject> parentTrack, Linker.LinkingResult<SegmentedObject> res, PredictionResults prediction, DiSTNet2DLinking linking, List<SegmentedObject> hypotheses, Map<SegmentedObject, Double> rewardScale, Map<SegmentedObject, Double> costOffset, Set<SegmentedObject> fixed) {
        Map<Integer, List<SegmentedObject>> byFrame = SegmentedObjectUtils.getChildrenByFrame(parentTrack, objectClassIdx);
        if (byFrame.isEmpty()) return Collections.emptyList();
        int minF = byFrame.keySet().stream().mapToInt(i -> i).min().getAsInt(), maxF = byFrame.keySet().stream().mapToInt(i -> i).max().getAsInt();
        ObjectGraph<SegmentedObject> g = res.graph;
        EDMCellSegmenter seg = alternativeSegmenter();
        ToDoubleBiFunction<Region, Region> contactF = contact(contactDistThld.getDoubleValue(), null, false);
        Set<SegmentedObject> toSplit = new LinkedHashSet<>();
        Map<UnaryPair<SegmentedObject>, Double> toMerge = new LinkedHashMap<>();
        BiConsumer<SegmentedObject, SegmentedObject> tryMerge = (a, b) -> {
            if (a == b || a.getFrame() != b.getFrame() || fixed.contains(a) || fixed.contains(b)) return;
            UnaryPair<SegmentedObject> key = a.compareTo(b) <= 0 ? new UnaryPair<>(a, b) : new UnaryPair<>(b, a);
            if (toMerge.containsKey(key)) return;
            double v = mergeValue(seg, prediction, key.key, key.value, contactF);
            if (!Double.isNaN(v)) toMerge.put(key, v);
        };
        Map<SegmentedObject, List<Region>> displacementSplits = new HashMap<>();
        double minSize = Math.max(minObjectSize.getDoubleValue(), 1);
        for (List<SegmentedObject> l : byFrame.values()) for (SegmentedObject o : l) {
            if (fixed.contains(o)) continue;
            List<SegmentedObject> next = g.getAllNexts(o), prev = g.getAllPrevious(o);
            // under-segmentation: several predicted backward links, or a merge: split by the backward displacement
            List<SegmentedObject> prevF = byFrame.get(o.getFrame() - 1);
            if (prevF != null) { // previous objects near o (bounds within the largest displacement)
                BoundingBox ob = o.getBounds();
                int margin = (int) Math.ceil(linking.maxDisplacement(o)) + 2;
                List<SegmentedObject> near = prevF.stream().filter(q -> BoundingBox.intersect2D(ob, q.getBounds(), margin)).collect(Collectors.toList());
                List<Region> parts = linking.displacementSplit(o, near, minSize);
                if (parts.size() >= 2) displacementSplits.put(o, parts);
            }
            boolean event = next.size() > 1 || prev.size() > 1 || (prev.isEmpty() && o.getFrame() > minF) || (next.isEmpty() && o.getFrame() < maxF);
            if (!event) continue;
            toSplit.add(o);
            for (SegmentedObject n : l) tryMerge.accept(o, n);
            for (List<SegmentedObject> linked : Arrays.asList(next, prev)) if (linked.size() > 1) for (int i = 0; i < linked.size(); ++i) for (int j = i + 1; j < linked.size(); ++j) tryMerge.accept(linked.get(i), linked.get(j));
        }
        int[] idx = new int[]{100000};
        Map<SegmentedObject, List<SegmentedObject>> parts = new HashMap<>();
        Set<SegmentedObject> allSplit = new LinkedHashSet<>(displacementSplits.keySet());
        allSplit.addAll(toSplit);
        for (SegmentedObject o : allSplit) {
            List<Region> regions;
            double cost;
            if (displacementSplits.containsKey(o)) { // cost from the calibrated fraction of the smallest part
                regions = displacementSplits.get(o);
                cost = displacementSplitCost(regions);
            } else {
                regions = new ArrayList<>();
                double v = splitValue(seg, prediction, o, regions);
                if (Double.isNaN(v)) continue;
                cost = alternativeCost(v, false);
            }
            double size = o.getRegion().size();
            List<SegmentedObject> pl = new ArrayList<>();
            for (Region r : regions) {
                r.setCenter(Medoid.computeMedoid(r));
                SegmentedObject h = new SegmentedObject(o.getFrame(), objectClassIdx, idx[0]++, r, o.getParent());
                pl.add(h);
                rewardScale.put(h, r.size() / size);
                costOffset.put(h, cost / regions.size());
            }
            parts.put(o, pl);
            hypotheses.addAll(pl);
        }
        Map<SegmentedObject, List<SegmentedObject>> mergesOf = new HashMap<>();
        toMerge.forEach((p, v) -> {
            Region r = Region.merge(true, p.key.getRegion(), p.value.getRegion());
            r.setCenter(Medoid.computeMedoid(r));
            SegmentedObject h = new SegmentedObject(p.key.getFrame(), objectClassIdx, idx[0]++, r, p.key.getParent());
            rewardScale.put(h, 2.);
            costOffset.put(h, alternativeCost(v, true));
            hypotheses.add(h);
            mergesOf.computeIfAbsent(p.key, k -> new ArrayList<>()).add(h);
            mergesOf.computeIfAbsent(p.value, k -> new ArrayList<>()).add(h);
        });
        List<List<SegmentedObject>> groups = new ArrayList<>();
        Set<SegmentedObject> initial = new HashSet<>(parts.keySet());
        initial.addAll(mergesOf.keySet());
        for (SegmentedObject o : initial) {
            List<SegmentedObject> merges = mergesOf.getOrDefault(o, Collections.emptyList());
            List<SegmentedObject> atoms = parts.getOrDefault(o, Collections.singletonList(o));
            for (SegmentedObject a : atoms) {
                List<SegmentedObject> group = new ArrayList<>();
                group.add(a);
                if (a != o) group.add(o);
                group.addAll(merges);
                if (group.size() > 1) groups.add(group);
            }
        }
        return groups;
    }

    /**
     * Global linking of the objects of the parent track with {@param linker} (see {@link DiSTNet2DLinking}). Objects discarded by the linker are removed
     * @param linkMultiplicityMapContainer receives the predicted link multiplicity, forward and backward
     * @return links that could not be set in the objects (complex links)
     */
    /**
     * @param greedyLinks links of a first (greedy) linking, whose consistent links are pinned (see {@link DiSTNet2DLinking#consistentLinks}); null: none
     */
    protected Set<UnaryPair<SegmentedObject>> linkGlobally(int objectClassIdx, List<SegmentedObject> parentTrack, PredictionResults prediction, Linker linker, SegmentedObjectFactory factory, TrackLinkEditor editor, Map<SegmentedObject, LinkMultiplicity>[] linkMultiplicityMapContainer, Collection<UnaryPair<SegmentedObject>> greedyLinks) {
        long t0 = System.currentTimeMillis();
        DiSTNet2DLinking linking = new DiSTNet2DLinking(prediction, nGaps.getIntValue(), DiSTNet2DLinking.DISTANCE.MIN);
        if (linkCalibration.getSelected()) {
            linking.linkCoefficients = new double[]{linkCoefDistance.getDoubleValue(), linkCoefFW.getDoubleValue(), linkCoefBW.getDoubleValue(), linkIntercept.getDoubleValue()};
            linking.linkWeight = linkEvidenceWeight.getDoubleValue();
        }
        linking.useSingleLinkProbability = useSingleLinkProbability.getSelected();
        linking.edgeObjectSize = edgeObjectSize.getIntValue();
        bacmman.processing.linking.LinkingProblem<SegmentedObject> problem = linking.problem(linker, objectClassIdx, parentTrack);
        List<UnaryPair<SegmentedObject>> pinned = Collections.emptyList();
        Set<SegmentedObject> pinnedObjects = new HashSet<>();
        if (greedyLinks != null) {
            int[] rejected = new int[DiSTNet2DLinking.INCONSISTENCY.length];
            pinned = linking.consistentLinks(greedyLinks, SegmentedObjectUtils.getChildrenByFrame(parentTrack, objectClassIdx), linkDistanceTolerance.getIntValue(), consistencyProbability.getDoubleValue(), problem.allowSplit(), problem.allowMerge(), Math.max(minObjectSize.getDoubleValue(), 1), rejected);
            for (UnaryPair<SegmentedObject> l : pinned) {
                pinnedObjects.add(l.key);
                pinnedObjects.add(l.value);
            }
            StringBuilder why = new StringBuilder();
            for (int i = 0; i < rejected.length; ++i) if (rejected[i] > 0) why.append(" ").append(DiSTNet2DLinking.INCONSISTENCY[i]).append("=").append(rejected[i]);
            logger.info("DiSTNet2D greedy consistent links: {} pinned / {} greedy links; rejected (earlier objects):{}", pinned.size(), greedyLinks.size(), why);
        }
        for (UnaryPair<SegmentedObject> l : pinned) problem.addPinnedLink(l.key, l.value, true);
        Linker.LinkingResult<SegmentedObject> res = linker.link(problem);
        int removed = applySelection(objectClassIdx, parentTrack, res, Collections.emptyList(), factory);
        int rounds = segAlternatives.getSelected() ? alternativeRounds.getIntValue() : 0;
        for (int r = 0; r < rounds; ++r) {
            long tr = System.currentTimeMillis();
            List<SegmentedObject> hypotheses = new ArrayList<>();
            Map<SegmentedObject, Double> rewardScale = new HashMap<>(), costOffset = new HashMap<>();
            List<List<SegmentedObject>> groups = alternatives(objectClassIdx, parentTrack, res, prediction, linking, hypotheses, rewardScale, costOffset, pinnedObjects);
            if (hypotheses.isEmpty()) break;
            problem = linking.problem(linker, objectClassIdx, parentTrack, hypotheses);
            for (UnaryPair<SegmentedObject> l : pinned) problem.addPinnedLink(l.key, l.value, true);
            groups.forEach(problem::addCoverGroup);
            problem.setObjectCostModifiers(o -> rewardScale.getOrDefault(o, 1.), o -> costOffset.getOrDefault(o, 0.));
            res = linker.link(problem);
            Linker.LinkingResult<SegmentedObject> fres = res;
            long chosen = hypotheses.stream().filter(fres::isSelected).count();
            removed += applySelection(objectClassIdx, parentTrack, res, hypotheses, factory);
            logger.debug("DiSTNet2D segmentation alternatives round {}: {} hypotheses, {} groups, {} chosen ({}ms)", r, hypotheses.size(), groups.size(), chosen, System.currentTimeMillis() - tr);
            if (chosen == 0) break;
        }
        Map<Integer, List<SegmentedObject>> objectsF = SegmentedObjectUtils.getChildrenByFrame(parentTrack, objectClassIdx);
        Set<UnaryPair<SegmentedObject>> addLinks = res.graph.setTrackLinks(objectsF, editor, true, true, true);
        Map<SegmentedObject, LinkMultiplicity> lmFW = new HashMap<>(), lmBW = new HashMap<>();
        Function<double[], LinkMultiplicity> toLM = p -> {
            if (p == null) return new LinkMultiplicity(NULL, 1);
            if (p[0] >= p[1] && p[0] >= p[2]) return new LinkMultiplicity(SINGLE, p[0]);
            return p[2] >= p[1] ? new LinkMultiplicity(NULL, p[2]) : new LinkMultiplicity(MULTIPLE, p[1]);
        };
        objectsF.values().forEach(l -> l.forEach(o -> {
            lmFW.put(o, toLM.apply(linking.linkMultiplicity(o, true)));
            lmBW.put(o, toLM.apply(linking.linkMultiplicity(o, false)));
        }));
        linkMultiplicityMapContainer[0] = lmFW;
        linkMultiplicityMapContainer[1] = lmBW;
        logger.debug("DiSTNet2D global linking ({}): {} objects, {} removed, {} links, {}ms", linker.getClass().getSimpleName(), problem.getMapper().graphObjects().size(), removed, res.graph.edgeCount(), System.currentTimeMillis() - t0);
        return addLinks;
    }
    public static class InputImages {
        Map<Integer, Image> mainChannel;
        List<Map<Integer, Image>> distanceMaps;
        Map<Integer, SegmentedObject> parentTrack;
        UnaryOperator<Image> crop;
        BoundingBox bds;
        int[] additionalInputChannels, additionalInputLabels;
        int objectClassIdx;
        DiskBackedImageManager dbim;
        final Map<Boolean, DLResizeAndScale> globalScaling = new HashMap<>(); // intensity scaling computed on the whole track, per frame-aware mode

        /**
         * @return the DLResizeAndScale with intensity scaling computed on the whole track of this instance (computed once and cached)
         */
        public synchronized DLResizeAndScale getGlobalScaling(boolean frameAware, java.util.function.Supplier<DLResizeAndScale> supplier) {
            DLResizeAndScale res = globalScaling.get(frameAware);
            if (res == null) {
                res = supplier.get();
                globalScaling.put(frameAware, res);
            }
            return res;
        }
        public InputImages(int objectClassIdx, int[] additionalInputChannels, int[] additionalInputLabels, List<SegmentedObject> parentTrack, BoundingBox bds, DiskBackedImageManager dbim) {
            this.objectClassIdx = objectClassIdx;
            this.additionalInputChannels = additionalInputChannels;
            this.additionalInputLabels = additionalInputLabels;
            this.parentTrack = parentTrack.stream().collect(Collectors.toMap(SegmentedObject::getFrame, p->p));
            this.distanceMaps = IntStream.range(0, additionalInputLabels.length * 2).mapToObj(i -> new ConcurrentHashMap<Integer, Image>(parentTrack.size())).collect(Collectors.toList());
            crop =bds!=null ? im -> im.crop(bds) : im -> im;
            this.bds = bds;
            this.dbim = dbim;
        }

        /**
         * @return dimensions of the input images at this frame, without reading images
         */
        public BoundingBox getImageDimensions(int frame) {
            return bds != null ? bds : parentTrack.get(frame).getBounds();
        }

        public int nInputs() {
            return 1 + additionalInputChannels.length + additionalInputLabels.length * 2;
        }

        public synchronized void setImage(int frame, Image image) {
            if (mainChannel == null) mainChannel = new HashMap<>();
            mainChannel.put(frame, image);
        }

        public Image getImage(int frame, int idx) {
            Image res = null;
            if (idx == 0) { // main channel. there may be a pre-filter.
                if (mainChannel!=null) res = mainChannel.get(frame); // was manually set
                if (res == null) res = parentTrack.get(frame).getPreFilteredImage(objectClassIdx);
                if (res == null) res = parentTrack.get(frame).getRawImage(objectClassIdx); // no pre-filter
            } else if (idx <= additionalInputChannels.length) { // additional channels are raw
                res = parentTrack.get(frame).getRawImageByChannel(additionalInputChannels[idx-1]);
            } else { // additional labels -> for each label: EDM & GCDM
                int lIdx = idx-1-additionalInputChannels.length;
                Map<Integer, Image> map = distanceMaps.get(lIdx);
                if (!map.containsKey(frame)) {
                    logger.warn("EDM/GCDM not computed for frame: {}", frame);
                    computeLabel(frame, lIdx/2);
                }
                res = map.get(frame);
                if (res instanceof DiskBackedImage) res = ((DiskBackedImage)res).getImage();
            }
            return crop.apply(res);
        }

        public int getChannel(int inputIdx) {
            if (inputIdx == 0) return parentTrack.values().iterator().next().getExperimentStructure().getChannelIdx(objectClassIdx); // track may not start at frame 0
            else if (inputIdx <= additionalInputChannels.length) return additionalInputChannels[inputIdx-1];
            else return -1;
        }

        public <T> IntFunction<T> getChannelToInputIndexFunction(IntFunction<T> channelFunction) {
            return inputIdx -> {
                int channel = getChannel(inputIdx);
                if (channel < 0) return null;
                else return channelFunction.apply(channel);
            };
        }

        protected void computeLabel(int frame, int labelIdx) {
            int l = this.additionalInputLabels[labelIdx];
            Map<Integer, Image> edmMap = distanceMaps.get(labelIdx * 2);
            Map<Integer, Image> gcdmMap = distanceMaps.get(labelIdx * 2 + 1);
            SegmentedObject p = parentTrack.get(frame);
            if (p==null) {
                logger.debug("No parent found at frame: {}, all frames: {}", frame, new TreeSet<>(parentTrack.keySet()));
                throw new RuntimeException("No parent found at frame: "+frame);
            }
            try {
                RegionPopulation pop = p.getChildRegionPopulation(l, false);
                if (bds != null) {
                    pop = pop.getCroppedRegionPopulation(bds.duplicate().translate(pop.getImageProperties()), false, false);
                    //pop.getRegions().forEach(r -> r.setIsAbsoluteLandmark(true));
                } else { // ensure that child population is strictly included in parent.
                    pop = pop.getCroppedRegionPopulation(pop.getImageProperties(), false, false);
                }

                Image edmIm = pop.getEDM(true, false);
                Image gdcmIm = pop.getGCDM(false);
                if (dbim != null) {
                    edmIm = dbim.createDiskBackedImage(edmIm, false);
                    gdcmIm = dbim.createDiskBackedImage(gdcmIm, false);
                }
                edmMap.put(p.getFrame(), edmIm);
                gcdmMap.put(p.getFrame(), gdcmIm);
            } catch (Throwable e) {
                RegionPopulation pop = p.getChildRegionPopulation(l, false);
                if (bds != null) {
                    RegionPopulation pop2 = pop.getCroppedRegionPopulation(bds.duplicate().translate(pop.getImageProperties()), false, false);
                    logger.debug("th: {} parent: {} bds: {} region bds: {} after crop: {}", p.getTrackHead(), p, bds.duplicate().translate(p.getBounds()), pop.getRegions().stream().map(Region::getBounds).collect(Collectors.toList()), pop2.getRegions().stream().map(Region::getBounds).collect(Collectors.toList()));
                } else {
                    logger.debug("th: {} parent: {} bds: {} region bds: {}", p.getTrackHead(), p, new SimpleBoundingBox(pop.getImageProperties()), pop.getRegions().stream().map(Region::getBounds).collect(Collectors.toList()));
                }
                throw new RuntimeException("Error at EDM / GDCM computation at parent: "+p, e);
            }
        }

        public void cleanBeforeFrame(int upToFrameIncl) {
            if (additionalInputLabels.length==0) return;
            for (int lIdx = 0; lIdx<additionalInputLabels.length; ++lIdx) {
                Map<Integer, Image> map = distanceMaps.get(lIdx * 2);
                for (int f : parentTrack.keySet()) {
                    if (f <= upToFrameIncl) {
                        Image im = map.remove(f);
                        if (im instanceof DiskBackedImage) {
                            DiskBackedImage dbim = (DiskBackedImage) im;
                            dbim.getManager().detach(dbim, true);
                        }
                    }
                }
            }
        }

        public void ensureSubTrack(List<SegmentedObject> subTrack) {
            if (additionalInputLabels.length==0) return;
            for (int lIdx = 0; lIdx<additionalInputLabels.length; ++lIdx) {
                Map<Integer, ?> map = distanceMaps.get(lIdx * 2);
                int fLIdx = lIdx;
                subTrack.stream().filter(p -> !map.containsKey(p.getFrame())).parallel().forEach( p -> {
                    computeLabel(p.getFrame(), fLIdx);
                });
            }
        }
    }

    private int[] getAdditionalChannels() {
        return additionalInputChannels.getActivatedChildren().stream().mapToInt(IndexChoiceParameter::getSelectedIndex).toArray();
    }
    
    private int[] getAdditionalLabels() {
        return additionalInputLabels.getActivatedChildren().stream().mapToInt(IndexChoiceParameter::getSelectedIndex).toArray();
    }

    public void segmentTrack(int objectClassIdx, List<SegmentedObject> parentTrack, TrackPreFilterSequence trackPreFilters, PostFilterSequence postFilters, SegmentedObjectFactory factory, TrackLinkEditor editor, boolean doSegment, boolean doTrack) {
        if (parentTrack.isEmpty()) return;
        DiskBackedImageManager imageManager = Core.getDiskBackedManager(parentTrack.get(0));
        Consumer<Image> detach = im -> {
            if (im instanceof DiskBackedImage) imageManager.detach((DiskBackedImage)im, true);
        };
        Consumer<Image> freeMem = im -> { // TODO this should be invoked only for big memory tasks
            if (im instanceof DiskBackedImage) try {((DiskBackedImage) im).freeMemory(true); } catch (IOException e) {}; // store if modified: store if not stored before
        };
        boolean testMode = stores != null;
        if (testMode) dlResizeAndScale.setScaleLogger( Core::userLog );
        boolean segment = doSegment && factory != null;
        if (factory==null) factory = getFactory(objectClassIdx); // in case called from track only method -> for post-processing
        Linker globalLinker = doTrack && LINKING_METHOD.GLOBAL.equals(linkingMethod.getSelectedEnum()) ? createGlobalLinker() : null; // the greedy matching is done first, its consistent links are pinned in the global linking
        DiSTNet2DPredictionCache cache = getPredictionCache(parentTrack, imageManager);
        PredictionResults predictions = null;
        TRACK_POST_PROCESSING_WINDOW_MODE ppMode = trackPPRange.getSelectedEnum();
        // progress in frames: track pre-filters, prediction + segmentation + tracking of each frame, + post-processing of the whole track
        int nFrames = parentTrack.size();
        boolean hasTrackPreFilters = trackPreFilters!=null && !trackPreFilters.isEmpty();
        ProgressCallback.SubProgress progress = ProgressContext.subProgress((hasTrackPreFilters ? nFrames : 0) + 3 * nFrames + (TRACK_POST_PROCESSING_WINDOW_MODE.WHOLE.equals(ppMode) ? nFrames : 0));
        Set<UnaryPair<SegmentedObject>> allAdditionalLinks = new HashSet<>();
        Map<SegmentedObject, LinkMultiplicity> lwFW=null, lmBW=null;
        Map<SegmentedObject, LinkMultiplicity>[] linkMultiplicityMapContainer = new Map[2];
        TrackAssignerDistnet assigner = new TrackAssignerDistnet(linkDistanceTolerance.getIntValue());
        if (hasTrackPreFilters) { // track pre-filters that predict report their progress within their own part
            ProgressContext.runSlice(progress, nFrames, "DiSTNet2D: track pre-filters", () -> trackPreFilters.filter(objectClassIdx, parentTrack));
        }
        /*if (false && stores != null && allImages.size()>1 && stores.get(parentTrack.get(0)).isExpertMode()) {
            Map<Integer, SegmentedObject> parentMap = parentTrack.stream().collect(Collectors.toMap(SegmentedObject::getFrame, Function.identity()));
            int[] addC = getAdditionalChannels();
            for (int i = 0; i<addC.length; ++i) for (Map.Entry<Integer, Image> e : allImages.get(i+1).entrySet())  stores.get(parentMap.get(e.getKey())).addIntermediateImage("InputChannel #"+i, e.getValue());
            int[] addL = getAdditionalLabels();
            for (int i = 0; i<addL.length * 2; ++i) for (Map.Entry<Integer, Image> e : allImages.get(i+1+addC.length).entrySet()) stores.get(parentMap.get(e.getKey())).addIntermediateImage("Input "+ (i%2==0? "EDM":"GDCM") +" #" +i, e.getValue());
        }*/
        int[] sortedFrames = parentTrack.stream().mapToInt(SegmentedObject::getFrame).toArray();
        int increment = predictionFrameSegment.getIntValue ()<=1 ? parentTrack.size () : (int)Math.ceil( parentTrack.size() / Math.ceil( (double)parentTrack.size() / predictionFrameSegment.getIntValue()) );
        InputImages inputImages = new InputImages(objectClassIdx, getAdditionalChannels(), getAdditionalLabels(), parentTrack, null, imageManager);
        for (int i = 0; i<parentTrack.size(); i+=increment) { // divide by frame window
            boolean last = i+increment>=parentTrack.size();
            int maxIdx = Math.min(parentTrack.size(), i+increment);
            int effectiveMaxFrameIncl = DiSTNet2D.getNeighborhood(sortedFrames, sortedFrames[maxIdx-1], inputWindow.getIntValue(), next.getSelected(), frameSubsampling.getIntValue(), nGaps.getIntValue()).stream().mapToInt(ii->ii).max().getAsInt();
            int effectiveMaxIdxIncl = search(sortedFrames, maxIdx-1, effectiveMaxFrameIncl, 0);
            logger.debug("Frame Window: [{}; {}) ( [{}, {}] ), last: {}", i, maxIdx, parentTrack.get(i).getFrame(), parentTrack.get(maxIdx-1).getFrame(), last);
            List<SegmentedObject> subParentTrack = parentTrack.subList(i, maxIdx);
            int minFrame = getNeighborhood(sortedFrames, subParentTrack.get(0).getFrame(), inputWindow.getIntValue(), false, frameSubsampling.getIntValue(), nGaps.getIntValue()).stream().mapToInt(f->f).min().orElse(subParentTrack.get(0).getFrame());
            int minFrameIdx = search(sortedFrames, 0, minFrame, 0);
            int maxFrame = getNeighborhood(sortedFrames, subParentTrack.get(subParentTrack.size()-1).getFrame(), inputWindow.getIntValue(), true, frameSubsampling.getIntValue(), nGaps.getIntValue()).stream().mapToInt(f->f).max().orElse(subParentTrack.get(subParentTrack.size()-1).getFrame());
            int maxFrameIdx = maxIdx == parentTrack.size() ? maxIdx : Math.min(parentTrack.size(), search(sortedFrames, maxIdx, maxFrame, 0) + 1);
            //logger.debug("frame: [{}; {}] idx: [{}; {}]", minFrame, maxFrame, minFrameIdx, maxFrameIdx);
            String windowFrames = "frames " + sortedFrames[i] + "-" + sortedFrames[maxIdx-1];
            int windowSize = maxIdx - i;
            progress.setMessage("DiSTNet2D: preparing inputs for " + windowFrames);
            inputImages.ensureSubTrack(parentTrack.subList(i, effectiveMaxIdxIncl+1)); // computes all needed EDM / GCDM input maps in parallel if any
            if (cache != null && cache.contains(subParentTrack)) {
                try {
                    predictions = cache.load(subParentTrack, predictions);
                } catch (IOException e) {
                    throw new RuntimeException("Error reading DiSTNet2D prediction cache", e);
                }
                progress.increment(windowSize);
            } else {
                predictions = predict(inputImages, sortedFrames, subParentTrack, predictions, null, progress); // actually appends to prevPrediction
                if (cache != null) cache.save(predictions, subParentTrack);
            }
            assigner.setPrediction(predictions);
            if (segment) {
                progress.setMessage("DiSTNet2D: segmenting " + windowFrames);
                logger.debug("Segmentation window: [{}; {}]", subParentTrack.get(0).getFrame(), subParentTrack.get(subParentTrack.size() - 1).getFrame());
                segment(objectClassIdx, subParentTrack, predictions, postFilters, factory);
            }
            progress.increment(windowSize);
            progress.setMessage("DiSTNet2D: tracking " + windowFrames);
            int nGaps = this.nGaps.getIntValue();
            if (i>0) subParentTrack = parentTrack.subList(i-1, maxIdx); // add last frame of previous window for tracking (in order to have overlap)
            if (doTrack) { // greedy matching per window. Global linking is done on the whole parent track after the loop
                logger.debug("Tracking window: [{}; {}]", subParentTrack.get(0).getFrame(), subParentTrack.get(subParentTrack.size() - 1).getFrame());
                Set<UnaryPair<SegmentedObject>> additionalLinks = track(objectClassIdx, subParentTrack, predictions, 0, editor, linkMultiplicityMapContainer, null);
                if (lwFW == null) lwFW = linkMultiplicityMapContainer[0];
                else lwFW.putAll(linkMultiplicityMapContainer[0]);
                if (lmBW == null) lmBW = linkMultiplicityMapContainer[1];
                else lmBW.putAll(linkMultiplicityMapContainer[1]);
                logger.debug("additional links detected: {}", additionalLinks);
                allAdditionalLinks.addAll(additionalLinks);
                for (int gap = 1; gap <= nGaps; ++gap) {
                    track(objectClassIdx, subParentTrack, predictions, gap, editor, linkMultiplicityMapContainer, additionalLinks);
                }
            }
            progress.increment(windowSize);
            // clear images / voxels / masks to free-memory and leave the last item for next prediction
            int maxF = subParentTrack.get(0).getFrame();
            logger.debug("Clearing window: [{}; {}]", subParentTrack.get(0).getFrame(), subParentTrack.get(0).getFrame()+subParentTrack.size() - (last ? 0 : 1 + nGaps));
            for (int j = 0; j<subParentTrack.size() - (last ? 0 : 1 + nGaps); ++j) {
                SegmentedObject p = subParentTrack.get(j);
                predictions.edm.put(p, imageManager.createDiskBackedImage(TypeConverter.toHalfFloat(predictions.edm.get(p), null), false));
                if (p.getFrame()>maxF) maxF = p.getFrame();
                p.getChildren(objectClassIdx).forEach(o -> { // save memory
                    if (o.getRegion().getCenter() == null) o.getRegion().setCenter(o.getRegion().getGeomCenter(false));
                    o.getRegion().freeMemory();
                });
                int nextMinFrame = last ? -1 : getNeighborhood(sortedFrames, sortedFrames[maxIdx], inputWindow.getIntValue(), false, frameSubsampling.getIntValue(), nGaps).stream().mapToInt(f->f).min().orElse(-1);
                if (last || p.getFrame()<nextMinFrame) p.flushImages(true, trackPreFilters==null || trackPreFilters.isEmpty());
            }
            System.gc();
            if (doTrack && globalLinker == null) switch (ppMode) {
                case PER_SEGMENT: {
                    progress.setMessage("DiSTNet2D: post-processing tracks of " + windowFrames);
                    postFilterTracking(objectClassIdx, subParentTrack, false, allAdditionalLinks, predictions, lwFW, lmBW, assigner, editor, factory);
                    for (int j = 0; j < subParentTrack.size() - (last ? 0 : 1 + nGaps); ++j) { // free memory
                        SegmentedObject p = subParentTrack.get(j);
                        freeMem.accept(predictions.edm.get(p));
                        freeMem.accept(predictions.gcdm.get(p));
                        for (int g = 0; g < predictions.dxBW.length; ++g) freeMem.accept(predictions.dxBW[g].get(p));
                        for (int g = 0; g < predictions.dyBW.length; ++g) freeMem.accept(predictions.dyBW[g].get(p));
                        for (int g = 0; g < predictions.dxFW.length; ++g) freeMem.accept(predictions.dxFW[g].get(p));
                        for (int g = 0; g < predictions.dyFW.length; ++g) freeMem.accept(predictions.dyFW[g].get(p));
                        if (predictions.is3D) {
                            for (int g = 0; g < predictions.dzBW.length; ++g) freeMem.accept(predictions.dzBW[g].get(p));
                            for (int g = 0; g < predictions.dzFW.length; ++g) freeMem.accept(predictions.dzFW[g].get(p));
                        }
                        for (int g = 0; g < predictions.multipleLinkBW.length; ++g) freeMem.accept(predictions.multipleLinkBW[g].get(p));
                        for (int g = 0; g < predictions.multipleLinkFW.length; ++g) freeMem.accept(predictions.multipleLinkFW[g].get(p));
                        for (int g = 0; g < predictions.noLinkBW.length; ++g) freeMem.accept(predictions.noLinkBW[g].get(p));
                        for (int g = 0; g < predictions.noLinkFW.length; ++g) freeMem.accept(predictions.noLinkFW[g].get(p));
                    }
                    break;
                } case INCREMENTAL: {
                    progress.setMessage("DiSTNet2D: post-processing tracks up to frame " + sortedFrames[maxIdx-1]);
                    postFilterTracking(objectClassIdx, parentTrack.subList(0, maxIdx), maxIdx == parentTrack.size(), allAdditionalLinks, predictions, lwFW, lmBW, assigner, editor, factory);
                    break;
                }
            }
        }
        if (globalLinker != null && predictions != null) {
            progress.setMessage("DiSTNet2D: global linking");
            List<UnaryPair<SegmentedObject>> greedyLinks = null;
            // links of the greedy matching (merge links are additional links); replaced by the global linking
            greedyLinks = new ArrayList<>(allAdditionalLinks);
            for (SegmentedObject o : SegmentedObjectUtils.getAllChildrenAsStream(parentTrack.stream(), objectClassIdx).collect(Collectors.toList())) if (o.getPrevious() != null) greedyLinks.add(new UnaryPair<>(o.getPrevious(), o));
            allAdditionalLinks.clear();
            allAdditionalLinks.addAll(linkGlobally(objectClassIdx, parentTrack, predictions, globalLinker, factory, editor, linkMultiplicityMapContainer, greedyLinks));
            lwFW = linkMultiplicityMapContainer[0];
            lmBW = linkMultiplicityMapContainer[1];
        }
        if (doTrack && globalLinker == null && TRACK_POST_PROCESSING_WINDOW_MODE.WHOLE.equals(ppMode)) { // the global linking replaces the post-processing
            progress.setMessage("DiSTNet2D: post-processing tracks");
            postFilterTracking(objectClassIdx, parentTrack, true, allAdditionalLinks, predictions, lwFW, lmBW, assigner, editor, factory);
            progress.increment(nFrames);
        }
        if (predictions != null && stores == null) { // force free memory
            for (SegmentedObject p : parentTrack) {
                detach.accept(predictions.edm.remove(p));
                detach.accept(predictions.gcdm.remove(p));
                for (int g = 0; g < predictions.dxBW.length; ++g) detach.accept(predictions.dxBW[g].remove(p));
                for (int g = 0; g < predictions.dyBW.length; ++g) detach.accept(predictions.dyBW[g].remove(p));
                for (int g = 0; g < predictions.dxFW.length; ++g) detach.accept(predictions.dxFW[g].remove(p));
                for (int g = 0; g < predictions.dyFW.length; ++g) detach.accept(predictions.dyFW[g].remove(p));
                if (predictions.is3D) {
                    for (int g = 0; g < predictions.dzBW.length; ++g) detach.accept(predictions.dzBW[g].remove(p));
                    for (int g = 0; g < predictions.dzFW.length; ++g) detach.accept(predictions.dzFW[g].remove(p));
                }
                for (int g = 0; g < predictions.multipleLinkBW.length; ++g) detach.accept(predictions.multipleLinkBW[g].remove(p));
                for (int g = 0; g < predictions.multipleLinkFW.length; ++g)  detach.accept(predictions.multipleLinkFW[g].remove(p));
                for (int g = 0; g < predictions.noLinkBW.length; ++g) detach.accept(predictions.noLinkBW[g].remove(p));
                for (int g = 0; g < predictions.noLinkFW.length; ++g) detach.accept(predictions.noLinkFW[g].remove(p));
            }
        }
        progress.setMessage("DiSTNet2D: finalizing links");
        if (doTrack) fixLinks(objectClassIdx, parentTrack, editor);
        if (!testMode) parentTrack.forEach(factory::relabelChildren);
        if (doTrack) setTrackingAttributes(objectClassIdx, parentTrack, lwFW, lmBW);
        if (!testMode && cache == null) imageManager.clear(true); // with a cache, predictions were detached above; the manager may be used by other parent tracks processed concurrently
    }


    protected static double computeSigma(double thickness) {
        return Math.max(1, thickness / 4);
    }
    public static RegionPopulation segment(SegmentedObject parent, int objectClassIdx, Image edmI, Image gcdmI, double thickness, double edmThreshold, double minMaxEDMThreshold, double centerSmoothRad, double centerLapThld, double[] centerSizeFactorRange, double mergeCriterion, boolean useGDCMgradient, int minSize, int minSizeGCDM, PostFilterSequence postFilters, Map<SegmentedObject, TestableProcessingPlugin.TestDataStore> stores) {
        boolean is3D = edmI.sizeZ() > 1;
        double sigma = computeSigma(thickness);
        double C = 1/(Math.sqrt(2 * Math.PI) * sigma);
        double seedRad = Math.max(2, thickness/2 - 1);
        double seedRadZ = is3D ? Math.max(1, seedRad * parent.getScaleXY() / parent.getScaleZ() ) : 0;
        double smoothRadZ = is3D && centerSmoothRad > 0 ? Math.max(1, centerSmoothRad * parent.getScaleXY() / parent.getScaleZ() ) : 0;
        ImageMask insideCells = new PredicateMask(edmI, edmThreshold, true, false);
        ImageMask insideCellsM = PredicateMask.and(parent.getMask(), insideCells);

        // 1) Perform segmentation on EDM : watershed seeded with EDM local maxima
        WatershedTransform.WatershedConfiguration config = new WatershedTransform.WatershedConfiguration().decreasingPropagation(true);
        ImageByte localExtremaEDM = Filters.localExtrema(edmI, null, true, insideCellsM, Filters.getNeighborhood(seedRad, seedRadZ, gcdmI), false);
        //if (stores != null) stores.get(parent).addIntermediateImage("EDM Seeds", localExtremaEDM);
        RegionPopulation pop = WatershedTransform.watershed(edmI, insideCellsM, localExtremaEDM, config);
        if (stores!=null) {
            Offset offR = parent.getBounds().duplicate().reverseOffset();
            List<Region> regions = pop.getRegions().stream().map(Region::duplicate).collect(Collectors.toList());
            stores.get(parent).addMisc("Display Segmentation First Step", sel -> {
                OverlayDisplayer disp = stores.get(parent).overlayDisplayer;
                if (disp != null) {
                    sel = sel.stream().filter(o->o.getParent()==parent).collect(Collectors.toList());
                    List<Region> rDup;
                    if (!sel.isEmpty()) { // remove regions that do not overlap
                        rDup =  new ArrayList<>(regions);
                        List<Region> otherRegions = sel.stream().map(SegmentedObject::getRegion).collect(Collectors.toList());
                        rDup.removeIf(r -> r.getMostOverlappingRegion(otherRegions, null, offR) == null);
                    } else rDup = regions;
                    disp.hideLabileObjects();
                    logger.debug("display frame: {} ref frame: {}", parent.getFrame());
                    rDup.forEach(r -> disp.displayContours(r.duplicate(), parent.getFrame(), 0, 0, null, false));
                    disp.updateDisplay();
                }
            });
        }
        // 2) Segment centers.
        // compute center map -> gaussian transform of predicted gdcm map
        Image gcdmSmoothI = centerSmoothRad==0 ? gcdmI : Filters.applyFilter(gcdmI, null, new Filters.Mean(insideCells), Filters.getNeighborhood(centerSmoothRad, smoothRadZ, gcdmI), false);
        if (stores != null && centerSmoothRad>0 && stores.get(parent).isExpertMode()) stores.get(parent).addIntermediateImage("GCDM Smooth", gcdmSmoothI);
        Image centerI = new ImageFloat("Center", gcdmSmoothI);
        BiConsumer<String, Image> dispDer = (name, im) -> {
            Image gdcmGrad = ImageDerivatives.getGradientMagnitude(im, 0, false, true);
            stores.get(parent).addIntermediateImage(name+"Grad", gdcmGrad);
            List<ImageFloat> gdcmDer = ImageDerivatives.getGradient(im, 0, false, true);
            stores.get(parent).addIntermediateImage(name+"DerX", gdcmDer.get(0));
            stores.get(parent).addIntermediateImage(name+"DerY", gdcmDer.get(1));
            Image gcdmLap = ImageDerivatives.getLaplacian(im, ImageDerivatives.getScaleArray(sigma, im), false, true, false, false);
            stores.get(parent).addIntermediateImage(name+"Lap", gcdmLap);
        };
        //if (stores != null) dispDer.accept("GCDM", gcdmSmoothI);
        //if (stores != null) dispDer.accept("EDM", edmI);
        BoundingBox.loop(gcdmSmoothI.getBoundingBox().resetOffset(), (x, y, z)->{
            if (insideCellsM.insideMask(x, y, z)) {
                centerI.setPixel(x, y, z, C * Math.exp(-0.5 * Math.pow(gcdmSmoothI.getPixel(x, y, z)/sigma, 2)) );
            }
        });
        if (stores != null) stores.get(parent).addIntermediateImage("Center", centerI.duplicate());
        // 2.1) Watershed segmentation on laplacian
        // Very permissive parameters are set here to segment most center candidates. Merge parameter (user-defined) is the parameter that allows to discriminate between true and false positive centers
        double maxEccentricity = 0.9; // filter out non-round centers
        double minOverlapProportion = 0.25; // filter out centers outside bacteria
        Image centerLap = ImageDerivatives.getLaplacian(centerI, ImageDerivatives.getScaleArray(sigma, centerI), true, false, true, false); // change 10/05/24 : use imglib2 instead of imagescience
        ImageMask LMMask = PredicateMask.and(insideCellsM, new PredicateMask(centerLap, centerLapThld, true, true));
        if (stores!=null) stores.get(parent).addIntermediateImage("Center Laplacian", centerLap);
        ImageByte localExtremaCenter = Filters.applyFilter(centerLap, new ImageByte("center LM", centerLap), new LocalMax2(LMMask), Filters.getNeighborhood(seedRad, seedRadZ, centerI));
        WatershedTransform.WatershedConfiguration centerConfig = new WatershedTransform.WatershedConfiguration().decreasingPropagation(true).propagationCriterion(new WatershedTransform.ThresholdPropagationOnWatershedMap(centerLapThld));
        RegionPopulation centerPop = WatershedTransform.watershed(centerLap, insideCellsM, localExtremaCenter, centerConfig);

        // 2.2) Filter out centers by size and eccentricity
        double theoreticalSize = is3D
            ? (4.0/3.0) * Math.PI * Math.pow(sigma * 1.9, 2) * (sigma * 1.9 * parent.getScaleXY() / parent.getScaleZ() ) // ellipsoid with smaller Z radius
            : Math.PI * Math.pow(sigma * 1.9, 2);
        BoundingBox parentRelBB = parent.getBounds().duplicate(); parentRelBB.resetOffset();
        centerPop.filter(object -> {
            double size = object.size();
            if (size > theoreticalSize * centerSizeFactorRange[1]) return false;
            boolean touchEdge = is3D ? BoundingBox.touchEdges(parentRelBB, object.getBounds()) : BoundingBox.touchEdges2D(parentRelBB, object.getBounds());
            if (!touchEdge && size < theoreticalSize * centerSizeFactorRange[0] || size < theoreticalSize * centerSizeFactorRange[0] * 0.5) return false;
            //if (touchEdge) return true; // eccentricity criterion not applicable
            FitEllipseShape.Ellipse ellipse = FitEllipseShape.fitShape(object);
            return ellipse.getEccentricity() < maxEccentricity;
        });
        List<Region> centers = centerPop.getRegions();
        centers.forEach(c -> c.setQuality(BasicMeasurements.getMaxValue(c, centerI)));
        //double[] centerSize = centers.stream().mapToDouble(Region::size).sorted().toArray();
        //logger.debug("center size: sigma {}, theoretical {}, quantiles: {}", sigma, theoreticalSize, ArrayUtil.quantiles(centerSize, 0, 0.25, 0.5, 0.75, 100));
        //double[] excentricity = centers.stream().mapToDouble(r -> FitEllipseShape.fitShape(r).getEccentricity()).sorted().toArray();
        //logger.debug("excentricity {}", ArrayUtil.quantiles(excentricity, 0, 0.25, 0.5, 0.75, 100));
        if (stores!=null) {
            Offset off = parent.getBounds().duplicate().reverseOffset();
            List<Region> regions = centerPop.getRegions().stream().map(Region::duplicate).collect(Collectors.toList());
            stores.get(parent).addMisc("Display Segmented Centers", sel -> {
                OverlayDisplayer disp = stores.get(parent).overlayDisplayer;
                if (disp != null) {
                    List<Region> rDup;
                    sel = sel.stream().filter(o->o.getParent()==parent).collect(Collectors.toList());
                    if (!sel.isEmpty()) { // remove regions that do not overlap
                        rDup =  new ArrayList<>(regions);
                        List<Region> otherRegions = sel.stream().map(SegmentedObject::getRegion).collect(Collectors.toList());
                        rDup.removeIf(r -> r.getMostOverlappingRegion(otherRegions, null, off) == null);
                    } else rDup = regions;
                    disp.hideLabileObjects();
                    rDup.forEach(r -> disp.displayContours(r, parent.getFrame(), 0, 0, null, false));
                    disp.updateDisplay();
                }
            });
        }

        // 3) Use segmented centers to reduce over-segmentation: merge touching regions with criterion on center: no center or too low center -> merge
        Map<Region, Set<Region>> regionMapCenters = pop.getRegions().stream().collect(Collectors.toMap(r->r, r-> r.getOverlappingRegions(centers, null, null, (rr, c) -> c.size() * minOverlapProportion)));
        Set<Region> unallocatedCenters = new HashSet<>(centers); // make sure each center is associated to at least one region
        regionMapCenters.values().forEach(unallocatedCenters::removeAll);
        unallocatedCenters.forEach(c -> {
            Region r = c.getMostOverlappingRegion(pop.getRegions(), null, null);
            if (r!=null) regionMapCenters.get(r).add(c);
        });
        // previous center allocation : to max overlapping
        //Map<Region, Region> centerMapRegion = Utils.toMapWithNullValues(centers.stream(), c->c, c->c.getMostOverlappingRegion(pop.getRegions(), null, null), false);
        //Map<Region, Set<Region>> regionMapCenters = new HashMapGetCreate.HashMapGetCreateRedirected<>(new HashMapGetCreate.SetFactory<>());
        //centerMapRegion.forEach((c, r) -> regionMapCenters.get(r).add(c));

        List<ImageFloat> gdcmGrad = useGDCMgradient ? ImageDerivatives.getGradient(gcdmI, Math.max(1, sigma/2), false, true) : new ArrayList<ImageFloat>(){{add(null); add(null);}};
        if (useGDCMgradient && TestableProcessingPlugin.isExpertMode(stores)) {
            stores.get(parent).addIntermediateImage("dGDCM/dX", gdcmGrad.get(0));
            stores.get(parent).addIntermediateImage("dGDCM/dY", gdcmGrad.get(1));
        }

        RegionCluster.mergeSort(pop, (e1, e2)->new Interface(e1, e2, regionMapCenters, edmI, minMaxEDMThreshold > edmThreshold ? minMaxEDMThreshold : 0, minSize, minSizeGCDM, thickness, gdcmGrad.get(0), gdcmGrad.get(1), mergeCriterion)); //, parent.toStringShort()

        // 4) Post-filtering (honor minSize + user-defined post-filters)
        if (minSize>0) {
            pop.filter(new RegionPopulation.Size().setMin(minSize));
        }
        if (minMaxEDMThreshold>edmThreshold) {
            pop.filter(new RegionPopulation.QuantileIntensity(1, minMaxEDMThreshold, true, edmI));
        }
        if (postFilters != null) postFilters.filter(pop, objectClassIdx, parent);
        pop.getRegions().forEach(r -> { // set centers & save memory // absolute offset
            r.setCenter(Medoid.computeMedoid(r));
            r.setQuality(BasicMeasurements.getMaxValue(r, edmI)); // quality: maximal EDM value (see Min Max EDM Threshold), used by global linking
            r.freeMemory();
        });
        return pop;
    }

    private void setCategory(SegmentedObject o, PredictionResults prediction) {
        double[] cat = prediction.getCategoryProba(o);
        int catIdx = ArrayUtil.max(cat);
        o.setAttribute("Category", catIdx);
        o.setAttribute("CategoryProbability", cat[catIdx]);
        o.getRegion().setCategory(catIdx, cat[catIdx]);
        if (stores != null) o.setAttribute("CategoryProbabilities", cat);
    }

    public void segment(int objectClassIdx, List<SegmentedObject> parentTrack, PredictionResults prediction, PostFilterSequence postFilters, SegmentedObjectFactory factory) {
        logger.debug("segmenting : test mode: {}", stores != null);
        if (stores != null) parentTrack.forEach(o -> stores.get(o).addIntermediateImage("edm", prediction.edm.get(o)));
        if (TestableProcessingPlugin.isExpertMode(stores) && prediction.gcdm != null) parentTrack.forEach(o -> stores.get(o).addIntermediateImage("GCDM", prediction.gcdm.get(o)));
        if (new HashSet<>(parentTrack).size()<parentTrack.size()) throw new IllegalArgumentException("Duplicate Objects in parent track");

        ThreadRunner.ThreadAction<SegmentedObject> ta = (p,idx) -> {
            Image edmI = prediction.edm.get(p);
            Image gcdmI = prediction.gcdm.get(p);
            if (edmI instanceof DiskBackedImage) edmI = ((DiskBackedImage)edmI).getImage();
            if (gcdmI instanceof DiskBackedImage) gcdmI = ((DiskBackedImage)gcdmI).getImage();
            RegionPopulation pop = segment(p, objectClassIdx, edmI, gcdmI, objectThickness.getDoubleValue(), edmThreshold.getDoubleValue(), minMaxEDM.getDoubleValue(), gcdmSmoothRad.getDoubleValue(), centerLapThld.getDoubleValue(), centerSizeFactor.getValuesAsDouble(), mergeCriterion.getDoubleValue(), useGDCMGradientCriterion.getSelected(), minObjectSize.getIntValue(), minObjectSizeGDCMGradient.getIntValue(), postFilters, stores);
            List<SegmentedObject> segObjects = factory.setChildObjects(p, pop);
            if (predictCategory.getSelected()) {
                for (SegmentedObject o : segObjects) setCategory(o, prediction);
            }
            //logger.debug("parent: {} segmented!", p);
        };
        ThreadRunner.execute(parentTrack, false, ta);
        if (stores!=null) {
            for (SegmentedObject p : parentTrack) {
                Offset off = p.getBounds().duplicate().reverseOffset();
                stores.get(p).addMisc("Display Center", sel -> {
                    if (sel.isEmpty()) sel = p.getChildren(objectClassIdx).collect(Collectors.toList());
                    else sel = sel.stream().filter(o->o.getParent()==p).collect(Collectors.toList());
                    OverlayDisplayer disp = stores.get(p).overlayDisplayer;
                    if (disp != null) {
                        sel.forEach(r -> {
                            Spot center = new Spot(r.getRegion().getCenterOrGeomCenter().duplicate(), computeSigma(objectThickness.getDoubleValue()), 1, 1, r.getRegion().getLabel(), true, r.getScaleXY(), r.getScaleZ());
                            //disp.displayRegion(center, r.getFrame() - parentTrack.get(0).getFrame(), colorMap.get(r));
                            disp.displayContours(center.translate(off), r.getFrame(), 0, 0, colorMap.get(r), false);
                        });
                        disp.updateDisplay();
                    }
                });
                stores.get(p).addMisc("Display Contours", sel -> {
                    if (sel.isEmpty()) sel = p.getChildren(objectClassIdx).collect(Collectors.toList());
                    else sel = sel.stream().filter(o->o.getParent()==p).collect(Collectors.toList());
                    OverlayDisplayer disp = stores.get(p).overlayDisplayer;
                    if (disp != null) {
                        disp.hideLabileObjects();
                        sel.forEach(r -> disp.displayContours(r.getRegion().duplicate().translate(off), r.getFrame(), 0, 0, colorMap.get(r), true));
                        disp.updateDisplay();
                    }
                });
                stores.get(p).addMisc("Display GDCM Gradient Direction", sel -> {
                    if (sel.isEmpty()) sel = p.getChildren(objectClassIdx).collect(Collectors.toList());
                    else sel = sel.stream().filter(o->o.getParent()==p).collect(Collectors.toList());
                    Image gdcm = prediction.gcdm.get(p);
                    List<ImageFloat> gdcmGrad = ImageDerivatives.getGradient(gdcm, computeSigma(this.objectThickness.getDoubleValue()), false, true);
                    OverlayDisplayer disp = stores.get(p).overlayDisplayer;
                    double thickness = this.objectThickness.getDoubleValue();
                    if (disp != null) {
                        disp.hideLabileObjects();
                        sel.forEach(o -> {
                            Point center = Medoid.computeMedoid(o.getRegion()).translate(off);
                            // get two most distant points
                            List<Voxel> contour = new ArrayList<>(o.getRegion().getContour());
                            Voxel v1Max=null, v2Max=null;
                            double dMax = Double.NEGATIVE_INFINITY;
                            for (int i = 0; i<contour.size()-1; ++i) {
                                for (int j = i+1; j<contour.size(); ++j) {
                                    double d = contour.get(i).getDistanceSquare(contour.get(j));
                                    if (d>dMax) {
                                        dMax = d;
                                        v1Max = contour.get(i);
                                        v2Max = contour.get(j);
                                    }
                                }
                            }
                            v1Max.translate(off);
                            v2Max.translate(off);
                            Vector v1 = new Vector(medianLocal(center, v1Max, thickness, o.getRegion(), gdcmGrad.get(0), off), medianLocal(center, v1Max, thickness, o.getRegion(), gdcmGrad.get(1), off)).reverse();
                            Vector v2 = new Vector(medianLocal(center, v2Max, thickness, o.getRegion(), gdcmGrad.get(0), off), medianLocal(center, v2Max, thickness, o.getRegion(), gdcmGrad.get(1), off)).reverse();
                            logger.debug("Gradient vector: o={} center: {} p1={} grad={}, norm={} p2={} grad={}, norm={}", o, center, v1Max, v1, v1.norm(), v2Max, v2, v2.norm());
                            disp.displayArrow(Point.asPoint((Offset)v1Max), v1, o.getFrame(), o.getFrame(), false, true, 0, colorMap.get(o));
                            disp.displayArrow(Point.asPoint((Offset)v2Max), v2, o.getFrame(), o.getFrame(), false, true, 0, colorMap.get(o));
                        });
                        disp.updateDisplay();
                    }
                });
                stores.get(p).addMisc("Reset Colors", sel -> {colorMap.clear();});
            }
        }
    }
    static class LocalMax2 extends Filters.LocalMax {
        public LocalMax2(ImageMask mask) {
            super(mask);
        }
        @Override public double applyFilter(int x, int y, int z) {
            if (mask!=null && !mask.insideMask(x, y, z)) return 0;
            neighborhood.setPixels(x, y, z, image, null); // event values outside are considered
            if (neighborhood.getValueCount()==0) return 0;
            double max = neighborhood.getPixelValues()[0]; // coords are sorted by distance, first is center
            for (int i = 1; i<neighborhood.getValueCount(); ++i) if (neighborhood.getPixelValues()[i]>max) return 0;
            return 1;
        }
    }
    static class Interface extends InterfaceRegionImpl<Interface> implements RegionCluster.InterfaceVoxels<Interface> {
        double value = Double.NaN;
        final Set<Voxel> voxels;
        final Image edm;
        final double minMaxEDM, minSize, fusionCriterion, minSizeGCDM, thickness;
        final Map<Region, Set<Region>> regionMapCenter;
        // gdcm-gradient related parameters
        final Image gdcmDerX, gdcmDerY;
        Voxel interfaceCenter;
        Point center1, center2;
        Vector gdcmDir1, gdcmDir2;
        //String label;
        public Interface(Region e1, Region e2, Map<Region, Set<Region>> regionMapCenter, Image edm, double minMaxEdm, double minSize, double minSizeGCDM, double thickness, Image gdcmdX, Image gdcmdY, double fusionCriterion) { //, String label
            super(e1, e2);
            voxels = new HashSet<>();
            this.regionMapCenter = regionMapCenter;
            this.edm = edm;
            this.gdcmDerX = gdcmdX;
            this.gdcmDerY = gdcmdY;
            this.minSize = minSize;
            this.minSizeGCDM = minSizeGCDM;
            this.minMaxEDM = minMaxEdm;
            this.thickness=thickness;
            this.fusionCriterion = fusionCriterion;
            //this.label = label;
        }

        @Override
        public double getValue() {
            return value;
        }

        @Override
        public void performFusion() {
            regionMapCenter.get(e1).addAll(regionMapCenter.get(e2));
            super.performFusion();
        }

        @Override
        public void updateInterface() {
            value = voxels.size() * BasicMeasurements.getMeanValue(voxels, edm, false);
            interfaceCenter = null;
            center1 = null;
            center2 = null;
            gdcmDir1 = null;
            gdcmDir2 = null;
        }

        @Override
        public void fusionInterface(Interface otherInterface, Comparator<? super Region> elementComparator) {
            voxels.addAll(otherInterface.voxels);
            value = Double.NaN;// updateSortValue will be called afterward
            interfaceCenter = null;
            center1 = null;
            center2 = null;
            gdcmDir1 = null;
            gdcmDir2 = null;
        }

        @Override
        public boolean checkFusion() {
            // size criterion:
            if (minSize>0 && (e2.size() <= minSize || e1.size() <= minSize)) return true;
            if (minMaxEDM > 0) { // min max EDM criterion
                if (BasicMeasurements.getQuantileValue(e2, edm, 1)[0] < minMaxEDM) return true;
                if (BasicMeasurements.getQuantileValue(e1, edm, 1)[0] < minMaxEDM) return true;
            }
            Set<Region> centers1 = regionMapCenter.get(e1);
            Set<Region> centers2 = regionMapCenter.get(e2);
            //logger.debug("checking fusion @{}: {} + {} center {} (n={}) + {} (n={})", label, e1.getBounds(), e2.getBounds(), Utils.toStringList(centers1, Region::getCenterOrGeomCenter), centers1.size(), Utils.toStringList(centers2, Region::getCenterOrGeomCenter), centers2.size());
            // missing center
            if (centers1.isEmpty() && centers2.isEmpty()) return checkFusionGrad(true, true);
            else if (centers1.isEmpty()) return checkFusionGrad(true, false);
            else if (centers2.isEmpty()) return checkFusionGrad(false, true);

            // no missing center: compare intensity
            double I1 = centers1.stream().mapToDouble(DiSTNet2D::getCenterIntensity).max().getAsDouble();
            double I2 = centers2.stream().mapToDouble(DiSTNet2D::getCenterIntensity).max().getAsDouble();
            double ratio = getRatio(I1, I2);
            if (ratio < fusionCriterion) {
                //logger.debug("{}  fusion of {} + {} centers: {} + {} intensity: {} + {}", label, e1.getBounds(), e2.getBounds(), Utils.toStringList(centers1, Region::getCenterOrGeomCenter), Utils.toStringList(centers2, Region::getCenterOrGeomCenter), I1, I2);
                return checkFusionGrad(I1<I2, I1>=I2);
            }
            // case: one center in shared
            Region inter = centers1.stream().filter(centers2::contains).max(Comparator.comparingDouble(DiSTNet2D::getCenterIntensity)).orElse(null);
            if (inter!=null) { // when center is shared -> merge, except if intersection is not significant compared to two different seeds
                //logger.debug("{} check fusion: {} + {} center {} (n={}) + {} (n={}) inter: {}", label, e1.getBounds(), e2.getBounds(), I1, centers1.size(), I2, centers2.size(), inter==null ? "null" : inter.getBounds());
                //logger.debug("{} Interface: {}+{} shared spot: {} intensity: {}, I1: {}, I2: {}", label, e1.getBounds(), e2.getBounds(), inter.getCenterOrGeomCenter(), getCenterIntensity(inter), I1, I2);
                Region c1 = centers1.stream().max(Comparator.comparingDouble(DiSTNet2D::getCenterIntensity)).get();
                if (c1.equals(inter)) return true;
                Region c2 = centers2.stream().max(Comparator.comparingDouble(DiSTNet2D::getCenterIntensity)).get();
                if (c2.equals(inter)) return true;
                double II = getCenterIntensity(inter);
                return !((II / I1 < fusionCriterion) && (II / I2 < fusionCriterion));
            } else return false;
        }

        protected static double getRatio(double I1, double I2) {
            return I1>=I2 ? I2/I1 : I1/I2;
        }

        protected boolean sameSense(boolean first) {
            return Vector.vector2D(first ? center1 : center2, interfaceCenter).sameSense(first ? gdcmDir1 : gdcmDir2);
        }
        protected boolean checkFusionGrad(boolean first, boolean second) {
            //logger.debug("{} check fusion grad. dex==null? {} derY==null? {} size1: {} size2: {} missing center1 {} center2: {}", label, gdcmDerX ==null, gdcmDerY ==null, e1.size(), e2.size(), first, second);
            if (gdcmDerX ==null && gdcmDerY ==null) return true;
            if (e1.size() < minSizeGCDM || e2.size() < minSizeGCDM) return true;
            double normThld = 0.33; // invalid gradient : norm < 0.33
            double distSqThld = 2*2; // flat object = distance between center & interface < 2 pixels
            if (!first && !second) throw new IllegalArgumentException("Choose first or second");
            if (interfaceCenter == null) interfaceCenter = Medoid.computeMedoid(voxels);
            boolean dir1IsValid=true, dir2IsValid=true;
            if (first) {
                if (center1 == null) center1 = Medoid.computeMedoid(e1);
                if (center1.distSq((Offset)interfaceCenter)<=distSqThld) return true; // center is too close to interface -> flat region
                if (gdcmDir1 == null) gdcmDir1 = new Vector(medianLocal(center1, interfaceCenter, thickness, e1, gdcmDerX, null), medianLocal(center1, interfaceCenter, thickness, e1, gdcmDerY, null)).reverse();
                dir1IsValid = gdcmDir1.norm() >= normThld;
            }
            if (second) {
                if (center2 == null ) center2 = Medoid.computeMedoid(e2);
                if (center2.distSq((Offset)interfaceCenter)<=distSqThld) return true; // center is too close to interface -> flat region
                if (gdcmDir2 == null) gdcmDir2 = new Vector(medianLocal(center2, interfaceCenter, thickness, e2, gdcmDerX, null), medianLocal(center2, interfaceCenter, thickness, e2, gdcmDerY, null)).reverse();
                dir2IsValid = gdcmDir2.norm() >= normThld;
            }
            if (first && second) {
                if (!dir1IsValid && !dir2IsValid) return true; // special case: no center in each region + both undefined direction = undefined center
                if (sameSense(true) || sameSense(false)) return true;
                //logger.debug("check fusion interface grad: {} : o1={} dir={} (norm={}, sameSense={}) + o2={} dir={} (norm={} sameSense={})", interfaceCenter, center1, gdcmDir1, gdcmDir1.norm(), Vector.vector2D(center1, interfaceCenter).sameSense(gdcmDir1), center2, gdcmDir2, gdcmDir2.norm(), Vector.vector2D(center2, interfaceCenter).sameSense(gdcmDir2));
            } else {
                boolean dirIsValid = first ? dir1IsValid : dir2IsValid;
                if (dirIsValid && sameSense(first)) return true;
                //logger.debug("check fusion interface grad: {} : {} o={} dir={} (norm={})", interfaceCenter, first, first ? center1 : center2, first ? gdcmDir1 : gdcmDir2, (first ? gdcmDir1 : gdcmDir2).norm());
            }
            return false;
        }

        @Override
        public void addPair(Voxel v1, Voxel v2) {
            voxels.add(v1);
            voxels.add(v2);
        }

        @Override
        public int compareTo(Interface t) {
            int c = -Double.compare(value, t.value); // reverse order: large interfaces first
            if (c == 0) return super.compareElements(t, RegionCluster.regionComparator); // consistency with equals method
            else return c;
        }

        @Override
        public Collection<Voxel> getVoxels() {
            return voxels;
        }

        @Override
        public String toString() {
            return "Interface: " + e1.getLabel() + "+" + e2.getLabel() + " sortValue: " + value;
        }
    }
    static double rightAngle = Math.PI / 2;
    protected static double medianLocal(RealLocalizable center, RealLocalizable referencePoint, double maxDist, Region region, Image image, Offset off) {
        if (image==null) return 0;
        DoubleCollection coll = new DoubleArrayList();
        double maxDistSq = maxDist * maxDist;
        Vector refDir = Vector.vector2D(center, referencePoint);
        BoundingBox.LoopPredicate closeToRefPoint = image.sizeZ() > 1 ? (x, y, z) -> Math.pow(x - referencePoint.getDoublePosition(0), 2) + Math.pow(y - referencePoint.getDoublePosition(1), 2) + Math.pow(z - referencePoint.getDoublePosition(2), 2) <= maxDistSq :
                (x, y, z) -> Math.pow(x - referencePoint.getDoublePosition(0), 2) + Math.pow(y - referencePoint.getDoublePosition(1), 2) <= maxDistSq;

        region.loop((x, y, z) -> {
            if (closeToRefPoint.test(x, y, z) && refDir.angleXY180(new Vector(x - center.getDoublePosition(0), y - center.getDoublePosition(1))) < rightAngle && refDir.angleXY180(new Vector(x - referencePoint.getDoublePosition(0), y - referencePoint.getDoublePosition(1)))>rightAngle) { // only pixels between center and reference point & close to reference point
                coll.add(image.getPixel(x, y, z));
            }
        }, off);
        if (coll.isEmpty()) return 0;
        int size = coll.size();
        if (size % 2 == 0) return coll.doubleStream().skip((size / 2) - 1).limit(2).average().getAsDouble();
        else return coll.doubleStream().skip(size / 2).findFirst().getAsDouble();
    }

    protected static double getCenterIntensity(Region seed) {
        if (!(seed instanceof Analytical)) return seed.getQuality();
        return (seed instanceof Ellipse2D) ? ((Ellipse2D)seed).getIntensity() : ((Spot)seed).getIntensity();
    }

    @Override
    public void configureFromMetadata(DLModelMetadata metadata) {
        BooleanParameter metaNext = metadata.getOtherParameter(BooleanParameter.class, "Predict Next", "Next");
        if (metaNext!=null) next.setSelected(metaNext.getSelected());
        //logger.debug("configure distnet from metadata : input: {}", metadata.getInputs());
        if (!metadata.getInputs().isEmpty()) {
            List<DLModelMetadata.DLModelInputParameter> inputs = metadata.getInputs();
            DLModelMetadata.DLModelInputParameter input = inputs.get(0);
            this.inputWindow.setValue(next.getSelected()? (input.getChannelNumber() -1) / 2 : input.getChannelNumber() - 1 );
            if (inputs.size() > 1) {
                int labelIdx = -1;
                for (int i = 0; i < inputs.size(); ++i) {
                    if (!inputs.get(i).getScaling().isOnePluginSet()) {
                        labelIdx = i;
                        break;
                    }
                }
                if (labelIdx > 0) {
                    int nLabels = ( inputs.size() - labelIdx ) / 2; // two inputs per label
                    additionalInputChannels.setChildrenNumber( inputs.size() - 1 - nLabels * 2 );
                    additionalInputLabels.setChildrenNumber( nLabels );
                } else {
                    additionalInputChannels.setChildrenNumber( inputs.size() - 1 );
                    additionalInputLabels.setChildrenNumber( 0 );
                }
            } else {
                additionalInputChannels.setChildrenNumber(0);
                additionalInputLabels.setChildrenNumber(0);
            }
            // dlResizeAndScale is already configured generically
            /*dlResizeAndScale.setInputNumber( 1 + additionalInputChannels.getActivatedChildCount() );
            for (int i = 0; i<additionalInputChannels.getActivatedChildCount()+1; ++i) {
                dlResizeAndScale.setScaler(i, inputs.get(i).getScaling().instantiatePlugin());
            }*/
        }
        if (!metadata.getOutputs().isEmpty()) {
            // 2D: 5 without category, 6 with category; 3D: 6 without category, 7 with category
            int nOutputs = metadata.getOutputs().size();
            boolean has3DOutput = nOutputs == 6 || nOutputs == 7;
            // check if dz output is present to distinguish 3D-no-cat (6) from 2D-with-cat (6)
            if (nOutputs == 6) {
                has3DOutput = metadata.getOutputs().stream().anyMatch(o -> o.getName().toLowerCase().contains("dz"));
            }
            predictCategory.setSelected(has3DOutput ? nOutputs == 7 : nOutputs == 6);
        }
    }

    public enum LINK_MULTIPLICITY {SINGLE, NULL, MULTIPLE}
    public class LinkMultiplicity {
        public final LINK_MULTIPLICITY lm;
        public final double probability;

        public LinkMultiplicity(LINK_MULTIPLICITY lm, double probability) {
            this.lm = lm;
            this.probability = probability;
        }
    }
    protected Set<UnaryPair<SegmentedObject>> track(int objectClassIdx, List<SegmentedObject> parentTrack, PredictionResults prediction, int gap, TrackLinkEditor editor, Map<SegmentedObject, LinkMultiplicity>[] linkMultiplicityMapContainer, Set<UnaryPair<SegmentedObject>> previousAdditionalLinks) {
        if (gap == 0) {
            logger.debug("tracking : test mode: {}", stores != null);
            if (prediction != null && stores != null && this.stores.get(parentTrack.get(0)).isExpertMode())
                parentTrack.forEach(o -> stores.get(o).addIntermediateImage("dy bw", prediction.dyBW[gap].get(o)));
            if (prediction != null && stores != null && this.stores.get(parentTrack.get(0)).isExpertMode())
                parentTrack.forEach(o -> stores.get(o).addIntermediateImage("dx bw", prediction.dxBW[gap].get(o)));
            if (prediction != null && prediction.dyFW != null && stores != null && this.stores.get(parentTrack.get(0)).isExpertMode())
                parentTrack.forEach(o -> stores.get(o).addIntermediateImage("dy fw", prediction.dyFW[gap].get(o)));
            if (prediction != null && prediction.dxFW != null && stores != null && this.stores.get(parentTrack.get(0)).isExpertMode())
                parentTrack.forEach(o -> stores.get(o).addIntermediateImage("dx fw", prediction.dxFW[gap].get(o)));
            if (prediction != null && prediction.is3D) {
                if (stores != null && this.stores.get(parentTrack.get(0)).isExpertMode())
                    parentTrack.forEach(o -> stores.get(o).addIntermediateImage("dz bw", prediction.dzBW[gap].get(o)));
                if (prediction.dzFW != null && stores != null && this.stores.get(parentTrack.get(0)).isExpertMode())
                    parentTrack.forEach(o -> stores.get(o).addIntermediateImage("dz fw", prediction.dzFW[gap].get(o)));
            }
        }
        boolean verbose = stores != null;
        if (verbose && false) {
            for (SegmentedObject p : parentTrack) {
                Image fwMul = prediction.multipleLinkFW[0].get(p);
                Image fwNull = prediction.noLinkFW[0].get(p);
                if (fwNull==null) continue;
                ImageByte im = new ImageByte("", fwMul);
                BoundingBox.loop(im.getBoundingBox().resetOffset(), (x, y, z)->{
                    double pMul = fwMul.getPixel(x, y, z);
                    double pNul = fwNull.getPixel(x, y, z);
                    double pSingle = 1 - pMul - pNul;
                    if (pSingle >= pMul && pSingle >= pNul) im.setPixel(x, y, z, 1);
                    else if (pMul >= pNul) im.setPixel(x, y, z, 2);
                    else im.setPixel(x, y, z, 3);
                });
                stores.get(p).addIntermediateImage("FW Cat", im);
                stores.get(p).addIntermediateImage("FW Mul", fwMul);
                stores.get(p).addIntermediateImage("FW Null", fwNull);
            }
        }
        Map<SegmentedObject, LinkMultiplicity> lmFW = HashMapGetCreate.getRedirectedMap(
            parentTrack.stream().limit(parentTrack.size()-1).flatMap(p -> p.getChildren(objectClassIdx)).parallel(),
            prediction==null ? o->new LinkMultiplicity(SINGLE, 1) : o -> {
                if (o.getParent().getNext()==null || prediction.multipleLinkFW[gap].get(o.getParent())==null) return new LinkMultiplicity(NULL, 1);
                Image singleLinkProbImage = new ImageFormula(values -> 1 - values[0] - values[1], prediction.multipleLinkFW[gap].get(o.getParent()), prediction.noLinkFW[gap].get(o.getParent()));
                BoundingBox bds = o.getRegion().getBounds();
                if (o.getRegion().isAbsoluteLandMark() && !BoundingBox.isIncluded(bds, singleLinkProbImage.getBoundingBox()) || !o.getRegion().isAbsoluteLandMark() && !BoundingBox.isIncluded(bds, singleLinkProbImage.getBoundingBox().duplicate().resetOffset())) {
                    logger.error("region : {} bds: {} not included in {} absolute: {}", o, bds, singleLinkProbImage.getBoundingBox(), o.getRegion().isAbsoluteLandMark());
                }
                double singleProb = BasicMeasurements.getQuantileValue(o.getRegion(), singleLinkProbImage, 0.5)[0];
                double multipleProb = BasicMeasurements.getQuantileValue(o.getRegion(), prediction.multipleLinkFW[gap].get(o.getParent()), 0.5)[0];
                double nullProb = BasicMeasurements.getQuantileValue(o.getRegion(), prediction.noLinkFW[gap].get(o.getParent()), 0.5)[0];
                if (singleProb>=multipleProb && singleProb>=nullProb) {
                    if (verbose) {
                        o.setAttribute(gap==0?"Link Mul.FW" : "Link Mul.FW (gap="+gap+")", SINGLE.toString());
                        o.setAttribute(gap==0?"Link Mul.FW Proba" : "Link Mul.FW Proba (gap="+gap+")", singleProb);
                    };
                    return new LinkMultiplicity(SINGLE, singleProb);
                } else {
                    if (verbose) {
                        o.setAttribute(gap==0?"Link Mul.FW" : "Link Mul.FW (gap="+gap+")", (nullProb>=multipleProb ? NULL : MULTIPLE).toString());
                        o.setAttribute(gap==0?"Link Mul.FW Proba" : "Link Mul.FW Proba (gap="+gap+")", Math.max(multipleProb, nullProb));
                    }
                    return nullProb>=multipleProb ? new LinkMultiplicity(NULL, nullProb) : new LinkMultiplicity(MULTIPLE, multipleProb);
                }
            },
            HashMapGetCreate.Syncronization.SYNC_ON_KEY
        );
        Map<SegmentedObject, LinkMultiplicity> lmBW = HashMapGetCreate.getRedirectedMap(
            parentTrack.stream().skip(1).flatMap(p -> p.getChildren(objectClassIdx)).parallel(),
            prediction==null ? o->new LinkMultiplicity(SINGLE, 1) : o -> {
                if (o.getParent().getPrevious()==null || prediction.multipleLinkBW[gap].get(o.getParent())==null) return new LinkMultiplicity(NULL, 1);
                Image singleLinkProbImage = new ImageFormula(values -> 1 - values[0] - values[1], prediction.multipleLinkBW[gap].get(o.getParent()), prediction.noLinkBW[gap].get(o.getParent()));
                double singleProb = BasicMeasurements.getQuantileValue(o.getRegion(), singleLinkProbImage, 0.5)[0];
                double multipleProb = BasicMeasurements.getQuantileValue(o.getRegion(), prediction.multipleLinkBW[gap].get(o.getParent()), 0.5)[0];
                double nullProb = BasicMeasurements.getQuantileValue(o.getRegion(), prediction.noLinkBW[gap].get(o.getParent()), 0.5)[0];
                if (singleProb>=multipleProb && singleProb>=nullProb) {
                    if (verbose) {
                        o.setAttribute(gap==0?"Link Mul.BW" : "Link Mul.BW (gap="+gap+")", SINGLE.toString());
                        o.setAttribute(gap==0?"Link Mul.BW Proba" : "Link Mul.BW Proba (gap="+gap+")", singleProb);
                    };
                    return new LinkMultiplicity(SINGLE, singleProb);
                } else {
                    if (verbose) {
                        o.setAttribute(gap==0?"Link Mul.BW" : "Link Mul.BW (gap="+gap+")", (nullProb>=multipleProb ? NULL : MULTIPLE).toString());
                        o.setAttribute(gap==0?"Link Mul.BW Proba" : "Link Mul.BW Proba (gap="+gap+")", Math.max(multipleProb, nullProb));
                    }
                    return nullProb>=multipleProb ? new LinkMultiplicity(NULL, nullProb) : new LinkMultiplicity(MULTIPLE, multipleProb);
                }
            },
            HashMapGetCreate.Syncronization.SYNC_ON_KEY
        );
        if (linkMultiplicityMapContainer != null) {
            linkMultiplicityMapContainer[0] = lmFW;
            linkMultiplicityMapContainer[1] = lmBW;
        }
        Map<SegmentedObject, Double> dyBWMap = HashMapGetCreate.getRedirectedMap(
            parentTrack.stream().skip(1).flatMap(p -> p.getChildren(objectClassIdx)).parallel(),
            prediction==null ? o->0d : o -> BasicMeasurements.getQuantileValue(o.getRegion(), prediction.dyBW[gap].get(o.getParent()), 0.5)[0],
            HashMapGetCreate.Syncronization.SYNC_ON_KEY
        );
        Map<SegmentedObject, Double> dyFWMap = HashMapGetCreate.getRedirectedMap(
            parentTrack.stream().limit(parentTrack.size()-1).flatMap(p -> p.getChildren(objectClassIdx)).parallel(),
            prediction==null || prediction.dyFW ==null ? o->0d : o -> BasicMeasurements.getQuantileValue(o.getRegion(), prediction.dyFW[gap].get(o.getParent()), 0.5)[0],
            HashMapGetCreate.Syncronization.SYNC_ON_KEY
        );
        Map<SegmentedObject, Double> dxBWMap = HashMapGetCreate.getRedirectedMap(
            parentTrack.stream().skip(1).flatMap(p -> p.getChildren(objectClassIdx)).parallel(),
            prediction==null ? o->0d : o -> BasicMeasurements.getQuantileValue(o.getRegion(), prediction.dxBW[gap].get(o.getParent()), 0.5)[0],
            HashMapGetCreate.Syncronization.SYNC_ON_KEY
        );
        Map<SegmentedObject, Double> dxFWMap = HashMapGetCreate.getRedirectedMap(
            parentTrack.stream().limit(parentTrack.size()-1).flatMap(p -> p.getChildren(objectClassIdx)).parallel(),
            prediction==null || prediction.dxFW ==null ? o->0d : o -> BasicMeasurements.getQuantileValue(o.getRegion(), prediction.dxFW[gap].get(o.getParent()), 0.5)[0],
            HashMapGetCreate.Syncronization.SYNC_ON_KEY
        );
        Map<SegmentedObject, Double> dzBWMap = prediction == null || !prediction.is3D ? null : HashMapGetCreate.getRedirectedMap(
            parentTrack.stream().skip(1).flatMap(p -> p.getChildren(objectClassIdx)).parallel(),
            o -> BasicMeasurements.getQuantileValue(o.getRegion(), prediction.dzBW[gap].get(o.getParent()), 0.5)[0],
            HashMapGetCreate.Syncronization.SYNC_ON_KEY
        );
        Map<SegmentedObject, Double> dzFWMap = prediction == null || !prediction.is3D || prediction.dzFW == null ? null : HashMapGetCreate.getRedirectedMap(
            parentTrack.stream().limit(parentTrack.size()-1).flatMap(p -> p.getChildren(objectClassIdx)).parallel(),
            o -> BasicMeasurements.getQuantileValue(o.getRegion(), prediction.dzFW[gap].get(o.getParent()), 0.5)[0],
            HashMapGetCreate.Syncronization.SYNC_ON_KEY
        );
        Map<Integer, List<SegmentedObject>> objectsF = SegmentedObjectUtils.getChildrenByFrame(parentTrack, objectClassIdx);
        if (objectsF.isEmpty()) return Collections.emptySet();
        int minFrame = objectsF.keySet().stream().mapToInt(i->i).min().getAsInt();
        int maxFrame = objectsF.keySet().stream().mapToInt(i->i).max().getAsInt();
        long t0 = System.currentTimeMillis();
        ObjectGraph<SegmentedObject> graph = new ObjectGraph<>(new GraphObjectMapper.SegmentedObjectMapper(), true);
        //objectsF.values().forEach(l -> l.forEach(o -> graph.graphObjectMapper.add(o.getRegion(), o)));
        Map<SegmentedObject, Set<Voxel>> contour = new HashMapGetCreate.HashMapGetCreateRedirected<>(o -> o.getRegion().getContour());

        for (int f = minFrame+gap+1; f<=maxFrame; ++f) {
            int prevF = f-1-gap;
            List<SegmentedObject> prev= objectsF.get(prevF);
            List<SegmentedObject> cur = objectsF.get(f);
            if (prev == null || cur == null) continue;
            if (gap > 0) { // remove objects that are already linked
                prev = new ArrayList<>(prev);
                cur = new ArrayList<>(cur);
                prev.removeIf( p -> p.getNext() != null);
                objectsF.get(prevF+1).stream().map(SegmentedObject::getPrevious).filter(Objects::nonNull).forEach(prev::remove); // in case of division link, it is set in objects at next frame
                cur.removeIf(c -> c.getPrevious() != null);
                objectsF.get(f-1).stream().map(SegmentedObject::getNext).filter(Objects::nonNull).forEach(cur::remove); // in case of merge link, it is set in objects at previous frame
                if (previousAdditionalLinks != null) for (UnaryPair<SegmentedObject> p : previousAdditionalLinks) {
                    if (p.key.getFrame() == prevF) prev.remove(p.key);
                    if (p.value.getFrame() == f) cur.remove(p.value);
                }
            }
            assignV2(prev, cur, gap==0 ? null : new ArrayList<>(objectsF.get(prevF)), gap==0 ? null : new ArrayList<>(objectsF.get(f)), graph, dxFWMap::get, dxBWMap::get, dyFWMap::get, dyBWMap::get, dzFWMap != null ? dzFWMap::get : null, dzBWMap != null ? dzBWMap::get : null, linkDistanceTolerance.getIntValue(), o->lmFW.get(o).lm, o->lmBW.get(o).lm, contour, growthRateRange.getValuesAsDouble(), gap>0, previousAdditionalLinks, verbose);
            prev.forEach(contour::remove); // save memory
        }
        logger.debug("After linking {}: edges: {} (total number of objects: {})", gap==0?"":"(gap=={"+gap+"})", graph.edgeCount(), graph.graphObjectMapper.graphObjects().size());
        Set<UnaryPair<SegmentedObject>> addLinks = graph.setTrackLinks(objectsF, editor, true, true, gap==0);
        if (stores!=null) {
            parentTrack.forEach(p -> {
                stores.get(p).addMisc("Display Previous Contours", sel -> {
                    if (p.getPrevious()==null) return;
                    if (sel.isEmpty()) sel = p.getChildren(objectClassIdx).collect(Collectors.toList());
                    else sel = sel.stream().filter(o->o.getParent()==p).collect(Collectors.toList());
                    OverlayDisplayer disp = stores.get(p).overlayDisplayer;
                    if (disp != null) {
                        Map<SegmentedObject, List<SegmentedObject>> prevMapNext = sel.stream().map(SegmentedObject::getPrevious)
                                .filter(Objects::nonNull).distinct().filter(o -> SegmentedObjectEditor.getNext(o).count()>1)
                                .collect(Collectors.toMap(o->o, o->SegmentedObjectEditor.getNext(o).collect(Collectors.toList())));
                        disp.hideLabileObjects();
                        sel.forEach( o -> {
                            SegmentedObjectEditor.getPrevious(o)
                                .forEach(prev -> disp.displayContours(prev.getRegion().duplicate().translate(prev.getParent().getBounds().duplicate().reverseOffset()), o.getFrame(), 0, 0, prevMapNext.containsKey(p) ? colorMap.get(p) : colorMap.get(o), false));
                        });
                        disp.updateDisplay();
                    }
                });
                stores.get(p).addMisc("Display Next Contours", sel -> {
                    if (p.getNext()==null) return;
                    if (sel.isEmpty()) sel = p.getChildren(objectClassIdx).collect(Collectors.toList());
                    else sel = sel.stream().filter(o->o.getParent()==p).collect(Collectors.toList());
                    OverlayDisplayer disp = stores.get(p).overlayDisplayer;
                    if (disp != null) {
                        Map<SegmentedObject, List<SegmentedObject>> nextMapPrev = sel.stream().map(SegmentedObject::getNext)
                                .filter(Objects::nonNull).distinct().filter(o -> SegmentedObjectEditor.getPrevious(o).count()>1)
                                .collect(Collectors.toMap(o->o, o->SegmentedObjectEditor.getPrevious(o).collect(Collectors.toList())));
                        disp.hideLabileObjects();
                        sel.forEach( o -> {
                            SegmentedObjectEditor.getNext(o)
                                    .forEach(next -> disp.displayContours(next.getRegion().duplicate().translate(next.getParent().getBounds().duplicate().reverseOffset()), o.getFrame(), 0, 0, nextMapPrev.containsKey(p) ? colorMap.get(p) : colorMap.get(o), false));
                        });
                        disp.updateDisplay();
                    }
                });
                stores.get(p).addMisc("Display Center Displacement BW", sel -> {
                    if (p.getPrevious()==null) return;
                    if (sel.isEmpty()) sel = p.getChildren(objectClassIdx).collect(Collectors.toList());
                    else sel = sel.stream().filter(o->o.getParent()==p).collect(Collectors.toList());
                    OverlayDisplayer disp = stores.get(p).overlayDisplayer;
                    if (disp != null) {
                        sel.forEach(o -> {
                            if ( SINGLE.equals(lmBW.get(o).lm) ) {
                                Point start = o.getRegion().getCenterOrGeomCenter().duplicate().translateRev(o.getParent().getBounds());
                                Vector vector = dzBWMap != null
                                    ? new Vector(dxBWMap.get(o), dyBWMap.get(o), dzBWMap.get(o)).reverse()
                                    : new Vector(dxBWMap.get(o), dyBWMap.get(o)).reverse();
                                disp.displayArrow(start, vector, o.getFrame(), o.getFrame() - 1 - gap, false, true, 0, colorMap.get(o));
                            }
                        });
                        disp.updateDisplay();
                    }
                });
                stores.get(p).addMisc("Display Center Displacement FW", sel -> {
                    if (p.getNext()==null) return;
                    if (sel.isEmpty()) sel = p.getChildren(objectClassIdx).collect(Collectors.toList());
                    else sel = sel.stream().filter(o->o.getParent()==p).collect(Collectors.toList());
                    OverlayDisplayer disp = stores.get(p).overlayDisplayer;
                    if (disp != null) {
                        sel.forEach(o -> {
                            if ( SINGLE.equals(lmFW.get(o).lm) ) {
                                Point start = o.getRegion().getCenterOrGeomCenter().duplicate().translateRev(o.getParent().getBounds());
                                Vector vector = dzFWMap != null
                                    ? new Vector(dxFWMap.get(o), dyFWMap.get(o), dzFWMap.get(o)).reverse()
                                    : new Vector(dxFWMap.get(o), dyFWMap.get(o)).reverse();
                                disp.displayArrow(start, vector, o.getFrame(), o.getFrame() + 1 + gap, false, true, 0, colorMap.get(o));
                            }
                        });
                        disp.updateDisplay();
                    }
                });
            });
        }
        return addLinks;
    }

    // used in TrackAssignerDistnet
    static void assign(Collection<SegmentedObject> source, Collection<SegmentedObject> target, ObjectGraph<SegmentedObject> graph, ToDoubleBiFunction<SegmentedObject, Integer> dx, ToDoubleBiFunction<SegmentedObject, Integer> dy, ToDoubleBiFunction<SegmentedObject, Integer> dz, int linkDistTolerance, Map<SegmentedObject, Set<Voxel>> contour, boolean nextToPrev, Predicate<SegmentedObject> noTarget, boolean onlyUnlinked, boolean verbose) {
        if (target==null || target.isEmpty() || source==null || source.isEmpty()) return;
        Offset trans = target.iterator().next().getParent().getBounds().duplicate().translate(source.iterator().next().getParent().getBounds().duplicate().reverseOffset());
        int targetFrame = target.iterator().next().getFrame();
        boolean sameTargetFrame = Utils.objectsAllHaveSameProperty(target, o -> o.getFrame() == targetFrame);
        for (SegmentedObject s : source) {
            if (verbose) {
                s.setAttribute("Center", s.getRegion().getCenter());
                s.setAttribute("Center Translated", getTranslatedCenter(s, dx.applyAsDouble(s, 0), dy.applyAsDouble(s, 0), dz != null ? dz.applyAsDouble(s, 0) : Double.NaN, trans));
            }
            if (onlyUnlinked) {
                if (nextToPrev) {
                    if (graph.getAllPreviousAsStream(s).findAny().isPresent()) continue;
                } else {
                    if (graph.getAllNextsAsStream(s).findAny().isPresent()) continue;
                }
            }
            if (noTarget.test(s)) continue;
            SegmentedObject t;
            if (sameTargetFrame) { // TODO: test with correction + gaps
                int gap = Math.abs(s.getFrame() - targetFrame) - 1;
                Point centerTrans = getTranslatedCenter(s, dx.applyAsDouble(s, gap), dy.applyAsDouble(s, gap), dz != null ? dz.applyAsDouble(s, gap) : Double.NaN, trans);
                if (centerTrans == null) t = null; // gap not supported
                else {
                    if (linkDistTolerance > 0) {
                        t = getTarget(centerTrans, target.stream(), linkDistTolerance, contour).findFirst().orElse(null);
                    } else {
                        t = getTarget(centerTrans, target.stream());
                    }
                }
            } else {
                Map<Integer, Point> centerTrans = new HashMapGetCreate.HashMapGetCreateRedirected<>(currentTargetFrame -> {
                    int gap = Math.abs(s.getFrame() - currentTargetFrame) - 1;
                    return getTranslatedCenter(s, dx.applyAsDouble(s, gap), dy.applyAsDouble(s, gap), dz != null ? dz.applyAsDouble(s, gap) : Double.NaN, trans);
                });
                if (linkDistTolerance > 0) {
                    t = getTarget(centerTrans, target.stream(), linkDistTolerance, contour).findFirst().orElse(null);
                } else {
                    t = getTarget(centerTrans, target.stream());
                }
            }
            if (t != null) graph.addEdge(t, s);
        }
    }

    static void assignV2(Collection<SegmentedObject> prev, Collection<SegmentedObject> next, Collection<SegmentedObject> allPrevs, Collection<SegmentedObject> allNexts, ObjectGraph<SegmentedObject> graph, ToDoubleFunction<SegmentedObject> dxFW, ToDoubleFunction<SegmentedObject> dxBW, ToDoubleFunction<SegmentedObject> dyFW, ToDoubleFunction<SegmentedObject> dyBW, ToDoubleFunction<SegmentedObject> dzFW, ToDoubleFunction<SegmentedObject> dzBW, int linkDistTolerance, Function<SegmentedObject, LINK_MULTIPLICITY> lmFW, Function<SegmentedObject, LINK_MULTIPLICITY> lmBW, Map<SegmentedObject, Set<Voxel>> contour, double[] growthRateRange, boolean gap, Set<UnaryPair<SegmentedObject>> additionalLinks, boolean verbose) {
        if (next==null || next.isEmpty() || prev==null || prev.isEmpty()) return;
        boolean is3D = dzFW != null;
        // gap correction links an object with no previous (resp. next) link of any kind: object links (getPrevious() == null is not enough: merge links are only set in the previous objects, division links in the next objects), links of the current gap (graph) and additional links (not encoded in objects)
        // otherwise the object would get a 1 to 1 link in addition to a merge (resp. division): the other previous (resp. next) objects would be linked to the middle of a track
        Predicate<SegmentedObject> hasPrevious = o -> SegmentedObjectEditor.getPrevious(o).findAny().isPresent() || graph.hasPrevious(o) || (additionalLinks != null && additionalLinks.stream().anyMatch(l -> l.value.equals(o)));
        Predicate<SegmentedObject> hasNext = o -> SegmentedObjectEditor.getNext(o).findAny().isPresent() || !graph.getAllNexts(o).isEmpty() || (additionalLinks != null && additionalLinks.stream().anyMatch(l -> l.key.equals(o)));
        Offset transFW = next.iterator().next().getParent().getBounds().duplicate().translate(prev.iterator().next().getParent().getBounds().duplicate().reverseOffset());
        Offset transBW = prev.iterator().next().getParent().getBounds().duplicate().translate(next.iterator().next().getParent().getBounds().duplicate().reverseOffset());
        Map<LINK_MULTIPLICITY, List<SegmentedObject>> prevByLM = prev.stream().collect(Collectors.groupingBy(lmFW));
        Map<LINK_MULTIPLICITY, List<SegmentedObject>> nextByLM = next.stream().collect(Collectors.groupingBy(lmBW));
        Map<LINK_MULTIPLICITY, List<SegmentedObject>> allPrevByLM = !gap ? null:allPrevs.stream().collect(Collectors.groupingBy(lmFW));
        Map<LINK_MULTIPLICITY, List<SegmentedObject>> allNextByLM = !gap ? null:allNexts.stream().collect(Collectors.groupingBy(lmBW));
        Map<SegmentedObject, Point> prevTranslatedCenter = new HashMapGetCreate.HashMapGetCreateRedirected<>(o->getTranslatedCenter(o, dxFW.applyAsDouble(o), dyFW.applyAsDouble(o), is3D ? dzFW.applyAsDouble(o) : Double.NaN, transFW));
        Map<SegmentedObject, Point> nextTranslatedCenter = new HashMapGetCreate.HashMapGetCreateRedirected<>( o->getTranslatedCenter(o, dxBW.applyAsDouble(o), dyBW.applyAsDouble(o), is3D ? dzBW.applyAsDouble(o) : Double.NaN, transBW));
        QuadriFunction<Boolean, SegmentedObject, List<SegmentedObject>, List<SegmentedObject>, SegmentedObject> getTarget = (sourceIsPrev, s, sourceSingle, targetSingle) -> {
            Point sCenter = sourceIsPrev ? prevTranslatedCenter.get(s) : nextTranslatedCenter.get(s);
            SegmentedObject t = getTarget(sCenter, targetSingle.stream());
            if (t != null) { // normal linking : center + correction falls into next object
                return t; // TODO : also check FW/BW consistency, and prefer consistency with tolerance?
            } else if (linkDistTolerance>0) { // if normal linking fails, use tolerance linking : check consistency between FW & BW
                List<SegmentedObject> tCandidates = getTarget(sCenter, targetSingle.stream(), linkDistTolerance, contour).collect(Collectors.toList());
                for (SegmentedObject t2 : tCandidates) { // only link if a next candidate n2 that points to p (conservative, inconsistencies between FW & BW are treated below)
                    Point tCenter = sourceIsPrev ? nextTranslatedCenter.get(t2) : prevTranslatedCenter.get(t2);
                    SegmentedObject s2 = getTarget(tCenter, sourceSingle.stream());
                    if (s2 == null) { // if normal linking fails, use tolerance linking
                        s2 = getTarget(tCenter, sourceSingle.stream(), linkDistTolerance, contour).filter(s::equals).findFirst().orElse(null);
                    }
                    if (s.equals(s2)) return t2; // t2 points back to s (a candidate that points into another source object is not linked to s)
                }
            }
            return null;
        };

        // link single objects that point to each other mutually
        if (prevByLM.containsKey(SINGLE) && nextByLM.containsKey(SINGLE)) {
            List<SegmentedObject> prevSingle = prevByLM.get(SINGLE);
            List<SegmentedObject> nextSingle = nextByLM.get(SINGLE);
            List<SegmentedObject> allPrevSingle = gap ? allPrevByLM.get(SINGLE) : null;
            List<SegmentedObject> allNextSingle = gap ? allNextByLM.get(SINGLE) : null;
            Iterator<SegmentedObject> it = prevSingle.iterator();
            while(it.hasNext()) {
                SegmentedObject p = it.next();
                SegmentedObject n = getTarget.apply(true, p, prevSingle, nextSingle);
                if (n != null) {
                    it.remove();
                    nextSingle.remove(n);
                    graph.addEdge(p, n);
                    if (gap) { // also update allPrevByLM / allNextByLM so that they are not used in correction step
                        allPrevSingle.remove(p);
                        allNextSingle.remove(n);
                    }
                }
            }
            if (prevSingle.isEmpty()) prevByLM.remove(SINGLE);
            if (nextSingle.isEmpty()) nextByLM.remove(SINGLE);
            if (gap) {
                if (allPrevSingle.isEmpty()) allPrevByLM.remove(SINGLE);
                if (allNextSingle.isEmpty()) allNextByLM.remove(SINGLE);
            }
        }
        if (gap) { // in case of GAP specific correction: possible reciprocal link to an object that is already linked, and no possible link at lower gap
            if (prevByLM.containsKey(SINGLE) && allNextByLM.containsKey(SINGLE)) {
                List<SegmentedObject> prevSingle = prevByLM.get(SINGLE);
                List<SegmentedObject> nextSingle = nextByLM.get(SINGLE);
                List<SegmentedObject> allPrevSingle = allPrevByLM.get(SINGLE);
                List<SegmentedObject> allNextSingle = allNextByLM.get(SINGLE);
                Iterator<SegmentedObject> it = prevSingle.iterator();
                while(it.hasNext()) {
                    SegmentedObject p = it.next();
                    SegmentedObject n = getTarget.apply(true, p, prevSingle, allNextSingle);
                    if (n != null) {
                        it.remove();
                        allNextSingle.remove(n);
                        allPrevSingle.remove(p);
                        if (nextSingle!=null) nextSingle.remove(n);
                        // add a link to the closest next's previous that has no prev link
                        SegmentedObject n2 = n.getPreviousAtFrame(p.getFrame()+1, true);
                        if (n2.getFrame() > p.getFrame() && !hasPrevious.test(n2)) {
                            //logger.debug("gap correction source=prev={} target: {} linked target: {}", p, n, n2);
                            graph.addEdge(p, n2);
                        }
                    }
                }
                if (prevSingle.isEmpty()) prevByLM.remove(SINGLE);
                if (nextSingle!=null && nextSingle.isEmpty()) nextByLM.remove(SINGLE);
                if (allPrevSingle.isEmpty()) allPrevByLM.remove(SINGLE);
                if (allNextSingle.isEmpty()) allNextByLM.remove(SINGLE);
            }
            if (allPrevByLM.containsKey(SINGLE) && nextByLM.containsKey(SINGLE)) {
                List<SegmentedObject> prevSingle = prevByLM.get(SINGLE);
                List<SegmentedObject> nextSingle = nextByLM.get(SINGLE);
                List<SegmentedObject> allPrevSingle = allPrevByLM.get(SINGLE);
                List<SegmentedObject> allNextSingle = allNextByLM.get(SINGLE);
                Iterator<SegmentedObject> it = nextSingle.iterator();
                while(it.hasNext()) {
                    SegmentedObject n = it.next();
                    SegmentedObject p = getTarget.apply(false, n, nextSingle, allPrevSingle);
                    if (p != null) {
                        it.remove();
                        allNextSingle.remove(n);
                        if (prevSingle != null) prevSingle.remove(p);
                        allPrevSingle.remove(p);
                        // add a link to the closest prev's next that has no next link
                        SegmentedObject p2 = p.getNextAtFrame(n.getFrame()-1, true);
                        if (p2.getFrame() < n.getFrame() && !hasNext.test(p2)) {
                            //logger.debug("gap correction source=next={} target: {} linked target: {}", n, p, p2);
                            graph.addEdge(p2, n);
                        }
                    }
                }
                if (prevSingle!=null && prevSingle.isEmpty()) prevByLM.remove(SINGLE);
                if (nextSingle.isEmpty()) nextByLM.remove(SINGLE);
                if (allPrevSingle.isEmpty()) allPrevByLM.remove(SINGLE);
                if (allNextSingle.isEmpty()) allNextByLM.remove(SINGLE);
            }
            return; // no multiple links allowed or any other correction
        }

        // link source multiple object
        if (prevByLM.containsKey(MULTIPLE) && nextByLM.containsKey(SINGLE)) {
            assignOneWay(nextByLM.get(SINGLE), prevByLM.get(MULTIPLE), graph, nextTranslatedCenter, linkDistTolerance, contour, null);
            if (nextByLM.get(SINGLE).isEmpty()) nextByLM.remove(SINGLE);
        }
        // link target multiple object
        if (prevByLM.containsKey(SINGLE) && nextByLM.containsKey(MULTIPLE)) {
            assignOneWay(prevByLM.get(SINGLE), nextByLM.get(MULTIPLE), graph, prevTranslatedCenter, linkDistTolerance, contour, null);
            if (prevByLM.get(SINGLE).isEmpty()) prevByLM.remove(SINGLE);
        }

        // following links include inconsistencies: either between FW and BW or between link multiplicity and displacement.
        // link source SINGLE objects: a target object points to a source object predicted with no link
        if (prevByLM.containsKey(SINGLE) && nextByLM.containsKey(SINGLE)) {
            assignOneWay(nextByLM.get(SINGLE), prevByLM.get(SINGLE), graph, nextTranslatedCenter, 0, contour, null);
            if (nextByLM.get(SINGLE).isEmpty()) nextByLM.remove(SINGLE);
        }
        // link target SINGLE objects: a target object points to a source object predicted with no link
        if (prevByLM.containsKey(SINGLE) && nextByLM.containsKey(SINGLE)) {
            assignOneWay(prevByLM.get(SINGLE), nextByLM.get(SINGLE), graph, prevTranslatedCenter, 0, contour, null);
            if (prevByLM.get(SINGLE).isEmpty()) prevByLM.remove(SINGLE);
        }
        // link source null object : a target object points to a source object predicted with no link
        if (prevByLM.containsKey(NULL) && nextByLM.containsKey(SINGLE)) {
            assignOneWay(nextByLM.get(SINGLE), prevByLM.get(NULL), graph, nextTranslatedCenter, 0, contour, null);
            if (nextByLM.get(SINGLE).isEmpty()) nextByLM.remove(SINGLE);
        }
        // link target null object: a source object points to a target object predicted with no link
        if (prevByLM.containsKey(SINGLE) && nextByLM.containsKey(NULL)) {
            assignOneWay(prevByLM.get(SINGLE), nextByLM.get(NULL), graph, prevTranslatedCenter, 0, contour, null);
            if (prevByLM.get(SINGLE).isEmpty()) prevByLM.remove(SINGLE);
        }
        // link remaining single objects with growth rate constraint
        if (prevByLM.containsKey(SINGLE)) {
            assignOneWay(prevByLM.get(SINGLE), next, graph, prevTranslatedCenter, 0, contour, growthRateRange);
            if (prevByLM.get(SINGLE).isEmpty()) prevByLM.remove(SINGLE);
        }
        if (nextByLM.containsKey(SINGLE)) {
            assignOneWay(nextByLM.get(SINGLE), prev, graph, nextTranslatedCenter, 0, contour, growthRateRange);
            if (nextByLM.get(SINGLE).isEmpty()) nextByLM.remove(SINGLE);
        }

        // link unliked source multiple object with unlinked target multiple objects : in case of inconsistency between segmentation and tracking
        if (prevByLM.containsKey(MULTIPLE) && nextByLM.containsKey(MULTIPLE)) {
            List<SegmentedObject> unlinkedNextM = nextByLM.get(MULTIPLE).stream().filter(o -> !graph.hasPrevious(o)).collect(Collectors.toList());
            List<SegmentedObject> unlinkedPrevM = prevByLM.get(MULTIPLE).stream().filter(o -> !graph.hasNext(o)).collect(Collectors.toList());
            assignOneWay(unlinkedNextM, unlinkedPrevM, graph, nextTranslatedCenter, linkDistTolerance, contour, null);
        }
    }

    // for each source object: create a link with a target object if no links are present, and remove from source list if a link has been created
    static void assignOneWay(Collection<SegmentedObject> source, Collection<SegmentedObject> target, ObjectGraph<SegmentedObject> graph, Map<SegmentedObject, Point> translatedCenter, int linkDistTolerance, Map<SegmentedObject, Set<Voxel>> contour, double[] growthRateRange) {
        Iterator<SegmentedObject> it = source.iterator();
        while(it.hasNext()) {
            SegmentedObject s = it.next();
            Point centerT = translatedCenter.get(s);
            SegmentedObject t = getTarget(centerT, target.stream());
            if (t!=null && !checkGrowthRate(s, t, graph, growthRateRange)) t = null;
            if (t==null && linkDistTolerance>0) {
                t = getTarget(centerT, target.stream(), linkDistTolerance, contour).findFirst().orElse(null);
                if (t!=null && !checkGrowthRate(s, t, graph, growthRateRange)) t = null;
            }
            if (t!=null) {
                it.remove();
                graph.addEdge(s, t);
            }
        }
    }

    static boolean checkGrowthRate(SegmentedObject source, SegmentedObject target, ObjectGraph<SegmentedObject> graph, double[] growthRateRange) {
        if (growthRateRange == null) return true;
        boolean targetIsNext = source.getFrame() < target.getFrame();
        List<SegmentedObject> neigh = targetIsNext ? graph.getAllPrevious(target) : graph.getAllNexts(target);
        double neighSize = target.getRegion().size();
        double sourceSize = source.getRegion().size() + neigh.stream().mapToDouble(o->o.getRegion().size()).sum();
        //logger.debug("test growth rate: source={} target={} other source={} : source size={} + other size={} target size={} gr: {} range: {}", source, target, neigh, source.getRegion().size(), neigh.stream().mapToDouble(o->o.getRegion().size()).sum(), target.getRegion().size(), targetIsNext ? neighSize / sourceSize : sourceSize / neighSize, growthRateRange);
        return targetIsNext ? sourceSize * growthRateRange[0] <= neighSize : neighSize * growthRateRange[1] >= sourceSize;
    }

    static Point getTranslatedCenter(SegmentedObject o, double dx, double dy, double dz, Offset trans) {
        if (Double.isNaN(dx) || Double.isNaN(dy)) return null; // gap not supported
        boolean is3D = !Double.isNaN(dz);
        Point center = o.getRegion().getCenterOrGeomCenter().duplicate();
        if (is3D) {
            center.translateRev(new Vector(dx, dy, dz));
        } else {
            center.translateRev(new Vector(dx, dy));
        }
        return center.translate(trans);
    }

    static boolean isIncluded(Point center, BoundingBox bounds, boolean is3D) {
        return is3D ? BoundingBox.isIncluded(center, bounds) : BoundingBox.isIncluded2D(center, bounds);
    }

    static boolean isIncludedWithTolerance(Point center, BoundingBox bounds, int tolerance, boolean is3D) {
        if (is3D) {
            return center.get(0)+tolerance>=bounds.xMin() && center.get(0)-tolerance<=bounds.xMax()
                && center.get(1)+tolerance>=bounds.yMin() && center.get(1)-tolerance<=bounds.yMax()
                && center.get(2)+tolerance>=bounds.zMin() && center.get(2)-tolerance<=bounds.zMax();
        }
        return BoundingBox.isIncluded2D(center, bounds, tolerance);
    }

    static SegmentedObject getTarget(Point center, Stream<SegmentedObject> candidates) {
        boolean is3D = center.numDimensions() > 2 && !Double.isNaN(center.get(2));
        return candidates.filter(o -> isIncluded(center, o.getBounds(), is3D))
                .filter(o -> o.getRegion().contains(center)).findAny().orElse(null);
    }

    static Stream<SegmentedObject> getTarget(Point center, Stream<SegmentedObject> candidates, int tolerance, Map<SegmentedObject, Set<Voxel>> contour) {
        if (tolerance == 0) {
            SegmentedObject target = getTarget(center, candidates);
            if (target == null) return Stream.empty();
            else return Stream.of(target);
        }
        boolean is3D = center.numDimensions() > 2 && !Double.isNaN(center.get(2));
        Map<SegmentedObject, Double> distance = new HashMap<>();
        return candidates.filter(o -> isIncludedWithTolerance(center, o.getBounds(), tolerance, is3D))
            .filter(o -> {
                double thld = tolerance * tolerance;
                for (Voxel v : contour.get(o)) {
                    double d2 = center.distSq((Offset)v);
                    if (d2 <= thld) {
                        distance.put(o, Math.sqrt(d2));
                        return true;
                    }
                }
                return false;
            }).sorted(Comparator.comparingDouble(distance::get));
    }

    // candidates do not necessarily belong to same frame // TODO: test with correction + gaps
    static SegmentedObject getTarget(Map<Integer, Point> center, Stream<SegmentedObject> candidates) {
        return candidates
                .filter(o -> center.get(o.getFrame()) != null) // if null -> gap not supported
                .filter(o -> {
                    Point c = center.get(o.getFrame());
                    boolean is3D = c.numDimensions() > 2 && !Double.isNaN(c.get(2));
                    return isIncluded(c, o.getBounds(), is3D);
                })
                .filter(o -> o.getRegion().contains(center.get(o.getFrame()))).findAny().orElse(null);
    }

    // candidates do not necessarily belong to same frame // TODO: test with correction + gaps
    static Stream<SegmentedObject> getTarget(Map<Integer, Point> center, Stream<SegmentedObject> candidates, int tolerance, Map<SegmentedObject, Set<Voxel>> contour) {
        if (tolerance == 0) {
            SegmentedObject target = getTarget(center, candidates);
            if (target == null) return Stream.empty();
            else return Stream.of(target);
        }
        Map<SegmentedObject, Double> distance = new HashMap<>();
        return candidates.filter(o -> {
                Point c = center.get(o.getFrame());
                if (c == null) return false;
                boolean is3D = c.numDimensions() > 2 && !Double.isNaN(c.get(2));
                return isIncludedWithTolerance(c, o.getBounds(), tolerance, is3D);
            })
            .filter(o -> {
                Point currentCenter = center.get(o.getFrame());
                if (currentCenter == null) return false; // gap not supported
                double thld = tolerance * tolerance;
                for (Voxel v : contour.get(o)) {
                    double d2 = currentCenter.distSq((Offset)v);
                    if (d2 <= thld) {
                        distance.put(o, Math.sqrt(d2));
                        return true;
                    }
                }
                return false;
            }).sorted(Comparator.comparingDouble(distance::get));
    }

    // fix links that are only in one way. they come from complex links unsupported by bacmman data structure.
    public static void fixLinks(int objectClassIdx, List<SegmentedObject> parentTrack, TrackLinkEditor editor) {
        parentTrack.stream().sorted().forEach(p -> {
            p.getChildren(objectClassIdx).forEach(c -> {
                SegmentedObject prev = c.getPrevious();
                if (prev != null && prev.getNext() == null && SegmentedObjectEditor.getNext(prev).count()==1) {
                    editor.setTrackLinks(prev, c, true, true, true);
                }
                SegmentedObject next = c.getNext();
                if (next != null && next.getPrevious() == null && SegmentedObjectEditor.getPrevious(next).count()==1) {
                    editor.setTrackLinks(c, next, true, true, true);
                }
            });
        });
    }
    protected static boolean linkMultiplicityValid(LINK_MULTIPLICITY lm, int nConnected) {
        switch (lm) {
            case SINGLE:
            default:
                return nConnected == 1;
            case NULL:
                return nConnected == 0;
            case MULTIPLE:
                return nConnected > 1;
        }
    }

    public void setTrackingAttributes(int objectClassIdx, List<SegmentedObject> parentTrack, Map<SegmentedObject, LinkMultiplicity> lmFW, Map<SegmentedObject, LinkMultiplicity> lmBW) {
        setTrackingAttributes(objectClassIdx, parentTrack, growthRateRange.getValuesAsDouble(), lmFW, lmBW);
    }

    /**
     * Sets track error attributes (link multiplicity not allowed by the object class, growth rate out of range, link multiplicity different from the predicted one) and growth rate attributes
     * @param growthRateRange allowed range of growth rate (size of next objects / size of previous objects)
     * @param lmFW predicted forward link multiplicity, null if not available
     * @param lmBW predicted backward link multiplicity, null if not available
     */
    public static void setTrackingAttributes(int objectClassIdx, List<SegmentedObject> parentTrack, double[] growthRateRange, Map<SegmentedObject, LinkMultiplicity> lmFW, Map<SegmentedObject, LinkMultiplicity> lmBW) {
        boolean allowMerge = parentTrack.get(0).getExperimentStructure().allowMerge(objectClassIdx);
        boolean allowSplit = parentTrack.get(0).getExperimentStructure().allowSplit(objectClassIdx);
        Map<SegmentedObject, Double> sizeMap = new HashMapGetCreate.HashMapGetCreateRedirected<>(o -> o.getRegion().size());
        final Predicate<SegmentedObject> touchBorder = o -> o.getBounds().yMin() == o.getParent().getBounds().yMin() || o.getBounds().yMax() == o.getParent().getBounds().yMax() || o.getBounds().xMin() == o.getParent().getBounds().xMin() || o.getBounds().xMax() == o.getParent().getBounds().xMax();

        parentTrack.stream().flatMap(p -> p.getChildren(objectClassIdx)).forEach(o -> {
            List<SegmentedObject> prevs = SegmentedObjectEditor.getPrevious(o).collect(Collectors.toList());
            boolean linkErrorPrev = !allowMerge && prevs.size()>1;
            if (linkErrorPrev || (lmBW != null && !linkMultiplicityValid(lmBW.get(o).lm, prevs.size()))) {
                o.setAttribute(SegmentedObject.TRACK_ERROR_PREV, true);
                if (linkErrorPrev) prevs.forEach(oo->oo.setAttribute(SegmentedObject.TRACK_ERROR_NEXT, true));
            }
            List<SegmentedObject> nexts = SegmentedObjectEditor.getNext(o).collect(Collectors.toList());
            boolean linkErrorNext = (!allowSplit && nexts.size()>1) || (allowSplit && nexts.size()>2);
            if ( linkErrorNext || (lmFW != null && !linkMultiplicityValid(lmFW.get(o).lm, nexts.size()))) {
                o.setAttribute(SegmentedObject.TRACK_ERROR_NEXT, true);
                if (linkErrorNext) nexts.forEach(oo->oo.setAttribute(SegmentedObject.TRACK_ERROR_PREV, true));
            }
            if (!prevs.isEmpty()) {
                double growthrate;
                List<SegmentedObject> prevsNext;
                if (prevs.size() == 1) {
                    SegmentedObject prev = prevs.get(0);
                    prevsNext = SegmentedObjectEditor.getNext(prev).collect(Collectors.toList());
                    if (prevsNext.size()>1) { // compute size of all next objects
                        growthrate = prevsNext.stream().mapToDouble(sizeMap::get).sum() / sizeMap.get(prev);
                    } else if (touchBorder.test(prev) || touchBorder.test(o)) {
                        growthrate = Double.NaN; // growth rate cannot be computed bacteria are partly out of the image
                    } else {
                        growthrate = sizeMap.get(o) / sizeMap.get(prev);
                    }
                } else {
                    growthrate = sizeMap.get(o) / prevs.stream().mapToDouble(sizeMap::get).sum();
                    prevsNext = Collections.singletonList(o);
                }
                if (!Double.isNaN(growthrate) && (growthrate < growthRateRange[0] || growthrate > growthRateRange[1])) {
                    prevsNext.forEach(n -> n.setAttribute(SegmentedObject.TRACK_ERROR_PREV, true));
                    prevs.forEach(p -> p.setAttribute(SegmentedObject.TRACK_ERROR_NEXT, true));
                    prevs.forEach(p -> p.setAttribute("GrowthRateNext", growthrate));
                    prevsNext.forEach(n -> n.setAttribute("GrowthRatePrev", growthrate));
                }
            }
        });
    }

    public void postFilterTracking(int objectClassIdx, List<SegmentedObject> parentTrack, boolean fullParentTrack, Set<UnaryPair<SegmentedObject>> additionalLinks , PredictionResults prediction, Map<SegmentedObject, LinkMultiplicity> lmFW, Map<SegmentedObject, LinkMultiplicity> lmBW, TrackAssigner assigner, TrackLinkEditor editor, SegmentedObjectFactory factory) {
        trackPostProcessing(parentTrack, fullParentTrack, objectClassIdx, additionalLinks, lmFW, lmBW, prediction, assigner, factory, editor);
    }

    public SegmenterSplitAndMerge getSegmenter(PredictionResults predictionResults) {
        EDMCellSegmenter seg = new EDMCellSegmenter<>()
                .setMinimalEDMValue(this.edmThreshold.getDoubleValue())
                .setMinSizePropagation(Math.max(4, this.objectThickness.getIntValue()/2))
                .setInterfaceParameters(SplitAndMerge.INTERFACE_VALUE.MEDIAN, false);
        return seg;
    }

    protected Image predictEDM(SegmentedObject parent, int objectClassIdx, BoundingBox minimalBounds) {
        List<SegmentedObject> parentTrack = new ArrayList<>();
        int fw = inputWindow.getIntValue();
        int sub = frameSubsampling.getIntValue();
        int extent = fw == 1 ? 1 : 1 + (fw-1) * sub;
        parentTrack.add(parent);
        if (parent.getPrevious()!=null) {
            SegmentedObject p = parent.getPrevious();
            while(p!=null && parent.getFrame() - p.getFrame() < extent) {
                parentTrack.add(p);
                p = p.getPrevious();
            }
        }
        if (next.getSelected()) {
            SegmentedObject n = parent.getNext();
            while(n!=null && n.getFrame() - parent.getFrame() < extent) {
                parentTrack.add(n);
                n = n.getNext();
            }
        }
        parentTrack.sort(Comparator.comparingInt(SegmentedObject::getFrame));
        InputImages inputImages = new InputImages(objectClassIdx, getAdditionalChannels(), getAdditionalLabels(), parentTrack, minimalBounds, null);
        int[] sortedFrames = parentTrack.stream().mapToInt(SegmentedObject::getFrame).toArray();
        return predict(inputImages, sortedFrames, Collections.singletonList(parent), null, minimalBounds).edm.get(parent);
    }
    // flaw : input image is not used -> prefiltered image is used instead because a temporal neighborhood is required
    @Override
    public ObjectSplitter getObjectSplitter() {
        Segmenter seg = getSegmenter(null);
        if (seg instanceof ObjectSplitter) { // Predict EDM and delegate method to segmenter
            return new DNManualSegmenterSplitter(seg, inputWindow.getIntValue(), frameSubsampling.getIntValue(), manualCurationMargin.getIntValue(), dlResizeAndScale::getOptimalPredictionBoundingBox, this::predictEDM);
        } else return null;
    }
    // flaw : input image is not used -> prefiltered image is used instead because a temporal neighborhood is required
    @Override
    public ManualSegmenter getManualSegmenter() {
        Segmenter seg = getSegmenter(null);
        if (seg instanceof ManualSegmenter) {
            return new DNManualSegmenterSplitter(seg, inputWindow.getIntValue(), frameSubsampling.getIntValue(), manualCurationMargin.getIntValue(), dlResizeAndScale::getOptimalPredictionBoundingBox, this::predictEDM);
        } else return null;
    }

    public static class DNManualSegmenterSplitter implements bacmman.plugins.ManualSegmenter, ObjectSplitter, TestableProcessingPlugin {
        final Plugin seg;
        final Map<Triplet<SegmentedObject, Integer, BoundingBox>, Image> predictions;
        final int inputWindow, frameSubsampling, manualCurationMargin;
        final BiFunction<BoundingBox, BoundingBox, BoundingBox> getOptimalPredictionBoundingBox;
        final TriFunction<SegmentedObject, Integer, BoundingBox, Image> predictEDMFunction;
        boolean verbose = false;
        public DNManualSegmenterSplitter(Plugin seg, int inputWindow, int frameSubsampling, int manualCurationMargin, BiFunction<BoundingBox, BoundingBox, BoundingBox> getOptimalPredictionBoundingBox, TriFunction<SegmentedObject, Integer, BoundingBox, Image> predictEDMFunction) {
            this.seg = seg;
            this.inputWindow = inputWindow;
            this.frameSubsampling = frameSubsampling;
            this.manualCurationMargin = manualCurationMargin;
            this.getOptimalPredictionBoundingBox=getOptimalPredictionBoundingBox;
            this.predictEDMFunction=predictEDMFunction;
            this.predictions = new HashMapGetCreate.HashMapGetCreateRedirectedSyncKey<>(k -> predictEDMFunction.apply(k.v1, k.v2, k.v3));
        }
        @Override
        public int getMinimalTemporalNeighborhood() {
            if (inputWindow == 0) return 0;
            return inputWindow == 1 ? 1 : 1 + (inputWindow-1) * frameSubsampling;
        }
        @Override
        public void setManualSegmentationVerboseMode(boolean verbose) {
            ((ManualSegmenter)seg).setManualSegmentationVerboseMode(verbose);
            this.verbose = verbose;
        }

        @Override
        public RegionPopulation manualSegment(Image input, SegmentedObject parent, ImageMask segmentationMask, int objectClassIdx, List<Point> seedsXYZ) {
            if (seedsXYZ.isEmpty()) return new RegionPopulation(new SimpleImageProperties(input));
            MutableBoundingBox minimalBounds = new MutableBoundingBox();
            seedsXYZ.forEach(minimalBounds::union);  // landmark = relative to parent
            if (manualCurationMargin>0) {
                BoundingBox expand = new SimpleBoundingBox(-manualCurationMargin, manualCurationMargin, -manualCurationMargin, manualCurationMargin, 0, 0);
                minimalBounds.extend(expand);
            }

            Triplet<SegmentedObject, Integer, BoundingBox> key = predictions.keySet().stream().filter(k->k.v1.equals(parent) && k.v2.equals(objectClassIdx) && BoundingBox.isIncluded2D(minimalBounds, k.v3)).max(Comparator.comparing(b->b.v3.volume())).orElse(null);
            if (key == null) { // landmark = relative to parent
                BoundingBox optimalBB = getOptimalPredictionBoundingBox.apply(minimalBounds, input.getBoundingBox().duplicate().resetOffset());
                //logger.debug("Semi automatic segmentation: minimal bounds {} after optimize: {}", minimalBounds, optimalBB);
                key = new Triplet<>(parent, objectClassIdx, optimalBB);
            }
            Image edm = predictions.get(key);
            Offset offRev = key.v3.duplicate().reverseOffset();
            seedsXYZ = seedsXYZ.stream().map(p -> p.translate(offRev)).collect(Collectors.toList());
            synchronized (seg) {
                // go to relative landmark
                BoundingBox segMaskBds = key.v3.duplicate().translate(parent.getBounds());
                segmentationMask = new MaskView(segmentationMask, segMaskBds);
                segmentationMask.resetOffset();
                edm.resetOffset();
                //logger.debug("manual seg: seed bds: {} minimal bds: {} optimal bds: {}, segmask: {}, edm: {}", segMaskBds, minimalBounds, key.v3, new SimpleBoundingBox<>(segmentationMask), new SimpleBoundingBox<>(edm));
                RegionPopulation pop = ((ManualSegmenter) seg).manualSegment(edm, parent, segmentationMask, objectClassIdx, seedsXYZ);
                pop.filter(new RegionPopulation.Size().setMin(2)); // exclude 1-pixel objects (outside mask)
                pop.getRegions().forEach(Region::freeMemory);
                if (verbose) {
                    Core.showImage(input.setName("INPUT"));
                    Core.showImage(edm.setName("EDM"));
                }
                //logger.debug("manual seg: #{} pop bds: {} isabs: {}", pop.getRegions().size(), new SimpleBoundingBox<>(pop.getImageProperties()), pop.isAbsoluteLandmark());
                if (!pop.isAbsoluteLandmark()) pop.translate(key.v3, false);
                pop.translate(parent.getBounds(), true);
                segmentationMask.translate(segMaskBds);
                edm.translate(key.v3);
                return pop;
            }
        }
        @Override
        public RegionPopulation splitObject(Image input, SegmentedObject parent, int objectClassIdx, Region object) {
            MutableBoundingBox minimalBounds = new MutableBoundingBox(object.getBounds());
            if (manualCurationMargin>0) {
                BoundingBox expand = new SimpleBoundingBox(-manualCurationMargin, manualCurationMargin, -manualCurationMargin, manualCurationMargin, 0, 0);
                minimalBounds.extend(expand);
            }
            if (object.isAbsoluteLandMark()) minimalBounds.translate(parent.getBounds().duplicate().reverseOffset());
            Triplet<SegmentedObject, Integer, BoundingBox> key = predictions.keySet().stream().filter(k->k.v1.equals(parent) && k.v2.equals(objectClassIdx) && BoundingBox.isIncluded2D(minimalBounds, k.v3)).max(Comparator.comparing(b->b.v3.volume())).orElse(null);
            if (key == null) {
                BoundingBox optimalBB = getOptimalPredictionBoundingBox.apply(minimalBounds, input.getBoundingBox().duplicate().resetOffset());
                //logger.debug("Semi automatic split : minimal bounds  {} after optimize: {}", minimalBounds, optimalBB);
                key = new Triplet<>(parent, objectClassIdx, optimalBB);
            }
            Image edm = predictions.get(key);
            synchronized (seg) {
                RegionPopulation pop = ((ObjectSplitter) seg).splitObject(edm, parent, objectClassIdx, object);
                pop.getRegions().forEach(Region::freeMemory);
                if (!pop.isAbsoluteLandmark()) pop.translate(key.v3, true);
                return pop;
            }
        }

        @Override
        public void setSplitVerboseMode(boolean verbose) {
            ((ObjectSplitter) seg).setSplitVerboseMode(verbose);
        }
        @Override
        public Parameter[] getParameters() {
            return seg.getParameters();
        }

        @Override
        public void setTestDataStore(Map<SegmentedObject, TestDataStore> stores) {
            if (seg instanceof TestableProcessingPlugin) ((TestableProcessingPlugin)seg).setTestDataStore(stores);
        }
    }

    protected Function<SegmentedObject, List<Region>> getPostProcessingSplitter(PredictionResults prediction, TrackPostProcessing.SPLIT_MODE splitMode, TrackPostProcessing.ALTERNATIVE_SPLIT alternativeSplit) {
        switch (splitMode) {
            case FRAGMENT:
            default:
                return toSplit -> {
                    Region toSplitR = toSplit.getRegion();
                    SegmentedObject parent = toSplit.getParent();
                    Image edmSource = prediction.edm.get(parent);
                    if (edmSource == null) {
                        logger.debug("cannot split at parent: {} source edm is null", parent);
                        return new ArrayList<Region>(){{add(toSplitR);}};
                    }
                    Image edm = new ImageView(edmSource, toSplitR.getBounds());
                    ImageMask mask = toSplitR.getMask();
                    double localMaxThld = Math.max(minMaxEDM.getDoubleValue(), edmThreshold.getDoubleValue());
                    SplitAndMergeEDM smEDM = new SplitAndMergeEDM(edm, edm, edmThreshold.getDoubleValue(), SplitAndMerge.INTERFACE_VALUE.MEDIAN, false, 1, localMaxThld, false);
                    smEDM.setMapsProperties(false, false);
                    RegionPopulation pop = smEDM.split(mask, 5, objectThickness.getDoubleValue()/2);
                    pop.translate(toSplitR.getBounds(), true); // reference offset is mask (=edm view) -> go to parent reference
                    List<Region> res = pop.getRegions();
                    if (res.isEmpty()) res.add(toSplitR);
                    else res.forEach(r -> r.setCenter(Medoid.computeMedoid(r)));
                    res.forEach(Region::freeMemory);
                    return res;
                };
            case SPLIT_IN_TWO:
                SegmenterSplitAndMerge seg = getSegmenter(prediction);
                WatershedObjectSplitter ws = TrackPostProcessing.ALTERNATIVE_SPLIT.DISABLED.equals(alternativeSplit)? null : new WatershedObjectSplitter(1, TrackPostProcessing.ALTERNATIVE_SPLIT.BRIGHT_OBJECTS.equals(alternativeSplit));
                return toSplit -> {
                    List<Region> res = new ArrayList<>();
                    SegmentedObject parent = toSplit.getParent();
                    seg.split(prediction.edm.get(parent), parent, toSplit.getStructureIdx(), toSplit.getRegion(), res);
                    if (res.size() <= 1 && ws!=null) { // split failed -> try to split using input image
                        Image input = parent.getPreFilteredImage(toSplit.getStructureIdx());
                        if (input==null) input = parent.getRawImage(toSplit.getStructureIdx()); // pf was flushed means that no prefilters are set
                        RegionPopulation pop = ws.splitObject(input, parent, toSplit.getStructureIdx(), toSplit.getRegion());
                        res.clear();
                        if (pop != null) res.addAll(pop.getRegions());
                    }
                    if (res.size()>2) {
                        logger.error("Split in two @{} generated {} fragments", toSplit, res.size());
                        throw new RuntimeException("Error split in two");
                    }
                    if (res.isEmpty()) res.add(toSplit.getRegion());
                    else res.forEach(r -> r.setCenter(Medoid.computeMedoid(r)));
                    res.forEach(Region::freeMemory);
                    return res;
                };
        }
    }

    @Override
    public ProcessingPipeline.PARENT_TRACK_MODE parentTrackMode() {
        return ProcessingPipeline.PARENT_TRACK_MODE.MULTIPLE_INTERVALS;
    }

    @Override
    public Parameter[] getParameters() {
        return parameters;
    }

    // testable processing plugin
    Map<SegmentedObject, TestDataStore> stores;

    @Override
    public void setTestDataStore(Map<SegmentedObject, TestDataStore> stores) {
        this.stores = stores;
    }

    public static int search(int[] sortedValues, int fromIdx, double targetValue, double tolerance) {
        int idx = fromIdx;
        if (sortedValues[idx] == targetValue) return idx;
        if (sortedValues[idx] < targetValue) { // forward
            while(idx<sortedValues.length-1 && sortedValues[idx] < targetValue) ++idx;
            if (sortedValues[idx]>targetValue) { // need to decide whether choose idx or idx-1
                if (idx == fromIdx + 1) { // to maximize diversity -> choose idx if within tolerance
                    if (sortedValues[idx] - targetValue <= tolerance ) return idx;
                    else return idx - 1;
                } else { // return closest
                    if (sortedValues[idx] - targetValue < sortedValues[idx-1] - targetValue) return idx;
                    else return idx - 1;
                }
            } else return idx;
        } else { // backward
            while(idx>0 && sortedValues[idx] > targetValue) --idx;
            if (sortedValues[idx]<targetValue) { // need to decide whether choose idx or idx+1
                if (idx == fromIdx - 1) { // to maximize diversity -> choose idx if within tolerance
                    if (targetValue - sortedValues[idx] <= tolerance ) return idx;
                    else return idx + 1;
                } else { // return closest
                    if (targetValue - sortedValues[idx] < targetValue - sortedValues[idx+1]) return idx;
                    else return idx + 1;
                }
            } else return idx;
        }
    }

    public static List<Integer> getNeighborhood(int[] sortedFrames, int frame, int inputWindow, boolean addNext, int frameInterval, int gapClosing) {
        int idx = Arrays.binarySearch(sortedFrames, frame);
        if (idx<0) throw new RuntimeException("Frame to predict="+frame+" is not among existing frames: "+Utils.toStringArray(sortedFrames));
        List<Integer> res = new ArrayList<>(inputWindow * 2 + 1);
        getNeighborhoodDir(sortedFrames, frame, inputWindow, frameInterval, gapClosing, false, res);
        res.add(frame);
        if (addNext) getNeighborhoodDir(sortedFrames, frame, inputWindow, frameInterval, gapClosing, true, res);
        //logger.debug("getNeigh: interval: {} gc: {} res: {}",frameInterval, gapClosing, res);
        return res;
    }

    protected static void getNeighborhoodDir(int[] sortedFrames, int frame, int inputWindow, int frameInterval, int gapClosing, boolean forward, List<Integer> res) {
        int idx = Arrays.binarySearch(sortedFrames, frame);
        double tol = Math.max(1, frameInterval-1);
        if (idx<0) throw new RuntimeException("Frame to predict="+frame+" is not among existing frames");
        int mul = forward ? 1 : -1;
        if (inputWindow == 1) {
            res.add(sortedFrames[search(sortedFrames, idx, frame + mul * frameInterval, tol)]);
        } else if (inputWindow>1) {
            int lastIdx = idx;
            int lastFrame = frame;
            for (int i = 0; i<gapClosing+1; ++i ) { // within normal tracking / gap closing procedure: force adjacent frame
                lastIdx=Math.min(Math.max(0, lastIdx + mul), sortedFrames.length-1);
                lastFrame = sortedFrames[lastIdx];
                res.add(lastFrame);
            }
            for (int i = 1; i<inputWindow-gapClosing; ++i ) { // insert a gap between input frames in order to increase input frame window
                lastIdx = search(sortedFrames, lastIdx, lastFrame + mul * frameInterval, tol);
                lastFrame = sortedFrames[lastIdx];
                res.add(lastFrame);
            }
            if (!forward) Collections.sort(res);
        }
    }

    public static Image[][] getInput(int inputIdx, InputImages inputImages, int[] allFrames, int[] frames, int inputWindow, boolean addNext, int frameInterval, int gapClosing) {
        return IntStream.of(frames).mapToObj(f -> getNeighborhood(allFrames, f, inputWindow, addNext, frameInterval, gapClosing)
                .stream().map(t -> inputImages.getImage(t, inputIdx))
                .toArray(Image[]::new))
                .toArray(Image[][]::new);
    }

    public static Image[][][] getInputs(InputImages inputImages, int[] allFrames, int[] frames, int inputWindow, boolean addNext, int frameInterval, int gapClosing, boolean frameIndex, FRAME_AWARE_MODE faMode) {
        Image[][][] res = new Image[inputImages.nInputs()+(frameIndex ? 1 : 0)][][];
        for (int i = 0; i<inputImages.nInputs(); ++i) {
            res[i] = getInput(i,  inputImages, allFrames, frames, inputWindow, addNext, frameInterval, gapClosing);
            // check null input
            for (int fidx = 0; fidx<res[i].length; ++fidx) {
                for (int tidx = 0; tidx<res[i][fidx].length; ++tidx) {
                    if (res[i][fidx][tidx]==null) {
                        List<Integer> neigh = getNeighborhood(allFrames, frames[fidx], inputWindow, addNext, frameInterval, gapClosing);
                        logger.error("Null image for input: {} frame: {} (idx:{}) neigh: {} (idx: {}) frames: {} all frames: {} neigh: {}. Null in all images: {}", i, frames[fidx], fidx, neigh.get(tidx), tidx, frames, allFrames, neigh, inputImages.getImage(fidx, i)==null);
                        throw new RuntimeException("Null image for input: "+i+ " frame: "+frames[fidx]+" (idx="+fidx+") frame window idx: "+tidx);
                    }
                }
            }
        }
        if (frameIndex) {
            IntFunction<List<Integer>> neighFun;
            switch (faMode) {
                case NORMAL:
                default:
                    neighFun = f -> getNeighborhood(allFrames, f, inputWindow, addNext, frameInterval, gapClosing);
                    break;
                case SUCCESSIVE:
                    neighFun = f -> IntStream.range(0, inputWindow * (addNext?2:1) + 1 ).boxed().collect(Collectors.toList());
                    break;
                case ZERO:
                    neighFun = f -> IntStream.range(0, inputWindow * (addNext?2:1) + 1 ).mapToObj(i -> 0).collect(Collectors.toList());
                    break;
            }
            res[inputImages.nInputs()] = IntStream.of(frames)
                    .mapToObj(neighFun)
                    //.mapToObj(f -> getNeighborhood(allFrames, f, inputWindow, addNext, frameInterval, gapClosing))
                    .map(l -> l.stream().map( f -> new ImageFloat("", 1, new float[]{f})).toArray(Image[]::new)).toArray(Image[][]::new);
        }
        return res;
    }

    @Override
    public String getHintText() {
        return "DistNet2D is a method for Segmentation and Tracking of bacteria, extending DiSTNet to 2D geometries. <br/> If you use this method please cite: Ollion, J., Maliet, M., Giuglaris, C., Vacher, E., & Deforet, M. (2023). DistNet2D: Leveraging long-range temporal information for efficient segmentation and tracking. PRXLife";
    }

    protected ToDoubleBiFunction<Region, Region> contact(double gapMaxDist, Map<Region, Object>[] contourMap, boolean returnDistance) {
        return contact(contactCriterion.getSelectedEnum(), gapMaxDist, lengthThld.getDoubleValue(), eccentricityThld.getDoubleValue(), alignmentThld.getDoubleValue(), poleAngle.getDoubleValue(), contourMap, returnDistance);
    }

    /**
     * Contact between two regions, see <em>Contact Criterion</em> parameter
     * @param lengthThld, eccentricityThld, alignmentThld, poleAngle: parameters of the BACTERIA_POLE criterion
     * @return function returning 0 if the regions are in contact and +infinity otherwise, or the distance if returnDistance is true
     */
    public static ToDoubleBiFunction<Region, Region> contact(CONTACT_CRITERION criterion, double gapMaxDist, double lengthThld, double eccentricityThld, double alignmentThld, double poleAngle, Map<Region, Object>[] contourMap, boolean returnDistance) {
        double d2Thld = Math.pow(gapMaxDist, 2);
        switch (criterion) {
            case CONTOUR_DISTANCE:
            default: {
                if (contourMap!=null) contourMap[0] = new HashMapGetCreate.HashMapGetCreateRedirectedSyncKey<>(Region::getContour);
                Function<Region, Set<Voxel>> getContour = contourMap==null ? Region::getContour : r->(Set<Voxel>)contourMap[0].get(r);
                return (r1, r2) -> {
                    if (!BoundingBox.intersect2D(r1.getBounds(), r2.getBounds(), (int)Math.ceil(gapMaxDist))) return Double.POSITIVE_INFINITY;
                    Set<Voxel> contour2 = getContour.apply(r2);
                    if (returnDistance) return Math.sqrt(Utils.getDist(getContour.apply(r1), contour2, Voxel::getDistanceSquare));
                    else return Utils.contact(getContour.apply(r1), contour2, Voxel::getDistanceSquare, d2Thld) ? 0 : Double.POSITIVE_INFINITY;
                };
            }
            case BACTERIA_POLE: {
                Function<Region, Pair<FitEllipseShape.Ellipse, Set<? extends RealLocalizable>> > getPole = r -> {
                    double feret = GeometricalMeasurements.getFeretMax(r);
                    if (feret < lengthThld) return new Pair<>(null, r.getContour());
                    FitEllipseShape.Ellipse ellipse = FitEllipseShape.fitShape(r);
                    double ecc = ellipse.getEccentricity();
                    if (Double.isNaN(ecc) || ellipse.getEccentricity()<eccentricityThld) {
                        return new Pair<>(null, r.getContour());
                    } else {
                        UnaryPair<Point> polesTh = ellipse.getPoles();
                        Set<Voxel> contour = r.getContour();
                        // get contour points within pole angle
                        Vector dir = Vector.vector2D(polesTh.key, polesTh.value);
                        Vector revDir = dir.duplicate().reverse();
                        DoublePredicate isValid = angle -> Math.abs(angle)<=poleAngle;
                        Set<Point> poles = contour.stream()
                                .filter(v -> isValid.test(dir.angleXY(Vector.vector2D(polesTh.value, v))) ||
                                        isValid.test(revDir.angleXY(Vector.vector2D(polesTh.key, v))))
                                .map(v->Point.asPoint2D((Offset)v)).collect(Collectors.toSet());
                        //ellipse.ensurePolesBelongToContour(contour);
                        return new Pair<>(ellipse, poles);
                    }
                };
                if (contourMap!=null) contourMap[0] = new HashMapGetCreate.HashMapGetCreateRedirectedSyncKey<>(getPole::apply);
                Function<Region, Pair<FitEllipseShape.Ellipse, Set<? extends RealLocalizable>>> getContour = contourMap == null ? getPole : r->(Pair<FitEllipseShape.Ellipse, Set<? extends RealLocalizable>>)contourMap[0].get(r);
                return (r1, r2) -> {
                    if (!BoundingBox.intersect2D(r1.getBounds(), r2.getBounds(), (int) Math.ceil(gapMaxDist))) return Double.POSITIVE_INFINITY;
                    Pair<FitEllipseShape.Ellipse, Set<? extends RealLocalizable>> pole1 = getContour.apply(r1);
                    Pair<FitEllipseShape.Ellipse, Set<? extends RealLocalizable>> pole2 = getContour.apply(r2);
                    if (pole1.key!=null && pole2.key!=null) { // test alignment of 2 dipoles
                        UnaryPair<Point> poles1 = pole1.key.getPoles();
                        UnaryPair<Point> poles2 = pole2.key.getPoles();
                        UnaryPair<Point> closests = Point.getClosest(poles1, poles2);
                        UnaryPair<Point> farthests = new UnaryPair<>(Pair.getOther(poles1, closests.key), Pair.getOther(poles2, closests.value));
                        // test angle between dir of 1st bacteria and each pole
                        Vector v1 = Vector.vector2D(closests.key, farthests.key);
                        Vector v12 = Vector.vector2D(closests.key, farthests.value);
                        double angle12 = 180 - v1.angleXY180(v12) * 180 / Math.PI;
                        // idem for second bacteria
                        Vector v2 = Vector.vector2D(closests.value, farthests.value);
                        Vector v21 = Vector.vector2D(closests.value, farthests.key);
                        double angle21 = 180 - v2.angleXY180(v21) * 180 / Math.PI;
                        // angle between 2 bacteria
                        double angle = 180 - v1.angleXY180(v2) * 180 / Math.PI;
                        //logger.debug("aligned cells: {}+{} angle 12={}, 21={}, dirs={} thld={}. closest poles: {}, farthest poles: {}", r1.getLabel()-1, r2.getLabel()-1, angle12, angle21, angle, alignmentThld, closests, farthests);
                        if (Double.isNaN(angle) || angle > alignmentThld) return Double.POSITIVE_INFINITY;
                        if (Double.isNaN(angle12) || angle12 > alignmentThld) return Double.POSITIVE_INFINITY;
                        if (Double.isNaN(angle21) || angle21 > alignmentThld) return Double.POSITIVE_INFINITY;
                    }
                    // criterion on pole contact distance
                    if (returnDistance) return Math.sqrt(Utils.getDist(pole1.value, pole2.value, Point::distSq));
                    else return Utils.contact(pole1.value, pole2.value, Point::distSq, d2Thld) ? 0 : Double.POSITIVE_INFINITY;
                };
            }
            case NO_CONTACT: {
                return (r1, r2) -> Double.POSITIVE_INFINITY;
            }
        }
    }

    protected BiPredicate<Track, Track> gapBetweenTracks() {
        return gapBetweenTracks((r1, r2) -> contact(contactDistThld.getDoubleValue(), null, false).applyAsDouble(r1, r2) == 0);
    }

    /**
     * @return true if the two tracks are not in contact at one of their common frames
     */
    public static BiPredicate<Track, Track> gapBetweenTracks(BiPredicate<Region, Region> contact) {
        return (t1, t2) -> {
            for (int f = Math.max(t1.getFirstFrame(), t2.getFirstFrame()); f <= Math.min(t1.getLastFrame(), t2.getLastFrame()); ++f) {
                SegmentedObject o1 = t1.getObject(f), o2 = t2.getObject(f);
                if (o1 == null || o2 == null) continue; // frame missing in a track (link across a gap)
                if (!contact.test(o1.getRegion(), o2.getRegion())) {
                    return true;
                }
            }
            return false;
        };
    }

    protected BiPredicate<Track, Track> tracksInContact() {
        return tracksInContact((r1, r2) -> contact(contactDistThld.getDoubleValue(), null, false).applyAsDouble(r1, r2) == 0);
    }

    /**
     * @return true if the two tracks span the same frames and are in contact at all frames
     */
    public static BiPredicate<Track, Track> tracksInContact(BiPredicate<Region, Region> contact) {
        return (t1, t2) -> {
            if (t1.getFirstFrame()!=t2.getFirstFrame() || t1.getLastFrame()!=t2.getLastFrame()) return false;
            for (int f = t1.getFirstFrame(); f <= t1.getLastFrame(); ++f) {
                SegmentedObject o1 = t1.getObject(f), o2 = t2.getObject(f);
                if (o1 == null && o2 == null) continue; // both tracks have a gap at this frame
                if (o1 == null || o2 == null) return false; // only one track has a gap: not in contact at this frame
                if (!contact.test(o1.getRegion(), o2.getRegion())) {
                    return false;
                }
            }
            return true;
        };
    }

    protected void trackPostProcessing(List<SegmentedObject> parentTrack, boolean fullParentTrack, int objectClassIdx, Set<UnaryPair<SegmentedObject>> additionalLinks, Map<SegmentedObject, LinkMultiplicity> lmFW, Map<SegmentedObject, LinkMultiplicity> lmBW, PredictionResults prediction, TrackAssigner assigner, SegmentedObjectFactory factory, TrackLinkEditor editor) {
        if (parentTrack.isEmpty()) return;
        Predicate<SegmentedObject> dividing = lmFW==null ? o -> false : o -> lmFW.get(o).lm.equals(MULTIPLE);
        Predicate<SegmentedObject> merging = lmBW==null ? o -> false : o -> lmBW.get(o).lm.equals(MULTIPLE);
        for (TrackPostProcessing tpp : this.trackPostProcessingList.getActivatedChildren()) {
            switch (tpp.getActionValue()) {
                case SOLVE_SPLIT_MERGE: {
                    Function<SegmentedObject, List<Region>> splitter = getPostProcessingSplitter(prediction, tpp.splitMode.getSelectedEnum(), tpp.altSPlit.getSelectedEnum());
                    boolean solveSplit = tpp.solveSplit.getSelected();
                    boolean solveMerge = tpp.solveMerge.getSelected();
                    int maxTrackLength = tpp.maxTrackLength.getIntValue();
                    boolean mergeContact = tpp.mergeContact.getSelected();
                    boolean perSegment = trackPPRange.getSelectedEnum().equals(TRACK_POST_PROCESSING_WINDOW_MODE.PER_SEGMENT);
                    if (!solveSplit && !solveMerge && !mergeContact) return;
                    TrackTreePopulation trackPop = new TrackTreePopulation(parentTrack, objectClassIdx, additionalLinks, perSegment);
                    BiPredicate<Track, Track> gap = gapBetweenTracks();
                    if (maxTrackLength > 0)
                        gap = (t1, t2) -> t1.length() > maxTrackLength || t2.length() > maxTrackLength || gapBetweenTracks().test(t1, t2);
                    Predicate<Track> forbidSplit = maxTrackLength > 0 ? t -> t.length() > maxTrackLength : t -> false;
                    if (solveMerge)
                        trackPop.solveMergeEvents(gap, forbidSplit, merging, false, splitter, assigner, factory, editor);
                    if (solveSplit)
                        trackPop.solveSplitEvents(gap, forbidSplit, dividing, false, splitter, assigner, factory, editor);
                    //trackPop.solveSupernumeraryMergeEvents(gap, false, splitter, assigner, factory, editor);
                    //trackPop.solveSupernumerarySplitEvents(gap, false, splitter, assigner, factory, editor);
                    if (fullParentTrack && mergeContact) {
                        int startFrame = parentTrack.stream().mapToInt(SegmentedObject::getFrame).min().getAsInt();
                        int endFrame = parentTrack.stream().mapToInt(SegmentedObject::getFrame).max().getAsInt();
                        trackPop.mergeContact(startFrame, endFrame, tracksInContact(), factory, editor);
                    }
                    // remove additional links that were consumed
                    if (!fullParentTrack) {
                        Iterator<UnaryPair<SegmentedObject>> it = additionalLinks.iterator();
                        while (it.hasNext()) {
                            UnaryPair<SegmentedObject> l = it.next();
                            if (!trackPop.isComplexLink(l)) it.remove();
                        }
                    }
                    parentTrack.forEach(p -> p.getChildren(objectClassIdx).forEach(o -> { // save memory
                        if (o.getRegion().getCenter() == null) o.getRegion().setCenter(Medoid.computeMedoid(o.getRegion()));
                        if (predictCategory.getSelected() && o.getAttribute("Category")==null) setCategory(o, prediction);
                        o.getRegion().freeMemory();
                    }));
                    return;
                }
                case SOLVE_SUCCESSIVE_DIVISIONS: {
                    boolean perSegment = trackPPRange.getSelectedEnum().equals(TRACK_POST_PROCESSING_WINDOW_MODE.PER_SEGMENT);
                    TrackTreePopulation trackPop = new TrackTreePopulation(parentTrack, objectClassIdx, additionalLinks, perSegment);
                    for (SegmentedObject parent : parentTrack) {
                        trackPop.getAllTracksAt(parent.getFrame(), true)
                            .filter(t -> t.length() == 1 && t.getNext().isEmpty() && t.getPrevious().size() == 1 && t.getPrevious().get(0).getNext().size() == 2)
                            .collect(Collectors.toList()).stream()
                            .forEach(t -> {
                                Track prev = t.getPrevious().get(0);
                                Track sibling = prev.getNext().stream().filter(tt -> !tt.equals(t)).findAny().get();
                                if (sibling.length() == 1 && sibling.getNext().size() == 2) {
                                    TrackTree tt = trackPop.getTrackTree(t);
                                    if (tt != null) { // if null: was removed
                                        // compare division scores. if first division is higher : relink otherwise merge t with siblings
                                        double divProbPrev = lmFW != null && MULTIPLE.equals(lmFW.get(prev.tail()).lm) ? lmFW.get(prev.tail()).probability : 0;
                                        double divProbT = lmFW != null && MULTIPLE.equals(lmFW.get(t.head()).lm) ? lmFW.get(t.head()).probability : 0;
                                        double sizeT = t.head().getRegion().size();
                                        double divProbSib = lmFW != null && MULTIPLE.equals(lmFW.get(sibling.head()).lm) ? lmFW.get(sibling.head()).probability : 0;
                                        double sizeSib = sibling.head().getRegion().size();
                                        double divProbCur = (divProbT * sizeT + divProbSib * sizeSib) / (sizeT + sizeSib);
                                        logger.debug("successive div @{} ({}) p={} pnext={} -> {}", prev.tail(), t.head(), divProbPrev, divProbCur, divProbPrev >= divProbCur ? "relink" : "merge");
                                        Consumer<Track> remove = tr -> tt.remove(tr.head());
                                        Consumer<Track> add = toAdd -> tt.put(toAdd.head(), toAdd);
                                        if (divProbPrev >= divProbCur) { // re-link
                                            List<Track> nexts = new ArrayList<>(sibling.getNext());
                                            nexts.forEach(sibling::removeNext);
                                            List<Track> prevs = new ArrayList<Track>(2) {{
                                                add(t);
                                                add(sibling);
                                            }};
                                            assigner.assignTracks(prevs, nexts, null, null, editor);
                                            t.simplifyTrack(editor, remove);
                                            sibling.simplifyTrack(editor, remove);
                                        } else { // merge
                                            Track merged = Track.mergeTracks(t, sibling, factory, editor, remove, add);
                                            if (merged != null) {
                                                SegmentedObject mergedO = merged.head();
                                                mergedO.getRegion().setCenter(Medoid.computeMedoid(mergedO.getRegion()));
                                                if (predictCategory.getSelected() && mergedO.getAttribute("Category")==null) setCategory(mergedO, prediction);
                                                mergedO.getRegion().freeMemory();
                                                merged.simplifyTrack(editor, remove); // merged track is now the only next of prev: append it
                                            }
                                        }
                                    } else logger.debug("successive div: tt null for: {} prev: {}", t.head(), prev.tail());
                                }
                            }
                        );
                    }
                }
            }
        }
    }

    private static class TrackAssignerDistnet implements TrackAssigner {
        final int dTol;
        public TrackAssignerDistnet(int dTol) {
            this.dTol = dTol;
        }
        PredictionResults prediction;
        private double getDx(SegmentedObject o, int gap) {
            if (gap >= prediction.dxBW.length ) return Double.NaN; // gap not supported
            return BasicMeasurements.getQuantileValue(o.getRegion(), prediction.dxBW[gap].get(o.getParent()), 0.5)[0];
        }
        private double getDy(SegmentedObject o, int gap) {
            if (gap >= prediction.dyBW.length ) return Double.NaN; // gap not supported
            return BasicMeasurements.getQuantileValue(o.getRegion(), prediction.dyBW[gap].get(o.getParent()), 0.5)[0];
        }
        private double getDz(SegmentedObject o, int gap) {
            if (!prediction.is3D || gap >= prediction.dzBW.length) return Double.NaN;
            return BasicMeasurements.getQuantileValue(o.getRegion(), prediction.dzBW[gap].get(o.getParent()), 0.5)[0];
        }
        private double getDxN(SegmentedObject o, int gap) {
            if (gap >= prediction.dxFW.length ) return Double.NaN; // gap not supported
            return BasicMeasurements.getQuantileValue(o.getRegion(), prediction.dxFW[gap].get(o.getParent()), 0.5)[0];
        }
        private double getDyN(SegmentedObject o, int gap) {
            if (gap >= prediction.dyFW.length ) return Double.NaN; // gap not supported
            return BasicMeasurements.getQuantileValue(o.getRegion(), prediction.dyFW[gap].get(o.getParent()), 0.5)[0];
        }
        private double getDzN(SegmentedObject o, int gap) {
            if (!prediction.is3D || gap >= prediction.dzFW.length) return Double.NaN;
            return BasicMeasurements.getQuantileValue(o.getRegion(), prediction.dzFW[gap].get(o.getParent()), 0.5)[0];
        }
        public void setPrediction(PredictionResults prediction) {
            this.prediction = prediction;
        }

        @Override
        public void assignTracks(Collection<Track> prevTracks, Collection<Track> nextTracks, Collection<Track> otherPrevTracks, Collection<Track> otherNextTracks, TrackLinkEditor editor) {
            if (prevTracks.isEmpty() || nextTracks.isEmpty()) return;
            if (otherNextTracks == null) otherNextTracks = Collections.emptyList();
            if (otherPrevTracks == null) otherPrevTracks = Collections.emptyList();
            TrackAssigner.removeLinks(prevTracks, nextTracks);
            /* // commented to allow gaps
            if (!Utils.objectsAllHaveSameProperty(prevTracks, Track::getLastFrame)) {
                logger.error("Error assigning tracks: {} with {} bbox: {}", prevTracks, nextTracks, BoundingBox.getMergedBoundingBox(Stream.concat(prevTracks.stream().map(t -> t.tail().getBounds()), nextTracks.stream().map(t -> t.head().getBounds()))));
                throw new IllegalArgumentException("prev tracks do not end at same frame");
            }
            if (!Utils.objectsAllHaveSameProperty(nextTracks, Track::getFirstFrame)) {
                logger.error("Error assigning tracks: {} with {} bbox: {}", prevTracks, nextTracks, BoundingBox.getMergedBoundingBox(Stream.concat(prevTracks.stream().map(t -> t.tail().getBounds()), nextTracks.stream().map(t -> t.head().getBounds()))));
                throw new IllegalArgumentException("next tracks do not start at same frame");
            }
            int prevFrame = prevTracks.iterator().next().getLastFrame();
            int nextFrame = nextTracks.iterator().next().getFirstFrame();
            if (prevFrame+1!=nextFrame) {
                logger.error("TrackAssigner: non successive tracks: {} + {}", prevTracks, nextTracks);
                throw new IllegalArgumentException("frame should be successive");
            }
            */
            List<SegmentedObject> prev = prevTracks.stream().map(Track::tail).collect(Collectors.toList());
            List<SegmentedObject> next = nextTracks.stream().map(Track::head).collect(Collectors.toList());
            Set<SegmentedObject> allPrev = otherPrevTracks.stream().map(Track::tail).collect(Collectors.toSet());
            allPrev.addAll(prev);
            Set<SegmentedObject> allNext = otherNextTracks.stream().map(Track::head).collect(Collectors.toSet());
            allNext.addAll(next);
            ObjectGraph<SegmentedObject> graph = new ObjectGraph<>(new GraphObjectMapper.SegmentedObjectMapper(), true);
            Stream.concat(allPrev.stream(), allNext.stream()).forEach(o -> graph.graphObjectMapper.add(o.getRegion(), o));
            Predicate<SegmentedObject> noNext = s -> false;
            Predicate<SegmentedObject> noPrev = s -> false;
            Map<SegmentedObject, Set<Voxel>> contour = new HashMapGetCreate.HashMapGetCreateRedirected<>(o -> o.getRegion().getContour());
            boolean assignNext = prediction.dxFW !=null;
            ToDoubleBiFunction<SegmentedObject, Integer> dzBW = prediction.is3D ? this::getDz : null;
            ToDoubleBiFunction<SegmentedObject, Integer> dzFW = prediction.is3D ? this::getDzN : null;
            assign(next, allPrev, graph, this::getDx, this::getDy, dzBW, 0, contour, true, noPrev, false, false);
            if (assignNext) assign(prev, allNext, graph, this::getDxN, this::getDyN, dzFW, 0, contour, false, noNext, true, false);
            if (dTol>0) {
                assign(next, allPrev, graph, this::getDx, this::getDy, dzBW, dTol, contour, true, noPrev, true, false);
                if (assignNext) assign(prev, allNext, graph, this::getDxN, this::getDyN, dzFW, dTol, contour, false, noNext, true, false);
            }
            Stream.concat(nextTracks.stream(), otherNextTracks.stream()).forEach(n -> {
                List<SegmentedObject> allPrevLinks = graph.getAllPrevious(n.head());
                //logger.debug("next track {}, assigned prev: {}", n, allPrev);
                allPrevLinks.forEach(np -> {
                    Track p = getTrack(prevTracks, np.getTrackHead());
                    if (p != null) {
                        n.addPrevious(p);
                        p.addNext(n);
                    }
                });
            });
            Stream.concat(prevTracks.stream(), otherPrevTracks.stream()).forEach(p -> {
                List<SegmentedObject> allNextLinks = graph.getAllNexts(p.tail());
                //logger.debug("prev track {}, assigned prev: {}", p, allNexts);
                allNextLinks.forEach(pn -> {
                    Track n = getTrack(nextTracks, pn);
                    if (n != null) {
                        n.addPrevious(p);
                        p.addNext(n);
                    }
                });
            });
            List<Track> allPrevTracks = new ArrayList<>(prevTracks);
            allPrevTracks.addAll(otherPrevTracks);
            List<Track> allNextTracks = new ArrayList<>(nextTracks);
            allNextTracks.addAll(otherNextTracks);
            TrackAssigner.setLinks(allPrevTracks, allNextTracks, editor);
        }
    }

    /**
     * @param allFrames all frames of the track of inputImages
     * @return DLResizeAndScale with intensity scaling computed once on the whole track (see {@link DLResizeAndScale#withGlobalScaling(int, BoundingBox, java.util.function.BiFunction)}), so that all batches are scaled identically
     */
    protected DLResizeAndScale getGlobalDlResizeAndScale(boolean frameAware, InputImages inputImages, int[] allFrames) {
        return inputImages.getGlobalScaling(frameAware, () -> getDlResizeAndScale(frameAware).withGlobalScaling(allFrames.length, inputImages.getImageDimensions(allFrames[0]), (inputIdx, frames) -> IntStream.of(frames).mapToObj(f -> inputImages.getImage(allFrames[f], inputIdx))));
    }

    protected DLResizeAndScale getDlResizeAndScale(boolean frameAware) {
        int nchannels = 1 + getAdditionalChannels().length;
        int nlabels = getAdditionalLabels().length;
        if (nlabels == 0 && !frameAware) return dlResizeAndScale;
        else { // add scaling & interpolation for EDM and GCDM for each label
            DLResizeAndScale res = dlResizeAndScale.duplicate().setScaleLogger(dlResizeAndScale.getScaleLogger());
            res.setInputNumber( nchannels + 2 * nlabels + (frameAware?1:0) );
            if (nlabels > 0) {
                int[] labelIdx = IntStream.range(nchannels, nchannels + nlabels * 2).toArray();
                for (int i : labelIdx) res.setScaler(i, null); // no intensity scaling for EDM and GCDM
                if (res.getMode().equals(DLResizeAndScale.MODE.RESAMPLE)) { // set interpolation : identical to 1st channel (EDM & CDM are floating point maps)
                    res.setInterpolationForInput(res.getInputInterpolation(0), labelIdx);
                }
            }
            if (frameAware) {
                int frameInputIdx = nchannels + 2 * nlabels;
                res.setScaler(frameInputIdx, null);
                res.setInterpolationForInput(new InterpolationParameter("", InterpolationParameter.INTERPOLATION.NONE, true), frameInputIdx);
                res.setNoResizing(frameInputIdx);
            }


            return res;
        }
    }

    /// DL prediction
    private class PredictedChannels {
        Image[] edm;
        Image[] gcdm;
        Image[][] dyBW, dyFW;
        Image[][] dxBW, dxFW;
        Image[][] dzBW, dzFW;
        Image[][] multipleLinkFW, multipleLinkBW, noLinkBW, noLinkFW;
        Image[][] catNC;
        boolean next;
        boolean is3D;
        int inputWindow, nGaps;
        PredictedChannels(int inputWindow, boolean next, int nGaps) {
            this.next = next;
            this.inputWindow= inputWindow;
            this.nGaps=nGaps;
        }

        void init(int n) {
            edm = new Image[n];
            gcdm = new Image[n];
            dyBW = new Image[nGaps+1][n];
            dxBW = new Image[nGaps+1][n];
            multipleLinkBW = new Image[nGaps+1][n];
            noLinkBW = new Image[nGaps+1][n];
            dyFW = new Image[nGaps+1][n];
            dxFW = new Image[nGaps+1][n];
            multipleLinkFW = new Image[nGaps+1][n];
            noLinkFW = new Image[nGaps+1][n];
            if (is3D) {
                dzBW = new Image[nGaps+1][n];
                dzFW = new Image[nGaps+1][n];
            }
        }

        void predict(DLEngine engine, InputImages inputImages, int[] allFrames, int[] framesToPredict, int frameInterval, ProgressCallback.SubProgress progress) {
            // detect 3D from input image
            Image firstImage = inputImages.getImage(framesToPredict[0], 0);
            is3D = firstImage != null && firstImage.sizeZ() > 1;
            init(framesToPredict.length);
            boolean frameAware  = engine.getInputNames().length == inputImages.nInputs() + 1;
            double interval = framesToPredict.length;
            int increment = (int)Math.ceil( interval / Math.ceil( interval / batchSize.getIntValue()) );
            for (int i = 0; i < framesToPredict.length; i += increment ) {
                int idxMax = Math.min(i + increment, framesToPredict.length);
                progress.setMessage("DiSTNet2D: predicting frames " + framesToPredict[i] + "-" + framesToPredict[idxMax-1]);
                Image[][][] input = getInputs(inputImages, allFrames, Arrays.copyOfRange(framesToPredict, i, idxMax), inputWindow, next, frameInterval, nGaps, frameAware, faMode.getSelectedEnum());
                logger.debug("input: [{}; {}] / [{}; {}] is3D: {}", framesToPredict[i], framesToPredict[idxMax-1], framesToPredict[0], framesToPredict[framesToPredict.length-1], is3D);
                Image[][][] predictions = getGlobalDlResizeAndScale(frameAware, inputImages, allFrames).predict(engine, progress, idxMax - i, input); // progress incremented by idxMax - i in total. 2D output: 0=edm, 1=gcdm, 2=dy, 3=dx, 4=linkMul, 5=cat ; 3D output: 0=edm, 1=gcdm, 2=dz, 3=dy, 4=dx, 5=linkMul, 6=cat
                appendPrediction(predictions, i);
            }
        }

        void appendPrediction(Image[][][] predictions, int idx) {
            int n = predictions[0].length;
            System.arraycopy(ResizeUtils.getChannel(predictions[0], 0), 0, this.edm, idx, n);
            System.arraycopy(ResizeUtils.getChannel(predictions[1], 0), 0, this.gcdm, idx, n);
            for (int i = idx; i<idx+n; ++i) ImageOperations.applyFunction(this.gcdm[i], c -> c<0 ? 0 : c, true);
            // output indices shift when 3D: dz is inserted at index 2
            int dzOutputIdx = 2; // only used when is3D
            int dyOutputIdx = is3D ? 3 : 2;
            int dxOutputIdx = is3D ? 4 : 3;
            int linkMulOutputIdx = is3D ? 5 : 4;
            int catOutputIdx = is3D ? 6 : 5;
            if (predictCategory.getSelected()) {
                if (catNC == null) catNC = new Image[edm.length][predictions[catOutputIdx][0].length - 1];
                for (int i = 0; i<n; ++i) {
                    for (int c = 0; c < catNC[0].length; ++c) catNC[i+idx][c] = predictions[catOutputIdx][i][c];
                }
            }
            int totalFramePairs = predictions[dyOutputIdx][0].length / 2;
            //logger.debug("total frame pairs: {}", totalFramePairs);
            if (nGaps >= totalFramePairs) throw new RuntimeException("Model predicts only "+(totalFramePairs - 1)+" gaps");
            for (int i = 0; i <= nGaps; ++i) {
                System.arraycopy(ResizeUtils.getChannel(predictions[dyOutputIdx], i), 0, this.dyBW[i], idx, n);
                System.arraycopy(ResizeUtils.getChannel(predictions[dxOutputIdx], i), 0, this.dxBW[i], idx, n);
                System.arraycopy(ResizeUtils.getChannel(predictions[dyOutputIdx], i+totalFramePairs), 0, this.dyFW[i], idx, n);
                System.arraycopy(ResizeUtils.getChannel(predictions[dxOutputIdx], i+totalFramePairs), 0, this.dxFW[i], idx, n);

                if (is3D) {
                    System.arraycopy(ResizeUtils.getChannel(predictions[dzOutputIdx], i), 0, this.dzBW[i], idx, n);
                    System.arraycopy(ResizeUtils.getChannel(predictions[dzOutputIdx], i+totalFramePairs), 0, this.dzFW[i], idx, n);
                }

                System.arraycopy(ResizeUtils.getChannel(predictions[linkMulOutputIdx], i * 3 + 1), 0, this.multipleLinkBW[i], idx, n);
                System.arraycopy(ResizeUtils.getChannel(predictions[linkMulOutputIdx], i * 3 + 2), 0, this.noLinkBW[i], idx, n);
                System.arraycopy(ResizeUtils.getChannel(predictions[linkMulOutputIdx], i * 3 + 1 + totalFramePairs * 3), 0, this.multipleLinkFW[i], idx, n);
                System.arraycopy(ResizeUtils.getChannel(predictions[linkMulOutputIdx], i * 3 + 2 + totalFramePairs * 3), 0, this.noLinkFW[i], idx, n);
            }
        }
    }

    private PredictionResults predict(InputImages inputImages, int[] sortedFrames, List<SegmentedObject> parentTrack, PredictionResults previousPredictions, Offset offset) {
        return predict(inputImages, sortedFrames, parentTrack, previousPredictions, offset, ProgressCallback.SubProgress.NO_OP);
    }

    /**
     * @param progress incremented by the number of predicted frames after each batch
     */
    private PredictionResults predict(InputImages inputImages, int[] sortedFrames, List<SegmentedObject> parentTrack, PredictionResults previousPredictions, Offset offset, ProgressCallback.SubProgress progress) {
        long t0 = System.currentTimeMillis();
        DLEngine engine = dlEngine.instantiatePlugin();
        engine.init();
        // check if legacy version: if true, all FW maps are predicted on previous object (before August 2025)
        String[] outputNames = engine.getOutputNames();
        boolean legacyVersion = outputNames != null && !outputNames[4].toLowerCase().equals("output04_linkmultiplicity");
        if (legacyVersion) logger.debug("disnet model = legacy version");
        long t1 = System.currentTimeMillis();
        logger.info("engine instantiated in {}ms, class: {}", t1 - t0, engine.getClass());
        long t2 = System.currentTimeMillis();
        boolean firstSegment = parentTrack.get(0).getFrame() == sortedFrames[0];
        boolean lastSegment = parentTrack.get(parentTrack.size()-1).getFrame() == sortedFrames[sortedFrames.length-1];
        PredictedChannels pred = new PredictedChannels(this.inputWindow.getIntValue(), this.next.getSelected(), this.nGaps.getIntValue());
        pred.predict(engine, inputImages, sortedFrames, parentTrack.stream().mapToInt(SegmentedObject::getFrame).toArray(), frameSubsampling.getIntValue(), progress);
        long t3 = System.currentTimeMillis();
        logger.info("{} predictions made in {}s", parentTrack.size(), Utils.format((t3 - t2)/1000d, 5));

        // resampling
        boolean is3D = pred.is3D;
        Consumer<Map.Entry<SegmentedObject, Image>> resample, resampleDX, resampleDY, resampleDZ;
        Consumer<Map.Entry<SegmentedObject, Image[]>> resampleCat;
        if (dlResizeAndScale.getMode().equals(DLResizeAndScale.MODE.RESAMPLE)) {
            InterpolatorFactory linInterp = new NLinearInterpolatorFactory();
            if (is3D) {
                resample = e -> e.setValue(Resize.resample(e.getValue(), linInterp, e.getKey().getBounds().sizeX(), e.getKey().getBounds().sizeY(), e.getKey().getBounds().sizeZ()));
                resampleCat = e -> e.setValue(Arrays.stream(e.getValue()).map(im -> Resize.resample(im, linInterp, e.getKey().getBounds().sizeX(), e.getKey().getBounds().sizeY(), e.getKey().getBounds().sizeZ())).toArray(Image[]::new));
            } else {
                resample = e -> e.setValue(Resize.resample(e.getValue(), linInterp, e.getKey().getBounds().sizeX(), e.getKey().getBounds().sizeY()));
                resampleCat = e -> e.setValue(Arrays.stream(e.getValue()).map(im -> Resize.resample(im, linInterp, e.getKey().getBounds().sizeX(), e.getKey().getBounds().sizeY())).toArray(Image[]::new));
            }
            resampleDX = e -> {
                ImageOperations.affineOpMulAdd(e.getValue(), e.getValue(), (double) e.getKey().getBounds().sizeX() / e.getValue().sizeX(), 0);
                resample.accept(e);
            };
            resampleDY = e -> {
                ImageOperations.affineOpMulAdd(e.getValue(), e.getValue(), (double) e.getKey().getBounds().sizeY() / e.getValue().sizeY(), 0);
                resample.accept(e);
            };
            resampleDZ = e -> {
                ImageOperations.affineOpMulAdd(e.getValue(), e.getValue(), (double) e.getKey().getBounds().sizeZ() / e.getValue().sizeZ(), 0);
                resample.accept(e);
            };
        } else {
            resample = e -> {};
            resampleDX = resample;
            resampleDY = resample;
            resampleDZ = resample;
            resampleCat = e -> {};
        }
        // offset & calibration
        Offset off = offset==null ? new SimpleOffset(0, 0, 0) : offset;
        Consumer<Map.Entry<SegmentedObject, Image>> setCalibration = e -> e.getValue().setCalibration(e.getKey().getMaskProperties()).resetOffset().translate(e.getKey().getMaskProperties()).translate(off);
        Consumer<Map.Entry<SegmentedObject, Image[]>> setCalibrationCat = e -> Arrays.stream(e.getValue()).forEach(im -> im.setCalibration(e.getKey().getMaskProperties()).resetOffset().translate(e.getKey().getMaskProperties()).translate(off));
        Function<Image[], Map<SegmentedObject, Image>> getSegMap = imA -> {
            Map<SegmentedObject, Image> res = IntStream.range(0, parentTrack.size()).boxed().collect(Collectors.toMap(parentTrack::get, i -> imA[i]));
            res.entrySet().forEach( e-> {resample.accept(e); setCalibration.accept(e);});
            return res;
        };
        Function<Image[][], Map<SegmentedObject, Image[]>> getCatMap = imA -> {
            Map<SegmentedObject, Image[]> res = IntStream.range(0, parentTrack.size()).boxed().collect(Collectors.toMap(parentTrack::get, i -> imA[i]));
            res.entrySet().forEach( e-> {resampleCat.accept(e); setCalibrationCat.accept(e);});
            return res;
        };
        int start = firstSegment ? 1 : 0;
        BiFunction<Image[], Consumer<Map.Entry<SegmentedObject, Image>>, Map<SegmentedObject, Image>> getBWMap = (imA, resampleFun) -> {
            Map<SegmentedObject, Image> res = IntStream.range(start, parentTrack.size()).boxed().collect(Collectors.toMap(parentTrack::get, i -> imA[i]));
            res.entrySet().forEach( e-> {resampleFun.accept(e); setCalibration.accept(e);});
            return res;
        };
        BiFunction<Image[], Consumer<Map.Entry<SegmentedObject, Image>>, Map<SegmentedObject, Image>> getFWMapLegacy = (imA, resampleFun) -> { // forward predictions are actually computed on previous sample (frame pair is (f-1, f), BW is f -> f-1 and FW is f-1 -> f ) -> assign to previous
            Map<SegmentedObject, Image> res = IntStream.range(0, parentTrack.size()).boxed().filter(i->parentTrack.get(i).getPrevious()!=null).collect(Collectors.toMap(i -> parentTrack.get(i).getPrevious(), i -> imA[i]));
            res.entrySet().forEach( e-> {resampleFun.accept(e); setCalibration.accept(e);});
            return res;
        };
        int end = lastSegment ? parentTrack.size() - 1 : parentTrack.size();
        BiFunction<Image[], Consumer<Map.Entry<SegmentedObject, Image>>, Map<SegmentedObject, Image>> getFWMapNew = (imA, resampleFun) -> {
            Map<SegmentedObject, Image> res = IntStream.range(0, end).boxed().collect(Collectors.toMap(i -> parentTrack.get(i), i -> imA[i]));
            res.entrySet().forEach( e-> {resampleFun.accept(e); setCalibration.accept(e);});
            return res;
        };
        BiFunction<Image[], Consumer<Map.Entry<SegmentedObject, Image>>, Map<SegmentedObject, Image>> getFWMap = legacyVersion ? getFWMapLegacy : getFWMapNew;
        PredictionResults res = (previousPredictions == null ? new PredictionResults(nGaps.getIntValue(), is3D, inputImages.dbim) : previousPredictions)
                .setEdm(getSegMap.apply(pred.edm)).setGCDM(getSegMap.apply(pred.gcdm)).setCat(predictCategory.getSelected() ? getCatMap.apply(pred.catNC) : null);
        for (int g = 0; g<=nGaps.getIntValue(); ++g) {
            res.setDxBW(getBWMap.apply(pred.dxBW[g], resampleDX), g).setDyBW(getBWMap.apply(pred.dyBW[g], resampleDY), g)
            .setMultipleLinkBW(getBWMap.apply(pred.multipleLinkBW[g], resample), g).setNoLinkBW(getBWMap.apply(pred.noLinkBW[g], resample), g)
            .setDxFW(getFWMap.apply(pred.dxFW[g], resampleDX), g).setDyFW(getFWMap.apply(pred.dyFW[g], resampleDX), g)
            .setMultipleLinkFW(getFWMap.apply(pred.multipleLinkFW[g], resample), g).setNoLinkFW(getFWMap.apply(pred.noLinkFW[g], resample), g);
            if (is3D) {
                res.setDzBW(getBWMap.apply(pred.dzBW[g], resampleDZ), g).setDzFW(getFWMap.apply(pred.dzFW[g], resampleDZ), g);
            }
        }
        return res;
    }

    private static void resampleInPlace(Image[] imagesN, InterpolatorFactory interpolation, int[][] imageDimensionsN, boolean skipFirst) {
        int ii = skipFirst ? 1 : 0;
        int delta = skipFirst && imageDimensionsN.length+1 == imagesN.length ? 1 : 0;
        for (int i = ii; i<imagesN.length; ++i) {
            imagesN[i] = Resize.resample(imagesN[i], interpolation, imageDimensionsN[i-delta]);
        }
    }

    static class PredictionResults {
        Map<SegmentedObject, Image> edm, gcdm;
        Map<SegmentedObject, Image[]> cat;
        Map<SegmentedObject, Image> lastCat;
        Map<SegmentedObject, Image>[] dxBW, dxFW, dyBW, dyFW, dzBW, dzFW, multipleLinkBW, multipleLinkFW, noLinkBW, noLinkFW;
        boolean is3D;
        DiskBackedImageManager dbim;
        public PredictionResults(int nGaps, boolean is3D, DiskBackedImageManager dbim) {
            dxBW = new Map[nGaps+1];
            dxFW = new Map[nGaps+1];
            dyBW = new Map[nGaps+1];
            dyFW = new Map[nGaps+1];
            multipleLinkBW = new Map[nGaps+1];
            multipleLinkFW = new Map[nGaps+1];
            noLinkBW = new Map[nGaps+1];
            noLinkFW = new Map[nGaps+1];
            this.is3D = is3D;
            if (is3D) {
                dzBW = new Map[nGaps+1];
                dzFW = new Map[nGaps+1];
            }
            this.dbim=dbim;
        }

        protected void ensureDBI(Map<SegmentedObject, Image> map, UnaryOperator<Image> convertor)       {
            if (dbim==null) {
                for (Map.Entry<SegmentedObject, Image> e : map.entrySet()) {
                    e.setValue(convertor.apply(e.getValue()));
                }
            } else {
                for (Map.Entry<SegmentedObject, Image> e : map.entrySet()) {
                    if (!(e.getValue() instanceof DiskBackedImage))  e.setValue(dbim.createDiskBackedImage(convertor.apply(e.getValue()), false));
                }
            }
        }

        protected void ensureDBIArray(Map<SegmentedObject, Image[]> map, UnaryOperator<Image> convertor)       {
            if (dbim==null) {
                for (Map.Entry<SegmentedObject, Image[]> e : map.entrySet()) {
                    e.setValue(Arrays.stream(e.getValue()).map(a -> convertor.apply(a)).toArray(Image[]::new));
                }
            } else {
                for (Map.Entry<SegmentedObject, Image[]> e : map.entrySet()) {
                    if (!(e.getValue()[0] instanceof DiskBackedImage))
                        e.setValue(Arrays.stream(e.getValue()).map(a -> dbim.createDiskBackedImage(convertor.apply(a), false)).toArray(Image[]::new));
                }
            }
        }

        public PredictionResults setEdm(Map<SegmentedObject, Image> edm) {
            ensureDBI(edm, i -> TypeConverter.toHalfFloat(i, null));
            if (this.edm == null) this.edm = edm;
            else this.edm.putAll(edm);
            return this;
        }

        public PredictionResults setGCDM(Map<SegmentedObject, Image> gcdm) {
            ensureDBI(gcdm, i -> TypeConverter.toHalfFloat(i, null));
            if (this.gcdm == null) this.gcdm = gcdm;
            else this.gcdm.putAll(gcdm);
            return this;
        }

        public PredictionResults setCat(Map<SegmentedObject, Image[]> cat) {
            if (cat != null) {
                ensureDBIArray(cat, i -> TypeConverter.toFloatU8(i, null));
                if (this.cat == null) {
                    this.cat = cat;
                    this.lastCat = new HashMap<>();
                } else this.cat.putAll(cat);
                ToDoubleFunction<double[]> getCatFun = getCatFun();
                for (SegmentedObject p : cat.keySet()) {
                    lastCat.put(p, new ImageFormula(getCatFun, cat.get(p)));
                }
            }
            return this;
        }

        protected ToDoubleFunction<double[]> getCatFun() {
            int nCat = cat.values().iterator().next().length + 1;
            if (nCat == 2) return d -> 1 - d[0]; // single cat image
            else if (nCat == 3) return d -> 1 - d[0] - d[1];
            else return da -> {
                double res = 1;
                for (double d : da) res -= d;
                return res;
            };
        }

        public PredictionResults setDxBW(Map<SegmentedObject, Image> dxBW, int gap) {
            ensureDBI(dxBW, i -> TypeConverter.toFloat8(i, null));
            if (this.dxBW[gap]!=null) this.dxBW[gap].putAll(dxBW);
            else this.dxBW[gap]=dxBW;
            return this;
        }

        public PredictionResults setDyBW(Map<SegmentedObject, Image> dyBW, int gap) {
            ensureDBI(dyBW, i -> TypeConverter.toFloat8(i, null));
            if (this.dyBW[gap]!=null) this.dyBW[gap].putAll(dyBW);
            else this.dyBW[gap]=dyBW;
            return this;
        }

        public PredictionResults setDxFW(Map<SegmentedObject, Image> dxFW, int gap) {
            ensureDBI(dxFW, i -> TypeConverter.toFloat8(i, null));
            if (this.dxFW[gap]!=null) this.dxFW[gap].putAll(dxFW);
            else this.dxFW[gap]=dxFW;
            return this;
        }

        public PredictionResults setDyFW(Map<SegmentedObject, Image> dyFW, int gap) {
            ensureDBI(dyFW, i -> TypeConverter.toFloat8(i, null));
            if (this.dyFW[gap]!=null) this.dyFW[gap].putAll(dyFW);
            else this.dyFW[gap]=dyFW;
            return this;
        }

        public PredictionResults setDzBW(Map<SegmentedObject, Image> dzBW, int gap) {
            ensureDBI(dzBW, i -> TypeConverter.toFloat8(i, null));
            if (this.dzBW[gap]!=null) this.dzBW[gap].putAll(dzBW);
            else this.dzBW[gap]=dzBW;
            return this;
        }

        public PredictionResults setDzFW(Map<SegmentedObject, Image> dzFW, int gap) {
            ensureDBI(dzFW, i -> TypeConverter.toFloat8(i, null));
            if (this.dzFW[gap]!=null) this.dzFW[gap].putAll(dzFW);
            else this.dzFW[gap]=dzFW;
            return this;
        }

        public PredictionResults setMultipleLinkFW(Map<SegmentedObject, Image> multipleLinkFW, int gap) {
            ensureDBI(multipleLinkFW, i -> TypeConverter.toFloatU8(i, null));
            if (this.multipleLinkFW[gap]!=null) this.multipleLinkFW[gap].putAll(multipleLinkFW);
            else this.multipleLinkFW[gap]=multipleLinkFW;
            return this;
        }

        public PredictionResults setMultipleLinkBW(Map<SegmentedObject, Image> multipleLinkBW, int gap) {
            ensureDBI(multipleLinkBW, i -> TypeConverter.toFloatU8(i, null));
            if (this.multipleLinkBW[gap]!=null) this.multipleLinkBW[gap].putAll(multipleLinkBW);
            else this.multipleLinkBW[gap]=multipleLinkBW;
            return this;
        }

        public PredictionResults setNoLinkBW(Map<SegmentedObject, Image> noLinkBW, int gap) {
            ensureDBI(noLinkBW, i -> TypeConverter.toFloatU8(i, null));
            if (this.noLinkBW[gap]!=null) this.noLinkBW[gap].putAll(noLinkBW);
            else this.noLinkBW[gap]=noLinkBW;
            return this;
        }

        public PredictionResults setNoLinkFW(Map<SegmentedObject, Image> noLinkFW, int gap) {
            ensureDBI(noLinkFW, i -> TypeConverter.toFloatU8(i, null));
            if (this.noLinkFW[gap]!=null) this.noLinkFW[gap].putAll(noLinkFW);
            else this.noLinkFW[gap]=noLinkFW;
            return this;
        }

        public double[] getCategoryProba(SegmentedObject o) {
            Image[] cat = this.cat.get(o.getParent());
            double[] res = new double[cat.length + 1];
            for (int i = 0; i<cat.length; ++i) res[i] = BasicMeasurements.getQuantileValue(o.getRegion(), cat[i], 0.5)[0];
            res[cat.length] = BasicMeasurements.getQuantileValue(o.getRegion(), lastCat.get(o.getParent()), 0.5)[0];
            return res;
        }
    }

    private static SegmentedObjectFactory getFactory(int objectClassIdx) {
        try {
            Constructor<SegmentedObjectFactory> constructor = SegmentedObjectFactory.class.getDeclaredConstructor(int.class);
            constructor.setAccessible(true);
            return constructor.newInstance(objectClassIdx);
        } catch (InstantiationException | IllegalAccessException | NoSuchMethodException | InvocationTargetException e) {
            throw new RuntimeException("Could not create track link editor", e);
        }
    }

}
