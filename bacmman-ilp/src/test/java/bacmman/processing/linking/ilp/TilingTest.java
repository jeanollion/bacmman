package bacmman.processing.linking.ilp;

import bacmman.data_structure.GraphObject;
import bacmman.data_structure.Region;
import bacmman.data_structure.Voxel;
import bacmman.processing.linking.CandidateGraph;
import bacmman.processing.linking.LinkingProblem;
import bacmman.processing.linking.TrackLengthDistribution;
import bacmman.processing.matching.GraphObjectMapper;
import org.junit.Test;

import java.util.*;

import static org.junit.Assert.*;

/**
 * Tiled versus whole-problem solutions on synthetic 2D problems (random walks with divisions, false positives and missing objects): validity of the assembled solution, cost and agreement of decisions (differences are expected near seams only)
 */
public class TilingTest {
    /** 2D point with a quality */
    static class P implements GraphObject<P> {
        final int frame, id;
        final double x, y, quality;
        P(int id, int frame, double x, double y, double quality) {this.id = id; this.frame = frame; this.x = x; this.y = y; this.quality = quality;}
        @Override public int getFrame() {return frame;}
        @Override public int compareTo(P o) {
            int c = Integer.compare(frame, o.frame);
            return c != 0 ? c : Integer.compare(id, o.id);
        }
        @Override public String toString() {return "F" + frame + ":(" + x + "," + y + ")";}
    }

    /**
     * @param size field size; cells start uniformly, move by a random walk (sd {@param step} per frame), divide with probability {@param divProba} per frame (daughters at ±3 px), are missed with probability 0.05; false positives (low quality): 5 % of the objects
     */
    static List<P> randomField(Random r, int nCells, int nFrames, double size, double step, double divProba) {
        List<P> pts = new ArrayList<>();
        List<double[]> cells = new ArrayList<>();
        for (int c = 0; c < nCells; ++c) cells.add(new double[]{r.nextDouble() * size, r.nextDouble() * size});
        int id = 0;
        for (int f = 0; f < nFrames; ++f) {
            List<double[]> next = new ArrayList<>();
            for (double[] c : cells) {
                if (c[0] < 0 || c[0] > size || c[1] < 0 || c[1] > size) continue; // left the field
                if (r.nextDouble() >= 0.05) pts.add(new P(id++, f, c[0], c[1], 0.8 + 0.6 * r.nextDouble()));
                double[] n = new double[]{c[0] + r.nextGaussian() * step, c[1] + r.nextGaussian() * step};
                if (r.nextDouble() < divProba && cells.size() < 3 * nCells) {
                    double a = r.nextDouble() * Math.PI;
                    next.add(new double[]{n[0] + 3 * Math.cos(a), n[1] + 3 * Math.sin(a)});
                    next.add(new double[]{n[0] - 3 * Math.cos(a), n[1] - 3 * Math.sin(a)});
                } else next.add(n);
            }
            cells = next;
            int nFP = (int) Math.round(0.05 * cells.size());
            for (int i = 0; i < nFP; ++i) pts.add(new P(id++, f, r.nextDouble() * size, r.nextDouble() * size, 0.6 * r.nextDouble()));
        }
        return pts;
    }

    static LinkingProblem<P> problem(List<P> pts, double maxDist, int maxGap, boolean positions) {
        GraphObjectMapper<P> m = new GraphObjectMapper.GraphObjectMapperImpl<>();
        int label = 1;
        for (P p : pts) m.add(new Region(new Voxel(label, 0, 0), label++, true, 1, 1), p);
        LinkingProblem<P> pb = new LinkingProblem<P>(m, (a, b) -> (a.x - b.x) * (a.x - b.x) + (a.y - b.y) * (a.y - b.y))
                .setMaxDistance(maxDist)
                .setGaps(maxGap, maxDist)
                .setSplitAndMerge(true, false)
                .setSplitMergeDistance(1.5 * maxDist)
                .setQuality(p -> p.quality, Double.NEGATIVE_INFINITY, 0.8);
        if (positions) pb.setCandidateSearch(p -> new double[]{p.x, p.y}, 1.5 * maxDist);
        return pb;
    }

