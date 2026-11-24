package bacmman.plugins;

import bacmman.processing.optimization.OptimizationHint;

/**
 * Type of a parameter optimization problem for one stage of the optimization: preset of the objective of the stage (e.g. spot detection for a segmentation stage, cell tracking for a tracking stage). See {@link SegmentationProblem} and {@link TrackingProblem}.
 * Each stage of a pipeline (segmentation then tracking, or a single joint stage) has its own problem type, search algorithm and budget, stored in the optimization settings of the processing chain; a run optimizes one stage or both.
 * Defaults are given by the plugins of the pipeline ({@link OptimizationProblemProvider}).
 */
public interface OptimizationProblem extends Plugin {
    OptimizationHint.STAGE getStage();
}
