package bacmman.processing.optimization;

import bacmman.data_structure.*;
import bacmman.data_structure.dao.DuplicateMasterDAO;
import bacmman.data_structure.dao.DuplicateObjectDAO;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.data_structure.dao.ObjectDAO;
import bacmman.data_structure.dao.UUID;
import bacmman.processing.tracking_evaluation.TrackGraphView;

import java.util.*;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Curated objects (ground truth) of an object class, and in-memory copies of their parent tracks on which the processing is run with different parameters. The dataset is never modified.
 * The curated scope is given by a selection or by positions:
 * <ul>
 *     <li>positions: all objects of the positions are curated</li>
 *     <li>selection of objects of the parent class (or of a class containing it): all objects of the selected parents are curated</li>
 *     <li>selection of objects of a class that contains the curated class (e.g. bacteria for spots): objects within the selected objects are curated (a selected object contains an object if it is its ancestor, or, for non-hierarchical classes, if their regions overlap)</li>
 * </ul>
 */
public class CuratedTracks {
    public final MasterDAO<?, ?> db;
    public final int objectClassIdx, parentObjectClassIdx;
    final List<Track> tracks = new ArrayList<>();

    /**
     * A curated parent track
     */
    public static class Track {
        public final String position;
        /** in-memory copy of the parent track, on which the processing is run */
        public final List<SegmentedObject> parentTrack;
        /** curated objects (original objects of the dataset), by frame */
        final Map<Integer, List<SegmentedObject>> groundTruth;
        /** whether an object of the copied parent track is in the curated scope */
        final Predicate<SegmentedObject> scope;

        Track(String position, List<SegmentedObject> parentTrack, Map<Integer, List<SegmentedObject>> groundTruth, Predicate<SegmentedObject> scope) {
            this.position = position;
            this.parentTrack = parentTrack;
            this.groundTruth = groundTruth;
            this.scope = scope;
        }

        public TrackGraphView<SegmentedObject> groundTruthView() {
            return TrackGraphView.ofSegmentedObjects(groundTruth, true);
        }

        /**
         * @return objects of class {@param objectClassIdx} of the copied parent track that are in the curated scope
         */
        public Map<Integer, List<SegmentedObject>> result(int objectClassIdx) {
            return SegmentedObjectUtils.getAllChildrenAsStream(parentTrack.stream(), objectClassIdx).filter(scope).collect(Collectors.groupingBy(SegmentedObject::getFrame));
        }

        /**
         * @return curated objects and current objects of class {@param objectClassIdx} of the copied parent track, in the curated scope
         */
        public CuratedSample sample(int objectClassIdx) {
            return new CuratedSample(groundTruth, result(objectClassIdx));
        }

        public int groundTruthObjects() {
            return groundTruth.values().stream().mapToInt(List::size).sum();
        }

        public String toString() {
            return position + ":" + parentTrack.get(0);
        }
    }

    CuratedTracks(MasterDAO<?, ?> db, int objectClassIdx, int parentObjectClassIdx) {
        this.db = db;
        this.objectClassIdx = objectClassIdx;
        this.parentObjectClassIdx = parentObjectClassIdx;
    }

    CuratedTracks(MasterDAO<?, ?> db, int objectClassIdx) {
        this.db = db;
        this.objectClassIdx = objectClassIdx;
        this.parentObjectClassIdx = db.getExperiment().experimentStructure.getParentObjectClassIdx(objectClassIdx);
    }

    /**
     * Excludes frames from the curated scope (in memory, the dataset is not modified): curated objects and result objects of these frames are ignored by the evaluation. E.g. frames whose images are missing. Processing still runs on the whole parent tracks.
     * Tracks without curated objects left are removed.
     * @return this object
     */
    public CuratedTracks excludeFrames(java.util.function.IntPredicate exclude) {
        List<Track> filtered = new ArrayList<>();
        for (Track t : tracks) {
            Map<Integer, List<SegmentedObject>> gt = new HashMap<>(t.groundTruth);
            gt.keySet().removeIf(exclude::test);
            if (gt.isEmpty()) continue;
            Predicate<SegmentedObject> scope = t.scope;
            filtered.add(new Track(t.position, t.parentTrack, gt, o -> !exclude.test(o.getFrame()) && scope.test(o)));
        }
        tracks.clear();
        tracks.addAll(filtered);
        return this;
    }

