package bacmman.data_structure;

import bacmman.plugins.ProcessingPipeline;
import bacmman.plugins.ProcessingPipelineWithTracking;
import bacmman.plugins.Tracker;
import bacmman.plugins.TrackerSegmenterSteps;

import java.util.*;

/**
 * Runs the segmentation and the tracking steps of a processing pipeline separately on parent tracks that are not stored (e.g. duplicated parent tracks of a parameter optimization). Nothing is written to the database.
 * Only pipelines whose tracker implements {@link TrackerSegmenterSteps} are supported.
 */
public class ProcessingSteps {

    public static boolean supported(ProcessingPipeline pipeline) {
        return getSteps(pipeline) != null;
    }

    static TrackerSegmenterSteps getSteps(ProcessingPipeline pipeline) {
        if (!(pipeline instanceof ProcessingPipelineWithTracking)) return null;
        Tracker t = ((ProcessingPipelineWithTracking<?, ?>) pipeline).getTracker();
        return t instanceof TrackerSegmenterSteps ? (TrackerSegmenterSteps) t : null;
    }

    static TrackerSegmenterSteps steps(ProcessingPipeline pipeline) {
        TrackerSegmenterSteps s = getSteps(pipeline);
        if (s == null) throw new IllegalArgumentException("The tracker of the processing pipeline cannot run segmentation and tracking separately");
        return s;
    }

    /**
     * Removes existing objects of class {@param objectClassIdx} and segments the parent track (segmentation step of the tracker, with track pre-filters and post-filters): objects are not linked
     * @param flushPreFilteredImages whether pre-filtered images are removed after segmentation (they must be when pre-filter parameters change between calls)
     */
    public static void segment(ProcessingPipeline pipeline, int objectClassIdx, List<SegmentedObject> parentTrack, boolean flushPreFilteredImages) {
        if (parentTrack.isEmpty()) return;
        TrackerSegmenterSteps tracker = steps(pipeline);
        parentTrack.forEach(p -> p.setChildren(new ArrayList<>(), objectClassIdx));
        try {
            tracker.segment(objectClassIdx, parentTrack, pipeline.getTrackPreFilters(true), pipeline.getPostFilters(), new SegmentedObjectFactory(objectClassIdx), new TrackLinkEditor(objectClassIdx));
        } finally {
            if (flushPreFilteredImages) parentTrack.forEach(p -> p.flushImages(false, true));
        }
    }

    /**
     * Tracking step of the tracker, applied to objects created by {@link #segment} or {@link #restore}: links objects, and may remove some (e.g. object selection)
     */
    public static void track(ProcessingPipeline pipeline, int objectClassIdx, List<SegmentedObject> parentTrack) {
        if (parentTrack.isEmpty()) return;
        steps(pipeline).trackSegmented(objectClassIdx, parentTrack, new SegmentedObjectFactory(objectClassIdx), new TrackLinkEditor(objectClassIdx));
    }

    /**
     * @return copy of the regions of the objects of class {@param objectClassIdx} of each parent (links are not stored)
     */
    public static Map<SegmentedObject, List<Region>> snapshot(List<SegmentedObject> parentTrack, int objectClassIdx) {
        Map<SegmentedObject, List<Region>> res = new HashMap<>();
        for (SegmentedObject p : parentTrack) {
            List<Region> regions = new ArrayList<>();
            java.util.stream.Stream<SegmentedObject> children = p.getChildren(objectClassIdx);
            if (children != null) children.forEach(o -> regions.add(o.getRegion().duplicate()));
            res.put(p, regions);
        }
        return res;
    }

    /**
     * Replaces the objects of class {@param objectClassIdx} of each parent by new unlinked objects whose regions are copies of {@param snapshot}
     */
    public static void restore(Map<SegmentedObject, List<Region>> snapshot, int objectClassIdx) {
        SegmentedObjectFactory factory = new SegmentedObjectFactory(objectClassIdx);
        snapshot.forEach((p, regions) -> {
            List<SegmentedObject> children = new ArrayList<>(regions.size());
            for (int i = 0; i < regions.size(); ++i) {
                Region r = regions.get(i).duplicate();
                r.setLabel(i + 1);
                children.add(new SegmentedObject(p.getFrame(), objectClassIdx, i, r, p));
            }
            factory.setChildren(p, children);
        });
    }
}
