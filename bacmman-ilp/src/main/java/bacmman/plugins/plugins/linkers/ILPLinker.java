package bacmman.plugins.plugins.linkers;

import bacmman.configuration.parameters.*;
import bacmman.data_structure.GraphObject;
import bacmman.plugins.Hint;
import bacmman.plugins.Linker;
import bacmman.plugins.MultiThreaded;
import bacmman.processing.linking.CandidateGraph;
import bacmman.processing.linking.LinkingProblem;
import bacmman.processing.linking.ObjectSelection;
import bacmman.processing.linking.TrackLengthDistribution;
import bacmman.processing.linking.TrackLengthParameter;
import bacmman.processing.linking.ilp.ILPCosts;
import bacmman.processing.linking.ilp.AbstractLinkingSolver;
import bacmman.processing.linking.ilp.ColumnGenerationSolver;
import bacmman.processing.linking.ilp.ILPSolver;
import bacmman.processing.linking.ilp.Tiling;
import bacmman.processing.matching.ObjectGraph;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import bacmman.processing.linking.BorderInfo;

import java.util.*;

/**
 * {@link Linker} that selects links and objects of the whole graph at once, by minimizing a global cost with integer linear programming (OR-Tools CP-SAT).
 */
public class ILPLinker implements Linker, Hint, MultiThreaded, bacmman.plugins.QualityCalibrated, bacmman.plugins.Optimizable {
    public final static Logger logger = LoggerFactory.getLogger(ILPLinker.class);
    static final String UNIT = "<br />Unit: cost of a link at the distance scale (see <em>Distance Cost</em>)";
    static final String DUNIT = "<br />Unit: distance unit of the tracker that uses this linker";
    static final String TRACK_DEF = "<br />A track is a sequence of linked objects without division (split) or fusion (merge), gaps allowed; its length is counted in frames, gaps included. A track ends at a split or merge, and a new one starts after it";

    // ---------- linking ----------
    BoundedNumberParameter distanceScale = new BoundedNumberParameter("Distance Scale", 3, 0.2, 0.001, null).setEmphasized(true).setHint("Typical distance an object moves between two successive frames (e.g. 0.2 µm for spots in bacteria). All the other distances of this linker are multiples of it, so it is the main parameter to adapt to new data: increase it if objects move more (e.g. lower acquisition frequency).<br />Technical: e.g. the median displacement of true links between successive frames (0.19 µm for spots in bacteria of the curated datasets). Unit of the distances of this linker: the maximal distances and the gap distance penalty are multiples of it, and a link at distance d costs <em>Distance Cost</em> × (d / scale)²; link models of the tracker (see <em>Link Model</em>) also use distances in units of the scale, so that a model fitted on other data follows the scale. A single value that can be measured or optimized" + DUNIT);
    BoundedNumberParameter maxDistance = new BoundedNumberParameter("Max. Distance", 2, 2, 0, null).setEmphasized(true).setHint("Largest distance between objects of successive frames that can be linked, in multiples of the <em>Distance Scale</em>. Larger values allow faster motion but give more possible (wrong) links and slow down the linking.<br />Technical: candidate links beyond this distance are not considered");
    BoundedNumberParameter distanceWeight = new BoundedNumberParameter("Distance Cost", 3, 0.23, 0, null).setEmphasized(true).setHint("Penalty of a link for the distance traveled: higher values favor short links, and make a track end and a new one start rather than a long link.<br />Technical: cost of a link at the distance scale: a link at distance d costs this value × (d / scale)². It is the unit of all other costs");
    BoundedNumberParameter startCost = new BoundedNumberParameter("Track Start Cost", 3, 0.55, 0, null).setEmphasized(true).setHint("Penalty for starting a new track (an object with no previous object). Higher values: fewer, longer tracks (objects are linked even at larger distances); lower values: more fragmented tracks.<br />Technical: not applied to objects whose parent has no previous object (see the tracker). A link is preferred to a track end followed by a track start if its cost is lower than the sum of the start and end costs: with the default values (0.55 + 0.55), links up to the maximal distance are accepted" + UNIT);
    BoundedNumberParameter endCost = new BoundedNumberParameter("Track End Cost", 3, 0.55, 0, null).setEmphasized(true).setHint("Penalty for ending a track (an object with no next object). Higher values: fewer, longer tracks; lower values: more fragmented tracks.<br />Technical: not applied to objects whose parent has no next object" + UNIT);
    BoundedNumberParameter probabilityWeight = new BoundedNumberParameter("Event Probability Weight", 3, 1, 0, null).setHint("Only used when the tracker predicts how likely each object is to have no link, one link or several links (e.g. a neural network): importance of these predictions compared to the other costs. Higher values: the links follow the predictions more closely.<br />Technical: each event (no link, one link, several links, before and after each object) costs this value × -log(probability)" + UNIT);
    // gaps
    BooleanParameter allowGaps = new BooleanParameter("Allow Gaps", true).setHint("If set, an object can be linked to an object several frames later, e.g. when it was not detected in some frames (track with a gap).");
    BoundedNumberParameter maxGap = new BoundedNumberParameter("Maximum Frame Gap", 0, 1, 1, null).setEmphasized(true).setHint("Maximal number of consecutive frames in which an object can be missing while still being linked across the gap. Larger values bridge longer detection failures but give more possible (wrong) links");
    BoundedNumberParameter maxDistanceGap = new BoundedNumberParameter("Max. Gap Distance", 2, 3.75, 0, null).setEmphasized(true).setHint("Largest distance of links across missing frames, in multiples of the <em>Distance Scale</em>. Should be larger than <em>Max. Distance</em>, as objects move more over several frames.<br />Technical: compared to the distance plus the gap distance penalty");
    BoundedNumberParameter gapPenalty = new BoundedNumberParameter("Gap Distance Penalty", 3, 0.75, 0, null).setHint("Extra distance added for each missing frame, in multiples of the <em>Distance Scale</em>: higher values favor links between successive frames over links across gaps.<br />Technical: added to the distance of the link, which is compared to <em>Max. Gap Distance</em> and used by the distance cost. With a link model, the number of missing frames is a feature of the model: set it to 0");
    BoundedNumberParameter gapCost = new BoundedNumberParameter("Gap Cost", 3, 0.1, 0, null).setHint("Penalty for each missing frame of a link across a gap. Increase it to favor links between successive frames" + UNIT);
    ConditionalParameter<Boolean> gapCond = new ConditionalParameter<>(allowGaps).setActionParameters(true, maxGap, maxDistanceGap, gapPenalty, gapCost);
    // splits
    BooleanParameter allowSplitting = new BooleanParameter("Allow Splits", false).setHint("If set, an object can be linked to several objects of the next frame, e.g. a dividing cell linked to its two daughters");
    BoundedNumberParameter splitDistance = new BoundedNumberParameter("Split Distance", 2, 0, 0, null).setHint("Largest distance between a dividing object and its daughters, in multiples of the <em>Distance Scale</em>, when daughters can be further away than the usual motion. 0: same as <em>Max. Distance</em>.<br />Technical: pairs between the maximal distance and this distance can only be links of a split");
    BoundedNumberParameter splitCost = new BoundedNumberParameter("Split Cost", 3, 1, 0, null).setHint("Penalty of a split. Higher values: fewer splits" + UNIT);
    BoundedNumberParameter maxChildren = new BoundedNumberParameter("Max. Children", 0, 2, 2, 10).setHint("Maximal number of objects linked to a splitting object (e.g. 2 for cell divisions)");
    BoundedNumberParameter extraChildCost = new BoundedNumberParameter("Extra Child Cost", 3, 1, 0, null).setHint("Penalty of each child beyond 2 (e.g. to penalize divisions into 3 daughters)" + UNIT);
    ConditionalParameter<Boolean> splitCond = new ConditionalParameter<>(allowSplitting).setActionParameters(true, splitDistance, splitCost, maxChildren, extraChildCost);
    // merges
    BooleanParameter allowMerging = new BooleanParameter("Allow Merges", false).setHint("If set, several objects can be linked to the same object of the next frame, e.g. two objects that fuse, or that are not separated by the segmentation in the next frame");
    BoundedNumberParameter mergeDistance = new BoundedNumberParameter("Merge Distance", 2, 0, 0, null).setHint("Largest distance between merging objects and the merged object, in multiples of the <em>Distance Scale</em>. 0: same as <em>Max. Distance</em>.<br />Technical: pairs between the maximal distance and this distance can only be links of a merge");
    BoundedNumberParameter mergeCost = new BoundedNumberParameter("Merge Cost", 3, 1, 0, null).setHint("Penalty of a merge. Higher values: fewer merges" + UNIT);
    BoundedNumberParameter maxParents = new BoundedNumberParameter("Max. Parents", 0, 2, 2, 10).setHint("Maximal number of objects linked to a merged object");
    BoundedNumberParameter extraParentCost = new BoundedNumberParameter("Extra Parent Cost", 3, 1, 0, null).setHint("Penalty of each parent beyond 2" + UNIT);
    ConditionalParameter<Boolean> mergeCond = new ConditionalParameter<>(allowMerging).setActionParameters(true, mergeDistance, mergeCost, maxParents, extraParentCost);

