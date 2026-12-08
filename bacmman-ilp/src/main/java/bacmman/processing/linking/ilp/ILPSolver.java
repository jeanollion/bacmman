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
 * <p>Constraints: a link implies both objects; splits / merges only between successive frames, at most {@link ILPCosts#maxChildren} children and {@link ILPCosts#maxParents} parents; no many-to-many link (a link cannot start at a split and end at a merge); without split (resp. merge) an object has at most one next (resp. previous) link; pinned links are selected.</p>
 * <p>Objective: see {@link ILPCosts}. Event probabilities, if provided by the problem, add -w·log(p) to the corresponding indicator: no previous link → a_v, several previous links → m_v, one previous link at frame difference g → link with g ending at a non-merge object (and symmetric forward).</p>
 */
public class ILPSolver<S extends GraphObject<S>> extends AbstractLinkingSolver<S> {

    public ILPSolver(CandidateGraph<S> graph, ILPCosts costs) {
        super(graph, costs);
    }

    boolean lpPresolve = true;
    /** reduced-cost fixing is used for components with at least this number of objects */
    int lpPresolveMinNodes = 30;
    /** reduced-cost threshold of the first phase (cost units) */
    static final double PHASE1_THRESHOLD = 0.5;

    public ILPSolver<S> setLPPresolve(boolean lpPresolve) {
        this.lpPresolve = lpPresolve;
        return this;
    }

    /**
     * @param minNodes reduced-cost fixing is used for components with at least this number of objects
     */
    public ILPSolver<S> setLPPresolveMinNodes(int minNodes) {
        this.lpPresolveMinNodes = minNodes;
        return this;
    }

    @Override
    ILPSolver<S> duplicate(CandidateGraph<S> graph) {
        ILPSolver<S> res = new ILPSolver<>(graph, costs);
        copyParameters(res);
        res.lpPresolve = lpPresolve;
        res.lpPresolveMinNodes = lpPresolveMinNodes;
        res.incumbentTimeLimit = incumbentTimeLimit;
        res.maxBranchAndBoundNodes = maxBranchAndBoundNodes;
        return res;
    }

    @Override
    void solveComponent(int[] nodes, int workers) {
        problem.checkCancelled(); // e.g. cancelled parameter optimization
        if (solvePinned(nodes)) return;
        if (hasCoverGroups(nodes)) { // segmentation alternatives: the whole component with the MIP solver (the reduced-cost fixing splits components by links, which would separate exclusive objects), CP-SAT as fallback
            List<Integer> edgeIdx = new ArrayList<>();
            for (int v : nodes) for (int e : graph.outgoing(v)) edgeIdx.add(e);
            int mip = mipSolver == null ? 0 : solveWithMIP(nodes, null, timeLimit);
            if (mip == 2) {
                addObjective(evaluate(nodes, edgeIdx));
                return;
            }
            boolean[][] best = mip == 1 ? saveSelection(nodes, edgeIdx) : null;
            double bestValue = mip == 1 ? evaluate(nodes, edgeIdx) : Double.POSITIVE_INFINITY;
            try {
                solveRestricted(nodes, workers, null);
                if (best != null && evaluate(nodes, edgeIdx) > bestValue) restoreSelection(nodes, edgeIdx, best);
            } catch (RuntimeException e) {
                if (best == null) throw e;
                restoreSelection(nodes, edgeIdx, best);
            }
            addObjective(evaluate(nodes, edgeIdx));
            return;
        }
        if (lpPresolve && !costs.hasTrackLevelTerms() && nodes.length >= lpPresolveMinNodes) {
            solveWithReducedCostFixing(nodes, workers);
            return;
        }
        addObjective(solveRestricted(nodes, workers, null));
    }

    /**
     * A component whose links are all pinned and that is a valid solution as it is (every object linked; continuations, and splits / merges between successive frames when allowed, at most {@link ILPCosts#maxChildren} children or {@link ILPCosts#maxParents} parents, no many-to-many link; no exclusive group, no track-level term) is kept without solving (e.g. the consistent part of a first linking, see {@link bacmman.processing.linking.LinkingProblem#addPinnedLink(GraphObject, GraphObject, boolean)})
     * @return whether the component was decided
     */
    boolean solvePinned(int[] nodes) {
        if (costs.hasTrackLevelTerms() || hasCoverGroups(nodes)) return false;
        List<Integer> edgeIdx = new ArrayList<>();
        for (int v : nodes) {
            int[] in = graph.incoming(v), out = graph.outgoing(v);
            if (in.length + out.length == 0) return false;
            int maxOut = problem.allowSplit() ? Math.max(1, costs.maxChildren) : 1, maxIn = problem.allowMerge() ? Math.max(1, costs.maxParents) : 1;
            if (out.length > maxOut || in.length > maxIn) return false;
            for (int e : out) {
                CandidateGraph.Edge ed = graph.edges.get(e);
                if (!ed.pinned) return false;
                if (out.length > 1 && (ed.frameDiff != 1 || graph.incoming(ed.target).length > 1)) return false;
                edgeIdx.add(e);
            }
            for (int e : in) {
                CandidateGraph.Edge ed = graph.edges.get(e);
                if (!ed.pinned || (in.length > 1 && ed.frameDiff != 1)) return false;
            }
        }
        for (int v : nodes) selectedNodes[v] = true;
        for (int e : edgeIdx) selectedEdges[e] = true;
        addObjective(evaluate(nodes, edgeIdx));
        return true;
    }

    boolean hasCoverGroups(int[] nodes) {
        if (graph.coverGroups.isEmpty()) return false;
        for (int v : nodes) if (graph.inCoverGroup(v)) return true;
        return false;
    }

    /**
     * @return cover groups whose objects are all in {@param nodes} (a component contains whole groups)
     */
    List<int[]> coverGroups(int[] nodes) {
        if (graph.coverGroups.isEmpty()) return Collections.emptyList();
        Set<int[]> res = new LinkedHashSet<>();
        for (int v : nodes) res.addAll(graph.coverGroups(v));
        return new ArrayList<>(res);
    }

    int[] filter(int[] edges, boolean[] allowed) {
        if (allowed == null) return edges;
        return Arrays.stream(edges).filter(e -> allowed[e]).toArray();
    }

    /**
     * Exact presolve with the linear relaxation (GLOP), for components without track-level terms. All costs are rounded as in CP-SAT, so that bounds are exact.
     * <ul>
     *     <li>a solution containing link e costs at least LB + rc_e (LB: relaxation optimum, rc_e: reduced cost): links with rc_e &gt; UB - LB cannot be part of a solution better than UB</li>
     *     <li>phase 1: links with x_e &gt; 0 in the relaxation or rc_e ≤ {@link #PHASE1_THRESHOLD}. The component is split into the connected components of the remaining links; each one is solved directly if the relaxation is integral on it, otherwise with CP-SAT, given the relaxation bound of the part (the relaxation solution restricted to a part is optimal for the part because removed links are 0 in it) → UB</li>
     *     <li>phase 2: if some links with rc_e ≤ UB - LB were excluded, solve again with them. The result is optimal</li>
     * </ul>
     */
    void solveWithReducedCostFixing(int[] nodes, int workers) {
        long t0 = System.currentTimeMillis();
        List<Integer> edgeIdx = new ArrayList<>();
        for (int v : nodes) for (int e : graph.outgoing(v)) edgeIdx.add(e);
        Relaxation lp = solveRelaxation(nodes, edgeIdx);
        long t1 = System.currentTimeMillis();
        boolean[] allowed1 = new boolean[graph.edges.size()];
        int n1 = 0;
        for (int e : edgeIdx) if (lp.xe.get(e) > 1e-6 || lp.rc.get(e) <= PHASE1_THRESHOLD || graph.edges.get(e).pinned) {
            allowed1[e] = true;
            ++n1;
        }
        int[] stats1 = solveSubComponents(nodes, workers, allowed1, lp);
        double ub = evaluate(nodes, edgeIdx);
        long t2 = System.currentTimeMillis();
        double threshold = ub - lp.value + 1e-6;
        boolean[] allowed2 = new boolean[graph.edges.size()];
        int n2 = 0, added = 0;
        int[] stats2 = null;
        for (int e : edgeIdx) if (allowed1[e] || lp.rc.get(e) <= threshold) {
            allowed2[e] = true;
            ++n2;
            if (!allowed1[e]) ++added;
        }
        if (added > 0) {
            stats2 = solveSubComponents(nodes, workers, allowed2, lp);
            ub = evaluate(nodes, edgeIdx);
        }
        long t3 = System.currentTimeMillis();
        addObjective(ub);
        if (verbose || logger.isDebugEnabled()) logger.info("reduced-cost fixing: {} objects, {} links: LP bound {} ({}ms); phase 1: {} links, {} parts ({} integral, {} with CP-SAT), UB {} ({}ms); phase 2: {} links (+{}){} ({}ms); gap {}", nodes.length, edgeIdx.size(), lp.value, t1 - t0, n1, stats1[0], stats1[1], stats1[2], ub, t2 - t1, n2, added, stats2 == null ? "" : String.format(", %d parts (%d integral, %d with CP-SAT)", stats2[0], stats2[1], stats2[2]), t3 - t2, ub - lp.value);
    }

    static double round(double cost) {
        return scale(cost) / SCALE;
    }

    /**
     * Solves the connected components of {@param nodes} restricted to the allowed links (solutions recorded in selectedNodes / selectedEdges)
     * @return number of parts (with at least 2 objects), parts solved from the relaxation, parts solved with CP-SAT
     */
    int[] solveSubComponents(int[] nodes, int workers, boolean[] allowed, Relaxation lp) {
        Map<Integer, Integer> local = new HashMap<>(nodes.length * 2);
        for (int i = 0; i < nodes.length; ++i) local.put(nodes[i], i);
        int[] parent = new int[nodes.length];
        for (int i = 0; i < parent.length; ++i) parent[i] = i;
        for (int v : nodes) for (int e : graph.outgoing(v)) if (allowed[e]) {
            int a = find(parent, local.get(graph.edges.get(e).source)), b = find(parent, local.get(graph.edges.get(e).target));
            if (a != b) parent[a] = b;
        }
        Map<Integer, List<Integer>> comps = new HashMap<>();
        for (int i = 0; i < nodes.length; ++i) comps.computeIfAbsent(find(parent, i), k -> new ArrayList<>()).add(nodes[i]);
        for (int v : nodes) for (int e : graph.outgoing(v)) selectedEdges[e] = false;
        List<int[]> multi = new ArrayList<>();
        int integral = 0;
        for (List<Integer> c : comps.values()) {
            if (c.size() == 1) solveSingletonValue(c.get(0));
            else {
                int[] part = c.stream().mapToInt(Integer::intValue).toArray();
                if (lp.isIntegral(part)) { // the relaxation is integral on this part: optimal
                    for (int v : part) {
                        selectedNodes[v] = lp.x.get(v) > 0.5;
                        for (int e : graph.outgoing(v)) if (allowed[e]) selectedEdges[e] = lp.xe.get(e) > 0.5;
                    }
                    ++integral;
                } else multi.add(part);
            }
        }
        multi.sort((a, b) -> Integer.compare(b.length, a.length));
        if (workers > 1 && multi.size() > 1) {
            java.util.concurrent.ForkJoinPool pool = new java.util.concurrent.ForkJoinPool(workers);
            try {
                pool.submit(() -> multi.parallelStream().forEach(c -> solveFractionalPart(c, 1, allowed, lp.bound(c)))).get();
            } catch (InterruptedException | java.util.concurrent.ExecutionException ex) {
                throw new RuntimeException(ex.getCause() == null ? ex : ex.getCause());
            } finally {
                pool.shutdown();
            }
        } else for (int[] c : multi) solveFractionalPart(c, workers, allowed, lp.bound(c));
        return new int[]{integral + multi.size(), integral, multi.size()};
    }

    /**
     * MIP solver of OR-Tools (e.g. SCIP, bundled with ortools-java) tried first on parts whose relaxation is fractional, before CP-SAT + branch-and-bound on the relaxation. null: not used.
     * On DiSTNet2D parent tracks (one component of several thousand objects, a few fractional regions), the relaxation-based branch-and-bound re-solves the whole relaxation at each node (seconds) and did not finish within 30 s, and CP-SAT left gaps; the MIP solver closes them (its own presolve, cuts and warm-started dual simplex)
     */
    static String mipSolver = System.getProperty("bacmman.ilp.mipSolver", "SCIP").isEmpty() ? null : System.getProperty("bacmman.ilp.mipSolver", "SCIP");

    /**
     * Solves a part (compact model without track-level terms, costs rounded as in CP-SAT) with the MIP solver {@link #mipSolver}. The solution, if any, is recorded in selectedNodes / selectedEdges
     * @return 2 if the recorded solution is optimal, 1 if a (non-proven) solution is recorded, 0 if none
     */
    int solveWithMIP(int[] nodes, boolean[] allowed, double timeLimitSeconds) {
        List<Integer> edgeIdx = new ArrayList<>();
        for (int v : nodes) for (int e : filter(graph.outgoing(v), allowed)) edgeIdx.add(e);
        long t0 = System.currentTimeMillis();
        LPModel model = buildLP(nodes, edgeIdx, allowed, mipSolver);
        if (model == null) {
            logger.warn("MIP solver {} not available", mipSolver);
            mipSolver = null;
            return 0;
        }
        try {
            for (com.google.ortools.linearsolver.MPVariable v : model.branchable()) v.setInteger(true);
            if (timeLimitSeconds > 0) model.lp.setTimeLimit((long) (timeLimitSeconds * 1000));
            com.google.ortools.linearsolver.MPSolverParameters params = new com.google.ortools.linearsolver.MPSolverParameters();
            params.setDoubleParam(com.google.ortools.linearsolver.MPSolverParameters.DoubleParam.RELATIVE_MIP_GAP, Math.max(relativeGapLimit, 1e-9));
            com.google.ortools.linearsolver.MPSolver.ResultStatus status = model.lp.solve(params);
            boolean optimal = com.google.ortools.linearsolver.MPSolver.ResultStatus.OPTIMAL.equals(status);
            if (optimal || com.google.ortools.linearsolver.MPSolver.ResultStatus.FEASIBLE.equals(status)) {
                for (int v : nodes) selectedNodes[v] = model.x.get(v).solutionValue() > 0.5;
                for (int e : edgeIdx) selectedEdges[e] = model.xe.get(e).solutionValue() > 0.5;
            }
            if (verbose || logger.isDebugEnabled()) logger.info("{}: {} objects, {} links: {}, objective {} ({}ms)", mipSolver, nodes.length, edgeIdx.size(), status, optimal || com.google.ortools.linearsolver.MPSolver.ResultStatus.FEASIBLE.equals(status) ? model.lp.objective().value() : Double.NaN, System.currentTimeMillis() - t0);
            return optimal ? 2 : (com.google.ortools.linearsolver.MPSolver.ResultStatus.FEASIBLE.equals(status) ? 1 : 0);
        } finally {
            model.delete();
        }
    }

    /** time limit (s) of the CP-SAT search that provides the first solution of a part whose relaxation is fractional */
    double incumbentTimeLimit = 2;
    long maxBranchAndBoundNodes = 100000;

    /**
     * A part whose relaxation is fractional: CP-SAT (short time limit, with the relaxation bound) gives a solution, then branch-and-bound on the relaxation closes the gap. If the branch-and-bound is incomplete, CP-SAT continues with the remaining time limit
     */
    void solveFractionalPart(int[] part, int workers, boolean[] allowed, double lowerBound) {
        double tl = timeLimit;
        List<Integer> edgeIdx = new ArrayList<>();
        for (int v : part) for (int e : filter(graph.outgoing(v), allowed)) edgeIdx.add(e);
        int mip = mipSolver == null ? 0 : solveWithMIP(part, allowed, tl);
        if (mip == 2) return; // optimal
        // best solution found so far (a later step that fails or finds a worse solution does not replace it)
        boolean[][] best = mip == 1 ? saveSelection(part, edgeIdx) : null;
        double bestValue = mip == 1 ? evaluate(part, edgeIdx) : Double.POSITIVE_INFINITY;
        double incumbent = solveRestrictedWithTimeLimit(part, workers, allowed, lowerBound, incumbentTimeLimit);
        if (!Double.isNaN(incumbent)) {
            double v = evaluate(part, edgeIdx);
            if (v <= lowerBound + 0.5 / SCALE) return; // optimal
            if (v < bestValue) {
                bestValue = v;
                best = saveSelection(part, edgeIdx);
            }
        }
        if (best != null) restoreSelection(part, edgeIdx, best);
        boolean complete = branchAndBound(part, allowed, bestValue, maxBranchAndBoundNodes, tl); // records only better solutions
        if (complete) return;
        if (best != null) {
            bestValue = evaluate(part, edgeIdx);
            best = saveSelection(part, edgeIdx);
        }
        try {
            solveRestricted(part, workers, allowed, lowerBound); // fall back on CP-SAT
            if (best != null && evaluate(part, edgeIdx) > bestValue) restoreSelection(part, edgeIdx, best);
        } catch (RuntimeException e) {
            if (best == null) throw e;
            restoreSelection(part, edgeIdx, best);
            logger.warn("component of {} objects: CP-SAT found no solution within the time limit, best solution of the MIP solver / branch-and-bound kept (cost {}, lower bound {})", part.length, bestValue, lowerBound);
        }
    }

    boolean[][] saveSelection(int[] nodes, List<Integer> edgeIdx) {
        boolean[][] res = new boolean[2][];
        res[0] = new boolean[nodes.length];
        for (int i = 0; i < nodes.length; ++i) res[0][i] = selectedNodes[nodes[i]];
        res[1] = new boolean[edgeIdx.size()];
        for (int i = 0; i < edgeIdx.size(); ++i) res[1][i] = selectedEdges[edgeIdx.get(i)];
        return res;
    }

    void restoreSelection(int[] nodes, List<Integer> edgeIdx, boolean[][] sel) {
        for (int i = 0; i < nodes.length; ++i) selectedNodes[nodes[i]] = sel[0][i];
        for (int i = 0; i < edgeIdx.size(); ++i) selectedEdges[edgeIdx.get(i)] = sel[1][i];
    }

    /**
     * @return objective (NaN if no solution was found within the time limit; then nothing is recorded)
     */
    double solveRestrictedWithTimeLimit(int[] nodes, int workers, boolean[] allowed, double lowerBound, double seconds) {
        try {
            return solveRestricted(nodes, workers, allowed, lowerBound, seconds);
        } catch (RuntimeException e) {
            return Double.NaN;
        }
    }

    static int find(int[] parent, int i) {
        while (parent[i] != i) {
            parent[i] = parent[parent[i]];
            i = parent[i];
        }
        return i;
    }

    /**
     * Cost of the current solution of a component (compact model without track-level terms, costs rounded as in CP-SAT)
     */
    double evaluate(int[] nodes, List<Integer> edgeIdx) {
        Map<Integer, Integer> inCount = new HashMap<>(), outCount = new HashMap<>();
        double c = 0;
        for (int e : edgeIdx) if (selectedEdges[e]) {
            CandidateGraph.Edge ed = graph.edges.get(e);
            inCount.merge(ed.target, 1, Integer::sum);
            outCount.merge(ed.source, 1, Integer::sum);
            c += round(edgeCost[e]);
        }
        for (int e : edgeIdx) if (selectedEdges[e]) {
            CandidateGraph.Edge ed = graph.edges.get(e);
            if (inCount.get(ed.target) == 1) c += round(eventCost(ed.target, false, SINGLE, ed.frameDiff));
            if (outCount.get(ed.source) == 1) c += round(eventCost(ed.source, true, SINGLE, ed.frameDiff));
        }
        for (int v : nodes) {
            if (!selectedNodes[v]) continue;
            c += round(nodeCost[v]);
            int in = inCount.getOrDefault(v, 0), out = outCount.getOrDefault(v, 0);
            if (in == 0) c += round(appearCost(v));
            if (out == 0) c += round(disappearCost(v));
            if (out >= 2) c += round(costs.splitCost + eventCost(v, true, MULTIPLE, 1)) + round(costs.extraLinkCost(true)) * (out - 2);
            if (in >= 2) c += round(costs.mergeCost + eventCost(v, false, MULTIPLE, 1)) + round(costs.extraLinkCost(false)) * (in - 2);
        }
        return c;
    }

    /**
     * Solution of the linear relaxation
     */
    class Relaxation {
        double value;
        final Map<Integer, Double> x = new HashMap<>(), xe = new HashMap<>(), rc = new HashMap<>();
        /** contribution of the variables attached to each object (object, its outgoing links, its events) to the objective */
        final Map<Integer, Double> contribution = new HashMap<>();
        /** objects whose attached variables are not all integral */
        final Set<Integer> fractional = new HashSet<>();

        boolean isIntegral(int[] part) {
            for (int v : part) if (fractional.contains(v)) return false;
            return true;
        }

        /**
         * @return relaxation bound of a part (sum of contributions)
         */
        double bound(int[] part) {
            double b = 0;
            for (int v : part) b += contribution.getOrDefault(v, 0.);
            return b;
        }

        void attach(int node, com.google.ortools.linearsolver.MPVariable var, double cost) {
            double val = var.solutionValue();
            contribution.merge(node, cost * val, Double::sum);
            if (Math.abs(val - Math.rint(val)) > 1e-6) fractional.add(node);
        }
    }

    /**
     * Linear relaxation of the compact model without track-level terms (costs rounded as in CP-SAT), restricted to the allowed links. The caller must call {@link LPModel#delete()}
     */
    LPModel buildLP(int[] nodes, List<Integer> edgeIdx, boolean[] allowed) {
        return buildLP(nodes, edgeIdx, allowed, "GLOP");
    }

    /**
     * @param solverId OR-Tools linear solver (GLOP: linear relaxation; a MIP solver such as SCIP: variables are continuous, see {@link LPModel#branchable()} to make them integral)
     * @return model, null if the solver is not available
     */
    LPModel buildLP(int[] nodes, List<Integer> edgeIdx, boolean[] allowed, String solverId) {
        LPModel model = new LPModel();
        com.google.ortools.linearsolver.MPSolver lp = com.google.ortools.linearsolver.MPSolver.createSolver(solverId);
        if (lp == null) return null;
        model.lp = lp;
        {
            com.google.ortools.linearsolver.MPObjective o = lp.objective();
            o.setMinimization();
            // variables attached to an object, with their cost, to compute contributions and integrality
            List<Object[]> attached = model.attached;
            Map<Integer, com.google.ortools.linearsolver.MPVariable> x = model.x, xe = model.xe, s = model.s, m = model.m;
            for (int v : nodes) {
                com.google.ortools.linearsolver.MPVariable xv = lp.makeNumVar(isFixed(v) || !(costs.selectObjects || isSecondary(v) || graph.inCoverGroup(v)) ? 1 : 0, 1, "x" + v);
                x.put(v, xv);
                double c = round(nodeCost[v]);
                o.setCoefficient(xv, c);
                attached.add(new Object[]{v, xv, c});
            }
            for (int[] g : coverGroups(nodes)) { // segmentation alternatives: at most one (all objects kept: exactly one) object of each group
                com.google.ortools.linearsolver.MPConstraint cg = lp.makeConstraint(costs.selectObjects ? 0 : 1, 1);
                for (int v : g) cg.setCoefficient(x.get(v), 1);
            }
            Map<Integer, Double> edgeObjCost = new HashMap<>(edgeIdx.size() * 2);
            for (int e : edgeIdx) {
                CandidateGraph.Edge ed = graph.edges.get(e);
                com.google.ortools.linearsolver.MPVariable v = lp.makeNumVar(ed.pinned ? 1 : 0, 1, "e" + e);
                xe.put(e, v);
                double c = round(edgeCost[e]);
                o.setCoefficient(v, c);
                edgeObjCost.put(e, c);
                for (int n : new int[]{ed.source, ed.target}) { // x_e <= x_n
                    com.google.ortools.linearsolver.MPConstraint cs = lp.makeConstraint(Double.NEGATIVE_INFINITY, 0);
                    cs.setCoefficient(v, 1);
                    cs.setCoefficient(x.get(n), -1);
                }
            }
            for (int v : nodes) { // secondary objects: kept only if linked (x <= Σ links)
                if (!isSecondary(v)) continue;
                int[] in = filter(graph.incoming(v), allowed), out = filter(graph.outgoing(v), allowed);
                if (ILPCosts.SecondaryObjects.GAP_FILL.equals(costs.secondaryObjects)) {
                    for (int[] edges : new int[][]{in, out}) {
                        com.google.ortools.linearsolver.MPConstraint c = lp.makeConstraint(Double.NEGATIVE_INFINITY, 0);
                        c.setCoefficient(x.get(v), 1);
                        for (int e : edges) c.setCoefficient(xe.get(e), -1);
                    }
                } else {
                    com.google.ortools.linearsolver.MPConstraint c = lp.makeConstraint(Double.NEGATIVE_INFINITY, 0);
                    c.setCoefficient(x.get(v), 1);
                    for (int e : in) c.setCoefficient(xe.get(e), -1);
                    for (int e : out) c.setCoefficient(xe.get(e), -1);
                }
            }
            for (int v : nodes) {
                for (boolean forward : new boolean[]{true, false}) {
                    int maxCh = costs.maxLinks(forward);
                    int[] edges = filter(forward ? graph.outgoing(v) : graph.incoming(v), allowed);
                    if (edges.length == 0) continue;
                    long nSucc = Arrays.stream(edges).filter(e -> graph.edges.get(e).frameDiff == 1).count();
                    boolean eventAllowed = forward ? problem.allowSplit() : problem.allowMerge();
                    com.google.ortools.linearsolver.MPConstraint hi = lp.makeConstraint(Double.NEGATIVE_INFINITY, 1);
                    for (int e : edges) hi.setCoefficient(xe.get(e), 1);
                    if (!eventAllowed || nSucc < 2) continue;
                    com.google.ortools.linearsolver.MPVariable ev = lp.makeNumVar(0, 1, (forward ? "s" : "m") + v);
                    (forward ? s : m).put(v, ev);
                    hi.setCoefficient(ev, -(maxCh - 1)); // Σ - (max-1) ev <= 1
                    com.google.ortools.linearsolver.MPConstraint lo = lp.makeConstraint(0, Double.POSITIVE_INFINITY); // Σ - 2 ev >= 0
                    for (int e : edges) lo.setCoefficient(xe.get(e), 1);
                    lo.setCoefficient(ev, -2);
                    double c = round((forward ? costs.splitCost : costs.mergeCost) + eventCost(v, forward, MULTIPLE, 1));
                    o.setCoefficient(ev, c);
                    attached.add(new Object[]{v, ev, c});
                    if (costs.extraLinkCost(forward) != 0 && nSucc > 2) {
                        com.google.ortools.linearsolver.MPVariable ex = lp.makeNumVar(0, maxCh - 2, "ex");
                        com.google.ortools.linearsolver.MPConstraint exc = lp.makeConstraint(-2, Double.POSITIVE_INFINITY); // ex - Σ >= -2
                        exc.setCoefficient(ex, 1);
                        for (int e : edges) exc.setCoefficient(xe.get(e), -1);
                        double cx = round(costs.extraLinkCost(forward));
                        o.setCoefficient(ex, cx);
                        attached.add(new Object[]{v, ex, cx});
                    }
                }
                for (boolean appear : new boolean[]{true, false}) { // a >= x - Σ
                    double c = round(appear ? appearCost(v) : disappearCost(v));
                    if (c == 0) continue;
                    com.google.ortools.linearsolver.MPVariable a = lp.makeNumVar(0, 1, "a");
                    o.setCoefficient(a, c);
                    attached.add(new Object[]{v, a, c});
                    com.google.ortools.linearsolver.MPConstraint ac = lp.makeConstraint(0, Double.POSITIVE_INFINITY); // a - x + Σ >= 0
                    ac.setCoefficient(a, 1);
                    ac.setCoefficient(x.get(v), -1);
                    for (int e : filter(appear ? graph.incoming(v) : graph.outgoing(v), allowed)) ac.setCoefficient(xe.get(e), 1);
                }
            }
            for (int e : edgeIdx) {
                CandidateGraph.Edge ed = graph.edges.get(e);
                com.google.ortools.linearsolver.MPVariable v = xe.get(e), ss = s.get(ed.source), mm = m.get(ed.target);
                if (ed.frameDiff > 1) {
                    for (com.google.ortools.linearsolver.MPVariable ev : new com.google.ortools.linearsolver.MPVariable[]{ss, mm}) {
                        if (ev == null) continue;
                        com.google.ortools.linearsolver.MPConstraint c = lp.makeConstraint(Double.NEGATIVE_INFINITY, 1);
                        c.setCoefficient(v, 1);
                        c.setCoefficient(ev, 1);
                    }
                }
                if (ss != null && mm != null) {
                    com.google.ortools.linearsolver.MPConstraint c = lp.makeConstraint(Double.NEGATIVE_INFINITY, 2);
                    c.setCoefficient(v, 1);
                    c.setCoefficient(ss, 1);
                    c.setCoefficient(mm, 1);
                }
                if (ed.eventOnly) { // x_e <= s + m (split: within the split distance, merge: within the merge distance)
                    com.google.ortools.linearsolver.MPConstraint c = lp.makeConstraint(Double.NEGATIVE_INFINITY, 0);
                    c.setCoefficient(v, 1);
                    if (ss != null && problem.canBeSplitLink(ed.squareDistance)) c.setCoefficient(ss, -1);
                    if (mm != null && problem.canBeMergeLink(ed.squareDistance)) c.setCoefficient(mm, -1);
                }
                for (boolean bw : new boolean[]{true, false}) { // single-link probabilities: y >= x_e - event
                    double cost = round(bw ? eventCost(ed.target, false, SINGLE, ed.frameDiff) : eventCost(ed.source, true, SINGLE, ed.frameDiff));
                    if (cost == 0) continue;
                    com.google.ortools.linearsolver.MPVariable ev = bw ? mm : ss;
                    if (ev == null) {
                        o.setCoefficient(v, o.getCoefficient(v) + cost);
                        edgeObjCost.merge(e, cost, Double::sum);
                        continue;
                    }
                    com.google.ortools.linearsolver.MPVariable y = lp.makeNumVar(0, 1, "y");
                    com.google.ortools.linearsolver.MPConstraint c = lp.makeConstraint(0, Double.POSITIVE_INFINITY);
                    c.setCoefficient(y, 1);
                    c.setCoefficient(v, -1);
                    c.setCoefficient(ev, 1);
                    o.setCoefficient(y, cost);
                    attached.add(new Object[]{ed.source, y, cost});
                }
            }
            for (int e : edgeIdx) attached.add(new Object[]{graph.edges.get(e).source, xe.get(e), edgeObjCost.get(e)});
        }
        return model;
    }

    /**
     * Linear relaxation of the compact model without track-level terms, with costs rounded as in CP-SAT
     */
    Relaxation solveRelaxation(int[] nodes, List<Integer> edgeIdx) {
        Relaxation res = new Relaxation();
        LPModel model = buildLP(nodes, edgeIdx, null);
        try {
            com.google.ortools.linearsolver.MPSolver.ResultStatus status = model.lp.solve();
            if (!com.google.ortools.linearsolver.MPSolver.ResultStatus.OPTIMAL.equals(status)) throw new RuntimeException("Linear relaxation not solved: " + status);
            res.value = model.lp.objective().value();
            for (int v : nodes) res.x.put(v, model.x.get(v).solutionValue());
            for (int e : edgeIdx) {
                res.xe.put(e, model.xe.get(e).solutionValue());
                res.rc.put(e, model.xe.get(e).reducedCost());
            }
            for (Object[] a : model.attached) res.attach((Integer) a[0], (com.google.ortools.linearsolver.MPVariable) a[1], (Double) a[2]);
            return res;
        } finally {
            model.delete();
        }
    }

    static class LPModel {
        com.google.ortools.linearsolver.MPSolver lp;
        final List<Object[]> attached = new ArrayList<>();
        final Map<Integer, com.google.ortools.linearsolver.MPVariable> x = new HashMap<>(), xe = new HashMap<>(), s = new HashMap<>(), m = new HashMap<>();
        void delete() {
            if (lp != null) lp.delete();
            lp = null;
        }
        /** variables that must be integral: objects, links, split / merge indicators */
        List<com.google.ortools.linearsolver.MPVariable> branchable() {
            List<com.google.ortools.linearsolver.MPVariable> res = new ArrayList<>(x.size() + xe.size() + s.size() + m.size());
            res.addAll(s.values());
            res.addAll(m.values());
            res.addAll(xe.values());
            res.addAll(x.values());
            return res;
        }
    }

    /**
     * Branch-and-bound on the linear relaxation of a part (no track-level terms): depth-first, branching on the most fractional variable (rounded value first), pruning with the incumbent. Records the best solution found in selectedNodes / selectedEdges.
     * @param incumbent cost of the current solution of the part (recorded), or +∞
     * @return true if the search was complete (the recorded solution is optimal)
     */
    boolean branchAndBound(int[] nodes, boolean[] allowed, double incumbent, long maxNodes, double timeLimitSeconds) {
        List<Integer> edgeIdx = new ArrayList<>();
        for (int v : nodes) for (int e : filter(graph.outgoing(v), allowed)) edgeIdx.add(e);
        LPModel model = buildLP(nodes, edgeIdx, allowed);
        long t0 = System.currentTimeMillis();
        try {
            List<com.google.ortools.linearsolver.MPVariable> vars = model.branchable();
            Map<com.google.ortools.linearsolver.MPVariable, double[]> bounds0 = new HashMap<>();
            for (com.google.ortools.linearsolver.MPVariable v : vars) bounds0.put(v, new double[]{v.lb(), v.ub()});
            Deque<List<Object[]>> stack = new ArrayDeque<>(); // fixings: {variable, value}
            stack.push(new ArrayList<>());
            long nodeCount = 0;
            double best = incumbent;
            boolean complete = true;
            while (!stack.isEmpty()) {
                if (++nodeCount > maxNodes || (timeLimitSeconds > 0 && System.currentTimeMillis() - t0 > timeLimitSeconds * 1000)) {
                    complete = false;
                    break;
                }
                List<Object[]> fix = stack.pop();
                for (com.google.ortools.linearsolver.MPVariable v : vars) {
                    double[] b = bounds0.get(v);
                    v.setBounds(b[0], b[1]);
                }
                for (Object[] f : fix) {
                    double val = (Double) f[1];
                    ((com.google.ortools.linearsolver.MPVariable) f[0]).setBounds(val, val);
                }
                com.google.ortools.linearsolver.MPSolver.ResultStatus status = model.lp.solve();
                if (!com.google.ortools.linearsolver.MPSolver.ResultStatus.OPTIMAL.equals(status)) continue; // infeasible
                double value = model.lp.objective().value();
                if (value >= best - 0.5 / SCALE) continue; // cannot improve (costs are multiples of 1/SCALE)
                com.google.ortools.linearsolver.MPVariable branch = null;
                double bestFrac = 1e-6;
                for (com.google.ortools.linearsolver.MPVariable v : vars) {
                    double val = v.solutionValue();
                    double frac = Math.abs(val - Math.rint(val));
                    if (frac > bestFrac) {
                        bestFrac = frac;
                        branch = v;
                    }
                }
                if (branch == null) { // integral: new incumbent
                    best = value;
                    for (int v : nodes) selectedNodes[v] = model.x.get(v).solutionValue() > 0.5;
                    for (int e : edgeIdx) selectedEdges[e] = model.xe.get(e).solutionValue() > 0.5;
                    continue;
                }
                double val = branch.solutionValue();
                List<Object[]> down = new ArrayList<>(fix), up = new ArrayList<>(fix);
                down.add(new Object[]{branch, 0.});
                up.add(new Object[]{branch, 1.});
                if (val >= 0.5) { // explore the rounded value first (pushed last)
                    stack.push(down);
                    stack.push(up);
                } else {
                    stack.push(up);
                    stack.push(down);
                }
            }
            if (verbose || logger.isDebugEnabled()) logger.info("branch-and-bound: {} objects, {} links: {} nodes, complete: {}, best: {} ({}ms)", nodes.length, edgeIdx.size(), nodeCount, complete, best, System.currentTimeMillis() - t0);
            return complete;
        } finally {
            model.delete();
        }
    }

    /**
     * Solves a component, restricted to the allowed links ({@param allowed} null: all links). The solution is recorded in selectedNodes / selectedEdges
     * @return objective value (rounded costs)
     */
    double solveRestricted(int[] nodes, int workers, boolean[] allowed) {
        return solveRestricted(nodes, workers, allowed, Double.NaN);
    }

    /**
     * @param lowerBound lower bound of the optimal cost (e.g. from the linear relaxation, costs rounded as in CP-SAT), added as a constraint on the objective so that CP-SAT can prove optimality as soon as it is reached. NaN: none
     */
    double solveRestricted(int[] nodes, int workers, boolean[] allowed, double lowerBound) {
        return solveRestricted(nodes, workers, allowed, lowerBound, timeLimit);
    }

    double solveRestricted(int[] nodes, int workers, boolean[] allowed, double lowerBound, double timeLimit) {
        CpModel model = new CpModel();
        Map<Integer, BoolVar> x = new HashMap<>(nodes.length * 2);
        Set<Integer> nodeSet = new HashSet<>(nodes.length * 2);
        for (int v : nodes) nodeSet.add(v);
        for (int v : nodes) {
            BoolVar xv = model.newBoolVar("x" + v);
            x.put(v, xv);
            if (isFixed(v) || (!costs.selectObjects && !isSecondary(v) && !graph.inCoverGroup(v))) model.addEquality(xv, 1);
        }
        for (int[] g : coverGroups(nodes)) { // segmentation alternatives
            Literal[] lits = new Literal[g.length];
            for (int i = 0; i < g.length; ++i) lits[i] = x.get(g[i]);
            if (costs.selectObjects) model.addAtMostOne(lits);
            else model.addExactlyOne(lits);
        }
        List<Integer> edgeIdx = new ArrayList<>();
        for (int v : nodes) for (int e : filter(graph.outgoing(v), allowed)) edgeIdx.add(e);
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
        Map<Integer, BoolVar> s = new HashMap<>(), m = new HashMap<>();
        for (int v : nodes) {
            BoolVar xv = x.get(v);
            obj.addTerm(xv, scale(nodeCost[v]));
            int[] out = filter(graph.outgoing(v), allowed), in = filter(graph.incoming(v), allowed);
            // split
            s.put(v, eventVariable(model, obj, v, true, out, xe, split, costs.maxLinks(true)));
            m.put(v, eventVariable(model, obj, v, false, in, xe, merge, costs.maxLinks(false)));
            // appear / disappear
            addAppearDisappear(model, obj, v, xv, in, xe, true);
            addAppearDisappear(model, obj, v, xv, out, xe, false);
            if (isSecondary(v)) { // secondary objects: kept only if linked
                if (ILPCosts.SecondaryObjects.GAP_FILL.equals(costs.secondaryObjects)) {
                    for (int[] edges : new int[][]{in, out}) {
                        LinearExprBuilder sum = LinearExpr.newBuilder();
                        for (int e : edges) sum.add(xe.get(e));
                        model.addLessOrEqual(xv, sum);
                    }
                } else {
                    LinearExprBuilder sum = LinearExpr.newBuilder();
                    for (int e : in) sum.add(xe.get(e));
                    for (int e : out) sum.add(xe.get(e));
                    model.addLessOrEqual(xv, sum);
                }
            }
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
            if (ed.eventOnly) { // only a split link (within the split distance) or merge link (within the merge distance)
                BoolVar sOk = ss != null && problem.canBeSplitLink(ed.squareDistance) ? ss : null, mOk = mm != null && problem.canBeMergeLink(ed.squareDistance) ? mm : null;
                if (sOk == null && mOk == null) model.addEquality(var, 0);
                else if (sOk == null) model.addImplication(var, mOk);
                else if (mOk == null) model.addImplication(var, sOk);
                else model.addBoolOr(new Literal[]{var.not(), sOk, mOk});
            }
            // single-link probabilities
            double cBW = eventCost(ed.target, false, SINGLE, ed.frameDiff);
            double cFW = eventCost(ed.source, true, SINGLE, ed.frameDiff);
            addSingleLinkCost(model, obj, var, mm, cBW, "bw" + e);
            addSingleLinkCost(model, obj, var, ss, cFW, "fw" + e);
        }
        if (costs.hasTrackLevelTerms()) addTrackLevelTerms(model, obj, nodes, edgeIdx, x, xe, s, m);
        LinearExpr objective = obj.build();
        if (!Double.isNaN(lowerBound)) model.addGreaterOrEqual(objective, (long) Math.ceil(lowerBound * SCALE - 1e-3));
        model.minimize(objective);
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
        CpSolverStatus status = solveCancellable(solver, model);
        if (!CpSolverStatus.OPTIMAL.equals(status) && !CpSolverStatus.FEASIBLE.equals(status)) {
            throw new RuntimeException("ILP linking: no solution for a component of " + nodes.length + " objects. Status: " + status + (CpSolverStatus.UNKNOWN.equals(status) ? " (time limit reached before any solution was found)" : ""));
        }
        if (CpSolverStatus.FEASIBLE.equals(status)) logger.warn("ILP linking: solution not proven optimal for a component of {} objects (objective: {}, bound: {})", nodes.length, solver.objectiveValue() / SCALE, solver.bestObjectiveBound() / SCALE);
        for (int v : nodes) selectedNodes[v] = solver.booleanValue(x.get(v));
        for (int e : edgeIdx) selectedEdges[e] = solver.booleanValue(xe.get(e));
        if (verbose) logger.info("component: {} objects, {} links: {}", nodes.length, edgeIdx.size(), solver.responseStats());
        return solver.objectiveValue() / SCALE;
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
        BorderInfo<S> border = border();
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
                if (!problem.isHighQuality(graph.nodes.get(ed.source)) && !inherited(ed.source)) model.addImplication(c.get(e), t.get(ed.source).not());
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
                TrackState st = initialState(v);
                int hq = st != null ? Math.min(n, st.hqCount) : problem.isHighQuality(graph.nodes.get(v)) ? 1 : 0;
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
            Map<Integer, Long> start = new HashMap<>(nodes.length * 2); // value at a track start (inherited sum for objects whose track started outside of the graph)
            for (int v : nodes) {
                long d = scale(problem.getQuality(graph.nodes.get(v)) - costs.minMeanQuality);
                delta.put(v, d);
                if (d < 0) lo += d;
                else hi += d;
                TrackState st = initialState(v);
                long s0 = st != null ? scale(st.qualitySum) : d;
                start.put(v, s0);
                if (st != null) {
                    if (s0 < 0) lo += s0;
                    else hi += s0;
                }
            }
            Map<Integer, IntVar> q = new HashMap<>(nodes.length * 2);
            for (int v : nodes) q.put(v, model.newIntVar(lo, hi, "q" + v));
            for (int v : nodes) {
                model.addEquality(q.get(v), start.get(v)).onlyEnforceIf(t.get(v));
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
        BorderInfo<S> border = lengthBorder();
        int minF = Integer.MAX_VALUE, maxF = Integer.MIN_VALUE;
        for (int v : nodes) {
            int f = graph.nodes.get(v).getFrame();
            minF = Math.min(minF, f);
            maxF = Math.max(maxF, f);
        }
        int inheritedAge = maxInheritedAge(nodes);
        final int K = maxAgeState(maxF - minF + inheritedAge);
        final boolean saturated = costs.maxTrackLength <= 0;
        boolean anyStartBorder = Arrays.stream(nodes).anyMatch(v -> initialState(v) != null ? initialState(v).border : border.isStartBorder(graph.nodes.get(v)));
        boolean softCost = costs.trackLength != null && costs.trackLengthWeight != 0;
        boolean hardMin = hardRules() && costs.minTrackLength > 1;
        int nLayers = anyStartBorder && (softCost || hardMin) ? 2 : 1;
        // states
        Map<Integer, BoolVar[][]> z = new HashMap<>(nodes.length * 2);
        for (int v : nodes) {
            int maxK = Math.min(K, graph.nodes.get(v).getFrame() - minF + inheritedAge); // a track cannot be older than the component (plus inherited ages)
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
            TrackState st = initialState(v);
            int startLayer = nLayers == 2 && (st != null ? st.border : border.isStartBorder(graph.nodes.get(v))) ? 1 : 0;
            int startAge = st != null ? Math.min(st.age, zv[startLayer].length - 1) : 0; // a track that started outside of the graph continues with its age
            in[startLayer][startAge].add(t.get(v));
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

    boolean inherited(int v) {
        TrackState st = initialState(v);
        return st != null && st.age > 0;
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
        if (maxChildren > 2 && costs.extraLinkCost(forward) != 0 && nSuccessive > 2) { // cost per child (parent) beyond 2
            IntVar extra = model.newIntVar(0, maxChildren - 2, (forward ? "xs" : "xm") + v);
            // extra >= sum - 2
            model.addGreaterOrEqual(LinearExpr.newBuilder().add(extra).addTerm(sumE, -1).add(2), 0);
            obj.addTerm(extra, scale(costs.extraLinkCost(forward)));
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
