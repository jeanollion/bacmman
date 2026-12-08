package bacmman.processing.optimization;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.ToDoubleFunction;

/**
 * Derivative-free minimization of a score over {@link TunableParameter}s (compass / pattern search on normalized coordinates).
 * Suited to piecewise-constant objectives such as tracking or segmentation error counts: each parameter is moved by ±step in turn; improvements are kept, and the step is halved when no move improves the score.
 */
public class CompassSearch {
    public final static Logger logger = LoggerFactory.getLogger(CompassSearch.class);
    final List<TunableParameter> parameters;
    double initialStep = 0.25, minStep = 1. / 64;
    int maxEvaluations = 200;
    double minRelativeImprovement = 0;
    int compensationEvaluations = 4;
    Consumer<String> log = logger::info;

    public static class Evaluation {
        public final double[] values;
        public final double score;
        public Evaluation(double[] values, double score) {
            this.values = values;
            this.score = score;
        }
    }

    public CompassSearch(List<TunableParameter> parameters) {
        this.parameters = parameters;
    }

    public CompassSearch setMaxEvaluations(int maxEvaluations) {
        this.maxEvaluations = maxEvaluations;
        return this;
    }

    /**
     * @param initialStep initial step in normalized coordinates (fraction of the range)
     * @param minStep search stops when the step is below this value
     */
    public CompassSearch setSteps(double initialStep, double minStep) {
        this.initialStep = initialStep;
        this.minStep = minStep;
        return this;
    }

    /**
     * @param minRelativeImprovement a move is accepted only if it decreases the score by at least this fraction of the current score (e.g. 0.002): on flat objectives, differences below the noise level of the evaluation (a few ambiguous objects) do not move the parameters away from their initial values
     */
    public CompassSearch setMinRelativeImprovement(double minRelativeImprovement) {
        this.minRelativeImprovement = minRelativeImprovement;
        return this;
    }

    /**
     * @param compensationEvaluations maximal number of evaluations used to re-tune each parameter influenced by a moved parameter (see {@link TunableParameter#influenced}), before the move is judged
     */
    public CompassSearch setCompensationEvaluations(int compensationEvaluations) {
        this.compensationEvaluations = Math.max(0, compensationEvaluations);
        return this;
    }

    public CompassSearch setLogger(Consumer<String> log) {
        this.log = log;
        return this;
    }

    /**
     * Minimizes {@param score}, starting from the current values of the parameters. The parameters are set to the best values found
     * @param score evaluated after the parameters are set
     * @return all evaluations, the best last
     */
    public List<Evaluation> minimize(ToDoubleFunction<List<TunableParameter>> score) {
        int n = parameters.size();
        double[] u = new double[n];
        for (int i = 0; i < n; ++i) u[i] = parameters.get(i).toUnit(parameters.get(i).get());
        Map<String, Double> cache = new HashMap<>();
        List<Evaluation> history = new ArrayList<>();
        double best = evaluate(u, score, cache, history);
        int[][] influenced = new int[n][];
        for (int i = 0; i < n; ++i) {
            TunableParameter pi = parameters.get(i);
            influenced[i] = java.util.stream.IntStream.range(0, n).filter(j -> parameters.get(j) != pi && pi.influenced.contains(parameters.get(j))).toArray();
        }
        double step = initialStep;
        while (step >= minStep && history.size() < maxEvaluations) {
            boolean improved = false;
            for (int i = 0; i < n && history.size() < maxEvaluations; ++i) {
                for (int dir : new int[]{1, -1}) {
                    double[] cand = u.clone();
                    cand[i] = Math.max(0, Math.min(1, u[i] + dir * step));
                    if (cand[i] == u[i]) continue;
                    double[] move = cand.clone();
                    double s = evaluateCompensated(cand, influenced[i], step, score, cache, history);
                    if (!improves(s, best) && invalid.contains(key(move))) { // move blocked by a validity constraint (e.g. Min ≤ Max of a range): combined with a move of another parameter, the search can slide along the constraint
                        double[] combined = null;
                        for (int j = 0; j < n && combined == null && history.size() < maxEvaluations; ++j) {
                            if (j == i) continue;
                            for (int dj : new int[]{1, -1}) {
                                double[] c = move.clone();
                                c[j] = Math.max(0, Math.min(1, move[j] + dj * step));
                                if (c[j] == move[j]) continue;
                                double sc = evaluateCompensated(c, influenced[i], step, score, cache, history);
                                if (improves(sc, best)) {
                                    s = sc;
                                    combined = c;
                                    break;
                                }
                            }
                        }
                        if (combined != null) {
                            best = s;
                            u = combined;
                            improved = true;
                            break;
                        }
                    }
                    if (improves(s, best)) {
                        best = s;
                        u = cand;
                        improved = true;
                        // keep moving in the same direction while it improves
                        while (history.size() < maxEvaluations) {
                            double[] further = u.clone();
                            further[i] = Math.max(0, Math.min(1, u[i] + dir * step));
                            if (further[i] == u[i]) break;
                            double s2 = evaluateCompensated(further, influenced[i], step, score, cache, history);
                            if (improves(s2, best)) {
                                best = s2;
                                u = further;
                            } else break;
                        }
                        break;
                    }
                }
            }
            if (!improved) step /= 2;
            log.accept(String.format("compass search: %d evaluations, step %.4f, best %.4f: %s", history.size(), step, best, describe(u)));
        }
        for (int i = 0; i < n; ++i) parameters.get(i).set(parameters.get(i).fromUnit(u[i]));
        Evaluation bestEval = new Evaluation(values(u), best);
        history.add(bestEval);
        return history;
    }

