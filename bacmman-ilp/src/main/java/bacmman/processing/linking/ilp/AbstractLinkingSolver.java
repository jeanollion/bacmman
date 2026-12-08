package bacmman.processing.linking.ilp;

import bacmman.data_structure.GraphObject;
import bacmman.processing.linking.BorderInfo;
import bacmman.processing.linking.CandidateGraph;
import bacmman.processing.linking.EventProbabilityProvider;
import bacmman.processing.linking.LinkingProblem;
import com.google.ortools.Loader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ForkJoinPool;

import static bacmman.processing.linking.EventProbabilityProvider.EVENT.*;

/**
 * Common part of the global linking solvers: costs of the model (see {@link ILPCosts}), decomposition into weakly connected components of the candidate graph (solved independently: exact), isolated objects, results.
 */
public abstract class AbstractLinkingSolver<S extends GraphObject<S>> {
    public final static Logger logger = LoggerFactory.getLogger(AbstractLinkingSolver.class);
    static final double SCALE = 1000;
    /** components with more nodes are solved one at a time with all threads; smaller ones in parallel with one thread each */
    static final int LARGE_COMPONENT = 2000;
    static boolean nativeLoaded = false;

    final CandidateGraph<S> graph;
    final LinkingProblem<S> problem;
    final ILPCosts costs;
    int numThreads = Runtime.getRuntime().availableProcessors();
    double timeLimit = 0, relativeGapLimit = 0;
    boolean verbose = false;
    final boolean[] selectedNodes;
    final boolean[] selectedEdges;
    /** secondary objects (see {@link ILPCosts#secondaryObjects}) */
    final boolean[] secondary;
    /** objects below the quality threshold, secondary objects included (see {@link ILPCosts#continuationBonus}) */
    final boolean[] lowQuality;
    double objective = 0;
    final double[] edgeCost;
    final double[] nodeCost;
    // decomposition into tiles (optional), and the settings of a solver of a tile
    Tiling tiling;
    /** border override (tiles: objects whose candidate links leave the tile are borders); null: borders of the problem */
    BorderInfo<S> borderInfo;
    /** track-length borders used instead of those of the problem (e.g. tiles: a track truncated by the tile is at a border), null: those of the problem */
    BorderInfo<S> lengthBorderInfo;
    /** objects that must be kept (tiles: decided by a neighbouring tile); null: none */
    boolean[] fixedNodes;
    /** required objects of the problem (see {@link bacmman.processing.linking.LinkingProblem#addRequiredObject}): kept like fixed objects */
    final boolean[] required;
    /** track state inherited by objects whose track started outside of the graph (tiles); null: none */
    Map<Integer, TrackState> initialStates;
    /** tiled components of the last call to {@link #solve()} */
    final List<TiledSolver<S>> tiledComponents = Collections.synchronizedList(new ArrayList<>());

    /**
     * State of a track at an object, inherited from objects outside of the graph (decided in another tile). Counts include the object itself
     */
    public static class TrackState {
        /** frames since the start of the track (0: the track starts at the object) */
        public final int age;
        /** the track started at a start border */
        public final boolean border;
        /** number of high-quality objects */
        public final int hqCount;
        /** Σ (quality - minimal mean quality) */
        public final double qualitySum;
        public TrackState(int age, boolean border, int hqCount, double qualitySum) {
            this.age = age;
            this.border = border;
            this.hqCount = hqCount;
            this.qualitySum = qualitySum;
        }
        @Override public String toString() {return "TrackState{age=" + age + ", border=" + border + ", hq=" + hqCount + ", q=" + qualitySum + "}";}
    }

    protected AbstractLinkingSolver(CandidateGraph<S> graph, ILPCosts costs) {
        this.graph = graph;
        this.problem = graph.problem;
        this.costs = costs;
        selectedNodes = new boolean[graph.nodes.size()];
        selectedEdges = new boolean[graph.edges.size()];
        secondary = new boolean[graph.nodes.size()];
        lowQuality = new boolean[graph.nodes.size()];
        required = new boolean[graph.nodes.size()];
        if (problem.hasRequiredObjects()) for (int v = 0; v < required.length; ++v) required[v] = problem.isRequired(graph.nodes.get(v));
        boolean q = problem.hasQuality() && Double.isFinite(problem.getQualityThreshold());
        for (int v = 0; v < secondary.length; ++v) {
            S o = graph.nodes.get(v);
            secondary[v] = costs.secondaryObjects != null && problem.isSecondary(o);
            lowQuality[v] = secondary[v] || (q && !(problem.getQuality(o) >= problem.getQualityThreshold()));
        }
        edgeCost = new double[graph.edges.size()];
        for (int e = 0; e < edgeCost.length; ++e) edgeCost[e] = edgeCost(graph.edges.get(e));
        nodeCost = new double[graph.nodes.size()];
        betweenHighQuality = betweenHighQuality();
        for (int v = 0; v < nodeCost.length; ++v) nodeCost[v] = nodeCost(v);
    }