    static class Comparison {
        SolutionEvaluator.Result whole, tiled;
        int decisions, agree, nearSeam, agreeNearSeam;
        long tWhole, tTiled;
        int tiles;
        double agreement() {return agree / (double) decisions;}
        double agreementFar() {return (agree - agreeNearSeam) / (double) (decisions - nearSeam);}
        @Override public String toString() {
            return String.format(Locale.ROOT, "tiles=%d whole: %s (%dms) | tiled: %s (%dms) | cost diff %.4f (%.3f%%) | agreement %.4f (%d / %d decisions); near seams (< 1 margin): %.4f (%d decisions), elsewhere: %.4f",
                    tiles, whole, tWhole, tiled, tTiled, tiled.cost - whole.cost, 100 * (tiled.cost - whole.cost) / Math.abs(whole.cost), agreement(), agree, decisions, nearSeam == 0 ? 1 : agreeNearSeam / (double) nearSeam, nearSeam, agreementFar());
        }
    }

    static Comparison compare(CandidateGraph<P> g, java.util.function.Supplier<AbstractLinkingSolver<P>> factory, Tiling tiling) {
        Comparison c = new Comparison();
        AbstractLinkingSolver<P> whole = factory.get();
        whole.setVerbose(false);
        long t0 = System.currentTimeMillis();
        whole.solve();
        long t1 = System.currentTimeMillis();
        AbstractLinkingSolver<P> tiled = factory.get().setTiling(tiling);
        tiled.solve();
        long t2 = System.currentTimeMillis();
        c.tWhole = t1 - t0;
        c.tTiled = t2 - t1;
        SolutionEvaluator<P> ev = new SolutionEvaluator<>(tiled);
        c.whole = ev.evaluate(null, whole::isNodeSelected, whole::isEdgeSelected);
        c.tiled = ev.evaluate(null);
        c.tiles = tiled.tiledComponents.stream().mapToInt(TiledSolver::getNumTiles).sum();
        for (int v = 0; v < g.nodes.size(); ++v) {
            double sd = Double.POSITIVE_INFINITY;
            for (TiledSolver<P> ts : tiled.tiledComponents) sd = Math.min(sd, ts.seamDistance(v));
            boolean near = sd < 1;
            int[] dec = new int[]{0, 0};
            if (whole.isNodeSelected(v) == tiled.isNodeSelected(v)) ++dec[0];
            ++dec[1];
            for (int e : g.outgoing(v)) {
                if (!whole.isEdgeSelected(e) && !tiled.isEdgeSelected(e)) continue; // count only links selected in one of the solutions
                ++dec[1];
                if (whole.isEdgeSelected(e) == tiled.isEdgeSelected(e)) ++dec[0];
            }
            c.decisions += dec[1];
            c.agree += dec[0];
            if (near) {
                c.nearSeam += dec[1];
                c.agreeNearSeam += dec[0];
            }
        }
        return c;
    }

    /** -Dtiling.only=name1,name2: runs only these tests */
    static void only(String name) {
        String only = System.getProperty("tiling.only");
        org.junit.Assume.assumeTrue(only == null || Arrays.asList(only.split(",")).contains(name));
    }

    static ILPCosts costs() {
        ILPCosts c = new ILPCosts();
        c.splitCost = 0.5;
        return c;
    }

    void check(Comparison c, double maxRelCostDiff, double minAgreement) {
        check(c, maxRelCostDiff, minAgreement, true);
    }

    /**
     * @param exactWhole the whole-problem solution is optimal (compact model): the tiled solution cannot be better
     */
    void check(Comparison c, double maxRelCostDiff, double minAgreement, boolean exactWhole) {
        System.out.println("TILING " + c);
        assertTrue("tiling did not happen", c.tiles > 1);
        assertEquals("structure violations: " + c.tiled, 0, c.tiled.structureViolations);
        assertEquals("track-rule violations: " + c.tiled, c.whole.trackRuleViolations, c.tiled.trackRuleViolations);
        if (exactWhole) assertTrue("tiled solution better than the optimum: " + c, c.tiled.cost >= c.whole.cost - 1e-2 * Math.max(1, c.whole.objects * 1e-3));
        assertTrue("cost difference too large: " + c, (c.tiled.cost - c.whole.cost) <= maxRelCostDiff * Math.abs(c.whole.cost));
        assertTrue("agreement too low: " + c, c.agreement() >= minAgreement);
    }