    // ---------- object selection ----------
    BoundedNumberParameter selectionReward = new BoundedNumberParameter("Selection Reward", 3, 1.2, 0, null).setHint("Benefit of keeping a reliable object, i.e. whose score equals the reliability threshold (<em>Reliable Quality</em> or <em>Reliable Probability</em>). Higher values: more objects kept.<br />Technical: an isolated object (track of one object) is kept if its reward is larger than the sum of the track start and end costs: with the default values, isolated objects are kept if their score is at least the reliability threshold" + UNIT);
    BoundedNumberParameter scoreWeight = new BoundedNumberParameter("Score Weight", 3, 1, 0, null).setHint("How much the benefit of keeping an object increases with its score. Higher values: the decision depends more on the score of each object, less on how well it fits in a track.<br />Technical: additional reward per unit of score (quality or log-odds) above the reliability threshold (penalty below)" + UNIT + " per unit of score");
    EnumChoiceParameter<ILPCosts.ObjectReward> objectReward = new EnumChoiceParameter<>("Object Reward", ILPCosts.ObjectReward.values(), ILPCosts.ObjectReward.SCORE).setHint("How the benefit of keeping an object depends on its score: an object is kept if its benefit outweighs the costs of the links and tracks it needs.<ul>" +
            "<li>SCORE: grows linearly with the score, from the reliability threshold: <em>Selection Reward</em> + <em>Score Weight</em> × (score - threshold). Simple, works with any score</li>" +
            "<li>LOG_ODDS: grows with the log-odds that the object is true: <em>Object Reward Weight</em> × (log-odds + log(<em>Missed Object Cost Ratio</em>)), limited by <em>Max. Probability</em></li>" +
            "<li>PROBABILITY: the expected decrease of the number of errors when the object is kept: <em>Object Reward Weight</em> × ((1 + <em>Missed Object Cost Ratio</em>) × P(true) - 1) (a kept false object costs 1, a missed true object costs the ratio). Bounded: very bright or very faint objects do not dominate their tracks</li>" +
            "<li>LEARNED: <em>Object Reward Weight</em> × log-odds + <em>Object Reward Bias</em>, set by structured learning of the costs on curated data</li></ul>" +
            "LOG_ODDS, PROBABILITY and LEARNED need the probability that an object is true: given by the model with <em>Object Score</em> PROBABILITY_MODEL; with a quality, it is computed from the quality with <em>Reliable Quality</em> (probability 0.5) and <em>Quality Slope</em>, which can be estimated on curated data (Parameter Tuning tab)");
    BoundedNumberParameter missedObjectCostRatio = new BoundedNumberParameter("Missed Object Cost Ratio", 3, 1, 0.001, null).setHint("How much worse it is to miss a true object than to keep a false one. Higher values keep more uncertain objects.<br />Technical: an isolated object is kept if P(true) &gt; 1 / (1 + ratio), e.g. 0.5 for a ratio of 1, 0.09 for a ratio of 10 (Cell Tracking Challenge weights)");
    BoundedNumberParameter contextBonus = new BoundedNumberParameter("Context Bonus", 3, 0, 0, null).setHint("Extra confidence for an object that lies between two reliable objects it can be linked to (previous and next frame): a faint object inside a track is much more likely true than an isolated faint object. 0: no bonus.<br />Technical: log-odds added to such objects (e.g. ≈ 2.5 on curated spots, i.e. 12 times more likely)");
    BoundedNumberParameter logOddsWeight = new BoundedNumberParameter("Object Reward Weight", 3, 1, 0, null).setHint("Importance of the object probabilities compared to the costs of links and tracks. Higher values: the selection depends more on the probability of each object, less on how well it fits in a track" + UNIT);
    BoundedNumberParameter maxProbability = new BoundedNumberParameter("Max. Probability", 4, 0.993, 0.51, 0.9999).setHint("Limit of the influence of very bright or very faint objects, so that they do not dominate their tracks: objects more likely than this count as if they had this probability (and objects less likely than 1 - this value as if they had 1 - this value).<br />Technical: log-odds are clipped to ± log(p / (1 - p)) (0.993: ± 5)");
    BoundedNumberParameter objectBias = new BoundedNumberParameter("Object Reward Bias", 4, 0, null, null).setHint("Benefit of keeping any object, whatever its probability: positive values keep more objects.<br />Technical: LEARNED object reward: Object Reward Weight × log-odds + this value; set by structured learning of the costs" + UNIT);
    ConditionalParameter<ILPCosts.ObjectReward> objectRewardCond = new ConditionalParameter<>(objectReward)
            .setActionParameters(ILPCosts.ObjectReward.SCORE, selectionReward, scoreWeight)
            .setActionParameters(ILPCosts.ObjectReward.LOG_ODDS, logOddsWeight, missedObjectCostRatio, maxProbability, contextBonus)
            .setActionParameters(ILPCosts.ObjectReward.PROBABILITY, logOddsWeight, missedObjectCostRatio, contextBonus)
            .setActionParameters(ILPCosts.ObjectReward.LEARNED, logOddsWeight, objectBias, maxProbability, contextBonus);
    // selection rules
    BoundedNumberParameter minHQObjects = new BoundedNumberParameter("Min. Reliable Objects", 0, 0, 0, null).setHint("Each track must contain at least this number of reliable objects (score at least <em>Reliable Quality</em>, or probability at least <em>Reliable Probability</em>): tracks made only of uncertain objects are removed. 0: no rule" + TRACK_DEF);
    BooleanParameter useMinMeanQuality = new BooleanParameter("Min. Mean Quality", false).setHint("If set, the mean score (quality or log-odds) of the objects of each track must be at least the given value: tracks of mostly uncertain objects are removed" + TRACK_DEF);
    BoundedNumberParameter minMeanQuality = new BoundedNumberParameter("Value", 3, 0, null, null);
    ConditionalParameter<Boolean> minMeanQualityCond = new ConditionalParameter<>(useMinMeanQuality).setActionParameters(true, minMeanQuality);
    BooleanParameter forbidLQGapExtremities = new BooleanParameter("No Uncertain Extremity with Gap", false).setHint("If set, a track cannot start with an uncertain object followed by a gap, nor end with a gap followed by an uncertain object: such objects are often false detections" + TRACK_DEF);
    final ObjectSelection selection = new ObjectSelection(true, true, Collections.singletonList(objectRewardCond), Arrays.asList(minHQObjects, minMeanQualityCond, forbidLQGapExtremities));

