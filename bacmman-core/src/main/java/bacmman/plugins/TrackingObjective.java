package bacmman.plugins;

import bacmman.processing.optimization.CuratedSample;
import bacmman.processing.optimization.ObjectiveScore;

import java.util.List;

/**
 * Criterion (minimized) used to optimize tracking (linking and object selection) parameters on curated data: compares the graph of tracked objects with the curated graph (e.g. AOGM).
 */
public interface TrackingObjective extends Plugin {
    /**
     * @param samples curated objects and tracked objects of each curated scope (links are stored in the objects)
     */
    ObjectiveScore evaluate(List<CuratedSample> samples);

    /**
     * Resolution of the score: score difference made by one error (e.g. one wrong link), used as automatic score tolerance of the search (smaller differences are not significant)
     * @param curatedObjects number of curated objects of the optimized data
     * @return by default 1 (scores counting errors)
     */
    default double scoreResolution(int curatedObjects) {
        return 1;
    }

    /**
     * @return how result objects are paired with curated objects by this criterion (also used to keep curated objects when frames are processed, see {@link bacmman.data_structure.FrameWindowProcessor}), null if not defined
     */
    default bacmman.processing.tracking_evaluation.ObjectMatcher getMatcher() {
        return null;
    }
}