    /**
     * @return curated tracks made of {@param tracks} (e.g. pooled from several datasets), for {@link #splitFrames}
     */
    public static CuratedTracks of(List<Track> tracks) {
        CuratedTracks res = new CuratedTracks(null, -1, -1);
        res.tracks.addAll(tracks);
        return res;
    }

    public List<Track> getTracks() {
        return Collections.unmodifiableList(tracks);
    }

    /**
     * @param positions all objects of these positions are curated
     */
    public static CuratedTracks fromPositions(MasterDAO<?, ?> db, int objectClassIdx, Collection<String> positions) {
        CuratedTracks res = new CuratedTracks(db, objectClassIdx);
        for (String position : positions) {
            ObjectDAO<?> dao = db.getDao(position);
            List<SegmentedObject> parents = SegmentedObjectUtils.getAllObjectsAsStream(dao, res.parentObjectClassIdx).collect(Collectors.toList());
            res.addParentTracks(position, parents, o -> true);
        }
        return res;
    }

    public static CuratedTracks fromSelection(MasterDAO<?, ?> db, int objectClassIdx, Selection selection) {
        return fromSelection(db, objectClassIdx, selection, null);
    }

    /**
     * Curated data from a selection:
     * <ul>
     *     <li>a selection of parent objects (or of an ancestor class, or of a class contained in the parent class): the selected parent tracks (or intervals of parent tracks) are curated</li>
     *     <li>otherwise (e.g. curated objects, or objects of a class that is not an ancestor) the selection is a <em>filter</em>: the parent tracks are those of the parents of the selected objects ({@link SegmentedObject#getParent(int)}), and only curated / result objects within the selected objects (descendants, or largest overlap) are considered</li>
     * </ul>
     * Each contiguous interval of a parent track is a curated track.
     * @param parentTrackMode if not null, the continuity of the parent tracks is checked: SINGLE_INTERVAL and WHOLE_PARENT_TRACK_ONLY require a single interval per parent track (a single interval is accepted instead of the whole parent track)
     */
    public static CuratedTracks fromSelection(MasterDAO<?, ?> db, int objectClassIdx, Selection selection, bacmman.plugins.ProcessingPipeline.PARENT_TRACK_MODE parentTrackMode) {
        CuratedTracks res = new CuratedTracks(db, objectClassIdx);
        ExperimentStructure xps = db.getExperiment().experimentStructure;
        int selOC = selection.getObjectClassIdx();
        int parentOC = res.parentObjectClassIdx;
        List<String> errors = new ArrayList<>();
        for (String position : selection.getAllPositions()) {
            List<SegmentedObject> selected = selection.getElements(position);
            if (selected == null || selected.isEmpty()) continue;
            Set<String> selectedIdx = selected.stream().map(Selection::indicesString).collect(Collectors.toSet());
            List<SegmentedObject> parents;
            Predicate<SegmentedObject> scope;
            if (selOC == parentOC || selOC < 0 || (parentOC >= 0 && xps.isChildOf(selOC, parentOC))) { // selected objects contain whole parents
                parents = selOC == parentOC ? selected : selected.stream().flatMap(s -> s.getChildren(parentOC)).collect(Collectors.toList());
                Set<String> parentIdx = parents.stream().map(Selection::indicesString).collect(Collectors.toSet());
                scope = o -> parentIdx.contains(Selection.indicesString(o.getParent(parentOC)));
            } else if (selOC == objectClassIdx) { // filter: curated objects
                parents = selected.stream().map(s -> parentOC < 0 ? s.getRoot() : s.getParent(parentOC)).filter(Objects::nonNull).distinct().collect(Collectors.toList());
                Map<Integer, List<Region>> selectedRegions = selected.stream().collect(Collectors.groupingBy(SegmentedObject::getFrame, Collectors.mapping(SegmentedObject::getRegion, Collectors.toList())));
                Set<SegmentedObject> selectedSet = new HashSet<>(selected);
                scope = o -> {
                    if (selectedSet.contains(o)) return true; // curated object of the dataset (copies of the parent track have other ids)
                    List<Region> regions = selectedRegions.get(o.getFrame()); // result object: overlaps a selected curated object
                    if (regions == null) return false;
                    for (Region r : regions) if (o.getRegion().getOverlapArea(r, null, null) > 0) return true;
                    return false;
                };
            } else if (xps.isChildOf(selOC, objectClassIdx)) { // filter: selected objects are ancestors of curated objects
                parents = selected.stream().map(s -> s.getParent(parentOC)).distinct().collect(Collectors.toList());
                scope = o -> selectedIdx.contains(Selection.indicesString(o.getParent(selOC)));
            } else { // filter, non-hierarchical: an object belongs to the object of the selection class it overlaps most
                parents = selected.stream().map(s -> parentOC < 0 ? s.getRoot() : s.getParent(parentOC)).filter(Objects::nonNull).distinct().collect(Collectors.toList());
                boolean selInParent = parentOC < 0 || xps.isChildOf(parentOC, selOC);
                Map<Integer, List<Region>> selectedRegions = selected.stream().collect(Collectors.groupingBy(SegmentedObject::getFrame, Collectors.mapping(SegmentedObject::getRegion, Collectors.toList())));
                scope = o -> {
                    Region r = o.getRegion();
                    if (selInParent) { // all objects of the selection class are candidates
                        SegmentedObject parent = parentOC < 0 ? o.getRoot() : o.getParent(parentOC);
                        java.util.stream.Stream<SegmentedObject> cands = parent == null ? null : parent.getChildren(selOC);
                        if (cands == null) return false;
                        SegmentedObject best = null;
                        double bestOverlap = 0;
                        for (SegmentedObject c : (Iterable<SegmentedObject>) cands::iterator) {
                            double ov = r.getOverlapArea(c.getRegion(), null, null);
                            if (ov > bestOverlap) {
                                bestOverlap = ov;
                                best = c;
                            }
                        }
                        return best != null && selectedIdx.contains(Selection.indicesString(best));
                    } else {
                        List<Region> regions = selectedRegions.get(o.getFrame());
                        if (regions == null) return false;
                        for (Region s : regions) if (r.getOverlapArea(s, null, null) > 0) return true;
                        return false;
                    }
                };
            }
            if (parents.isEmpty()) continue;
            errors.addAll(checkContinuity(position, parents, parentTrackMode));
            res.addParentIntervals(position, parents, scope);
        }
        if (!errors.isEmpty()) throw new IllegalArgumentException("Selection " + selection.getName() + ": parent tracks are not compatible with the processing pipeline (" + parentTrackMode + "): " + String.join("; ", errors.subList(0, Math.min(5, errors.size()))) + (errors.size() > 5 ? "; …" : ""));
        if (res.tracks.isEmpty()) throw new IllegalArgumentException("Selection " + selection.getName() + ": no curated object in the parent tracks");
        return res;
    }

