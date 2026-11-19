package bacmman.processing.linking.ilp;

import bacmman.data_structure.GraphObject;
import bacmman.processing.linking.BorderInfo;
import bacmman.processing.linking.CandidateGraph;
import bacmman.processing.linking.EventProbabilityProvider;
import bacmman.processing.linking.LinkingProblem;
import com.google.ortools.Loader;
import com.google.ortools.sat.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ForkJoinPool;
import java.util.stream.Collectors;

import static bacmman.processing.linking.EventProbabilityProvider.EVENT.*;

/**
 * Global linking model solved with OR-Tools CP-SAT. Each weakly connected component of the candidate graph is solved independently (exact).
 * <p>Variables: x_v (object kept), x_e (link selected), split s_v, merge m_v, appear a_v (kept, no previous link), disappear d_v (kept, no next link).</p>
 * <p>Constraints: a link implies both objects; splits / merges only between successive frames, at most {@link ILPCosts#maxChildren} children / parents; no many-to-many link (a link cannot start at a split and end at a merge); without split (resp. merge) an object has at most one next (resp. previous) link; pinned links are selected.</p>
 * <p>Objective: see {@link ILPCosts}. Event probabilities, if provided by the problem, add -w·log(p) to the corresponding indicator: no previous link → a_v, several previous links → m_v, one previous link at frame difference g → link with g ending at a non-merge object (and symmetric forward).</p>
 */
public class ILPSolver<S extends GraphObject<S>> {
    public final static Logger logger = LoggerFactory.getLogger(ILPSolver.class);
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
    double objective = 0;
    final double[] edgeCost;
    final double[] nodeCost;

    public ILPSolver(CandidateGraph<S> graph, ILPCosts costs) {
        this.graph = graph;
        this.problem = graph.problem;
        this.costs = costs;
        selectedNodes = new boolean[graph.nodes.size()];
        selectedEdges = new boolean[graph.edges.size()];
        edgeCost = new double[graph.edges.size()];
        for (int e = 0; e < edgeCost.length; ++e) edgeCost[e] = edgeCost(graph.edges.get(e));
        nodeCost = new double[graph.nodes.size()];
        for (int v = 0; v < nodeCost.length; ++v) nodeCost[v] = nodeCost(v);
    }

    public ILPSolver<S> setNumThreads(int numThreads) {
        this.numThreads = numThreads <= 0 ? Runtime.getRuntime().availableProcessors() : numThreads;
        return this;
    }

    /**
     * @param timeLimit time limit per component, in seconds. 0 = no limit
     */
    public ILPSolver<S> setTimeLimit(double timeLimit) {
        this.timeLimit = timeLimit;
        return this;
    }

    public ILPSolver<S> setRelativeGapLimit(double relativeGapLimit) {
        this.relativeGapLimit = relativeGapLimit;
        return this;
    }

    public ILPSolver<S> setVerbose(boolean verbose) {
        this.verbose = verbose;
        return this;
    }

    static synchronized void loadNative() {
        if (!nativeLoaded) {
            Loader.loadNativeLibraries();
            nativeLoaded = true;
        }
    }

    // costs
    double edgeCost(CandidateGraph.Edge e) {
        double dMax = problem.getMaxDistance();
        double distCost = Double.isFinite(dMax) && dMax > 0 ? costs.distanceWeight * e.squareDistance / (dMax * dMax) : 0;
        return distCost + costs.gapCost * (e.frameDiff - 1);
    }

    double nodeCost(int v) {
        if (!costs.selectObjects) return 0;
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
        BorderInfo<S> border = problem.getBorderInfo();
        if (border.isStartBorder(graph.nodes.get(v))) return 0; // objects may exist before: neither start cost nor "no link" probability
        return costs.startCost + eventCost(v, false, NONE, 0);
    }

