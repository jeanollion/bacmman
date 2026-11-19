package bacmman.processing.linking.ilp;

import bacmman.plugins.plugins.linkers.ILPLinker;
import bacmman.processing.linking.TrackLengthDistribution;
import bacmman.processing.linking.ilp.ILPLinkerTest.Pt;
import org.junit.Assume;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static bacmman.processing.linking.ilp.ILPLinkerTest.problem;

/**
 * Timings of the solver on synthetic problems. Only run with -Dilp.bench=true
 */
public class ILPBenchmarkTest {
    @Test
    public void softLengthScaling() {
        Assume.assumeTrue(Boolean.getBoolean("ilp.bench"));
        int threads = Integer.getInteger("ilp.threads", 1);
        int[] nTracksL = Arrays.stream(System.getProperty("ilp.tracks", "1,3").split(",")).mapToInt(Integer::parseInt).toArray();
        int[] lengthL = Arrays.stream(System.getProperty("ilp.lengths", "40,80,160").split(",")).mapToInt(Integer::parseInt).toArray();
        for (int nTracks : nTracksL) {
            for (int length : lengthL) {
                List<Pt> pts = new ArrayList<>();
                for (int t = 0; t < nTracks; ++t) for (int f = 0; f < length; ++f) pts.add(new Pt(f, t * 0.4, 1)); // tracks close to each other: one component
                ILPCosts costs = new ILPCosts();
                if (!Boolean.getBoolean("ilp.nolength")) costs.trackLength = TrackLengthDistribution.gaussian(20, 3, 60);
                costs.maxTrackLength = Integer.getInteger("ilp.maxlength", 0);
                costs.minTrackLength = Integer.getInteger("ilp.minlength", 0);
                ILPLinker linker = new ILPLinker(costs);
                long t0 = System.currentTimeMillis();
                bacmman.processing.linking.LinkingProblem<Pt> p = problem(pts, 1, 1);
                bacmman.processing.linking.CandidateGraph<Pt> g = new bacmman.processing.linking.CandidateGraph<>(p, false);
                AbstractLinkingSolver<Pt> solver = ("cg".equals(System.getProperty("ilp.method")) ? new ColumnGenerationSolver<Pt>(g, costs).setSmoothing(Double.parseDouble(System.getProperty("ilp.smoothing", "0.5"))) : new ILPSolver<Pt>(g, costs));
                solver.setNumThreads(threads).setVerbose(Boolean.getBoolean("ilp.verbose")).setTimeLimit(Double.parseDouble(System.getProperty("ilp.timelimit", "0")));
                solver.solve();
                long t1 = System.currentTimeMillis();
                System.out.println(String.format("BENCH tracks=%d length=%d objects=%d links=%d threads=%d method=%s time=%dms objective=%.3f", nTracks, length, pts.size(), g.edges.size(), threads, solver.getClass().getSimpleName(), t1 - t0, solver.getObjective()));
            }
        }
    }
}
