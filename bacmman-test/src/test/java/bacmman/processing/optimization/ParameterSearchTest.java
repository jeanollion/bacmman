package bacmman.processing.optimization;

import bacmman.plugins.ParameterSearch;
import bacmman.plugins.plugins.optimization.CompassParameterSearch;
import bacmman.plugins.plugins.optimization.RandomParameterSearch;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

public class ParameterSearchTest {
    static List<TunableParameter> params(double[] v) {
        return Arrays.asList(new TunableParameter("x", 0, 10, false, false, () -> v[0], x -> v[0] = x), new TunableParameter("y", 0.01, 100, true, false, () -> v[1], x -> v[1] = x));
    }

    static double score(double[] v) {
        return Math.pow(v[0] - 3, 2) + Math.pow(Math.log10(v[1]) - 1, 2); // minimum: x=3, y=10
    }

    void check(ParameterSearch search, int budget) {
        double[] v = new double[]{8, 0.1};
        List<CompassSearch.Evaluation> h = search.minimize(params(v), p -> score(v), budget, s -> {});
        assertTrue("budget respected: " + h.size(), h.size() <= budget + 1);
        assertEquals("best last", h.stream().mapToDouble(e -> e.score).min().getAsDouble(), h.get(h.size() - 1).score, 1e-12);
        assertEquals("parameters set to the best values", h.get(h.size() - 1).score, score(v), 1e-9);
        assertEquals(3, v[0], 0.3);
        assertEquals(10, v[1], 2.5);
    }

    @Test
    public void compass() {
        check(new CompassParameterSearch(), 200);
    }

    @Test
    public void random() {
        check(new RandomParameterSearch(), 200);
    }

    @Test
    public void cancellationPropagates() {
        double[] v = new double[]{8, 0.1};
        int[] count = new int[1];
        for (ParameterSearch s : new ParameterSearch[]{new CompassParameterSearch(), new RandomParameterSearch()}) {
            count[0] = 0;
            try {
                s.minimize(params(v), p -> {
                    if (++count[0] > 5) throw new OptimizationCancelledException();
                    return score(v);
                }, 100, m -> {});
                fail("cancellation must propagate");
            } catch (OptimizationCancelledException e) {
                assertEquals(6, count[0]);
            }
        }
    }
}
