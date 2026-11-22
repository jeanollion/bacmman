package bacmman.plugins;

import bacmman.processing.optimization.OptimizationHint;

/**
 * Problem type of a segmentation stage: objective of the segmentation (e.g. spot detection, cell segmentation accuracy)
 */
public interface SegmentationProblem extends OptimizationProblem {
    SegmentationObjective getObjective();

    /**
     * @return default problem type of the tracking stage that follows this segmentation (e.g. spot tracking after spot detection), or null
     */
    default TrackingProblem getDefaultTrackingProblem() {
        return null;
    }

    @Override
    default OptimizationHint.STAGE getStage() {
        return OptimizationHint.STAGE.SEGMENTATION;
    }
}
