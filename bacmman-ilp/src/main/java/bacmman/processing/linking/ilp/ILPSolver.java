package bacmman.processing.linking.ilp;

import bacmman.data_structure.GraphObject;
import bacmman.processing.linking.BorderInfo;
import bacmman.processing.linking.CandidateGraph;
import bacmman.processing.linking.EventProbabilityProvider;
import bacmman.processing.linking.LinkingProblem;
import com.google.ortools.sat.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.stream.Collectors;

import static bacmman.processing.linking.EventProbabilityProvider.EVENT.*;

/**
 * Compact global linking model solved with OR-Tools CP-SAT: one variable per object and per candidate link. Each weakly connected component of the candidate graph is solved independently (exact).
 * <p>Variables: x_v (object kept), x_e (link selected), split s_v, merge m_v, appear a_v (kept, no previous link), disappear d_v (kept, no next link).</p>
 * <p>Constraints: a link implies both objects; splits / merges only between successive frames, at most {@link ILPCosts#maxChildren} children / parents; no many-to-many link (a link cannot start at a split and end at a merge); without split (resp. merge) an object has at most one next (resp. previous) link; pinned links are selected.</p>
 * <p>Objective: see {@link ILPCosts}. Event probabilities, if provided by the problem, add -w·log(p) to the corresponding indicator: no previous link → a_v, several previous links → m_v, one previous link at frame difference g → link with g ending at a non-merge object (and symmetric forward).</p>
 */
public class ILPSolver<S extends GraphObject<S>> extends AbstractLinkingSolver<S> {

    public ILPSolver(CandidateGraph<S> graph, ILPCosts costs) {
        super(graph, costs);
    }

    @Override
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
            if (ed.eventOnly) { // only a split or merge link
                if (ss == null && mm == null) model.addEquality(var, 0);
                else if (ss == null) model.addImplication(var, mm);
                else if (mm == null) model.addImplication(var, ss);
                else model.addBoolOr(new Literal[]{var.not(), ss, mm});
            }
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

}
