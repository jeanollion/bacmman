package bacmman.processing.linking.ilp;

import bacmman.data_structure.GraphObject;
import bacmman.processing.linking.BorderInfo;
import bacmman.processing.linking.CandidateGraph;
import com.google.ortools.linearsolver.MPConstraint;
import com.google.ortools.linearsolver.MPObjective;
import com.google.ortools.linearsolver.MPSolver;
import com.google.ortools.linearsolver.MPVariable;
import com.google.ortools.sat.*;

import java.util.*;
import java.util.stream.Collectors;

import static bacmman.processing.linking.EventProbabilityProvider.EVENT.*;

/**
 * Global linking by column generation: a track (sequence of objects linked by continuation links, no split or merge inside, gaps allowed) is a variable, whose cost is computed exactly. Track-level terms (track length with border asymmetry, track quality rules) only define the cost and the feasibility of a track, so they do not weaken the linear relaxation.
 * <p><b>Master problem</b> (per weakly connected component): binary λ_P for each generated track P; each object in at most one track (exactly one if objects cannot be discarded); split / merge links w_e between the end of a track and the start of another (successive frames only), with split s_u / merge m_v indicators (same rules as {@link ILPSolver}); track start a_v (no split / merge link before) and end d_v costs; pinned links must be selected.</p>
 * <p><b>Pricing</b>: shortest path over states (object, age, start-border flag[, number of high-quality objects][, last link across a gap]) along candidate links, with the duals of the linear master: all track starts at once, cost proportional to #links × #states. Minimal mean quality is handled with Pareto labels (cost, Σ quality − min).</p>
 * <p><b>Price-and-branch</b>: the linear master is solved with GLOP and tracks of negative reduced cost are added until none is found (the linear optimum is then a lower bound of the optimal cost); then the integer master is solved with CP-SAT over the generated tracks, starting from the solution of the compact model without track-level terms. The result is a heuristic: tracks that are not generated cannot be selected.</p>
 */
public class ColumnGenerationSolver<S extends GraphObject<S>> extends AbstractLinkingSolver<S> {
    int maxRounds = 200;
    int maxColumnsPerRound = 0; // 0 = number of objects of the component
    int maxParetoLabels = 4;
    double relativeGapTolerance = 1e-3;
    double smoothing = 0.5; // weight of the stability center in dual smoothing (0 = none)
    static final double EPS = 1e-6;
    static final double PIN_SLACK_COST = 1000;
    /** largest reduced-cost threshold used to select the tracks of the integer master */
    static final double MAX_RC_FILTER = 2;
    double lastLowerBound = Double.NaN, lastIntegerCost = Double.NaN;
    int lastColumns, lastRounds;
    boolean lastConverged;

    public ColumnGenerationSolver(CandidateGraph<S> graph, ILPCosts costs) {
        super(graph, costs);
        if (hasSecondary()) throw new IllegalArgumentException("secondary objects (gap filling / continuation) are only supported by the compact method");
        if (graph.problem.hasCoverGroups()) throw new UnsupportedOperationException("Segmentation alternatives (cover groups) are only supported by the compact model (ILPSolver)");
        if (graph.problem.hasRequiredObjects()) throw new UnsupportedOperationException("Required objects are only supported by the compact model (ILPSolver)");
    }

    @Override
    ColumnGenerationSolver<S> duplicate(CandidateGraph<S> graph) {
        ColumnGenerationSolver<S> res = new ColumnGenerationSolver<>(graph, costs);
        copyParameters(res);
        res.maxRounds = maxRounds;
        res.maxColumnsPerRound = maxColumnsPerRound;
        res.maxParetoLabels = maxParetoLabels;
        res.relativeGapTolerance = relativeGapTolerance;
        res.smoothing = smoothing;
        res.masterTimeLimit = masterTimeLimit;
        return res;
    }

    @Override
    void mergeStatistics(AbstractLinkingSolver<S> tileSolver) {
        if (tileSolver instanceof ColumnGenerationSolver) stats.merge(((ColumnGenerationSolver<S>) tileSolver).stats);
    }

    /** cumulated statistics over components */
    static class Stats {
        long components, objects, base, lp, pricing, integer, rounds, columns, integralLP, fallbacks;
        synchronized void integralLP() {++integralLP;}
        synchronized void fallback() {++fallbacks;}
        synchronized void merge(Stats o) {
            synchronized (o) {
                components += o.components;
                objects += o.objects;
                maxComponent = Math.max(maxComponent, o.maxComponent);
                base += o.base;
                lp += o.lp;
                pricing += o.pricing;
                integer += o.integer;
                rounds += o.rounds;
                columns += o.columns;
                integralLP += o.integralLP;
                fallbacks += o.fallbacks;
            }
        }
        int maxComponent;
        synchronized void add(int n, long base, long lp, long pricing, long integer, long rounds, long columns) {
            ++components;
            objects += n;
            maxComponent = Math.max(maxComponent, n);
            this.base += base;
            this.lp += lp;
            this.pricing += pricing;
            this.integer += integer;
            this.rounds += rounds;
            this.columns += columns;
        }
        @Override public synchronized String toString() {
            return String.format("%d components (%d objects, largest %d, %d with integral linear optimum, %d solved by the base solution as fallback): time base+setup %dms, LP %dms, pricing %dms, integer %dms (cumulated over threads); rounds %d, columns %d", components, objects, maxComponent, integralLP, fallbacks, base, lp, pricing, integer, rounds, columns);
        }
    }
    final Stats stats = new Stats();
    /** time limit of each integer master (seconds); NaN: the time limit of the solver (remaining time of the component). For tests */
    double masterTimeLimit = Double.NaN;

    /**
     * @return number of components solved by the fallback (base compact solution, repaired for hard track-level rules) because the linear or integer master was not solved
     */
    public long getFallbackCount() {
        return stats.fallbacks;
    }

    @Override
    public void solve() {
        long t0 = System.currentTimeMillis();
        super.solve();
        if (verbose || logger.isDebugEnabled()) logger.info("column generation total: {}ms, {}", System.currentTimeMillis() - t0, stats);
    }

    /**
     * @param tolerance column generation stops when (linear value - Lagrangian lower bound) ≤ tolerance × max(1, |linear value|)
     */
    public ColumnGenerationSolver<S> setRelativeGapTolerance(double tolerance) {
        this.relativeGapTolerance = tolerance;
        return this;
    }

    /**
     * @param smoothing weight of the stability center in dual smoothing, in [0, 1). 0: no smoothing
     */
    public ColumnGenerationSolver<S> setSmoothing(double smoothing) {
        this.smoothing = smoothing;
        return this;
    }

    public ColumnGenerationSolver<S> setMaxRounds(int maxRounds) {
        this.maxRounds = maxRounds;
        return this;
    }

    /** a track: node and continuation-edge indices (global), cost without duals */
    static class Track {
        final int[] nodes, edges;
        final double cost;
        final List<Integer> key;
        Track(int[] nodes, int[] edges, double cost) {
            this.nodes = nodes;
            this.edges = edges;
            this.cost = cost;
            List<Integer> k = new ArrayList<>(nodes.length);
            for (int n : nodes) k.add(n);
            this.key = k;
        }
        int first() {return nodes[0];}
        int last() {return nodes[nodes.length - 1];}
    }

    // per-solver caches
    double continuationCost(int e) {
        CandidateGraph.Edge ed = graph.edges.get(e);
        return edgeCost[e] + eventCost(ed.source, true, SINGLE, ed.frameDiff) + eventCost(ed.target, false, SINGLE, ed.frameDiff);
    }

    // borders of track-length rules and costs
    boolean startBorder(int v) {
        return lengthBorder().isStartBorder(graph.nodes.get(v));
    }

