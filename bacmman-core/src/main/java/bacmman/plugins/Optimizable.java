package bacmman.plugins;

import bacmman.configuration.parameters.Parameter;
import bacmman.processing.optimization.OptimizationHint;

import java.util.List;

/**
 * Optional interface of any plugin (segmenter, tracker, linker, pre/post filter, thresholder…) that declares which of its parameters are worth tuning by parameter optimization, with default optimization ranges (see {@link OptimizationHint}).
 * Hints are code: they are not stored in the configuration. The user can override them (see {@link bacmman.processing.optimization.OptimizationSettings}); parameters without hint can also be optimized.
 */
public interface Optimizable {
    /**
     * @return hints on parameters of this plugin instance: each hint refers to a parameter returned by {@link Plugin#getParameters()} (or a descendant)
     */
    List<OptimizationHint> getOptimizationHints();

    /**
     * Parameters dedicated to the optimization of this plugin (e.g. a setting of the search that is specific to the plugin): they are not shown in the processing configuration, but in the optimization settings, and their values are stored in the optimization settings of the processing chain
     */
    default Parameter[] getOptimizationParameters() {
        return new Parameter[0];
    }
}
