package bacmman.processing.linking.ilp;

import bacmman.processing.linking.CandidateGraph;
import bacmman.processing.linking.TrackLengthDistribution;
import bacmman.processing.linking.ilp.TilingTest.P;
import org.junit.Test;

import java.util.List;
import java.util.Random;

import static org.junit.Assert.*;

/**
 * Column generation must never throw when its masters are not solved (time limit): it falls back on the base (compact) solution, repaired for the hard track-level rules
 */
public class ColumnGenerationFallbackTest {
    static ILPCosts costs() {
        ILPCosts c = new ILPCosts();
        c.splitCost = 0.5;
        c.trackLength = TrackLengthDistribution.gaussian(12, 4, 40);
        c.minTrackLength = 3;
        c.maxTrackLength = 15; // shorter than many tracks of the base solution: they must be cut
        c.minHighQualityObjects = 1;
        return c;
    }

    static CandidateGraph<P> graph(long seed) {
        List<P> pts = TilingTest.randomField(new Random(seed), 40, 30, 100, 0.8, 0.02);
        return new CandidateGraph<>(TilingTest.problem(pts, 3.5, 1, true), false);
    }

    static SolutionEvaluator.Result check(String name, ColumnGenerationSolver<P> cg) {
        SolutionEvaluator.Result r = new SolutionEvaluator<>(cg).evaluate(null);
        System.out.println("FALLBACK " + name + ": fallbacks=" + cg.getFallbackCount() + " objective=" + cg.getObjective() + " " + r);
        assertEquals(name + ": structure violations", 0, r.structureViolations);
        assertEquals(name + ": track-rule violations", 0, r.trackRuleViolations);
        assertEquals(name + ": recorded objective = cost of the solution", r.cost, cg.getObjective(), 1e-2 * Math.max(1, r.objects * 1e-2));
        return r;
    }

    /**
     * Integer masters with a tiny time limit: no solution, fallback on the base solution
     */
    @Test
    public void integerMasterNotSolved() {
        CandidateGraph<P> g = graph(20);
        ColumnGenerationSolver<P> ref = new ColumnGenerationSolver<>(g, costs());
        ref.setNumThreads(4).setTimeLimit(20); // column generation with hard rules can be slow: the reference itself may use the fallback
        ref.solve();
        SolutionEvaluator.Result rr = check("reference", ref);
        ColumnGenerationSolver<P> cg = new ColumnGenerationSolver<>(g, costs());
        cg.setNumThreads(4);
        cg.masterTimeLimit = 1e-6;
        cg.solve();
        SolutionEvaluator.Result r = check("integer master time limit", cg);
        assertTrue("no component reached the integer master: test problem too easy", cg.getFallbackCount() > 0);
        assertTrue("fallback better than the reference", r.cost >= rr.cost - 1e-6);
    }

    /**
     * Tiny time limit for the whole component: the base solution is found without limit, then track generation stops at once
     */
    @Test
    public void componentTimeLimit() {
        CandidateGraph<P> g = graph(21);
        ColumnGenerationSolver<P> cg = new ColumnGenerationSolver<>(g, costs());
        cg.setNumThreads(4).setTimeLimit(1e-6);
        cg.solve();
        check("component time limit", cg);
        assertTrue(cg.getFallbackCount() > 0);
    }

    /**
     * Tiles without forced fallback (diagnostic: violations at seams)
     */
    @Test
    public void insideTilesNoFallback() {
        org.junit.Assume.assumeTrue(Boolean.getBoolean("fallback.diagnostic"));
        CandidateGraph<P> g = graph(22);
        ColumnGenerationSolver<P> cg = new ColumnGenerationSolver<>(g, costs());
        cg.setNumThreads(4).setTimeLimit(20).setTiling(Tiling.manual(30, 10).setMargins(Double.NaN, 5));
        cg.solve();
        System.out.println("FALLBACK inside tiles without forced fallback: fallbacks=" + cg.getFallbackCount() + " " + new SolutionEvaluator<>(cg).evaluate(null));
        ILPSolver<P> compact = new ILPSolver<>(g, costs());
        compact.setNumThreads(4).setTimeLimit(20).setTiling(Tiling.manual(30, 10).setMargins(Double.NaN, 5));
        compact.solve();
        System.out.println("FALLBACK inside tiles, compact model: " + new SolutionEvaluator<>(compact).evaluate(null));
    }

    /**
     * Same inside tiles (fixed objects, inherited track states)
     */
    @Test
    public void insideTiles() {
        CandidateGraph<P> g = graph(22);
        ColumnGenerationSolver<P> cg = new ColumnGenerationSolver<>(g, costs());
        cg.setNumThreads(4).setTiling(Tiling.manual(30, 10).setMargins(Double.NaN, 5));
        cg.masterTimeLimit = 1e-6;
        cg.solve();
        int tiles = cg.tiledComponents.stream().mapToInt(TiledSolver::getNumTiles).sum();
        System.out.println("FALLBACK tiles=" + tiles);
        assertTrue("tiling did not happen", tiles > 1);
        SolutionEvaluator.Result r = new SolutionEvaluator<>(cg).evaluate(null);
        System.out.println("FALLBACK inside tiles: fallbacks=" + cg.getFallbackCount() + " " + r);
        assertEquals(0, r.structureViolations);
        assertEquals(0, r.trackRuleViolations);
    }
}
