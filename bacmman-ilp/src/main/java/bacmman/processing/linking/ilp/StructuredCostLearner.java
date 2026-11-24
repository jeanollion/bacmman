package bacmman.processing.linking.ilp;

import bacmman.data_structure.GraphObject;
import bacmman.processing.linking.BorderInfo;
import bacmman.processing.linking.CandidateGraph;
import bacmman.utils.UnaryPair;
import bacmman.utils.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ForkJoinPool;
import java.util.function.Consumer;

/**
 * Structured learning of the costs of the linking model (structured SVM, subgradient method with loss-augmented inference): the weights are learned so that the curated solution of each training problem costs less than any other solution, by a margin equal to its number of errors (unweighted: false and missed objects, wrong and missing links, as the STM criterion).
 * <p>
 * The costs are linear in the weights w = (a, b, c, d, gap, distance, start, end) with the LINEAR object reward and the log-odds link cost:
 * object: -(a × clipped log-odds + b), link: -c × clipped logit P(link) + d + gap × missing frames + distance × d² / dMax², track start (not at a border): start, track end: end.
 * Track-length terms, splits / merges and track quality rules are not supported (they must be off).
 * Learning minimizes λ/2 |w|² + Σ_i max_y [Δ(y*_i, y) + w·Φ_i(y*_i) - w·Φ_i(y)] / N (N: number of objects of the training scopes): at each iteration all training problems are solved with the costs decreased by the errors (loss-augmented inference), and w moves along the difference of the features of the curated and the found solutions. The iterate with the fewest errors with plain inference on the training problems is returned.
 */
public class StructuredCostLearner {
    public final static Logger logger = LoggerFactory.getLogger(StructuredCostLearner.class);
    public static final String[] WEIGHTS = {"object log-odds weight", "object bias", "link log-odds weight", "link bias", "gap cost", "distance weight", "start cost", "end cost"};

    /** @return weights of {@param c} (see {@link #WEIGHTS}) */
    public static double[] weights(ILPCosts c) {
        return new double[]{c.objectProbabilityWeight, c.objectBias, c.linkProbabilityWeight, c.linkBias, c.gapCost, c.distanceWeight, c.startCost, c.endCost};
    }

    /** sets the weights {@param w} (see {@link #WEIGHTS}) and the cost forms they require in {@param c} */
    public static void setWeights(ILPCosts c, double[] w) {
        c.objectReward = ILPCosts.ObjectReward.LINEAR;
        c.linkCostLogOdds = true;
        c.objectProbabilityWeight = w[0];
        c.objectBias = w[1];
        c.linkProbabilityWeight = w[2];
        c.linkBias = w[3];
        c.gapCost = w[4];
        c.distanceWeight = w[5];
        c.startCost = w[6];
        c.endCost = w[7];
    }

    /** weights constrained to be non-negative */
    static final boolean[] NON_NEGATIVE = {true, false, true, false, true, true, true, true};

    /**
     * @return features Φ of a solution (selected nodes / edges of the candidate graph), such that the cost of the solution with the weights w is w·Φ (see {@link #WEIGHTS})
     */
    static <S extends GraphObject<S>> double[] features(CandidateGraph<S> graph, ILPCosts costs, boolean[] nodes, boolean[] edges) {
        double[] phi = new double[WEIGHTS.length];
        int[] in = new int[nodes.length], out = new int[nodes.length];
        double clip = costs.maxLogOdds;
        double dMax = graph.problem.getMaxDistance();
        for (int e = 0; e < edges.length; ++e) {
            if (!edges[e]) continue;
            CandidateGraph.Edge ed = graph.edges.get(e);
            ++out[ed.source];
            ++in[ed.target];
            double p = graph.problem.getLinkProbability(graph.nodes.get(ed.source), graph.nodes.get(ed.target));
            if (!Double.isNaN(p)) {
                double pc = Math.min(1 - costs.minProbability, Math.max(costs.minProbability, p));
                phi[2] -= Math.max(-clip, Math.min(clip, Math.log(pc / (1 - pc))));
            }
            phi[3] += 1;
            phi[4] += ed.frameDiff - 1;
            phi[5] += Double.isFinite(dMax) && dMax > 0 ? ed.squareDistance / (dMax * dMax) : 0;
        }
        BorderInfo<S> border = graph.problem.getBorderInfo();
        for (int v = 0; v < nodes.length; ++v) {
            if (!nodes[v]) continue;
            S o = graph.nodes.get(v);
            double l = graph.problem.hasQuality() ? costs.qualitySlope * (graph.problem.getQuality(o) - graph.problem.getQualityThreshold()) : clip;
            if (Double.isNaN(l)) l = -clip;
            phi[0] -= Math.max(-clip, Math.min(clip, l));
            phi[1] -= 1;
            if (in[v] == 0 && !border.isStartBorder(o)) phi[6] += 1;
            if (out[v] == 0 && !border.isEndBorder(o)) phi[7] += 1;
        }
        return phi;
    }

