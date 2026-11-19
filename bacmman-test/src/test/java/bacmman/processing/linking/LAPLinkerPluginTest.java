package bacmman.processing.linking;

import bacmman.data_structure.GraphObject;
import bacmman.data_structure.Region;
import bacmman.data_structure.Voxel;
import bacmman.plugins.Linker;
import bacmman.plugins.plugins.linkers.LAPLinkerPlugin;
import bacmman.processing.matching.GraphObjectMapper;
import org.junit.Test;

import java.util.*;

import static org.junit.Assert.*;

public class LAPLinkerPluginTest {
    /** point on a line */
    static class Pt implements GraphObject<Pt> {
        final int frame;
        final double x;
        Pt(int frame, double x) {this.frame = frame; this.x = x;}
        @Override public int getFrame() {return frame;}
        @Override public int compareTo(Pt o) {
            int c = Integer.compare(frame, o.frame);
            return c != 0 ? c : Double.compare(x, o.x);
        }
        @Override public String toString() {return "F" + frame + ":" + x;}
    }

    static GraphObjectMapper<Pt> mapper(List<Pt> points) {
        GraphObjectMapper<Pt> m = new GraphObjectMapper.GraphObjectMapperImpl<>();
        int label = 1;
        for (Pt p : points) m.add(new Region(new Voxel(label, 0, 0), label++, true, 1, 1), p);
        return m;
    }

    static LinkingProblem<Pt> problem(List<Pt> points, double maxDist, int maxGap) {
        return new LinkingProblem<>(mapper(points), (a, b) -> (a.x - b.x) * (a.x - b.x))
                .setMaxDistance(maxDist)
                .setGaps(maxGap, maxDist);
    }

    @Test
    public void twoParallelTracks() {
        List<Pt> pts = new ArrayList<>();
        for (int f = 0; f < 5; ++f) {
            pts.add(new Pt(f, f * 0.5));
            pts.add(new Pt(f, 10 + f * 0.5));
        }
        Linker.LinkingResult<Pt> res = new LAPLinkerPlugin().link(problem(pts, 2, 0));
        assertEquals(8, res.graph.edgeCount());
        for (Pt p : pts) {
            if (p.frame == 0) continue;
            Pt prev = res.graph.getPrevious(p);
            assertNotNull(prev);
            assertEquals(p.frame - 1, prev.frame);
            assertTrue(Math.abs(prev.x - p.x) < 1);
        }
    }

    @Test
    public void gapClosing() {
        List<Pt> pts = new ArrayList<>(Arrays.asList(new Pt(0, 0), new Pt(1, 0.2), new Pt(3, 0.4), new Pt(4, 0.5)));
        Linker.LinkingResult<Pt> noGap = new LAPLinkerPlugin().link(problem(pts, 1, 0));
        assertEquals(2, noGap.graph.edgeCount());
        Linker.LinkingResult<Pt> gap = new LAPLinkerPlugin().link(problem(pts, 1, 1));
        assertEquals(3, gap.graph.edgeCount());
        assertEquals(pts.get(1), gap.graph.getPrevious(pts.get(2)));
    }

    @Test
    public void minQualityRemovesObjects() {
        List<Pt> pts = Arrays.asList(new Pt(0, 0), new Pt(1, 0.1), new Pt(2, 0.2));
        Map<Pt, Double> quality = new HashMap<>();
        quality.put(pts.get(0), 1.);
        quality.put(pts.get(1), 0.);
        quality.put(pts.get(2), 1.);
        LinkingProblem<Pt> p = problem(pts, 1, 1).setQuality(quality::get, 0.5, 0.5);
        Linker.LinkingResult<Pt> res = new LAPLinkerPlugin().link(p);
        assertEquals(1, res.graph.edgeCount());
        assertEquals(pts.get(0), res.graph.getPrevious(pts.get(2)));
    }
}
