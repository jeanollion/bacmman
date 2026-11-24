package bacmman.processing.linking.ilp;

import bacmman.processing.linking.LinkingProblem;
import bacmman.processing.linking.ilp.ILPLinkerTest.Pt;
import bacmman.utils.UnaryPair;
import org.junit.Test;

import java.util.*;

import static bacmman.processing.linking.ilp.ILPLinkerTest.problem;
import static org.junit.Assert.*;

public class StructuredCostLearnerTest {
    /**
     * A true track at x = 0 (frames 0..9, log-odds 1, except a faint true spot at frame 5 with log-odds -1) and false spots (log-odds -0.5) near it; link probability from the distance
     */
    static LinkingTrainingSet<Pt> trainingSet(int n, long seed) {
        Random r = new Random(seed);
        LinkingTrainingSet<Pt> set = new LinkingTrainingSet<>();
        for (int k = 0; k < n; ++k) {
            List<Pt> pts = new ArrayList<>(), gt = new ArrayList<>();
            for (int f = 0; f < 10; ++f) {
                Pt p = new Pt(f, r.nextGaussian() * 0.1, f == 5 ? -1 : 1);
                pts.add(p);
                gt.add(p);
                if (r.nextDouble() < 0.5) pts.add(new Pt(f, 0.6 + r.nextDouble() * 0.3, -0.5)); // false spot
            }
            pts.add(new Pt(0, 1000, 3));
            pts.add(new Pt(9, 2000, 3)); // borders
            LinkingProblem<Pt> pb = problem(pts, 1, 1).setQuality(p -> p.quality, Double.NEGATIVE_INFINITY, 0);
            pb.setLinkProbability((a, b) -> {
                double d2 = (a.x - b.x) * (a.x - b.x);
                double l = 3 - 20 * d2 - 2 * (b.getFrame() - a.getFrame() - 1);
                return 1 / (1 + Math.exp(-l));
            });
            Set<UnaryPair<Pt>> links = new HashSet<>();
            for (int i = 1; i < gt.size(); ++i) links.add(new UnaryPair<>(gt.get(i - 1), gt.get(i)));
            Set<Pt> scope = new HashSet<>(pts);
            scope.removeIf(p -> p.x >= 1000);
            set.add(new LinkingTrainingSet.Instance<>(pb, scope, new HashSet<>(gt), links));
        }
        return set;
    }

    @Test
    public void featuresGiveTheObjective() {
        LinkingTrainingSet<Pt> set = trainingSet(3, 1);
        ILPCosts c = new ILPCosts();
        StructuredCostLearner.setWeights(c, new double[]{1, 0.2, 0.5, 0.1, 0.3, 0.2, 0.4, 0.6});
        for (LinkingTrainingSet.Instance<Pt> inst : set.instances) {
            ILPSolver<Pt> s = new ILPSolver<>(inst.graph, c);
            s.setNumThreads(1);
            s.solve();
            double[] phi = StructuredCostLearner.features(inst.graph, c, s.selectedNodes, s.selectedEdges);
            double[] w = StructuredCostLearner.weights(c);
            double v = 0;
            for (int k = 0; k < w.length; ++k) v += w[k] * phi[k];
            assertEquals(s.getObjective(), v, 0.01 * (1 + Math.abs(v)));
        }
    }

    @Test
    public void learningReducesErrors() {
        LinkingTrainingSet<Pt> set = trainingSet(8, 2);
        ILPCosts c = new ILPCosts();
        StructuredCostLearner.setWeights(c, new double[]{0.2, -0.5, 0.1, 0.5, 0, 0, 0.1, 0.1}); // poor initial weights: objects removed
        StructuredCostLearner.Result first = StructuredCostLearner.learn(set, c.duplicate(), 0, 1e-3, 1, 1, null);
        StructuredCostLearner.Result res = StructuredCostLearner.learn(set, c, 40, 1e-3, 1, 1, s -> System.out.println("LEARN " + s));
        assertTrue("errors " + first.trainingErrors + " -> " + res.trainingErrors, res.trainingErrors < first.trainingErrors);
        // the faint true spot inside the track is kept and linked on both sides with the learned weights
        LinkingTrainingSet.Errors e = set.evaluate(c, false, 1);
        assertTrue(e.toString(), e.fn + e.fp + e.ed + e.ea <= first.trainingErrors / 2);
    }
}