    /** curated solution of an instance in the candidate graph: nodes that are ground-truth objects, edges that are ground-truth links */
    static <S extends GraphObject<S>> boolean[][] reference(LinkingTrainingSet.Instance<S> inst) {
        CandidateGraph<S> g = inst.graph;
        boolean[] nodes = new boolean[g.nodes.size()], edges = new boolean[g.edges.size()];
        for (int v = 0; v < nodes.length; ++v) nodes[v] = inst.gtObjects.contains(g.nodes.get(v));
        for (int e = 0; e < edges.length; ++e) {
            CandidateGraph.Edge ed = g.edges.get(e);
            edges[e] = nodes[ed.source] && nodes[ed.target] && inst.gtLinks.contains(new UnaryPair<>(g.nodes.get(ed.source), g.nodes.get(ed.target)));
        }
        return new boolean[][]{nodes, edges};
    }

    public static class Result {
        public final double[] weights;
        public final List<String> history = new ArrayList<>();
        public double trainingErrors;
        Result(double[] w) {
            weights = w;
        }
    }

    /**
     * @param costs initial costs (modified: the best weights are set)
     * @param iterations number of passes over the training problems
     * @param lambda L2 regularization
     * @param step initial step (decreases as 1 / sqrt(t))
     */
    public static <S extends GraphObject<S>> Result learn(LinkingTrainingSet<S> training, ILPCosts costs, int iterations, double lambda, double step, int threads, Consumer<String> log) {
        List<LinkingTrainingSet.Instance<S>> insts = training.instances;
        List<boolean[][]> refs = new ArrayList<>();
        int nScope = 0;
        for (LinkingTrainingSet.Instance<S> inst : insts) {
            refs.add(reference(inst));
            nScope += inst.scope.size();
        }
        double norm = Math.max(1, nScope);
        double[] w = weights(costs);
        double[] best = w.clone();
        double bestErr = Double.POSITIVE_INFINITY;
        Result res = new Result(best);
        for (int it = 0; it <= iterations; ++it) {
            setWeights(costs, w);
            // loss-augmented inference (gradient) and plain inference (errors of the current weights) on all problems
            double[] grad = new double[w.length];
            double[] err = new double[2]; // plain errors, hinge loss
            final double[] wc = w.clone();
            ILPCosts cc = costs.duplicate();
            runParallel(threads, () -> Utils.parallel(java.util.stream.IntStream.range(0, insts.size()).boxed(), threads > 1).forEach(i -> {
                LinkingTrainingSet.Instance<S> inst = insts.get(i);
                boolean[][] ref = refs.get(i);
                double[] phiRef = features(inst.graph, cc, ref[0], ref[1]);
                // plain inference
                AbstractLinkingSolver<S> plain = new ILPSolver<>(inst.graph, cc).setNumThreads(1);
                plain.solve();
                double ePlain = hamming(inst, ref, plain.selectedNodes, plain.selectedEdges);
                // loss-augmented inference
                AbstractLinkingSolver<S> aug = new ILPSolver<>(inst.graph, cc).setNumThreads(1);
                double[][] off = lossOffsets(inst, ref);
                aug.addCostOffsets(off[0], off[1]);
                aug.solve();
                double[] phiAug = features(inst.graph, cc, aug.selectedNodes, aug.selectedEdges);
                double hinge = hamming(inst, ref, aug.selectedNodes, aug.selectedEdges);
                for (int k = 0; k < wc.length; ++k) hinge += wc[k] * (phiRef[k] - phiAug[k]);
                synchronized (grad) {
                    for (int k = 0; k < grad.length; ++k) grad[k] += (phiRef[k] - phiAug[k]) / norm;
                    err[0] += ePlain;
                    err[1] += Math.max(0, hinge);
                }
            }));
            String h = String.format("iteration %d: weights %s -> training errors (plain inference) %.0f, hinge loss %.1f", it, describe(w), err[0], err[1]);
            res.history.add(h);
            if (log != null) log.accept(h);
            if (err[0] < bestErr) {
                bestErr = err[0];
                System.arraycopy(w, 0, best, 0, w.length);
            }
            if (it == iterations) break;
            double eta = step / Math.sqrt(it + 1);
            for (int k = 0; k < w.length; ++k) {
                w[k] -= eta * (lambda * w[k] + grad[k]);
                if (NON_NEGATIVE[k] && w[k] < 0) w[k] = 0;
            }
        }
        res.trainingErrors = bestErr;
        setWeights(costs, best);
        return res;
    }

