package bacmman.plugins;

/**
 * Optional interface of plugins (segmenters, trackers) that give the default problem types of the parameter optimization of a pipeline that contains them (e.g. a spot segmenter: spot detection then spot tracking).
 * The first provider of the pipeline (depth-first: the tracker before its nested segmenter) is used; see {@link bacmman.processing.optimization.OptimizationSettings#getProblem}.
 */
public interface OptimizationProblemProvider {
    /**
     * @return default problem type of the segmentation stage, or null
     */
    SegmentationProblem getSegmentationProblem();

    /**
     * @return default problem type of the tracking stage, or null (then the default of the segmentation problem is used)
     */
    default TrackingProblem getTrackingProblem() {
        return null;
    }
}
