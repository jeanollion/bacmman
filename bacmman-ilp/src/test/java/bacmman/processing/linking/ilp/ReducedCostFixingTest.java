package bacmman.processing.linking.ilp;

import bacmman.processing.linking.CandidateGraph;
import bacmman.processing.linking.LinkingProblem;
import bacmman.processing.linking.ilp.ILPLinkerTest.Pt;
import org.junit.Assume;
import org.junit.Test;

import java.util.*;

import static bacmman.processing.linking.ilp.ILPLinkerTest.problem;
import static org.junit.Assert.*;

/**
 * The LP-based reduced-cost fixing of the compact model must not change the optimum
 */
public class ReducedCostFixingTest {
    static double[] solve(LinkingProblem<Pt> p, ILPCosts costs, boolean presolve, double timeLimit) {
        CandidateGraph<Pt> g = new CandidateGraph<>(p, false);
        ILPSolver<Pt> s = new ILPSolver<>(g, costs).setLPPresolve(presolve).setLPPresolveMinNodes(10);
        s.setNumThreads(2).setTimeLimit(timeLimit);
        long t0 = System.currentTimeMillis();
        s.solve();
        return new double[]{s.getObjective(), System.currentTimeMillis() - t0};
    }

    @Test
    public void sameOptimum() {
        Random r = new Random(7);
        for (int i = 0; i < 6; ++i) {
            List<Pt> pts = ColumnGenerationTest.randomProblem(r, 8, 12, 0.8); // ambiguous but small enough for the reference solve
            ILPCosts costs = new ILPCosts();
            costs.splitCost = 0.3;
            boolean merge = i % 2 == 0;
            double[] w = solve(problem(pts, 1.5, 1).setSplitAndMerge(true, merge), costs, true, 60);
            double[] wo = solve(problem(pts, 1.5, 1).setSplitAndMerge(true, merge), costs, false, 60);
            System.out.println(String.format("RCF problem %d objects=%d merge=%b: presolve %.3f (%.0fms) / reference %.3f (%.0fms)", i, pts.size(), merge, w[0], w[1], wo[0], wo[1]));
            double with = w[0], without = wo[0];
            assertEquals("problem " + i, without, with, 0.05); // rounded (CP-SAT) vs exact (evaluated) costs
            assertTrue("problem " + i + ": presolve better than the optimum", with >= without - 0.05);
        }
    }

    /**
     * Timing on a dense problem (~700 objects) that CP-SAT alone does not solve in 20 min. Only run with -Dilp.bench=true
     */
    @Test
    public void denseTiming() {
        Assume.assumeTrue(Boolean.getBoolean("ilp.bench"));
        Random r = new Random(7);
        List<Pt> pts = ColumnGenerationTest.randomProblem(r, 40, 20, 0.8);
        ILPCosts costs = new ILPCosts();
        costs.splitCost = 0.3;
        for (boolean merge : new boolean[]{false, true}) {
            double[] res = solve(problem(pts, 1.5, 1).setSplitAndMerge(true, merge), costs, true, 0);
            System.out.println(String.format("BENCH dense objects=%d merge=%b presolve: objective=%.3f time=%.0fms", pts.size(), merge, res[0], res[1]));
            double[] ref = solve(problem(pts, 1.5, 1).setSplitAndMerge(true, merge), costs, false, 60);
            System.out.println(String.format("BENCH dense objects=%d merge=%b no presolve (60 s limit): objective=%.3f time=%.0fms", pts.size(), merge, ref[0], ref[1]));
        }
    }
}
