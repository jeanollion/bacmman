package bacmman.plugins;

/**
 * Type of a parameter optimization problem: a preset of the stages of the optimization and of their objectives (e.g. spot detection, cell segmentation and tracking).
 * The search algorithm, its budget, the optimized parameters and the curated data are set independently.
 * <ul>
 *     <li>segmentation stage: segmentation parameters are optimized for the segmentation objective</li>
 *     <li>tracking stage: with the segmentation fixed, tracking parameters are optimized for the tracking objective</li>
 * </ul>
 * When the tracker of the pipeline segments and tracks jointly, a single joint stage is run with the tracking objective.
 */
public interface OptimizationProblem extends Plugin {
    boolean segmentationStage();
    boolean trackingStage();

    /**
     * @return objective of the segmentation stage, or null: default objective given by the pipeline ({@link OptimizationObjectiveProvider})
     */
    SegmentationObjective getSegmentationObjective();

    /**
     * @return objective of the tracking stage, or null: default objective given by the pipeline ({@link OptimizationObjectiveProvider})
     */
    TrackingObjective getTrackingObjective();
}