    public AbstractLinkingSolver<S> setNumThreads(int numThreads) {
        this.numThreads = numThreads <= 0 ? Runtime.getRuntime().availableProcessors() : numThreads;
        return this;
    }

    /**
     * @param timeLimit time limit per component, in seconds. 0 = no limit
     */
    public AbstractLinkingSolver<S> setTimeLimit(double timeLimit) {
        this.timeLimit = timeLimit;
        return this;
    }

    public AbstractLinkingSolver<S> setRelativeGapLimit(double relativeGapLimit) {
        this.relativeGapLimit = relativeGapLimit;
        return this;
    }

    public AbstractLinkingSolver<S> setVerbose(boolean verbose) {
        this.verbose = verbose;
        return this;
    }

    /**
     * Optional decomposition of large connected components into tiles with margins (not globally optimal). null or mode NONE: no tiling
     */
    public AbstractLinkingSolver<S> setTiling(Tiling tiling) {
        this.tiling = tiling;
        return this;
    }

    public Tiling getTiling() {
        return tiling;
    }

    BorderInfo<S> border() {
        return borderInfo != null ? borderInfo : problem.getBorderInfo();
    }

    /** @return borders of the track-length terms (see {@link bacmman.processing.linking.LinkingProblem#getTrackLengthBorderInfo}) */
    BorderInfo<S> lengthBorder() {
        return lengthBorderInfo != null ? lengthBorderInfo : problem.getTrackLengthBorderInfo();
    }

    boolean isFixed(int v) {
        return required[v] || (fixedNodes != null && fixedNodes[v]);
    }

    TrackState initialState(int v) {
        return initialStates == null ? null : initialStates.get(v);
    }

    /**
     * @return largest inherited track age among {@param nodes} (0 if none)
     */
    int maxInheritedAge(int[] nodes) {
        if (initialStates == null) return 0;
        int res = 0;
        for (int v : nodes) {
            TrackState s = initialStates.get(v);
            if (s != null) res = Math.max(res, s.age);
        }
        return res;
    }

    /**
     * @return a solver of the same kind and with the same parameters (but no tiling) for another graph of the same problem (e.g. a tile)
     */
    abstract AbstractLinkingSolver<S> duplicate(CandidateGraph<S> graph);

    /**
     * Adds the statistics of a solver of a tile to this solver's
     */
    void mergeStatistics(AbstractLinkingSolver<S> tileSolver) {}

    void copyParameters(AbstractLinkingSolver<S> other) {
        other.numThreads = numThreads;
        other.timeLimit = timeLimit;
        other.relativeGapLimit = relativeGapLimit;
        other.verbose = verbose;
    }

    /**
     * Copies the tile settings (borders, fixed objects, inherited track states) to a solver of the same graph
     */
    void copyTileSettings(AbstractLinkingSolver<S> other) {
        other.borderInfo = borderInfo;
        other.lengthBorderInfo = lengthBorderInfo;
        other.fixedNodes = fixedNodes;
        other.initialStates = initialStates;
    }

    static synchronized void loadNative() {
        if (!nativeLoaded) {
            Loader.loadNativeLibraries();
            nativeLoaded = true;
        }
    }

