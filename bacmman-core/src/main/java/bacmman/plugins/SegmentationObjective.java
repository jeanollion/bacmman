package bacmman.plugins;

import bacmman.processing.optimization.CuratedSample;
import bacmman.processing.optimization.ObjectiveScore;

import java.util.List;

/**
 * Criterion (minimized) used to optimize segmentation parameters on curated data. What matters depends on the objects: e.g. sensitivity / specificity for spots (see SpotDetectionObjective), over- / under-segmentation and contour accuracy for cells (see SegmentationAccuracyObjective).
 * A segmenter (or a tracker that segments) can give its default criterion by implementing {@link OptimizationObjectiveProvider}; the user can choose another one.
 */
public interface SegmentationObjective extends Plugin {
    /**
     * @param samples curated objects and segmented objects (unlinked) of each curated scope
     */
    ObjectiveScore evaluate(List<CuratedSample> samples);
}