    GroupParameter linkingParameters = new GroupParameter("Linking", distanceScale, maxDistance, distanceWeight, startCost, endCost, selection.getLinkModelParameter(), probabilityWeight, gapCond, splitCond, mergeCond).setEmphasized(true).setHint("Which objects can be linked and the costs of the links: the linker chooses the links (and the tracks) of lowest total cost. Distances are multiples of the <em>Distance Scale</em>");

    // ---------- track length ----------
    BooleanParameter trackLength = new BooleanParameter("Track Length", false).setHint("If set, constraints and costs on the length of the tracks (e.g. remove short tracks, split tracks that are much longer than expected)" + TRACK_DEF);
    BoundedNumberParameter minTrackLength = new BoundedNumberParameter("Min. Track Length", 0, 0, 0, null).setHint("Tracks shorter than this (frames) are not allowed: their objects are discarded (only when objects are selected, see <em>Object Selection</em>). 0: no limit.<br />Technical: not applied to tracks that start at a start border or end at an end border (objects may exist before / after, see <em>Length Borders</em>)" + TRACK_DEF);
    BoundedNumberParameter maxTrackLength = new BoundedNumberParameter("Max. Track Length", 0, 0, 0, null).setHint("Tracks longer than this (frames) are not allowed: they are split. 0: no limit. Applied to all tracks" + TRACK_DEF);
    final TrackLengthParameter expectedLength = new TrackLengthParameter();
    public enum LENGTH_BORDER {NONE, PARENT, SEGMENTATION_PARENT, OBJECT_CLASS}
    EnumChoiceParameter<LENGTH_BORDER> lengthBorder = new EnumChoiceParameter<>("Length Borders", LENGTH_BORDER.values(), LENGTH_BORDER.PARENT).setHint("Where tracks may be cut by the limits of the observation, so that they are not penalized for being too short: a track that starts at a start border (or ends at an end border) may have started before (or end after) what is observed. They are still penalized for being too long.<ul><li>NONE: no border: all tracks are treated the same way</li><li>PARENT: first and last frames of the parent track (e.g. the movie)</li><li>SEGMENTATION_PARENT: also where the segmentation parent of the objects (e.g. the cell that contains them) starts or ends: an object whose cell has no previous cell (start), or no next cell (end)</li><li>OBJECT_CLASS: same with the objects of a chosen class that contain the objects (e.g. bacteria for spots)</li></ul>Technical: divisions are not borders (a dividing cell has next cells). The container of an object is its parent of this class, or, for a class that is not a parent class, the object of this class that overlaps it the most (or the closest one)");
    ObjectClassParameter borderObjectClass = new ObjectClassParameter("Border Object Class", -1, false, false).setHint("Object class whose objects define the borders (e.g. bacteria for spots inside bacteria)");
    ConditionalParameter<LENGTH_BORDER> lengthBorderCond = new ConditionalParameter<>(lengthBorder).setActionParameters(LENGTH_BORDER.OBJECT_CLASS, borderObjectClass);
    ConditionalParameter<Boolean> trackLengthCond = new ConditionalParameter<>(trackLength).setActionParameters(true, minTrackLength, maxTrackLength, expectedLength, lengthBorderCond);

    @Override
    public <S extends GraphObject<S>> void configure(LinkingProblem<S> problem) {
        double u = problem.getDistanceUnit() * distanceScale.getDoubleValue();
        boolean gaps = allowGaps.getSelected();
        problem.setDistanceScale(u)
                .setMaxDistance(maxDistance.getDoubleValue() * u)
                .setGaps(gaps ? maxGap.getIntValue() : 0, gaps ? maxDistanceGap.getDoubleValue() * u : 0)
                .setGapDistancePenalty(gaps ? gapPenalty.getDoubleValue() * u : 0)
                .setSplitAndMerge(allowSplitting.getSelected(), allowMerging.getSelected())
                .setSplitDistance(splitDistance.getDoubleValue() > 0 ? splitDistance.getDoubleValue() * u : Double.NaN)
                .setMergeDistance(mergeDistance.getDoubleValue() > 0 ? mergeDistance.getDoubleValue() * u : Double.NaN);
        if (selection.selectsObjects()) problem.setQualityThreshold(selection.getScoreThreshold());
        problem.setTrackLengthBorderInfo(trackLengthBorders(problem));
    }

