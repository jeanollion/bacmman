package bacmman.plugins;

import bacmman.processing.optimization.OptimizationHint;

/**
 * Problem type of a tracking stage (or of a joint segmentation and tracking stage): objective of the tracking (e.g. AOGM with spots matched center to center)
 */
public interface TrackingProblem extends OptimizationProblem {
    TrackingObjective getObjective();

    @Override
    default OptimizationHint.STAGE getStage() {
        return OptimizationHint.STAGE.TRACKING;
    }
}
