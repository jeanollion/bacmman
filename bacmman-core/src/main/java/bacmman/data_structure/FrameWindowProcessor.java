package bacmman.data_structure;

import bacmman.configuration.parameters.TrackPostFilterSequence;
import bacmman.configuration.parameters.TrackPreFilterSequence;
import bacmman.data_structure.dao.DuplicateMasterDAO;
import bacmman.data_structure.dao.DuplicateObjectDAO;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.data_structure.dao.UUID;
import bacmman.image.Image;
import bacmman.plugins.ProcessingPipeline;
import bacmman.plugins.ProcessingPipelineWithTracking;
import bacmman.plugins.TrackPostFilter;
import bacmman.plugins.TrackPreFilter;
import bacmman.processing.optimization.PreFilterCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.function.IntPredicate;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Segments and / or tracks a window of frames of a parent track (stored objects), stitched in time to the frames before the window:
 * <ol>
 *     <li>{@link #compute}: the window and {@link #getContextFrames() context frames} before it are duplicated in memory; the window is segmented (segmentation step of the pipeline, see {@link ProcessingSteps}), then the context frames and the window are tracked together: objects of the context frames are the stored objects (only the links from the frame before the window to the window are used). Nothing is written: the result can be discarded (e.g. when the configuration changes).</li>
 *     <li>{@link Window#apply}: objects of the window are replaced by the result, links from the frame before the window to the window are set, and the objects are stored.</li>
 * </ol>
 * When the segmentation and tracking steps cannot be separated ({@link ProcessingSteps.MODE#JOINT}), the context frames are also segmented, and their objects are matched to the stored objects by overlap.
 * <p>
 * Curated objects ({@link #setProtectedObjects}) are kept, unchanged, in the processed frames: segmented objects paired with a curated object ({@link #setCuratedObjectMatcher}) are replaced by it (before tracking, so that the tracker links the other objects to the curated objects), the pixels of curated objects are removed from the other segmented objects (objects that lose more than half of their pixels are removed), and curated objects that no segmented object is paired with are added. The links of curated objects are kept: links are only added to a curated object that has none in that direction. Track post-filters do not remove or modify curated objects. Frames that are protected as a whole ({@link #setProtectedFrames}, or curated parent) are not processed.
 * <p>
 * Track pre-filters: with a {@link #setPreFilterCache cache}, pre-filtered images are computed once per pre-filter configuration and reused by the following windows; when a track pre-filter requires more than the frames of a window ({@link ProcessingPipeline.PARENT_TRACK_MODE} other than MULTIPLE_INTERVALS), they are computed on the whole parent track, as in a regular run.
 * <p>
 * Track post-filters ({@link #computePostFilters}) are applied separately, on frames whose tracks continue in following frames (e.g. the previous window once the next one is written): they see the frames after the processed frames, and only the processed frames are modified. Filters that require the whole parent track can only be applied once all frames are processed ({@link #postFilterMode}).
 */
public class FrameWindowProcessor {
    static final Logger logger = LoggerFactory.getLogger(FrameWindowProcessor.class);

    public enum ACTION {
        SEGMENT, TRACK, SEGMENT_AND_TRACK;

        public boolean segment() {
            return this != TRACK;
        }

        public boolean track() {
            return this != SEGMENT;
        }
    }

    /** how track post-filters can be applied to frame windows */
    public enum POST_FILTER_MODE {
        /** no track post-filter */
        NONE,
        /** on a window, once the following frames are processed */
        LAG,
        /** on all processed frames at once (a filter requires the whole parent track) */
        WHOLE_TRACK
    }

    final MasterDAO<?, ?> db;
    final int objectClassIdx, parentObjectClassIdx;
    final List<SegmentedObject> parentTrack;
    ACTION action = ACTION.SEGMENT_AND_TRACK;
    int contextFrames = 1;
    Predicate<SegmentedObject> protectedObject = o -> false;
    IntPredicate protectedFrame = f -> false;
    bacmman.processing.tracking_evaluation.ObjectMatcher curatedMatcher = bacmman.processing.tracking_evaluation.ObjectMatcher.overlap(0.5, bacmman.processing.tracking_evaluation.ObjectMatcher.OVERLAP_REFERENCE.SMALLER_OBJECT, bacmman.processing.tracking_evaluation.ObjectMatcher.ABSOLUTE_CRITERION.NONE, 0, Double.NaN);
    PreFilterCache preFilterCache;

    /**
     * @param parentTrack stored parent track (sorted by frame), parents of class the parent class of {@param objectClassIdx}
     */
    public FrameWindowProcessor(MasterDAO<?, ?> db, int objectClassIdx, List<SegmentedObject> parentTrack) {
        this.db = db;
        this.objectClassIdx = objectClassIdx;
        this.parentTrack = new ArrayList<>(parentTrack);
        this.parentTrack.sort(Comparator.comparingInt(SegmentedObject::getFrame));
        if (this.parentTrack.isEmpty()) throw new IllegalArgumentException("Empty parent track");
        this.parentObjectClassIdx = db.getExperiment().getStructure(objectClassIdx).getParentStructure();
        if (this.parentTrack.get(0).getStructureIdx() != parentObjectClassIdx) throw new IllegalArgumentException("The parent track is of class " + db.getExperiment().getStructure(this.parentTrack.get(0).getStructureIdx()).getName() + " instead of the parent class of " + db.getExperiment().getStructure(objectClassIdx).getName());
        Processor.ensureScalerConfiguration(db.getDao(this.parentTrack.get(0).getPositionName()), objectClassIdx);
    }

    public FrameWindowProcessor setAction(ACTION action) {
        this.action = action;
        return this;
    }

    public ACTION getAction() {
        return action;
    }

    /**
     * @param contextFrames number of frames before the window that are tracked with the window (at least 1 to link the window to the previous frame; 0: the window is not linked to previous frames)
     */
    public FrameWindowProcessor setContextFrames(int contextFrames) {
        this.contextFrames = Math.max(0, contextFrames);
        return this;
    }

    public int getContextFrames() {
        return contextFrames;
    }

    /**
     * @param protectedObject objects that must not be modified (e.g. curated objects): they are kept in the processed frames (see the class description); a protected parent is not processed (see {@link #isProtected})
     */
    public FrameWindowProcessor setProtectedObjects(Predicate<SegmentedObject> protectedObject) {
        this.protectedObject = protectedObject == null ? o -> false : protectedObject;
        return this;
    }

    /**
     * @param protectedFrame frames that must not be modified (e.g. edited by the user)
     */
    public FrameWindowProcessor setProtectedFrames(IntPredicate protectedFrame) {
        this.protectedFrame = protectedFrame == null ? f -> false : protectedFrame;
        return this;
    }

    /**
     * @param matcher pairing of segmented objects with curated objects: a segmented object paired with a curated object is replaced by it (default: overlap of at least half of the smaller object). Typically the matching of the optimization objective
     */
    public FrameWindowProcessor setCuratedObjectMatcher(bacmman.processing.tracking_evaluation.ObjectMatcher matcher) {
        if (matcher != null) this.curatedMatcher = matcher;
        return this;
    }

    /**
     * @param cache cache of pre-filtered images of the parents of the parent track (owned by the caller, closed by the caller)
     */
    public FrameWindowProcessor setPreFilterCache(PreFilterCache cache) {
        this.preFilterCache = cache;
        return this;
    }

    public int getObjectClassIdx() {
        return objectClassIdx;
    }

    public List<SegmentedObject> getParentTrack() {
        return Collections.unmodifiableList(parentTrack);
    }

    /**
     * @return index in the parent track of the first parent whose frame is greater or equal to {@param frame}, size of the parent track if none
     */
    public int indexOfFrame(int frame) {
        for (int i = 0; i < parentTrack.size(); ++i) if (parentTrack.get(i).getFrame() >= frame) return i;
        return parentTrack.size();
    }

    /**
     * @return whether the parent at {@param idx} is not processed: protected frame, or protected (curated) parent. Curated objects of a parent do not prevent its processing: they are kept
     */
    public boolean isProtected(int idx) {
        SegmentedObject p = parentTrack.get(idx);
        return protectedFrame.test(p.getFrame()) || protectedObject.test(p);
    }

    /**
     * @return curated (protected) objects of the parent at {@param idx}
     */
    public List<SegmentedObject> getCuratedObjects(int idx) {
        Stream<SegmentedObject> children = parentTrack.get(idx).getChildren(objectClassIdx);
        return children == null ? new ArrayList<>() : children.filter(protectedObject).collect(Collectors.toList());
    }

    /**
     * Replaces, in the duplicated parent {@param dupParent} (segmented), the segmented objects paired with the curated objects {@param curated} (stored objects) by duplicates of the curated objects, removes the pixels of the curated objects from the other segmented objects (objects that lose more than half of their pixels are removed) and adds the curated objects that are not paired. Links of replaced objects are kept.
     * @param dupMapReal receives duplicated object → curated object
     */
    void insertCurated(SegmentedObject dupParent, List<SegmentedObject> curated, Map<SegmentedObject, SegmentedObject> dupMapReal) {
        if (curated.isEmpty()) return;
        Stream<SegmentedObject> sc = dupParent.getChildren(objectClassIdx);
        List<SegmentedObject> seg = sc == null ? new ArrayList<>() : sc.collect(Collectors.toList());
        List<bacmman.processing.tracking_evaluation.ObjectMatcher.Match<SegmentedObject, SegmentedObject>> matches = new ArrayList<>(curatedMatcher.match(curated, seg, SegmentedObject::getRegion, SegmentedObject::getRegion));
        matches.sort(Comparator.comparingDouble((bacmman.processing.tracking_evaluation.ObjectMatcher.Match<SegmentedObject, SegmentedObject> m) -> Double.isNaN(m.overlap) ? 0 : -m.overlap).thenComparingDouble(m -> Double.isNaN(m.distance) ? 0 : m.distance));
        Map<SegmentedObject, SegmentedObject> curatedToDup = new HashMap<>();
        Set<SegmentedObject> used = new HashSet<>();
        for (bacmman.processing.tracking_evaluation.ObjectMatcher.Match<SegmentedObject, SegmentedObject> m : matches) { // one segmented object per curated object
            if (curatedToDup.containsKey(m.groundTruth) || used.contains(m.result)) continue;
            curatedToDup.put(m.groundTruth, m.result);
            used.add(m.result);
        }
        List<SegmentedObject> children = new ArrayList<>(seg.size() + curated.size());
        for (SegmentedObject s : seg) {
            if (used.contains(s)) continue;
            Region r = s.getRegion();
            double size = r.size();
            Region rem = null;
            for (SegmentedObject c : curated) {
                if (!bacmman.image.BoundingBox.intersect(r.getBounds(), c.getBounds(), 0) || r.getOverlapArea(c.getRegion(), null, null) <= 0) continue;
                if (rem == null) rem = r.duplicate();
                rem.remove(c.getRegion());
            }
            if (rem == null) children.add(s);
            else if (rem.size() > size / 2) {
                s.setRegion(rem);
                children.add(s);
            } else { // mostly inside curated objects: removed (links to it are removed)
                if (s.getPrevious() != null && s.getPrevious().getNext() == s) s.getPrevious().setNext(null);
                if (s.getNext() != null && s.getNext().getPrevious() == s) s.getNext().setPrevious(null);
            }
        }
        for (SegmentedObject c : curated) {
            SegmentedObject d = curatedToDup.get(c);
            if (d != null) d.setRegion(c.getRegion().duplicate());
            else d = new SegmentedObject(dupParent.getFrame(), objectClassIdx, 0, c.getRegion().duplicate(), dupParent);
            dupMapReal.put(d, c);
            children.add(d);
        }
        children.sort(SPATIAL_ORDER);
        dupParent.setChildren(children, objectClassIdx);
        dupParent.relabelChildren(objectClassIdx);
    }

    /**
     * @return whether the links of {@param o} (outside a processed window) must be kept: curated object, or object of a protected frame. Links are only added to such objects when they have none in that direction
     */
    boolean keepsLinks(SegmentedObject o) {
        return protectedObject.test(o) || protectedFrame.test(o.getFrame());
    }

    public static POST_FILTER_MODE postFilterMode(ProcessingPipeline pipeline) {
        if (!(pipeline instanceof ProcessingPipelineWithTracking)) return POST_FILTER_MODE.NONE;
        TrackPostFilterSequence tpf = ((ProcessingPipelineWithTracking<?, ?>) pipeline).getTrackPostFilters();
        if (tpf == null || tpf.isEmpty()) return POST_FILTER_MODE.NONE;
        return tpf.get().stream().map(TrackPostFilter::parentTrackMode).anyMatch(ProcessingPipeline.PARENT_TRACK_MODE.WHOLE_PARENT_TRACK_ONLY::equals) ? POST_FILTER_MODE.WHOLE_TRACK : POST_FILTER_MODE.LAG;
    }

    // ---------- duplication ----------

    /** parents of the indices {@param fromIdx}-{@param toIdx} duplicated in memory with their objects of the processed class */
    class Duplicate {
        final DuplicateObjectDAO<?, String> dao;
        final List<SegmentedObject> real, dup;
        final int fromIdx;

        Duplicate(int fromIdx, int toIdx, boolean withObjects) {
            this.fromIdx = fromIdx;
            real = parentTrack.subList(fromIdx, toIdx + 1);
            int[] children = db.getExperiment().experimentStructure.getAllChildStructures(withObjects ? objectClassIdx : parentObjectClassIdx);
            Set<Integer> exclude = Arrays.stream(children).boxed().collect(Collectors.toSet());
            DuplicateMasterDAO<?, String> mDup = new DuplicateMasterDAO<>(db, UUID.generator(), exclude);
            dao = mDup.getDao(real.get(0).getPositionName());
            dao.setFrameRange(real.get(0).getFrame(), real.get(real.size() - 1).getFrame());
            dup = new ArrayList<>(real.size());
            for (SegmentedObject p : real) dup.add(dao.getDuplicated(Collections.singletonList(p)).findFirst().orElseThrow(() -> new RuntimeException("Parent not duplicated: " + p)));
        }

        List<SegmentedObject> dup(int from, int to) {
            return dup.subList(from - fromIdx, to - fromIdx + 1);
        }

        List<SegmentedObject> real(int from, int to) {
            return real.subList(from - fromIdx, to - fromIdx + 1);
        }

        /** duplicated objects of the parents {@param from}-{@param to} → stored objects */
        void mapSources(int from, int to, Map<SegmentedObject, SegmentedObject> dupMapReal) {
            if (from > to) return;
            for (SegmentedObject dp : dup(from, to)) {
                Stream<SegmentedObject> dc = dp.getChildren(objectClassIdx);
                if (dc != null) dc.forEach(d -> {
                    SegmentedObject s = dao.getSource(d);
                    if (s != null) dupMapReal.put(d, s);
                });
            }
        }

        void flush() {
            dup.forEach(p -> p.flushImages(true, true));
        }
    }

    // ---------- pre-filters ----------

    /**
     * Sets pre-filtered images of {@param dupParents} (duplicates of {@param realParents}) from the cache, computing them if needed
     * @return the key of the pre-filtered images (see {@link ProcessingSteps#segment}), null if pre-filtered images are not set (no cache or no pre-filter)
     */
    String setPreFilteredImages(ProcessingPipeline pipeline, List<SegmentedObject> realParents, List<SegmentedObject> dupParents) {
        if (preFilterCache == null) return null;
        TrackPreFilterSequence preFilters = pipeline.getTrackPreFilters(true);
        if (preFilters.isEmpty()) return null;
        String key = objectClassIdx + ":" + preFilters.toJSONEntry();
        List<Image> images = preFilterCache.get(key, realParents);
        if (images == null) {
            boolean whole = preFilters.get().stream().map(TrackPreFilter::parentTrackMode).anyMatch(m -> !ProcessingPipeline.PARENT_TRACK_MODE.MULTIPLE_INTERVALS.equals(m));
            List<SegmentedObject> toCompute = whole ? parentTrack : realParents;
            int from = parentTrack.indexOf(toCompute.get(0)), to = parentTrack.indexOf(toCompute.get(toCompute.size() - 1));
            Duplicate d = new Duplicate(from, to, false);
            try {
                preFilters.filter(objectClassIdx, d.dup);
                List<Image> pf = new ArrayList<>(d.dup.size());
                for (SegmentedObject p : d.dup) pf.add(p.preFilteredImagesS.get(objectClassIdx));
                if (pf.contains(null) || preFilterCache.store(key, d.real, pf) == null) return null;
            } finally {
                d.flush();
            }
            images = preFilterCache.get(key, realParents);
            if (images == null) return null;
        }
        for (int i = 0; i < dupParents.size(); ++i) dupParents.get(i).setPreFilteredImage(images.get(i), objectClassIdx);
        ProcessingSteps.PRE_FILTERED.put(dupParents.get(0), key);
        return key;
    }

    // ---------- segmentation / tracking ----------

    /**
     * Segments and / or tracks the parents of indices {@param fromIdx} to {@param toIdx} (included) in memory.
     * When tracking, the context frames before the window are tracked with it, and so is the frame right after the window when it is protected (see {@link #isProtected}): its objects are not modified, the window is only linked to its objects that have no previous object.
     * @param pipeline processing pipeline (a copy that is not modified concurrently)
     * @return result, to be applied with {@link Window#apply}
     */
    public Window compute(int fromIdx, int toIdx, ProcessingPipeline pipeline) {
        if (fromIdx < 0 || toIdx >= parentTrack.size() || fromIdx > toIdx) throw new IllegalArgumentException("Invalid window: " + fromIdx + "-" + toIdx);
        ProcessingSteps.MODE mode = ProcessingSteps.getMode(pipeline);
        if (mode == null) throw new IllegalArgumentException("The segmentation and tracking steps of this processing pipeline cannot be run on frame windows");
        if (!action.segment() && mode == ProcessingSteps.MODE.JOINT) throw new IllegalArgumentException("Tracking alone is not possible: the tracker of this pipeline also segments");
        boolean joint = mode == ProcessingSteps.MODE.JOINT;
        int ctxIdx = action.track() ? Math.max(0, fromIdx - contextFrames) : fromIdx;
        int lastIdx = action.track() && toIdx + 1 < parentTrack.size() && isProtected(toIdx + 1) ? toIdx + 1 : toIdx; // protected frame after the window: linked to the window
        Duplicate d = new Duplicate(ctxIdx, lastIdx, true);
        List<SegmentedObject> dupWindow = d.dup(fromIdx, toIdx);
        List<SegmentedObject> dupContext = d.dup.subList(0, fromIdx - ctxIdx);
        List<SegmentedObject> dupNext = lastIdx > toIdx ? d.dup(toIdx + 1, lastIdx) : null;
        Window w = new Window(fromIdx, toIdx, ctxIdx, lastIdx);
        Map<SegmentedObject, SegmentedObject> nextSources = new HashMap<>();
        Map<SegmentedObject, List<SegmentedObject>> realNextObjects = new HashMap<>();
        if (dupNext != null) {
            for (int i = 0; i < dupNext.size(); ++i) {
                Stream<SegmentedObject> rc = d.real.get(toIdx + 1 - ctxIdx + i).getChildren(objectClassIdx);
                realNextObjects.put(dupNext.get(i), rc == null ? new ArrayList<>() : rc.collect(Collectors.toList()));
            }
            if (!joint) d.mapSources(toIdx + 1, lastIdx, nextSources);
        }
        w.replace = action.segment();
        // context objects: stored objects of the frames before the window
        Map<SegmentedObject, List<SegmentedObject>> realContextObjects = new HashMap<>();
        for (int i = 0; i < dupContext.size(); ++i) {
            Stream<SegmentedObject> rc = d.real.get(i).getChildren(objectClassIdx);
            realContextObjects.put(dupContext.get(i), rc == null ? new ArrayList<>() : rc.collect(Collectors.toList()));
        }
        if (!joint) d.mapSources(ctxIdx, fromIdx - 1, w.dupMapReal);
        if (!action.segment()) d.mapSources(fromIdx, toIdx, w.dupMapReal); // track only: objects of the window are the stored objects
        List<List<SegmentedObject>> curated = new ArrayList<>();
        for (int i = fromIdx; i <= toIdx; ++i) curated.add(getCuratedObjects(i));
        for (List<SegmentedObject> c : curated) w.curated.addAll(c);
        try {
            if (action.segment()) {
                List<SegmentedObject> seg = joint && action.track() ? d.dup : dupWindow;
                List<SegmentedObject> segReal = joint && action.track() ? d.real : d.real(fromIdx, toIdx);
                setPreFilteredImages(pipeline, segReal, seg);
                ProcessingSteps.segment(pipeline, objectClassIdx, seg, true);
                for (int i = 0; i < dupWindow.size(); ++i) insertCurated(dupWindow.get(i), curated.get(i), w.dupMapReal); // before tracking: other objects are linked to the curated objects
            }
            if (joint && action.track()) { // context frames (and the protected frame after the window) were segmented again: match their objects to stored objects
                for (SegmentedObject dp : dupContext) {
                    Stream<SegmentedObject> dc = dp.getChildren(objectClassIdx);
                    if (dc != null) dc.forEach(o -> {
                        SegmentedObject m = bestMatch(o, realContextObjects.get(dp));
                        if (m != null) w.dupMapReal.put(o, m);
                    });
                }
                if (dupNext != null) for (SegmentedObject dp : dupNext) {
                    Stream<SegmentedObject> dc = dp.getChildren(objectClassIdx);
                    if (dc != null) dc.forEach(o -> {
                        SegmentedObject m = bestMatch(o, realNextObjects.get(dp));
                        if (m != null) nextSources.put(o, m);
                    });
                }
            }
            if (action.track() && mode == ProcessingSteps.MODE.SEGMENT_THEN_TRACK) ProcessingSteps.track(pipeline, objectClassIdx, d.dup);
        } finally {
            d.flush();
        }
        w.links = action.track() || joint;
        w.setResult(dupWindow, dupNext);
        w.sources = nextSources;
        return w;
    }

    /**
     * Applies the track post-filters of {@param pipeline} to the stored objects of the parents of indices {@param fromIdx}-{@param toIdx}, in memory: filters see the context frames before and the frames up to {@param lastIdx} (e.g. the following window), but only objects of {@param fromIdx}-{@param toIdx} are modified. Objects that are not modified by the filters are kept.
     * @return result, to be applied with {@link Window#apply}; null if the pipeline has no track post-filter
     */
    public Window computePostFilters(int fromIdx, int toIdx, int lastIdx, ProcessingPipeline pipeline) {
        if (postFilterMode(pipeline) == POST_FILTER_MODE.NONE) return null;
        if (fromIdx < 0 || lastIdx >= parentTrack.size() || fromIdx > toIdx || toIdx > lastIdx) throw new IllegalArgumentException("Invalid window: " + fromIdx + "-" + toIdx + " (last: " + lastIdx + ")");
        TrackPostFilterSequence tpf = ((ProcessingPipelineWithTracking<?, ?>) pipeline).getTrackPostFilters();
        int ctxIdx = Math.max(0, fromIdx - contextFrames);
        Duplicate d = new Duplicate(ctxIdx, lastIdx, true);
        Window w = new Window(fromIdx, toIdx, ctxIdx, lastIdx);
        for (int i = fromIdx; i <= toIdx; ++i) w.curated.addAll(getCuratedObjects(i));
        w.replace = true;
        w.keepUnchanged = true;
        w.links = true;
        d.mapSources(ctxIdx, lastIdx, w.dupMapReal); // before filtering: sources of all duplicated objects
        Map<SegmentedObject, SegmentedObject> sources = new HashMap<>(w.dupMapReal);
        try {
            tpf.filter(objectClassIdx, d.dup, new SegmentedObjectFactory(objectClassIdx, new HashSet<>()), new TrackLinkEditor(objectClassIdx, new HashSet<>(), false));
        } finally {
            d.flush();
        }
        w.setResult(d.dup(fromIdx, toIdx), toIdx < lastIdx ? d.dup(toIdx + 1, lastIdx) : null);
        w.sources = sources;
        return w;
    }

    /** order of the objects of a parent after curated objects are inserted: top to bottom, then left to right (order of most segmenters) */
    static final Comparator<SegmentedObject> SPATIAL_ORDER = Comparator.comparingDouble((SegmentedObject o) -> o.getRegion().getGeomCenter(false).get(1)).thenComparingDouble(o -> o.getRegion().getGeomCenter(false).get(0));

    /** @return whether an object of the next frames has {@param o} as previous object */
    boolean hasNextLinks(SegmentedObject o) {
        if (o.getNext() != null) return true;
        SegmentedObject nextParent = o.getParent().getNext();
        if (nextParent == null) return false;
        Stream<SegmentedObject> c = nextParent.getChildren(objectClassIdx);
        return c != null && c.anyMatch(n -> o.equals(n.getPrevious()));
    }

    static SegmentedObject bestMatch(SegmentedObject d, List<SegmentedObject> candidates) {
        SegmentedObject best = null;
        double bestIoU = 0.5;
        for (SegmentedObject c : candidates) {
            double inter = d.getRegion().getOverlapArea(c.getRegion(), null, null);
            if (inter <= 0) continue;
            double iou = inter / (d.getRegion().size() + c.getRegion().size() - inter);
            if (iou >= bestIoU) {
                bestIoU = iou;
                best = c;
            }
        }
        return best;
    }

    static boolean sameRegion(SegmentedObject a, SegmentedObject b) {
        return a.getBounds().sameBounds(b.getBounds()) && a.getRegion().size() == b.getRegion().size();
    }

    /**
     * Result of a frame window, computed in memory
     */
    public class Window {
        /** processed parents (indices in the parent track) */
        public final int fromIdx, toIdx;
        /** parents seen by the computation (context before / after) */
        public final int firstIdx, lastIdx;
        /** objects of the window (by parent) */
        final List<List<SegmentedObject>> dupChildren = new ArrayList<>();
        /** objects after the window (all parents after the window) */
        final List<SegmentedObject> dupAfter = new ArrayList<>();
        /** duplicated (or re-segmented) objects → stored objects */
        final Map<SegmentedObject, SegmentedObject> dupMapReal = new HashMap<>();
        /** duplicates of stored objects of the window before computation → stored objects (post-filters) */
        Map<SegmentedObject, SegmentedObject> sources = Collections.emptyMap();
        /** whether objects are replaced (segmentation / post-filters), links are set, unchanged objects are kept */
        boolean replace, links, keepUnchanged;
        /** curated (stored) objects of the window: kept unchanged */
        final Set<SegmentedObject> curated = new HashSet<>();

        Window(int fromIdx, int toIdx, int firstIdx, int lastIdx) {
            this.fromIdx = fromIdx;
            this.toIdx = toIdx;
            this.firstIdx = firstIdx;
            this.lastIdx = lastIdx;
        }

        void setResult(List<SegmentedObject> dupWindow, List<SegmentedObject> dupAfterParents) {
            for (SegmentedObject dp : dupWindow) {
                Stream<SegmentedObject> dc = dp.getChildren(objectClassIdx);
                dupChildren.add(dc == null ? new ArrayList<>() : dc.sorted().collect(Collectors.toList()));
            }
            if (dupAfterParents != null) for (SegmentedObject dp : dupAfterParents) {
                Stream<SegmentedObject> dc = dp.getChildren(objectClassIdx);
                if (dc != null) dc.forEach(dupAfter::add);
            }
        }

        public int fromFrame() {
            return parentTrack.get(fromIdx).getFrame();
        }

        public int toFrame() {
            return parentTrack.get(toIdx).getFrame();
        }

        /** frames seen by the computation: edits in these frames during the computation invalidate the result */
        public int firstFrame() {
            return parentTrack.get(firstIdx).getFrame();
        }

        public int lastFrame() {
            return parentTrack.get(lastIdx).getFrame();
        }

        public int objectCount() {
            return dupChildren.stream().mapToInt(List::size).sum();
        }

        /**
         * Replaces the stored objects of the window by the result (segmentation, post-filters), sets the links (tracking) and stores the objects
         * Curated objects are kept unchanged (see the class description).
         * @return stored objects (created or modified)
         * @throws IllegalStateException if the window contains protected frames or parents (nothing is modified)
         * @throws ConcurrentModificationException if the curated objects of the window changed since the computation (nothing is modified): compute it again
         */
        public Set<SegmentedObject> apply() {
            List<SegmentedObject> parents = parentTrack.subList(fromIdx, toIdx + 1);
            for (int i = 0; i < parents.size(); ++i) if (isProtected(fromIdx + i)) throw new IllegalStateException("Frame " + parents.get(i).getFrame() + " is protected (curated parent or edited frame)");
            Set<SegmentedObject> curatedNow = new HashSet<>();
            for (int i = fromIdx; i <= toIdx; ++i) curatedNow.addAll(getCuratedObjects(i));
            if (!curatedNow.equals(curated)) throw new ConcurrentModificationException("Curated objects of frames " + fromFrame() + "-" + toFrame() + " changed during the computation");
            Set<SegmentedObject> toStore = new HashSet<>();
            SegmentedObjectFactory factory = new SegmentedObjectFactory(objectClassIdx);
            TrackLinkEditor editor = new TrackLinkEditor(objectClassIdx, toStore, false);
            List<SegmentedObject> windowObjects = new ArrayList<>();
            if (replace) {
                List<SegmentedObject> old = parents.stream().flatMap(p -> {
                    Stream<SegmentedObject> c = p.getChildren(objectClassIdx);
                    return c == null ? Stream.empty() : c;
                }).collect(Collectors.toList());
                Set<SegmentedObject> kept = new HashSet<>(curated);
                if (keepUnchanged) for (List<SegmentedObject> dc : dupChildren) for (SegmentedObject d : dc) {
                    SegmentedObject s = sources.get(d);
                    if (s != null && (curated.contains(s) || sameRegion(s, d))) { // curated objects: kept even if a post-filter modified them
                        kept.add(s);
                        dupMapReal.put(d, s);
                    } else dupMapReal.remove(d);
                }
                List<SegmentedObject> toDelete = old.stream().filter(o -> !kept.contains(o)).collect(Collectors.toList());
                if (!toDelete.isEmpty()) SegmentedObjectEditor.deleteObjects(db, toDelete, SegmentedObjectEditor.NERVE_MERGE(), factory, editor, false);
                for (SegmentedObject o : kept) if (!curated.contains(o)) editor.resetTrackLinks(o, true, true, false); // curated objects keep their links
                for (int i = 0; i < parents.size(); ++i) {
                    SegmentedObject rp = parents.get(i);
                    List<SegmentedObject> dc = dupChildren.get(i);
                    List<SegmentedObject> children = new ArrayList<>(dc.size());
                    for (int j = 0; j < dc.size(); ++j) {
                        SegmentedObject d = dc.get(j);
                        SegmentedObject o = dupMapReal.get(d);
                        if (o != null && !keepUnchanged && !curated.contains(o)) o = null;
                        if (o == null) {
                            o = new SegmentedObject(rp.getFrame(), objectClassIdx, j, d.getRegion().duplicate(), rp);
                            for (String k : d.getAttributeKeys()) {
                                Object v = d.getAttribute(k);
                                if (v != null) o.setAttribute(k, v);
                            }
                            dupMapReal.put(d, o);
                        }
                        children.add(o);
                    }
                    for (SegmentedObject c : curated) if (c.getParent() == rp && !children.contains(c)) children.add(c); // e.g. removed by a track post-filter: kept
                    factory.setChildren(rp, children);
                    factory.relabelChildren(rp, toStore);
                    windowObjects.addAll(children);
                }
            } else {
                for (List<SegmentedObject> dc : dupChildren) for (SegmentedObject d : dc) {
                    SegmentedObject o = dupMapReal.get(d);
                    if (o != null) windowObjects.add(o);
                }
                if (links) for (SegmentedObject o : windowObjects) if (!curated.contains(o)) editor.resetTrackLinks(o, true, true, false); // curated objects keep their links
            }
            toStore.addAll(windowObjects);
            if (links) {
                int firstFrame = parents.get(0).getFrame();
                for (List<SegmentedObject> dc : dupChildren) for (SegmentedObject d : dc) {
                    SegmentedObject o = dupMapReal.get(d), dp = d.getPrevious();
                    if (o == null || dp == null) continue;
                    SegmentedObject op = dupMapReal.get(dp);
                    if (op == null) continue;
                    if (keepsLinks(op) && hasNextLinks(op)) continue; // a curated or edited object keeps its links (links are only added)
                    if (keepsLinks(o) && o.getPrevious() != null) continue;
                    editor.setTrackLinks(op, o, true, dp.getNext() == d, false, false);
                    toStore.add(op);
                }
                windowObjects.sort(Comparator.comparingInt(SegmentedObject::getFrame));
                for (SegmentedObject o : windowObjects) {
                    SegmentedObject p = o.getPrevious();
                    editor.setTrackHead(o, p != null && o.equals(p.getNext()) ? p.getTrackHead() : o, false, false);
                }
                // links from the window to the stored objects after it (their previous objects may have been replaced)
                for (SegmentedObject a : dupAfter) {
                    SegmentedObject dp = a.getPrevious();
                    SegmentedObject ra = sources.get(a);
                    if (dp == null || ra == null) continue;
                    SegmentedObject rp = dupMapReal.get(dp);
                    if (rp == null || rp.getFrame() > parents.get(parents.size() - 1).getFrame()) continue;
                    if (ra.getPrevious() != null) continue; // still linked: kept (curated or edited objects: links are only added)
                    boolean single = dp.getNext() == a;
                    editor.setTrackLinks(rp, ra, true, single, false, false);
                    if (single) editor.setTrackHead(ra, rp.getTrackHead(), false, true);
                    toStore.add(ra);
                    toStore.add(rp);
                }
            }
            if (!toStore.isEmpty()) db.getDao(parents.get(0).getPositionName()).store(toStore);
            return toStore;
        }
    }
}
