package bacmman.data_structure;

import bacmman.plugins.ProcessingPipeline;
import bacmman.plugins.ProcessingPipelineWithTracking;
import bacmman.plugins.plugins.processing_pipeline.ProcessingPipelineWithSegmenter;
import bacmman.plugins.TrackerSegmenter;
import bacmman.plugins.Tracker;
import bacmman.plugins.TrackerSegmenterSteps;

import java.util.*;

/**
 * Runs the segmentation and the tracking steps of a processing pipeline separately on parent tracks that are not stored (e.g. duplicated parent tracks of a parameter optimization). Nothing is written to the database.
 * Supported pipelines (see {@link #getMode}):
 * <ul>
 *     <li>{@link MODE#SEGMENT_THEN_TRACK}: the tracker implements {@link TrackerSegmenterSteps}, or the pipeline has a segmenter and a tracker (e.g. {@link bacmman.plugins.plugins.processing_pipeline.SegmentThenTrack})</li>
 *     <li>{@link MODE#SEGMENT_ONLY}: the pipeline has a segmenter and no tracker (e.g. {@link bacmman.plugins.plugins.processing_pipeline.SegmentOnly}): the tracking step does nothing</li>
 *     <li>{@link MODE#JOINT}: the tracker segments and tracks jointly ({@link bacmman.plugins.TrackerSegmenter}): the segmentation step also sets links, the tracking step does nothing</li>
 * </ul>
 * Track post-filters are not applied. Pre-filtered images can be cached on disk across calls (see {@link bacmman.processing.optimization.PreFilterCache}).
 */
public class ProcessingSteps {
    public enum MODE {SEGMENT_THEN_TRACK, SEGMENT_ONLY, JOINT}

    public static boolean supported(ProcessingPipeline pipeline) {
        return getMode(pipeline) != null;
    }

    /**
     * @return how the steps of {@param pipeline} are run, null if the pipeline is not supported
     */
    public static MODE getMode(ProcessingPipeline pipeline) {
        if (getSteps(pipeline) != null) return MODE.SEGMENT_THEN_TRACK;
        if (pipeline instanceof ProcessingPipelineWithSegmenter) {
            if (pipeline instanceof ProcessingPipelineWithTracking) return ((ProcessingPipelineWithTracking<?, ?>) pipeline).getTracker() != null ? MODE.SEGMENT_THEN_TRACK : MODE.SEGMENT_ONLY;
            return MODE.SEGMENT_ONLY;
        }
        if (pipeline instanceof ProcessingPipelineWithTracking && ((ProcessingPipelineWithTracking<?, ?>) pipeline).getTracker() instanceof TrackerSegmenter) return MODE.JOINT;
        return null;
    }

    static TrackerSegmenterSteps getSteps(ProcessingPipeline pipeline) {
        if (!(pipeline instanceof ProcessingPipelineWithTracking)) return null;
        Tracker t = ((ProcessingPipelineWithTracking<?, ?>) pipeline).getTracker();
        return t instanceof TrackerSegmenterSteps ? (TrackerSegmenterSteps) t : null;
    }

    static MODE mode(ProcessingPipeline pipeline) {
        MODE m = getMode(pipeline);
        if (m == null) throw new IllegalArgumentException("The segmentation and tracking steps of the processing pipeline cannot be run separately");
        return m;
    }

    /**
     * Runs the segmentation step: segmentation step of a {@link TrackerSegmenterSteps}, segmenter of the pipeline, or joint segmentation and tracking of a {@link TrackerSegmenter}
     */
    static void segmentStep(ProcessingPipeline pipeline, int objectClassIdx, List<SegmentedObject> parentTrack, bacmman.configuration.parameters.TrackPreFilterSequence preFilters) {
        SegmentedObjectFactory factory = new SegmentedObjectFactory(objectClassIdx);
        TrackLinkEditor editor = new TrackLinkEditor(objectClassIdx);
        TrackerSegmenterSteps steps = getSteps(pipeline);
        if (steps != null) {
            steps.segment(objectClassIdx, parentTrack, preFilters, pipeline.getPostFilters(), factory, editor);
            return;
        }
        switch (mode(pipeline)) {
            case JOINT:
                ((TrackerSegmenter) ((ProcessingPipelineWithTracking<?, ?>) pipeline).getTracker()).segmentAndTrack(objectClassIdx, parentTrack, preFilters, pipeline.getPostFilters(), factory, editor);
                return;
            default: // segmenter of the pipeline, with the given (merged) pre-filters
                bacmman.plugins.plugins.processing_pipeline.SegmentOnly seg = new bacmman.plugins.plugins.processing_pipeline.SegmentOnly(((ProcessingPipelineWithSegmenter) pipeline).getSegmenter())
                        .setPreFilters(new bacmman.configuration.parameters.PreFilterSequence("Pre-Filters"))
                        .setTrackPreFilters(preFilters)
                        .setPostFilters(pipeline.getPostFilters());
                seg.segmentAndTrack(objectClassIdx, parentTrack, factory, editor);
        }
    }

