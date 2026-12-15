package bacmman.data_structure;

import bacmman.data_structure.dao.ObjectDAO;
import bacmman.image.Image;
import bacmman.plugins.ObjectSplitter;
import bacmman.utils.Utils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

public class SegmentedObjectFactory {
    private final int editableObjectClassIdx;
    Set<SegmentedObject> toDelete;
    SegmentedObjectFactory(int editableObjectClassIdx) {
        if (editableObjectClassIdx<-1) throw new IllegalArgumentException("Invalid Editable object class idx");
        this.editableObjectClassIdx=editableObjectClassIdx;
    }
    SegmentedObjectFactory(int editableObjectClassIdx, Set<SegmentedObject> toDelete) {
        this(editableObjectClassIdx);
        this.toDelete = toDelete;
    }
    public int getEditableObjectClassIdx() {
        return editableObjectClassIdx;
    }
    public Set<SegmentedObject> getToDelete() {return toDelete;}
    public SegmentedObject duplicate(SegmentedObject o, int targetFrame, int targetObjectClass, boolean generateNewId, boolean duplicateRegion, boolean duplicateImages, boolean removeParentAndTrackAttributes) {
        SegmentedObject res = o.duplicate(targetFrame, targetObjectClass, generateNewId, duplicateRegion, duplicateImages);
        if (removeParentAndTrackAttributes) {
            res.parent = null;
            res.next = null;
            res.previous = null;
            res.trackHead = null;
        }
        return res;
    }

    public <ID> SegmentedObject duplicate(SegmentedObject o, ObjectDAO<ID> targetDAO, int targetObjectClass, boolean duplicateRegion, boolean duplicateImages, boolean duplicateAttributes, boolean duplicateMeasurements) {
        SegmentedObject res = o.duplicate(targetDAO, null, duplicateRegion, duplicateImages, duplicateAttributes, duplicateMeasurements);
        res.structureIdx = targetObjectClass;
        return res;
    }

    public List<SegmentedObject> setChildObjects(SegmentedObject parent, RegionPopulation regions) {
        return parent.setChildrenObjects(regions, editableObjectClassIdx, true);
    }
    public List<SegmentedObject> setChildObjects(SegmentedObject parent, RegionPopulation regions, boolean relabel) {
        return parent.setChildrenObjects(regions, editableObjectClassIdx, relabel);
    }
    public List<SegmentedObject> getChildren(SegmentedObject parent) {
        return parent.getDirectChildren(editableObjectClassIdx);
    }
    public void setChildren(SegmentedObject parent, List<SegmentedObject> children) {
        synchronized (parent) {parent.setChildren(children, editableObjectClassIdx);}
    }
    public void relabelChildren(SegmentedObject parent) {
        synchronized (parent) {parent.relabelChildren(editableObjectClassIdx);}
    }
    public void relabelChildren(SegmentedObject parent, Collection<SegmentedObject> modifiedObjectsStore) {
        synchronized (parent) {parent.relabelChildren(editableObjectClassIdx, modifiedObjectsStore);}
    }

