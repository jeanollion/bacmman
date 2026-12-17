package bacmman.plugins.thresholders;

import bacmman.image.Histogram;
import bacmman.image.HistogramFactory;
import bacmman.image.HistogramBinning;
import bacmman.image.HistogramFactory.BIN_SIZE_METHOD;
import bacmman.plugins.plugins.thresholders.ModeFit;
import bacmman.utils.JSONUtils;
import org.json.simple.JSONArray;
import org.json.simple.JSONValue;
import org.junit.Test;

import java.util.Arrays;
import java.util.Random;
import java.util.stream.DoubleStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ModeFitTest {

    /**
     * Background with integer values (camera), foreground, and a border of zeros and small non-integer values (stabilization + rotation)
     */
    static double[] values(double bg, double sd, double borderFraction, boolean border) {
        Random r = new Random(0);
        int N = 260000;
        double[] v = new double[N];
        for (int i = 0; i < N; ++i) {
            double p = r.nextDouble();
            if (p < 0.05) v[i] = Math.rint(2 * bg + 0.3 * bg * r.nextGaussian());
            else if (border && p < 0.05 + borderFraction) v[i] = r.nextDouble() < 0.5 ? 0 : 5 * r.nextDouble();
            else v[i] = Math.rint(bg + sd * r.nextGaussian());
        }
        return v;
    }

    static void check(double[] v, double bg, double sd) {
        for (BIN_SIZE_METHOD m : new BIN_SIZE_METHOD[]{BIN_SIZE_METHOD.MAIN_PEAK, BIN_SIZE_METHOD.SHIMAZAKI_SHINOMOTO, BIN_SIZE_METHOD.FREEDMAN_DIACONIS_SHORTH, BIN_SIZE_METHOD.NBINS_256}) {
            Histogram h = HistogramFactory.getHistogram(() -> DoubleStream.of(v), m);
            double[] ms = ModeFit.fit(h);
            assertEquals(m + " mean (bin size: " + h.getBinSize() + ")", bg, ms[0], 0.2 * sd);
            assertEquals(m + " sd (bin size: " + h.getBinSize() + ")", sd, ms[1], 0.2 * sd);
        }
    }

    @Test
    public void noBorder() {
        check(values(1000, 30, 0, false), 1000, 30);
        check(values(150, 8, 0, false), 150, 8);
    }

    /**
     * Fit on the values with a dense foreground (the median is outside the background peak): the fit must be initialized on the background peak (mode), also when the foreground is the majority but wider
     */
    @Test
    public void valuesDenseForeground() {
        double[][] fgs = {{0.45, 40, 10}, {0.55, 80, 20}}; // fraction, mean, sd (background: N(0, 10))
        for (double[] fg : fgs) {
            Random r = new Random(1);
            double[] v = new double[5000];
            for (int i = 0; i < v.length; ++i) v[i] = r.nextDouble() < fg[0] ? fg[1] + fg[2] * r.nextGaussian() : 10 * r.nextGaussian();
            double[] ms = ModeFit.fit(v, HistogramBinning.linear(BIN_SIZE_METHOD.DEFAULT));
            assertEquals("foreground " + fg[0] + ": mean", 0, ms[0], 1);
            assertEquals("foreground " + fg[0] + ": sd", 10, ms[1], 1);
        }
    }

    /**
     * Small cells (few values: fitted on the values): gaussian background with bright spots. σ must be precise (window wide enough) and not influenced by the spots
     */
    @Test
    public void fewValuesWithSpots() {
        Random r = new Random(0);
        int W = 16, H = 50, reps = 200;
        for (int nSpots : new int[]{0, 2}) {
            double[] sd = new double[reps], mu = new double[reps];
            for (int k = 0; k < reps; ++k) {
                double[] v = new double[W * H];
                for (int i = 0; i < v.length; ++i) v[i] = 100 + 10 * r.nextGaussian();
                for (int s = 0; s < nSpots; ++s) {
                    double cx = r.nextDouble() * W, cy = r.nextDouble() * H;
                    for (int y = 0; y < H; ++y) for (int x = 0; x < W; ++x) v[y * W + x] += 120 * Math.exp(-((x - cx) * (x - cx) + (y - cy) * (y - cy)) / 8);
                }
                double[] ms = ModeFit.fit(v, HistogramBinning.linear(BIN_SIZE_METHOD.DEFAULT));
                mu[k] = ms[0];
                sd[k] = ms[1];
            }
            Arrays.sort(sd);
            Arrays.sort(mu);
            double spread = (sd[3 * reps / 4] - sd[reps / 4]) / 1.349 / 10;
            assertEquals(nSpots + " spots: median sd", 10, sd[reps / 2], 0.6);
            assertEquals(nSpots + " spots: median mean", 100, mu[reps / 2], 2);
            assertTrue(nSpots + " spots: sd spread: " + spread, spread < 0.055);
        }
    }

    /**
     * Repeated values (integer values minus a local mean: values on a fine grid, many duplicates): bin size methods such as SHIMAZAKI_SHINOMOTO select very small bins. The histogram fit must not depend on it, and MAIN_PEAK bins must be adapted to the width of the main peak
     */
    @Test
    public void repeatedValues() {
        Random r = new Random(3);
        double[] v = new double[50000];
        for (int i = 0; i < v.length; ++i) v[i] = Math.rint(100 + 5 * r.nextGaussian() + (r.nextDouble() < 0.05 ? 40 : 0)) - Math.rint(100 * r.nextDouble()) / 25;
        for (BIN_SIZE_METHOD m : new BIN_SIZE_METHOD[]{BIN_SIZE_METHOD.MAIN_PEAK, BIN_SIZE_METHOD.SHIMAZAKI_SHINOMOTO, BIN_SIZE_METHOD.KNUTH}) {
            Histogram h = HistogramFactory.getHistogram(() -> DoubleStream.of(v), m);
            double[] ms = ModeFit.fit(h);
            assertEquals(m + " mean (bin size: " + h.getBinSize() + ")", 98, ms[0], 0.3);
            assertEquals(m + " sd (bin size: " + h.getBinSize() + ")", 5.0, ms[1], 0.3);
            if (BIN_SIZE_METHOD.MAIN_PEAK.equals(m)) assertTrue("MAIN_PEAK bin size: " + h.getBinSize(), h.getBinSize() > 5. / 100 && h.getBinSize() <= 5. / 4);
        }
    }

    @Test
    public void borderOfLowValues() { // bin size is driven by the narrow peak of low values: the integer-valued main peak is a comb at this bin size
        for (double f : new double[]{0.01, 0.03, 0.1}) {
            check(values(1000, 30, f, true), 1000, 30);
            check(values(150, 8, f, true), 150, 8);
        }
    }

    /** ModeFit initialized from saved parameters (as a plugin of a saved configuration: missing parameters are legacy-initialized) */
    static ModeFit loadModeFit(String paramsJson) {
        ModeFit mf = new ModeFit();
        JSONUtils.fromJSONArrayMap(Arrays.asList(mf.getParameters()), (JSONArray) JSONValue.parse(paramsJson));
        return mf;
    }

    /**
     * Extents: Lower 3 / Upper 3 for new configurations; window [-2σ ; +σ] for configurations saved before the extent parameters existed; kept when saved explicitly. Fits without extent parameters: [-3σ ; +1.5σ]
     */
    @Test
    public void extentInitialization() {
        assertEquals("default fit: lower extent", 3, ModeFit.DEFAULT_LOWER_EXTENT, 1e-9);
        assertEquals("default fit: upper extent", 1.5, ModeFit.DEFAULT_UPPER_EXTENT, 1e-9);
        ModeFit mf = new ModeFit();
        assertEquals("new ModeFit: lower", 3, mf.getLowerExtent(), 1e-9);
        assertEquals("new ModeFit: upper", 3, mf.getUpperExtent(), 1e-9);
        ModeFit legacy = loadModeFit("[{\"Sigma factor\": 3}]");
        assertEquals("ModeFit loaded without extents: lower", 2, legacy.getLowerExtent(), 1e-9);
        assertEquals("ModeFit loaded without extents: upper", 1, legacy.getUpperExtent(), 1e-9);
        ModeFit explicit = loadModeFit("[{\"Sigma factor\": 3}, {\"Lower extent\": 2.5}, {\"Upper extent\": 2.5}]");
        assertEquals("ModeFit loaded with explicit extents: lower", 2.5, explicit.getLowerExtent(), 1e-9);
        assertEquals("ModeFit loaded with explicit extents: upper", 2.5, explicit.getUpperExtent(), 1e-9);
    }
}