    /**
     * Light check of a curated selection (nothing is duplicated): parent tracks (generated from a filter selection with {@link SegmentedObject#getParent(int)}) must not be empty and must have the continuity required by the pipeline
     * @param parentTrackMode null: continuity is not checked (e.g. selection used only for segmentation)
     * @return errors, empty if the selection can be used; the first element of {@param parentCount} receives the number of parent objects
     */
    public static List<String> check(MasterDAO<?, ?> db, int objectClassIdx, Selection selection, bacmman.plugins.ProcessingPipeline.PARENT_TRACK_MODE parentTrackMode, int[] parentCount) {
        ExperimentStructure xps = db.getExperiment().experimentStructure;
        int selOC = selection.getObjectClassIdx();
        int parentOC = xps.getParentObjectClassIdx(objectClassIdx);
        List<String> errors = new ArrayList<>();
        int count = 0;
        for (String position : selection.getAllPositions()) {
            List<SegmentedObject> selected = selection.getElements(position);
            if (selected == null || selected.isEmpty()) continue;
            List<SegmentedObject> parents;
            if (selOC == parentOC || selOC < 0 || (parentOC >= 0 && xps.isChildOf(selOC, parentOC))) parents = selOC == parentOC ? selected : selected.stream().flatMap(s -> s.getChildren(parentOC)).collect(Collectors.toList());
            else parents = selected.stream().map(s -> parentOC < 0 ? s.getRoot() : s.getParent(parentOC)).filter(Objects::nonNull).distinct().collect(Collectors.toList());
            count += parents.size();
            errors.addAll(checkContinuity(position, parents, parentTrackMode));
        }
        if (count == 0) errors.add(0, "no parent object (" + (parentOC < 0 ? "root" : db.getExperiment().getStructure(parentOC).getName()) + ") contains the selected objects");
        if (parentCount != null && parentCount.length > 0) parentCount[0] = count;
        return errors;
    }