    /**
     * Relabels the parent's current children while treating the indices in {@code reservedIdx} as already taken.
     * The children list is first sorted in place by idx, so that relabelling proceeds in ascending index order.
     * This is needed when the parent's in-memory children are only a <i>subset</i> of its real children (e.g. a
     * manual post-filter running on a selection): the siblings absent from the subset remain in the DAO with their
     * current index, so relabelling the subset to 0..k-1 blindly would make two direct children share the same
     * idx. Children whose index changes are added to {@code modifiedObjectsStore} (if non null) so that they get
     * stored.
     * @param reservedIdx indices occupied by siblings not present in the parent's current children list
     * @param compact if true, relabel the children to consecutive indices starting at 0 (skipping the reserved
     * indices); if false, keep each child's index unless it is reserved or already used by an earlier child, in
     * which case it is assigned the smallest non-negative index not taken by a reserved index, an already-visited
     * child or an unvisited child (i.e. objects that do not collide keep their idx)
     */
    public void relabelChildrenAvoidingReserved(SegmentedObject parent, Set<Integer> reservedIdx, boolean compact, Collection<SegmentedObject> modifiedObjectsStore) {
        synchronized (parent) {
            List<SegmentedObject> children = parent.getDirectChildren(editableObjectClassIdx);
            if (children == null) return;
            children.sort(Comparator.comparingInt(SegmentedObject::getIdx));
            Set<Integer> used = new HashSet<>(reservedIdx);
            if (compact) {
                int next = 0;
                for (SegmentedObject c : children) {
                    while (used.contains(next)) ++next;
                    if (c.getIdx() != next) {
                        setIdx(c, next);
                        if (modifiedObjectsStore != null) modifiedObjectsStore.add(c);
                    }
                    used.add(next);
                    ++next;
                }
            } else {
                for (int i = 0; i < children.size(); ++i) {
                    SegmentedObject c = children.get(i);
                    // collides if its idx is reserved, used by an earlier child, or still held by a later (unvisited) child
                    boolean collides = used.contains(c.getIdx());
                    for (int j = i + 1; !collides && j < children.size(); ++j) collides = children.get(j).getIdx() == c.getIdx();
                    if (collides) {
                        int candidate = 0;
                        while (true) {
                            boolean taken = used.contains(candidate);
                            if (!taken) {
                                for (int j = i + 1; j < children.size(); ++j) {
                                    if (children.get(j).getIdx() == candidate) {taken = true; break;}
                                }
                            }
                            if (!taken) break;
                            ++candidate;
                        }
                        setIdx(c, candidate);
                        if (modifiedObjectsStore != null) modifiedObjectsStore.add(c);
                        used.add(candidate);
                    } else {
                        used.add(c.getIdx()); // keep its idx: it is taken for the following children
                    }
                }
            }
        }
    }

    /**
     * Returns a fresh object index for a new direct child of {@code parent} in object class {@code structureIdx}:
     * one greater than the maximum index among the parent's current children (0 if it has none). Centralizes index
     * allocation so that every creation path yields a unique idx among siblings (the idx invariant relied on by
     * region labels, {@code ObjectBoxDAO} sibling relabelling and insertion-point computations).
     */
    public int allocateIdx(SegmentedObject parent, int structureIdx) {
        synchronized (parent) {
            List<SegmentedObject> children = parent.getDirectChildren(structureIdx);
            if (children == null) return 0;
            int max = -1;
            for (SegmentedObject c : children) if (c.getIdx() > max) max = c.getIdx();
            return max + 1;
        }
    }

    /**
     * Indices currently held by {@code siblings} that are <b>not</b> part of {@code selected}. Needed when a
     * relabelling only concerns a subset of a parent's children (e.g. a manual post-filter running on a
     * selection): the absent siblings stay in the DAO with their current index, so the subset must be relabelled
     * without reusing them (see {@link #relabelChildrenAvoidingReserved}). Extracted from the GUI manual
     * post-filter so that this index-reservation logic can be unit tested without the GUI.
     */
    public static Set<Integer> reservedIdxOfUnselectedChildren(Collection<SegmentedObject> siblings, Collection<SegmentedObject> selected) {
        Set<SegmentedObject> selectedSet = new HashSet<>(selected);
        return siblings.stream().filter(o -> !selectedSet.contains(o)).map(SegmentedObject::getIdx).collect(Collectors.toSet());
    }

    public void reassignDuplicateIndices(Collection<SegmentedObject> createdObjects) {
        if (createdObjects.isEmpty()) return;
        Utils.objectsAllHaveSameProperty(createdObjects, SegmentedObject::getStructureIdx);
        if (createdObjects.iterator().next().getStructureIdx() != getEditableObjectClassIdx()) throw new IllegalArgumentException("Objects are not from editable object class idx");
        SegmentedObjectUtils.splitByParent(createdObjects).forEach((p, l) -> {
            List<Integer> allIdxs = p.getChildren(getEditableObjectClassIdx()).filter(o -> !l.contains(o)).map(SegmentedObject::getIdx).sorted().collect(Collectors.toList());
            l.forEach(newObject -> {
                if (Collections.binarySearch(allIdxs, newObject.getIdx())>=0) { // idx is already taken -> get the first unused label
                    setIdx(newObject, firstUnusedIdx(allIdxs));
                }
                // keep the taken-indices list up to date (sorted) so that a later new object sharing this idx gets reassigned too
                allIdxs.add(newObject.getIdx());
                Collections.sort(allIdxs);
            });
        });
    }