    // costs
    double edgeCost(CandidateGraph.Edge e) {
        // a link at the distance scale costs distanceWeight; links across gaps use the same scale (on NestedSpotTracker curated data, normalizing them by the maximal gap distance made the global solution choose many wrong gap links: TRA 0.972 vs 0.984). Split / merge links beyond the maximal distance are normalized by the split / merge distance
        double dMax = e.eventOnly ? problem.getSplitMergeDistance() : problem.getDistanceScale();
        double distCost = Double.isFinite(dMax) && dMax > 0 ? costs.distanceWeight * e.squareDistance / (dMax * dMax) : 0;
        double bonus = costs.continuationBonus == 0 ? 0 : costs.continuationBonus * ((lowQuality[e.source] ? 1 : 0) + (lowQuality[e.target] ? 1 : 0));
        double linkCost = 0;
        if (costs.linkProbabilityWeight != 0 && problem.hasLinkProbability()) {
            double p = problem.getLinkProbability(graph.nodes.get(e.source), graph.nodes.get(e.target));
            if (!Double.isNaN(p)) {
                double pc = Math.min(1 - costs.minProbability, Math.max(costs.minProbability, p));
                if (costs.linkCostLogOdds) linkCost = -costs.linkProbabilityWeight * Math.max(-costs.maxLogOdds, Math.min(costs.maxLogOdds, Math.log(pc / (1 - pc)))) + costs.linkBias;
                else linkCost = -costs.linkProbabilityWeight * Math.log(pc);
            }
        }
        return distCost + costs.gapCost * (e.frameDiff - 1) - bonus + linkCost + problem.getLinkCostOffset(graph.nodes.get(e.source), graph.nodes.get(e.target));
    }

    /**
     * @return whether the solver must constrain secondary object {@param v}: kept only if linked (see {@link ILPCosts#secondaryObjects})
     */
    boolean isSecondary(int v) {
        return secondary[v];
    }

    boolean hasSecondary() {
        for (boolean b : secondary) if (b) return true;
        return false;
    }

    final boolean[] betweenHighQuality;

    /**
     * @return for each object, whether it can be linked (successive frames) to a high-quality object both in the previous and in the next frame; null if not used
     */
    boolean[] betweenHighQuality() {
        if (costs.contextBonus == 0 || ILPCosts.ObjectReward.QUALITY.equals(costs.objectReward) || !problem.hasQuality() || !Double.isFinite(problem.getQualityThreshold())) return null;
        int n = graph.nodes.size();
        boolean[] hqPrev = new boolean[n], hqNext = new boolean[n], hq = new boolean[n];
        for (int v = 0; v < n; ++v) hq[v] = problem.getQuality(graph.nodes.get(v)) >= problem.getQualityThreshold();
        for (CandidateGraph.Edge e : graph.edges) {
            if (e.frameDiff != 1 || e.eventOnly) continue;
            if (hq[e.source]) hqPrev[e.target] = true;
            if (hq[e.target]) hqNext[e.source] = true;
        }
        boolean[] res = new boolean[n];
        for (int v = 0; v < n; ++v) res[v] = hqPrev[v] && hqNext[v];
        return res;
    }

    /**
     * Cost of keeping object {@param v}: object reward (see {@link ILPCosts#objectReward}) × reward scale of the problem + cost offset of the problem (see {@link LinkingProblem#setObjectCostModifiers})
     */
    double nodeCost(int v) {
        S o = graph.nodes.get(v);
        double offset = problem.getObjectCostOffset(o);
        if (!costs.selectObjects) return offset;
        return problem.getRewardScale(o) * objectReward(v) + offset;
    }

    double objectReward(int v) {
        if (!ILPCosts.ObjectReward.QUALITY.equals(costs.objectReward)) {
            double logOdds = !problem.hasQuality() || !Double.isFinite(problem.getQualityThreshold()) ? Double.POSITIVE_INFINITY : costs.qualitySlope * (problem.getQuality(graph.nodes.get(v)) - problem.getQualityThreshold());
            if (Double.isNaN(logOdds)) logOdds = Double.NEGATIVE_INFINITY; // undefined quality: least likely
            if (betweenHighQuality != null && betweenHighQuality[v]) logOdds += costs.contextBonus;
            if (ILPCosts.ObjectReward.LINEAR.equals(costs.objectReward)) {
                return -(costs.objectProbabilityWeight * Math.max(-costs.maxLogOdds, Math.min(costs.maxLogOdds, logOdds)) + costs.objectBias);
            }
            if (ILPCosts.ObjectReward.LOG_ODDS.equals(costs.objectReward)) {
                double l = logOdds + Math.log(costs.missedObjectCostRatio);
                return -costs.objectProbabilityWeight * Math.max(-costs.maxLogOdds, Math.min(costs.maxLogOdds, l));
            } else {
                double p = 1 / (1 + Math.exp(-logOdds));
                return -costs.objectProbabilityWeight * ((1 + costs.missedObjectCostRatio) * p - 1);
            }
        }
        double c = -costs.selectionReward;
        if (problem.hasQuality() && Double.isFinite(problem.getQualityThreshold())) {
            c += costs.qualityWeight * (problem.getQualityThreshold() - problem.getQuality(graph.nodes.get(v)));
        }
        return c;
    }

