package bacmman.plugins;

import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.SegmentedObjectFactory;
import bacmman.data_structure.TrackLinkEditor;

import java.util.List;

/**
 * Tracker that can discard objects while tracking (object selection, e.g. faint spots that are not linked to reliable ones), also when the objects are segmented by another plugin (e.g. {@link bacmman.plugins.plugins.processing_pipeline.SegmentThenTrack})
 */
public interface ObjectSelectingTracker extends Tracker {
    /**
     * Links the objects of class {@param objectClassIdx} of {@param parentTrack}; objects discarded by the selection are removed with {@param factory}
     */
    void trackAndSelect(int objectClassIdx, List<SegmentedObject> parentTrack, SegmentedObjectFactory factory, TrackLinkEditor editor);
}
