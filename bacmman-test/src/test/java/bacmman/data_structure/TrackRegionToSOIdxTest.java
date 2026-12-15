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
import bacmman.processing.track_post_processing.Track;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;

/**
 * Regression test for index allocation in {@code Track.regionToSO}: when a track object is split into several
 * regions, the newly created sibling objects must receive indices that do not collide with the parent's
 * existing children. The fix routes the allocation through {@link SegmentedObjectFactory#allocateIdx}, which
 * computes max+1 over <i>all</i> of the parent's current children instead of over the split subset.
 *
 * <p>Declared in {@code bacmman.data_structure} to reach the package-private object constructors; because
 * {@code Track.regionToSO} is {@code protected static} in another package it is invoked reflectively.</p>
 */
public class TrackRegionToSOIdxTest {

    private Experiment xp;
    private ObjectDAO dao;

    @Before
    public void setUp() {
        xp = new Experiment("rts", new Structure("channel"), new Structure("cell", 0, -1));
        xp.createPosition("p");
        MemoryMasterDAO<String, ?> mDAO = new MemoryMasterDAO<>(new SegmentedObjectAccessor(), UUID.generator());
        mDAO.setExperiment(xp, true);
        dao = mDAO.getDao("p");
    }

    @Test
    public void testRegionToSO_allocatesIdxUniqueAmongExistingSiblings() throws Exception {
        SegmentedObject root = new SegmentedObject(0, new BlankMask(1000, 20, 1), dao);
        root.setChildren(new ArrayList<>(), 0);
        SegmentedObject channel = new SegmentedObject(0, 0, 0, new Region(new BlankMask(40, 40, 1), 1, true), root); // class 0
        root.setChildren(new ArrayList<>(Arrays.asList(channel)), 0);

        // channel already has cell children at idx 0 and 2 (with a gap); template is the object being split (idx 1)
        SegmentedObject sib0 = new SegmentedObject(0, 1, 0, new Region(new BlankMask(10, 10, 1), 1, true), channel);
        SegmentedObject template = new SegmentedObject(0, 1, 1, new Region(new BlankMask(10, 10, 1), 2, true), channel);
        SegmentedObject sib2 = new SegmentedObject(0, 1, 2, new Region(new BlankMask(10, 10, 1), 3, true), channel);
        channel.setChildren(new ArrayList<>(Arrays.asList(sib0, template, sib2)), 1);

        SegmentedObjectFactory factory = new SegmentedObjectFactory(1); // editable class = cell
        List<Region> regions = Arrays.asList(
                new Region(new BlankMask(10, 10, 1), 1, true),
                new Region(new BlankMask(10, 10, 1), 2, true));

        Method regionToSO = Track.class.getDeclaredMethod("regionToSO", List.class, SegmentedObject.class, SegmentedObjectFactory.class);
        regionToSO.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<SegmentedObject> res = (List<SegmentedObject>) regionToSO.invoke(null, regions, template, factory);

        assertEquals("regionToSO must return one object per region", 2, res.size());
        SegmentedObject dup = res.get(1);
        Set<Integer> allIdx = Stream.of(sib0, template, sib2, dup).map(SegmentedObject::getIdx).collect(Collectors.toSet());
        assertEquals("the split object index must be unique among the parent's existing children; got idx "
                        + Arrays.asList(sib0.getIdx(), template.getIdx(), sib2.getIdx(), dup.getIdx()),
                4, allIdx.size());
        assertEquals("the split duplicate must be attached to the parent", 4, channel.getChildren(1).count());
    }
}