    boolean endBorder(int v) {
        return lengthBorder().isEndBorder(graph.nodes.get(v));
    }

    boolean hq(int v) {
        return problem.isHighQuality(graph.nodes.get(v));
    }

    double qualityDelta(int v) {
        return problem.hasQuality() && !Double.isNaN(costs.minMeanQuality) ? problem.getQuality(graph.nodes.get(v)) - costs.minMeanQuality : 0;
    }

    boolean meanQualityRule() {
        return hardRules() && problem.hasQuality() && !Double.isNaN(costs.minMeanQuality);
    }

    boolean lqGapRule() {
        return hardRules() && problem.hasQuality() && costs.forbidLowQualityGapExtremities;
    }

    /**
     * @return whether a track satisfies the hard track-level rules
     */
    boolean feasible(int[] nodes, int[] edges) {
        if (nodes.length == 0) return false;
        int first = nodes[0], last = nodes[nodes.length - 1];
        TrackState st = initialState(first);
        int length = length(nodes);
        if (costs.maxTrackLength > 0 && length > costs.maxTrackLength) return false;
        if (!hardRules()) return true;
        boolean border = (st != null ? st.border : startBorder(first)) || endBorder(last);
        if (costs.minTrackLength > 1 && !border && length < costs.minTrackLength) return false;
        if (costs.minHighQualityObjects > 0) {
            long n = Arrays.stream(nodes).filter(this::hq).count();
            if (st != null) n += st.hqCount - (hq(first) ? 1 : 0);
            if (n < costs.minHighQualityObjects) return false;
        }
        if (meanQualityRule()) {
            double q = Arrays.stream(nodes).mapToDouble(this::qualityDelta).sum();
            if (st != null) q += st.qualitySum - qualityDelta(first);
            if (q < -EPS) return false;
        }
        if (lqGapRule() && edges.length > 0) {
            if (!hq(first) && (st == null || st.age == 0) && graph.edges.get(edges[0]).frameDiff > 1) return false;
            if (!hq(last) && graph.edges.get(edges[edges.length - 1]).frameDiff > 1) return false;
        }
        return true;
    }

    double trackCost(int[] nodes, int[] edges) {
        double c = 0;
        for (int v : nodes) c += nodeCost[v];
        for (int e : edges) c += continuationCost(e);
        int first = nodes[0], last = nodes[nodes.length - 1];
        TrackState st = initialState(first);
        c += trackLengthCost(length(nodes), (st != null ? st.border : startBorder(first)) || endBorder(last));
        return c;
    }

    /**
     * @return length of a track in frames, including the inherited age of its first object (track started outside of the graph)
     */
    int length(int[] nodes) {
        int first = nodes[0], last = nodes[nodes.length - 1];
        TrackState st = initialState(first);
        return graph.nodes.get(last).getFrame() - graph.nodes.get(first).getFrame() + 1 + (st != null ? st.age : 0);
    }

    Track track(int[] nodes, int[] edges) {
        return new Track(nodes, edges, trackCost(nodes, edges));
    }

    /**
     * Event (split / merge) links of a component: successive frames, and the source may split or the target may merge
     */
    class EventStructure {
        final List<Integer> eventEdges = new ArrayList<>();
        final Set<Integer> splitNodes = new HashSet<>(), mergeNodes = new HashSet<>();
        final Map<Integer, List<Integer>> eventIn = new HashMap<>(), eventOut = new HashMap<>();
        EventStructure(int[] nodes) {
            if (problem.allowSplit()) for (int v : nodes) if (Arrays.stream(graph.outgoing(v)).filter(e -> graph.edges.get(e).frameDiff == 1).count() >= 2) splitNodes.add(v);
            if (problem.allowMerge()) for (int v : nodes) if (Arrays.stream(graph.incoming(v)).filter(e -> graph.edges.get(e).frameDiff == 1).count() >= 2) mergeNodes.add(v);
            for (int v : nodes) {
                for (int e : graph.outgoing(v)) {
                    CandidateGraph.Edge ed = graph.edges.get(e);
                    if (ed.frameDiff != 1) continue;
                    if (!splitNodes.contains(ed.source) && !mergeNodes.contains(ed.target)) continue;
                    eventEdges.add(e);
                    eventOut.computeIfAbsent(ed.source, k -> new ArrayList<>()).add(e);
                    eventIn.computeIfAbsent(ed.target, k -> new ArrayList<>()).add(e);
                }
            }
        }
    }

