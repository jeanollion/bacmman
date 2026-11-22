package bacmman.processing.linking.ilp;

import bacmman.plugins.Linker;
import bacmman.plugins.plugins.linkers.ILPLinker;
import bacmman.processing.linking.LinkingProblem;
import bacmman.processing.linking.TrackLengthDistribution;
import bacmman.processing.linking.ilp.ILPLinkerTest.Pt;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.util.*;
import java.util.stream.Collectors;

import static bacmman.processing.linking.ilp.ILPLinkerTest.problem;
import static org.junit.Assert.*;

@RunWith(Parameterized.class)
public class ILPTrackLevelTest {
    @Parameterized.Parameters(name = "{0}")
    public static Collection<Object[]> methods() {
        return Arrays.asList(new Object[]{ILPLinker.METHOD.COMPACT}, new Object[]{ILPLinker.METHOD.COLUMN_GENERATION});
    }
    final ILPLinker.METHOD method;
    public ILPTrackLevelTest(ILPLinker.METHOD method) {
        this.method = method;
    }
    Linker.LinkingResult<Pt> run(LinkingProblem<Pt> p, ILPCosts costs) {
        return new ILPLinker(costs).setMethod(method).link(p);
    }

    /** straight track at x, frames [from, to] */
    static List<Pt> track(double x, int from, int to, double quality) {
        List<Pt> res = new ArrayList<>();
        for (int f = from; f <= to; ++f) res.add(new Pt(f, x, quality));
        return res;
    }

    /** two isolated objects at {@param minFrame} and {@param maxFrame}, far away: define the temporal borders of the problem */
    static List<Pt> borders(int minFrame, int maxFrame) {
        return Arrays.asList(new Pt(minFrame, 1000), new Pt(maxFrame, 2000));
    }

    static int countBreaks(Linker.LinkingResult<Pt> res, List<Pt> track) {
        int breaks = 0;
        for (int i = 1; i < track.size(); ++i) if (!track.get(i - 1).equals(res.graph.getPrevious(track.get(i)))) ++breaks;
        return breaks;
    }

    @Test
    public void softLengthSplitsLongTrack() {
        List<Pt> t = track(0, 0, 39, 1); // starts and ends at borders: only the too-long part of the cost applies
        Linker.LinkingResult<Pt> noCost = run(problem(t, 1, 0), new ILPCosts());
        assertEquals(0, countBreaks(noCost, t));
        ILPCosts costs = new ILPCosts();
        costs.trackLength = TrackLengthDistribution.gaussian(20, 3, 60);
        Linker.LinkingResult<Pt> res = run(problem(t, 1, 0), costs);
        assertEquals(1, countBreaks(res, t));
        assertNull(res.graph.getPrevious(t.get(20))); // two tracks of 20 frames
    }

    @Test
    public void relativeLengthWeightSplitsLongInteriorTrack() {
        List<Pt> t = track(0, 10, 49, 1); // interior track of 40 frames (borders at frames 0 and 59)
        List<Pt> all = new ArrayList<>(t);
        all.addAll(borders(0, 59));
        ILPCosts costs = new ILPCosts();
        costs.startCost = 5;
        costs.endCost = 5;
        costs.selectObjects = false;
        costs.trackLength = TrackLengthDistribution.gaussian(20, 5, 100);
        // absolute weight 1: splitting costs start + end = 10, more than the length cost of 40 frames (8): not split
        assertEquals(0, countBreaks(run(problem(all, 1, 0), costs), t));
        // relative weight > 1: split in two tracks of about 20 frames, whatever the start / end costs
        costs.setTrackLengthWeightRelativeToStartEnd(1.2, 10);
        Linker.LinkingResult<Pt> res = run(problem(all, 1, 0), costs);
        assertEquals(1, countBreaks(res, t));
        int breakIdx = -1;
        for (int i = 1; i < t.size(); ++i) if (!t.get(i - 1).equals(res.graph.getPrevious(t.get(i)))) breakIdx = i;
        assertTrue("split near the middle: " + breakIdx, Math.abs(breakIdx - 20) <= 1);
        // relative weight < 1: not split
        costs.setTrackLengthWeightRelativeToStartEnd(0.8, 10);
        assertEquals(0, countBreaks(run(problem(all, 1, 0), costs), t));
    }

