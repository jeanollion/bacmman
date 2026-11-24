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
    final BoundedNumberParameter initialStep = new BoundedNumberParameter("Initial Step", 4, 0.25, 0.001, 1).setHint("Initial step, as a fraction of the range of each parameter (normalized coordinates)");
    final BoundedNumberParameter minStep = new BoundedNumberParameter("Min. Step", 5, 1. / 64, 0.00001, 1).setHint("The search stops when the step is below this value");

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
        return "Compass (pattern) search: each parameter is moved by ± step in turn, improvements are kept, and the step is halved when no move improves the score. Derivative-free and robust to piecewise-constant scores such as error counts. Local search: starts from the current values";
    }
}