    /**
     * Smallest non-negative integer absent from the (sorted) list of used indices, or {@code max+1} if there is no
     * gap. Replaces the former inline gap-filling loop which failed to reassign anything when the only used index
     * was 0 and a colliding object also carried idx 0 (a single-element sibling list never entered the loop).
     */
    static int firstUnusedIdx(List<Integer> sortedUsedIdxs) {
        int candidate = 0;
        for (int used : sortedUsedIdxs) {
            if (used == candidate) ++candidate;
            else if (used > candidate) return candidate; // gap found
            // used < candidate: already passed, keep going
        }
        return candidate;
    }

    public void setRegion(SegmentedObject object, Region newRegion) {
        if (object.getStructureIdx()!=editableObjectClassIdx) throw new IllegalArgumentException("Object is not editable");
        object.setRegion(newRegion);
    }
    public void setIdx(SegmentedObject object, int idx) {
        if (object.getStructureIdx()!=editableObjectClassIdx) throw new IllegalArgumentException("Object is not editable");
        object.setIdx(idx);
    }
    public SegmentedObject splitInTwo(Image input, SegmentedObject object, ObjectSplitter splitter, Collection<SegmentedObject> modifiedObjects) {
        return object.splitInTwo(input, splitter, modifiedObjects);
    }

    /**
     *
     * @param pop
     * @param modifiedObjects
     * @return new objects excluding current object
     */
    public List<SegmentedObject> split(SegmentedObject object, RegionPopulation pop, Collection<SegmentedObject> modifiedObjects) {
        if (!object.getBounds().sameDimensions(pop.getImageProperties())) throw new IllegalArgumentException("Population must have same bounds as object");
        return object.split(pop, modifiedObjects);
    }

    public synchronized void removeFromParent(SegmentedObject... objects) {
        for (SegmentedObject o : objects) {
            if (o.getStructureIdx() != editableObjectClassIdx) throw new IllegalArgumentException("Object is not editable");
            o.getParent().getDirectChildren(editableObjectClassIdx).remove(o);
        }
    }
    public void addToParent(SegmentedObject parent, boolean relabelChildren, SegmentedObject... objects) {
        if (!parent.getExperimentStructure().isDirectChildOf(parent.getStructureIdx(), editableObjectClassIdx)) throw new IllegalArgumentException("parent is not direct parent of editableObjectClassIdx");
        synchronized (parent) {
            for (SegmentedObject o : objects) {
                if (o.getStructureIdx() != editableObjectClassIdx) throw new IllegalArgumentException("Object is not editable");
                o.setParent(parent);
                List<SegmentedObject> children = parent.getDirectChildren(editableObjectClassIdx);
                if (children == null || !(children instanceof ArrayList)) { // the DAO may return null or an immutable list -> replace it by a mutable copy
                    children = children==null ? new ArrayList<>() : new ArrayList<>(children);
                    parent.setChildren(children, editableObjectClassIdx);
                }
                children.add(o);
            }
            if (relabelChildren && objects.length > 0) {
                relabelChildren(parent);
            }
        }
    }

    public static int[] getUnusedIndexAndInsertionPoint(List<SegmentedObject> objects) {
        if (objects.isEmpty()) return new int[]{0, 0};
        Collections.sort(objects);
        if (objects.get(0).getIdx()>0) return new int[]{0, 0};
        else if (objects.size()==1){
            return new int[]{objects.get(0).getIdx()+1, -1};
        }  else {
            for (int i = 1; i<objects.size(); ++i) {
                if (objects.get(i).getIdx()>objects.get(i-1).getIdx()+1) {
                    return new int[]{objects.get(i-1).getIdx()+1, i};
                }
            }
            return new int[]{objects.get(objects.size()-1).getIdx()+1, -1};
        }
    }
}