    /** @return borders of the track-length terms (see <em>Length Borders</em>), evaluated lazily: objects may be added after the configuration */
    <S extends GraphObject<S>> BorderInfo<S> trackLengthBorders(LinkingProblem<S> problem) {
        BorderInfo<S> frames = new BorderInfo<S>() {
            @Override public boolean isStartBorder(S object) {return problem.getBorderInfo().isStartBorder(object);}
            @Override public boolean isEndBorder(S object) {return problem.getBorderInfo().isEndBorder(object);}
        };
        switch (lengthBorder.getSelectedEnum()) {
            case NONE: return BorderInfo.none();
            case SEGMENTATION_PARENT: { // object class of the segmentation parent: from the first object
                java.util.function.Function<S, bacmman.data_structure.SegmentedObject> so = problem.getSegmentedObjects();
                List<BorderInfo<S>> container = new ArrayList<>(1);
                BorderInfo<S> seg = new BorderInfo<S>() {
                    synchronized BorderInfo<S> get(S s) {
                        if (container.isEmpty()) {
                            bacmman.data_structure.SegmentedObject o = so.apply(s);
                            if (o == null || o.getExperimentStructure() == null) return null;
                            container.add(BorderInfo.containerObjectClass(so, o.getExperimentStructure().getSegmentationParentObjectClassIdx(o.getStructureIdx())));
                        }
                        return container.get(0);
                    }
                    @Override public boolean isStartBorder(S object) {
                        BorderInfo<S> b = get(object);
                        return b != null && b.isStartBorder(object);
                    }
                    @Override public boolean isEndBorder(S object) {
                        BorderInfo<S> b = get(object);
                        return b != null && b.isEndBorder(object);
                    }
                };
                return BorderInfo.or(frames, seg);
            }
            case OBJECT_CLASS: {
                int idx = borderObjectClass.getSelectedClassIdx();
                if (idx < 0) return frames;
                return BorderInfo.or(frames, BorderInfo.containerObjectClass(problem.getSegmentedObjects(), idx));
            }
            case PARENT:
            default: return frames;
        }
    }

    BoundedNumberParameter timeLimit =new BoundedNumberParameter("Time Limit", 1, 0, 0, null).setHint("Maximal solving time per connected group of objects, in seconds. 0: no limit. When reached, the best solution found so far is used");
    BoundedNumberParameter relativeGap = new BoundedNumberParameter("Relative Gap", 5, 0, 0, 1).setHint("The solver stops when the cost of the best solution found is within this fraction of the optimal cost (e.g. 0.001). 0: optimal solution");
    public enum METHOD {COMPACT, COLUMN_GENERATION}
    EnumChoiceParameter<METHOD> method = new EnumChoiceParameter<>("Method", METHOD.values(), METHOD.COMPACT).setHint("How the global problem is solved<ul><li>COMPACT: one variable per object and per candidate link, solved exactly with CP-SAT. Fast without track-level terms (track length, track quality rules). With track-level terms it is exact but becomes very slow when tracks can exchange links</li><li>COLUMN_GENERATION: one variable per track (sequence of linked objects without split or merge), whose cost includes the track-level terms. Tracks are generated by a shortest-path search guided by the linear relaxation, then the best combination of generated tracks is selected with CP-SAT. Recommended with track-level terms. Heuristic: tracks that are not generated cannot be selected; the gap to the linear lower bound is reported in the log</li></ul>");
    BoundedNumberParameter maxRounds = new BoundedNumberParameter("Max. Rounds", 0, 200, 1, null).setHint("Maximal number of rounds of track generation per connected group of objects");
    ConditionalParameter<METHOD> methodCond = new ConditionalParameter<>(method).setActionParameters(METHOD.COLUMN_GENERATION, maxRounds);
    // tiling
    EnumChoiceParameter<Tiling.MODE> tilingMode = new EnumChoiceParameter<>("Tiling", Tiling.MODE.values(), Tiling.MODE.NONE).setHint("Optional decomposition of very large groups of connected objects into spatio-temporal tiles, solved one after the other (tiles that do not interact in parallel). Each tile is solved with a margin around it, in which the decisions of the tiles already solved are fixed; only the decisions in the core of the tile are kept. Not globally optimal: differences with the whole-problem solution occur near the borders of the tiles. Use it when a group is too large (memory, time), e.g. dense movies with many frames and a large linking distance. Requires object positions for spatial tiles (otherwise only time is cut)<ul><li>NONE: each connected group is solved as a whole (exact)</li><li>AUTOMATIC: groups with more candidate links than the target are tiled; margins are derived from the longest candidate link and the track-level terms; the axis (space or time) with the lowest overhead is cut until tiles are below the target</li><li>MANUAL: tile sizes and margins are given</li></ul>");
    BoundedNumberParameter tilingTarget = new BoundedNumberParameter("Target Links", 0, 0, 0, null).setHint("Target number of candidate links per tile (core and margin), for one candidate link per object; it is divided by the number of candidate links per object. 0: default (" + Tiling.DEFAULT_TARGET_LINKS + ")");
    BoundedNumberParameter tilingMarginFactor = new BoundedNumberParameter("Margin Factor", 1, 2, 1, null).setHint("Spatial margin = this factor × longest candidate link; temporal margin = this factor × longest frame difference of a link (at least the typical track length with track-length terms)");
    BooleanParameter tilingSelfCheck = new BooleanParameter("Self-Check", false).setHint("Solves one tile with a doubled margin and compares its core decisions; if they differ, margins are enlarged (at most twice)");
    BoundedNumberParameter tileSize = new BoundedNumberParameter("Tile Size", 1, 0, 0, null).setHint("Spatial size of the core of a tile (position units, e.g. pixels). 0: no spatial cut");
    BoundedNumberParameter tileFrames = new BoundedNumberParameter("Tile Frames", 0, 0, 0, null).setHint("Number of frames of the core of a tile. 0: no temporal cut");
    BoundedNumberParameter spatialMargin = new BoundedNumberParameter("Spatial Margin", 1, 0, 0, null).setHint("Spatial margin around the core of a tile (position units). 0: automatic (margin factor × longest candidate link). It is at least the longest candidate link");
    BoundedNumberParameter temporalMargin = new BoundedNumberParameter("Temporal Margin", 0, 0, 0, null).setHint("Temporal margin around the core of a tile (frames). 0: automatic. It is at least the longest frame difference of a link");
    ConditionalParameter<Tiling.MODE> tilingCond = new ConditionalParameter<>(tilingMode)
            .setActionParameters(Tiling.MODE.AUTOMATIC, tilingTarget, tilingMarginFactor, tilingSelfCheck)
            .setActionParameters(Tiling.MODE.MANUAL, tileSize, tileFrames, spatialMargin, temporalMargin, tilingMarginFactor);
    GroupParameter solverParameters = new GroupParameter("Solver", methodCond, timeLimit, relativeGap, tilingCond).setHint("Parameters of the integer programming solver (OR-Tools CP-SAT)");
    int numThreads = 1;