    @Test
    public void shortInteriorTrack() {
        List<Pt> t = track(0, 10, 19, 1); // interior track of 10 frames
        List<Pt> all = new ArrayList<>(t);
        all.addAll(borders(0, 59));
        ILPCosts costs = new ILPCosts();
        costs.minTrackLength = 15;
        Linker.LinkingResult<Pt> res = run(problem(all, 1, 0), costs);
        for (Pt p : t) assertFalse(res.isSelected(p)); // cannot reach the minimal length: discarded
        // same track at the start border: kept
        List<Pt> tb = track(0, 0, 9, 1);
        List<Pt> allB = new ArrayList<>(tb);
        allB.addAll(borders(0, 59));
        Linker.LinkingResult<Pt> resB = run(problem(allB, 1, 0), costs);
        for (Pt p : tb) assertTrue(resB.isSelected(p));
        assertEquals(0, countBreaks(resB, tb));
        // without object selection, hard rules are not applied
        costs.selectObjects = false;
        Linker.LinkingResult<Pt> noSel = run(problem(all, 1, 0), costs);
        for (Pt p : t) assertTrue(noSel.isSelected(p));
    }

    @Test
    public void trackLengthBorders() {
        // interior track of 10 frames, min length 15: discarded with the default borders (first / last frames)
        List<Pt> t = track(0, 10, 19, 1);
        List<Pt> all = new ArrayList<>(t);
        all.addAll(borders(0, 59));
        ILPCosts costs = new ILPCosts();
        costs.minTrackLength = 15;
        for (Pt p : t) assertFalse(run(problem(all, 1, 0), costs).isSelected(p));
        // its first object is at a track-length start border (e.g. the bacterium containing it has no previous bacterium): kept
        LinkingProblem<Pt> pb = problem(all, 1, 0);
        pb.setTrackLengthBorderInfo(bacmman.processing.linking.BorderInfo.or(pb.getBorderInfo(), new bacmman.processing.linking.BorderInfo<Pt>() {
            public boolean isStartBorder(Pt o) {return o == t.get(0);}
            public boolean isEndBorder(Pt o) {return false;}
        }));
        Linker.LinkingResult<Pt> resB = run(pb, costs);
        for (Pt p : t) assertTrue(resB.isSelected(p));
        assertEquals(0, countBreaks(resB, t));
        // a track at the first frame, with no relaxation (symmetric constraint): discarded
        List<Pt> tb = track(0, 0, 9, 1);
        List<Pt> allB = new ArrayList<>(tb);
        allB.addAll(borders(0, 59));
        LinkingProblem<Pt> pn = problem(allB, 1, 0).setTrackLengthBorderInfo(bacmman.processing.linking.BorderInfo.none());
        for (Pt p : tb) assertFalse(run(pn, costs).isSelected(p));
        // soft cost: only the too-short part is relaxed at a border
        costs.minTrackLength = 0;
        costs.trackLength = TrackLengthDistribution.gaussian(20, 3, 60);
        assertTrue(ILPSolverTestUtils.cost(costs, 10, false) > 1);
        assertEquals(0, ILPSolverTestUtils.cost(costs, 10, true), 1e-9);
        assertTrue(ILPSolverTestUtils.cost(costs, 40, true) > 1);
    }

    @Test
    public void hardMaxLength() {
        List<Pt> t = track(0, 0, 29, 1);
        ILPCosts costs = new ILPCosts();
        costs.maxTrackLength = 20;
        Linker.LinkingResult<Pt> res = run(problem(t, 1, 0), costs);
        assertEquals(1, countBreaks(res, t));
        for (Pt p : t) assertTrue(res.isSelected(p));
    }

