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
        double step = initialStep;
        while (step >= minStep && history.size() < maxEvaluations) {
            boolean improved = false;
            for (int i = 0; i < n && history.size() < maxEvaluations; ++i) {
                for (int dir : new int[]{1, -1}) {
                    double[] cand = u.clone();
                    cand[i] = Math.max(0, Math.min(1, u[i] + dir * step));
                    if (cand[i] == u[i]) continue;
                    double s = evaluate(cand, score, cache, history);
                    if (s < best - Math.max(1e-9, minRelativeImprovement * Math.abs(best))) {
                        best = s;
                        u = cand;
                        improved = true;
                        // keep moving in the same direction while it improves
                        while (history.size() < maxEvaluations) {
                            double[] further = u.clone();
                            further[i] = Math.max(0, Math.min(1, u[i] + dir * step));
                            if (further[i] == u[i]) break;
                            double s2 = evaluate(further, score, cache, history);
                            if (s2 < best - Math.max(1e-9, minRelativeImprovement * Math.abs(best))) {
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

    double evaluate(double[] u, ToDoubleFunction<List<TunableParameter>> score, Map<String, Double> cache, List<Evaluation> history) {
        double[] v = values(u);
        String key = Arrays.toString(v);
        Double cached = cache.get(key);
        if (cached != null) return cached;
        for (int i = 0; i < u.length; ++i) parameters.get(i).set(v[i]);
        double s = score.applyAsDouble(parameters);
        cache.put(key, s);
        history.add(new Evaluation(v, s));
        return s;
    }
}