    /**
     * Score of {@param u} after a short re-tuning of the parameters {@param influenced} (moves of ±{@param step}, kept while they improve; at most {@link #compensationEvaluations} evaluations each): a move of a parameter that changes the meaning of others is judged with adapted values of the others. {@param u} is updated with the re-tuned values
     */
    double evaluateCompensated(double[] u, int[] influenced, double step, ToDoubleFunction<List<TunableParameter>> score, Map<String, Double> cache, List<Evaluation> history) {
        double s = evaluate(u, score, cache, history);
        for (int d : influenced) {
            int count = 0;
            for (int dir : new int[]{1, -1}) {
                boolean moved = false;
                while (count < compensationEvaluations && history.size() < maxEvaluations) {
                    double[] c = u.clone();
                    c[d] = Math.max(0, Math.min(1, u[d] + dir * step));
                    if (c[d] == u[d]) break;
                    double sc = evaluate(c, score, cache, history);
                    ++count;
                    if (improves(sc, s)) {
                        s = sc;
                        System.arraycopy(c, 0, u, 0, u.length);
                        moved = true;
                    } else break;
                }
                if (moved) break;
            }
        }
        return s;
    }

    /** @return whether {@param s} is better than {@param best} by at least the minimal improvement; any valid score improves on an invalid one (infinite) */
    boolean improves(double s, double best) {
        if (Double.isInfinite(best)) return s < best;
        return s < best - Math.max(1e-9, minRelativeImprovement * Math.abs(best));
    }

    double[] values(double[] u) {
        double[] v = new double[u.length];
        for (int i = 0; i < u.length; ++i) v[i] = parameters.get(i).fromUnit(u[i]);
        return v;
    }

    String describe(double[] u) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < u.length; ++i) {
            if (i > 0) sb.append(", ");
            sb.append(parameters.get(i).name).append('=').append(String.format("%.4g", parameters.get(i).fromUnit(u[i])));
        }
        return sb.toString();
    }

    /** keys of the invalid configurations met by the search (see {@link TunableParameter#isValid}) */
    final Set<String> invalid = new HashSet<>();

    String key(double[] u) {
        return Arrays.toString(values(u));
    }

    double evaluate(double[] u, ToDoubleFunction<List<TunableParameter>> score, Map<String, Double> cache, List<Evaluation> history) {
        double[] v = values(u);
        String key = Arrays.toString(v);
        Double cached = cache.get(key);
        if (cached != null) return cached;
        for (int i = 0; i < u.length; ++i) parameters.get(i).set(v[i]);
        if (!TunableParameter.allValid(parameters)) { // invalid configuration (e.g. Min > Max of a range): not evaluated, not counted
            cache.put(key, Double.POSITIVE_INFINITY);
            invalid.add(key);
            return Double.POSITIVE_INFINITY;
        }
        double s = score.applyAsDouble(parameters);
        cache.put(key, s);
        history.add(new Evaluation(v, s));
        return s;
    }
}
