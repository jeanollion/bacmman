package bacmman.processing.optimization;

import bacmman.configuration.parameters.AbstractChoiceParameter;
import bacmman.configuration.parameters.NumberParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.PluginParameter;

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
    boolean tunable = true;
    final java.util.List<Parameter> influenced = new java.util.ArrayList<>();

    public OptimizationHint(Parameter parameter) {
        if (!(parameter instanceof NumberParameter) && !(parameter instanceof AbstractChoiceParameter)) throw new IllegalArgumentException("Parameter " + parameter.getName() + " is neither numerical nor a choice");
        this.parameter = parameter;
    }

    public static OptimizationHint of(Parameter parameter) {
        return new OptimizationHint(parameter);
    }

    /**
     * Hint on a parameter of a nested plugin (e.g. a parameter of the thresholder of a segmenter), that overrides the hint of the nested plugin
     * @param pluginParameter plugin parameter of the plugin giving the hint
     * @param name name of the parameter of the nested plugin
     * @return the hint, or null if the nested plugin has no numerical / choice parameter with this name
     */
    public static OptimizationHint ofNested(PluginParameter<?> pluginParameter, String name) {
        for (Object c : pluginParameter.getChildren()) {
            Parameter p = (Parameter) c;
            if (name.equals(p.getName()) && (p instanceof NumberParameter || p instanceof AbstractChoiceParameter)) return new OptimizationHint(p);
        }
        return null;
    }

    /**
     * Hint with a range around the current value of {@param parameter}: from value / {@param factor} to value × {@param factor} (logarithmic scale), mirrored for a negative value; [{@param minIfZero}, {@param maxIfZero}] if the value is zero
     */
    public static OptimizationHint aroundValue(NumberParameter<?> parameter, double factor, double minIfZero, double maxIfZero) {
        double v = parameter.getDoubleValue();
        OptimizationHint h = of(parameter);
        if (v > 0) h.range(v / factor, v * factor).log(true);
        else if (v < 0) h.range(v * factor, v / factor).log(false);
        else h.range(minIfZero, maxIfZero).log(false);
        return h;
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

    /**
     * Not tunable: the parameter is never proposed for optimization, and cannot be selected (e.g. a normalization scheme: changing it changes the scale of the thresholds completely, which a search cannot follow)
     */
    public OptimizationHint tunable(boolean tunable) {
        this.tunable = tunable;
        return this;
    }

    /**
     * One-way influence: changing this parameter changes the meaning (scale) of {@param targets} (or of the tunable parameters they contain, e.g. the value of a threshold plugin), e.g. the smoothing scale and an intensity threshold on the smoothed image.
     * When the search moves this parameter, it re-tunes the influenced parameters before judging the move
     */
    public OptimizationHint influences(Parameter... targets) {
        for (Parameter t : targets) if (t != null) influenced.add(t);
        return this;
    }

    public boolean isTunable() {
        return tunable;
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
