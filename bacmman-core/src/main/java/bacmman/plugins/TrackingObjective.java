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
}
