package bacmman.processing.linking.ilp;

import bacmman.plugins.Linker;
import bacmman.plugins.plugins.linkers.ILPLinker;
import bacmman.processing.linking.LinkingProblem;
import bacmman.processing.linking.ilp.ILPLinkerTest.Pt;
import org.junit.Test;

import java.util.*;

import static bacmman.processing.linking.ilp.ILPLinkerTest.problem;
import static bacmman.processing.linking.ilp.ILPTrackLevelTest.track;
import static org.junit.Assert.*;

/**
 * Secondary objects (below the minimal quality of the problem): gap filling, continuation (option A, in the optimization) and post-step (option B)
 */
public class ILPSecondaryObjectsTest {
    static final double MIN_Q = 0.5;

    /** problem with minimal quality {@link #MIN_Q}, quality threshold 1, secondary objects down to quality 0 */
    static LinkingProblem<Pt> secondaryProblem(List<Pt> pts, int maxGap) {
        return problem(pts, 1, maxGap).setQuality(p -> p.quality, MIN_Q, 1).setSecondaryMinQuality(0);
    }

    static Linker.LinkingResult<Pt> run(List<Pt> pts, bacmman.processing.linking.ObjectSelection.SECONDARY mode, double bonus, int maxExt, ILPCosts costs) {
        return new ILPLinker(costs).setSecondaryObjects(mode, 0.5, bacmman.processing.linking.ObjectSelection.SECONDARY_REFERENCE.ALL, bonus, maxExt).setMethod(ILPLinker.METHOD.COMPACT).link(secondaryProblem(pts, 1));
    }

    /** track at x = 0 on frames [0, 9] (quality 2) whose object at frame 5 is secondary, a secondary object after its end (frame 10), an isolated secondary object, borders far away */
    static List<Pt> scene(List<Pt> out) {
        List<Pt> t = track(0, 0, 9, 2);
        t.set(5, new Pt(5, 0, 0.3));
        out.addAll(t);
        out.add(new Pt(10, 0, 0.3)); // extends the track
        out.add(new Pt(3, 50, 0.3)); // isolated
        out.add(new Pt(0, 1000, 2));
        out.add(new Pt(30, 2000, 2)); // borders: the track does not end at a border
        return t;
    }

    static ILPCosts costs() {
        ILPCosts c = new ILPCosts();
        c.gapCost = 0.5;
        return c;
    }

    @Test
    public void ignored() {
        List<Pt> all = new ArrayList<>();
        List<Pt> t = scene(all);
        Linker.LinkingResult<Pt> res = run(all, bacmman.processing.linking.ObjectSelection.SECONDARY.NONE, 0, 0, costs());
        assertFalse(res.isSelected(t.get(5)));
        assertEquals(t.get(4), res.graph.getPrevious(t.get(6))); // gap link
        assertFalse(res.isSelected(all.get(10)));
    }

    @Test
    public void gapFill() {
        List<Pt> all = new ArrayList<>();
        List<Pt> t = scene(all);
        Linker.LinkingResult<Pt> res = run(all, bacmman.processing.linking.ObjectSelection.SECONDARY.GAP_FILL, 0, 0, costs());
        assertTrue(res.isSelected(t.get(5)));
        assertEquals(t.get(4), res.graph.getPrevious(t.get(5)));
        assertEquals(t.get(5), res.graph.getPrevious(t.get(6)));
        assertFalse("not inside a track", res.isSelected(all.get(10)));
        assertFalse("isolated", res.isSelected(all.get(11)));
    }

    @Test
    public void continuation() {
        List<Pt> all = new ArrayList<>();
        List<Pt> t = scene(all);
        Linker.LinkingResult<Pt> res = run(all, bacmman.processing.linking.ObjectSelection.SECONDARY.CONTINUATION, 0, 0, costs());
        assertTrue(res.isSelected(t.get(5)));
        assertTrue("extends the track", res.isSelected(all.get(10)));
        assertEquals(t.get(9), res.graph.getPrevious(all.get(10)));
        assertFalse("isolated", res.isSelected(all.get(11)));
    }

    @Test
    public void continuationBonus() {
        // a low-quality (not secondary) object at the end of a track, whose reward is negative: discarded without bonus, kept with a bonus larger than its cost
        List<Pt> all = new ArrayList<>(track(0, 0, 9, 3));
        Pt lq = new Pt(10, 0, 0.6);
        all.add(lq);
        all.add(new Pt(0, 1000, 3));
        all.add(new Pt(30, 2000, 3));
        ILPCosts c = new ILPCosts();
        c.objectReward = ILPCosts.ObjectReward.PROBABILITY;
        c.qualitySlope = 5; // log-odds -2 at quality 0.6: cost 1 - 2 P = 0.76
        assertFalse(run(all, bacmman.processing.linking.ObjectSelection.SECONDARY.CONTINUATION, 0, 0, c).isSelected(lq));
        Linker.LinkingResult<Pt> res = run(all, bacmman.processing.linking.ObjectSelection.SECONDARY.CONTINUATION, 1, 0, c);
        assertTrue(res.isSelected(lq));
        assertEquals(all.get(9), res.graph.getPrevious(lq));
    }

