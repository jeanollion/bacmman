package bacmman.processing.optimization;

import bacmman.configuration.parameters.NumberParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.plugins.plugins.optimization.RandomParameterSearch;
import org.junit.Test;

import java.util.*;

import static org.junit.Assert.*;

/**
 * Score tolerance: with a score that is flat around its minimum (counts of objects), the best evaluation depends on the random seed; the center of the region within the tolerance is reproducible
 */
public class ScoreToleranceTest {
    /** plateau centered on (2, 5) (x in [1.5, 2.5], y in [3.75, 6.25]: 6% of the ranges), with a staircase (counts) outside */
    static double score(double x, double y) {
        double d = Math.max(Math.abs(x - 2), Math.abs(y - 5) / 2.5);
        return d < 0.5 ? 0.5 : 0.5 + Math.floor((d - 0.5) * 20) * 0.05;
    }

    static double[] run(int seed, double tolerance) {
        double[] v = {1, 1};
        List<TunableParameter> params = Arrays.asList(new TunableParameter("x", 0, 4, false, false, () -> v[0], d -> v[0] = d), new TunableParameter("y", 0, 10, false, false, () -> v[1], d -> v[1] = d));
        RandomParameterSearch rs = new RandomParameterSearch();
        for (Parameter p : rs.getParameters()) if (p.getName().equals("Random Seed")) ((NumberParameter<?>) p).setValue(seed);
        java.util.function.ToDoubleFunction<List<TunableParameter>> f = p -> score(v[0], v[1]);
        List<CompassSearch.Evaluation> h = rs.minimize(params, f, 80, s -> {});
        ProcessingOptimizer.centerOnPlateau(params, h, f, s -> {}, tolerance);
        assertEquals("on the plateau", 0.5, score(v[0], v[1]), 1e-9);
        return v.clone();
    }

    static double spread(double tolerance, int coord) {
        DoubleSummaryStatistics st = new DoubleSummaryStatistics();
        for (int seed = 0; seed < 8; ++seed) st.accept(run(seed, tolerance)[coord]);
        return st.getMax() - st.getMin();
    }

    @Test
    public void centeredValuesAreReproducible() {
        double without = spread(0, 0), with = spread(0.01, 0);
        System.out.println("spread of x over 8 seeds: without tolerance " + without + ", with tolerance " + with);
        assertTrue("without tolerance: arbitrary point of the plateau", without > 0.2);
        assertTrue("with tolerance: close to the center", with < without / 2);
        for (int seed = 0; seed < 8; ++seed) {
            double[] c = run(seed, 0.01);
            assertEquals(2, c[0], 0.25);
            assertEquals(5, c[1], 0.6);
        }
    }
}
