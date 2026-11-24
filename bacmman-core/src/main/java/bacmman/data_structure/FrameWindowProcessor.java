package bacmman.data_structure;

import bacmman.data_structure.dao.DuplicateMasterDAO;
import bacmman.data_structure.dao.DuplicateObjectDAO;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.data_structure.dao.UUID;
import bacmman.plugins.ProcessingPipeline;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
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
 * Track post-filters are not applied. Track pre-filters only see the frames of the window (and context frames in joint mode).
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

    final MasterDAO<?, ?> db;
    final int objectClassIdx;
    final List<SegmentedObject> parentTrack;
    ACTION action = ACTION.SEGMENT_AND_TRACK;
    int contextFrames = 1;
    Predicate<SegmentedObject> protectedObject = o -> false;

    /**
     * @param parentTrack stored parent track (sorted by frame), parents of class the parent class of {@param objectClassIdx}
     */
    public FrameWindowProcessor(MasterDAO<?, ?> db, int objectClassIdx, List<SegmentedObject> parentTrack) {
        this.db = db;
        this.objectClassIdx = objectClassIdx;
        this.parentTrack = new ArrayList<>(parentTrack);
        this.parentTrack.sort(Comparator.comparingInt(SegmentedObject::getFrame));
        if (this.parentTrack.isEmpty()) throw new IllegalArgumentException("Empty parent track");
        int parentOC = db.getExperiment().getStructure(objectClassIdx).getParentStructure();
        if (this.parentTrack.get(0).getStructureIdx() != parentOC) throw new IllegalArgumentException("The parent track is of class " + db.getExperiment().getStructure(this.parentTrack.get(0).getStructureIdx()).getName() + " instead of the parent class of " + db.getExperiment().getStructure(objectClassIdx).getName());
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
     * @param protectedObject objects that must not be modified (e.g. curated objects): frames that contain such objects are not processed (see {@link #isProtected})
     */
    public FrameWindowProcessor setProtectedObjects(Predicate<SegmentedObject> protectedObject) {
        this.protectedObject = protectedObject == null ? o -> false : protectedObject;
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
     * @return whether the parent at {@param idx} contains protected objects (or is protected)
     */
    public boolean isProtected(int idx) {
        SegmentedObject p = parentTrack.get(idx);
        if (protectedObject.test(p)) return true;
        Stream<SegmentedObject> children = p.getChildren(objectClassIdx);
        return children != null && children.anyMatch(protectedObject);
    }

    /**
     * Segments and / or tracks the parents of indices {@param fromIdx} to {@param toIdx} (included) in memory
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
        List<SegmentedObject> real = parentTrack.subList(ctxIdx, toIdx + 1);
        String position = real.get(0).getPositionName();
        Set<Integer> exclude = Arrays.stream(db.getExperiment().experimentStructure.getAllChildStructures(objectClassIdx)).boxed().collect(Collectors.toSet());
        DuplicateMasterDAO<?, String> mDup = new DuplicateMasterDAO<>(db, UUID.generator(), exclude);
        DuplicateObjectDAO<?, String> dupDAO = mDup.getDao(position);
        dupDAO.setFrameRange(real.get(0).getFrame(), real.get(real.size() - 1).getFrame());
        Map<SegmentedObject, SegmentedObject> realParentMapDup = new HashMap<>();
        List<SegmentedObject> dup = new ArrayList<>(real.size());
        for (SegmentedObject p : real) {
            SegmentedObject d = dupDAO.getDuplicated(Collections.singletonList(p)).findFirst().orElseThrow(() -> new RuntimeException("Parent not duplicated: " + p));
            dup.add(d);
            realParentMapDup.put(p, d);
        }
        List<SegmentedObject> dupWindow = dup.subList(fromIdx - ctxIdx, dup.size());
        List<SegmentedObject> dupContext = dup.subList(0, fromIdx - ctxIdx);
        Window w = new Window(fromIdx, toIdx, position);
        // context objects: stored objects of the frames before the window
        Map<SegmentedObject, List<SegmentedObject>> realContextObjects = new HashMap<>();
        for (int i = 0; i < dupContext.size(); ++i) {
            SegmentedObject rp = real.get(i);
            Stream<SegmentedObject> rc = rp.getChildren(objectClassIdx);
            realContextObjects.put(dupContext.get(i), rc == null ? new ArrayList<>() : rc.collect(Collectors.toList()));
            if (!joint) {
                Stream<SegmentedObject> dc = dupContext.get(i).getChildren(objectClassIdx);
                if (dc != null) dc.forEach(d -> {
                    SegmentedObject s = dupDAO.getSource(d);
                    if (s != null) w.dupMapReal.put(d, s);
                });
            }
        }
        if (!action.segment()) { // track only: objects of the window are the stored objects
            for (SegmentedObject dp : dupWindow) {
                Stream<SegmentedObject> dc = dp.getChildren(objectClassIdx);
                if (dc != null) dc.forEach(d -> {
                    SegmentedObject s = dupDAO.getSource(d);
                    if (s != null) w.dupMapReal.put(d, s);
                });
            }
        }
        try {
            if (action.segment()) ProcessingSteps.segment(pipeline, objectClassIdx, joint && action.track() ? dup : dupWindow, true);
            if (joint && action.track()) { // context frames were segmented again: match their objects to stored objects
                for (SegmentedObject dp : dupContext) {
                    Stream<SegmentedObject> dc = dp.getChildren(objectClassIdx);
                    if (dc != null) dc.forEach(d -> {
                        SegmentedObject m = bestMatch(d, realContextObjects.get(dp));
                        if (m != null) w.dupMapReal.put(d, m);
                    });
                }
            }
            if (action.track() && mode == ProcessingSteps.MODE.SEGMENT_THEN_TRACK) ProcessingSteps.track(pipeline, objectClassIdx, dup);
        } finally {
            dup.forEach(p -> p.flushImages(true, true));
        }
        w.links = action.track() || joint;
        for (SegmentedObject dp : dupWindow) {
            Stream<SegmentedObject> dc = dp.getChildren(objectClassIdx);
            List<SegmentedObject> children = dc == null ? new ArrayList<>() : dc.sorted().collect(Collectors.toList());
            w.dupChildren.add(children);
        }
        return w;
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

    /**
     * Result of a frame window, computed in memory
     */
    public class Window {
        public final int fromIdx, toIdx;
        final String position;
        /** objects of the window (by parent) */
        final List<List<SegmentedObject>> dupChildren = new ArrayList<>();
        /** duplicated (or re-segmented) objects → stored objects */
        final Map<SegmentedObject, SegmentedObject> dupMapReal = new HashMap<>();
        boolean links;

        Window(int fromIdx, int toIdx, String position) {
            this.fromIdx = fromIdx;
            this.toIdx = toIdx;
            this.position = position;
        }

        public int fromFrame() {
            return parentTrack.get(fromIdx).getFrame();
        }

        public int toFrame() {
            return parentTrack.get(toIdx).getFrame();
        }

        public int objectCount() {
            return dupChildren.stream().mapToInt(List::size).sum();
        }

        /**
         * Replaces the stored objects of the window by the result (segmentation), sets the links (tracking) and stores the objects
         * @return stored objects (created or modified)
         * @throws IllegalStateException if the window contains protected objects (nothing is modified)
         */
        public Set<SegmentedObject> apply() {
            List<SegmentedObject> parents = parentTrack.subList(fromIdx, toIdx + 1);
            for (int i = 0; i < parents.size(); ++i) if (isProtected(fromIdx + i)) throw new IllegalStateException("Frame " + parents.get(i).getFrame() + " contains curated objects");
            Set<SegmentedObject> toStore = new HashSet<>();
            SegmentedObjectFactory factory = new SegmentedObjectFactory(objectClassIdx);
            TrackLinkEditor editor = new TrackLinkEditor(objectClassIdx, toStore, false);
            List<SegmentedObject> windowObjects = new ArrayList<>();
            if (action.segment()) {
                List<SegmentedObject> old = parents.stream().flatMap(p -> {
                    Stream<SegmentedObject> c = p.getChildren(objectClassIdx);
                    return c == null ? Stream.empty() : c;
                }).collect(Collectors.toList());
                if (!old.isEmpty()) SegmentedObjectEditor.deleteObjects(db, old, SegmentedObjectEditor.NERVE_MERGE(), factory, editor, false);
                for (int i = 0; i < parents.size(); ++i) {
                    SegmentedObject rp = parents.get(i);
                    List<SegmentedObject> dc = dupChildren.get(i);
                    List<SegmentedObject> children = new ArrayList<>(dc.size());
                    for (int j = 0; j < dc.size(); ++j) {
                        SegmentedObject d = dc.get(j);
                        SegmentedObject o = new SegmentedObject(rp.getFrame(), objectClassIdx, j, d.getRegion().duplicate(), rp);
                        for (String k : d.getAttributeKeys()) {
                            Object v = d.getAttribute(k);
                            if (v != null) o.setAttribute(k, v);
                        }
                        children.add(o);
                        dupMapReal.put(d, o);
                    }
                    factory.setChildren(rp, children);
                    windowObjects.addAll(children);
                }
            } else {
                for (List<SegmentedObject> dc : dupChildren) for (SegmentedObject d : dc) {
                    SegmentedObject o = dupMapReal.get(d);
                    if (o != null) windowObjects.add(o);
                }
                if (links) for (SegmentedObject o : windowObjects) editor.resetTrackLinks(o, true, true, false);
            }
            toStore.addAll(windowObjects);
            if (links) {
                for (List<SegmentedObject> dc : dupChildren) for (SegmentedObject d : dc) {
                    SegmentedObject o = dupMapReal.get(d), dp = d.getPrevious();
                    if (o == null || dp == null) continue;
                    SegmentedObject op = dupMapReal.get(dp);
                    if (op == null) continue;
                    if (op.getFrame() < parents.get(0).getFrame() && protectedObject.test(op) && op.getNext() != null) continue; // a curated object keeps its links
                    boolean single = dp.getNext() == d;
                    editor.setTrackLinks(op, o, true, single, false, false);
                    toStore.add(op);
                }
                windowObjects.sort(Comparator.comparingInt(SegmentedObject::getFrame));
                for (SegmentedObject o : windowObjects) {
                    SegmentedObject p = o.getPrevious();
                    editor.setTrackHead(o, p != null && o.equals(p.getNext()) ? p.getTrackHead() : o, false, false);
                }
            }
            if (!toStore.isEmpty()) db.getDao(position).store(toStore);
            return toStore;
        }
    }
}
