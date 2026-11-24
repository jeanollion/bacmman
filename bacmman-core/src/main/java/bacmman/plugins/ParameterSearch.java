package bacmman.plugins;

import bacmman.processing.optimization.CompassSearch;
import bacmman.processing.optimization.TunableParameter;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.ToDoubleFunction;

/**
 * Search algorithm (solver) of a parameter optimization: minimizes a score over numerical parameters ({@link TunableParameter}, normalized coordinates in [0, 1]).
 * Choice parameters are enumerated by the optimizer ({@link bacmman.processing.optimization.ProcessingOptimizer}): a search is run for each combination of choices.
 * The score function can throw {@link bacmman.processing.optimization.OptimizationCancelledException} (optimization cancelled): the search must let it propagate.
 */
public interface ParameterSearch extends Plugin {
    /**
     * Minimizes {@param score}, starting from the current values of {@param parameters} (warm start). The parameters are set to the best values found
     * @param score evaluated after the parameters are set
     * @param maxEvaluations maximal number of evaluations
     * @return all evaluations, the best one last
     */
    List<CompassSearch.Evaluation> minimize(List<TunableParameter> parameters, ToDoubleFunction<List<TunableParameter>> score, int maxEvaluations, Consumer<String> log);
}
