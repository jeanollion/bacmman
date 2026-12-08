package bacmman.processing.linking.ilp;

import bacmman.data_structure.GraphObject;
import bacmman.data_structure.Region;
import bacmman.data_structure.Voxel;
import bacmman.plugins.Linker;
import bacmman.plugins.plugins.linkers.ILPLinker;
import bacmman.processing.linking.EventProbabilityProvider;
import bacmman.processing.linking.LinkingProblem;
import bacmman.processing.matching.GraphObjectMapper;
import org.junit.Test;
import org.junit.Assume;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.util.*;

import static org.junit.Assert.*;

@RunWith(Parameterized.class)
public class ILPLinkerTest {
    @Parameterized.Parameters(name = "{0}")
    public static Collection<Object[]> methods() {
        return Arrays.asList(new Object[]{ILPLinker.METHOD.COMPACT}, new Object[]{ILPLinker.METHOD.COLUMN_GENERATION});
    }
    final ILPLinker.METHOD method;
    public ILPLinkerTest(ILPLinker.METHOD method) {
        this.method = method;
    }
    Linker.LinkingResult<Pt> run(LinkingProblem<Pt> p, ILPCosts costs) {
        return new ILPLinker(costs).setMethod(method).link(p);
    }

    /** point on a line, with a quality */
    static class Pt implements GraphObject<Pt> {
        final int frame;
        final double x, quality;
        Pt(int frame, double x) {this(frame, x, 1);}
        Pt(int frame, double x, double quality) {this.frame = frame; this.x = x; this.quality = quality;}
        @Override public int getFrame() {return frame;}
        @Override public int compareTo(Pt o) {
            int c = Integer.compare(frame, o.frame);
            return c != 0 ? c : Double.compare(x, o.x);
        }
        @Override public String toString() {return "F" + frame + ":" + x;}
    }

    static LinkingProblem<Pt> problem(List<Pt> points, double maxDist, int maxGap) {
        GraphObjectMapper<Pt> m = new GraphObjectMapper.GraphObjectMapperImpl<>();
        int label = 1;
        for (Pt p : points) m.add(new Region(new Voxel(label, 0, 0), label++, true, 1, 1), p);
        return new LinkingProblem<>(m, (a, b) -> (a.x - b.x) * (a.x - b.x))
                .setMaxDistance(maxDist)
                .setGaps(maxGap, maxDist)
                .setQuality(p -> p.quality, Double.NEGATIVE_INFINITY, 1);
    }


    /** cancellation (e.g. parameter optimization): a cancelled problem stops; a cancellable problem that is not cancelled gives the same links */
    @Test
    public void cancellation() {
        List<Pt> pts = new ArrayList<>();
        for (int f = 0; f < 5; ++f) {
            pts.add(new Pt(f, f * 0.5));
            pts.add(new Pt(f, 10 + f * 0.5));
        }
        try {
            run(problem(pts, 2, 0).setCancellation(() -> true), new ILPCosts());
            fail("cancelled linking should stop");
        } catch (RuntimeException e) {
            assertNotNull("cancellation: " + e, bacmman.processing.optimization.EvaluationMonitor.cancellationCause(e));
        }
        Linker.LinkingResult<Pt> res = run(problem(pts, 2, 0).setCancellation(() -> false), new ILPCosts());
        assertEquals(8, res.graph.edgeCount());
    }

    @Test
    public void twoParallelTracks() {
        List<Pt> pts = new ArrayList<>();
        for (int f = 0; f < 5; ++f) {
            pts.add(new Pt(f, f * 0.5));
            pts.add(new Pt(f, 10 + f * 0.5));
        }
        Linker.LinkingResult<Pt> res = run(problem(pts, 2, 0), new ILPCosts());
        assertEquals(8, res.graph.edgeCount());
        for (Pt p : pts) {
            assertTrue(res.isSelected(p));
            if (p.frame == 0) continue;
            Pt prev = res.graph.getPrevious(p);
            assertNotNull(prev);
            assertTrue(Math.abs(prev.x - p.x) < 1);
        }
    }