    @Test
    public void lengthCostOfInteriorTracks() {
        // interior track of 10 frames with expected length 20: pays the too-short cost, but is still kept (objects are rewarded)
        List<Pt> t = track(0, 10, 19, 1);
        List<Pt> all = new ArrayList<>(t);
        all.addAll(borders(0, 59));
        ILPCosts costs = new ILPCosts();
        costs.trackLength = TrackLengthDistribution.gaussian(20, 3, 60);
        Linker.LinkingResult<Pt> res = run(problem(all, 1, 0), costs);
        assertEquals(0, countBreaks(res, t));
        for (Pt p : t) assertTrue(res.isSelected(p));
        assertEquals(0, ILPSolverTestUtils.cost(costs, 20, false), 1e-9);
        assertTrue(ILPSolverTestUtils.cost(costs, 10, false) > 1);
        assertEquals(0, ILPSolverTestUtils.cost(costs, 10, true), 1e-9);
    }

    @Test
    public void minHighQualityObjects() {
        List<Pt> lq = track(0, 0, 4, 0.5);
        List<Pt> mixed = track(10, 0, 4, 0.5);
        Pt hq = new Pt(2, 10, 2);
        mixed.set(2, hq);
        List<Pt> all = new ArrayList<>(lq);
        all.addAll(mixed);
        ILPCosts costs = new ILPCosts();
        Linker.LinkingResult<Pt> noRule = run(problem(all, 1, 0), costs);
        for (Pt p : lq) assertTrue(noRule.isSelected(p));
        costs.minHighQualityObjects = 1;
        Linker.LinkingResult<Pt> res = run(problem(all, 1, 0), costs);
        for (Pt p : lq) assertFalse(res.isSelected(p));
        for (Pt p : mixed) assertTrue(res.isSelected(p));
        assertEquals(0, countBreaks(res, mixed));
    }

    @Test
    public void minMeanQuality() {
        List<Pt> t = Arrays.asList(new Pt(0, 0, 2), new Pt(1, 0, 0.2), new Pt(2, 0, 0.2));
        ILPCosts costs = new ILPCosts();
        costs.qualityWeight = 0.1; // low-quality objects are still rewarded
        Linker.LinkingResult<Pt> noRule = run(problem(t, 1, 0), costs);
        assertEquals(3, t.stream().filter(noRule::isSelected).count());
        costs.minMeanQuality = 1;
        Linker.LinkingResult<Pt> res = run(problem(t, 1, 0), costs);
        List<Pt> kept = t.stream().filter(res::isSelected).collect(Collectors.toList());
        // each kept track must have a mean quality ≥ 1: the high-quality object with one low-quality object at most
        assertTrue(res.isSelected(t.get(0)));
        double meanLinked = kept.stream().filter(p -> p.equals(t.get(0)) || t.get(0).equals(res.graph.getPrevious(p))).mapToDouble(p -> p.quality).average().getAsDouble();
        assertTrue(meanLinked >= 1);
        assertFalse(t.get(1).equals(res.graph.getPrevious(t.get(2))));
    }

    @Test
    public void lowQualityExtremityWithGap() {
        Pt lq = new Pt(0, 0, 0.5);
        List<Pt> all = new ArrayList<>(Collections.singletonList(lq));
        all.addAll(track(0, 2, 4, 1));
        ILPCosts costs = new ILPCosts();
        assertEquals(lq, run(problem(all, 1, 1), costs).graph.getPrevious(all.get(1)));
        costs.forbidLowQualityGapExtremities = true;
        assertNull(run(problem(all, 1, 1), costs).graph.getPrevious(all.get(1)));
    }

    @Test
    public void splitEndsTrack() {
        // mother track of 10 frames then two daughters of 10 frames: with a hard max of 10, the split is the only way to keep all links
        List<Pt> all = new ArrayList<>(track(0, 0, 9, 1));
        List<Pt> d1 = track(-0.3, 10, 19, 1), d2 = track(0.3, 10, 19, 1);
        all.addAll(d1);
        all.addAll(d2);
        ILPCosts costs = new ILPCosts();
        costs.maxTrackLength = 10;
        costs.splitCost = 0.1;
        LinkingProblem<Pt> p = problem(all, 1, 0).setSplitAndMerge(true, false);
        Linker.LinkingResult<Pt> res = run(p, costs);
        assertEquals(2, res.graph.getAllNexts(all.get(9)).size());
        assertEquals(0, countBreaks(res, d1));
        assertEquals(0, countBreaks(res, d2));
    }
}