    double disappearCost(int v) {
        BorderInfo<S> border = problem.getBorderInfo();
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
        for (int[] c : components) {
            if (c.length == 1) solveSingleton(c[0]);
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
        logger.debug("ILP linking: {} objects, {} candidate links, {} components ({} large), objective: {}", graph.nodes.size(), graph.edges.size(), components.size(), large.size(), objective);
    }

    /**
     * An isolated object is kept if its total cost (object, start, end, track length of 1) is negative and it satisfies the hard track-level rules
     */
    void solveSingleton(int v) {
        S o = graph.nodes.get(v);
        boolean border = problem.getBorderInfo().isStartBorder(o) || problem.getBorderInfo().isEndBorder(o);
        double c = nodeCost[v] + appearCost(v) + disappearCost(v) + trackLengthCost(1, border);
        boolean violates = hardRules() && (
                (costs.minTrackLength > 1 && !border)
                || (costs.minHighQualityObjects > 0 && !problem.isHighQuality(o))
                || (!Double.isNaN(costs.minMeanQuality) && problem.hasQuality() && problem.getQuality(o) < costs.minMeanQuality));
        boolean keep = !costs.selectObjects || (c < 0 && !violates);
        selectedNodes[v] = keep;
        if (keep) addObjective(c);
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

    synchronized void addObjective(double c) {
        objective += c;
    }

    void solveComponent(int[] nodes, int workers) {
        CpModel model = new CpModel();
        Map<Integer, BoolVar> x = new HashMap<>(nodes.length * 2);
        Set<Integer> nodeSet = new HashSet<>(nodes.length * 2);
        for (int v : nodes) nodeSet.add(v);
        for (int v : nodes) {
            BoolVar xv = model.newBoolVar("x" + v);
            x.put(v, xv);
            if (!costs.selectObjects) model.addEquality(xv, 1);
        }
        List<Integer> edgeIdx = new ArrayList<>();
        for (int v : nodes) for (int e : graph.outgoing(v)) edgeIdx.add(e);
        Map<Integer, BoolVar> xe = new HashMap<>(edgeIdx.size() * 2);
        LinearExprBuilder obj = LinearExpr.newBuilder();
        for (int e : edgeIdx) {
            CandidateGraph.Edge ed = graph.edges.get(e);
            BoolVar var = model.newBoolVar("e" + e);
            xe.put(e, var);
            model.addImplication(var, x.get(ed.source));
            model.addImplication(var, x.get(ed.target));
            if (ed.pinned) model.addEquality(var, 1);
            obj.addTerm(var, scale(edgeCost[e]));
        }
        boolean split = problem.allowSplit(), merge = problem.allowMerge();
        int maxChildren = Math.max(2, costs.maxChildren);
        Map<Integer, BoolVar> s = new HashMap<>(), m = new HashMap<>();
        for (int v : nodes) {
            BoolVar xv = x.get(v);
            obj.addTerm(xv, scale(nodeCost[v]));
            int[] out = graph.outgoing(v), in = graph.incoming(v);
            // split
            s.put(v, eventVariable(model, obj, v, true, out, xe, split, maxChildren));
            m.put(v, eventVariable(model, obj, v, false, in, xe, merge, maxChildren));
            // appear / disappear
            addAppearDisappear(model, obj, v, xv, in, xe, true);
            addAppearDisappear(model, obj, v, xv, out, xe, false);
        }
        for (int e : edgeIdx) {
            CandidateGraph.Edge ed = graph.edges.get(e);
            BoolVar var = xe.get(e);
            BoolVar ss = s.get(ed.source), mm = m.get(ed.target);
            if (ed.frameDiff > 1) { // splits and merges only between successive frames
                if (ss != null) model.addBoolOr(new Literal[]{var.not(), ss.not()});
                if (mm != null) model.addBoolOr(new Literal[]{var.not(), mm.not()});
            }
            if (ss != null && mm != null) model.addBoolOr(new Literal[]{var.not(), ss.not(), mm.not()}); // no many-to-many
            // single-link probabilities
            double cBW = eventCost(ed.target, false, SINGLE, ed.frameDiff);
            double cFW = eventCost(ed.source, true, SINGLE, ed.frameDiff);
            addSingleLinkCost(model, obj, var, mm, cBW, "bw" + e);
            addSingleLinkCost(model, obj, var, ss, cFW, "fw" + e);
        }
        if (costs.hasTrackLevelTerms()) addTrackLevelTerms(model, obj, nodes, edgeIdx, x, xe, s, m);
        model.minimize(obj.build());
        CpSolver solver = new CpSolver();
        SatParameters.Builder params = solver.getParameters();
        params.setNumWorkers(Math.max(1, workers));
        params.setLinearizationLevel(2); // full linear relaxation: the model is close to a flow problem, its LP bound is tight
        params.setAddLpConstraintsLazily(false); // all constraints in the LP from the start: the root bound is then (close to) the optimum
        params.setSymmetryLevel(0); // symmetry detection and repeated presolve cost more than they save on these models (benchmark)
        params.setMaxPresolveIterations(1);
        if (timeLimit > 0) params.setMaxTimeInSeconds(timeLimit);
        if (relativeGapLimit > 0) params.setRelativeGapLimit(relativeGapLimit);
        params.setLogSearchProgress(verbose);
        CpSolverStatus status = solver.solve(model);
        if (!CpSolverStatus.OPTIMAL.equals(status) && !CpSolverStatus.FEASIBLE.equals(status)) {
            throw new RuntimeException("ILP linking: no solution for a component of " + nodes.length + " objects. Status: " + status + (CpSolverStatus.UNKNOWN.equals(status) ? " (time limit reached before any solution was found)" : ""));
        }
        if (CpSolverStatus.FEASIBLE.equals(status)) logger.warn("ILP linking: solution not proven optimal for a component of {} objects (objective: {}, bound: {})", nodes.length, solver.objectiveValue() / SCALE, solver.bestObjectiveBound() / SCALE);
        for (int v : nodes) selectedNodes[v] = solver.booleanValue(x.get(v));
        for (int e : edgeIdx) selectedEdges[e] = solver.booleanValue(xe.get(e));
        addObjective(solver.objectiveValue() / SCALE);
        if (verbose) logger.info("component: {} objects, {} links: {}", nodes.length, edgeIdx.size(), solver.responseStats());
    }

    /**
     * Track-level terms. A track has no split or merge inside (gaps allowed): continuation links c_e = x_e ∧ ¬split(source) ∧ ¬merge(target); track start t_v = x_v - Σ_in c_e; track end u_v = x_v - Σ_out c_e.
     * State propagated along continuation links (conditional constraints, no big-M):
     * <ul>
     *     <li>track length: see {@link #addTrackLengthStates}</li>
     *     <li>h_v: number of high-quality objects since the start (capped)</li>
     *     <li>q_v: Σ (quality - min mean quality) since the start</li>
     * </ul>
     */
    void addTrackLevelTerms(CpModel model, LinearExprBuilder obj, int[] nodes, List<Integer> edgeIdx, Map<Integer, BoolVar> x, Map<Integer, BoolVar> xe, Map<Integer, BoolVar> s, Map<Integer, BoolVar> m) {
        BorderInfo<S> border = problem.getBorderInfo();
        boolean hard = hardRules();
        // continuation links
        Map<Integer, BoolVar> c = new HashMap<>(edgeIdx.size() * 2);
        for (int e : edgeIdx) {
            CandidateGraph.Edge ed = graph.edges.get(e);
            BoolVar xv = xe.get(e), ss = s.get(ed.source), mm = m.get(ed.target);
            if (ss == null && mm == null) {
                c.put(e, xv);
                continue;
            }
            BoolVar ce = model.newBoolVar("c" + e);
            model.addImplication(ce, xv);
            List<Literal> clause = new ArrayList<>();
            clause.add(xv.not());
            clause.add(ce);
            if (ss != null) {
                model.addImplication(ce, ss.not());
                clause.add(ss);
            }
            if (mm != null) {
                model.addImplication(ce, mm.not());
                clause.add(mm);
            }
            model.addBoolOr(clause);
            c.put(e, ce);
        }
        // track start / end
        Map<Integer, BoolVar> t = new HashMap<>(nodes.length * 2), u = new HashMap<>(nodes.length * 2);
        for (int v : nodes) {
            BoolVar tv = model.newBoolVar("t" + v), uv = model.newBoolVar("u" + v);
            LinearExprBuilder in = LinearExpr.newBuilder().add(tv), out = LinearExpr.newBuilder().add(uv);
            for (int e : graph.incoming(v)) in.add(c.get(e));
            for (int e : graph.outgoing(v)) out.add(c.get(e));
            model.addEquality(in, x.get(v));
            model.addEquality(out, x.get(v));
            t.put(v, tv);
            u.put(v, uv);
        }
        // forbid low-quality extremities followed by a gap
        if (hard && costs.forbidLowQualityGapExtremities && problem.hasQuality()) {
            for (int e : edgeIdx) {
                CandidateGraph.Edge ed = graph.edges.get(e);
                if (ed.frameDiff <= 1) continue;
                if (!problem.isHighQuality(graph.nodes.get(ed.source))) model.addImplication(c.get(e), t.get(ed.source).not());
                if (!problem.isHighQuality(graph.nodes.get(ed.target))) model.addImplication(c.get(e), u.get(ed.target).not());
            }
        }
        // track length
        boolean lengthTerms = (hard && costs.minTrackLength > 1) || costs.maxTrackLength > 0 || (costs.trackLength != null && costs.trackLengthWeight != 0);
        if (lengthTerms) addTrackLengthStates(model, obj, nodes, edgeIdx, x, c, t);
        // minimal number of high-quality objects per track
        if (hard && costs.minHighQualityObjects > 0) {
            int n = costs.minHighQualityObjects;
            Map<Integer, IntVar> h = new HashMap<>(nodes.length * 2);
            for (int v : nodes) h.put(v, model.newIntVar(0, n, "hq" + v));
            for (int v : nodes) {
                int hq = problem.isHighQuality(graph.nodes.get(v)) ? 1 : 0;
                model.addLessOrEqual(h.get(v), hq).onlyEnforceIf(t.get(v));
                model.addGreaterOrEqual(h.get(v), n).onlyEnforceIf(u.get(v));
            }
            for (int e : edgeIdx) {
                CandidateGraph.Edge ed = graph.edges.get(e);
                int hq = problem.isHighQuality(graph.nodes.get(ed.target)) ? 1 : 0;
                model.addLessOrEqual(LinearExpr.newBuilder().add(h.get(ed.target)).addTerm(h.get(ed.source), -1), hq).onlyEnforceIf(c.get(e));
            }
        }
        // minimal mean quality per track
        if (hard && !Double.isNaN(costs.minMeanQuality) && problem.hasQuality()) {
            Map<Integer, Long> delta = new HashMap<>(nodes.length * 2);
            long lo = 0, hi = 0;
            for (int v : nodes) {
                long d = scale(problem.getQuality(graph.nodes.get(v)) - costs.minMeanQuality);
                delta.put(v, d);
                if (d < 0) lo += d;
                else hi += d;
            }
            Map<Integer, IntVar> q = new HashMap<>(nodes.length * 2);
            for (int v : nodes) q.put(v, model.newIntVar(lo, hi, "q" + v));
            for (int v : nodes) {
                model.addEquality(q.get(v), delta.get(v)).onlyEnforceIf(t.get(v));
                model.addGreaterOrEqual(q.get(v), 0).onlyEnforceIf(u.get(v));
            }
            for (int e : edgeIdx) {
                CandidateGraph.Edge ed = graph.edges.get(e);
                model.addEquality(LinearExpr.newBuilder().add(q.get(ed.target)).addTerm(q.get(ed.source), -1), delta.get(ed.target)).onlyEnforceIf(c.get(e));
            }
        }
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

    /**
     * Track length with explicit age states (tight formulation): z[v][l][k] = 1 iff object v is selected, its track started k frames before (k = K: K frames or more) in layer l (l = 1: the track started at a start border).
     * Continuation links carry the state: f[e][l][k] = 1 iff link e is a continuation and its source is in state (l, k); the target is then in state (l, min(K, k + frame difference)).
     * <ul>
     *     <li>Σ_{l,k} z[v][l][k] = x_v; z[v][l][k] = [k = 0, l = border(v)]·t_v + Σ_in f[e][l][k'] with min(K, k' + d) = k</li>
     *     <li>Σ_{l,k} f[e][l][k] = c_e; Σ_out f[e][l][k] ≤ z[v][l][k]</li>
     *     <li>a track ends at v in state (l, k) with indicator z[v][l][k] - Σ_out f[e][l][k] (linear): soft cost cost(k + 1) in layer 0 (too-long part only in layer 1 or if v is at an end border); hard min: this indicator is 0 for k &lt; min - 1 in layer 0 if v is not at an end border</li>
     *     <li>hard max: no transition beyond age max - 1</li>
     * </ul>
     * On a chain, this is a shortest-path problem over (object, age) states, whose linear relaxation is integral.
     */
    void addTrackLengthStates(CpModel model, LinearExprBuilder obj, int[] nodes, List<Integer> edgeIdx, Map<Integer, BoolVar> x, Map<Integer, BoolVar> c, Map<Integer, BoolVar> t) {
        BorderInfo<S> border = problem.getBorderInfo();
        int minF = Integer.MAX_VALUE, maxF = Integer.MIN_VALUE;
        for (int v : nodes) {
            int f = graph.nodes.get(v).getFrame();
            minF = Math.min(minF, f);
            maxF = Math.max(maxF, f);
        }
        final int K = maxAgeState(maxF - minF);
        final boolean saturated = costs.maxTrackLength <= 0;
        boolean anyStartBorder = Arrays.stream(nodes).anyMatch(v -> border.isStartBorder(graph.nodes.get(v)));
        boolean softCost = costs.trackLength != null && costs.trackLengthWeight != 0;
        boolean hardMin = hardRules() && costs.minTrackLength > 1;
        int nLayers = anyStartBorder && (softCost || hardMin) ? 2 : 1;
        // states
        Map<Integer, BoolVar[][]> z = new HashMap<>(nodes.length * 2);
        for (int v : nodes) {
            int maxK = Math.min(K, graph.nodes.get(v).getFrame() - minF); // a track cannot be older than the component
            BoolVar[][] zv = new BoolVar[nLayers][maxK + 1];
            LinearExprBuilder sum = LinearExpr.newBuilder();
            for (int l = 0; l < nLayers; ++l) {
                for (int k = 0; k <= maxK; ++k) {
                    zv[l][k] = model.newBoolVar("z" + v + "_" + l + "_" + k);
                    sum.add(zv[l][k]);
                }
            }
            model.addEquality(sum, x.get(v));
            z.put(v, zv);
        }
        // transitions
        Map<Integer, LinearExprBuilder[][]> inflow = new HashMap<>(nodes.length * 2), outflow = new HashMap<>(nodes.length * 2);
        for (int v : nodes) {
            BoolVar[][] zv = z.get(v);
            LinearExprBuilder[][] in = new LinearExprBuilder[nLayers][zv[0].length], out = new LinearExprBuilder[nLayers][zv[0].length];
            for (int l = 0; l < nLayers; ++l) for (int k = 0; k < zv[l].length; ++k) {
                in[l][k] = LinearExpr.newBuilder();
                out[l][k] = LinearExpr.newBuilder();
            }
            int startLayer = nLayers == 2 && border.isStartBorder(graph.nodes.get(v)) ? 1 : 0;
            in[startLayer][0].add(t.get(v));
            inflow.put(v, in);
            outflow.put(v, out);
        }
        for (int e : edgeIdx) {
            CandidateGraph.Edge ed = graph.edges.get(e);
            BoolVar[][] zs = z.get(ed.source), zt = z.get(ed.target);
            LinearExprBuilder sum = LinearExpr.newBuilder();
            for (int l = 0; l < nLayers; ++l) {
                for (int k = 0; k < zs[l].length; ++k) {
                    int k2 = k + ed.frameDiff;
                    if (k2 > K) {
                        if (!saturated) continue; // hard max: no transition beyond
                        k2 = K;
                    }
                    if (k2 >= zt[l].length) continue; // unreachable state
                    BoolVar f = model.newBoolVar("f" + e + "_" + l + "_" + k);
                    sum.add(f);
                    outflow.get(ed.source)[l][k].add(f);
                    inflow.get(ed.target)[l][k2].add(f);
                }
            }
            model.addEquality(sum, c.get(e));
        }
        // conservation and costs
        int minLen = costs.minTrackLength;
        for (int v : nodes) {
            BoolVar[][] zv = z.get(v);
            boolean endBorder = border.isEndBorder(graph.nodes.get(v));
            for (int l = 0; l < nLayers; ++l) {
                for (int k = 0; k < zv[l].length; ++k) {
                    model.addEquality(zv[l][k], inflow.get(v)[l][k]);
                    LinearExprBuilder end = LinearExpr.newBuilder().add(zv[l][k]).addTerm(outflow.get(v)[l][k], -1); // track end indicator
                    model.addGreaterOrEqual(end, 0);
                    if (hardMin && l == 0 && !endBorder && k < minLen - 1) model.addEquality(end, 0);
                    if (softCost) {
                        long cost = scale(trackLengthCost(k + 1, l == 1 || endBorder));
                        if (cost != 0) {
                            obj.addTerm(zv[l][k], cost);
                            obj.addTerm(outflow.get(v)[l][k], -cost);
                        }
                    }
                }
            }
        }
    }

    /**
     * Split (forward) or merge (backward) indicator of node {@param v}, and constraints on the number of links in this direction.
     * @return the indicator, or null if the event is not allowed or impossible (in that case at most one link is allowed)
     */
    BoolVar eventVariable(CpModel model, LinearExprBuilder obj, int v, boolean forward, int[] edges, Map<Integer, BoolVar> xe, boolean allowed, int maxChildren) {
        if (edges.length == 0) return null;
        LinearExprBuilder sum = LinearExpr.newBuilder();
        for (int e : edges) sum.add(xe.get(e));
        LinearExpr sumE = sum.build();
        long nSuccessive = Arrays.stream(edges).filter(e -> graph.edges.get(e).frameDiff == 1).count();
        if (!allowed || nSuccessive < 2) {
            model.addLessOrEqual(sumE, 1);
            return null;
        }
        BoolVar ev = model.newBoolVar((forward ? "s" : "m") + v);
        // ev = 1 <=> sum >= 2
        LinearExprBuilder c1 = LinearExpr.newBuilder().add(sumE).addTerm(ev, -2); // sum - 2 ev >= 0
        model.addGreaterOrEqual(c1, 0);
        LinearExprBuilder c2 = LinearExpr.newBuilder().add(sumE).addTerm(ev, -(maxChildren - 1)); // sum - (max-1) ev <= 1
        model.addLessOrEqual(c2, 1);
        double eventCost = (forward ? costs.splitCost : costs.mergeCost) + eventCost(v, forward, MULTIPLE, 1);
        obj.addTerm(ev, scale(eventCost));
        if (maxChildren > 2 && costs.extraChildCost != 0 && nSuccessive > 2) { // cost per child beyond 2
            IntVar extra = model.newIntVar(0, maxChildren - 2, (forward ? "xs" : "xm") + v);
            // extra >= sum - 2
            model.addGreaterOrEqual(LinearExpr.newBuilder().add(extra).addTerm(sumE, -1).add(2), 0);
            obj.addTerm(extra, scale(costs.extraChildCost));
        }
        return ev;
    }

    void addAppearDisappear(CpModel model, LinearExprBuilder obj, int v, BoolVar xv, int[] edges, Map<Integer, BoolVar> xe, boolean appear) {
        double c = appear ? appearCost(v) : disappearCost(v);
        if (c == 0) return;
        BoolVar a = model.newBoolVar((appear ? "a" : "d") + v);
        // a = xv AND no link in this direction
        model.addImplication(a, xv);
        LinearExprBuilder lb = LinearExpr.newBuilder().add(a).addTerm(xv, -1); // a - xv + sum >= 0
        for (int e : edges) {
            model.addBoolOr(new Literal[]{a.not(), xe.get(e).not()});
            lb.add(xe.get(e));
        }
        model.addGreaterOrEqual(lb, 0);
        obj.addTerm(a, scale(c));
    }

    /**
     * Adds the cost of a single link event: applied to link {@param link} if the object at the other end is not a merge (backward) / split (forward)
     */
    void addSingleLinkCost(CpModel model, LinearExprBuilder obj, BoolVar link, BoolVar event, double cost, String name) {
        if (cost == 0) return;
        if (event == null) {
            obj.addTerm(link, scale(cost));
            return;
        }
        BoolVar y = model.newBoolVar(name);
        // y = link AND NOT event
        model.addImplication(y, link);
        model.addImplication(y, event.not());
        model.addBoolOr(new Literal[]{link.not(), event, y});
        obj.addTerm(y, scale(cost));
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