    /**
     * Segmentation alternatives (cover groups): an object over-segmented in two pieces at frame 2 (pieces at x = -1 and x = 1, merge hypothesis at x = 0): the merge hypothesis is chosen (continuous track); under-segmentation of two tracks at frame 2 (merged object at x = 5, split hypotheses at 4 and 6): the parts are chosen. Reward scale: a merge hypothesis covers two objects
     */
    @Test
    public void segmentationAlternatives() {
        Assume.assumeTrue(ILPLinker.METHOD.COMPACT.equals(method));
        List<Pt> pts = new ArrayList<>();
        for (int f = 0; f < 5; ++f) if (f != 2) pts.add(new Pt(f, 0));
        Pt a = new Pt(2, -1), b = new Pt(2, 1), ab = new Pt(2, 0);
        pts.addAll(Arrays.asList(a, b, ab));
        for (int f = 0; f < 5; ++f) if (f != 2) {pts.add(new Pt(f, 4)); pts.add(new Pt(f, 6));}
        Pt cd = new Pt(2, 5), c = new Pt(2, 4), d = new Pt(2, 6);
        pts.addAll(Arrays.asList(cd, c, d));
        for (boolean select : new boolean[]{true, false}) {
            LinkingProblem<Pt> p = problem(pts, 1.5, 0).setSplitAndMerge(false, false);
            p.addCoverGroup(Arrays.asList(a, ab)).addCoverGroup(Arrays.asList(b, ab)); // original: a, b
            p.addCoverGroup(Arrays.asList(c, cd)).addCoverGroup(Arrays.asList(d, cd)); // original: cd; a group per region that must be covered once (here each part)
            Map<Pt, Double> scale = new HashMap<>();
            scale.put(ab, 2.);
            scale.put(c, 0.5);
            scale.put(d, 0.5);
            p.setObjectCostModifiers(o -> scale.getOrDefault(o, 1.), o -> 0.);
            ILPCosts costs = new ILPCosts();
            costs.selectObjects = select;
            Linker.LinkingResult<Pt> res = run(p, costs);
            assertTrue("select=" + select, res.isSelected(ab));
            assertFalse(res.isSelected(a));
            assertFalse(res.isSelected(b));
            assertTrue(res.isSelected(c));
            assertTrue(res.isSelected(d));
            assertFalse(res.isSelected(cd));
            assertEquals(12, res.graph.edgeCount());
        }
    }

    @Test
    public void gapClosing() {
        List<Pt> pts = Arrays.asList(new Pt(0, 0), new Pt(1, 0.2), new Pt(3, 0.4), new Pt(4, 0.5));
        assertEquals(2, run(problem(pts, 1, 0), new ILPCosts()).graph.edgeCount());
        Linker.LinkingResult<Pt> gap = run(problem(pts, 1, 1), new ILPCosts());
        assertEquals(3, gap.graph.edgeCount());
        assertEquals(pts.get(1), gap.graph.getPrevious(pts.get(2)));
    }

    /**
     * Permissive segmentation: an isolated low-quality object is discarded, a low-quality object that bridges two tracks is kept
     */
    @Test
    public void objectSelection() {
        Pt bridge = new Pt(2, 0, 0.5);
        Pt isolated = new Pt(2, 50, 0.5);
        Pt isolatedHQ = new Pt(2, 100, 1);
        List<Pt> pts = new ArrayList<>(Arrays.asList(new Pt(0, 0), new Pt(1, 0), bridge, new Pt(3, 0), new Pt(4, 0), isolated, isolatedHQ));
        Linker.LinkingResult<Pt> res = run(problem(pts, 1, 0), new ILPCosts());
        assertTrue(res.isSelected(bridge));
        assertFalse(res.isSelected(isolated));
        assertTrue(res.isSelected(isolatedHQ));
        assertEquals(4, res.graph.edgeCount());
        ILPCosts noSel = new ILPCosts();
        noSel.selectObjects = false;
        assertTrue(run(problem(pts, 1, 0), noSel).isSelected(isolated));
    }