    /**
     * Removes existing objects of class {@param objectClassIdx} and segments the parent track (segmentation step, with track pre-filters and post-filters): objects are not linked, except in {@link MODE#JOINT} mode
     * @param flushPreFilteredImages whether pre-filtered images are removed after segmentation (they must be when pre-filter parameters change between calls)
     */
    public static void segment(ProcessingPipeline pipeline, int objectClassIdx, List<SegmentedObject> parentTrack, boolean flushPreFilteredImages) {
        if (parentTrack.isEmpty()) return;
        mode(pipeline);
        parentTrack.forEach(p -> p.setChildren(new ArrayList<>(), objectClassIdx));
        bacmman.configuration.parameters.TrackPreFilterSequence preFilters = pipeline.getTrackPreFilters(true);
        // pre-filtered images kept from a previous call with the same pre-filters are reused (pre-filters are often the most expensive part of the segmentation)
        String key = objectClassIdx + ":" + preFilters.toJSONEntry();
        SegmentedObject head = parentTrack.get(0);
        boolean reuse = !preFilters.isEmpty() && key.equals(PRE_FILTERED.get(head)) && parentTrack.stream().allMatch(p -> p.preFilteredImagesS.get(objectClassIdx) != null);
        PRE_FILTERED.remove(head);
        bacmman.processing.optimization.PreFilterCache cache = reuse || preFilters.isEmpty() ? null : bacmman.processing.optimization.PreFilterCache.get(head);
        if (cache != null) { // pre-filtered images cached on disk
            List<bacmman.image.Image> cached = cache.get(key, parentTrack);
            if (cached != null) {
                for (int i = 0; i < parentTrack.size(); ++i) parentTrack.get(i).setPreFilteredImage(cached.get(i), objectClassIdx);
                reuse = true;
            }
        }
        try {
            if (cache != null && !reuse) { // pre-filters are computed, cached, then segmentation runs on cached images
                preFilters.filter(objectClassIdx, parentTrack);
                List<bacmman.image.Image> pf = new ArrayList<>(parentTrack.size());
                for (SegmentedObject p : parentTrack) pf.add(p.preFilteredImagesS.get(objectClassIdx));
                List<bacmman.image.Image> stored = pf.contains(null) ? null : cache.store(key, parentTrack, pf);
                if (stored != null) for (int i = 0; i < parentTrack.size(); ++i) parentTrack.get(i).setPreFilteredImage(stored.get(i), objectClassIdx);
                reuse = true;
            }
            segmentStep(pipeline, objectClassIdx, parentTrack, reuse ? new bacmman.configuration.parameters.TrackPreFilterSequence("Track Pre-Filters") : preFilters);
            if (!flushPreFilteredImages && !preFilters.isEmpty()) PRE_FILTERED.put(head, key);
        } finally {
            if (flushPreFilteredImages) parentTrack.forEach(p -> p.flushImages(false, true));
        }
    }

    /** pre-filters (configuration) of the pre-filtered images currently set to each parent track (key: first parent), when they were not flushed */
    static final Map<SegmentedObject, String> PRE_FILTERED = Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * Tracking step of the tracker, applied to objects created by {@link #segment} or {@link #restore}: links objects, and may remove some (e.g. object selection)
     */
    public static void track(ProcessingPipeline pipeline, int objectClassIdx, List<SegmentedObject> parentTrack) {
        if (parentTrack.isEmpty()) return;
        trackStep(pipeline, objectClassIdx, parentTrack);
        trackPostFilters(pipeline, objectClassIdx, parentTrack);
    }

    /**
     * Track post-filters of the pipeline, applied after tracking as in the processing of the dataset (e.g. removal of short tracks), so that their effect is part of the evaluation and their parameters can be optimized
     */
    static void trackPostFilters(ProcessingPipeline pipeline, int objectClassIdx, List<SegmentedObject> parentTrack) {
        if (!(pipeline instanceof ProcessingPipelineWithTracking)) return;
        bacmman.configuration.parameters.TrackPostFilterSequence tpf = ((ProcessingPipelineWithTracking<?, ?>) pipeline).getTrackPostFilters();
        if (tpf == null || tpf.getActivatedChildCount() == 0) return;
        bacmman.processing.optimization.EvaluationMonitor.step(parentTrack.get(0), "tracking: track post-filters");
        tpf.filter(objectClassIdx, parentTrack, new SegmentedObjectFactory(objectClassIdx), new TrackLinkEditor(objectClassIdx));
    }

    static void trackStep(ProcessingPipeline pipeline, int objectClassIdx, List<SegmentedObject> parentTrack) {
        TrackerSegmenterSteps steps = getSteps(pipeline);
        if (steps != null) {
            steps.trackSegmented(objectClassIdx, parentTrack, new SegmentedObjectFactory(objectClassIdx), new TrackLinkEditor(objectClassIdx));
            return;
        }
        if (mode(pipeline) != MODE.SEGMENT_THEN_TRACK) return; // links already set (joint) or no tracker
        TrackLinkEditor editor = new TrackLinkEditor(objectClassIdx);
        for (SegmentedObject p : parentTrack) {
            java.util.stream.Stream<SegmentedObject> children = p.getChildren(objectClassIdx);
            if (children != null) children.forEach(c -> editor.resetTrackLinks(c, true, true, false));
        }
        bacmman.plugins.Tracker tracker = ((ProcessingPipelineWithTracking<?, ?>) pipeline).getTracker();
        if (tracker instanceof bacmman.plugins.ObjectSelectingTracker) ((bacmman.plugins.ObjectSelectingTracker) tracker).trackAndSelect(objectClassIdx, parentTrack, new SegmentedObjectFactory(objectClassIdx), editor); // objects can be discarded
        else tracker.track(objectClassIdx, parentTrack, editor);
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
