package bacmman.plugins;

import bacmman.configuration.parameters.PostFilterSequence;
import bacmman.configuration.parameters.TrackPreFilterSequence;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.SegmentedObjectFactory;
import bacmman.data_structure.TrackLinkEditor;

import java.util.List;

/**
 * Optional interface of {@link TrackerSegmenter}s whose segmentation and tracking can be run separately, e.g. to optimize segmentation parameters independently of tracking parameters.
 * {@link #segmentAndTrack} must be equivalent to {@link #segment} followed by {@link #trackSegmented}.
 */
public interface TrackerSegmenterSteps extends TrackerSegmenter {
    /**
     * Segmentation step of {@link #segmentAndTrack}: objects are created, without links
     */
    void segment(int objectClassIdx, List<SegmentedObject> parentTrack, TrackPreFilterSequence trackPreFilters, PostFilterSequence postFilters, SegmentedObjectFactory factory, TrackLinkEditor editor);

    /**
     * Tracking step of {@link #segmentAndTrack}, applied to objects created by {@link #segment}: sets links and may remove objects (e.g. object selection)
     */
    void trackSegmented(int objectClassIdx, List<SegmentedObject> parentTrack, SegmentedObjectFactory factory, TrackLinkEditor editor);
}