    /**
     * PROBABILITY object reward (quality at P = 0.5: 1 = quality threshold of the problem): an isolated object is kept if its log-odds outweigh the start and end costs; an object less likely true than false is kept if it bridges two tracks
     */
    @Test
    public void probabilityReward() {
        Pt bridge = new Pt(2, 0, 0.9);
        Pt isolated = new Pt(2, 50, 1);
        Pt isolatedHQ = new Pt(2, 100, 1.5);
        List<Pt> pts = new ArrayList<>(Arrays.asList(new Pt(0, 0, 2), new Pt(1, 0, 2), bridge, new Pt(3, 0, 2), new Pt(4, 0, 2), isolated, isolatedHQ));
        ILPCosts c = new ILPCosts();
        c.objectReward = ILPCosts.ObjectReward.LOG_ODDS;
        c.qualitySlope = 4;
        Linker.LinkingResult<Pt> res = run(problem(pts, 1, 0), c);
        assertTrue(res.isSelected(bridge));
        assertFalse(res.isSelected(isolated));
        assertTrue(res.isSelected(isolatedHQ));
        assertEquals(4, res.graph.edgeCount());
    }

    /**
     * PROBABILITY object reward (expected error) with a missed / false object cost ratio of 10: an isolated object less likely true than false is kept if its expected error decrease outweighs the start and end costs
     */
    @Test
    public void expectedErrorReward() {
        Pt likely = new Pt(2, 50, 0.7); // log-odds -1.2, P = 0.23: reward 11 × 0.23 - 1 = 1.5 > 1.1
        Pt unlikely = new Pt(2, 100, 0); // P = 0.018: reward < 0
        List<Pt> pts = new ArrayList<>(Arrays.asList(new Pt(0, 0, 2), new Pt(1, 0, 2), likely, unlikely));
        ILPCosts c = new ILPCosts();
        c.objectReward = ILPCosts.ObjectReward.PROBABILITY;
        c.qualitySlope = 4;
        c.missedObjectCostRatio = 10;
        Linker.LinkingResult<Pt> res = run(problem(pts, 1, 0), c);
        assertTrue(res.isSelected(likely));
        assertFalse(res.isSelected(unlikely));
        c.missedObjectCostRatio = 1;
        assertFalse(run(problem(pts, 1, 0), c).isSelected(likely));
    }

    /**
     * Context bonus: a faint object between two high-quality objects of a track is kept (instead of a link across a gap) only with the bonus
     */
    @Test
    public void contextBonus() {
        Pt faint = new Pt(2, 0, 0.5); // log-odds -2, P = 0.12: reward 2 × 0.12 - 1 < 0
        List<Pt> pts = new ArrayList<>(Arrays.asList(new Pt(0, 0, 2), new Pt(1, 0, 2), faint, new Pt(3, 0, 2), new Pt(4, 0, 2)));
        ILPCosts c = new ILPCosts();
        c.objectReward = ILPCosts.ObjectReward.PROBABILITY;
        c.qualitySlope = 4;
        assertFalse(run(problem(pts, 1, 1), c).isSelected(faint));
        c.contextBonus = 3; // log-odds 1, P = 0.73
        Linker.LinkingResult<Pt> res = run(problem(pts, 1, 1), c);
        assertTrue(res.isSelected(faint));
        assertEquals(4, res.graph.edgeCount());
    }

    /**
     * A low-quality false positive between two frames of a track: with gaps allowed, the global solution skips it if it is far, links through it if close
     */
    @Test
    public void falsePositiveOnTrack() {
        Pt fp = new Pt(2, 0.9, 0.2);
        List<Pt> pts = new ArrayList<>(Arrays.asList(new Pt(0, 0), new Pt(1, 0), new Pt(2, 0), new Pt(3, 0), fp));
        Linker.LinkingResult<Pt> res = run(problem(pts, 1, 1), new ILPCosts());
        assertFalse(res.isSelected(fp));
        assertEquals(3, res.graph.edgeCount());
    }

