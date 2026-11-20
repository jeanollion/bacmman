package bacmman.plugins;

/**
 * Implemented by segmenters (or trackers that segment) that know which criteria suit their objects, used as defaults when their parameters are optimized on curated data. E.g. a spot segmenter returns a detection criterion (sensitivity / specificity relaxed by quality), a cell segmenter a segmentation-accuracy criterion (over- / under-segmentation, contours).
 */
public interface OptimizationObjectiveProvider {
    /**
     * @return default criterion to optimize segmentation parameters
     */
    SegmentationObjective getSegmentationObjective();

    /**
     * @return default criterion to optimize tracking parameters (by default: AOGM with the matching of the segmentation criterion if it defines one)
     */
    default TrackingObjective getTrackingObjective() {
        return null;
    }
}