    @Override
    void solveComponent(int[] nodes, int workers) {
        problem.checkCancelled(); // e.g. cancelled parameter optimization
        long tStart = System.currentTimeMillis();
        EventStructure ev = new EventStructure(nodes);
        List<Integer> pinned = new ArrayList<>();
        for (int v : nodes) for (int e : graph.outgoing(v)) if (graph.edges.get(e).pinned) pinned.add(e);
        // initial columns: compact model without track-level terms
        ILPCosts baseCosts = costs.duplicate();
        baseCosts.minTrackLength = 0;
        baseCosts.maxTrackLength = 0;
        baseCosts.trackLength = null;
        baseCosts.minHighQualityObjects = 0;
        baseCosts.minMeanQuality = Double.NaN;
        baseCosts.forbidLowQualityGapExtremities = false;
        ILPSolver<S> base = new ILPSolver<>(graph, baseCosts).setLPPresolveMinNodes(2); // the relaxation is usually integral: cheaper than CP-SAT even for small components
        base.timeLimit = timeLimit;
        copyTileSettings(base);
        try {
            base.solveComponent(nodes, workers);
        } catch (RuntimeException ex) { // no solution within the time limit: the base solution is needed (initial columns and fallback), solve it without limit (the LP presolve is exact and usually fast)
            logger.warn("Column generation: base solution not found within the time limit for a component of {} objects ({}): solved without time limit", nodes.length, ex.getMessage());
            base.timeLimit = 0;
            base.solveComponent(nodes, workers);
        }
        if (!costs.hasTrackLevelTerms()) { // the compact solution is optimal: nothing to generate
            for (int v : nodes) if (base.isNodeSelected(v)) selectedNodes[v] = true;
            for (int v : nodes) for (int e : graph.outgoing(v)) if (base.isEdgeSelected(e)) selectedEdges[e] = true;
            addObjective(base.getObjective());
            return;
        }
        Map<List<Integer>, Track> columns = new LinkedHashMap<>();
        Set<Integer> baseEventEdges = new HashSet<>();
        List<Track> baseTracks = extractTracks(base, nodes, ev, baseEventEdges);
        for (Track t : baseTracks) columns.putIfAbsent(t.key, t);
        for (Track t : segments(baseTracks, 20 * nodes.length)) columns.putIfAbsent(t.key, t);
        for (int v : nodes) { // singletons
            Track t = track(new int[]{v}, new int[0]);
            if (feasible(t.nodes, t.edges) || isFixed(v)) columns.putIfAbsent(t.key, t); // an object that must be kept is always covered
        }
        List<Track> initial = new ArrayList<>(columns.values());
        // linear master
        Master lp = new Master(nodes, ev, pinned, false);
        for (Track t : columns.values()) lp.addColumn(t);
        int maxCols = maxColumnsPerRound > 0 ? maxColumnsPerRound : Math.max(10, nodes.length);
        int maxLPColumns = Math.max(2000, 4 * nodes.length);
        Pricing pricing = new Pricing(nodes, ev);
        int round = 0, rebuilds = 0;
        boolean converged = false;
        double lpValue = Double.NaN;
        long tLP = 0, tPricing = 0, t0 = System.currentTimeMillis();
        double lowerBound = Double.NEGATIVE_INFINITY;
        Duals duals = null, center = null;
        while (round < maxRounds) {
            problem.checkCancelled();
            if (timeLimit > 0 && System.currentTimeMillis() - tStart > timeLimit * 1000) {
                logger.warn("Column generation: time limit reached during track generation for a component of {} objects (round {}): the integer master uses the tracks generated so far", nodes.length, round);
                break;
            }
            ++round;
            long ta = System.currentTimeMillis();
            MPSolver.ResultStatus status = lp.solver.solve();
            long tb = System.currentTimeMillis();
            tLP += tb - ta;
            if (!MPSolver.ResultStatus.OPTIMAL.equals(status)) {
                logger.warn("Column generation: linear master not solved ({}) for a component of {} objects: fallback on the base solution", status, nodes.length);
                lp.solver.delete();
                fallback(base, nodes, t0 - tStart, tLP, tPricing, round, columns.size());
                return;
            }
            lpValue = lp.solver.objective().value();
            duals = new Duals(lp, nodes);
            List<Track> newCols = pricing.price(duals, maxCols, lp.keys);
            // Lagrangian bound: z* ≥ z_LP + Σ_v min(0, best reduced cost of a track ending at v) (each object ends at most one track)
            double lb = lpValue + pricing.lastNegativeRCSum;
            if (lb > lowerBound) {
                lowerBound = lb;
                center = duals;
            }
            if (smoothing > 0 && center != duals && !newCols.isEmpty()) { // dual smoothing (Wentges): also price with duals pulled towards the stability center (duals of the best bound)
                Set<List<Integer>> exclude = new HashSet<>(lp.keys);
                for (Track t : newCols) exclude.add(t.key);
                List<Track> smoothed = pricing.price(Duals.blend(center, duals, smoothing), maxCols, exclude);
                newCols.addAll(smoothed);
            }
            tPricing += System.currentTimeMillis() - tb;
            if (newCols.isEmpty() || lpValue - lowerBound <= relativeGapTolerance * Math.max(1, Math.abs(lpValue))) {
                converged = true;
                break;
            }
            for (Track t : newCols) columns.putIfAbsent(t.key, t);
            if (lp.tracks.size() + newCols.size() > maxLPColumns) { // rebuild the linear master with the most promising columns
                final Duals d = duals;
                // keep: tracks of the current linear solution, initial tracks (base solution, singletons), new tracks, then the lowest reduced costs
                Map<List<Integer>, Track> keep = new LinkedHashMap<>();
                for (Track t : lp.usedTracks()) keep.put(t.key, t);
                for (Track t : initial) keep.putIfAbsent(t.key, t);
                for (Track t : newCols) keep.putIfAbsent(t.key, t);
                Iterator<Track> it = columns.values().stream().sorted(Comparator.comparingDouble(t -> reducedCost(t, d))).iterator();
                while (keep.size() < maxLPColumns / 2 && it.hasNext()) {
                    Track t = it.next();
                    keep.putIfAbsent(t.key, t);
                }
                lp.solver.delete();
                lp = new Master(nodes, ev, pinned, false);
                for (Track t : keep.values()) lp.addColumn(t);
                ++rebuilds;
            } else for (Track t : newCols) lp.addColumn(t);
        }
        if (Double.isNaN(lpValue)) { // no linear master solved (time limit)
            lp.solver.delete();
            fallback(base, nodes, t0 - tStart, tLP, tPricing, round, columns.size());
            return;
        }
        if (converged && lp.isIntegral()) { // the linear optimum is integral: optimal among all tracks, within the gap tolerance of the bound
            lp.recordLinearSolution();
            double value = lp.solver.objective().value();
            lp.solver.delete();
            addObjective(value);
            stats.add(nodes.length, t0 - tStart, tLP, tPricing, 0, round, columns.size());
            stats.integralLP();
            synchronized (this) {
                lastLowerBound = lowerBound;
                lastIntegerCost = value;
                lastColumns = columns.size();
                lastRounds = round;
                lastConverged = true;
            }
            return;
        }
        lp.solver.delete();
        // integer master, with reduced-cost filtering: a track P can be part of a solution of cost ≤ UB only if rc(P) ≤ UB - LB
        final Duals d = duals;
        long tc = System.currentTimeMillis();
        double gap = Math.max(0, lpValue - lowerBound);
        double threshold1 = Math.min(MAX_RC_FILTER, Math.max(0.5, 5 * gap));
        Set<List<Integer>> baseKeys = baseTracks.stream().map(t -> t.key).collect(Collectors.toSet());
        List<Track> phase1 = columns.values().stream().filter(t -> baseKeys.contains(t.key) || (!costs.selectObjects && t.nodes.length == 1) || reducedCost(t, d) <= threshold1).collect(Collectors.toList());
        Master ip = new Master(nodes, ev, pinned, true);
        for (Track t : phase1) ip.addColumn(t);
        ip.hint(baseTracks, baseEventEdges);
        if (!ip.solveInteger(workers, false, integerTimeLimit(tStart))) {
            logger.warn("Column generation: integer master not solved ({}) for a component of {} objects: fallback on the base solution", ip.status, nodes.length);
            fallback(base, nodes, t0 - tStart, tLP, tPricing, round, columns.size());
            return;
        }
        int ipColumns = phase1.size();
        double threshold2 = ip.objective - lowerBound;
        if (threshold2 > threshold1 + EPS && threshold2 <= MAX_RC_FILTER) { // otherwise the bound is too weak for the filter to be selective: the solution over the phase-1 tracks is kept (not certified)
            List<Track> phase2 = columns.values().stream().filter(t -> baseKeys.contains(t.key) || (!costs.selectObjects && t.nodes.length == 1) || reducedCost(t, d) <= threshold2 + EPS).collect(Collectors.toList());
            if (phase2.size() > phase1.size()) {
                Master ip1 = ip;
                ip = new Master(nodes, ev, pinned, true);
                for (Track t : phase2) ip.addColumn(t);
                ip.hint(ip1.selectedTracks(), ip1.selectedEvents());
                if (ip.solveInteger(workers, false, integerTimeLimit(tStart))) ipColumns = phase2.size();
                else { // keep the phase-1 solution
                    logger.warn("Column generation: integer master (phase 2) not solved ({}) for a component of {} objects: phase-1 solution kept", ip.status, nodes.length);
                    ip = ip1;
                }
            }
        }
        ip.recordSolution();
        long tIP = System.currentTimeMillis() - tc;
        stats.add(nodes.length, t0 - tStart, tLP, tPricing, tIP, round, columns.size());
        synchronized (this) {
            lastLowerBound = lowerBound;
            lastIntegerCost = ip.objective;
            lastColumns = columns.size();
            lastRounds = round;
            lastConverged = converged;
        }
        if (verbose || logger.isDebugEnabled()) logger.info("column generation: {} objects, {} event links, {} columns, {} rounds (converged: {}), linear value: {}, lower bound: {}, integer: {} ({} columns), LP rebuilds: {}, time: base+setup {}ms LP {}ms pricing {}ms integer {}ms", nodes.length, ev.eventEdges.size(), columns.size(), round, converged, lpValue, lowerBound, ip.objective, ipColumns, rebuilds, t0 - tStart, tLP, tPricing, tIP);
    }

    /**
     * @return time limit of an integer master: {@link #masterTimeLimit} if set, otherwise the remaining time of the component (at least 1 s), or none
     */
    double integerTimeLimit(long tStart) {
        if (!Double.isNaN(masterTimeLimit)) return masterTimeLimit;
        if (timeLimit <= 0) return 0;
        return Math.max(1, timeLimit - (System.currentTimeMillis() - tStart) / 1000.);
    }