    public ILPLinker() {}

    public ILPLinker(ILPCosts costs) {
        setCosts(costs);
    }

    public ILPLinker setCosts(ILPCosts c) {
        distanceWeight.setValue(c.distanceWeight);
        gapCost.setValue(c.gapCost);
        startCost.setValue(c.startCost);
        endCost.setValue(c.endCost);
        splitCost.setValue(c.splitCost);
        mergeCost.setValue(c.mergeCost);
        maxChildren.setValue(c.maxChildren);
        extraChildCost.setValue(c.extraChildCost);
        maxParents.setValue(c.maxParents);
        extraParentCost.setValue(c.extraParentCost);
        if (!c.selectObjects) selection.setSelectObjects(false);
        else if (!selection.selectsObjects()) selection.setScore(ObjectSelection.SCORE.SEGMENTER_QUALITY);
        selectionReward.setValue(c.selectionReward);
        scoreWeight.setValue(c.qualityWeight);
        objectReward.setSelectedEnum(c.objectReward);
        missedObjectCostRatio.setValue(c.missedObjectCostRatio);
        contextBonus.setValue(c.contextBonus);
        if (!selection.probabilityModelScore()) selection.setQualitySlope(c.qualitySlope);
        logOddsWeight.setValue(c.objectProbabilityWeight);
        maxProbability.setValue(ObjectSelection.probability(c.maxLogOdds));
        probabilityWeight.setValue(c.probabilityWeight);
        if (c.linkProbabilityWeight > 0 && !ObjectSelection.LINK_MODEL.NONE.equals(selection.getLinkModel())) selection.setLinkWeightAndBias(c.linkProbabilityWeight, c.linkBias);
        objectBias.setValue(c.objectBias);
        minTrackLength.setValue(c.minTrackLength);
        maxTrackLength.setValue(c.maxTrackLength);
        expectedLength.setWeight(c.trackLengthWeight, false, c.maxTrackLengthCost); // costs hold absolute values
        if (c.trackLength == null) expectedLength.setDistribution(TrackLengthParameter.DISTRIBUTION.NONE);
        trackLength.setSelected(c.minTrackLength > 1 || c.maxTrackLength > 0 || c.trackLength != null);
        minHQObjects.setValue(c.minHighQualityObjects);
        useMinMeanQuality.setSelected(!Double.isNaN(c.minMeanQuality));
        if (!Double.isNaN(c.minMeanQuality)) minMeanQuality.setValue(c.minMeanQuality);
        forbidLQGapExtremities.setSelected(c.forbidLowQualityGapExtremities);
        if (c.secondaryObjects != null && selection.selectsObjects()) {
            selection.setSecondary(ILPCosts.SecondaryObjects.GAP_FILL.equals(c.secondaryObjects) ? ObjectSelection.SECONDARY.GAP_FILL : ObjectSelection.SECONDARY.CONTINUATION, selection.getSecondaryRatio(), selection.getSecondaryReference());
            selection.setContinuationBonus(c.continuationBonus);
        }
        this.customTrackLength = c.trackLength;
        return this;
    }

    /**
     * @param distribution distribution used instead of the parametric one (e.g. estimated from curated tracks); null to use the parametric one
     */
    public ILPLinker setTrackLengthDistribution(TrackLengthDistribution distribution) {
        this.customTrackLength = distribution;
        return this;
    }

    TrackLengthDistribution customTrackLength;

    TrackLengthDistribution getTrackLengthDistribution() {
        if (customTrackLength != null) return customTrackLength;
        if (!trackLength.getSelected()) return null;
        return expectedLength.getTrackLengthDistribution(maxTrackLength.getIntValue());
    }

    /** @return the expected track length (distribution of the track-length cost, can be fitted on curated tracks) */
    public TrackLengthParameter getExpectedTrackLength() {
        return expectedLength;
    }

    /** sets the track-length terms on (with the expected distribution {@param d} and its weight) or off ({@param d} null) */
    public ILPLinker setTrackLength(TrackLengthParameter.DISTRIBUTION d, double mean, double relativeSD, double weight) {
        trackLength.setSelected(d != null);
        if (d != null) expectedLength.setDistribution(d, mean, relativeSD, relativeSD).setWeight(weight, expectedLength.isWeightRelative(), expectedLength.getMaxCost());
        return this;
    }

    /**
     * @param maxExtension maximal extension of tracks of the post-step (see {@link ObjectSelection.SECONDARY#POST_STEP})
     */
    public ILPLinker setSecondaryObjects(ObjectSelection.SECONDARY mode, double ratio, ObjectSelection.SECONDARY_REFERENCE reference, double continuationBonus, int maxExtension) {
        selection.setSecondary(mode, ratio, reference).setContinuationBonus(continuationBonus).setMaxExtension(maxExtension);
        return this;
    }

    public ILPLinker setMethod(METHOD method) {
        this.method.setSelectedEnum(method);
        return this;
    }

    public Tiling getTiling() {
        Tiling t = new Tiling();
        t.mode = tilingMode.getSelectedEnum();
        t.targetLinks = tilingTarget.getLongValue();
        t.marginFactor = tilingMarginFactor.getDoubleValue();
        t.selfCheck = tilingSelfCheck.getSelected();
        t.tileSize = tileSize.getDoubleValue();
        t.tileFrames = tileFrames.getIntValue();
        t.spatialMargin = spatialMargin.getDoubleValue() > 0 ? spatialMargin.getDoubleValue() : Double.NaN;
        t.temporalMargin = temporalMargin.getIntValue() > 0 ? temporalMargin.getIntValue() : -1;
        return t;
    }

    public ILPLinker setTiling(Tiling t) {
        tilingMode.setSelectedEnum(t.mode);
        tilingTarget.setValue(t.targetLinks);
        tilingMarginFactor.setValue(t.marginFactor);
        tilingSelfCheck.setSelected(t.selfCheck);
        tileSize.setValue(t.tileSize);
        tileFrames.setValue(t.tileFrames);
        spatialMargin.setValue(Double.isNaN(t.spatialMargin) ? 0 : t.spatialMargin);
        temporalMargin.setValue(Math.max(0, t.temporalMargin));
        return this;
    }

