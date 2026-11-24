package bacmman.processing.linking.ilp;

import bacmman.data_structure.GraphObject;
import bacmman.processing.linking.CandidateGraph;

import java.util.*;

import static bacmman.processing.linking.EventProbabilityProvider.EVENT.*;

/**
 * Cost of a solution (selected objects and links) under the full model of a solver (unrounded costs, including track-level terms), and number of violated constraints.
 * Used to assemble the objective of tiled components and to compare tiled and whole-problem solutions.
 */
public class SolutionEvaluator<S extends GraphObject<S>> {
    final AbstractLinkingSolver<S> solver;
    final CandidateGraph<S> graph;

    public SolutionEvaluator(AbstractLinkingSolver<S> solver) {
        this.solver = solver;
        this.graph = solver.graph;
    }

    public static class Result {
        public double cost;
        /** constraint violations: link without its objects, several links without split / merge, split / merge across a gap, many-to-many link, split / merge only link used as continuation, too many children, pinned link not selected, object not kept while objects cannot be discarded */
        public int structureViolations;
        /** hard track-level rules violated (min / max length, high-quality objects, mean quality, low-quality extremities with gap) */
        public int trackRuleViolations;
        /** track-rule violations by rule: min length, max length, high-quality objects, mean quality, low-quality extremity with gap */
        public final int[] trackRuleViolationsByRule = new int[5];
        public int tracks, objects, links;
        @Override public String toString() {
            return String.format("cost=%.4f objects=%d links=%d tracks=%d violations: structure=%d track rules=%d%s", cost, objects, links, tracks, structureViolations, trackRuleViolations, trackRuleViolations == 0 ? "" : " (min length, max length, HQ, mean quality, LQ gap: " + java.util.Arrays.toString(trackRuleViolationsByRule) + ")");
        }
    }

    /**
     * Evaluates the current solution of the solver on {@param nodes} (null: all nodes) and their outgoing links
     */
    public Result evaluate(int[] nodes) {
        return evaluate(nodes, solver::isNodeSelected, solver::isEdgeSelected);
    }

    public Result evaluate(int[] nodes, java.util.function.IntPredicate nodeSelected, java.util.function.IntPredicate edgeSelected) {
        if (nodes == null) {
            nodes = new int[graph.nodes.size()];
            for (int i = 0; i < nodes.length; ++i) nodes[i] = i;
        }
        Result r = new Result();
        ILPCosts costs = solver.costs;
        Map<Integer, Integer> inCount = new HashMap<>(), outCount = new HashMap<>();
        List<Integer> selEdges = new ArrayList<>();
        for (int v : nodes) for (int e : graph.outgoing(v)) {
            if (edgeSelected.test(e)) {
                selEdges.add(e);
                CandidateGraph.Edge ed = graph.edges.get(e);
                outCount.merge(ed.source, 1, Integer::sum);
                inCount.merge(ed.target, 1, Integer::sum);
                if (!nodeSelected.test(ed.source) || !nodeSelected.test(ed.target)) ++r.structureViolations;
            } else if (graph.edges.get(e).pinned) ++r.structureViolations;
        }
        // incoming links from objects outside of nodes (if nodes is a part of the graph)
        Set<Integer> nodeSet = new HashSet<>(nodes.length * 2);
        for (int v : nodes) nodeSet.add(v);
        for (int v : nodes) for (int e : graph.incoming(v)) if (!nodeSet.contains(graph.edges.get(e).source) && edgeSelected.test(e)) inCount.merge(v, 1, Integer::sum);
        double c = 0;
        int maxCh = Math.max(2, costs.maxChildren);
        for (int e : selEdges) {
            CandidateGraph.Edge ed = graph.edges.get(e);
            c += solver.edgeCost[e];
            int in = inCount.get(ed.target), out = outCount.get(ed.source);
            if (in == 1) c += solver.eventCost(ed.target, false, SINGLE, ed.frameDiff);
            if (out == 1) c += solver.eventCost(ed.source, true, SINGLE, ed.frameDiff);
            if (ed.frameDiff > 1 && (in > 1 || out > 1)) ++r.structureViolations;
            if (in > 1 && out > 1) ++r.structureViolations;
            if (ed.eventOnly && in == 1 && out == 1) ++r.structureViolations;
        }
        for (int v : nodes) {
            if (!nodeSelected.test(v)) {
                if (!costs.selectObjects) ++r.structureViolations;
                continue;
            }
            ++r.objects;
            c += solver.nodeCost[v];
            int in = inCount.getOrDefault(v, 0), out = outCount.getOrDefault(v, 0);
            if (in == 0) c += solver.appearCost(v);
            if (out == 0) c += solver.disappearCost(v);
            if (out >= 2) {
                c += costs.splitCost + solver.eventCost(v, true, MULTIPLE, 1) + (costs.maxChildren > 2 ? costs.extraChildCost * (out - 2) : 0);
                if (!solver.problem.allowSplit() || out > maxCh) ++r.structureViolations;
            }
            if (in >= 2) {
                c += costs.mergeCost + solver.eventCost(v, false, MULTIPLE, 1) + (costs.maxChildren > 2 ? costs.extraChildCost * (in - 2) : 0);
                if (!solver.problem.allowMerge() || in > maxCh) ++r.structureViolations;
            }
        }
        r.links = selEdges.size();
        // tracks: chains of continuation links (no split at the source, no merge at the target)
        Map<Integer, Integer> contNext = new HashMap<>();
        Set<Integer> hasContPrev = new HashSet<>();
        for (int e : selEdges) {
            CandidateGraph.Edge ed = graph.edges.get(e);
            if (outCount.get(ed.source) == 1 && inCount.get(ed.target) == 1) {
                contNext.put(ed.source, e);
                hasContPrev.add(ed.target);
            }
        }
        for (int v : nodes) {
            if (!nodeSelected.test(v) || hasContPrev.contains(v)) continue;
            List<Integer> tn = new ArrayList<>(), te = new ArrayList<>();
            tn.add(v);
            int cur = v;
            while (contNext.containsKey(cur)) {
                int e = contNext.get(cur);
                te.add(e);
                cur = graph.edges.get(e).target;
                tn.add(cur);
            }
            ++r.tracks;
            if (costs.hasTrackLevelTerms()) {
                c += trackTerms(tn, te, r);
            }
        }
        r.cost = c;
        return r;
    }

