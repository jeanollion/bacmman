package bacmman.processing.tracking_evaluation;

import bacmman.data_structure.Region;
import bacmman.data_structure.Voxel;
import org.junit.Test;

import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.*;

public class TrackGraphComparisonTest {
    static class Obj {
        final int frame;
        final Region region;
        final List<Obj> prev = new ArrayList<>(), next = new ArrayList<>();
        Obj(int frame, int x, int y, int size, int label) {
            this.frame = frame;
            Set<Voxel> vox = new HashSet<>();
            for (int i = 0; i < size; ++i) for (int j = 0; j < size; ++j) vox.add(new Voxel(x + i, y + j, 0));
            this.region = new Region(vox, label, true, 1, 1);
        }
        @Override public String toString() {return "F" + frame + "-" + region.getBounds();}
    }
    static void link(Obj a, Obj b) {
        a.next.add(b);
        b.prev.add(a);
    }
    static class Graph {
        final List<Obj> objects = new ArrayList<>();
        int label = 1;
        Obj add(int frame, int x, int y, int size) {
            Obj o = new Obj(frame, x, y, size, label++);
            objects.add(o);
            return o;
        }
        TrackGraphView<Obj> view() {
            Map<Integer, List<Obj>> byFrame = objects.stream().collect(Collectors.groupingBy(o -> o.frame));
            return new TrackGraphView<Obj>() {
                @Override public Map<Integer, ? extends Collection<Obj>> objectsByFrame() {return byFrame;}
                @Override public Stream<Obj> previous(Obj o) {return o.prev.stream();}
                @Override public Stream<Obj> next(Obj o) {return o.next.stream();}
                @Override public int frame(Obj o) {return o.frame;}
                @Override public Region region(Obj o) {return o.region;}
            };
        }
    }

    /** one track of 3 frames, then a division at frame 2 */
    static Graph dividingTrack(int divisionFrame) {
        Graph g = new Graph();
        Obj prev = g.add(0, 0, 0, 10);
        for (int f = 1; f < divisionFrame; ++f) {
            Obj o = g.add(f, 0, 0, 10);
            link(prev, o);
            prev = o;
        }
        Obj a = g.add(divisionFrame, 0, 0, 5);
        Obj b = g.add(divisionFrame, 5, 5, 5);
        link(prev, a);
        link(prev, b);
        for (int f = divisionFrame + 1; f < 5; ++f) {
            Obj a2 = g.add(f, 0, 0, 5);
            Obj b2 = g.add(f, 5, 5, 5);
            link(a, a2);
            link(b, b2);
            a = a2;
            b = b2;
        }
        return g;
    }

    TrackGraphComparison overlapComparison() {
        return new TrackGraphComparison(ObjectMatcher.overlap(0.5, 0));
    }

    @Test
    public void identicalGraphs() {
        Graph gt = dividingTrack(2);
        Graph res = dividingTrack(2);
        TrackGraphComparison.Result<Obj, Obj> r = overlapComparison().compare(gt.view(), res.view());
        assertEquals(0, r.aogm(), 0);
        assertEquals(1, r.tra(), 1e-9);
        assertEquals(1, r.getMatchedDivisions());
        assertEquals(1, r.jaccard(), 1e-9);
    }

    @Test
    public void missingLinkAndFalsePositive() {
        Graph gt = dividingTrack(2);
        Graph res = dividingTrack(2);
        Obj last = res.objects.get(res.objects.size() - 1);
        Obj beforeLast = last.prev.get(0);
        beforeLast.next.remove(last);
        last.prev.clear();
        res.add(1, 50, 50, 5); // false positive
        TrackGraphComparison.Result<Obj, Obj> r = overlapComparison().compare(gt.view(), res.view());
        assertEquals(1, r.count(TrackGraphComparison.ERROR.EA));
        assertEquals(1, r.count(TrackGraphComparison.ERROR.FP));
        assertEquals(0, r.count(TrackGraphComparison.ERROR.FN));
        assertEquals(1.5 + 1, r.aogm(), 1e-9);
    }

    @Test
    public void underSegmentation() {
        Graph gt = new Graph();
        gt.add(0, 0, 0, 5);
        gt.add(0, 5, 0, 5);
        Graph res = new Graph();
        res.add(0, 0, 0, 10); // covers both
        TrackGraphComparison.Result<Obj, Obj> r = overlapComparison().compare(gt.view(), res.view());
        assertEquals(1, r.count(TrackGraphComparison.ERROR.NS));
        assertEquals(0, r.count(TrackGraphComparison.ERROR.FN));
        assertEquals(0, r.count(TrackGraphComparison.ERROR.FP));
    }

    @Test
    public void wrongLinkTypeAndExtraLink() {
        Graph gt = new Graph();
        Obj g0 = gt.add(0, 0, 0, 5), g1 = gt.add(1, 0, 0, 5);
        gt.add(1, 20, 0, 5);
        link(g0, g1);
        Graph res = new Graph();
        Obj p0 = res.add(0, 0, 0, 5), p1 = res.add(1, 0, 0, 5), p2 = res.add(1, 20, 0, 5);
        link(p0, p1);
        link(p0, p2); // wrong division
        TrackGraphComparison.Result<Obj, Obj> r = overlapComparison().compare(gt.view(), res.view());
        assertEquals(1, r.count(TrackGraphComparison.ERROR.ED));
        assertEquals(1, r.count(TrackGraphComparison.ERROR.EC)); // p0->p1 is a division link, g0->g1 a continuation
        assertEquals(0, r.count(TrackGraphComparison.ERROR.EA));
        assertEquals(1, r.getWrongDivisions().size());
    }

    @Test
    public void divisionTolerance() {
        Graph gt = dividingTrack(2);
        Graph res = dividingTrack(3);
        TrackGraphComparison.Result<Obj, Obj> r0 = overlapComparison().setDivisionTolerance(0).compare(gt.view(), res.view());
        assertEquals(0, r0.getMatchedDivisions());
        TrackGraphComparison.Result<Obj, Obj> r1 = overlapComparison().setDivisionTolerance(1).compare(gt.view(), res.view());
        assertEquals(1, r1.getMatchedDivisions());
    }

    @Test
    public void distanceMatching() {
        Graph gt = new Graph();
        gt.add(0, 0, 0, 3);
        gt.add(0, 10, 0, 3);
        Graph res = new Graph();
        res.add(0, 2, 0, 3); // shifted by 2 pixels: no CTC overlap match
        res.add(0, 30, 0, 3);
        TrackGraphComparison.Result<Obj, Obj> overlap = overlapComparison().compare(gt.view(), res.view());
        assertEquals(2, overlap.count(TrackGraphComparison.ERROR.FN));
        TrackGraphComparison.Result<Obj, Obj> center = new TrackGraphComparison(ObjectMatcher.distance(ObjectMatcher.MODE.CENTER_TO_CENTER, 3, false)).compare(gt.view(), res.view());
        assertEquals(1, center.count(TrackGraphComparison.ERROR.FN));
        assertEquals(1, center.count(TrackGraphComparison.ERROR.FP));
        TrackGraphComparison.Result<Obj, Obj> border = new TrackGraphComparison(ObjectMatcher.distance(ObjectMatcher.MODE.BORDER_TO_BORDER, 0, false)).compare(gt.view(), res.view());
        assertEquals(1, border.count(TrackGraphComparison.ERROR.FN)); // first pair overlaps: border distance 0
    }
}
