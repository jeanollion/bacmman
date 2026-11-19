package bacmman.processing.linking.ilp;

import bacmman.processing.linking.CandidateGraph;
import bacmman.processing.linking.LinkingProblem;
import bacmman.processing.linking.TrackLengthDistribution;
import bacmman.processing.linking.ilp.ILPLinkerTest.Pt;
import org.junit.Test;

import java.util.*;

import static bacmman.processing.linking.ilp.ILPLinkerTest.problem;
import static org.junit.Assert.*;

/**
 * Column generation versus the exact compact model on small random problems
 */
public class ColumnGenerationTest {
    /** random walks with noise, false positives (low quality) and missing objects */
    static List<Pt> randomProblem(Random r, int nTracks, int nFrames, double spacing) {
        List<Pt> pts = new ArrayList<>();
        for (int t = 0; t < nTracks; ++t) {
            double x = t * spacing;
            for (int f = 0; f < nFrames; ++f) {
                x += r.nextGaussian() * 0.2;
                if (r.nextDouble() < 0.1) continue; // missing object
                pts.add(new Pt(f, x, 0.5 + r.nextDouble()));
            }
        }
        for (int i = 0; i < nTracks * nFrames / 10; ++i) pts.add(new Pt(r.nextInt(nFrames), r.nextDouble() * nTracks * spacing, r.nextDouble())); // false positives
        return pts;
    }

    static double[] solveBoth(LinkingProblem<Pt> p, ILPCosts costs) {
        CandidateGraph<Pt> g = new CandidateGraph<>(p, false);
        ILPSolver<Pt> compact = new ILPSolver<>(g, costs);
        compact.setNumThreads(1);
        compact.solve();
        ColumnGenerationSolver<Pt> cg = new ColumnGenerationSolver<>(g, costs);
        cg.setNumThreads(1);
        cg.solve();
        return new double[]{compact.getObjective(), cg.getObjective()};
    }

    @Test
    public void sameOptimumWithoutTrackTerms() {
        Random r = new Random(1);
        for (int i = 0; i < 5; ++i) {
            List<Pt> pts = randomProblem(r, 3, 10, 1);
            ILPCosts costs = new ILPCosts();
            costs.splitCost = 0.5;
            double[] obj = solveBoth(problem(pts, 1, 1).setSplitAndMerge(true, true), costs);
            assertEquals("problem " + i, obj[0], obj[1], 1e-2); // costs are rounded to 1e-3 per term (compact) or per track (column generation)
        }
    }

    @Test
    public void sameOptimumWithTrackLength() {
        Random r = new Random(2);
        for (int i = 0; i < 5; ++i) {
            List<Pt> pts = randomProblem(r, 2, 14, 1.5);
            ILPCosts costs = new ILPCosts();
            costs.trackLength = TrackLengthDistribution.gaussian(6, 2, 20);
            costs.minHighQualityObjects = 1;
            double[] obj = solveBoth(problem(pts, 1, 1).setSplitAndMerge(true, false), costs);
            assertTrue("problem " + i + ": column generation " + obj[1] + " better than the optimum " + obj[0] + ": inconsistent costs", obj[1] >= obj[0] - 1e-2);
            assertEquals("problem " + i, obj[0], obj[1], 1e-2); // costs are rounded to 1e-3 per term (compact) or per track (column generation)
        }
    }

    @Test
    public void hardRulesAndMeanQuality() {
        Random r = new Random(3);
        for (int i = 0; i < 5; ++i) {
            List<Pt> pts = randomProblem(r, 2, 12, 1.5);
            ILPCosts costs = new ILPCosts();
            costs.minTrackLength = 3;
            costs.maxTrackLength = 8;
            costs.minMeanQuality = 0.8;
            costs.forbidLowQualityGapExtremities = true;
            double[] obj = solveBoth(problem(pts, 1, 1), costs);
            assertTrue("problem " + i + ": " + obj[1] + " < " + obj[0], obj[1] >= obj[0] - 1e-2);
            assertEquals("problem " + i, obj[0], obj[1], 1e-2); // costs are rounded to 1e-3 per term (compact) or per track (column generation)
        }
    }
}