    /**
     * Records the base (compact) solution of a component, repaired so that it satisfies the hard track-level rules (see {@link #repairHardRules}), and its cost under the full model
     */
    void fallback(ILPSolver<S> base, int[] nodes, long tBase, long tLP, long tPricing, int rounds, int columns) {
        for (int v : nodes) {
            selectedNodes[v] = base.isNodeSelected(v);
            for (int e : graph.outgoing(v)) selectedEdges[e] = base.isEdgeSelected(e);
        }
        int removed = repairHardRules(nodes);
        SolutionEvaluator.Result r = new SolutionEvaluator<>(this).evaluate(nodes);
        addObjective(r.cost);
        stats.add(nodes.length, tBase, tLP, tPricing, 0, rounds, columns);
        stats.fallback();
        synchronized (this) {
            lastLowerBound = Double.NaN;
            lastIntegerCost = r.cost;
            lastColumns = columns;
            lastRounds = rounds;
            lastConverged = false;
        }
        logger.warn("Column generation: base solution used for a component of {} objects ({} objects removed or links cut for hard track-level rules): {}", nodes.length, removed, r);
    }

    /**
     * Makes the recorded solution of a component satisfy the hard track-level rules, by removing links and objects only (always feasible, a fixed point is reached): tracks longer than the maximal length are cut, tracks that violate another hard rule are removed (except tracks with objects that must be kept), split / merge-only links that became continuation links are removed
     * @return number of removed objects and links
     */
    int repairHardRules(int[] nodes) {
        int removed = 0;
        boolean changed = true;
        while (changed) {
            changed = false;
            Map<Integer, Integer> in = new HashMap<>(), out = new HashMap<>();
            for (int v : nodes) for (int e : graph.outgoing(v)) if (selectedEdges[e]) {
                CandidateGraph.Edge ed = graph.edges.get(e);
                out.merge(ed.source, 1, Integer::sum);
                in.merge(ed.target, 1, Integer::sum);
            }
            Map<Integer, Integer> contNext = new HashMap<>();
            Set<Integer> hasContPrev = new HashSet<>();
            for (int v : nodes) for (int e : graph.outgoing(v)) if (selectedEdges[e]) {
                CandidateGraph.Edge ed = graph.edges.get(e);
                if (out.get(ed.source) == 1 && in.get(ed.target) == 1) {
                    if (ed.eventOnly) { // only a split or merge link
                        selectedEdges[e] = false;
                        ++removed;
                        changed = true;
                        continue;
                    }
                    contNext.put(ed.source, e);
                    hasContPrev.add(ed.target);
                }
            }
            if (changed) continue;
            for (int v : nodes) {
                if (!selectedNodes[v] || hasContPrev.contains(v)) continue;
                List<Integer> tn = new ArrayList<>(), te = new ArrayList<>();
                tn.add(v);
                int cur = v;
                while (contNext.containsKey(cur)) {
                    int e = contNext.get(cur);
                    te.add(e);
                    cur = graph.edges.get(e).target;
                    tn.add(cur);
                }
                int[] n = tn.stream().mapToInt(Integer::intValue).toArray(), ed = te.stream().mapToInt(Integer::intValue).toArray();
                if (feasible(n, ed)) continue;
                if (costs.maxTrackLength > 0 && length(n) > costs.maxTrackLength) { // cut at the maximal length
                    TrackState st = initialState(n[0]);
                    int f0 = graph.nodes.get(n[0]).getFrame() - (st != null ? st.age : 0);
                    boolean cut = false;
                    for (int i = 0; i < ed.length; ++i) {
                        if (graph.nodes.get(n[i + 1]).getFrame() - f0 + 1 > costs.maxTrackLength) { // first link beyond the maximal length: cut it, or the closest earlier link that is not pinned (pinned links are decided elsewhere, e.g. by another tile)
                            for (int j = i; j >= 0; --j) {
                                if (graph.edges.get(ed[j]).pinned) continue;
                                selectedEdges[ed[j]] = false;
                                ++removed;
                                cut = true;
                                break;
                            }
                            break;
                        }
                    }
                    if (cut) {
                        changed = true;
                        continue;
                    } // otherwise (inherited age beyond the maximum): removed below if possible
                }
                if (!costs.selectObjects || Arrays.stream(n).anyMatch(this::isFixed)) continue; // cannot be removed
                for (int u : n) { // remove the track and its links
                    selectedNodes[u] = false;
                    ++removed;
                    for (int e : graph.outgoing(u)) selectedEdges[e] = false;
                    for (int e : graph.incoming(u)) selectedEdges[e] = false;
                }
                changed = true;
            }
        }
        return removed;
    }

    /**
     * Snapshot of the duals of the linear master, aggregated by object: cover, start (track start and split / merge links before), end, and pinned links
     */
    static class Duals {
        final Map<Integer, Double> node = new HashMap<>(), start = new HashMap<>(), end = new HashMap<>(), edge = new HashMap<>();
        Duals(ColumnGenerationSolver<?>.Master lp, int[] nodes) {
            for (int v : nodes) {
                node.put(v, lp.nodeDual(v));
                start.put(v, lp.startDual(v));
                end.put(v, lp.endDual(v));
            }
            for (int e : lp.pinRow.keySet()) edge.put(e, lp.edgeDual(e));
        }
        double edge(int e) {
            Double d = edge.get(e);
            return d == null ? 0 : d;
        }
        Duals() {}
        /** @return alpha × center + (1 - alpha) × current */
        static Duals blend(Duals center, Duals current, double alpha) {
            Duals res = new Duals();
            for (Map.Entry<Integer, Double> en : current.node.entrySet()) res.node.put(en.getKey(), alpha * center.node.get(en.getKey()) + (1 - alpha) * en.getValue());
            for (Map.Entry<Integer, Double> en : current.start.entrySet()) res.start.put(en.getKey(), alpha * center.start.get(en.getKey()) + (1 - alpha) * en.getValue());
            for (Map.Entry<Integer, Double> en : current.end.entrySet()) res.end.put(en.getKey(), alpha * center.end.get(en.getKey()) + (1 - alpha) * en.getValue());
            for (Map.Entry<Integer, Double> en : current.edge.entrySet()) res.edge.put(en.getKey(), alpha * center.edge(en.getKey()) + (1 - alpha) * en.getValue());
            return res;
        }
    }

    double reducedCost(Track t, Duals d) {
        double rc = t.cost - d.start.get(t.first()) - d.end.get(t.last());
        for (int v : t.nodes) rc -= d.node.get(v);
        for (int e : t.edges) rc -= d.edge(e);
        return rc;
    }

    /**
     * Sub-tracks of {@param tracks} whose length has a low length cost (≤ 1 unit), when a track-length cost or a hard maximal length is set: good initial columns when long tracks must be cut
     * @param maxCount maximal number of segments
     */
    List<Track> segments(List<Track> tracks, int maxCount) {
        boolean soft = costs.trackLength != null && costs.trackLengthWeight != 0;
        if (!soft && costs.maxTrackLength <= 0) return Collections.emptyList();
        List<Track> res = new ArrayList<>();
        for (Track t : tracks) {
            int n = t.nodes.length;
            for (int i = 0; i < n && res.size() < maxCount; ++i) {
                for (int j = i + 1; j < n && res.size() < maxCount; ++j) {
                    if (i == 0 && j == n - 1) continue; // whole track
                    int length = graph.nodes.get(t.nodes[j]).getFrame() - graph.nodes.get(t.nodes[i]).getFrame() + 1;
                    if (costs.maxTrackLength > 0 && length > costs.maxTrackLength) break;
                    if (soft && trackLengthCost(length, false) > 1) {
                        if (length > costs.trackLength.getMode()) break;
                        else continue;
                    }
                    int[] sn = Arrays.copyOfRange(t.nodes, i, j + 1), se = Arrays.copyOfRange(t.edges, i, j);
                    if (feasible(sn, se)) res.add(track(sn, se));
                }
            }
        }
        return res;
    }

