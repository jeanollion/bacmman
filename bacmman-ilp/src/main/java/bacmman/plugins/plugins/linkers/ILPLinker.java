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

import java.util.EnumSet;
import java.util.Set;

/**
 * {@link Linker} that selects links and objects of the whole graph at once, by minimizing a global cost with integer linear programming (OR-Tools CP-SAT).
 */
public class ILPLinker implements Linker, Hint, MultiThreaded {
    public final static Logger logger = LoggerFactory.getLogger(ILPLinker.class);
    static final String UNIT = "<br />Unit: cost of a link between successive frames at the maximal distance";

    BoundedNumberParameter distanceWeight = new BoundedNumberParameter("Distance Cost", 3, 1, 0, null).setEmphasized(true).setHint("Cost of a link between successive frames at the maximal linking distance. A link at distance d costs this value × (d / maximal distance)². It is the unit of all other costs");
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
    ConditionalParameter<Boolean> selectObjectsCond = new ConditionalParameter<>(selectObjects).setActionParameters(true, selectionReward, qualityWeight);
    BoundedNumberParameter probabilityWeight = new BoundedNumberParameter("Event Probability Weight", 3, 1, 0, null).setHint("Only used when the tracker provides probabilities of link events (e.g. predicted by a neural network): each event (no link, one link, several links, before and after each object) costs this value × -log(probability)" + UNIT);
    // track length
    static final String TRACK_DEF = "<br />A track is a sequence of linked objects without split or merge (gaps allowed); its length is counted in frames, gaps included. A track ends at a split or merge, and a new one starts after it";
    BoundedNumberParameter minTrackLength = new BoundedNumberParameter("Min. Track Length", 0, 0, 0, null).setHint("Hard minimal track length (frames). 0: no limit.<br />Not applied to tracks that start at the first frame of the parent track, or end at its last frame (objects may exist before / after). Only applied if <em>Select Objects</em> is set" + TRACK_DEF);
    BoundedNumberParameter maxTrackLength = new BoundedNumberParameter("Max. Track Length", 0, 0, 0, null).setHint("Hard maximal track length (frames). 0: no limit. Applied to all tracks" + TRACK_DEF);
    public enum LENGTH_DISTRIBUTION {NONE, GAUSSIAN, LOG_NORMAL, GAMMA}
    EnumChoiceParameter<LENGTH_DISTRIBUTION> lengthDistribution = new EnumChoiceParameter<>("Expected Track Length", LENGTH_DISTRIBUTION.values(), LENGTH_DISTRIBUTION.NONE).setHint("Soft cost on track lengths: a track of length L costs weight × (-log p(L) + log p(most likely length)), where p is the chosen distribution. For instance, with an expected length of 20 frames, a track of 40 frames is likely to be split in two.<br />Tracks that start at the first frame of the parent track, or end at its last frame, are only penalized for being too long<ul><li>GAUSSIAN: symmetric</li><li>LOG_NORMAL, GAMMA: right-skewed (long tracks are less penalized than short ones), e.g. cell-cycle durations</li></ul>" + TRACK_DEF);
    BoundedNumberParameter lengthMean = new BoundedNumberParameter("Mean Length", 1, 20, 1, null).setHint("Mean track length (frames)");
    BoundedNumberParameter lengthSD = new BoundedNumberParameter("Standard Deviation", 1, 5, 0.1, null).setHint("Standard deviation of the track length (frames)");
    BoundedNumberParameter lengthWeight = new BoundedNumberParameter("Weight", 3, 1, 0, null).setHint("Weight of the track-length cost" + UNIT);
    BoundedNumberParameter lengthMaxCost = new BoundedNumberParameter("Max. Cost", 3, 10, 0, null).setHint("The track-length cost of a track is capped to this value" + UNIT);
    ConditionalParameter<LENGTH_DISTRIBUTION> lengthDistributionCond = new ConditionalParameter<>(lengthDistribution)
            .setActionParameters(LENGTH_DISTRIBUTION.GAUSSIAN, lengthMean, lengthSD, lengthWeight, lengthMaxCost)
            .setActionParameters(LENGTH_DISTRIBUTION.LOG_NORMAL, lengthMean, lengthSD, lengthWeight, lengthMaxCost)
            .setActionParameters(LENGTH_DISTRIBUTION.GAMMA, lengthMean, lengthSD, lengthWeight, lengthMaxCost);
    GroupParameter trackLengthParameters = new GroupParameter("Track Length", minTrackLength, maxTrackLength, lengthDistributionCond).setHint("Constraints and costs on the length of tracks" + TRACK_DEF);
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
        probabilityWeight.setValue(c.probabilityWeight);
        minTrackLength.setValue(c.minTrackLength);
        maxTrackLength.setValue(c.maxTrackLength);
        lengthWeight.setValue(c.trackLengthWeight);
        lengthMaxCost.setValue(c.maxTrackLengthCost);
        if (c.trackLength == null) lengthDistribution.setSelectedEnum(LENGTH_DISTRIBUTION.NONE);
        minHQObjects.setValue(c.minHighQualityObjects);
        useMinMeanQuality.setSelected(!Double.isNaN(c.minMeanQuality));
        if (!Double.isNaN(c.minMeanQuality)) minMeanQuality.setValue(c.minMeanQuality);
        forbidLQGapExtremities.setSelected(c.forbidLowQualityGapExtremities);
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
        double mean = lengthMean.getDoubleValue(), sd = lengthSD.getDoubleValue();
        int maxL = maxTrackLength.getIntValue() > 0 ? maxTrackLength.getIntValue() : (int) Math.ceil(mean + 10 * sd);
        switch (lengthDistribution.getSelectedEnum()) {
            case GAUSSIAN: return TrackLengthDistribution.gaussian(mean, sd, maxL);
            case LOG_NORMAL: return TrackLengthDistribution.logNormal(mean, sd, maxL);
            case GAMMA: return TrackLengthDistribution.gamma(mean, sd, maxL);
            case NONE:
            default: return null;
        }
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
        c.probabilityWeight = probabilityWeight.getDoubleValue();
        c.minTrackLength = minTrackLength.getIntValue();
        c.maxTrackLength = maxTrackLength.getIntValue();
        c.trackLength = getTrackLengthDistribution();
        c.trackLengthWeight = lengthWeight.getDoubleValue();
        c.maxTrackLengthCost = lengthMaxCost.getDoubleValue();
        c.minHighQualityObjects = minHQObjects.getIntValue();
        c.minMeanQuality = useMinMeanQuality.getSelected() ? minMeanQuality.getDoubleValue() : Double.NaN;
        c.forbidLowQualityGapExtremities = forbidLQGapExtremities.getSelected();
        return c;
    }

    @Override
    public EnumSet<FEATURE> supportedFeatures() {
        return EnumSet.of(FEATURE.GAPS, FEATURE.SPLIT_MERGE, FEATURE.OBJECT_SELECTION, FEATURE.TRACK_LENGTH, FEATURE.EVENT_PROBABILITIES, FEATURE.TRACK_QUALITY_RULES, FEATURE.PINNED_LINKS);
    }

    @Override
    public <S extends GraphObject<S>> LinkingResult<S> link(LinkingProblem<S> problem) {
        CandidateGraph<S> graph = new CandidateGraph<>(problem, false);
        AbstractLinkingSolver<S> solver = METHOD.COLUMN_GENERATION.equals(method.getSelectedEnum()) ? new ColumnGenerationSolver<S>(graph, getCosts()).setMaxRounds(maxRounds.getIntValue()) : new ILPSolver<S>(graph, getCosts());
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
        return new LinkingResult<>(result, selected::contains);
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{distanceWeight, startCost, endCost, gapCost, selectObjectsCond, splitCost, mergeCost, maxChildren, extraChildCost, probabilityWeight, trackLengthParameters, trackQualityParameters, solverParameters};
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