    public ILPCosts getCosts() {
        ILPCosts c = new ILPCosts();
        c.distanceWeight = distanceWeight.getDoubleValue();
        c.gapCost = allowGaps.getSelected() ? gapCost.getDoubleValue() : 0;
        c.startCost = startCost.getDoubleValue();
        c.endCost = endCost.getDoubleValue();
        c.splitCost = splitCost.getDoubleValue();
        c.mergeCost = mergeCost.getDoubleValue();
        c.maxChildren = maxChildren.getIntValue();
        c.extraChildCost = extraChildCost.getDoubleValue();
        c.maxParents = maxParents.getIntValue();
        c.extraParentCost = extraParentCost.getDoubleValue();
        c.selectObjects = selection.selectsObjects();
        c.selectionReward = selectionReward.getDoubleValue();
        c.qualityWeight = scoreWeight.getDoubleValue();
        c.objectReward = objectReward.getSelectedEnum();
        c.missedObjectCostRatio = missedObjectCostRatio.getDoubleValue();
        c.contextBonus = contextBonus.getDoubleValue();
        c.qualitySlope = selection.getLogOddsSlope();
        c.qualityCenter = selection.probabilityModelScore() ? selection.getLogOddsCenter() : Double.NaN; // log-odds of a model: used as they are; quality: centered on the reliability threshold
        c.objectProbabilityWeight = logOddsWeight.getDoubleValue();
        c.maxLogOdds = ObjectSelection.logit(maxProbability.getDoubleValue());
        c.probabilityWeight = probabilityWeight.getDoubleValue();
        c.linkProbabilityWeight = selection.getLinkWeight(); // link model: log-odds cost
        c.linkCostLogOdds = true;
        c.linkBias = selection.getLinkBias();
        c.objectBias = objectBias.getDoubleValue();
        boolean tl = trackLength.getSelected();
        c.minTrackLength = tl ? minTrackLength.getIntValue() : 0;
        c.maxTrackLength = tl ? maxTrackLength.getIntValue() : 0;
        c.trackLength = getTrackLengthDistribution();
        c.trackLengthWeight = expectedLength.getWeight();
        c.maxTrackLengthCost = expectedLength.getMaxCost();
        if (expectedLength.isWeightRelative()) c.setTrackLengthWeightRelativeToStartEnd(expectedLength.getWeight(), expectedLength.getMaxCost());
        c.minHighQualityObjects = minHQObjects.getIntValue();
        c.minMeanQuality = useMinMeanQuality.getSelected() ? minMeanQuality.getDoubleValue() : Double.NaN;
        c.forbidLowQualityGapExtremities = forbidLQGapExtremities.getSelected();
        switch (selection.getSecondary()) {
            case GAP_FILL: c.secondaryObjects = ILPCosts.SecondaryObjects.GAP_FILL; break;
            case CONTINUATION:
                c.secondaryObjects = ILPCosts.SecondaryObjects.CONTINUATION;
                c.continuationBonus = selection.getContinuationBonus();
                break;
            default: break;
        }
        return c;
    }

    /**
     * Sets a calibration of the quality estimated on curated data (reliable quality = quality of probability 0.5, and slope); the object reward is set to LOG_ODDS if it was SCORE
     */
    @Override
    public void setQualityCalibration(double q50, double slope) {
        if (ILPCosts.ObjectReward.SCORE.equals(objectReward.getSelectedEnum())) objectReward.setSelectedEnum(ILPCosts.ObjectReward.LOG_ODDS);
        if (!selection.selectsObjects()) selection.setScore(ObjectSelection.SCORE.SEGMENTER_QUALITY);
        selection.setQualityCalibration(q50, slope);
    }

    @Override
    public void setMissedObjectCostRatio(double ratio) {
        missedObjectCostRatio.setValue(ratio);
    }

    public ILPLinker setObjectReward(ILPCosts.ObjectReward reward) {
        objectReward.setSelectedEnum(reward);
        return this;
    }

    @Override
    public ObjectSelection getObjectSelection() {
        return selection;
    }

    public ILPLinker setDistances(double scale, double maxDistanceFactor, int maxGap, double maxGapDistanceFactor, double gapPenaltyFactor) {
        distanceScale.setValue(scale);
        maxDistance.setValue(maxDistanceFactor);
        allowGaps.setSelected(maxGap > 0);
        if (maxGap > 0) this.maxGap.setValue(maxGap);
        maxDistanceGap.setValue(maxGapDistanceFactor);
        gapPenalty.setValue(gapPenaltyFactor);
        return this;
    }

    @Override
    public EnumSet<FEATURE> supportedFeatures() {
        return EnumSet.of(FEATURE.GAPS, FEATURE.SPLIT_MERGE, FEATURE.OBJECT_SELECTION, FEATURE.TRACK_LENGTH, FEATURE.EVENT_PROBABILITIES, FEATURE.TRACK_QUALITY_RULES, FEATURE.PINNED_LINKS, FEATURE.SECONDARY_OBJECTS);
    }

    @Override
    public <S extends GraphObject<S>> LinkingResult<S> link(LinkingProblem<S> problem) {
        ILPCosts costs = getCosts();
        CandidateGraph<S> graph = new CandidateGraph<>(problem, false, costs.secondaryObjects != null);
        AbstractLinkingSolver<S> solver = METHOD.COLUMN_GENERATION.equals(method.getSelectedEnum()) && costs.secondaryObjects == null ? new ColumnGenerationSolver<S>(graph, costs).setMaxRounds(maxRounds.getIntValue()) : new ILPSolver<S>(graph, costs); // secondary objects: compact method only
        solver.setNumThreads(numThreads)
                .setTimeLimit(timeLimit.getDoubleValue())
                .setRelativeGapLimit(relativeGap.getDoubleValue());
        if (!Tiling.MODE.NONE.equals(tilingMode.getSelectedEnum())) solver.setTiling(getTiling());
        solver.solve();
        ObjectGraph<S> result = new ObjectGraph<>(problem.getMapper(), true);
        for (int e = 0; e < graph.edges.size(); ++e) {
            if (!solver.isEdgeSelected(e)) continue;
            CandidateGraph.Edge ed = graph.edges.get(e);
            result.addEdge(graph.nodes.get(ed.source), graph.nodes.get(ed.target), solver.getEdgeCost(e));
        }
        Set<S> selected = solver.getSelectedObjects();
        if (ObjectSelection.SECONDARY.POST_STEP.equals(selection.getSecondary())) new TrackCompletion<>(problem, result, selected).fillGaps().extend(selection.getMaxExtension());
        return new LinkingResult<>(result, selected::contains);
    }