    /**
     * @return contiguous intervals of the parent tracks of {@param parents} (consecutive objects of a track)
     */
    static List<List<SegmentedObject>> intervals(Collection<SegmentedObject> parents) {
        List<List<SegmentedObject>> res = new ArrayList<>();
        Map<SegmentedObject, List<SegmentedObject>> byHead = parents.stream().distinct().collect(Collectors.groupingBy(SegmentedObject::getTrackHead));
        for (List<SegmentedObject> track : byHead.values()) {
            track.sort(Comparator.comparingInt(SegmentedObject::getFrame));
            List<SegmentedObject> cur = new ArrayList<>();
            for (SegmentedObject p : track) {
                if (!cur.isEmpty() && cur.get(cur.size() - 1).getNext() != p) {
                    res.add(cur);
                    cur = new ArrayList<>();
                }
                cur.add(p);
            }
            if (!cur.isEmpty()) res.add(cur);
        }
        res.sort(Comparator.comparing((List<SegmentedObject> l) -> l.get(0)));
        return res;
    }

    /**
     * Curated objects of a class, processed in another object class whose parent class is different (e.g. curated bacteria in microchannels, processed in extended copies of the microchannels as used to train a neural network). Objects are compared in absolute coordinates.
     * @param curatedObjectClassIdx class of the curated objects
     * @param curatedScope selection of objects containing curated objects (their parents or ancestors): all their curated objects are the ground truth
     * @param processedObjectClassIdx class processed by the optimized pipeline (its objects are re-created in memory)
     * @param processedParents selection of objects of the parent class of {@param processedObjectClassIdx}: their whole tracks are copied and processed. Their curated objects are those of the selected objects of {@param curatedScope} at the same frame whose bounds intersect them; result objects are evaluated at the frames of these selected objects
     */
    public static CuratedTracks fromSelections(MasterDAO<?, ?> db, int curatedObjectClassIdx, Selection curatedScope, int processedObjectClassIdx, Selection processedParents) {
        CuratedTracks res = new CuratedTracks(db, processedObjectClassIdx);
        if (processedParents.getObjectClassIdx() != res.parentObjectClassIdx) throw new IllegalArgumentException("Processed parents must be of class " + res.parentObjectClassIdx);
        for (String position : processedParents.getAllPositions()) {
            List<SegmentedObject> parents = processedParents.getElements(position);
            List<SegmentedObject> scope = curatedScope.getElements(position);
            if (parents == null || parents.isEmpty() || scope == null || scope.isEmpty()) continue;
            Map<Integer, List<SegmentedObject>> scopeByFrame = scope.stream().collect(Collectors.groupingBy(SegmentedObject::getFrame));
            ObjectDAO<?> dao = db.getDao(position);
            Processor.ensureScalerConfiguration(dao, processedObjectClassIdx);
            List<SegmentedObject> heads = parents.stream().map(SegmentedObject::getTrackHead).distinct().sorted().collect(Collectors.toList());
            for (SegmentedObject head : heads) {
                List<SegmentedObject> pt = SegmentedObjectUtils.getTrack(head);
                Map<Integer, List<SegmentedObject>> gt = new HashMap<>();
                Set<Integer> frames = new HashSet<>();
                for (SegmentedObject p : pt) {
                    List<SegmentedObject> sc = scopeByFrame.get(p.getFrame());
                    if (sc == null) continue;
                    for (SegmentedObject s : sc) {
                        if (!bacmman.image.BoundingBox.intersect2D(s.getBounds(), p.getBounds(), 0)) continue;
                        frames.add(p.getFrame());
                        java.util.stream.Stream<SegmentedObject> children = s.getChildren(curatedObjectClassIdx);
                        if (children != null) children.forEach(c -> gt.computeIfAbsent(c.getFrame(), f -> new ArrayList<>()).add(c));
                    }
                }
                if (frames.isEmpty() || gt.isEmpty()) continue;
                DuplicateMasterDAO<?, String> mDup = new DuplicateMasterDAO<>(db, UUID.generator(), Collections.singleton(processedObjectClassIdx));
                DuplicateObjectDAO<?, String> dupDAO = mDup.getDao(position);
                dupDAO.setFrameRange(pt.get(0).getFrame(), pt.get(pt.size() - 1).getFrame());
                List<SegmentedObject> ptDup = dupDAO.getDuplicated(pt).sorted().collect(Collectors.toList());
                ptDup.get(0).getRawImage(processedObjectClassIdx);
                pt.get(0).getRawImage(processedObjectClassIdx);
                res.tracks.add(new Track(position, ptDup, gt, o -> frames.contains(o.getFrame())));
            }
        }
        return res;
    }

