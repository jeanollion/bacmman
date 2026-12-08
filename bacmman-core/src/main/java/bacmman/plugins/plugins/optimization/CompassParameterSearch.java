package bacmman.plugins.plugins.optimization;

import bacmman.configuration.parameters.BoundedNumberParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.plugins.Hint;
import bacmman.plugins.ParameterSearch;
import bacmman.processing.optimization.CompassSearch;
import bacmman.processing.optimization.TunableParameter;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.ToDoubleFunction;

public class CompassParameterSearch implements ParameterSearch, Hint {
    final BoundedNumberParameter initialStep = new BoundedNumberParameter("Initial Step", 4, 0.25, 0.001, 1).setHint("Size of the first changes, as a fraction of the range of each parameter. For a range [1, 5]:<ul><li><b>0.25</b> (default): the first changes are of 1 (a quarter of the range): the search can move away from the current values</li><li><b>0.1</b>: first changes of 0.4: the search stays close to the current values (refining settings that already work)</li><li><b>0.5</b>: first changes of 2: the search explores further, but may skip a narrow good region</li></ul>Technical: initial step in normalized coordinates (fraction of the range, of the logarithm of the range for log-scaled parameters); a step is halved when no move improves the score");
    final BoundedNumberParameter minStep = new BoundedNumberParameter("Min. Step", 5, 1. / 64, 0.00001, 1).setHint("Precision of the final values: the search stops when its changes become smaller than this fraction of the range. For a range [1, 5]:<ul><li><b>1/64 ≈ 0.016</b> (default): final precision ≈ 0.06</li><li><b>0.004</b>: precision ≈ 0.016, two more halvings: about 4 more evaluations per parameter</li><li><b>0.06</b>: precision ≈ 0.25, the search stops sooner</li></ul>A finer precision is useful only if the score changes with such small differences (with few curated objects, it often does not). The search also stops at the maximal number of evaluations.<br><br>Technical: the search stops when the step is below this value (normalized coordinates)");

    double minRelativeImprovement = 0;

    /** @param minRelativeImprovement see {@link CompassSearch#setMinRelativeImprovement} */
    public CompassParameterSearch setMinRelativeImprovement(double minRelativeImprovement) {
        this.minRelativeImprovement = minRelativeImprovement;
        return this;
    }

    public CompassParameterSearch setSteps(double initial, double min) {
        initialStep.setValue(initial);
        minStep.setValue(min);
        return this;
    }

    @Override
    public List<CompassSearch.Evaluation> minimize(List<TunableParameter> parameters, ToDoubleFunction<List<TunableParameter>> score, int maxEvaluations, Consumer<String> log) {
        return new CompassSearch(parameters).setSteps(initialStep.getDoubleValue(), minStep.getDoubleValue()).setMaxEvaluations(maxEvaluations).setMinRelativeImprovement(minRelativeImprovement).setLogger(log).minimize(score);
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{initialStep, minStep};
    }

    @Override
    public String getHintText() {
        return "Improves the parameters step by step, starting from their current values: each parameter is changed a little up and down in turn, and a change is kept if the score improves; when no change helps, the changes get smaller. Reliable and economical, but it finds the best values near the starting point: start from reasonable values, or use the Random search for wide ranges.<br><br>Technical: compass (pattern) search on normalized coordinates (fraction of the range, logarithmic for log-scaled parameters): a move is repeated while it improves, the step is halved when no move improves. Derivative-free and robust to piecewise-constant scores such as error counts. When a parameter that influences others moves, the influenced parameters are re-tuned before the move is judged; moves that give an invalid configuration are not evaluated";
    }
}