    double eventCost(int v, boolean forward, EventProbabilityProvider.EVENT event, int frameDiff) {
        EventProbabilityProvider<S> prov = problem.getEventProbabilities();
        if (prov == null || costs.probabilityWeight == 0) return 0;
        double p = prov.probability(graph.nodes.get(v), forward, event, frameDiff);
        if (Double.isNaN(p)) return 0;
        return -costs.probabilityWeight * Math.log(Math.max(costs.minProbability, p));
    }

    double appearCost(int v) {
        BorderInfo<S> border = border();
        if (border.isStartBorder(graph.nodes.get(v))) return 0; // objects may exist before: neither start cost nor "no link" probability
        return costs.startCost + eventCost(v, false, NONE, 0);
    }

    double disappearCost(int v) {
        BorderInfo<S> border = border();
        if (border.isEndBorder(graph.nodes.get(v))) return 0;
        return costs.endCost + eventCost(v, true, NONE, 0);
    }

    static long scale(double cost) {
        return Math.round(cost * SCALE);
    }

    /**
     * Solves the problem. Results are then available with {@link #isNodeSelected} and {@link #isEdgeSelected}
     */
    public void solve() {
        loadNative();
        List<int[]> components = graph.connectedComponents();
        List<int[]> small = new ArrayList<>(), large = new ArrayList<>();
        List<TiledSolver<S>> tiled = new ArrayList<>();
        for (int[] c : components) {
            TiledSolver<S> ts = tiling != null && tiling.isTiled(this, c) ? new TiledSolver<>(this, c) : null;
            if (ts != null && ts.prepare()) tiled.add(ts); // components that fit in one tile are solved as usual
            else if (c.length == 1) solveSingleton(c[0]);
            else if (c.length > LARGE_COMPONENT) large.add(c);
            else small.add(c);
        }
        if (!small.isEmpty()) {
            if (numThreads > 1 && small.size() > 1) {
                ForkJoinPool pool = new ForkJoinPool(numThreads);
                try {
                    pool.submit(() -> small.parallelStream().forEach(c -> solveComponent(c, 1))).get();
                } catch (InterruptedException | ExecutionException ex) {
                    throw new RuntimeException(ex.getCause() == null ? ex : ex.getCause());
                } finally {
                    pool.shutdown();
                }
            } else small.forEach(c -> solveComponent(c, numThreads));
        }
        large.forEach(c -> solveComponent(c, numThreads));
        tiledComponents.clear();
        for (TiledSolver<S> ts : tiled) {
            ts.solve();
            tiledComponents.add(ts);
        }
        logger.debug("{}: linking {} objects, {} candidate links, {} components ({} large, {} tiled), objective: {}", getClass().getSimpleName(), graph.nodes.size(), graph.edges.size(), components.size(), large.size(), tiled.size(), objective);
    }

    /**
     * An isolated object is kept if its total cost (object, start, end, track length of 1) is negative and it satisfies the hard track-level rules
     */
    void solveSingleton(int v) {
        double c = solveSingletonValue(v);
        if (selectedNodes[v]) addObjective(c);
    }

    /**
     * Decides an isolated object (recorded in selectedNodes)
     * @return its cost if kept, 0 otherwise
     */
    double solveSingletonValue(int v) {
        S o = graph.nodes.get(v);
        boolean border = lengthBorder().isStartBorder(o) || lengthBorder().isEndBorder(o);
        double c = nodeCost[v] + appearCost(v) + disappearCost(v) + trackLengthCost(1, border);
        boolean violates = hardRules() && (
                (costs.minTrackLength > 1 && !border)
                || costs.minHighQualityObjects > (problem.isHighQuality(o) ? 1 : 0)
                || (!Double.isNaN(costs.minMeanQuality) && problem.hasQuality() && problem.getQuality(o) < costs.minMeanQuality));
        boolean keep = isFixed(v) || (!secondary[v] && (!costs.selectObjects || (c < 0 && !violates))); // an isolated secondary object is never kept
        selectedNodes[v] = keep;
        return keep ? c : 0;
    }

    /**
     * Hard track-level rules are only applied when objects can be discarded (otherwise an isolated object could make the problem infeasible)
     */
    boolean hardRules() {
        return costs.selectObjects;
    }

