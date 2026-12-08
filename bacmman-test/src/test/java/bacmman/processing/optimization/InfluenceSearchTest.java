package bacmman.processing.optimization;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * One-way influence (A changes the meaning of B, e.g. smoothing scale and threshold on the smoothed image): the best B follows A. Moving A alone degrades the score, so a plain compass search stays near the initial A; with the influence declared, B is re-tuned at each move of A
 */
public class InfluenceSearchTest {
    static double[] run(boolean declared) {
        double[] v = {2, 2}; // A, B
        TunableParameter a = new TunableParameter("A", 1, 10, false, false, () -> v[0], x -> v[0] = x);
        TunableParameter b = new TunableParameter("B", 1, 10, false, false, () -> v[1], x -> v[1] = x);
        if (declared) a.influenced.add(b);
        List<TunableParameter> params = Arrays.asList(a, b);
        // best B = A; best A = 8
        List<CompassSearch.Evaluation> h = new CompassSearch(params).setMaxEvaluations(80)
                .minimize(p -> 50 * Math.pow(v[1] - v[0], 2) + Math.pow(v[0] - 8, 2));
        double best = h.get(h.size() - 1).score;
        return new double[]{v[0], v[1], best, h.size()};
    }

    @Test
    public void compensatedMovesFollowTheInfluence() {
        double[] plain = run(false), compensated = run(true);
        System.out.println("plain: A=" + plain[0] + " B=" + plain[1] + " score=" + plain[2] + " evaluations=" + plain[3]);
        System.out.println("compensated: A=" + compensated[0] + " B=" + compensated[1] + " score=" + compensated[2] + " evaluations=" + compensated[3]);
        assertTrue("better with the influence declared", compensated[2] < plain[2]);
        assertEquals("A reaches its optimum", 8, compensated[0], 1);
    }

    /**
     * Validity constraint between parameters (Min ≤ Max of a range): the optimum is on the boundary (both scores push Min up and Max down); invalid values are never evaluated, and the search reaches the boundary
     */
    @Test
    public void invalidValuesAreNotEvaluated() {
        bacmman.configuration.parameters.ArrayNumberRangeParameter range = new bacmman.configuration.parameters.ArrayNumberRangeParameter("Radii", 1, 1, 4, 0.5, 0.5, null);
        ParameterSpec min = new ParameterSpec(Arrays.asList("Radii", "Min")).setRange(0.5, 6), max = new ParameterSpec(Arrays.asList("Radii", "Max")).setRange(0.5, 6);
        bacmman.configuration.parameters.GroupParameter root = new bacmman.configuration.parameters.GroupParameter("root", range);
        List<TunableParameter> params = Arrays.asList(min.tunable(root), max.tunable(root));
        int[] invalidEvaluations = new int[1];
        List<CompassSearch.Evaluation> h = new CompassSearch(params).setMaxEvaluations(100).minimize(p -> {
            if (!range.isValid()) ++invalidEvaluations[0];
            double lo = range.getMin().getDoubleValue(), hi = range.getMax().getDoubleValue();
            return Math.pow(lo - 5, 2) + Math.pow(hi - 1, 2); // best unconstrained: Min = 5 > Max = 1
        });
        System.out.println("constrained: Min=" + range.getMin().getDoubleValue() + " Max=" + range.getMax().getDoubleValue() + " evaluations=" + (h.size() - 1));
        assertEquals("no invalid configuration evaluated", 0, invalidEvaluations[0]);
        assertTrue(range.isValid());
        assertEquals("on the boundary Min = Max = 3", 3, range.getMin().getDoubleValue(), 0.3);
        assertEquals(3, range.getMax().getDoubleValue(), 0.3);
    }
}