    static void violation(Result r, int rule) {
        ++r.trackRuleViolations;
        ++r.trackRuleViolationsByRule[rule];
    }

    double trackTerms(List<Integer> nodes, List<Integer> edges, Result r) {
        ILPCosts costs = solver.costs;
        int first = nodes.get(0), last = nodes.get(nodes.size() - 1);
        AbstractLinkingSolver.TrackState st = solver.initialState(first);
        int length = graph.nodes.get(last).getFrame() - graph.nodes.get(first).getFrame() + 1 + (st != null ? st.age : 0);
        boolean startB = st != null ? st.border : solver.lengthBorder().isStartBorder(graph.nodes.get(first));
        boolean border = startB || solver.lengthBorder().isEndBorder(graph.nodes.get(last));
        double c = solver.trackLengthCost(length, border);
        if (costs.maxTrackLength > 0 && length > costs.maxTrackLength) violation(r, 1);
        if (solver.hardRules()) {
            if (costs.minTrackLength > 1 && !border && length < costs.minTrackLength) violation(r, 0);
            if (costs.minHighQualityObjects > 0) {
                long n = nodes.stream().filter(v -> solver.problem.isHighQuality(graph.nodes.get(v))).count();
                if (n < costs.minHighQualityObjects) violation(r, 2);
            }
            if (solver.problem.hasQuality() && !Double.isNaN(costs.minMeanQuality)) {
                double q = nodes.stream().mapToDouble(v -> solver.problem.getQuality(graph.nodes.get(v)) - costs.minMeanQuality).sum();
                if (q < -1e-6) violation(r, 3);
            }
            if (solver.problem.hasQuality() && costs.forbidLowQualityGapExtremities && !edges.isEmpty()) {
                if (!solver.problem.isHighQuality(graph.nodes.get(first)) && graph.edges.get(edges.get(0)).frameDiff > 1) violation(r, 4);
                if (!solver.problem.isHighQuality(graph.nodes.get(last)) && graph.edges.get(edges.get(edges.size() - 1)).frameDiff > 1) violation(r, 4);
            }
        }
        return c;
    }
}