    double trackLengthCost(int length, boolean border) {
        if (costs.trackLength == null || costs.trackLengthWeight == 0) return 0;
        double c = border ? costs.trackLength.tooLongCost(length) : costs.trackLength.cost(length);
        return Math.min(costs.maxTrackLengthCost, costs.trackLengthWeight * c);
    }

    /**
     * Largest age state represented: beyond it, ages are merged into a saturated state whose cost is the cost of its first age.
     * With a hard maximal length, the last state is maxLength - 1 and no transition goes beyond.
     */
    int maxAgeState(int frameSpan) {
        if (costs.maxTrackLength > 0) return Math.min(frameSpan, costs.maxTrackLength - 1);
        int needed = hardRules() && costs.minTrackLength > 1 ? costs.minTrackLength - 1 : 0;
        if (costs.trackLength != null && costs.trackLengthWeight != 0) {
            int sat = -1;
            int limit = Math.max(costs.trackLength.getMaxLength(), frameSpan + 1);
            for (int length = costs.trackLength.getMode(); length <= limit; ++length) { // first length beyond the mode where both costs reach the cap
                if (trackLengthCost(length, false) >= costs.maxTrackLengthCost && trackLengthCost(length, true) >= costs.maxTrackLengthCost) {
                    sat = length - 1;
                    break;
                }
            }
            needed = Math.max(needed, sat >= 0 ? sat : costs.trackLength.getMaxLength() - 1);
        }
        return Math.min(frameSpan, needed);
    }

    synchronized void addObjective(double c) {
        objective += c;
    }

    /**
     * Solves a component and records selected nodes and edges, and its objective with {@link #addObjective}
     * @param nodes node indices of the component (at least 2)
     * @param workers number of threads for this component
     */
    abstract void solveComponent(int[] nodes, int workers);

    /** shared watcher of the CP-SAT searches of cancellable problems (see {@link LinkingProblem#setCancellation}) */
    static final java.util.concurrent.ScheduledExecutorService CANCELLATION_WATCHER = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "LinkingCancellationWatcher");
        t.setDaemon(true);
        return t;
    });

    /**
     * Solves {@param model} with {@param cp}: when the problem is cancellable (e.g. parameter optimization), the search is stopped when it is cancelled, and {@link bacmman.processing.optimization.OptimizationCancelledException} is thrown
     */
    com.google.ortools.sat.CpSolverStatus solveCancellable(com.google.ortools.sat.CpSolver cp, com.google.ortools.sat.CpModel model) {
        if (!problem.isCancellable()) return cp.solve(model);
        java.util.concurrent.ScheduledFuture<?> watch = CANCELLATION_WATCHER.scheduleAtFixedRate(() -> {
            if (problem.isCancelled()) cp.stopSearch();
        }, 200, 200, java.util.concurrent.TimeUnit.MILLISECONDS);
        try {
            return cp.solve(model);
        } finally {
            watch.cancel(false);
            problem.checkCancelled();
        }
    }

    /**
     * Adds costs to objects and links before {@link #solve()}, e.g. the opposite of the errors for loss-augmented inference (structured learning)
     * @param node added to the cost of each object (graph index), null: none
     * @param edge added to the cost of each link (graph index), null: none
     */
    public void addCostOffsets(double[] node, double[] edge) {
        if (node != null) for (int v = 0; v < nodeCost.length; ++v) nodeCost[v] += node[v];
        if (edge != null) for (int e = 0; e < edgeCost.length; ++e) edgeCost[e] += edge[e];
    }

    public boolean isNodeSelected(int v) {
        return selectedNodes[v];
    }

    public boolean isEdgeSelected(int e) {
        return selectedEdges[e];
    }

    public double getEdgeCost(int e) {
        return edgeCost[e];
    }

    /**
     * @return value of the objective (sum over components)
     */
    public double getObjective() {
        return objective;
    }

    public Set<S> getSelectedObjects() {
        Set<S> res = new HashSet<>();
        for (int v = 0; v < selectedNodes.length; ++v) if (selectedNodes[v]) res.add(graph.nodes.get(v));
        return res;
    }

    public List<CandidateGraph.Edge> getSelectedEdges() {
        List<CandidateGraph.Edge> res = new ArrayList<>();
        for (int e = 0; e < selectedEdges.length; ++e) if (selectedEdges[e]) res.add(graph.edges.get(e));
        return res;
    }
}