    /**
     * @return errors: parent tracks with several intervals when the pipeline needs a single interval (a single interval is accepted instead of a whole parent track)
     */
    public static List<String> checkContinuity(String position, Collection<SegmentedObject> parents, bacmman.plugins.ProcessingPipeline.PARENT_TRACK_MODE mode) {
        List<String> errors = new ArrayList<>();
        if (mode == null || mode.equals(bacmman.plugins.ProcessingPipeline.PARENT_TRACK_MODE.MULTIPLE_INTERVALS)) return errors;
        Map<SegmentedObject, List<List<SegmentedObject>>> byHead = intervals(parents).stream().collect(Collectors.groupingBy(l -> l.get(0).getTrackHead()));
        byHead.forEach((head, l) -> {
            if (l.size() > 1) errors.add(position + " parent track " + head + ": " + l.size() + " intervals (" + l.stream().map(i -> i.get(0).getFrame() + "-" + i.get(i.size() - 1).getFrame()).collect(Collectors.joining(", ")) + ")");
        });
        return errors;
    }

    /**
     * Adds the contiguous intervals of the parent tracks of {@param parents}
     */
    void addParentIntervals(String position, Collection<SegmentedObject> parents, Predicate<SegmentedObject> scope) {
        ObjectDAO<?> dao = db.getDao(position);
        Processor.ensureScalerConfiguration(dao, objectClassIdx);
        for (List<SegmentedObject> pt : intervals(parents)) addTrack(position, pt, scope);
    }

    /**
     * Adds the whole tracks of {@param parents}
     */
    void addParentTracks(String position, Collection<SegmentedObject> parents, Predicate<SegmentedObject> scope) {
        ObjectDAO<?> dao = db.getDao(position);
        Processor.ensureScalerConfiguration(dao, objectClassIdx);
        List<SegmentedObject> heads = parents.stream().map(SegmentedObject::getTrackHead).distinct().sorted().collect(Collectors.toList());
        for (SegmentedObject head : heads) addTrack(position, SegmentedObjectUtils.getTrack(head), scope);
    }

    /**
     * Adds a curated track: the parent track {@param pt} (or an interval of it) is duplicated in memory
     */
    void addTrack(String position, List<SegmentedObject> pt, Predicate<SegmentedObject> scope) {
        Map<Integer, List<SegmentedObject>> gt = SegmentedObjectUtils.getAllChildrenAsStream(pt.stream(), objectClassIdx).filter(scope).collect(Collectors.groupingBy(SegmentedObject::getFrame));
        if (gt.isEmpty()) return;
        DuplicateMasterDAO<?, String> mDup = new DuplicateMasterDAO<>(db, UUID.generator(), Collections.singleton(objectClassIdx));
        DuplicateObjectDAO<?, String> dupDAO = mDup.getDao(position);
        dupDAO.setFrameRange(pt.get(0).getFrame(), pt.get(pt.size() - 1).getFrame());
        List<SegmentedObject> ptDup = dupDAO.getDuplicated(pt).sorted().collect(Collectors.toList());
        if (pt.get(0).getTrackHead() != pt.get(0)) shareRawImages(pt, ptDup);
        // open images sequentially: concurrent first access to the images of a position can fail
        ptDup.get(0).getRawImage(objectClassIdx);
        pt.get(0).getRawImage(objectClassIdx);
        tracks.add(new Track(position, ptDup, gt, scope));
    }

