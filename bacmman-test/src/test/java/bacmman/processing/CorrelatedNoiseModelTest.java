package bacmman.processing;

import bacmman.image.*;
import org.junit.Test;

import java.util.Random;

import static org.junit.Assert.*;

public class CorrelatedNoiseModelTest {

    static CorrelatedNoiseModel.Accumulator acc(CorrelatedNoiseModel model, int seed) {
        Image im = model.simulate(300, 300, 1, null, new Random(seed));
        CorrelatedNoiseModel.Accumulator acc = new CorrelatedNoiseModel.Accumulator();
        acc.add(im, new BlankMask(im), 0, 1, 10);
        return acc;
    }

    /** the parameters are not identifiable for small τ (smoothing below ~0.5 pixel is nearly white), what matters is the correlation of the simulated noise: the noise simulated from the fitted model has the same autocorrelation */
    @Test
    public void reproducesCorrelation() {
        for (CorrelatedNoiseModel m : new CorrelatedNoiseModel[]{new CorrelatedNoiseModel(0, 0.65), new CorrelatedNoiseModel(0.8, 0.7), new CorrelatedNoiseModel(0.3, 1.5), new CorrelatedNoiseModel(1, 1)}) {
            CorrelatedNoiseModel.Accumulator a = acc(m, 2);
            CorrelatedNoiseModel f = a.fit();
            CorrelatedNoiseModel.Accumulator b = acc(f, 5);
            for (int[] d : new int[][]{{1, 0}, {0, 1}, {1, 1}, {2, 0}, {2, 1}, {3, 0}}) assertEquals(m + " fitted: " + f + " offset " + d[0] + ";" + d[1], a.rho(d[0], d[1]), b.rho(d[0], d[1]), 0.02);
        }
        assertEquals("larger correlation scale", 1.5, acc(new CorrelatedNoiseModel(0.3, 1.5), 2).fit().tau, 0.15);
    }

    @Test
    public void unitSD() {
        Image im = new CorrelatedNoiseModel(0.2, 1).simulate(200, 200, 1, null, new Random(3));
        assertEquals(1, Math.sqrt(im.stream().map(v -> v * v).average().getAsDouble()), 0.05);
    }

    /** empirical model: simulated noise reproduces the measured correlation at all offsets within the radius (correlations that vanish within the radius, as on the datasets studied; a correlation still significant at the radius, e.g. τ = 1.5, is truncated: errors up to ~0.02–0.03) */
    @Test
    public void empiricalReproducesCorrelation() {
        for (CorrelatedNoiseModel m : new CorrelatedNoiseModel[]{new CorrelatedNoiseModel(0, 0.65), new CorrelatedNoiseModel(0.8, 0.7), new CorrelatedNoiseModel(0.3, 1), new CorrelatedNoiseModel(1, 1)}) {
            CorrelatedNoiseModel.Accumulator a = acc(m, 2);
            CorrelatedNoiseModel e = a.empirical();
            assertTrue(e.isEmpirical());
            CorrelatedNoiseModel.Accumulator b = acc(e, 5);
            int R = CorrelatedNoiseModel.EMPIRICAL_RADIUS;
            for (int dy = 0; dy <= R; ++dy) for (int dx = -R; dx <= R; ++dx) if (dx * dx + dy * dy <= R * R) assertEquals(m + " offset " + dx + ";" + dy, a.rho(dx, dy), b.rho(dx, dy), 0.02);
        }
    }
}