    /**
     * Tracks of the solution of the compact model: chains of continuation links. Tracks violating a hard rule are cut (hard max) or dropped
     */
    List<Track> extractTracks(ILPSolver<S> base, int[] nodes, EventStructure ev, Set<Integer> eventEdgesOut) {
        Map<Integer, List<Integer>> selOut = new HashMap<>(), selIn = new HashMap<>();
        for (int v : nodes) for (int e : graph.outgoing(v)) if (base.isEdgeSelected(e)) {
            CandidateGraph.Edge ed = graph.edges.get(e);
            selOut.computeIfAbsent(ed.source, k -> new ArrayList<>()).add(e);
            selIn.computeIfAbsent(ed.target, k -> new ArrayList<>()).add(e);
        }
        Map<Integer, Integer> contNext = new HashMap<>();
        Set<Integer> hasContPrev = new HashSet<>();
        for (int v : nodes) {
            List<Integer> out = selOut.getOrDefault(v, Collections.emptyList());
            for (int e : out) {
                CandidateGraph.Edge ed = graph.edges.get(e);
                boolean split = out.size() > 1, merge = selIn.getOrDefault(ed.target, Collections.emptyList()).size() > 1;
                if (!split && !merge) {
                    contNext.put(v, e);
                    hasContPrev.add(ed.target);
                } else eventEdgesOut.add(e);
            }
        }
        List<Track> res = new ArrayList<>();
        for (int v : nodes) {
            if (!base.isNodeSelected(v) || hasContPrev.contains(v)) continue;
            List<Integer> tn = new ArrayList<>(), te = new ArrayList<>();
            tn.add(v);
            int cur = v;
            while (contNext.containsKey(cur)) {
                int e = contNext.get(cur);
                te.add(e);
                cur = graph.edges.get(e).target;
                tn.add(cur);
            }
            // cut at hard max
            int from = 0;
            for (int i = 1; i <= tn.size(); ++i) {
                boolean cut = i == tn.size() || (costs.maxTrackLength > 0 && graph.nodes.get(tn.get(i)).getFrame() - graph.nodes.get(tn.get(from)).getFrame() + 1 > costs.maxTrackLength);
                if (cut) {
                    int[] n = tn.subList(from, i).stream().mapToInt(Integer::intValue).toArray();
                    int[] e = te.subList(from, i - 1).stream().mapToInt(Integer::intValue).toArray();
                    if (feasible(n, e)) res.add(track(n, e));
                    else if (Arrays.stream(n).anyMatch(this::isFixed)) res.add(new Track(n, e, trackCost(n, e) + PIN_SLACK_COST)); // tracks with objects that must be kept (tiles) are kept so that the base solution remains a feasible hint, with the penalty of a violated pin: only used if nothing else is feasible
                    from = i;
                }
            }
        }
        return res;
    }

    /**
     * Master problem, linear (GLOP) or integer (CP-SAT). Rows are built once; columns are added incrementally.
     */
    class Master {
        final boolean integer;
        final int[] nodes;
        final EventStructure ev;
        final List<Integer> pinned;
        // LP
        MPSolver solver;
        final Map<Integer, MPConstraint> cover = new HashMap<>(), appearRow = new HashMap<>(), endRow = new HashMap<>(), wStart = new HashMap<>(), wEnd = new HashMap<>(), pinRow = new HashMap<>();
        // CP-SAT
        CpModel model;
        LinearExprBuilder obj;
        final Map<Integer, LinearExprBuilder> coverExpr = new HashMap<>(), startExpr = new HashMap<>(), endExpr = new HashMap<>(), pinExpr = new HashMap<>();
        final Map<Integer, BoolVar> wVar = new HashMap<>();
        final Map<Integer, Literal> sVar = new HashMap<>(), mVar = new HashMap<>();
        final List<Track> tracks = new ArrayList<>();
        final List<BoolVar> lambda = new ArrayList<>();
        final List<MPVariable> lambdaLP = new ArrayList<>();
        final Set<List<Integer>> keys = new HashSet<>();
        final Map<Integer, MPVariable> wLP = new HashMap<>(), sLP = new HashMap<>(), mLP = new HashMap<>();

        /**
         * @return whether the current linear solution is integral (tracks, split / merge links and indicators)
         */
        boolean isIntegral() {
            for (MPVariable v : lambdaLP) if (Math.abs(v.solutionValue() - Math.rint(v.solutionValue())) > 1e-6) return false;
            for (Map<Integer, MPVariable> map : Arrays.asList(wLP, sLP, mLP)) for (MPVariable v : map.values()) if (Math.abs(v.solutionValue() - Math.rint(v.solutionValue())) > 1e-6) return false;
            return true;
        }

        /**
         * Records the (integral) linear solution in the selected nodes / edges of the solver
         */
        void recordLinearSolution() {
            for (int i = 0; i < lambdaLP.size(); ++i) if (lambdaLP.get(i).solutionValue() > 0.5) {
                Track t = tracks.get(i);
                for (int v : t.nodes) selectedNodes[v] = true;
                for (int e : t.edges) selectedEdges[e] = true;
            }
            for (Map.Entry<Integer, MPVariable> en : wLP.entrySet()) if (en.getValue().solutionValue() > 0.5) selectedEdges[en.getKey()] = true;
        }

        /** tracks with a positive value in the current linear solution */
        List<Track> usedTracks() {
            List<Track> res = new ArrayList<>();
            for (int i = 0; i < lambdaLP.size(); ++i) if (lambdaLP.get(i).solutionValue() > 1e-9) res.add(tracks.get(i));
            return res;
        }
        double objective = Double.NaN;

        Master(int[] nodes, EventStructure ev, List<Integer> pinned, boolean integer) {
            this.integer = integer;
            this.nodes = nodes;
            this.ev = ev;
            this.pinned = pinned;
            if (integer) buildInteger();
            else buildLinear();
        }