    /**
     * Compact model, spatial and temporal tiles (manual sizes)
     */
    @Test
    public void compactSpaceTime() {
        only("compactSpaceTime");
        Random r = new Random(10);
        List<P> pts = randomField(r, 250, 30, 300, 1.5, 0.01);
        CandidateGraph<P> g = new CandidateGraph<>(problem(pts, 5, 1, true), false);
        System.out.println("TILING compactSpaceTime: " + g.nodes.size() + " objects, " + g.edges.size() + " links");
        Tiling t = Tiling.manual(80, 10);
        Comparison c = compare(g, () -> new ILPSolver<>(g, costs()).setNumThreads(4), t);
        check(c, 0.005, 0.99);
    }

    /**
     * Compact model without positions: temporal tiles only
     */
    @Test
    public void compactTimeOnly() {
        only("compactTimeOnly");
        Random r = new Random(11);
        List<P> pts = randomField(r, 150, 40, 250, 1.5, 0.01);
        CandidateGraph<P> g = new CandidateGraph<>(problem(pts, 5, 1, false), false);
        System.out.println("TILING compactTimeOnly: " + g.nodes.size() + " objects, " + g.edges.size() + " links");
        Comparison c = compare(g, () -> new ILPSolver<>(g, costs()).setNumThreads(4), Tiling.manual(0, 8));
        check(c, 0.005, 0.99);
    }

    /**
     * Automatic dimensions with a small target, and self-check
     */
    @Test
    public void compactAutomatic() {
        only("compactAutomatic");
        Random r = new Random(12);
        List<P> pts = randomField(r, 250, 30, 300, 1.5, 0.01);
        CandidateGraph<P> g = new CandidateGraph<>(problem(pts, 5, 1, true), false);
        System.out.println("TILING compactAutomatic: " + g.nodes.size() + " objects, " + g.edges.size() + " links");
        Comparison c = compare(g, () -> new ILPSolver<>(g, costs()).setNumThreads(4), Tiling.automatic().setTargetLinks(3000).setSelfCheck(true));
        check(c, 0.005, 0.99);
    }

    /**
     * Column generation with track-length cost and hard rules: inherited track states across seams
     */
    @Test
    public void columnGenerationTrackLength() {
        only("columnGenerationTrackLength");
        Random r = new Random(13);
        List<P> pts = randomField(r, 60, 30, 160, 0.8, 0.02);
        CandidateGraph<P> g = new CandidateGraph<>(problem(pts, 3.5, 1, true), false);
        System.out.println("TILING columnGenerationTrackLength: " + g.nodes.size() + " objects, " + g.edges.size() + " links");
        ILPCosts costs = costs();
        costs.trackLength = TrackLengthDistribution.gaussian(25, 8, 80);
        costs.minHighQualityObjects = 1;
        costs.maxTrackLength = 60;
        Tiling t = Tiling.manual(25, 0);
        Comparison c = compare(g, () -> new ColumnGenerationSolver<>(g, costs).setNumThreads(4).setTimeLimit(60), t);
        check(c, 0.02, 0.97, false); // column generation is a heuristic (and has a time limit here): the tiled solution can be better
        // temporal tiles: tracks cross window ends
        Comparison ct = compare(g, () -> new ColumnGenerationSolver<>(g, costs).setNumThreads(4).setTimeLimit(60), Tiling.manual(0, 10).setMargins(Double.NaN, 6)); // windows shorter than the expected track length (25)
        check(ct, 0.03, 0.97, false);
    }

    /**
     * Compact model with track-level terms (hard rules, maximal length) inside temporal tiles
     */
    @Test
    public void compactTrackRules() {
        only("compactTrackRules");
        Random r = new Random(14);
        List<P> pts = randomField(r, 30, 30, 120, 1.0, 0.0);
        CandidateGraph<P> g = new CandidateGraph<>(problem(pts, 4, 0, true), false);
        System.out.println("TILING compactTrackRules: " + g.nodes.size() + " objects, " + g.edges.size() + " links");
        ILPCosts costs = costs();
        costs.minHighQualityObjects = 2;
        costs.minTrackLength = 3; // few age states: the compact model with long age ranges is too slow for a whole-problem reference
        Comparison c = compare(g, () -> new ILPSolver<>(g, costs).setNumThreads(4), Tiling.manual(0, 8));
        check(c, 0.03, 0.97);
    }
}