    /**
     * Gives the copies {@param dup} of an interval of a parent track that does not start at the track head the raw images of the original objects {@param source}.
     * When the images of the parent class are stored as track images (no pre-processed image of each frame), they are opened through the track head: the copy of an interval does not have the original track head, so its images would not be found
     */
    void shareRawImages(List<SegmentedObject> source, List<SegmentedObject> dup) {
        int channel = db.getExperiment().getChannelImageIdx(objectClassIdx);
        SegmentedObjectAccessor accessor = accessor();
        for (int i = 0; i < source.size(); ++i) {
            bacmman.image.Image im = source.get(i).getRawImageByChannel(channel);
            if (im != null) accessor.setRawImage(dup.get(i), channel, im);
        }
    }

    static SegmentedObjectAccessor accessor() {
        try {
            java.lang.reflect.Constructor<SegmentedObjectAccessor> constructor = SegmentedObjectAccessor.class.getDeclaredConstructor();
            constructor.setAccessible(true);
            return constructor.newInstance();
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException("Could not create the object accessor", e);
        }
    }

    /**
     * Split in time: each track gives a track restricted to its first frames (curated objects and evaluated results before the cut) and a track restricted to the other frames. Both share the same copied parent track, processed as a whole (they must not be processed concurrently). Curated links across the cut are not evaluated
     * @param fraction fraction of the frames of each track in the first subset
     * @return first frames of all tracks (to optimize parameters), last frames of all tracks (to evaluate them)
     */
    public List<List<Track>> splitFrames(double fraction) {
        List<Track> a = new ArrayList<>(), b = new ArrayList<>();
        for (Track t : tracks) {
            int first = t.parentTrack.get(0).getFrame(), last = t.parentTrack.get(t.parentTrack.size() - 1).getFrame();
            int cut = first + (int) Math.round((last - first + 1) * fraction);
            Map<Integer, List<SegmentedObject>> gtA = new HashMap<>(), gtB = new HashMap<>();
            t.groundTruth.forEach((f, l) -> (f < cut ? gtA : gtB).put(f, l));
            Predicate<SegmentedObject> scope = t.scope;
            if (!gtA.isEmpty()) a.add(new Track(t.position, t.parentTrack, gtA, o -> o.getFrame() < cut && scope.test(o)));
            if (!gtB.isEmpty()) b.add(new Track(t.position, t.parentTrack, gtB, o -> o.getFrame() >= cut && scope.test(o)));
        }
        return Arrays.asList(a, b);
    }

    /**
     * Two disjoint subsets of tracks, the first to optimize parameters, the second to evaluate them. The side of each track is given by its identity (position, parent object at the first frame), so that adding or removing tracks does not move the others (curated data that grows during a human-in-the-loop session: the evaluation data stays the same). With at least 2 tracks, both subsets are non-empty
     */
    public List<List<Track>> stableSplit() {
        List<Track> a = new ArrayList<>(), b = new ArrayList<>();
        for (Track t : tracks) (side(t) == 0 ? a : b).add(t);
        if (tracks.size() > 1 && (a.isEmpty() || b.isEmpty())) { // all on one side: the track with the smallest identity goes to the other side
            List<Track> full = a.isEmpty() ? b : a, empty = a.isEmpty() ? a : b;
            Track m = full.stream().min(java.util.Comparator.comparing(CuratedTracks::identity)).get();
            full.remove(m);
            empty.add(m);
        }
        return Arrays.asList(a, b);
    }

    static String identity(Track t) {
        return t.position + "/" + bacmman.data_structure.SegmentedObjectUtils.getIndices(t.parentTrack.get(0));
    }

    static int side(Track t) {
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(identity(t).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return (int) (crc.getValue() % 2);
    }

    /**
     * @return two disjoint subsets of tracks (alternating tracks): the first to optimize parameters, the second to evaluate them (see also {@link #stableSplit()})
     */
    public List<List<Track>> split() {
        List<Track> a = new ArrayList<>(), b = new ArrayList<>();
        for (int i = 0; i < tracks.size(); ++i) (i % 2 == 0 ? a : b).add(tracks.get(i));
        return Arrays.asList(a, b);
    }
}
