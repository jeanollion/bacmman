package bacmman.data_structure;

import bacmman.data_structure.dao.MasterDAO;
import bacmman.data_structure.dao.ObjectDAO;
import bacmman.image.BoundingBox;
import bacmman.utils.HashMapGetCreate;
import bacmman.utils.Pair;
import bacmman.utils.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.function.BiPredicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class SegmentedObjectEditor {
    public static final Logger logger = LoggerFactory.getLogger(SegmentedObjectEditor.class);

    public static  BiPredicate<SegmentedObject, SegmentedObject> NERVE_MERGE() {return (s1, s2)->false;}
    public static  BiPredicate<SegmentedObject, SegmentedObject> ALWAYS_MERGE() {return (s1, s2)->true;}
    public static  BiPredicate<SegmentedObject, SegmentedObject> MERGE_TRACKS_BACT_SIZE_COND() {return (prev, next)-> next.getRegion().size()>prev.getRegion().size()  * 0.8; };

    public static  Stream<SegmentedObject> getNext(SegmentedObject o) { // TODO FLAW : if track accepts gaps next can be later.. look also in next parents ?
        if (o.getNext()!=null) return Stream.of(o.getNext());
        if (o.isRoot()) return Stream.empty();
        SegmentedObject nextParent = o.getParent().getNext();
        if (nextParent==null) return Stream.empty();
        Stream<SegmentedObject> nexts = nextParent.getChildren(o.getStructureIdx());
        if (nexts == null) return Stream.empty();
        return nexts.filter(e -> o.equals(e.getPrevious()));
    }

    public static Stream<SegmentedObject> getPrevious(SegmentedObject o) { // TODO FLAW : if track accepts gaps previous can be before.. look also in previous parents ?
        if (o.getPrevious()!=null) return Stream.of(o.getPrevious());
        if (o.isRoot()) return Stream.empty();
        SegmentedObject prevParent = o.getParent().getPrevious();
        if (prevParent==null) return Stream.empty();
        Stream<SegmentedObject> prevs = prevParent.getChildren(o.getStructureIdx());
        if (prevs==null) return Stream.empty();
        return prevs.filter(e -> o.equals(e.getNext()));
    }

    public static Stream<SegmentedObject> getPreviousAtFrame(SegmentedObject o, final int frame) {
        if (frame == o.getFrame()-1) return getPrevious(o).filter(n -> n.getFrame()==o.getFrame()-1);
        if (frame == o.getFrame()) return Stream.of(o);
        if (frame > o.getFrame()) throw new IllegalArgumentException("Previous frame must be before object frame");
        List<SegmentedObject> currentObjects = getPrevious(o).collect(Collectors.toList());
        int currentFrame = currentObjects.size() == 1 ? currentObjects.get(0).getFrame() : o.getFrame() - 1;
        if (currentFrame<frame) return Stream.empty(); // gap in track
        else if (currentFrame == frame) return currentObjects.stream();
        Map<Integer, Set<SegmentedObject>> gapLinkedObjects = new HashMapGetCreate.HashMapGetCreateRedirected<>(new HashMapGetCreate.SetFactory<>());
        while (!currentObjects.isEmpty() || !gapLinkedObjects.isEmpty()) {
            --currentFrame;
            int cf = currentFrame;
            Stream<SegmentedObject> nextStream = currentObjects.stream().flatMap(SegmentedObjectEditor::getPrevious).distinct().filter(n -> {
                if (n.getFrame() == cf) return true;
                else { // gap in track -> move to unseen objects
                    gapLinkedObjects.get(n.getFrame()).add(n);
                    return false;
                }
            });
            if (gapLinkedObjects.containsKey(currentFrame)) nextStream = Stream.concat(nextStream, gapLinkedObjects.remove(currentFrame).stream()).distinct();
            if (currentFrame == frame) return nextStream;
            currentObjects = nextStream.collect(Collectors.toList());
        }
        return Stream.empty();
    }

    public static void unlinkObject(SegmentedObject o, BiPredicate<SegmentedObject, SegmentedObject> mergeTracks, TrackLinkEditor editor) {
        if (o==null) return;
        getNext(o).forEach(n -> unlinkObjects(o, n, mergeTracks, editor));
        getPrevious(o).forEach(p -> unlinkObjects(p, o, mergeTracks, editor));
        //o.resetTrackLinks(true, true);
        //logger.debug("unlinking: {}", o);
    }
    private static void removeError(SegmentedObject o, boolean next, boolean prev) {
        String value = null;
        if (prev) o.getMeasurements().setStringValue(SegmentedObject.TRACK_ERROR_PREV, value);
        if (next) o.getMeasurements().setStringValue(SegmentedObject.TRACK_ERROR_NEXT, value);

    }

    public static void unlinkObjects(SegmentedObject prev, SegmentedObject next, BiPredicate<SegmentedObject, SegmentedObject> mergeTracks, TrackLinkEditor editor) {
        if (prev==null && next==null) return;
        if (prev==null)  {
            getPrevious(next).forEach(p -> unlinkObjects(p, next, mergeTracks, editor));
            return;
        }
        if (next==null) {
            getNext(prev).forEach(n -> unlinkObjects(prev, n, mergeTracks, editor));
            return;
        }
        if (next.getFrame()<prev.getFrame()) unlinkObjects(next, prev, mergeTracks, editor);
        else {
            if (next.getPrevious()==prev) {
                editor.resetTrackLinks(next, true, false, true);
                if (editor.manualEditing()) next.setAttribute(SegmentedObject.EDITED_LINK_PREV, true);
            }
            if (prev.getNext()==next) {
                editor.resetTrackLinks(prev,false, true, true);
                if (editor.manualEditing()) next.setAttribute(SegmentedObject.EDITED_LINK_PREV, true);
            }
            // fix remaining links
            //logger.debug("unlinking: {} from {} ...", prev, next);
            List<SegmentedObject> allNext = getNext(prev).collect(Collectors.toList());
            if (allNext.size()==1 && mergeTracks.test(prev, allNext.get(0))) { // set trackHead
                unlinkObjects(prev, allNext.get(0), NERVE_MERGE(), editor);
                linkObjects(prev, allNext.get(0), true, editor);
                //logger.debug("unlinking.. double link link: {} to {}", prev, allNext.get(0));
            }
            List<SegmentedObject> allPrev = getPrevious(next).collect(Collectors.toList());
            if (allPrev.size()==1 && mergeTracks.test(allPrev.get(0), next)) { // set trackHead
                unlinkObjects(allPrev.get(0), next, NERVE_MERGE(), editor);
                linkObjects(allPrev.get(0), next, true, editor);
                //logger.debug("unlinking.. double link link: {} to {}", prev, allNext.get(0));
            }
        }
    }
    public static void linkObjects(SegmentedObject prev, SegmentedObject next, boolean allowDoubleLink, TrackLinkEditor editor) {
        if (next.getFrame()<prev.getFrame()) linkObjects(next, prev, allowDoubleLink, editor);
        else {
            boolean allowMerge = prev.getExperiment().getStructure(prev.getStructureIdx()).allowMerge();
            boolean allowSplit = prev.getExperiment().getStructure(prev.getStructureIdx()).allowSplit();
            List<SegmentedObject> otherNexts = getNext(prev).collect(Collectors.toList());
            boolean nextAlreadyLinked = otherNexts.remove(next);
            List<SegmentedObject> otherPrevs = getPrevious(next).collect(Collectors.toList());
            boolean prevAlreadyLinked = otherPrevs.remove(prev);
            boolean splitLink = !otherNexts.isEmpty();
            boolean mergeLink = !otherPrevs.isEmpty();
            //logger.debug("link: {} to {} other prev: {}, other next: {}", prev, next, otherPrevs, otherNexts);
            if (mergeLink && (!splitLink || !allowSplit)) { // mergeLink : cannot happen at the same time as a splitLink
                if (splitLink) { // mergeLink & splitLink cannot happen at the same time -> disconnect other nexts
                    for (SegmentedObject n : otherPrevs) unlinkObjects(prev, n, ALWAYS_MERGE(), editor);
                }
                if (next.getPrevious()!=null && next.equals(next.getPrevious().getNext())) { // convert double link to single link
                    SegmentedObject existingPrev = next.getPrevious();
                    editor.setTrackLinks(null, next, true, false, true);
                    editor.setTrackLinks(existingPrev, next, false, true, false);
                }
                if (!nextAlreadyLinked) {
                    editor.setTrackLinks(prev, next, false, true, true);
                    if (editor.manualEditing()) prev.setAttribute(SegmentedObject.EDITED_LINK_NEXT, true);
                    if (allowMerge) prev.setAttribute(SegmentedObject.TRACK_ERROR_NEXT, null);
                    else prev.setAttribute(SegmentedObject.TRACK_ERROR_NEXT, true);
                    //logger.debug("merge link : {}>{}", prev, next);
                    for (SegmentedObject o : otherPrevs) {
                        if (editor.manualEditing()) o.setAttribute(SegmentedObject.EDITED_LINK_NEXT, true);
                        if (allowMerge) o.setAttribute(SegmentedObject.TRACK_ERROR_NEXT, null);
                        else o.setAttribute(SegmentedObject.TRACK_ERROR_NEXT, true);
                    }
                }
            }
            if (splitLink && (!mergeLink || !allowMerge)) { // split link
                if (mergeLink) { // mergeLink & splitLink cannot happen at the same time -> disconnect other prevs
                    for (SegmentedObject p : otherPrevs) unlinkObjects(p, next, ALWAYS_MERGE(), editor);
                }
                if (prev.getNext()!=null && prev.equals(prev.getNext().getPrevious())) { // convert double link to single link
                    SegmentedObject existingNext = prev.getNext();
                    editor.setTrackLinks(prev, null, false, true, false);
                    editor.setTrackLinks(prev, existingNext, true, false, false);
                    editor.setTrackHead(existingNext, existingNext, false, true);
                }
                if (!prevAlreadyLinked) {
                    editor.setTrackLinks(prev, next, true, false, true);
                    if (editor.manualEditing()) next.setAttribute(SegmentedObject.EDITED_LINK_PREV, true);
                    if (allowSplit) next.setAttribute(SegmentedObject.TRACK_ERROR_PREV, null);
                    else next.setAttribute(SegmentedObject.TRACK_ERROR_PREV, true);
                    for (SegmentedObject o : otherNexts) {
                        editor.setTrackHead(o, o, true, true);
                        if (editor.manualEditing()) o.setAttribute(SegmentedObject.EDITED_LINK_PREV, true);
                        if (allowSplit) o.setAttribute(SegmentedObject.TRACK_ERROR_PREV, null);
                        else o.setAttribute(SegmentedObject.TRACK_ERROR_PREV, true);
                    }
                    //logger.debug("split link : {}>{}", prev, next);
                }
            }
            if (!mergeLink && !splitLink) {
                if (prevAlreadyLinked && nextAlreadyLinked && prev.getTrackHead().equals(next.getTrackHead())) { // only remove errors but do not set modified tag
                    prev.setAttribute(SegmentedObject.TRACK_ERROR_NEXT, null);
                    next.setAttribute(SegmentedObject.TRACK_ERROR_PREV, null);
                    return;
                }
                if (allowDoubleLink) {
                    if (prev.getNext() != null && prev.getNext() != next)
                        unlinkObjects(prev, prev.getNext(), ALWAYS_MERGE(), editor);
                    if (next.getPrevious() != null && next.getPrevious() != prev)
                        unlinkObjects(next.getPrevious(), next, ALWAYS_MERGE(), editor);
                    //if (next!=prev.getNext() || prev!=next.getPrevious() || next.getTrackHead()!=prev.getTrackHead()) {
                    editor.setTrackLinks(prev, next, true, true, true);
                    if (editor.manualEditing()) prev.setAttribute(SegmentedObject.EDITED_LINK_NEXT, true);
                    prev.setAttribute(SegmentedObject.TRACK_ERROR_NEXT, null);
                    if (editor.manualEditing()) next.setAttribute(SegmentedObject.EDITED_LINK_PREV, true);
                    next.setAttribute(SegmentedObject.TRACK_ERROR_PREV, null);
                    editor.setTrackHead(next, prev.getTrackHead(), false, true);
                    //logger.debug("double link : {}+{}, th:{}", prev, next, prev.getTrackHead());
                    //}
                } else {
                    editor.setTrackLinks(prev, next, true, true, false);
                    editor.setTrackHead(next, next, false, true);
                }
            }
        }
    }
    public static void prune(MasterDAO db, Collection<SegmentedObject> objects, BiPredicate<SegmentedObject, SegmentedObject> mergeTracks, SegmentedObjectFactory factory, TrackLinkEditor editor, boolean relabel) {
        if (objects.isEmpty()) return;
        TreeSet<SegmentedObject> queue = new TreeSet<>(objects);
        Set<SegmentedObject> toDel = new HashSet<>();
        while(!queue.isEmpty()) {
            SegmentedObject o = queue.pollFirst();
            toDel.add(o);
            List<SegmentedObject> next = getNext(o).collect(Collectors.toList());
            toDel.addAll(next);
            queue.addAll(next);
        }
        deleteObjects(db, toDel, mergeTracks, factory, editor, relabel);
    }
    @SuppressWarnings("unchecked")
    public static void deleteObjects(MasterDAO db, Collection<SegmentedObject> objects, BiPredicate<SegmentedObject, SegmentedObject> mergeTracks, SegmentedObjectFactory factory, TrackLinkEditor editor, boolean relabel) {
        if (objects.isEmpty()) return;
        Map<String, List<SegmentedObject>> objectsByPosition = SegmentedObjectUtils.splitByPosition(objects);
        for (Map.Entry<String, List<SegmentedObject>> e : objectsByPosition.entrySet()) {
            ObjectDAO dao = db != null ? db.getDao(e.getKey()) : null;
            Map<Integer, List<SegmentedObject>> objectsByStructureIdx = SegmentedObjectUtils.splitByStructureIdx(e.getValue(), true);
            for (int structureIdx : objectsByStructureIdx.keySet()) {
                List<SegmentedObject> toDelete = new ArrayList<>(objectsByStructureIdx.get(structureIdx));
                for (SegmentedObject o : toDelete) {
                    unlinkObject(o, mergeTracks, editor);
                    factory.removeFromParent(o);
                }
                Set<SegmentedObject> parents = SegmentedObjectUtils.getParents(toDelete);
                SelectionTracker.objectsDeleted(toDelete); // before relabel
                if (relabel) for (SegmentedObject p : parents) p.relabelChildren(structureIdx, editor.getModifiedObjects()); // relabel
                if (dao != null) {
                    logger.info("Deleting {} objects, from {} parents", toDelete.size(), parents.size());
                    dao.delete(toDelete, true, false, false);
                    if (editor.getModifiedObjects() != null) {
                        editor.getModifiedObjects().removeAll(toDelete); // avoid storing deleted objects at next line!!!
                        dao.store(editor.getModifiedObjects());
                    }
                } else { // add to factory
                    if (factory.getToDelete() != null) {
                        factory.getToDelete().addAll(toDelete);
                    } else {
                        logger.warn("could not delete {} object : no dao provided, and factory do not recieve delete list");
                    }
                }
            }
        }
    }

    public static  List<SegmentedObject> mergeObjects(MasterDAO db, Collection<SegmentedObject> objects, SegmentedObjectFactory factory, TrackLinkEditor editor, boolean relabel) {
        if (objects.isEmpty()) return Collections.EMPTY_LIST;
        int structureIdx = SegmentedObjectUtils.keepOnlyObjectsFromSameStructureIdx(objects);
        int[] childOCIdx = db.getExperiment().experimentStructure.getAllDirectChildStructuresAsArray(structureIdx);
        Map<String, List<SegmentedObject>> objectsByPosition = SegmentedObjectUtils.splitByPosition(objects);
        List<SegmentedObject> allNewObjects = new ArrayList<>();
        boolean allowMerge = db.getExperiment().getStructure(factory.getEditableObjectClassIdx()).allowMerge();
        boolean allowSplit = db.getExperiment().getStructure(factory.getEditableObjectClassIdx()).allowSplit();
        for (Map.Entry<String, List<SegmentedObject>> e : objectsByPosition.entrySet()) {
            ObjectDAO dao = db.getDao(e.getKey());
            Map<SegmentedObject, List<SegmentedObject>> objectsByParent = new TreeMap<>(SegmentedObjectUtils.splitByParent(e.getValue()));
            List<SegmentedObject> newObjects = new ArrayList<>();
            Set<SegmentedObject> toRemove = new HashSet<>();
            Map<SegmentedObject, List<SegmentedObject>> mergeOperations = new HashMap<>();
            objectsByParent.keySet().stream().forEach( parent -> {
                List<SegmentedObject> objectsToMerge = objectsByParent.get(parent).stream().distinct().collect(Collectors.toList());
                Collections.sort(objectsToMerge); // final object = lowest label
                //logger.debug("merge @ {} : {} objects", parent, objectsToMerge.size());
                if (objectsToMerge.size() <= 1) {}//logger.warn("Merge Objects: select several objects from same parent!");}
                else {
                    List<SegmentedObject> prevs = getPreviousObjects(objectsToMerge, true); // previous objects
                    List<SegmentedObject> nexts = getNextObjects(objectsToMerge, true); // next objects
                    // special case: when next is only one but track head: incomplete division -> need to create trackHead
                    boolean incompleteDivNext = nexts!=null && nexts.size()==1 && objectsToMerge.stream().noneMatch(p -> nexts.get(0).equals(p.getNext()));
                    List<SegmentedObject> prevsNext = prevs!=null && prevs.size()==1 && prevs.get(0).getNext()==null ? getNextObjects(prevs, true) : null;
                    boolean incompleteDivPrev = prevsNext!=null && prevsNext.size()==1;
                    //logger.debug("merge: {} prevs: {},  nexts: {}", objectsToMerge, prevs, nexts);
                    //logger.debug("merge. incomplete prev: {} incomplete next: {}", incompleteDivPrev, incompleteDivNext);
                    for (SegmentedObject o : objectsToMerge) unlinkObject(o, ALWAYS_MERGE(), editor);
                    SegmentedObject res = objectsToMerge.remove(0);
                    for (SegmentedObject m : objectsToMerge) res.merge(m, true, false, false); // only links
                    mergeOperations.put(res, objectsToMerge);
                    toRemove.addAll(objectsToMerge);
                    SelectionTracker.objectsDeleted(objectsToMerge); // before relabel
                    if (prevs != null) {
                        if (prevs.size()==1)  {
                            linkObjects(prevs.get(0), res, true, editor);
                            if (incompleteDivPrev) res.setTrackHead(res, true, true, editor.getModifiedObjects());
                        } else prevs.forEach(p -> linkObjects(p, res, false, editor));
                    }
                    if (nexts != null) {
                        if (nexts.size()==1) {
                            linkObjects(res, nexts.get(0), true, editor);
                            if (incompleteDivNext) nexts.get(0).setTrackHead(nexts.get(0), true, true, editor.getModifiedObjects());
                        } else nexts.forEach(n -> linkObjects(res, n, false, editor));
                    }
                    newObjects.add(res);
                    if (editor.manualEditing()) res.setAttribute(SegmentedObject.EDITED_SEGMENTATION, true);
                    if (!allowSplit && nexts!=null && nexts.size()>1) {
                        res.setAttribute(SegmentedObject.TRACK_ERROR_NEXT, true);
                        nexts.forEach(n -> n.setAttribute(SegmentedObject.TRACK_ERROR_PREV, true));
                    } else res.setAttribute(SegmentedObject.TRACK_ERROR_NEXT, null);
                    if (!allowMerge && prevs!=null && prevs.size()>1) {
                        res.setAttribute(SegmentedObject.TRACK_ERROR_PREV, true);
                        prevs.forEach(p -> p.setAttribute(SegmentedObject.TRACK_ERROR_NEXT, true));
                    } else res.setAttribute(SegmentedObject.TRACK_ERROR_PREV, null);
                    if (res.getPrevious() != null) res.getPrevious().setAttribute(SegmentedObject.TRACK_ERROR_NEXT, null);
                    if (res.getNext() != null) res.getNext().setAttribute(SegmentedObject.TRACK_ERROR_PREV, null);
                    editor.getModifiedObjects().add(res);
                    if (relabel) parent.relabelChildren(res.structureIdx, editor.getModifiedObjects());
                }
            });
            mergeOperations.forEach((key, value) -> value.forEach(m -> key.merge(m, false, true, false))); // children
            mergeOperations.forEach((key, value) -> { // regions
                List<Region> toMerge = value.stream().map(SegmentedObject::getRegion).collect(Collectors.toList());
                toMerge.add(key.getRegion());
                key.setRegion(Region.merge(toMerge));
            });
            mergeOperations.keySet().forEach(SegmentedObject::resetMeasurements);
            if (childOCIdx.length>0) {
                List<SegmentedObject> modifiedChildren = new ArrayList<>();
                for (int cOCIdx : childOCIdx) {
                    mergeOperations.keySet().stream().filter(m->m.getDirectChildren(cOCIdx)!=null).forEach(m -> {
                        m.relabelChildren(cOCIdx, modifiedChildren);
                        m.getChildren(cOCIdx).forEach(modifiedChildren::add);
                    });
                }
                dao.store(modifiedChildren);
            }
            dao.delete(toRemove, true, true, false); // relabel already performed before
            toRemove.forEach(editor.getModifiedObjects()::remove);
            dao.store(editor.getModifiedObjects());
            allNewObjects.addAll(newObjects);
        }
        return allNewObjects;
    }

    // input objects are lower L and upper U slices, for each slice look for most overlapping slice in Z, if there is a path from U to L then merge. exactly one L and one U must be provided per parent
    public static List<SegmentedObject> mergeObjectsZ(MasterDAO db, Collection<SegmentedObject> objects, SegmentedObjectFactory factory, TrackLinkEditor editor, boolean relabel) {
        if (objects.isEmpty()) return Collections.EMPTY_LIST;
        int structureIdx = SegmentedObjectUtils.keepOnlyObjectsFromSameStructureIdx(objects);
        Map<String, List<SegmentedObject>> objectsByPosition = SegmentedObjectUtils.splitByPosition(objects);
        List<SegmentedObject> allObjectsToMerge = new ArrayList<>();
        for (Map.Entry<String, List<SegmentedObject>> e : objectsByPosition.entrySet()) {
            Map<SegmentedObject, List<SegmentedObject>> objectsByParent = new TreeMap<>(SegmentedObjectUtils.splitByParent(e.getValue()));
            for (List<SegmentedObject> toMerge : objectsByParent.values()) {
                if (toMerge.size() != 2) {
                    Utils.displayTemporaryMessage("Select only 2 objects per frame / parent", 5000);
                    logger.debug("{} object in parent: {} were found instead of 2", toMerge.size(), toMerge.get(0).getParent());
                    continue;
                }
                if (toMerge.get(0).is2D()) {
                    Utils.displayTemporaryMessage("Merge in Z cannot be applied to 2D objects", 5000);
                    logger.debug("merge in Z cannot be applied to 2D objects");
                    continue;
                }
                toMerge.sort(Comparator.comparingDouble(o -> o.getRegion().getCenterOrGeomCenter().get(2)));
                SegmentedObject lower = toMerge.get(0);
                SegmentedObject upper = toMerge.get(1);
                int zL = lower.getBounds().zMax();
                int zU = upper.getBounds().zMin();
                if (zL >= zU) {
                    Utils.displayTemporaryMessage("Select only 2 objects that are separated in Z", 5000);
                    logger.debug("zL={} zU={} -> no space between L={} U={}", zL, zU, lower, upper);
                    continue;
                }
                List<SegmentedObject> allCandidates = lower.getParent().getChildren(structureIdx).collect(Collectors.toList());
                int nextZ = zL + 1;
                SegmentedObject currentL = lower;
                while(nextZ<=zU) {
                    Region currentLZ = currentL.getRegion().intersectWithZPlane(nextZ-1, true, false);
                    if (currentLZ == null) {
                        logger.debug("no inter between {} and plane: {}", currentL, nextZ-1);
                        break; // intersection with plane is null
                    }
                    int zf = nextZ;
                    BoundingBox currentBds = currentL.getBounds();
                    Pair<SegmentedObject, Region> mostOverlapping = allCandidates.stream().filter(o -> BoundingBox.intersect2D(o.getBounds(), currentBds))
                            .filter(o -> o.getBounds().zMin() - 1 <= zf )
                            .map(o -> new Pair<>(o, o.getRegion().intersectWithZPlane(zf, true, false)))
                            .filter(p -> p.value != null)
                            .sorted( Comparator.comparingDouble(p -> -p.value.getOverlapArea(currentLZ))).findFirst().orElse(null);
                    if (mostOverlapping == null || mostOverlapping.value.getOverlapArea(currentLZ)==0) {
                        logger.debug("no overlapping objects at plane : {}", zf);
                        break;
                    }
                    currentL = mostOverlapping.key;
                    toMerge.add(currentL);
                    nextZ = Math.min(zU, currentL.getBounds().zMax()+1);
                    logger.debug("L={}z{} U={}z{} curr={}z{}", lower, zL, upper, zU, currentL, nextZ);
                }
                if (currentL.equals(upper)) { // there is a path from L to U
                    allObjectsToMerge.addAll(toMerge);
                } else {
                    Utils.displayTemporaryMessage("Some objects could not be merged in Z", 5000);
                    logger.debug("no path from {} to {}", lower, upper);
                }
            }
        }
        return mergeObjects(db, allObjectsToMerge, factory, editor, relabel);
    }

    /**
     *
     * @param list
     * @return previous object if all objects from list have same previous object (or no previous object)
     */
    private static List<SegmentedObject> getPreviousObjects(List<SegmentedObject> list, boolean allowMerge) {
        if (list.isEmpty()) return null;
        List<SegmentedObject> prev = null;
        for (SegmentedObject o : list) {
            List<SegmentedObject> l = getPrevious(o).collect(Collectors.toList());
            if (l.isEmpty()) continue;
            if (prev==null) prev = l;
            else {
                if (allowMerge) prev.addAll(l);
                else if (!l.equals(prev)) return null;
            }
        }
        if (prev!=null) prev = Utils.removeDuplicates(prev, false);
        return prev;
    }
    private static List<SegmentedObject> getNextObjects(List<SegmentedObject> list, boolean allowSplit) {
        if (list.isEmpty()) return null;
        List<SegmentedObject> next = null;
        for (SegmentedObject o : list) {
            List<SegmentedObject> l = getNext(o).collect(Collectors.toList());
            if (l.isEmpty()) continue;
            if (next==null) next = l;
            else {
                if (allowSplit) next.addAll(l);
                else if (!l.equals(next)) return null;
            }
        }
        if (next!=null) next = Utils.removeDuplicates(next, false);
        return next;
    }
}