    static String describe(double[] w) {
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < w.length; ++k) sb.append(k == 0 ? "" : ", ").append(WEIGHTS[k]).append('=').append(String.format("%.4f", w[k]));
        return sb.toString();
    }

    /** costs added for loss-augmented inference: selecting a wrong object / link of the scope decreases the cost by 1, selecting a curated one increases it by 1 (constant terms dropped) */
    static <S extends GraphObject<S>> double[][] lossOffsets(LinkingTrainingSet.Instance<S> inst, boolean[][] ref) {
        CandidateGraph<S> g = inst.graph;
        double[] n = new double[g.nodes.size()], e = new double[g.edges.size()];
        for (int v = 0; v < n.length; ++v) if (inst.scope.contains(g.nodes.get(v))) n[v] = ref[0][v] ? 1 : -1;
        for (int k = 0; k < e.length; ++k) {
            CandidateGraph.Edge ed = g.edges.get(k);
            if (inst.scope.contains(g.nodes.get(ed.source)) && inst.scope.contains(g.nodes.get(ed.target))) e[k] = ref[1][k] ? 1 : -1;
        }
        return new double[][]{n, e};
    }

    /** number of objects and links of the scope where the solution differs from the curated one */
    static <S extends GraphObject<S>> double hamming(LinkingTrainingSet.Instance<S> inst, boolean[][] ref, boolean[] nodes, boolean[] edges) {
        CandidateGraph<S> g = inst.graph;
        int d = 0;
        for (int v = 0; v < nodes.length; ++v) if (inst.scope.contains(g.nodes.get(v)) && nodes[v] != ref[0][v]) ++d;
        for (int k = 0; k < edges.length; ++k) {
            CandidateGraph.Edge ed = g.edges.get(k);
            if (inst.scope.contains(g.nodes.get(ed.source)) && inst.scope.contains(g.nodes.get(ed.target)) && edges[k] != ref[1][k]) ++d;
        }
        return d;
    }

    static void runParallel(int threads, Runnable r) {
        if (threads <= 1) {
            r.run();
            return;
        }
        ForkJoinPool pool = new ForkJoinPool(threads);
        try {
            pool.submit(r).get();
        } catch (InterruptedException | ExecutionException ex) {
            throw new RuntimeException(ex.getCause() == null ? ex : ex.getCause());
        } finally {
            pool.shutdown();
        }
    }
}
