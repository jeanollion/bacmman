package bacmman.plugins.thresholders;

import bacmman.image.Histogram;
import bacmman.image.HistogramFactory;
import bacmman.image.HistogramFactory.BIN_SIZE_METHOD;
import bacmman.plugins.plugins.thresholders.BackgroundFit;
import org.junit.Test;

import java.util.Random;
import java.util.stream.DoubleStream;

import static org.junit.Assert.assertEquals;

public class BackgroundFitTest {

    /**
     * Background N(100, 5) with 10% foreground, integer values or repeated values (integer values minus a local mean, for which SHIMAZAKI_SHINOMOTO selects very small bins): the estimation must not depend on the bin size method
     */
    @Test
    public void meanAndSigma() {
        for (boolean repeated : new boolean[]{false, true}) {
            Random r = new Random(4);
            double[] v = new double[50000];
            for (int i = 0; i < v.length; ++i) {
                v[i] = Math.rint(r.nextDouble() < 0.1 ? 140 + 10 * r.nextGaussian() : 100 + 5 * r.nextGaussian());
                if (repeated) v[i] -= Math.rint(100 * r.nextDouble()) / 25 - 2; // centered offset, sd ~1.15
            }
            double sd = repeated ? Math.sqrt(25 + 1 / 12. + 4 * 4 / 12.) : 5;
            for (BIN_SIZE_METHOD m : new BIN_SIZE_METHOD[]{BIN_SIZE_METHOD.MAIN_PEAK, BIN_SIZE_METHOD.SHIMAZAKI_SHINOMOTO, BIN_SIZE_METHOD.FREEDMAN_DIACONIS_SHORTH}) {
                Histogram h = HistogramFactory.getHistogram(() -> DoubleStream.of(v), m);
                double[] ms = new double[2];
                BackgroundFit.backgroundFit(h, 10, ms);
                assertEquals(m + (repeated ? " repeated" : "") + " mean (bin size: " + h.getBinSize() + ")", 100, ms[0], 0.3);
                assertEquals(m + (repeated ? " repeated" : "") + " sd (bin size: " + h.getBinSize() + ")", sd, ms[1], 0.3);
            }
        }
    }
}