    @Test
    public void split() {
        Pt mother = new Pt(0, 0), d1 = new Pt(1, -0.3), d2 = new Pt(1, 0.3);
        List<Pt> pts = Arrays.asList(mother, d1, d2, new Pt(2, -0.3), new Pt(2, 0.3));
        ILPCosts costs = new ILPCosts();
        costs.splitCost = 0.1;
        Linker.LinkingResult<Pt> noSplit = run(problem(pts, 1, 0), costs);
        assertEquals(1, noSplit.graph.getAllNexts(mother).size());
        Linker.LinkingResult<Pt> withSplit = run(problem(pts, 1, 0).setSplitAndMerge(true, false), costs);
        assertEquals(2, withSplit.graph.getAllNexts(mother).size());
        costs.splitCost = 5; // too expensive
        Linker.LinkingResult<Pt> expensive = run(problem(pts, 1, 0).setSplitAndMerge(true, false), costs);
        assertEquals(1, expensive.graph.getAllNexts(mother).size());
    }

    @Test
    public void extraChildren() {
        Pt mother = new Pt(0, 0);
        List<Pt> pts = Arrays.asList(mother, new Pt(1, -0.3), new Pt(1, 0), new Pt(1, 0.3));
        ILPCosts costs = new ILPCosts();
        costs.splitCost = 0;
        costs.maxChildren = 3;
        costs.extraChildCost = 0;
        assertEquals(3, run(problem(pts, 1, 0).setSplitAndMerge(true, false), costs).graph.getAllNexts(mother).size());
        costs.extraChildCost = 5;
        assertEquals(2, run(problem(pts, 1, 0).setSplitAndMerge(true, false), costs).graph.getAllNexts(mother).size());
        costs.maxChildren = 2;
        costs.extraChildCost = 0;
        assertEquals(2, run(problem(pts, 1, 0).setSplitAndMerge(true, false), costs).graph.getAllNexts(mother).size());
    }

    /**
     * Two equidistant candidates: event probabilities decide
     */
    @Test
    public void eventProbabilities() {
        Pt source = new Pt(0, 0), a = new Pt(1, -0.5), b = new Pt(1, 0.5);
        List<Pt> pts = Arrays.asList(source, a, b);
        EventProbabilityProvider<Pt> prov = new EventProbabilityProvider<Pt>() {
            @Override public double probability(Pt o, boolean forward, EVENT event, int frameDiff) {
                if (o == a && !forward) return event == EVENT.NONE ? 0.9 : (event == EVENT.SINGLE ? 0.1 : 0);
                if (o == b && !forward) return event == EVENT.NONE ? 0.1 : (event == EVENT.SINGLE ? 0.9 : 0);
                return Double.NaN;
            }
            @Override public int maxFrameDiff() {return 1;}
        };
        Linker.LinkingResult<Pt> res = run(problem(pts, 1, 0).setEventProbabilities(prov), new ILPCosts());
        assertEquals(source, res.graph.getPrevious(b));
        assertNull(res.graph.getPrevious(a));
    }

    @Test
    public void pinnedLink() {
        Pt s = new Pt(0, 0), close = new Pt(1, 0.1), far = new Pt(1, 0.9);
        List<Pt> pts = Arrays.asList(s, close, far);
        assertEquals(s, run(problem(pts, 1, 0), new ILPCosts()).graph.getPrevious(close));
        LinkingProblem<Pt> p = problem(pts, 1, 0).addPinnedLink(s, far);
        Linker.LinkingResult<Pt> res = run(p, new ILPCosts());
        assertEquals(s, res.graph.getPrevious(far));
        assertNull(res.graph.getPrevious(close));
    }

    /**
     * Free split: the mother divides; a pinned link keeps the division, an exclusive pinned link removes the other candidate links of both objects (pinned continuation)
     */
    @Test
    public void exclusivePinnedLink() {
        Pt s = new Pt(0, 0), a = new Pt(1, 0.3), b = new Pt(1, -0.3);
        List<Pt> pts = Arrays.asList(s, a, b);
        ILPCosts costs = new ILPCosts();
        costs.splitCost = 0;
        assertEquals(2, run(problem(pts, 1, 0).setSplitAndMerge(true, false).addPinnedLink(s, a), costs).graph.getAllNexts(s).size());
        LinkingProblem<Pt> p = problem(pts, 1, 0).setSplitAndMerge(true, false).addPinnedLink(s, a, true);
        assertEquals(1, new bacmman.processing.linking.CandidateGraph<>(p, false).edges.size());
        Linker.LinkingResult<Pt> res = run(p, costs);
        assertEquals(Collections.singletonList(a), new ArrayList<>(res.graph.getAllNexts(s)));
        assertNull(res.graph.getPrevious(b));
    }

