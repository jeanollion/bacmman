package bacmman.plugins.plugins.optimization;

import bacmman.configuration.parameters.BoundedNumberParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.plugins.Hint;
import bacmman.plugins.ParameterSearch;
import bacmman.processing.optimization.CompassSearch;
import bacmman.processing.optimization.TunableParameter;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.ToDoubleFunction;

public class RandomParameterSearch implements ParameterSearch, Hint {
    final BoundedNumberParameter proportion = new BoundedNumberParameter("Global Proportion", 3, 0.5, 0, 1).setHint("How the evaluations are shared between exploring the ranges and refining the best values found. With 80 evaluations (automatic budget for 2 parameters):<ul><li><b>0.5</b> (default): 40 combinations spread over the ranges, then 40 evaluations to refine the best one</li><li><b>0.8</b>: 64 combinations explored, 16 to refine: choose it for wide ranges, or if runs with different <em>Random Seed</em> give quite different values (the best region was not found reliably)</li><li><b>0.2</b>: 16 combinations explored, 64 to refine: choose it if the ranges are narrow and the values found are good but not precise</li></ul>Technical: proportion of the evaluations used by the Latin hypercube sampling (including the current values); the others are used by the compass search refinement of the best sample, with an initial step of 1 ÷ number of samples (in fractions of the ranges)");
    final BoundedNumberParameter seed = new BoundedNumberParameter("Random Seed", 0, 0, 0, null).setHint("Changes which combinations are tried during the exploration. The same value gives the same combinations (the run can be reproduced); another value gives other combinations. If two seeds give similar best values, the search is reliable; if not, increase the number of evaluations or the <em>Global Proportion</em>.<br><br>Technical: seed of the random generator of the Latin hypercube sampling");

    @Override
    public List<CompassSearch.Evaluation> minimize(List<TunableParameter> parameters, ToDoubleFunction<List<TunableParameter>> score, int maxEvaluations, Consumer<String> log) {
        int n = parameters.size();
        int global = (int) Math.round(maxEvaluations * proportion.getDoubleValue());
        Random rand = new Random(seed.getIntValue());
        List<CompassSearch.Evaluation> history = new ArrayList<>();
        double[] bestU = new double[n];
        for (int i = 0; i < n; ++i) bestU[i] = parameters.get(i).toUnit(parameters.get(i).get());
        double best = Double.POSITIVE_INFINITY;
        if (global > 0) { // the current values are one of the samples: the result is never worse than them
            best = evaluate(parameters, bestU, score, history);
            --global;
        }
        // Latin hypercube sampling: each parameter's range is split into "global" strata, each sampled once
        int[][] perm = new int[n][];
        for (int i = 0; i < n; ++i) {
            List<Integer> l = new ArrayList<>();
            for (int k = 0; k < global; ++k) l.add(k);
            Collections.shuffle(l, rand);
            perm[i] = l.stream().mapToInt(Integer::intValue).toArray();
        }
        for (int k = 0; k < global; ++k) {
            double[] u = new double[n];
            for (int i = 0; i < n; ++i) u[i] = (perm[i][k] + rand.nextDouble()) / global;
            double s = evaluate(parameters, u, score, history);
            if (s < best) {
                best = s;
                bestU = u;
            }
        }
        log.accept(String.format("random search: %d global evaluations, best %.4f", history.size(), best));
        for (int i = 0; i < n; ++i) parameters.get(i).set(parameters.get(i).fromUnit(bestU[i]));
        int remaining = maxEvaluations - history.size();
        if (remaining > 0) { // local refinement from the best sample, with a step adapted to the sampling density
            double step = global > 0 ? Math.min(0.25, 1. / global) : 0.25;
            List<CompassSearch.Evaluation> local = new CompassSearch(parameters).setSteps(step, Math.min(step, 1. / 64) / 4).setMaxEvaluations(remaining).setLogger(log).minimize(score);
            CompassSearch.Evaluation localBest = local.remove(local.size() - 1);
            history.addAll(local);
            if (localBest.score <= best) {
                history.add(localBest);
                return history;
            }
            for (int i = 0; i < n; ++i) parameters.get(i).set(parameters.get(i).fromUnit(bestU[i]));
        }
        double[] v = new double[n];
        for (int i = 0; i < n; ++i) v[i] = parameters.get(i).fromUnit(bestU[i]);
        history.add(new CompassSearch.Evaluation(v, best));
        return history;
    }

    static double evaluate(List<TunableParameter> parameters, double[] u, ToDoubleFunction<List<TunableParameter>> score, List<CompassSearch.Evaluation> history) {
        double[] v = new double[u.length];
        for (int i = 0; i < u.length; ++i) {
            v[i] = parameters.get(i).fromUnit(u[i]);
            parameters.get(i).set(v[i]);
        }
        if (!TunableParameter.allValid(parameters)) return Double.POSITIVE_INFINITY; // invalid configuration: not evaluated, not counted (the budget goes to the local refinement)
        double s = score.applyAsDouble(parameters);
        history.add(new CompassSearch.Evaluation(v, s));
        return s;
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{proportion, seed};
    }

    @Override
    public String getHintText() {
        return "Default search. Explores the whole range of each parameter by trying spread-out combinations of values (the current values are always one of them, so the result is never worse), then improves the best one step by step. Less dependent on the starting values than the Compass search: suited to wide ranges, or when quite different settings may work; it needs more evaluations.<br><br>Technical: Latin hypercube sampling (the range of each parameter is cut into as many intervals as samples, each interval is sampled once), then compass search refinement of the best sample, with a step adapted to the sampling density";
    }
}
