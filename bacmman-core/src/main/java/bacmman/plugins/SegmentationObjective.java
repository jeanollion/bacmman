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

    /**
     * Resolution of the score: score difference made by one curated object (e.g. one more missed object), used as automatic score tolerance of the search (smaller differences are not significant)
     * @param curatedObjects number of curated objects of the optimized data
     * @return by default 1 ÷ number of curated objects (scores normalized by the number of curated objects)
     */
    default double scoreResolution(int curatedObjects) {
        return 1. / Math.max(1, curatedObjects);
    }

    /**
     * @return how result objects are paired with curated objects by this criterion (also used to keep curated objects when frames are processed, see {@link bacmman.data_structure.FrameWindowProcessor}), null if not defined
     */
    default bacmman.processing.tracking_evaluation.ObjectMatcher getMatcher() {
        return null;
    }
}