        void buildLinear() {
            solver = MPSolver.createSolver("GLOP");
            MPObjective o = solver.objective();
            o.setMinimization();
            double coverLB = costs.selectObjects ? 0 : 1;
            for (int v : nodes) {
                cover.put(v, solver.makeConstraint(isFixed(v) ? 1 : coverLB, 1, "cover" + v));
                double ca = appearCost(v), cd = disappearCost(v);
                // start_v - Σ_in w - a_v <= 0 ; end_v - Σ_out w - d_v <= 0
                MPConstraint ar = solver.makeConstraint(Double.NEGATIVE_INFINITY, 0, "appear" + v);
                MPVariable a = solver.makeNumVar(0, Double.POSITIVE_INFINITY, "a" + v);
                ar.setCoefficient(a, -1);
                o.setCoefficient(a, ca);
                appearRow.put(v, ar);
                MPConstraint dr = solver.makeConstraint(Double.NEGATIVE_INFINITY, 0, "disappear" + v);
                MPVariable d = solver.makeNumVar(0, Double.POSITIVE_INFINITY, "d" + v);
                dr.setCoefficient(d, -1);
                o.setCoefficient(d, cd);
                endRow.put(v, dr);
            }
            Map<Integer, MPVariable> s = sLP, m = mLP;
            for (int v : ev.splitNodes) {
                MPVariable sv = solver.makeNumVar(0, Double.POSITIVE_INFINITY, "s" + v);
                o.setCoefficient(sv, costs.splitCost + eventCost(v, true, MULTIPLE, 1));
                s.put(v, sv);
            }
            for (int v : ev.mergeNodes) {
                MPVariable mv = solver.makeNumVar(0, Double.POSITIVE_INFINITY, "m" + v);
                o.setCoefficient(mv, costs.mergeCost + eventCost(v, false, MULTIPLE, 1));
                m.put(v, mv);
            }
            Map<Integer, MPVariable> w = wLP;
            for (int e : ev.eventEdges) {
                CandidateGraph.Edge ed = graph.edges.get(e);
                MPVariable we = solver.makeNumVar(0, Double.POSITIVE_INFINITY, "w" + e);
                w.put(e, we);
                o.setCoefficient(we, edgeCost[e]);
                MPConstraint ws = solver.makeConstraint(Double.NEGATIVE_INFINITY, 0, "ws" + e); // w - start_target <= 0
                ws.setCoefficient(we, 1);
                wStart.put(e, ws);
                MPConstraint we2 = solver.makeConstraint(Double.NEGATIVE_INFINITY, 0, "we" + e); // w - end_source <= 0
                we2.setCoefficient(we, 1);
                wEnd.put(e, we2);
                appearRow.get(ed.target).setCoefficient(we, -1);
                endRow.get(ed.source).setCoefficient(we, -1);
                MPVariable sv = s.get(ed.source), mv = m.get(ed.target);
                MPConstraint type = solver.makeConstraint(Double.NEGATIVE_INFINITY, 0, "type" + e); // w - s - m <= 0
                type.setCoefficient(we, 1);
                if (sv != null) type.setCoefficient(sv, -1);
                if (mv != null) type.setCoefficient(mv, -1);
                if (sv != null && mv != null) {
                    MPConstraint mm = solver.makeConstraint(Double.NEGATIVE_INFINITY, 2, "mm" + e);
                    mm.setCoefficient(we, 1);
                    mm.setCoefficient(sv, 1);
                    mm.setCoefficient(mv, 1);
                }
                addSingleCostLinear(o, we, mv, eventCost(ed.target, false, SINGLE, 1), "ybw" + e);
                addSingleCostLinear(o, we, sv, eventCost(ed.source, true, SINGLE, 1), "yfw" + e);
            }
            addEventCountsLinear(o, s, w, ev.eventOut, costs.maxLinks(true), costs.extraLinkCost(true), "x");
            addEventCountsLinear(o, m, w, ev.eventIn, costs.maxLinks(false), costs.extraLinkCost(false), "y");
            for (int e : pinned) {
                MPConstraint pr = solver.makeConstraint(1, 1, "pin" + e);
                MPVariable slack = solver.makeNumVar(0, Double.POSITIVE_INFINITY, "pinslack" + e);
                pr.setCoefficient(slack, 1);
                o.setCoefficient(slack, PIN_SLACK_COST);
                if (w.containsKey(e)) pr.setCoefficient(w.get(e), 1);
                pinRow.put(e, pr);
            }
        }

        void addSingleCostLinear(MPObjective o, MPVariable link, MPVariable event, double cost, String name) {
            if (cost == 0) return;
            if (event == null) {
                o.setCoefficient(link, o.getCoefficient(link) + cost);
                return;
            }
            MPVariable y = solver.makeNumVar(0, Double.POSITIVE_INFINITY, name); // y >= link - event
            MPConstraint c = solver.makeConstraint(0, Double.POSITIVE_INFINITY, name);
            c.setCoefficient(y, 1);
            c.setCoefficient(link, -1);
            c.setCoefficient(event, 1);
            o.setCoefficient(y, cost);
        }

        void addEventCountsLinear(MPObjective o, Map<Integer, MPVariable> ind, Map<Integer, MPVariable> w, Map<Integer, List<Integer>> edgesByNode, int maxCh, double extraCost, String name) {
            for (Map.Entry<Integer, List<Integer>> en : edgesByNode.entrySet()) {
                MPVariable iv = ind.get(en.getKey());
                // without event: at most one link; with event: between 2 and maxCh
                MPConstraint hi = solver.makeConstraint(Double.NEGATIVE_INFINITY, 1, name + "hi" + en.getKey());
                for (int e : en.getValue()) hi.setCoefficient(w.get(e), 1);
                if (iv != null) {
                    hi.setCoefficient(iv, -(maxCh - 1));
                    MPConstraint lo = solver.makeConstraint(0, Double.POSITIVE_INFINITY, name + "lo" + en.getKey());
                    for (int e : en.getValue()) lo.setCoefficient(w.get(e), 1);
                    lo.setCoefficient(iv, -2);
                    if (maxCh > 2 && extraCost != 0 && en.getValue().size() > 2) {
                        MPVariable ex = solver.makeNumVar(0, Double.POSITIVE_INFINITY, name + "ex" + en.getKey());
                        MPConstraint exc = solver.makeConstraint(-2, Double.POSITIVE_INFINITY, name + "exc" + en.getKey()); // ex - Σ w >= -2
                        exc.setCoefficient(ex, 1);
                        for (int e : en.getValue()) exc.setCoefficient(w.get(e), -1);
                        o.setCoefficient(ex, extraCost);
                    }
                }
            }
        }

        void buildInteger() {
            model = new CpModel();
            obj = LinearExpr.newBuilder();
            for (int v : nodes) {
                coverExpr.put(v, LinearExpr.newBuilder());
                startExpr.put(v, LinearExpr.newBuilder());
                endExpr.put(v, LinearExpr.newBuilder());
            }
            for (int e : pinned) pinExpr.put(e, LinearExpr.newBuilder());
        }

        void addColumn(Track t) {
            if (!keys.add(t.key)) return;
            tracks.add(t);
            if (integer) {
                BoolVar l = model.newBoolVar("l" + lambda.size());
                lambda.add(l);
                obj.addTerm(l, scale(t.cost));
                for (int v : t.nodes) coverExpr.get(v).add(l);
                startExpr.get(t.first()).add(l);
                endExpr.get(t.last()).add(l);
                for (int e : t.edges) if (pinExpr.containsKey(e)) pinExpr.get(e).add(l);
            } else {
                MPVariable l = solver.makeNumVar(0, Double.POSITIVE_INFINITY, "l" + tracks.size());
                lambdaLP.add(l);
                solver.objective().setCoefficient(l, t.cost);
                for (int v : t.nodes) cover.get(v).setCoefficient(l, 1);
                appearRow.get(t.first()).setCoefficient(l, 1);
                endRow.get(t.last()).setCoefficient(l, 1);
                List<Integer> in = ev.eventIn.get(t.first());
                if (in != null) for (int e : in) wStart.get(e).setCoefficient(l, -1);
                List<Integer> out = ev.eventOut.get(t.last());
                if (out != null) for (int e : out) wEnd.get(e).setCoefficient(l, -1);
                for (int e : t.edges) if (pinRow.containsKey(e)) pinRow.get(e).setCoefficient(l, 1);
            }
        }

        // duals for pricing (linear master)
        double nodeDual(int v) {return cover.get(v).dualValue();}
        double startDual(int v) {
            double d = appearRow.get(v).dualValue();
            List<Integer> in = ev.eventIn.get(v);
            if (in != null) for (int e : in) d -= wStart.get(e).dualValue();
            return d;
        }
        double endDual(int v) {
            double d = endRow.get(v).dualValue();
            List<Integer> out = ev.eventOut.get(v);
            if (out != null) for (int e : out) d -= wEnd.get(e).dualValue();
            return d;
        }
        double edgeDual(int e) {
            MPConstraint c = pinRow.get(e);
            return c == null ? 0 : c.dualValue();
        }