    /**
     * A consistent division of a first linking: two exclusive pinned links from the mother; the division is kept although splits are expensive, and no other link reaches the daughters
     */
    @Test
    public void pinnedDivision() {
        Pt mother = new Pt(0, 0), d1 = new Pt(1, -0.3), d2 = new Pt(1, 0.3), other = new Pt(1, 0.1);
        List<Pt> pts = Arrays.asList(mother, d1, d2, other, new Pt(2, -0.3), new Pt(2, 0.3));
        ILPCosts costs = new ILPCosts();
        costs.splitCost = 5;
        LinkingProblem<Pt> p = problem(pts, 1, 0).setSplitAndMerge(true, false).addPinnedLink(mother, d1, true).addPinnedLink(mother, d2, true);
        Linker.LinkingResult<Pt> res = run(p, costs);
        assertEquals(new HashSet<>(Arrays.asList(d1, d2)), new HashSet<>(res.graph.getAllNexts(mother)));
        assertNull(res.graph.getPrevious(other));
        assertEquals(d1, res.graph.getPrevious(pts.get(4)));
        assertEquals(d2, res.graph.getPrevious(pts.get(5)));
    }

    /**
     * A required object is kept although it is isolated and of low quality (compact model only)
     */
    @Test
    public void requiredObject() {
        Pt isolated = new Pt(2, 50, 0.5);
        List<Pt> pts = new ArrayList<>(Arrays.asList(new Pt(0, 0), new Pt(1, 0), new Pt(2, 0), new Pt(3, 0), new Pt(4, 0), isolated)); // not at a temporal border (no start / end cost there)
        assertFalse(run(problem(pts, 1, 0), new ILPCosts()).isSelected(isolated));
        LinkingProblem<Pt> p = problem(pts, 1, 0).addRequiredObject(isolated);
        if (ILPLinker.METHOD.COLUMN_GENERATION.equals(method)) {
            try {
                run(p, new ILPCosts());
                fail("required objects are not supported by column generation");
            } catch (UnsupportedOperationException expected) {}
            return;
        }
        assertTrue(run(p, new ILPCosts()).isSelected(isolated));
    }

    /**
     * Pinned links and required objects that make the problem infeasible are rejected
     */
    @Test
    public void inconsistentPins() {
        Pt s = new Pt(0, 0), a = new Pt(1, 0.3), b = new Pt(1, -0.3), a2 = new Pt(3, 0.3);
        List<Pt> pts = Arrays.asList(s, a, b, a2);
        List<LinkingProblem<Pt>> invalid = Arrays.asList(
                problem(pts, 1, 0).addPinnedLink(s, a, true).addPinnedLink(s, b, true), // division without splits
                problem(pts, 1, 0).setSplitAndMerge(true, false).addPinnedLink(s, a, true).addPinnedLink(s, b, false), // exclusive and not exclusive on the same side
                problem(pts, 1, 2).setSplitAndMerge(true, false).addPinnedLink(s, a, true).addPinnedLink(s, a2, true), // split across a gap
                problem(pts, 1, 0).addRequiredObject(a).addRequiredObject(b).addCoverGroup(Arrays.asList(a, b)) // two required alternatives
        );
        for (LinkingProblem<Pt> p : invalid) {
            try {
                new bacmman.processing.linking.CandidateGraph<>(p, false);
                fail("inconsistent problem accepted");
            } catch (IllegalArgumentException expected) {}
        }
    }

    /**
     * 50 independent tracks: 50 components solved in parallel
     */
    @Test
    public void manyComponentsInParallel() {
        List<Pt> pts = new ArrayList<>();
        for (int track = 0; track < 50; ++track) for (int f = 0; f < 10; ++f) pts.add(new Pt(f, track * 10 + f * 0.1));
        ILPLinker linker = new ILPLinker(new ILPCosts()).setMethod(method);
        linker.setMultiThread(true);
        Linker.LinkingResult<Pt> res = linker.link(problem(pts, 1, 1));
        assertEquals(50 * 9, res.graph.edgeCount());
    }
}
