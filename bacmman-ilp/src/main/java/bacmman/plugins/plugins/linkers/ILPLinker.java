package bacmman.plugins.plugins.linkers;

import bacmman.configuration.parameters.*;
import bacmman.data_structure.GraphObject;
import bacmman.plugins.Hint;
import bacmman.plugins.Linker;
import bacmman.plugins.MultiThreaded;
import bacmman.processing.linking.CandidateGraph;
import bacmman.processing.linking.LinkingProblem;
import bacmman.processing.linking.TrackLengthDistribution;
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
    static final String UNIT = "<br />Unit: cost of a link between successive frames at the maximal distance";

    // linking settings (applied by configure(problem), see Linker)
    static final String DUNIT = "<br />Unit: distance unit of the tracker that uses this linker";
    /** median displacement of true links between successive frames on the curated spot datasets (µm), reference of the default link and spot models of NestedSpotTracker */
    public static final double DEFAULT_DISTANCE_SCALE = 0.19;
    BoundedNumberParameter distanceScale = new BoundedNumberParameter("Distance Scale", 3, DEFAULT_DISTANCE_SCALE, 0, null).setLegacyInitializationValue(0).setEmphasized(true).setHint("Typical distance between an object and its position in the next frame, e.g. the median displacement of true links between successive frames. It is the unit of the distances of the link costs: a link at distance d costs <em>Distance Cost</em> × (d / scale)², and the link probability model of the tracker, if any (e.g. NestedSpotTracker), uses distances in units of this scale, so that a model fitted on other data follows the scale. A single value that can be measured or optimized: the maximal linking distances are hard limits on the candidate links and should be a few times larger (during optimization they keep their ratio to the scale).<br />0: the scale is the <em>Maximum Linking Distance (FTF)</em> (configurations of previous versions)" + DUNIT);
    BoundedNumberParameter maxDistance = new BoundedNumberParameter("Maximum Linking Distance (FTF)", 3, 0.4, 0, null).setEmphasized(true).setHint("Largest distance between objects of successive frames that can be linked. Candidate links beyond this distance are not considered" + DUNIT);
    BoundedNumberParameter maxGap = new BoundedNumberParameter("Maximum Frame Gap", 0, 1, 0, null).setEmphasized(true).setHint("Maximum number of consecutive frames in which an object can be missing while still being linked across the gap. 0: links only between successive frames");
    BoundedNumberParameter maxDistanceGap = new BoundedNumberParameter("Maximum Linking Distance", 3, 0.75, 0, null).setEmphasized(true).setHint("Largest distance of links across missing frames (the distance may include a gap penalty, see the tracker)" + DUNIT);
    BooleanParameter allowSplitting = new BooleanParameter("Allow splitting", false).setHint("If set, an object can be linked to several objects of the next frame (see <em>Split Cost</em> and <em>Max. Children</em>)");
    BooleanParameter allowMerging = new BooleanParameter("Allow merging", false).setHint("If set, several objects can be linked to the same object of the next frame (see <em>Merge Cost</em>)");
    BoundedNumberParameter splitMergeDistance = new BoundedNumberParameter("Split / Merge Distance", 3, 0, 0, null).setHint("Largest distance of split / merge links (e.g. between a mother cell and its daughters), when it is larger than the maximal linking distance. 0: same as the maximal linking distance" + DUNIT);
    BoundedNumberParameter qualityThreshold = new BoundedNumberParameter("Quality Threshold", 3, 0, null, null).setEmphasized(true).setHint("Only used when the tracker provides object qualities (e.g. NestedSpotTracker when segmentation and tracking are run together). Objects with quality at least equal to this value are high-quality objects: track quality rules count high-quality objects. With the QUALITY object reward, <em>Selection Reward</em> is the reward of an object at this quality; with the PROBABILITY object reward, it is the quality at which an object is as likely true as false");
    GroupParameter linkingParameters = new GroupParameter("Linking", distanceScale, maxDistance, maxGap, maxDistanceGap, allowSplitting, allowMerging, splitMergeDistance, qualityThreshold).setEmphasized(true).setHint("Which objects can be linked, and quality reference");

    @Override
    public <S extends GraphObject<S>> void configure(LinkingProblem<S> problem) {
        double u = problem.getDistanceUnit();
        problem.setMaxDistance(maxDistance.getDoubleValue() * u)
                .setDistanceScale(distanceScale.getDoubleValue() * u)
                .setGaps(maxGap.getIntValue(), maxDistanceGap.getDoubleValue() * u)
                .setSplitAndMerge(allowSplitting.getSelected(), allowMerging.getSelected())
                .setSplitMergeDistance(splitMergeDistance.getDoubleValue() > 0 ? splitMergeDistance.getDoubleValue() * u : Double.NaN)
                .setQualityThreshold(qualityThreshold.getDoubleValue());
        switch (lengthBorder.getSelectedEnum()) {
            case FRAMES:
                problem.setTrackLengthBorderInfo(new bacmman.processing.linking.BorderInfo<S>() { // evaluated lazily: objects may be added after configuration
                    @Override public boolean isStartBorder(S object) {return problem.getBorderInfo().isStartBorder(object);}
                    @Override public boolean isEndBorder(S object) {return problem.getBorderInfo().isEndBorder(object);}
                });
                break;
            case NONE:
                problem.setTrackLengthBorderInfo(bacmman.processing.linking.BorderInfo.none());
                break;
            case TRACKER:
            default:
                break;
        }
    }

    BoundedNumberParameter distanceWeight = new BoundedNumberParameter("Distance Cost", 3, 0.23, 0, null).setLegacyInitializationValue(1).setEmphasized(true).setHint("Cost of a link at the distance scale (see <em>Distance Scale</em>): a link at distance d costs this value × (d / scale)². It is the unit of all other costs");
    BoundedNumberParameter gapCost = new BoundedNumberParameter("Gap Cost", 3, 0.1, 0, null).setHint("Additional cost per missing frame of a link across a gap. Increase it to favor links between successive frames" + UNIT);
    BoundedNumberParameter startCost = new BoundedNumberParameter("Track Start Cost", 3, 0.55, 0, null).setEmphasized(true).setHint("Cost of a track that starts with no previous object (not applied to objects whose parent has no previous object, see the tracker). A link is preferred to a track end followed by a track start if its cost is lower than the sum of the start and end costs: with the default values (0.55 + 0.55), links up to the maximal distance are accepted" + UNIT);
    BoundedNumberParameter endCost = new BoundedNumberParameter("Track End Cost", 3, 0.55, 0, null).setEmphasized(true).setHint("Cost of a track that ends with no next object (not applied to objects whose parent has no next object)" + UNIT);
    BoundedNumberParameter splitCost = new BoundedNumberParameter("Split Cost", 3, 1, 0, null).setHint("Cost of a split (an object linked to several objects of the next frame). Only used if the tracker allows splits" + UNIT);
    BoundedNumberParameter mergeCost = new BoundedNumberParameter("Merge Cost", 3, 1, 0, null).setHint("Cost of a merge (an object linked to several objects of the previous frame). Only used if the tracker allows merges" + UNIT);
    BoundedNumberParameter maxChildren = new BoundedNumberParameter("Max. Children", 0, 2, 2, 10).setHint("Maximal number of objects linked to a split object (or to a merge object)");
    BoundedNumberParameter extraChildCost = new BoundedNumberParameter("Extra Child Cost", 3, 1, 0, null).setHint("Cost of each child beyond 2 (e.g. to penalize divisions of cells into 3 daughters)" + UNIT);
    BooleanParameter selectObjects = new BooleanParameter("Select Objects", true).setEmphasized(true).setHint("If set, objects can be discarded: an object is kept if it lowers the global cost. Combined with a permissive segmentation, this improves specificity: isolated low-quality objects are removed, while low-quality objects that connect tracks are kept.<br />If not set, all objects are kept");
    BoundedNumberParameter selectionReward = new BoundedNumberParameter("Selection Reward", 3, 1.2, 0, null).setHint("Reward for keeping an object whose quality equals the quality threshold of the tracker. An isolated object (track of one object) is kept if its reward is larger than the sum of the track start and end costs: with the default values, isolated objects are kept if their quality is at least the quality threshold" + UNIT);
    BoundedNumberParameter qualityWeight = new BoundedNumberParameter("Quality Weight", 3, 1, 0, null).setHint("Additional reward per unit of quality above the quality threshold (penalty below the threshold)" + UNIT + " per unit of quality");
    EnumChoiceParameter<ILPCosts.ObjectReward> objectReward = new EnumChoiceParameter<>("Object Reward", ILPCosts.ObjectReward.values(), ILPCosts.ObjectReward.QUALITY).setHint("How the reward of keeping an object depends on its quality (only when the tracker provides object qualities)<ul>" +
            "<li>QUALITY: <em>Selection Reward</em> + <em>Quality Weight</em> × (quality - <em>Quality Threshold</em>)</li>" +
            "<li>LOG_ODDS: <em>Object Reward Weight</em> × (log-odds that the object is a true object + log(<em>Missed Object Cost Ratio</em>)). The objects of a track are kept if the sum of their rewards outweighs the costs of the track</li>" +
            "<li>PROBABILITY: <em>Object Reward Weight</em> × ((1 + <em>Missed Object Cost Ratio</em>) × P(true) - 1): the expected decrease of the number of errors when the object is kept (a kept false object costs 1, a missed true object costs the ratio). Bounded: very bright or very faint objects do not dominate their tracks</li></ul>" +
            "For LOG_ODDS and PROBABILITY, the probability that an object is true is logistic in its quality: log-odds = <em>Quality Slope</em> × (quality - <em>Quality Threshold</em>), the quality threshold being the quality at which an object is as likely true as false. Quality threshold and slope can be estimated on curated data (logistic regression, see the processing optimization)");
    BoundedNumberParameter qualitySlope = new BoundedNumberParameter("Quality Slope", 4, 2, 0, null).setHint("Increase of the log-odds that an object is a true object per unit of quality (calibration of the quality, can be estimated on curated data). E.g. with a slope of 2, an object whose quality is 1 above the quality threshold is e² ≈ 7 times more likely true than false");
    BoundedNumberParameter missedObjectCostRatio = new BoundedNumberParameter("Missed Object Cost Ratio", 3, 1, 0.001, null).setHint("Cost of missing a true object relative to the cost of keeping a false object. An isolated object is kept if P(true) &gt; 1 / (1 + ratio), e.g. 0.5 for a ratio of 1, 0.09 for a ratio of 10 (Cell Tracking Challenge weights)");
    BoundedNumberParameter contextBonus = new BoundedNumberParameter("Context Bonus", 3, 0, 0, null).setHint("Log-odds added to an object that lies between two high-quality objects (quality at least the quality threshold) that it can be linked to, in the previous and in the next frame: a faint object inside a track is much more likely true than an isolated faint object of the same quality (e.g. ≈ 2.5 on curated spots, i.e. 12 times more likely). 0: no bonus");
    BoundedNumberParameter logOddsWeight = new BoundedNumberParameter("Object Reward Weight", 3, 1, 0, null).setHint("Weight of the object rewards relative to the costs of links and tracks" + UNIT);
    BoundedNumberParameter maxLogOdds = new BoundedNumberParameter("Max. Log-Odds", 3, 5, 0, null).setHint("Rewards are clipped to ± this value × <em>Object Reward Weight</em> (e.g. 5: probabilities between 0.007 and 0.993), so that very bright or very faint objects do not dominate the costs of their tracks");
    BoundedNumberParameter objectBias = new BoundedNumberParameter("Object Reward Bias", 4, 0, null, null).setHint("LINEAR object reward: reward of a kept object independent of its log-odds (the reward is Object Reward Weight × log-odds + this value); set by structured learning of the costs" + UNIT);
    ConditionalParameter<ILPCosts.ObjectReward> objectRewardCond = new ConditionalParameter<>(objectReward)
            .setActionParameters(ILPCosts.ObjectReward.QUALITY, selectionReward, qualityWeight)
            .setActionParameters(ILPCosts.ObjectReward.LOG_ODDS, qualitySlope, missedObjectCostRatio, contextBonus, logOddsWeight, maxLogOdds)
            .setActionParameters(ILPCosts.ObjectReward.PROBABILITY, qualitySlope, missedObjectCostRatio, contextBonus, logOddsWeight)
            .setActionParameters(ILPCosts.ObjectReward.LINEAR, qualitySlope, contextBonus, logOddsWeight, objectBias, maxLogOdds);
    ConditionalParameter<Boolean> selectObjectsCond = new ConditionalParameter<>(selectObjects).setActionParameters(true, objectRewardCond);
    BoundedNumberParameter linkProbabilityWeight = new BoundedNumberParameter("Link Probability Weight", 3, 0, 0, null).setHint("Only used when the tracker gives calibrated link probabilities (e.g. a link probability model): each link costs this weight × (-log P(link)), in addition to its distance cost. 0: not used" + UNIT);
    BoundedNumberParameter linkBias = new BoundedNumberParameter("Link Cost Bias", 4, 0, null, null).setHint("Log-odds link cost (see <em>Link Cost as Log-Odds</em>): constant cost added to each link; set by structured learning of the costs" + UNIT);
    BooleanParameter linkCostLogOdds = new BooleanParameter("Link Cost as Log-Odds", false).setHint("Form of the cost of the link probabilities (see <em>Link Probability Weight</em>). Not set: weight × (-log P). Set: weight × (-log-odds of P), clipped to ± the maximal log-odds: a likely link has a negative cost, on the same scale as the log-odds object reward. In this form the link probability can replace the distance cost, the gap cost and the gap distance penalty (set them to 0)");
    BoundedNumberParameter probabilityWeight = new BoundedNumberParameter("Event Probability Weight", 3, 1, 0, null).setHint("Only used when the tracker provides probabilities of link events (e.g. predicted by a neural network): each event (no link, one link, several links, before and after each object) costs this value × -log(probability)" + UNIT);
    // track length
    static final String TRACK_DEF = "<br />A track is a sequence of linked objects without split or merge (gaps allowed); its length is counted in frames, gaps included. A track ends at a split or merge, and a new one starts after it";
    BoundedNumberParameter minTrackLength = new BoundedNumberParameter("Min. Track Length", 0, 0, 0, null).setHint("Hard minimal track length (frames). 0: no limit.<br />Not applied to tracks that start at a start border or end at an end border (objects may exist before / after, see <em>Length Borders</em>). Only applied if <em>Select Objects</em> is set" + TRACK_DEF);
    BoundedNumberParameter maxTrackLength = new BoundedNumberParameter("Max. Track Length", 0, 0, 0, null).setHint("Hard maximal track length (frames). 0: no limit. Applied to all tracks" + TRACK_DEF);
    public enum LENGTH_DISTRIBUTION {NONE, GAUSSIAN, LOG_NORMAL, GAMMA, SPLIT_GAUSSIAN}
    EnumChoiceParameter<LENGTH_DISTRIBUTION> lengthDistribution = new EnumChoiceParameter<>("Expected Track Length", LENGTH_DISTRIBUTION.values(), LENGTH_DISTRIBUTION.NONE).setHint("Soft cost on track lengths: a track of length L costs weight × (-log p(L) + log p(most likely length)), where p is the chosen distribution. For instance, with an expected length of 20 frames, a track of 40 frames is likely to be split in two.<br />Tracks that start at a start border, or end at an end border, are only penalized for being too long (see <em>Length Borders</em>)<ul><li>GAUSSIAN: symmetric</li><li>SPLIT_GAUSSIAN: gaussian with a different standard deviation below and above the mean: the penalty of short tracks (fragments) and of long tracks (tracks that should be split) are set independently</li><li>LOG_NORMAL, GAMMA: right-skewed (long tracks are less penalized than short ones), e.g. cell-cycle durations</li></ul>" + TRACK_DEF);
    BoundedNumberParameter lengthMean = new BoundedNumberParameter("Mean Length", 1, 20, 1, null).setEmphasized(true).setHint("Mean track length (frames), e.g. the theoretical duration of the cell cycle for objects that live in a cell.<br />Scale of the track-length cost: the standard deviation is relative to the mean, so the whole cost scales with it, and the other parameters (weight, max. cost, e.g. set by the processing optimization) remain valid when the mean is changed, e.g. for another acquisition frequency");
    BoundedNumberParameter lengthSD = new BoundedNumberParameter("Relative Standard Deviation", 3, 0.4, 0.01, null).setHint("Standard deviation of the track length relative to the mean length (coefficient of variation; e.g. 0.4 with a mean of 20 frames: standard deviation of 8 frames). SPLIT_GAUSSIAN: relative standard deviation above the mean (tracks longer than the mean)");
    BoundedNumberParameter lengthSDShort = new BoundedNumberParameter("Short-Side Relative Standard Deviation", 3, 0.4, 0.01, null).setHint("Standard deviation below the mean (tracks shorter than the mean), relative to the mean length: larger values penalize short tracks less");
    BoundedNumberParameter lengthWeight = new BoundedNumberParameter("Weight", 3, 1, 0, null).setHint("Weight of the track-length cost" + UNIT);
    BoundedNumberParameter lengthMaxCost = new BoundedNumberParameter("Max. Cost", 3, 10, 0, null).setHint("The track-length cost of a track is capped to this value" + UNIT + " (in units of the start + end costs if <em>Weight Relative to Start / End Costs</em> is set)");
    BooleanParameter lengthWeightRelative = new BooleanParameter("Weight Relative to Start / End Costs", false).setHint("If set, the weight (and the max. cost) are in units of the start + end costs: the cost is scaled so that a track of twice the most likely length costs weight × (start cost + end cost) more than two tracks of the most likely length. Thus with a weight larger than 1, such a track is split near its middle whatever the start and end costs (e.g. most likely length 20: a track of 40 frames is split in two tracks of about 20 frames), and short tracks are penalized in the same unit.<br />If not set, the weight is in units of the distance cost: high start / end costs can then prevent long tracks from being split");
    ConditionalParameter<LENGTH_DISTRIBUTION> lengthDistributionCond = new ConditionalParameter<>(lengthDistribution)
            .setActionParameters(LENGTH_DISTRIBUTION.GAUSSIAN, lengthMean, lengthSD, lengthWeight, lengthWeightRelative, lengthMaxCost)
            .setActionParameters(LENGTH_DISTRIBUTION.LOG_NORMAL, lengthMean, lengthSD, lengthWeight, lengthWeightRelative, lengthMaxCost)
            .setActionParameters(LENGTH_DISTRIBUTION.GAMMA, lengthMean, lengthSD, lengthWeight, lengthWeightRelative, lengthMaxCost)
            .setActionParameters(LENGTH_DISTRIBUTION.SPLIT_GAUSSIAN, lengthMean, lengthSDShort, lengthSD, lengthWeight, lengthWeightRelative, lengthMaxCost);
    public enum LENGTH_BORDER {TRACKER, FRAMES, NONE}
    EnumChoiceParameter<LENGTH_BORDER> lengthBorder = new EnumChoiceParameter<>("Length Borders", LENGTH_BORDER.values(), LENGTH_BORDER.TRACKER).setHint("Where the minimal track length and the expected track length are relaxed: a track that starts at a start border, or ends at an end border, may be longer than observed, so it is not penalized for being too short (only for being too long)<ul><li>TRACKER: borders defined by the tracker (e.g. for spots: the bacterium containing the spot has no previous bacterium (start) / no next bacterium (end), divisions included, or first / last frame), otherwise first and last frames</li><li>FRAMES: first and last frames of the parent track</li><li>NONE: no relaxation (symmetric constraint)</li></ul>");
    GroupParameter trackLengthParameters = new GroupParameter("Track Length", minTrackLength, maxTrackLength, lengthDistributionCond, lengthBorder).setHint("Constraints and costs on the length of tracks" + TRACK_DEF);
    // track quality rules
    BoundedNumberParameter minHQObjects = new BoundedNumberParameter("Min. High-Quality Objects", 0, 0, 0, null).setHint("Each track must contain at least this number of high-quality objects (quality at least equal to the quality threshold of the tracker). 0: no rule. Only applied if <em>Select Objects</em> is set");
    BooleanParameter useMinMeanQuality = new BooleanParameter("Min. Mean Quality", false).setHint("If set, the mean quality of the objects of each track must be at least the given value. Only applied if <em>Select Objects</em> is set");
    BoundedNumberParameter minMeanQuality = new BoundedNumberParameter("Value", 3, 0, null, null);
    ConditionalParameter<Boolean> minMeanQualityCond = new ConditionalParameter<>(useMinMeanQuality).setActionParameters(true, minMeanQuality);
    BooleanParameter forbidLQGapExtremities = new BooleanParameter("No Low-Quality Extremity with Gap", false).setHint("If set, a track cannot start with a low-quality object followed by a gap, nor end with a gap followed by a low-quality object. Only applied if <em>Select Objects</em> is set");
    GroupParameter trackQualityParameters = new GroupParameter("Track Quality Rules", minHQObjects, minMeanQualityCond, forbidLQGapExtremities).setHint("Rules on the quality of the objects of each track. Only used if the tracker provides object qualities" + TRACK_DEF);
    BoundedNumberParameter timeLimit =new BoundedNumberParameter("Time Limit", 1, 0, 0, null).setHint("Maximal solving time per connected group of objects, in seconds. 0: no limit. When reached, the best solution found so far is used");
    BoundedNumberParameter relativeGap = new BoundedNumberParameter("Relative Gap", 5, 0, 0, 1).setHint("The solver stops when the cost of the best solution found is within this fraction of the optimal cost (e.g. 0.001). 0: optimal solution");
    public enum METHOD {COMPACT, COLUMN_GENERATION}
    EnumChoiceParameter<METHOD> method = new EnumChoiceParameter<>("Method", METHOD.values(), METHOD.COMPACT).setHint("How the global problem is solved<ul><li>COMPACT: one variable per object and per candidate link, solved exactly with CP-SAT. Fast without track-level terms (track length, track quality rules). With track-level terms it is exact but becomes very slow when tracks can exchange links</li><li>COLUMN_GENERATION: one variable per track (sequence of linked objects without split or merge), whose cost includes the track-level terms. Tracks are generated by a shortest-path search guided by the linear relaxation, then the best combination of generated tracks is selected with CP-SAT. Recommended with track-level terms. Heuristic: tracks that are not generated cannot be selected; the gap to the linear lower bound is reported in the log</li></ul>");
    BoundedNumberParameter maxRounds = new BoundedNumberParameter("Max. Rounds", 0, 200, 1, null).setHint("Maximal number of rounds of track generation per connected group of objects");
    ConditionalParameter<METHOD> methodCond = new ConditionalParameter<>(method).setActionParameters(METHOD.COLUMN_GENERATION, maxRounds);
    // secondary objects
    public enum SECONDARY {IGNORE, GAP_FILL, CONTINUATION, POST_STEP}
    EnumChoiceParameter<SECONDARY> secondaryObjects = new EnumChoiceParameter<>("Secondary Objects", SECONDARY.values(), SECONDARY.IGNORE).setHint("How the secondary objects given by the tracker are used: objects below the minimal quality of the tracker, down to a secondary minimal quality (e.g. faint spots, see the tracker). They are never kept alone.<ul>" +
            "<li>IGNORE: not used</li>" +
            "<li>GAP_FILL: in the optimization, a secondary object can only be kept if it is linked to a previous and to a next object: it fills a gap of a track</li>" +
            "<li>CONTINUATION: in the optimization, a secondary object can only be kept if it is linked to another object: it fills a gap or extends a track. Low-quality objects that continue a track are rewarded (see <em>Continuation Bonus</em>)</li>" +
            "<li>POST_STEP: after the optimization, gaps of tracks are filled and tracks are extended with objects that were not kept (secondary objects and discarded objects), see <em>Max. Extension</em>. Cheaper: the optimization does not contain the secondary objects</li></ul>");
    BoundedNumberParameter continuationBonus = new BoundedNumberParameter("Continuation Bonus", 3, 0, 0, null).setHint("Reward of each link of an object whose quality is below the quality threshold (low-quality and secondary objects): such objects that continue a track are more likely true than isolated ones, in particular at the extremities of tracks, where keeping an object does not save a track start or end" + UNIT);
    BoundedNumberParameter maxExtension = new BoundedNumberParameter("Max. Extension", 0, 3, 0, null).setHint("Maximal number of frames by which a track is extended at its start and at its end by objects that were not kept (secondary objects and discarded objects), between successive frames within the maximal distance. Conflicts (an object that can extend several tracks) are solved by the shortest link. 0: no extension (gaps are still filled)");
    ConditionalParameter<SECONDARY> secondaryCond = new ConditionalParameter<>(secondaryObjects).setActionParameters(SECONDARY.CONTINUATION, continuationBonus).setActionParameters(SECONDARY.POST_STEP, maxExtension);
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
        selectObjects.setSelected(c.selectObjects);
        selectionReward.setValue(c.selectionReward);
        qualityWeight.setValue(c.qualityWeight);
        objectReward.setSelectedEnum(c.objectReward);
        missedObjectCostRatio.setValue(c.missedObjectCostRatio);
        contextBonus.setValue(c.contextBonus);
        qualitySlope.setValue(c.qualitySlope);
        logOddsWeight.setValue(c.objectProbabilityWeight);
        maxLogOdds.setValue(c.maxLogOdds);
        probabilityWeight.setValue(c.probabilityWeight);
        linkProbabilityWeight.setValue(c.linkProbabilityWeight);
        linkCostLogOdds.setSelected(c.linkCostLogOdds);
        linkBias.setValue(c.linkBias);
        objectBias.setValue(c.objectBias);
        minTrackLength.setValue(c.minTrackLength);
        maxTrackLength.setValue(c.maxTrackLength);
        lengthWeight.setValue(c.trackLengthWeight);
        lengthWeightRelative.setSelected(false); // costs hold absolute values
        lengthMaxCost.setValue(c.maxTrackLengthCost);
        if (c.trackLength == null) lengthDistribution.setSelectedEnum(LENGTH_DISTRIBUTION.NONE);
        minHQObjects.setValue(c.minHighQualityObjects);
        useMinMeanQuality.setSelected(!Double.isNaN(c.minMeanQuality));
        if (!Double.isNaN(c.minMeanQuality)) minMeanQuality.setValue(c.minMeanQuality);
        forbidLQGapExtremities.setSelected(c.forbidLowQualityGapExtremities);
        secondaryObjects.setSelectedEnum(c.secondaryObjects == null ? SECONDARY.IGNORE : ILPCosts.SecondaryObjects.GAP_FILL.equals(c.secondaryObjects) ? SECONDARY.GAP_FILL : SECONDARY.CONTINUATION);
        continuationBonus.setValue(c.continuationBonus);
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
        double mean = lengthMean.getDoubleValue(), sd = lengthSD.getDoubleValue() * mean;
        int maxL = maxTrackLength.getIntValue() > 0 ? maxTrackLength.getIntValue() : (int) Math.ceil(mean + 10 * sd);
        switch (lengthDistribution.getSelectedEnum()) {
            case GAUSSIAN: return TrackLengthDistribution.gaussian(mean, sd, maxL);
            case LOG_NORMAL: return TrackLengthDistribution.logNormal(mean, sd, maxL);
            case GAMMA: return TrackLengthDistribution.gamma(mean, sd, maxL);
            case SPLIT_GAUSSIAN: return TrackLengthDistribution.splitGaussian(mean, lengthSDShort.getDoubleValue() * mean, sd, maxL);
            case NONE:
            default: return null;
        }
    }

    /**
     * @param maxExtension maximal extension of tracks of the post-step (see {@link SECONDARY#POST_STEP})
     */
    public ILPLinker setSecondaryObjects(SECONDARY mode, double continuationBonus, int maxExtension) {
        secondaryObjects.setSelectedEnum(mode);
        this.continuationBonus.setValue(continuationBonus);
        this.maxExtension.setValue(maxExtension);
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
        c.gapCost = gapCost.getDoubleValue();
        c.startCost = startCost.getDoubleValue();
        c.endCost = endCost.getDoubleValue();
        c.splitCost = splitCost.getDoubleValue();
        c.mergeCost = mergeCost.getDoubleValue();
        c.maxChildren = maxChildren.getIntValue();
        c.extraChildCost = extraChildCost.getDoubleValue();
        c.selectObjects = selectObjects.getSelected();
        c.selectionReward = selectionReward.getDoubleValue();
        c.qualityWeight = qualityWeight.getDoubleValue();
        c.objectReward = objectReward.getSelectedEnum();
        c.missedObjectCostRatio = missedObjectCostRatio.getDoubleValue();
        c.contextBonus = contextBonus.getDoubleValue();
        c.qualitySlope = qualitySlope.getDoubleValue();
        c.objectProbabilityWeight = logOddsWeight.getDoubleValue();
        c.maxLogOdds = maxLogOdds.getDoubleValue();
        c.probabilityWeight = probabilityWeight.getDoubleValue();
        c.linkProbabilityWeight = linkProbabilityWeight.getDoubleValue();
        c.linkCostLogOdds = linkCostLogOdds.getSelected();
        c.linkBias = linkBias.getDoubleValue();
        c.objectBias = objectBias.getDoubleValue();
        c.minTrackLength = minTrackLength.getIntValue();
        c.maxTrackLength = maxTrackLength.getIntValue();
        c.trackLength = getTrackLengthDistribution();
        c.trackLengthWeight = lengthWeight.getDoubleValue();
        c.maxTrackLengthCost = lengthMaxCost.getDoubleValue();
        if (lengthWeightRelative.getSelected()) c.setTrackLengthWeightRelativeToStartEnd(lengthWeight.getDoubleValue(), lengthMaxCost.getDoubleValue());
        c.minHighQualityObjects = minHQObjects.getIntValue();
        c.minMeanQuality = useMinMeanQuality.getSelected() ? minMeanQuality.getDoubleValue() : Double.NaN;
        c.forbidLowQualityGapExtremities = forbidLQGapExtremities.getSelected();
        switch (secondaryObjects.getSelectedEnum()) {
            case GAP_FILL: c.secondaryObjects = ILPCosts.SecondaryObjects.GAP_FILL; break;
            case CONTINUATION:
                c.secondaryObjects = ILPCosts.SecondaryObjects.CONTINUATION;
                c.continuationBonus = continuationBonus.getDoubleValue();
                break;
            default: break;
        }
        return c;
    }

    /**
     * Sets a calibration of the quality estimated on curated data; the object reward is set to LOG_ODDS if it was QUALITY
     */
    @Override
    public void setQualityCalibration(double q50, double slope) {
        if (ILPCosts.ObjectReward.QUALITY.equals(objectReward.getSelectedEnum())) objectReward.setSelectedEnum(ILPCosts.ObjectReward.LOG_ODDS);
        qualityThreshold.setValue(q50);
        qualitySlope.setValue(slope);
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
        if (SECONDARY.POST_STEP.equals(secondaryObjects.getSelectedEnum())) new TrackCompletion<>(problem, result, selected).fillGaps().extend(maxExtension.getIntValue());
        return new LinkingResult<>(result, selected::contains);
    }

    /**
     * Post-step of the optimization (see {@link SECONDARY#POST_STEP}): gaps of tracks are filled and tracks are extended with objects that were not kept (secondary objects of the problem and discarded objects), using links between successive frames within the maximal distance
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
        double scale = distanceScale.getDoubleValue();
        if (scale > 0) {
            res.add(h.apply(distanceScale).log(true));
            res.add(h.apply(maxDistance).relativeTo(distanceScale, maxDistance.getDoubleValue() / scale));
            if (maxGap.getIntValue() > 0) res.add(h.apply(maxDistanceGap).relativeTo(distanceScale, maxDistanceGap.getDoubleValue() / scale));
        } else {
            res.add(h.apply(maxDistance).log(true).selectedByDefault(false));
            if (maxGap.getIntValue() > 0) res.add(h.apply(maxDistanceGap).log(true).selectedByDefault(false));
        }
        res.add(h.apply(distanceWeight).range(0.01, 10).log(true).selectedByDefault(false));
        res.add(h.apply(startCost).range(0.02, 5).log(true));
        res.add(h.apply(endCost).range(0.02, 5).log(true));
        if (maxGap.getIntValue() > 0) res.add(h.apply(gapCost).range(0.005, 2).log(true));
        if (allowSplitting.getSelected()) res.add(h.apply(splitCost).range(0.02, 10).log(true));
        if (allowMerging.getSelected()) res.add(h.apply(mergeCost).range(0.02, 10).log(true));
        res.add(h.apply(qualityThreshold).selectedByDefault(false));
        if (selectObjects.getSelected()) {
            switch (objectReward.getSelectedEnum()) {
                case QUALITY:
                    res.add(h.apply(selectionReward).range(0.1, 10).log(true));
                    res.add(h.apply(qualityWeight).range(0.001, 100).log(true));
                    break;
                case LINEAR:
                    res.add(h.apply(logOddsWeight).range(0.05, 20).log(true));
                    res.add(h.apply(objectBias).range(-5, 5).log(false));
                    break;
                default:
                    res.add(h.apply(logOddsWeight).range(0.05, 20).log(true));
            }
        }
        if (linkProbabilityWeight.getDoubleValue() > 0) {
            res.add(h.apply(linkProbabilityWeight).range(0.05, 20).log(true));
            if (linkCostLogOdds.getSelected()) res.add(h.apply(linkBias).range(-5, 5).log(false));
        }
        if (!LENGTH_DISTRIBUTION.NONE.equals(lengthDistribution.getSelectedEnum())) {
            res.add(h.apply(lengthMean).log(true).selectedByDefault(false));
            res.add(h.apply(lengthSD).range(0.1, 1).log(true).selectedByDefault(false));
            res.add(h.apply(lengthWeight).range(0.01, 10).log(true).selectedByDefault(false));
        }
        if (SECONDARY.CONTINUATION.equals(secondaryObjects.getSelectedEnum())) res.add(h.apply(continuationBonus).range(0, 3).log(false));
        return res;
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{linkingParameters, distanceWeight, startCost, endCost, gapCost, selectObjectsCond, splitCost, mergeCost, maxChildren, extraChildCost, probabilityWeight, linkProbabilityWeight, linkCostLogOdds, linkBias, trackLengthParameters, trackQualityParameters, secondaryCond, solverParameters};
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
        return "Links objects by minimizing a global cost over the whole graph of candidate links at once (integer linear programming, solved with OR-Tools CP-SAT), instead of deciding frame by frame as the LAP algorithm. The global cost is the sum of the costs of the selected links (distance, gaps), of the track starts and ends, of the splits and merges, minus the rewards of the kept objects (quality).<br />Groups of objects that are not connected by any candidate link are solved independently." +
                "<br /><br />Reference: Malin-Mayor, Lambert et al., motile: Multi-Object Tracker using Integer Linear Equations";
    }
}