        void hint(List<Track> baseTracks, Set<Integer> baseEventEdges) {
            Set<List<Integer>> keys = new HashSet<>();
            for (Track t : baseTracks) keys.add(t.key);
            for (int i = 0; i < tracks.size(); ++i) model.addHint(lambda.get(i), keys.contains(tracks.get(i).key) ? 1 : 0);
            this.hintEvents = baseEventEdges;
        }
        Set<Integer> hintEvents = Collections.emptySet();

        CpSolver cp;
        Set<Integer> selectedW = new HashSet<>();

        List<Track> selectedTracks() {
            List<Track> res = new ArrayList<>();
            for (int i = 0; i < tracks.size(); ++i) if (cp.booleanValue(lambda.get(i))) res.add(tracks.get(i));
            return res;
        }

        Set<Integer> selectedEvents() {
            Set<Integer> res = new HashSet<>();
            for (Map.Entry<Integer, BoolVar> en : wVar.entrySet()) if (cp.booleanValue(en.getValue())) res.add(en.getKey());
            return res;
        }

        /**
         * Writes the solution into the selected nodes / edges of the solver
         */
        void recordSolution() {
            for (Track t : selectedTracks()) {
                for (int v : t.nodes) selectedNodes[v] = true;
                for (int e : t.edges) selectedEdges[e] = true;
            }
            for (int e : selectedEvents()) selectedEdges[e] = true;
            addObjective(objective);
        }

        CpSolverStatus status;

        /**
         * @param timeLimit time limit in seconds (≤ 0: none)
         * @return whether a solution was found
         */
        boolean solveInteger(int workers, boolean record, double timeLimit) {
            boolean exactCover = !costs.selectObjects;
            for (int v : nodes) {
                if (exactCover || isFixed(v)) model.addEquality(coverExpr.get(v), 1);
                else model.addLessOrEqual(coverExpr.get(v), 1);
            }
            for (int v : ev.splitNodes) {
                BoolVar sv = model.newBoolVar("s" + v);
                sVar.put(v, sv);
                obj.addTerm(sv, scale(costs.splitCost + eventCost(v, true, MULTIPLE, 1)));
            }
            for (int v : ev.mergeNodes) {
                BoolVar mv = model.newBoolVar("m" + v);
                mVar.put(v, mv);
                obj.addTerm(mv, scale(costs.mergeCost + eventCost(v, false, MULTIPLE, 1)));
            }
            for (int e : ev.eventEdges) {
                CandidateGraph.Edge ed = graph.edges.get(e);
                BoolVar we = model.newBoolVar("w" + e);
                wVar.put(e, we);
                obj.addTerm(we, scale(edgeCost[e]));
                model.addLessOrEqual(LinearExpr.newBuilder().add(we).addTerm(startExpr.get(ed.target), -1), 0);
                model.addLessOrEqual(LinearExpr.newBuilder().add(we).addTerm(endExpr.get(ed.source), -1), 0);
                Literal sv = sVar.get(ed.source), mv = mVar.get(ed.target);
                List<Literal> clause = new ArrayList<>();
                clause.add(we.not());
                if (sv != null) clause.add(sv);
                if (mv != null) clause.add(mv);
                model.addBoolOr(clause);
                if (sv != null && mv != null) model.addBoolOr(new Literal[]{we.not(), sv.not(), mv.not()});
                addSingleCostInteger(we, mv, eventCost(ed.target, false, SINGLE, 1), "ybw" + e);
                addSingleCostInteger(we, sv, eventCost(ed.source, true, SINGLE, 1), "yfw" + e);
                model.addHint(we, hintEvents.contains(e) ? 1 : 0);
            }
            addEventCountsInteger(sVar, ev.eventOut, costs.maxLinks(true), costs.extraLinkCost(true), "x");
            addEventCountsInteger(mVar, ev.eventIn, costs.maxLinks(false), costs.extraLinkCost(false), "y");
            for (int v : nodes) {
                double ca = appearCost(v), cd = disappearCost(v);
                LinearExprBuilder inW = LinearExpr.newBuilder(), outW = LinearExpr.newBuilder();
                List<Integer> in = ev.eventIn.get(v), out = ev.eventOut.get(v);
                if (in != null) for (int e : in) inW.add(wVar.get(e));
                if (out != null) for (int e : out) outW.add(wVar.get(e));
                if (ca != 0) { // a >= start - Σ_in w
                    BoolVar a = model.newBoolVar("a" + v);
                    model.addGreaterOrEqual(LinearExpr.newBuilder().add(a).addTerm(startExpr.get(v), -1).add(inW), 0);
                    obj.addTerm(a, scale(ca));
                }
                if (cd != 0) {
                    BoolVar d = model.newBoolVar("d" + v);
                    model.addGreaterOrEqual(LinearExpr.newBuilder().add(d).addTerm(endExpr.get(v), -1).add(outW), 0);
                    obj.addTerm(d, scale(cd));
                }
            }
            for (int e : pinned) {
                LinearExprBuilder p = pinExpr.get(e);
                if (wVar.containsKey(e)) p.add(wVar.get(e));
                BoolVar slack = model.newBoolVar("pinslack" + e);
                p.add(slack);
                obj.addTerm(slack, scale(PIN_SLACK_COST));
                model.addEquality(p, 1);
            }
            model.minimize(obj.build());
            cp = new CpSolver();
            SatParameters.Builder params = cp.getParameters();
            params.setNumWorkers(Math.max(1, workers));
            params.setLinearizationLevel(2);
            params.setAddLpConstraintsLazily(false);
            params.setSymmetryLevel(0);
            params.setMaxPresolveIterations(1);
            if (timeLimit > 0) params.setMaxTimeInSeconds(timeLimit);
            if (relativeGapLimit > 0) params.setRelativeGapLimit(relativeGapLimit);
            params.setLogSearchProgress(verbose);
            status = solveCancellable(cp, model);
            if (!CpSolverStatus.OPTIMAL.equals(status) && !CpSolverStatus.FEASIBLE.equals(status)) return false;
            if (CpSolverStatus.FEASIBLE.equals(status)) logger.warn("Column generation: integer master not proven optimal for a component of {} objects", nodes.length);
            objective = cp.objectiveValue() / SCALE;
            if (record) recordSolution();
            return true;
        }

        void addSingleCostInteger(BoolVar link, Literal event, double cost, String name) {
            if (cost == 0) return;
            if (event == null) {
                obj.addTerm(link, scale(cost));
                return;
            }
            BoolVar y = model.newBoolVar(name);
            model.addBoolOr(new Literal[]{link.not(), event, y}); // link ∧ ¬event ⇒ y
            obj.addTerm(y, scale(cost));
        }

        void addEventCountsInteger(Map<Integer, Literal> ind, Map<Integer, List<Integer>> edgesByNode, int maxCh, double extraCost, String name) {
            for (Map.Entry<Integer, List<Integer>> en : edgesByNode.entrySet()) {
                Literal iv = ind.get(en.getKey());
                LinearExprBuilder sum = LinearExpr.newBuilder();
                for (int e : en.getValue()) sum.add(wVar.get(e));
                if (iv == null) {
                    model.addLessOrEqual(sum, 1);
                    continue;
                }
                BoolVar ivb = (BoolVar) iv;
                model.addLessOrEqual(LinearExpr.newBuilder().add(sum).addTerm(ivb, -(maxCh - 1)), 1);
                model.addGreaterOrEqual(LinearExpr.newBuilder().add(sum).addTerm(ivb, -2), 0);
                if (maxCh > 2 && extraCost != 0 && en.getValue().size() > 2) {
                    IntVar ex = model.newIntVar(0, maxCh - 2, name + "ex" + en.getKey());
                    model.addGreaterOrEqual(LinearExpr.newBuilder().add(ex).addTerm(sum, -1).add(2), 0);
                    obj.addTerm(ex, scale(extraCost));
                }
            }
        }
    }

