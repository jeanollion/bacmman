/*
 * Copyright (C) 2024 Jean Ollion
 *
 * This File is part of BACMMAN
 *
 * BACMMAN is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * BACMMAN is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with BACMMAN.  If not, see <http://www.gnu.org/licenses/>.
 */
package bacmman.data_structure;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.Structure;
import bacmman.data_structure.dao.MemoryMasterDAO;
import bacmman.data_structure.dao.ObjectDAO;
import bacmman.data_structure.dao.UUID;
import bacmman.image.BlankMask;
import bacmman.plugins.plugins.processing_pipeline.Duplicate;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Reproducers for sibling-index ("idx") collisions, i.e. several direct children of the same parent
 * sharing the same {@link SegmentedObject#getIdx()}. The idx invariant (unique among direct siblings of a
 * given structure) is relied upon by region labels ({@code setIdx} sets {@code region.setLabel(idx+1)}),
 * by {@code ObjectBoxDAO} sibling relabelling and by insertion-point computations.
 *
 * <p>Three distinct sources of collapse are covered:</p>
 * <ul>
 *   <li>{@link SegmentedObjectFactory#reassignDuplicateIndices} failing to reassign in the
 *       "parent has a single sibling at idx 0" edge case;</li>
 *   <li>{@code Duplicate.setParents} (GUI "Duplicate Objects to...") keeping the source idx and wiping the
 *       parent's existing children when the source class is the target class' parent;</li>
 *   <li>the manual track post-filter path relabelling a parent's children against a *subset* of its children,
 *       so the new indices collide with unselected siblings still held in the DAO.</li>
 * </ul>
 */
public class SegmentedObjectIdxCollisionTest {

    private Experiment xp;
    private ObjectDAO dao;

    @Before
    public void setUp() {
        xp = new Experiment("test", new Structure("cells"));
        xp.createPosition("p");
        MemoryMasterDAO<String, ?> mDAO = new MemoryMasterDAO<>(new SegmentedObjectAccessor(), UUID.generator());
        mDAO.setExperiment(xp, true);
        dao = mDAO.getDao("p");
    }

    private SegmentedObject root(int frame) {
        SegmentedObject r = new SegmentedObject(frame, new BlankMask(1000, 20, 1), dao);
        r.setChildren(new ArrayList<>(), 0);
        return r;
    }

    /** child o of parent p in object class {@code oc} with explicit idx. */
    private SegmentedObject child(SegmentedObject p, int frame, int oc, int idx) {
        SegmentedObject o = new SegmentedObject(frame, oc, idx, new Region(new BlankMask(10, 10, 1), idx + 1, true), p);
        return o;
    }

    private static Set<Integer> idxOf(SegmentedObject... objects) {
        return Stream.of(objects).map(SegmentedObject::getIdx).collect(Collectors.toSet());
    }

    // --------------------------------------------------------------------
    // Bug A: reassignDuplicateIndices does not reassign when the parent has a
    // single other sibling whose idx is 0 and the new object also has idx 0.
    // --------------------------------------------------------------------
    @Test
    public void testReassignDuplicateIndices_singleSiblingAtZero() {
        SegmentedObjectFactory factory = new SegmentedObjectFactory(0);
        SegmentedObject parent = root(0);
        SegmentedObject sibling = child(parent, 0, 0, 0);          // existing child, idx 0
        parent.setChildren(new ArrayList<>(Arrays.asList(sibling)), 0);

        SegmentedObject newObject = child(parent, 0, 0, 0);        // new object, colliding idx 0 (not yet a child)
        factory.reassignDuplicateIndices(Arrays.asList(newObject));

        // the new object must not keep the taken idx 0
        assertEquals("reassignDuplicateIndices must give a free index when the parent's only sibling is at idx 0",
                1, newObject.getIdx());
        assertEquals("indices must be unique among siblings", 2, idxOf(sibling, newObject).size());
    }

    // --------------------------------------------------------------------
    // Bug B: Duplicate.setParents case "sourceObjectClassIdx == parentObjectClassIdx".
    // The duplicate keeps the source idx and the parent's existing children are wiped in memory
    // while they remain in the DAO -> the duplicate collides with an existing child.
    // --------------------------------------------------------------------
    @Test
    public void testDuplicateSetParents_sourceIsParentOfTarget() {
        // two-level structure: microChannel (0) -> bacteries (1)
        Experiment xp2 = new Experiment("test2", new Structure("microChannel"), new Structure("bacteries", 0, -1));
        xp2.createPosition("p2");
        MemoryMasterDAO<String, ?> mDAO2 = new MemoryMasterDAO<>(new SegmentedObjectAccessor(), UUID.generator());
        mDAO2.setExperiment(xp2, true);
        ObjectDAO dao2 = mDAO2.getDao("p2");

        SegmentedObject rootObj = new SegmentedObject(0, new BlankMask(1000, 20, 1), dao2);
        rootObj.setChildren(new ArrayList<>(), 0);
        SegmentedObject mc = new SegmentedObject(0, 0, 0, new Region(new BlankMask(10, 10, 1), 1, true), rootObj); // microChannel, idx 0
        rootObj.setChildren(new ArrayList<>(Arrays.asList(mc)), 0);

        // the microChannel already has two bacteries children, idx 0 and 1
        SegmentedObject cell0 = child(mc, 0, 1, 0);
        SegmentedObject cell1 = child(mc, 0, 1, 1);
        mc.setChildren(new ArrayList<>(Arrays.asList(cell0, cell1)), 1);

        // duplicate the microChannel into the bacteries class: keeps mc's idx (0) and mc's parent
        SegmentedObject dup = mc.duplicate(mc.getFrame(), 1, true, false, false);
        Map<SegmentedObject, SegmentedObject> sourceMapDup = new HashMap<>();
        sourceMapDup.put(mc, dup);
        Map<SegmentedObject, SegmentedObject> sourceMapParent = new HashMap<>();
        sourceMapParent.put(mc, mc); // identity: source class == target's parent class

        SegmentedObjectFactory factory = new SegmentedObjectFactory(1); // editable class = bacteries
        Duplicate.setParents(sourceMapDup, sourceMapParent, 0, 0, true, factory);

        // the duplicate must not collide with the pre-existing bacteries (idx 0 and 1)
        assertEquals("duplicated object index must be unique among the parent's existing children",
                3, idxOf(cell0, cell1, dup).size());
        // and the pre-existing children must not have been wiped
        assertEquals("setParents must not drop the parent's existing children", 3, mc.getChildren(1).count());
    }

    // --------------------------------------------------------------------
    // Bug C + fix: manual track post-filter relabels a parent's children against a subset.
    // Mirrors ManualEdition.applyTrackPostFilters: the parent's in-memory children are replaced by the
    // selected subset, the filter relabels that subset to 0..k-1, which collides with the unselected
    // siblings that keep their indices in the DAO. The fix relabels the subset reserving those indices.
    // --------------------------------------------------------------------
    @Test
    public void testManualFilterSubsetRelabel_avoidsCollisionWithUnselectedSiblings() {
        SegmentedObjectFactory factory = new SegmentedObjectFactory(0);
        SegmentedObject parent = root(0);
        // two tracks sharing the same parent: a0,a1 and a2,a3
        SegmentedObject a0 = child(parent, 0, 0, 0);
        SegmentedObject a1 = child(parent, 0, 0, 1);
        SegmentedObject a2 = child(parent, 0, 0, 2);
        SegmentedObject a3 = child(parent, 0, 0, 3);
        parent.setChildren(new ArrayList<>(Arrays.asList(a0, a1, a2, a3)), 0);

        // select the *second* track: applyTrackPostFilters keeps only {a2,a3} as the parent's children
        // (a0,a1 are dropped from memory but remain in the DAO with idx 0,1) and the filter relabels the subset
        parent.setChildren(new ArrayList<>(Arrays.asList(a2, a3)), 0);
        factory.relabelChildren(parent); // a2->0, a3->1  (naive relabel) -> collides with unselected a0(0), a1(1)
        assertEquals("the naive subset relabel collides with the unselected siblings (this is the bug)",
                2, idxOf(a0, a1, a2, a3).size());

        // the fix (added to applyTrackPostFilters): relabel the subset while reserving the unselected siblings' indices
        Set<Integer> reservedIdx = idxOf(a0, a1); // {0,1} still held in the DAO
        Set<SegmentedObject> modified = new HashSet<>();
        factory.relabelChildrenAvoidingReserved(parent, reservedIdx, true, modified);

        assertTrue("after the subset-aware relabel, siblings must keep unique indices; got "
                + Arrays.asList(a0.getIdx(), a1.getIdx(), a2.getIdx(), a3.getIdx()),
                4 == idxOf(a0, a1, a2, a3).size());
        assertEquals("reindexed children must be reported for storing", 2, modified.size());
    }

    // --------------------------------------------------------------------
    // Bug B (case B): Duplicate.setParents in append mode onto a parent that has no sibling yet in the
    // target object class. The duplicate used to keep the source idx; it must get the canonical 0..k-1.
    // --------------------------------------------------------------------
    @Test
    public void testDuplicateSetParents_appendToEmptyParent_assignsCanonicalIndices() {
        // two-level structure: channel (0) -> cell (1); the duplicate is appended (append mode) under a channel
        Experiment xp3 = new Experiment("test3", new Structure("channel"), new Structure("cell", 0, -1));
        xp3.createPosition("p3");
        MemoryMasterDAO<String, ?> mDAO3 = new MemoryMasterDAO<>(new SegmentedObjectAccessor(), UUID.generator());
        mDAO3.setExperiment(xp3, true);
        ObjectDAO dao3 = mDAO3.getDao("p3");

        SegmentedObject rootObj = new SegmentedObject(0, new BlankMask(1000, 20, 1), dao3);
        rootObj.setChildren(new ArrayList<>(), 0);
        SegmentedObject channel = new SegmentedObject(0, 0, 0, new Region(new BlankMask(10, 10, 1), 1, true), rootObj); // class 0
        rootObj.setChildren(new ArrayList<>(Arrays.asList(channel)), 0);
        channel.setChildren(new ArrayList<>(), 1); // channel has no cell child yet

        // the duplicate carries a "source" idx (4) that must not be kept when appended to a childless parent
        SegmentedObject dup = new SegmentedObject(0, 1, 4, new Region(new BlankMask(10, 10, 1), 5, true), channel);
        Map<SegmentedObject, SegmentedObject> sourceMapDup = new HashMap<>();
        sourceMapDup.put(dup, dup);         // the key only locates the target parent through sourceMapParent
        Map<SegmentedObject, SegmentedObject> sourceMapParent = new HashMap<>();
        sourceMapParent.put(dup, channel);  // append the duplicate under channel

        SegmentedObjectFactory factory = new SegmentedObjectFactory(1); // editable class = cell
        Duplicate.setParents(sourceMapDup, sourceMapParent, 0, 1, true, factory); // parentOC=0 != sourceOC=1 -> case B

        assertEquals("appending to a parent without siblings must assign the canonical idx 0, not keep the source idx",
                0, dup.getIdx());
        assertEquals("the duplicate must be attached to the parent", 1, channel.getChildren(1).count());
    }

    // --------------------------------------------------------------------
    // reassignDuplicateIndices: two *new* objects sharing an idx that is free among the existing siblings must
    // not both keep it (the taken-indices list must be kept up to date as new objects are processed).
    // --------------------------------------------------------------------
    @Test
    public void testReassignDuplicateIndices_twoNewObjectsSharingIdx() {
        SegmentedObjectFactory factory = new SegmentedObjectFactory(0);
        SegmentedObject parent = root(0);
        SegmentedObject sibling = child(parent, 0, 0, 0);          // existing child, idx 0
        parent.setChildren(new ArrayList<>(Arrays.asList(sibling)), 0);

        SegmentedObject newObject1 = child(parent, 0, 0, 5);       // two new objects sharing the same, otherwise free, idx
        SegmentedObject newObject2 = child(parent, 0, 0, 5);
        factory.reassignDuplicateIndices(Arrays.asList(newObject1, newObject2));

        assertEquals("indices must be unique among siblings when two new objects share an idx",
                3, idxOf(sibling, newObject1, newObject2).size());
    }

    // --------------------------------------------------------------------
    // relabelChildrenAvoidingReserved, compact=false: children that do not collide keep their idx, even when
    // the children list is not sorted by idx; only colliding children are reassigned.
    // --------------------------------------------------------------------
    @Test
    public void testRelabelChildrenAvoidingReserved_compactFalse_keepsNonCollidingIndices() {
        SegmentedObjectFactory factory = new SegmentedObjectFactory(0);
        SegmentedObject parent = root(0);
        SegmentedObject c6 = child(parent, 0, 0, 6);
        SegmentedObject c3 = child(parent, 0, 0, 3);
        parent.setChildren(new ArrayList<>(Arrays.asList(c6, c3)), 0); // list order deliberately not sorted by idx

        Set<SegmentedObject> modified = new HashSet<>();
        factory.relabelChildrenAvoidingReserved(parent, new HashSet<>(Arrays.asList(0, 1, 2, 4)), false, modified);

        assertEquals("non colliding children must keep their idx even if the list order is not sorted",
                6, c6.getIdx());
        assertEquals("non colliding children must keep their idx even if the list order is not sorted",
                3, c3.getIdx());
        assertTrue("nothing must be reported as modified when no child collides", modified.isEmpty());
    }

    @Test
    public void testRelabelChildrenAvoidingReserved_compactFalse_reassignsOnlyCollidingChild() {
        SegmentedObjectFactory factory = new SegmentedObjectFactory(0);
        SegmentedObject parent = root(0);
        SegmentedObject c1 = child(parent, 0, 0, 1);
        SegmentedObject c5 = child(parent, 0, 0, 5);
        parent.setChildren(new ArrayList<>(Arrays.asList(c1, c5)), 0);

        Set<SegmentedObject> modified = new HashSet<>();
        factory.relabelChildrenAvoidingReserved(parent, new HashSet<>(Collections.singletonList(1)), false, modified); // idx 1 reserved

        assertEquals("the child colliding with a reserved idx must be reassigned", 0, c1.getIdx());
        assertEquals("the non colliding child must keep its idx", 5, c5.getIdx());
        assertEquals("only the reindexed child must be reported", 1, modified.size());
        assertTrue("the reported child must be the reindexed one", modified.contains(c1));
    }

    @Test
    public void testRelabelChildrenAvoidingReserved_compactTrue_assignsConsecutiveIndicesInIdxOrder() {
        SegmentedObjectFactory factory = new SegmentedObjectFactory(0);
        SegmentedObject parent = root(0);
        SegmentedObject c3 = child(parent, 0, 0, 3);
        SegmentedObject c2 = child(parent, 0, 0, 2);
        parent.setChildren(new ArrayList<>(Arrays.asList(c3, c2)), 0); // list order deliberately not sorted by idx

        Set<SegmentedObject> modified = new HashSet<>();
        factory.relabelChildrenAvoidingReserved(parent, new HashSet<Integer>(), true, modified);

        assertEquals("compact mode must relabel in ascending idx order: the idx-2 child gets 0", 0, c2.getIdx());
        assertEquals("compact mode must relabel in ascending idx order: the idx-3 child gets 1", 1, c3.getIdx());
        assertEquals("both children must be reported as modified", 2, modified.size());
    }

    // --------------------------------------------------------------------
    // Duplicate.setParents same-class branch, overwrite mode (append=false): the duplicate takes idx 0 and
    // replaces the parent's children list (the pre-existing children are dropped on purpose).
    // --------------------------------------------------------------------
    @Test
    public void testDuplicateSetParents_sameClassOverwrite_replacesChildrenWithDuplicate() {
        // same setup as testDuplicateSetParents_sourceIsParentOfTarget: microChannel (0) -> bacteries (1)
        Experiment xp5 = new Experiment("test5", new Structure("microChannel"), new Structure("bacteries", 0, -1));
        xp5.createPosition("p5");
        MemoryMasterDAO<String, ?> mDAO5 = new MemoryMasterDAO<>(new SegmentedObjectAccessor(), UUID.generator());
        mDAO5.setExperiment(xp5, true);
        ObjectDAO dao5 = mDAO5.getDao("p5");

        SegmentedObject rootObj = new SegmentedObject(0, new BlankMask(1000, 20, 1), dao5);
        rootObj.setChildren(new ArrayList<>(), 0);
        SegmentedObject mc = new SegmentedObject(0, 0, 0, new Region(new BlankMask(10, 10, 1), 1, true), rootObj); // microChannel, idx 0
        rootObj.setChildren(new ArrayList<>(Arrays.asList(mc)), 0);

        // the microChannel already has two bacteries children, idx 0 and 1
        SegmentedObject cell0 = child(mc, 0, 1, 0);
        SegmentedObject cell1 = child(mc, 0, 1, 1);
        mc.setChildren(new ArrayList<>(Arrays.asList(cell0, cell1)), 1);

        SegmentedObject dup = mc.duplicate(mc.getFrame(), 1, true, false, false);
        Map<SegmentedObject, SegmentedObject> sourceMapDup = new HashMap<>();
        sourceMapDup.put(mc, dup);
        Map<SegmentedObject, SegmentedObject> sourceMapParent = new HashMap<>();
        sourceMapParent.put(mc, mc); // identity: source class == target's parent class

        SegmentedObjectFactory factory = new SegmentedObjectFactory(1); // editable class = bacteries
        Duplicate.setParents(sourceMapDup, sourceMapParent, 0, 0, false, factory); // append=false -> overwrite mode

        assertEquals("in overwrite mode the parent's children must be replaced by the duplicate",
                1, mc.getChildren(1).count());
        assertTrue("the only child must be the duplicate", mc.getChildren(1).anyMatch(dup::equals));
        assertEquals("the duplicate must take idx 0 in overwrite mode", 0, dup.getIdx());
    }

    // --------------------------------------------------------------------
    // Duplicate.setParents same-class branch, append mode, onto a parent whose children list for the target
    // object class was never set: the DAO (MemoryObjectDAO) returns null, so addToParent must not throw and
    // the duplicate must be attached with idx 0.
    // --------------------------------------------------------------------
    @Test
    public void testDuplicateSetParents_sameClassAppend_parentWithUnsetChildrenList() {
        // same setup as testDuplicateSetParents_sourceIsParentOfTarget, but mc.setChildren(..., 1) is NOT called
        Experiment xp6 = new Experiment("test6", new Structure("microChannel"), new Structure("bacteries", 0, -1));
        xp6.createPosition("p6");
        MemoryMasterDAO<String, ?> mDAO6 = new MemoryMasterDAO<>(new SegmentedObjectAccessor(), UUID.generator());
        mDAO6.setExperiment(xp6, true);
        ObjectDAO dao6 = mDAO6.getDao("p6");

        SegmentedObject rootObj = new SegmentedObject(0, new BlankMask(1000, 20, 1), dao6);
        rootObj.setChildren(new ArrayList<>(), 0);
        SegmentedObject mc = new SegmentedObject(0, 0, 0, new Region(new BlankMask(10, 10, 1), 1, true), rootObj); // microChannel, idx 0
        rootObj.setChildren(new ArrayList<>(Arrays.asList(mc)), 0);
        // NB: mc.setChildren(..., 1) is deliberately not called -> the bacteries children list is unset (DAO returns null)

        SegmentedObject dup = mc.duplicate(mc.getFrame(), 1, true, false, false);
        Map<SegmentedObject, SegmentedObject> sourceMapDup = new HashMap<>();
        sourceMapDup.put(mc, dup);
        Map<SegmentedObject, SegmentedObject> sourceMapParent = new HashMap<>();
        sourceMapParent.put(mc, mc); // identity: source class == target's parent class

        SegmentedObjectFactory factory = new SegmentedObjectFactory(1); // editable class = bacteries
        Duplicate.setParents(sourceMapDup, sourceMapParent, 0, 0, true, factory); // append=true, same-class branch

        assertEquals("the duplicate must be attached with idx 0 when the parent has no children list yet",
                0, dup.getIdx());
        assertEquals("the duplicate must be attached to the parent", 1, mc.getChildren(1).count());
        assertTrue("the attached child must be the duplicate", mc.getChildren(1).anyMatch(dup::equals));
    }

    // --------------------------------------------------------------------
    // Fix support: SegmentedObjectFactory.reservedIdxOfUnselectedChildren, extracted from
    // ManualEdition.applyTrackPostFilters so the index-reservation logic is unit testable without the GUI.
    // --------------------------------------------------------------------
    @Test
    public void testReservedIdxOfUnselectedChildren() {
        SegmentedObject parent = root(0);
        SegmentedObject a0 = child(parent, 0, 0, 0);
        SegmentedObject a1 = child(parent, 0, 0, 1);
        SegmentedObject a2 = child(parent, 0, 0, 2);
        List<SegmentedObject> siblings = Arrays.asList(a0, a1, a2);
        List<SegmentedObject> selected = Arrays.asList(a0, a2); // a1 is left out of the selection
        Set<Integer> reserved = SegmentedObjectFactory.reservedIdxOfUnselectedChildren(siblings, selected);
        assertEquals("the unselected sibling's index must be reserved", 1, reserved.size());
        assertTrue("the reserved index must be a1's idx", reserved.contains(1));
    }

    // --------------------------------------------------------------------
    // Barcode ("index tree") preservation in the Duplicate processing pipeline, same-parent case.
    // The pipeline copies objects from one object class into another object class that shares the
    // same parent (e.g. cells under a channel duplicated as bacteria under the same channel).
    // This mirrors Duplicate.segmentOnly (getSourceMapParents -> duplicate -> setParents, overwrite
    // mode / append=false) and pins the contract that each duplicate keeps the source idx and the
    // source parent, hence the very same index tree. Source indices are deliberately non-contiguous
    // (2 and 5) so that any re-indexing regression would be caught. This path is untouched by the
    // idx-collision fixes above: the test documents the guarantee rather than reproducing a bug, so
    // it passes both before and after those fixes.
    // --------------------------------------------------------------------
    @Test
    public void testDuplicatePipeline_sameParent_preservesIndexTree() {
        // three-level structure: channel (0) -> cell (1) and bacteria (2), both direct children of channel
        Experiment xp4 = new Experiment("test4", new Structure("channel"), new Structure("cell", 0, -1), new Structure("bacteria", 0, -1));
        xp4.createPosition("p4");
        MemoryMasterDAO<String, ?> mDAO4 = new MemoryMasterDAO<>(new SegmentedObjectAccessor(), UUID.generator());
        mDAO4.setExperiment(xp4, true);
        ObjectDAO dao4 = mDAO4.getDao("p4");

        SegmentedObject rootObj = new SegmentedObject(0, new BlankMask(1000, 20, 1), dao4);
        rootObj.setChildren(new ArrayList<>(), 0);
        SegmentedObject channel = new SegmentedObject(0, 0, 0, new Region(new BlankMask(10, 10, 1), 1, true), rootObj); // channel, class 0, idx 0
        rootObj.setChildren(new ArrayList<>(Arrays.asList(channel)), 0);

        // the channel holds two cells (class 1) with non-contiguous indices 2 and 5
        SegmentedObject cell0 = child(channel, 0, 1, 2);
        SegmentedObject cell1 = child(channel, 0, 1, 5);
        channel.setChildren(new ArrayList<>(Arrays.asList(cell0, cell1)), 1);

        SegmentedObjectFactory factory = new SegmentedObjectFactory(2); // editable class = bacteria (target)

        // mirror Duplicate.segmentOnly: duplicate the cells into the bacteria class under the same parent
        Map<SegmentedObject, SegmentedObject> sourceMapParent = Duplicate.getSourceMapParents(Stream.of(channel), 0, 1);
        Map<SegmentedObject, SegmentedObject> sourceMapDup = Duplicate.duplicate(sourceMapParent.keySet().stream(), 2, factory, null);
        Duplicate.setParents(sourceMapDup, sourceMapParent, 0, 1, false, factory); // append=false -> overwrite mode

        assertEquals("two duplicates must be produced", 2, sourceMapDup.size());
        SegmentedObject dup0 = sourceMapDup.get(cell0);
        SegmentedObject dup1 = sourceMapDup.get(cell1);

        // the duplicate keeps the source idx ...
        assertEquals("duplicate must keep the source idx", cell0.getIdx(), dup0.getIdx());
        assertEquals("duplicate must keep the source idx", cell1.getIdx(), dup1.getIdx());
        // ... is attached to the same parent ...
        assertEquals("duplicate must be attached to the same parent", channel, dup0.getParent());
        assertEquals("duplicate must be attached to the same parent", channel, dup1.getParent());
        // ... and is stored as a child of the channel in the target class
        assertEquals("the duplicates must be stored as children of the channel in the target class", 2, channel.getChildren(2).count());
        // ... therefore it has the very same index tree (barcode) as its source
        assertTrue("duplicate barcode must equal the source barcode; got "
                + Arrays.toString(SegmentedObjectUtils.getIndexTree(dup0)) + " vs "
                + Arrays.toString(SegmentedObjectUtils.getIndexTree(cell0)),
                Arrays.equals(SegmentedObjectUtils.getIndexTree(cell0), SegmentedObjectUtils.getIndexTree(dup0)));
        assertTrue("duplicate barcode must equal the source barcode; got "
                + Arrays.toString(SegmentedObjectUtils.getIndexTree(dup1)) + " vs "
                + Arrays.toString(SegmentedObjectUtils.getIndexTree(cell1)),
                Arrays.equals(SegmentedObjectUtils.getIndexTree(cell1), SegmentedObjectUtils.getIndexTree(dup1)));
    }
}