    @Test
    public void postStep() {
        List<Pt> all = new ArrayList<>();
        List<Pt> t = scene(all);
        all.add(new Pt(11, 0.1, 0.3)); // second frame of extension
        all.add(new Pt(12, 0.2, 0.3)); // third frame: beyond the maximal extension of 2
        Linker.LinkingResult<Pt> res = run(all, bacmman.processing.linking.ObjectSelection.SECONDARY.POST_STEP, 0, 2, costs());
        // gap filled
        assertTrue(res.isSelected(t.get(5)));
        assertEquals(t.get(4), res.graph.getPrevious(t.get(5)));
        assertEquals(t.get(5), res.graph.getPrevious(t.get(6)));
        assertNull(res.graph.getNext(t.get(4)) == t.get(6) ? t.get(6) : null);
        // extended by 2 frames
        assertTrue(res.isSelected(all.get(10)));
        assertEquals(t.get(9), res.graph.getPrevious(all.get(10)));
        assertTrue(res.isSelected(all.get(all.size() - 2)));
        assertFalse(res.isSelected(all.get(all.size() - 1)));
        assertFalse("isolated", res.isSelected(all.get(11)));
    }

    @Test
    public void postStepConflictAndJoin() {
        // two tracks ending at frame 4 at x = 0 and x = 0.8, one free object at frame 5 at x = 0.3: it extends the closest track only
        List<Pt> a = track(0, 0, 4, 2), b = track(0.8, 0, 4, 2);
        List<Pt> all = new ArrayList<>(a);
        all.addAll(b);
        Pt free = new Pt(5, 0.3, 0.3);
        all.add(free);
        all.add(new Pt(0, 1000, 2));
        all.add(new Pt(30, 2000, 2));
        Linker.LinkingResult<Pt> res = run(all, bacmman.processing.linking.ObjectSelection.SECONDARY.POST_STEP, 0, 3, costs());
        assertEquals(a.get(4), res.graph.getPrevious(free));
        assertTrue(res.graph.getAllNexts(b.get(4)).isEmpty());
        // join: track c ends at frame 4, track d starts at frame 7, free objects at frames 5 and 6: the extension of c reaches d's start
        List<Pt> c = track(0, 0, 4, 2), d = track(0, 7, 12, 2);
        List<Pt> all2 = new ArrayList<>(c);
        all2.addAll(d);
        Pt f5 = new Pt(5, 0, 0.3), f6 = new Pt(6, 0, 0.3);
        all2.add(f5);
        all2.add(f6);
        all2.add(new Pt(0, 1000, 2));
        all2.add(new Pt(30, 2000, 2));
        Linker.LinkingResult<Pt> res2 = new ILPLinker(costs()).setSecondaryObjects(bacmman.processing.linking.ObjectSelection.SECONDARY.POST_STEP, 0.5, bacmman.processing.linking.ObjectSelection.SECONDARY_REFERENCE.ALL, 0, 3).setMethod(ILPLinker.METHOD.COMPACT).link(secondaryProblem(all2, 0)); // no gap link
        assertEquals(c.get(4), res2.graph.getPrevious(f5));
        assertEquals(f5, res2.graph.getPrevious(f6));
        assertEquals(f6, res2.graph.getPrevious(d.get(0)));
    }

    @Test
    public void secondaryRatio() {
        // minimal quality 1, quality threshold 2: 4 spots above the minimal quality (2 of them low-quality), 5 below
        double[] q = {3, 2.5, 1.5, 1.2, 0.9, 0.8, 0.8, 0.5, 0.1};
        bacmman.processing.linking.ObjectSelection.SECONDARY_REFERENCE all = bacmman.processing.linking.ObjectSelection.SECONDARY_REFERENCE.ALL, medium = bacmman.processing.linking.ObjectSelection.SECONDARY_REFERENCE.MEDIUM;
        assertEquals(0.8, bacmman.plugins.plugins.trackers.DistanceTracker.secondaryMinQuality(q, 1, 2, 0.5, all), 0); // 2 spots: 0.9, 0.8 (and the tie 0.8)
        assertEquals(0.9, bacmman.plugins.plugins.trackers.DistanceTracker.secondaryMinQuality(q, 1, 2, 0.5, medium), 0); // 1 spot
        assertEquals(0.1, bacmman.plugins.plugins.trackers.DistanceTracker.secondaryMinQuality(q, 1, 2, 2, all), 0); // all 5
        assertTrue(Double.isNaN(bacmman.plugins.plugins.trackers.DistanceTracker.secondaryMinQuality(q, 1, 2, 0, all)));
    }
}