    /**
     * Pricing: shortest paths over states (object, age, start-border flag, #high-quality objects, last link across a gap), all starts at once, in frame order.
     */
    class Pricing {
        final int[] nodes; // sorted by frame
        final int K;
        final boolean saturated;
        final int nHQ;
        final boolean meanRule, gapRule;

        Pricing(int[] nodes, EventStructure ev) {
            this.nodes = Arrays.stream(nodes).boxed().sorted(Comparator.comparingInt(v -> graph.nodes.get(v).getFrame())).mapToInt(Integer::intValue).toArray();
            int minF = graph.nodes.get(this.nodes[0]).getFrame(), maxF = graph.nodes.get(this.nodes[this.nodes.length - 1]).getFrame();
            K = maxAgeState(maxF - minF + maxInheritedAge(nodes));
            saturated = costs.maxTrackLength <= 0;
            nHQ = hardRules() ? costs.minHighQualityObjects : 0;
            meanRule = meanQualityRule();
            gapRule = lqGapRule();
        }

        class Label {
            final int node, age, hqCount, edge; // edge: incoming continuation edge (-1 at start)
            final boolean border, gap;
            final double cost, qSum;
            final Label prev;
            Label(int node, int age, boolean border, int hqCount, boolean gap, double cost, double qSum, Label prev, int edge) {
                this.node = node;
                this.age = age;
                this.border = border;
                this.hqCount = hqCount;
                this.gap = gap;
                this.cost = cost;
                this.qSum = qSum;
                this.prev = prev;
                this.edge = edge;
            }
            long key() {
                return (((long) age * 2 + (border ? 1 : 0)) * (nHQ + 1) + hqCount) * 2 + (gap ? 1 : 0);
            }
        }

        /** insert with dominance: lower cost (and, with the mean-quality rule, larger quality sum) */
        boolean insert(Map<Long, List<Label>> labels, Label l) {
            List<Label> list = labels.computeIfAbsent(l.key(), k -> new ArrayList<>(2));
            if (!meanRule) {
                if (list.isEmpty()) {
                    list.add(l);
                    return true;
                }
                if (l.cost < list.get(0).cost - EPS) {
                    list.set(0, l);
                    return true;
                }
                return false;
            }
            for (Label o : list) if (o.cost <= l.cost + EPS && o.qSum >= l.qSum - EPS) return false; // dominated
            list.removeIf(o -> l.cost <= o.cost + EPS && l.qSum >= o.qSum - EPS);
            list.add(l);
            if (list.size() > maxParetoLabels) { // keep the cheapest and the best quality sum, then cheapest
                list.sort(Comparator.comparingDouble(o -> o.cost));
                Label bestQ = list.stream().max(Comparator.comparingDouble(o -> o.qSum)).get();
                List<Label> kept = new ArrayList<>(list.subList(0, maxParetoLabels - 1));
                if (!kept.contains(bestQ)) kept.add(bestQ);
                else kept.add(list.get(maxParetoLabels - 1));
                list.clear();
                list.addAll(kept);
            }
            return list.contains(l);
        }

        double lastNegativeRCSum;

        List<Track> price(Duals lp, int maxColumns, Set<List<Integer>> existing) {
            Map<Integer, Map<Long, List<Label>>> labels = new HashMap<>(nodes.length * 2);
            for (int v : nodes) labels.put(v, new HashMap<>());
            Map<Integer, Double> nodeTerm = new HashMap<>(nodes.length * 2);
            for (int v : nodes) nodeTerm.put(v, nodeCost[v] - lp.node.get(v));
            // starts
            for (int v : nodes) {
                TrackState st = initialState(v);
                Label l = st == null ? new Label(v, 0, startBorder(v), nHQ > 0 && hq(v) ? 1 : 0, false, nodeTerm.get(v) - lp.start.get(v), qualityDelta(v), null, -1)
                        : new Label(v, Math.min(K, st.age), st.border, Math.min(nHQ, st.hqCount), false, nodeTerm.get(v) - lp.start.get(v), st.qualitySum, null, -1); // track started outside of the graph
                insert(labels.get(v), l);
            }
            // propagation in frame order
            for (int v : nodes) {
                for (List<Label> list : labels.get(v).values()) {
                    for (Label l : list) {
                        for (int e : graph.outgoing(v)) {
                            CandidateGraph.Edge ed = graph.edges.get(e);
                            if (ed.eventOnly) continue; // only a split or merge link
                            if (gapRule && l.age == 0 && ed.frameDiff > 1 && !hq(v)) continue; // low-quality start followed by a gap
                            int age = l.age + ed.frameDiff;
                            if (age > K) {
                                if (!saturated) continue;
                                age = K;
                            }
                            int t = ed.target;
                            int hqc = nHQ > 0 ? Math.min(nHQ, l.hqCount + (hq(t) ? 1 : 0)) : 0;
                            Label nl = new Label(t, age, l.border, hqc, gapRule && ed.frameDiff > 1, l.cost + continuationCost(e) - lp.edge(e) + nodeTerm.get(t), l.qSum + qualityDelta(t), l, e);
                            insert(labels.get(t), nl);
                        }
                    }
                }
            }
            // ends: best feasible negative reduced cost per end object
            List<Label> candidates = new ArrayList<>();
            List<Double> rcs = new ArrayList<>();
            for (int v : nodes) {
                Label best = null;
                double bestRC = -EPS;
                boolean eb = endBorder(v);
                double endDual = lp.end.get(v);
                for (List<Label> list : labels.get(v).values()) {
                    for (Label l : list) {
                        if (!endFeasible(l, eb)) continue;
                        double rc = l.cost - endDual + trackLengthCost(l.age + 1, l.border || eb);
                        if (rc < bestRC) {
                            bestRC = rc;
                            best = l;
                        }
                    }
                }
                if (best != null) {
                    candidates.add(best);
                    rcs.add(bestRC);
                }
            }
            lastNegativeRCSum = rcs.stream().mapToDouble(Double::doubleValue).sum();
            Integer[] order = new Integer[candidates.size()];
            for (int i = 0; i < order.length; ++i) order[i] = i;
            Arrays.sort(order, Comparator.comparingDouble(rcs::get));
            List<Track> res = new ArrayList<>();
            Set<List<Integer>> seen = new HashSet<>(existing);
            for (int i : order) {
                if (res.size() >= maxColumns) break;
                Track t = toTrack(candidates.get(i));
                if (seen.add(t.key)) res.add(t);
            }
            return res;
        }

        boolean endFeasible(Label l, boolean endBorder) {
            if (!hardRules()) return true;
            if (costs.minTrackLength > 1 && !l.border && !endBorder && l.age + 1 < costs.minTrackLength) return false;
            if (nHQ > 0 && l.hqCount < nHQ) return false;
            if (meanRule && l.qSum < -EPS) return false;
            if (gapRule && l.gap && !hq(l.node)) return false;
            return true;
        }

        Track toTrack(Label l) {
            Deque<Integer> n = new ArrayDeque<>(), e = new ArrayDeque<>();
            Label cur = l;
            while (cur != null) {
                n.addFirst(cur.node);
                if (cur.edge >= 0) e.addFirst(cur.edge);
                cur = cur.prev;
            }
            return track(n.stream().mapToInt(Integer::intValue).toArray(), e.stream().mapToInt(Integer::intValue).toArray());
        }
    }

    /**
     * @return Lagrangian lower bound of the optimal cost of the last solved component
     */
    public double getLastLowerBound() {
        return lastLowerBound;
    }

    public int getLastColumnCount() {
        return lastColumns;
    }
}
