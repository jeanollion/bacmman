package bacmman.plugins.plugins.trackers;

import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.SegmentedObjectUtils;
import bacmman.data_structure.TestTrackObjects;
import bacmman.data_structure.Voxel;
import bacmman.processing.matching.GraphObjectMapper;
import bacmman.processing.matching.ObjectGraph;
import bacmman.processing.track_post_processing.Track;
import bacmman.utils.HashMapGetCreate;
import org.junit.Test;

import java.util.*;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

/**
 * Gap closing of DiSTNet2D (gap = 1), correction step of {@link DiSTNet2D#assignV2}: an unlinked object p points across the gap to an object n that is already linked:
 * p is linked to the first object of the track of n (n2, resp. p2 in the backward direction), only if it has no link at all.
 * Merge links are only encoded in the previous objects (n2.getPrevious() == null) and division links in the next objects (p2.getNext() == null): a 1 to 1 link to such an object
 * put it in the middle of a track, and the other objects of the merge / division were linked to the middle of a track (track post-processing failed: "Error adding next track").
 * Objects are at the same position (x = 10) and displacements are null: objects point to the object at the same position.
 */
public class DiSTNet2DGapCorrectionTest {

    /**
     * runs the gap correction of assignV2 between frame 1 and frame 3 (gap = 1) and sets the links as DiSTNet2D.track does for gaps
     */
    static void gapClosing(TestTrackObjects d, List<SegmentedObject> unlinkedPrev, List<SegmentedObject> unlinkedNext) {
        ObjectGraph<SegmentedObject> graph = new ObjectGraph<>(new GraphObjectMapper.SegmentedObjectMapper(), true);
        Map<SegmentedObject, Set<Voxel>> contour = new HashMapGetCreate.HashMapGetCreateRedirected<>(o -> o.getRegion().getContour());
        List<SegmentedObject> allPrev = d.roots.get(1).getChildren(0).collect(Collectors.toList());
        List<SegmentedObject> allNext = d.roots.get(3).getChildren(0).collect(Collectors.toList());
        DiSTNet2D.assignV2(new ArrayList<>(unlinkedPrev), new ArrayList<>(unlinkedNext), allPrev, allNext, graph, o -> 0, o -> 0, o -> 0, o -> 0, null, null, 0,
                o -> DiSTNet2D.LINK_MULTIPLICITY.SINGLE, o -> DiSTNet2D.LINK_MULTIPLICITY.SINGLE, contour, new double[]{0, 100}, true, null, false);
        graph.setTrackLinks(SegmentedObjectUtils.getChildrenByFrame(d.roots, 0), d.editor, true, true, false);
    }

    /**
     * @return tracks rebuilt from the object links; fails if a link points to the middle of a track
     */
    static Map<SegmentedObject, Track> assertTracksValid(TestTrackObjects d) {
        Map<SegmentedObject, Track> tracks = Track.getTracks(d.roots, 0, false);
        for (Track t : tracks.values()) {
            SegmentedObject head = t.head(), tail = t.tail();
            assertEquals("all links to the first object of " + t + " are track links", t.getPrevious().stream().map(Track::tail).collect(Collectors.toSet()), bacmman.data_structure.SegmentedObjectEditor.getPrevious(head).collect(Collectors.toSet()));
            assertEquals("all links from the last object of " + t + " are track links", t.getNext().stream().map(Track::head).collect(Collectors.toSet()), bacmman.data_structure.SegmentedObjectEditor.getNext(tail).collect(Collectors.toSet()));
        }
        return tracks;
    }

    /**
     * b0 -> b1 (frame 1, no next) ; merge a1 + c1 -> n2 (frame 2) -> n3 (frame 3). b1 points to n3: n2 is a merge target, b1 must not be linked to it
     */
    @Test
    public void noLinkToMergeTarget() {
        TestTrackObjects d = new TestTrackObjects(4);
        SegmentedObject b0 = d.object(0, 10), b1 = d.object(1, 10);
        SegmentedObject a1 = d.object(1, 30), c1 = d.object(1, 50);
        SegmentedObject n2 = d.object(2, 10), n3 = d.object(3, 10);
        SegmentedObject other3 = d.object(3, 200); // unrelated unlinked object (assignV2 needs unlinked objects on both sides)
        d.editor.setTrackLinks(b0, b1, true, true, true);
        d.editor.setTrackLinks(a1, n2, false, true, true); // merge
        d.editor.setTrackLinks(c1, n2, false, true, true);
        d.editor.setTrackLinks(n2, n3, true, true, true);
        gapClosing(d, Collections.singletonList(b1), Collections.singletonList(other3));
        assertNull("b1 not linked", b1.getNext());
        assertNull("n2 still a merge target", n2.getPrevious());
        assertEquals("n2 starts a track", n2, n2.getTrackHead());
        Map<SegmentedObject, Track> tracks = assertTracksValid(d);
        assertEquals("merge kept", new HashSet<>(Arrays.asList(tracks.get(a1), tracks.get(c1))), new HashSet<>(tracks.get(n2).getPrevious()));
    }

    /**
     * p0 -> p1 (frame 1) divides into d2 and e2 (frame 2) ; n3 (frame 3, no previous) points to p1: p1 is a division source, n3 must not be linked to it
     */
    @Test
    public void noLinkFromDivisionSource() {
        TestTrackObjects d = new TestTrackObjects(4);
        SegmentedObject p0 = d.object(0, 10), p1 = d.object(1, 10);
        SegmentedObject d2 = d.object(2, 30), e2 = d.object(2, 50);
        SegmentedObject n3 = d.object(3, 10);
        SegmentedObject other1 = d.object(1, 200); // unrelated unlinked object
        d.editor.setTrackLinks(p0, p1, true, true, true);
        d.editor.setTrackLinks(p1, d2, true, false, true); // division
        d.editor.setTrackLinks(p1, e2, true, false, true);
        gapClosing(d, Collections.singletonList(other1), Collections.singletonList(n3));
        assertNull("n3 not linked", n3.getPrevious());
        assertNull("p1 still a division source", p1.getNext());
        Map<SegmentedObject, Track> tracks = assertTracksValid(d);
        assertEquals("division kept", new HashSet<>(Arrays.asList(tracks.get(d2), tracks.get(e2))), new HashSet<>(tracks.get(p0).getNext()));
    }

    /**
     * b0 -> b1 (frame 1, no next) ; n2 (frame 2, start of a track, no other link) -> n3. b1 points to n3: the correction links b1 to n2 (valid gap closing correction)
     */
    @Test
    public void linkToTrackStart() {
        TestTrackObjects d = new TestTrackObjects(4);
        SegmentedObject b0 = d.object(0, 10), b1 = d.object(1, 10);
        SegmentedObject n2 = d.object(2, 10), n3 = d.object(3, 10);
        SegmentedObject other3 = d.object(3, 200); // unrelated unlinked object
        d.editor.setTrackLinks(b0, b1, true, true, true);
        d.editor.setTrackLinks(n2, n3, true, true, true);
        gapClosing(d, Collections.singletonList(b1), Collections.singletonList(other3));
        assertEquals("b1 linked to n2", n2, b1.getNext());
        assertEquals("n2 linked to b1", b1, n2.getPrevious());
        assertEquals("single track", b0, n3.getTrackHead());
        assertTracksValid(d);
    }
}
