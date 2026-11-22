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
        CuratedTracks res = new CuratedTracks(db, objectClassIdx);
        ExperimentStructure xps = db.getExperiment().experimentStructure;
        int selOC = selection.getObjectClassIdx();
        int parentOC = res.parentObjectClassIdx;
        if (selOC == objectClassIdx) throw new IllegalArgumentException("The selection must contain objects of a class containing the curated objects, not curated objects");
        for (String position : selection.getAllPositions()) {
            ObjectDAO<?> dao = db.getDao(position);
            List<SegmentedObject> selected = selection.getElements(position);
            if (selected == null || selected.isEmpty()) continue;
            Set<String> selectedIdx = selected.stream().map(Selection::indicesString).collect(Collectors.toSet());
            if (selOC == parentOC || selOC < 0 || (parentOC >= 0 && xps.isChildOf(selOC, parentOC))) { // selected objects contain whole parents
                List<SegmentedObject> parents = selOC == parentOC ? selected : selected.stream().flatMap(s -> s.getChildren(parentOC)).collect(Collectors.toList());
                Set<String> parentIdx = parents.stream().map(Selection::indicesString).collect(Collectors.toSet());
                res.addParentTracks(position, parents, o -> parentIdx.contains(Selection.indicesString(o.getParent(parentOC))));
            } else if (xps.isChildOf(selOC, objectClassIdx)) { // selected objects are ancestors of curated objects
                List<SegmentedObject> parents = selected.stream().map(s -> s.getParent(parentOC)).distinct().collect(Collectors.toList());
                res.addParentTracks(position, parents, o -> selectedIdx.contains(Selection.indicesString(o.getParent(selOC))));
            } else { // non-hierarchical: an object belongs to the object of the selection class it overlaps most
                List<SegmentedObject> parents = selected.stream().map(s -> parentOC < 0 ? s.getRoot() : s.getParent(parentOC)).filter(Objects::nonNull).distinct().collect(Collectors.toList());
                boolean selInParent = parentOC < 0 || xps.isChildOf(parentOC, selOC);
                Map<Integer, List<Region>> selectedRegions = selected.stream().collect(Collectors.groupingBy(SegmentedObject::getFrame, Collectors.mapping(SegmentedObject::getRegion, Collectors.toList())));
                res.addParentTracks(position, parents, o -> {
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
                });
            }
        }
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
     * Adds the whole tracks of {@param parents}
     */
    void addParentTracks(String position, Collection<SegmentedObject> parents, Predicate<SegmentedObject> scope) {
        ObjectDAO<?> dao = db.getDao(position);
        Processor.ensureScalerConfiguration(dao, objectClassIdx);
        List<SegmentedObject> heads = parents.stream().map(SegmentedObject::getTrackHead).distinct().sorted().collect(Collectors.toList());
        for (SegmentedObject head : heads) {
            List<SegmentedObject> pt = SegmentedObjectUtils.getTrack(head);
            Map<Integer, List<SegmentedObject>> gt = SegmentedObjectUtils.getAllChildrenAsStream(pt.stream(), objectClassIdx).filter(scope).collect(Collectors.groupingBy(SegmentedObject::getFrame));
            if (gt.isEmpty()) continue;
            DuplicateMasterDAO<?, String> mDup = new DuplicateMasterDAO<>(db, UUID.generator(), Collections.singleton(objectClassIdx));
            DuplicateObjectDAO<?, String> dupDAO = mDup.getDao(position);
            dupDAO.setFrameRange(pt.get(0).getFrame(), pt.get(pt.size() - 1).getFrame());
            List<SegmentedObject> ptDup = dupDAO.getDuplicated(pt).sorted().collect(Collectors.toList());
            // open images sequentially: concurrent first access to the images of a position can fail
            ptDup.get(0).getRawImage(objectClassIdx);
            pt.get(0).getRawImage(objectClassIdx);
            tracks.add(new Track(position, ptDup, gt, scope));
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
     * @return two disjoint subsets of tracks (alternating tracks): the first to optimize parameters, the second to evaluate them
     */
    public List<List<Track>> split() {
        List<Track> a = new ArrayList<>(), b = new ArrayList<>();
        for (int i = 0; i < tracks.size(); ++i) (i % 2 == 0 ? a : b).add(tracks.get(i));
        return Arrays.asList(a, b);
    }
}