    /**
     * Post-step of the optimization (see {@link ObjectSelection.SECONDARY#POST_STEP}): gaps of tracks are filled and tracks are extended with objects that were not kept (secondary objects of the problem and discarded objects), using links between successive frames within the maximal distance
     */
    static class TrackCompletion<S extends GraphObject<S>> {
        final LinkingProblem<S> problem;
        final ObjectGraph<S> graph;
        final Set<S> selected;
        final SortedMap<Integer, List<S>> byFrame;
        int filled, extended, joined;

        TrackCompletion(LinkingProblem<S> problem, ObjectGraph<S> graph, Set<S> selected) {
            this.problem = problem;
            this.graph = graph;
            this.selected = selected;
            this.byFrame = problem.getObjectsByFrame(true);
        }

        double d2(S a, S b) {
            return b.getFrame() - a.getFrame() == 1 ? problem.linkSquareDistance(a, b) : Double.POSITIVE_INFINITY;
        }

        List<S> free(int frame) {
            List<S> l = byFrame.get(frame);
            if (l == null) return Collections.emptyList();
            return l.stream().filter(o -> !selected.contains(o)).collect(java.util.stream.Collectors.toList());
        }

        /**
         * A link across a gap (source → target, the only next of the source and the only previous of the target) is replaced by a chain of objects that were not kept, one per missing frame, linked between successive frames (shortest chain: minimal sum of square distances)
         */
        TrackCompletion<S> fillGaps() {
            List<S[]> gapLinks = new ArrayList<>();
            for (S s : new ArrayList<>(selected)) {
                List<S> n = graph.getAllNexts(s);
                if (n.size() != 1) continue;
                S t = n.get(0);
                if (t.getFrame() - s.getFrame() > 1 && graph.getAllPrevious(t).size() == 1) gapLinks.add((S[]) new GraphObject[]{s, t});
            }
            for (S[] l : gapLinks) {
                S s = l[0], t = l[1];
                // dynamic programming over the missing frames
                List<S> layer = Collections.singletonList(s);
                Map<S, Double> cost = new HashMap<>();
                Map<S, S> prev = new HashMap<>();
                cost.put(s, 0.);
                boolean ok = true;
                for (int f = s.getFrame() + 1; f < t.getFrame(); ++f) {
                    List<S> next = new ArrayList<>();
                    for (S c : free(f)) {
                        double best = Double.POSITIVE_INFINITY;
                        S arg = null;
                        for (S p : layer) {
                            double d = d2(p, c);
                            if (Double.isFinite(d) && cost.get(p) + d < best) {
                                best = cost.get(p) + d;
                                arg = p;
                            }
                        }
                        if (arg != null) {
                            cost.put(c, best);
                            prev.put(c, arg);
                            next.add(c);
                        }
                    }
                    if (next.isEmpty()) {
                        ok = false;
                        break;
                    }
                    layer = next;
                }
                if (!ok) continue;
                S last = null;
                double best = Double.POSITIVE_INFINITY;
                for (S p : layer) {
                    double d = d2(p, t);
                    if (Double.isFinite(d) && cost.get(p) + d < best) {
                        best = cost.get(p) + d;
                        last = p;
                    }
                }
                if (last == null) continue;
                graph.removeEdge(s, t);
                S cur = t;
                for (S c = last; c != null && c != s; c = prev.get(c)) {
                    selected.add(c);
                    graph.addEdge(c, cur, d2(c, cur));
                    cur = c;
                    ++filled;
                }
                graph.addEdge(s, cur, d2(s, cur));
            }
            return this;
        }

        /**
         * Extends track ends (forward) and track starts (backward) by objects that were not kept, frame by frame, at most {@param maxFrames} frames. Each round, candidate links are accepted by increasing distance, each object being used once. A track extended this way is joined to a track that starts (resp. ends) right after (resp. before) it when they can be linked
         */
        TrackCompletion<S> extend(int maxFrames) {
            if (maxFrames <= 0) return this;
            BorderInfo<S> border = problem.getBorderInfo();
            Set<S> added = new HashSet<>();
            for (int round = 0; round < maxFrames; ++round) {
                List<Object[]> pairs = new ArrayList<>(); // {source, target, d2, extended-end (end or start being extended)}
                for (S o : selected) {
                    boolean end = graph.getAllNexts(o).isEmpty() && !border.isEndBorder(o);
                    boolean start = graph.getAllPrevious(o).isEmpty() && !border.isStartBorder(o);
                    if (end) {
                        for (S c : free(o.getFrame() + 1)) {
                            double d = d2(o, c);
                            if (Double.isFinite(d)) pairs.add(new Object[]{o, c, d, o});
                        }
                        if (added.contains(o)) { // join an extended end to a track start
                            List<S> l = byFrame.get(o.getFrame() + 1);
                            if (l != null) for (S c : l) if (selected.contains(c) && graph.getAllPrevious(c).isEmpty()) {
                                double d = d2(o, c);
                                if (Double.isFinite(d)) pairs.add(new Object[]{o, c, d, o});
                            }
                        }
                    }
                    if (start) {
                        for (S c : free(o.getFrame() - 1)) {
                            double d = d2(c, o);
                            if (Double.isFinite(d)) pairs.add(new Object[]{c, o, d, o});
                        }
                        if (added.contains(o)) {
                            List<S> l = byFrame.get(o.getFrame() - 1);
                            if (l != null) for (S c : l) if (selected.contains(c) && graph.getAllNexts(c).isEmpty()) {
                                double d = d2(c, o);
                                if (Double.isFinite(d)) pairs.add(new Object[]{c, o, d, o});
                            }
                        }
                    }
                }
                if (pairs.isEmpty()) break;
                pairs.sort(Comparator.comparingDouble(p -> (Double) p[2]));
                Set<S> usedEnds = new HashSet<>(), usedObjects = new HashSet<>();
                boolean changed = false;
                for (Object[] p : pairs) {
                    S src = (S) p[0], tgt = (S) p[1], ext = (S) p[3];
                    S other = src == ext ? tgt : src;
                    if (usedEnds.contains(ext) || usedObjects.contains(other) || usedObjects.contains(ext)) continue;
                    boolean join = selected.contains(other);
                    if (join) { // both are track extremities: the other one must still be free
                        if (src == ext ? !graph.getAllPrevious(other).isEmpty() : !graph.getAllNexts(other).isEmpty()) continue;
                        usedEnds.add(other);
                        ++joined;
                    } else {
                        selected.add(other);
                        added.add(other);
                        ++extended;
                    }
                    graph.addEdge(src, tgt, (Double) p[2]);
                    usedEnds.add(ext);
                    usedObjects.add(other);
                    changed = true;
                }
                if (!changed) break;
            }
            return this;
        }
    }

