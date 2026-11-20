package bacmman.processing.optimization;

import bacmman.data_structure.SegmentedObject;
import bacmman.processing.tracking_evaluation.TrackGraphView;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Curated objects and result objects of the same scope (e.g. a curated parent track), by frame, given to an optimization objective. Links are those stored in the objects.
 */
public class CuratedSample {
    public final Map<Integer, List<SegmentedObject>> groundTruth, result;

    public CuratedSample(Map<Integer, List<SegmentedObject>> groundTruth, Map<Integer, List<SegmentedObject>> result) {
        this.groundTruth = groundTruth;
        this.result = result;
    }

    public TrackGraphView<SegmentedObject> groundTruthView(boolean withLinks) {
        return TrackGraphView.ofSegmentedObjects(groundTruth, withLinks);
    }

    public TrackGraphView<SegmentedObject> resultView(boolean withLinks) {
        return TrackGraphView.ofSegmentedObjects(result, withLinks);
    }

    public int groundTruthCount() {
        return groundTruth.values().stream().mapToInt(Collection::size).sum();
    }
}
