package bacmman.processing.optimization;

import bacmman.configuration.parameters.AbstractChoiceParameter;
import bacmman.configuration.parameters.NumberParameter;
import bacmman.configuration.parameters.Parameter;

import java.util.Arrays;
import java.util.List;

/**
 * Hint given by a plugin ({@link bacmman.plugins.Optimizable}) on one of its parameters: default optimization range, scale, choices, stage and relations to other parameters.
 * Unset fields are resolved by {@link OptimizationHints}: range from the bounds of the parameter, stage from the type of the plugin.
 */
public class OptimizationHint {
    public enum STAGE {SEGMENTATION, TRACKING, ANY}
    public final Parameter parameter;
    Double min, max;
    Boolean log;
    List<String> choices;
    STAGE stage = STAGE.ANY;
    Parameter relativeTo;
    double ratio = 1;
    boolean selectedByDefault = true;

    public OptimizationHint(Parameter parameter) {
        if (!(parameter instanceof NumberParameter) && !(parameter instanceof AbstractChoiceParameter)) throw new IllegalArgumentException("Parameter " + parameter.getName() + " is neither numerical nor a choice");
        this.parameter = parameter;
    }

    public static OptimizationHint of(Parameter parameter) {
        return new OptimizationHint(parameter);
    }

    /** numerical parameter: default optimization range */
    public OptimizationHint range(double min, double max) {
        this.min = min;
        this.max = max;
        return this;
    }

    public OptimizationHint log(boolean log) {
        this.log = log;
        return this;
    }

    /** choice parameter: choices tried by default (default: all) */
    public OptimizationHint choices(String... choices) {
        this.choices = choices == null || choices.length == 0 ? null : Arrays.asList(choices);
        return this;
    }

    public OptimizationHint stage(STAGE stage) {
        this.stage = stage;
        return this;
    }

    /**
     * Derived parameter: not optimized, its value is set to {@param ratio} × the value of {@param source} (numerical parameter of the same plugin)
     */
    public OptimizationHint relativeTo(Parameter source, double ratio) {
        this.relativeTo = source;
        this.ratio = ratio;
        return this;
    }

    /** whether the parameter is selected for optimization by default (otherwise it is only proposed) */
    public OptimizationHint selectedByDefault(boolean selected) {
        this.selectedByDefault = selected;
        return this;
    }

    public Double getMin() {
        return min;
    }

    public Double getMax() {
        return max;
    }

    public Boolean getLog() {
        return log;
    }

    public List<String> getChoices() {
        return choices;
    }

    public STAGE getStage() {
        return stage;
    }

    public Parameter getRelativeTo() {
        return relativeTo;
    }

    public double getRatio() {
        return ratio;
    }

    public boolean isSelectedByDefault() {
        return selectedByDefault;
    }
}