    /**
     * Hints of the parameter optimization. Selected by default: the distance scale (the maximal distances keep their ratio to it) and the costs that a few hundred curated links determine (start / end, gap, object reward, link probability weight and bias, split / merge, continuation bonus).
     * Proposed only: the distance cost (unit of the costs), the quality threshold, and the track-length terms: each track is a single sample (about one per mean-length links) and border tracks are censored, so they need much more curated data; the mean length is a scale set by the user
     */
    @Override
    public java.util.List<bacmman.processing.optimization.OptimizationHint> getOptimizationHints() {
        java.util.List<bacmman.processing.optimization.OptimizationHint> res = new java.util.ArrayList<>();
        java.util.function.Function<Parameter, bacmman.processing.optimization.OptimizationHint> h = bacmman.processing.optimization.OptimizationHint::of;
        res.add(h.apply(distanceScale).log(true)); // the maximal distances and the gap penalty are multiples of the scale: they follow it
        res.add(h.apply(maxDistance).range(1, 5).log(true).selectedByDefault(false));
        if (allowGaps.getSelected()) {
            res.add(h.apply(maxGap).range(1, 5).log(false).selectedByDefault(false));
            res.add(h.apply(maxDistanceGap).range(1, 8).log(true).selectedByDefault(false));
            res.add(h.apply(gapPenalty).range(0.05, 3).log(true).selectedByDefault(gapPenalty.getDoubleValue() > 0));
        }
        res.add(h.apply(distanceWeight).range(0.01, 10).log(true).selectedByDefault(false));
        res.add(h.apply(startCost).range(0.02, 5).log(true));
        res.add(h.apply(endCost).range(0.02, 5).log(true));
        if (allowGaps.getSelected()) res.add(h.apply(gapCost).range(0.005, 2).log(true));
        if (allowSplitting.getSelected()) { // split distance 0 means "same as Max. Distance": tuned only when set
            res.add(h.apply(splitCost).range(0.02, 10).log(true));
            if (splitDistance.getDoubleValue() > 0) res.add(h.apply(splitDistance).range(1, 8).log(true).selectedByDefault(false));
            if (maxChildren.getIntValue() > 2) res.add(h.apply(extraChildCost).range(0.02, 10).log(true).selectedByDefault(false));
        }
        if (allowMerging.getSelected()) {
            res.add(h.apply(mergeCost).range(0.02, 10).log(true));
            if (mergeDistance.getDoubleValue() > 0) res.add(h.apply(mergeDistance).range(1, 8).log(true).selectedByDefault(false));
            if (maxParents.getIntValue() > 2) res.add(h.apply(extraParentCost).range(0.02, 10).log(true).selectedByDefault(false));
        }
        if (selection.selectsObjects()) {
            switch (objectReward.getSelectedEnum()) {
                case SCORE:
                    res.add(h.apply(selectionReward).range(0.1, 10).log(true));
                    res.add(h.apply(scoreWeight).range(0.001, 100).log(true));
                    break;
                case LEARNED:
                    res.add(h.apply(logOddsWeight).range(0.05, 20).log(true));
                    res.add(h.apply(objectBias).range(-5, 5).log(false));
                    break;
                default:
                    res.add(h.apply(logOddsWeight).range(0.05, 20).log(true));
            }
        }
        for (Parameter p : selection.tunableParameters()) { // minimal score, secondary ratio, continuation bonus, link weight and bias
            switch (p.getName()) {
                case "Min. Probability": res.add(h.apply(p).range(0.0003, 0.95).log(true)); break; // log scale: close to the log-odds scale for small probabilities
                case "Secondary Ratio": res.add(h.apply(p).range(0, 2).log(false)); break;
                case "Continuation Bonus": res.add(h.apply(p).range(0, 3).log(false)); break;
                case "Link Probability Weight": res.add(h.apply(p).range(0.05, 20).log(true)); break;
                case "Link Cost Bias": res.add(h.apply(p).range(-5, 5).log(false)); break;
                default: res.add(h.apply(p));
            }
        }
        if (selection.selectsObjects()) { // selection rules, when set
            if (minHQObjects.getIntValue() > 0) res.add(h.apply(minHQObjects).range(1, 5).log(false).selectedByDefault(false));
            if (useMinMeanQuality.getSelected()) res.add(bacmman.processing.optimization.OptimizationHint.aroundValue(minMeanQuality, 3, -3, 3).selectedByDefault(false)); // quality or log-odds: around the current value
        }
        if (trackLength.getSelected() && !TrackLengthParameter.DISTRIBUTION.NONE.equals(expectedLength.getDistribution())) { // mean and standard deviation: fitted on curated tracks (see TrackLengthParameter)
            BoundedNumberParameter[] t = expectedLength.tunableParameters();
            res.add(h.apply(t[0]).log(true).selectedByDefault(false));
            res.add(h.apply(t[1]).range(0.1, 1).log(true).selectedByDefault(false));
            res.add(h.apply(t[2]).range(0.01, 10).log(true).selectedByDefault(false));
        }
        return res;
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{linkingParameters, selection.getParameter(), trackLengthCond, solverParameters};
    }

    public ILPLinker setNumThreads(int numThreads) {
        this.numThreads = numThreads <= 0 ? Runtime.getRuntime().availableProcessors() : numThreads;
        return this;
    }

    /**
     * @param seconds time limit per connected group of objects (0: none)
     */
    public ILPLinker setTimeLimit(double seconds) {
        this.timeLimit.setValue(seconds);
        return this;
    }

    @Override
    public void setMultiThread(boolean parallel) {
        numThreads = parallel ? Runtime.getRuntime().availableProcessors() : 1;
    }

    @Override
    public String getHintText() {
        return "Links objects over the whole movie at once: among all possible links, it chooses the set of tracks that best explains the data, instead of deciding frame by frame. Each choice has a cost (a long link, a track that starts or ends, a division, a gap) and each kept object a benefit; the linker finds the tracks of lowest total cost. Optionally it also decides which uncertain objects are kept (<em>Object Selection</em>), and favors tracks of a typical length (<em>Track Length</em>).<br />Main parameters: <em>Distance Scale</em> (typical motion between frames), <em>Track Start / End Cost</em> (fragmentation of the tracks). Costs can be optimized on curated data (Parameter Tuning tab).<br />Technical: integer linear programming solved with OR-Tools CP-SAT; the global cost is the sum of the costs of the selected links (distance, gaps, link probabilities), of the track starts and ends, of the splits and merges and of the track-length terms, minus the rewards of the kept objects. Groups of objects that are not connected by any candidate link are solved independently." +
                "<br /><br />Reference: Malin-Mayor, Lambert et al., motile: Multi-Object Tracker using Integer Linear Equations";
    }
}
