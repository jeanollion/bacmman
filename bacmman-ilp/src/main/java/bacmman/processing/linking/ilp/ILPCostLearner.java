package bacmman.processing.linking.ilp;

import bacmman.data_structure.GraphObject;
import bacmman.processing.optimization.CompassSearch;
import bacmman.processing.optimization.TunableParameter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Learns the costs of the linking model from curated data: the costs are tuned to minimize the tracking error (weighted AOGM) on a {@link LinkingTrainingSet}, with a {@link CompassSearch}.
 * The distance cost is the unit of all costs and is not tuned.
 */
public class ILPCostLearner {
    public final static Logger logger = LoggerFactory.getLogger(ILPCostLearner.class);

    /**
     * Default tunable costs. Ranges in units of the cost of a link at the maximal distance
     * @param costs the costs that are modified
     */
    public static List<TunableParameter> defaultParameters(ILPCosts costs, boolean split, boolean merge) {
        List<TunableParameter> res = new ArrayList<>();
        res.add(new TunableParameter("startCost", 0.02, 5, true, false, () -> costs.startCost, v -> costs.startCost = v));
        res.add(new TunableParameter("endCost", 0.02, 5, true, false, () -> costs.endCost, v -> costs.endCost = v));
        res.add(new TunableParameter("gapCost", 0.005, 2, true, false, () -> Math.max(0.005, costs.gapCost), v -> costs.gapCost = v));
        if (split) res.add(new TunableParameter("splitCost", 0.02, 10, true, false, () -> costs.splitCost, v -> costs.splitCost = v));
        if (merge) res.add(new TunableParameter("mergeCost", 0.02, 10, true, false, () -> costs.mergeCost, v -> costs.mergeCost = v));
        if (costs.trackLength != null) res.add(new TunableParameter("trackLengthWeight", 0.01, 10, true, false, () -> costs.trackLengthWeight, v -> costs.trackLengthWeight = v));
        if (costs.selectObjects) {
            res.add(new TunableParameter("selectionReward", 0.1, 10, true, false, () -> costs.selectionReward, v -> costs.selectionReward = v));
            res.add(new TunableParameter("qualityWeight", 0.001, 100, true, false, () -> Math.max(0.001, costs.qualityWeight), v -> costs.qualityWeight = v));
        }
        return res;
    }

    /**
     * Tunes {@param parameters} (which modify {@param costs}) to minimize the error on {@param training}
     * @return evaluations of the search, the best last; {@param costs} holds the best values
     */
    public static <S extends GraphObject<S>> List<CompassSearch.Evaluation> learn(LinkingTrainingSet<S> training, ILPCosts costs, List<TunableParameter> parameters, boolean columnGeneration, int threads, int maxEvaluations, Consumer<String> log) {
        CompassSearch search = new CompassSearch(parameters).setMaxEvaluations(maxEvaluations).setLogger(log);
        return search.minimize(p -> {
            LinkingTrainingSet.Errors e = training.evaluate(costs, columnGeneration, threads);
            log.accept("  " + parameters + " -> " + e);
            return e.aogm();
        });
    }
}
