/*
 * Copyright (C) 2026 Jean Ollion
 *
 * This File is part of BACMMAN
 *
 * BACMMAN is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * BACMMAN is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with BACMMAN.  If not, see <http://www.gnu.org/licenses/>.
 */
package bacmman.plugins.plugins.thresholders;

import bacmman.configuration.parameters.HistogramBinningParameter;
import bacmman.configuration.parameters.BoundedNumberParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.image.HistogramBinning;
import bacmman.image.Histogram;
import bacmman.image.HistogramSource;
import bacmman.image.HistogramFactory;
import bacmman.image.Image;
import bacmman.image.ImageMask;
import bacmman.plugins.Hint;
import bacmman.plugins.MultiThreaded;
import bacmman.plugins.SimpleThresholder;
import bacmman.plugins.ThresholderHisto;
import bacmman.utils.Utils;

import java.util.Arrays;
import java.util.function.Supplier;
import java.util.stream.DoubleStream;

/**
 * Estimates mean and standard deviation of the mode peak of the histogram (assumed to be the background) by fitting a gaussian on the core of the peak, and returns µ + k x σ.
 * @author Jean Ollion
 */
public class ModeFit implements ThresholderHisto, SimpleThresholder, MultiThreaded, Hint {
    public static boolean debug = false;
    BoundedNumberParameter sigmaFactor = new BoundedNumberParameter("Sigma factor", 2, 5, 0, null).setEmphasized(true).setHint("Threshold = µ + <em>Sigma factor</em> x σ, where µ and σ are the mean and standard deviation of the main peak of the histogram");
    HistogramBinningParameter binning = new HistogramBinningParameter();
    public static double LOWER_EXTENT = 2, UPPER_EXTENT = 1;
    public static int MAX_ITERATIONS = 20;

    public ModeFit() {}

    public ModeFit(double sigmaFactor) {
        this.sigmaFactor.setValue(sigmaFactor);
    }

    @Override
    public String getHintText() {
        return "Estimates the mean (µ) and standard deviation (σ) of the main peak of the histogram (e.g. background) and returns µ + <em>Sigma factor</em> x σ." +
                "<br/>µ and σ are estimated by fitting a parabola on the logarithm of the histogram counts (i.e. a gaussian) on the core of the peak: [µ - " + LOWER_EXTENT + "σ ; µ + " + UPPER_EXTENT + "σ], the window being updated iteratively. Weighted least squares are used (weights = counts), and σ is corrected for the bin width (Sheppard's correction)." +
                "<br/>With few values (below " + EXACT_MAX_COUNT + "), the gaussian is fitted directly on the values within the window, corrected for the truncation of the window (no histogram: binning is unreliable with few values, e.g. small cells); between " + EXACT_MAX_COUNT + " and " + HISTOGRAM_MIN_COUNT + " values, both estimations are averaged with weights varying linearly with the number of values, so that the estimation does not jump at a size threshold." +
                "<br/>As only the core of the peak is used, the estimation is not influenced by the upper tail (e.g. foreground) nor by the lower tail of the peak, and it is robust to the bin size (precision below the bin size). If bins are too fine for the main peak (e.g. integer values and bins smaller than 1, which happens when the bin size is set by a narrow peak of low values such as the borders of registered images), bins are merged until the peak is well sampled." +
                "<br/>Assumes that the main peak of the histogram corresponds to the background and that its core is approximately gaussian. If the fit fails, the mode and the half width at half maximum of the lower side of the peak are returned";
    }

    boolean parallel;
    @Override
    public void setMultiThread(boolean parallel) {
        this.parallel = parallel;
    }

    @Override
    public double runSimpleThresholder(Image input, ImageMask mask) {
        return threshold(fit(() -> Utils.parallel(input.stream(mask, true), parallel), getHistogramBinning()));
    }

    @Override
    public double runThresholderHisto(HistogramSource source) {
        double[] values = source.getValuesIfFewerThan(HISTOGRAM_MIN_COUNT);
        if (values != null) return threshold(fit(values, getHistogramBinning()));
        return runThresholderHisto(source.getHistogram(getHistogramBinning()));
    }

    double threshold(double[] ms) {
        return ms[0] + sigmaFactor.getDoubleValue() * ms[1];
    }

    @Override
    public double runThresholderHisto(Histogram histogram) {
        return threshold(fit(histogram));
    }

    /** below this number of values, the gaussian is fitted on the values (no histogram) */
    public static int EXACT_MAX_COUNT = 2048;
    /** above this number of values, the gaussian is fitted on the histogram. In between, both estimations are averaged with weights varying linearly with the number of values */
    public static int HISTOGRAM_MIN_COUNT = 3072;

    /**
     * Fits a gaussian on the core of the main peak of the distribution of the values: on the values themselves when they are few (see {@link #EXACT_MAX_COUNT}, {@link #HISTOGRAM_MIN_COUNT}), else on their histogram
     * @param values supplier of the values (called once when there are few values, otherwise at least twice)
     * @param binning binning of the histogram (bin size method)
     * @return {mean, standard deviation}
     */
    public static double[] fit(Supplier<DoubleStream> values, HistogramBinning binning) {
        long n = values.get().filter(Double::isFinite).limit(HISTOGRAM_MIN_COUNT).count();
        if (n < HISTOGRAM_MIN_COUNT) return fit(values.get().filter(Double::isFinite).toArray(), binning);
        return fitHistogram(HistogramFactory.getHistogram(values, binning.getMethod()));
    }

    /**
     * Fits a gaussian on the core of the main peak of the distribution of {@param values}: on the values themselves when they are few, else on their histogram computed with {@param binning} (see {@link #EXACT_MAX_COUNT}, {@link #HISTOGRAM_MIN_COUNT})
     * @return {mean, standard deviation}
     */
    public static double[] fit(double[] values, HistogramBinning binning) {
        int n = values.length;
        if (n <= EXACT_MAX_COUNT) return fitValues(values, 0);
        double[] h = fitHistogram(HistogramFactory.getHistogram(() -> Arrays.stream(values), binning.getMethod()));
        if (n >= HISTOGRAM_MIN_COUNT) return h;
        return blend(fitValues(values, 0), h, n);
    }

    static double[] blend(double[] exact, double[] histo, long n) {
        double w = (n - EXACT_MAX_COUNT) / (double) (HISTOGRAM_MIN_COUNT - EXACT_MAX_COUNT); // weight of the histogram estimation
        return new double[]{(1 - w) * exact[0] + w * histo[0], (1 - w) * exact[1] + w * histo[1]};
    }

    /**
     * Fits a gaussian on the core of the main peak of the histogram. If the histogram has few values (see {@link #EXACT_MAX_COUNT}, {@link #HISTOGRAM_MIN_COUNT}), the gaussian is (also) fitted on the values represented by the bin centers, corrected for the bin width
     * @return {mean, standard deviation}
     */
    public static double[] fit(Histogram h) {
        long n = h.count();
        if (n >= HISTOGRAM_MIN_COUNT || n == 0) return fitHistogram(h);
        long[] data = h.getData();
        double[] values = new double[(int) n];
        int k = 0;
        for (int i = 0; i < data.length; ++i) for (long c = 0; c < data[i]; ++c) values[k++] = h.getBinCenter(i);
        double[] exact = fitValues(values, h.getBinSize());
        if (n <= EXACT_MAX_COUNT) return exact;
        return blend(exact, fitHistogram(h), n);
    }

    // moments of the standard normal distribution truncated to the window [-LOWER_EXTENT ; UPPER_EXTENT]
    private static double truncatedMean, truncatedVar, truncatedA = Double.NaN, truncatedB = Double.NaN;
    private static synchronized double[] truncatedMoments() {
        if (truncatedA != LOWER_EXTENT || truncatedB != UPPER_EXTENT) {
            double a = LOWER_EXTENT, b = UPPER_EXTENT;
            double pa = normalDensity(-a), pb = normalDensity(b), z = normalCdf(b) - normalCdf(-a);
            truncatedMean = (pa - pb) / z;
            truncatedVar = 1 + (-a * pa - b * pb) / z - truncatedMean * truncatedMean;
            truncatedA = a;
            truncatedB = b;
        }
        return new double[]{truncatedMean, truncatedVar};
    }
    private static double normalDensity(double x) {
        return Math.exp(-x * x / 2) / Math.sqrt(2 * Math.PI);
    }
    private static double normalCdf(double x) {
        double z = -x / Math.sqrt(2), t = 1 / (1 + 0.5 * Math.abs(z)); // erfc: Numerical Recipes approximation (relative error < 1.2e-7)
        double erfc = t * Math.exp(-z * z - 1.26551223 + t * (1.00002368 + t * (0.37409196 + t * (0.09678418 + t * (-0.18628806 + t * (0.27886807 + t * (-1.13520398 + t * (1.48851587 + t * (-0.82215223 + t * 0.17087277)))))))));
        return 0.5 * (z >= 0 ? erfc : 2 - erfc);
    }

    /**
     * Fits a gaussian on the values within the window [µ - LOWER_EXTENT σ ; µ + UPPER_EXTENT σ] (same window as the histogram fit), iteratively: mean and variance of the values within the window are corrected for the truncation of the gaussian by the window. Initialized with the median and the median absolute deviation
     * @param binSize width of the bins if values are bin centers (variance corrected for the bin width), 0 otherwise
     * @return {mean, standard deviation}
     */
    public static double[] fitValues(double[] values, double binSize) {
        int n = values.length;
        if (n == 0) return new double[]{Double.NaN, Double.NaN};
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        double med = quantile(sorted, 0.5);
        double[] dev = new double[n];
        for (int i = 0; i < n; ++i) dev[i] = Math.abs(sorted[i] - med);
        Arrays.sort(dev);
        double mu = med, sigma = 1.4826 * quantile(dev, 0.5);
        if (!(sigma > 0)) { // more than half of the values are equal: sd from all the values
            double s = 0, s2 = 0;
            for (double v : sorted) { s += v; s2 += v * v; }
            double var = s2 / n - (s / n) * (s / n);
            sigma = Math.sqrt(Math.max(0, var));
            if (!(sigma > 0)) return new double[]{mu, Math.max(binSize, 0) / Math.sqrt(12)};
        }
        double[] tm = truncatedMoments();
        for (int it = 0; it < 50; ++it) {
            double lo = mu - LOWER_EXTENT * sigma, hi = mu + UPPER_EXTENT * sigma, s = 0, s2 = 0;
            int c = 0;
            for (double v : sorted) {
                if (v < lo) continue;
                if (v > hi) break;
                s += v; s2 += v * v; ++c;
            }
            if (c < 3) break;
            double m = s / c, var = Math.max(0, s2 / c - m * m);
            double newSigma = Math.sqrt(var / tm[1]), newMu = m - newSigma * tm[0];
            if (!(newSigma > 0) || !Double.isFinite(newMu)) break;
            boolean converged = Math.abs(newMu - mu) < 1e-3 * sigma && Math.abs(newSigma - sigma) < 1e-3 * sigma;
            mu = newMu;
            sigma = newSigma;
            if (converged) break;
        }
        if (binSize > 0) sigma = Math.sqrt(Math.max(sigma * sigma - binSize * binSize / 12, sigma * sigma / 4)); // Sheppard's correction
        return new double[]{mu, sigma};
    }

    private static double quantile(double[] sorted, double f) {
        double p = f * (sorted.length - 1);
        int i = (int) Math.floor(p);
        return i + 1 < sorted.length ? sorted[i] + (p - i) * (sorted[i + 1] - sorted[i]) : sorted[i];
    }

    /**
     * Fits a gaussian on the core of the main peak of the histogram (no special treatment of histograms with few values)
     * @return {mean, standard deviation}
     */
    public static double[] fitHistogram(Histogram h) {
        // bins can be too fine for the main peak, e.g. when the bin size resolves a narrow peak of low values (borders of registered images) while the main peak has integer values: the main peak is then a comb of populated and empty bins, and the fit fails.
        // in this case, bins are merged until the peak is well sampled
        double[] first = null;
        for (int factor = 1; ; factor *= 2) {
            Histogram hf = HistogramFactory.mergeBins(h, factor);
            double[] res = fitPeak(hf);
            if (res[2] > 0) {
                if (debug && factor > 1) logger.debug("peak fit: bins merged by a factor {}", factor);
                return new double[]{res[0], res[1]};
            }
            if (first == null) first = res;
            if (hf.getMaxNonNullIdx() - hf.getMinNonNullIdx() + 1 < MIN_BINS) break;
        }
        return new double[]{first[0], first[1]};
    }

    public static int MIN_BINS = 16;
    public static double MAX_EMPTY_FRACTION = 0.25;

    /**
     * @return {mean, standard deviation, 1 if the peak is well sampled (fit converged, σ spans at least 2 bins and few empty bins within µ ± σ) else 0}
     */
    private static double[] fitPeak(Histogram h) {
        long[] n = h.getData();
        double b = h.getBinSize();
        int start = h.getMinNonNullIdx(), end = h.getMaxNonNullIdx() + 1;
        // initial values: mode (on histogram smoothed by a moving average of radius 2 bins) and half width at half maximum of the lower side
        int r = 2, modeIdx = start;
        long best = -1, win = 0;
        for (int i = start; i < Math.min(end, start + r); ++i) win += n[i];
        for (int i = start; i < end; ++i) { // window [i-r; i+r]
            if (i + r < end) win += n[i + r];
            if (i - r - 1 >= start) win -= n[i - r - 1];
            if (win > best) {
                best = win;
                modeIdx = i;
            }
        }
        double half = n[modeIdx] / 2d;
        int j = modeIdx;
        while (j > start && n[j] > half) --j;
        double mu0 = h.getBinCenter(modeIdx);
        double sigma0 = Math.max(b, (mu0 - h.getBinCenter(j)) / Math.sqrt(2 * Math.log(2)));
        double mu = mu0, sigma = sigma0;
        boolean success = false;
        for (int it = 0; it < MAX_ITERATIONS; ++it) {
            int lo = Math.max(start, HistogramThresholdUtils.binIdx(h, mu - LOWER_EXTENT * sigma));
            int hi = Math.min(end - 1, HistogramThresholdUtils.binIdx(h, mu + UPPER_EXTENT * sigma));
            if (hi - lo < 2) { // peak narrower than bins: use the 3 bins around the mode
                lo = Math.max(start, modeIdx - 1);
                hi = Math.min(end - 1, modeIdx + 1);
            }
            // weighted least squares: log(n) = c0 + c1 u + c2 u², u = (x - mu) / sigma, weights = n (variance of log(n) ~ 1/n)
            double[][] A = new double[3][3];
            double[] B = new double[3];
            int nb = 0;
            for (int i = lo; i <= hi; ++i) {
                if (n[i] <= 0) continue;
                ++nb;
                double u = (h.getBinCenter(i) - mu) / sigma, w = n[i], y = Math.log(n[i]);
                double[] f = {1, u, u * u};
                for (int p = 0; p < 3; ++p) {
                    B[p] += w * f[p] * y;
                    for (int q = 0; q < 3; ++q) A[p][q] += w * f[p] * f[q];
                }
            }
            if (nb < 3) break;
            double[] c = solve3(A, B);
            if (c == null || !(c[2] < 0)) break;
            double newMu = mu + sigma * (-c[1] / (2 * c[2]));
            double fitVar = sigma * sigma * (-1 / (2 * c[2]));
            double newSigma = Math.sqrt(Math.max(fitVar - b * b / 12, fitVar / 4)); // Sheppard's correction for bin width
            if (!Double.isFinite(newMu) || !Double.isFinite(newSigma) || newMu < h.getMinValue() || newMu > h.getMaxValue()) break;
            boolean converged = Math.abs(newMu - mu) < 0.01 * sigma && Math.abs(newSigma - sigma) < 0.01 * sigma;
            mu = newMu;
            sigma = newSigma;
            success = true;
            if (converged) break;
        }
        if (!success) {
            if (debug) logger.debug("peak fit failed (bin size: {}): returning initial estimates mode: {} sigma: {}", b, mu0, sigma0);
            return new double[]{mu0, sigma0, 0};
        }
        boolean wellSampled = sigma >= 2 * b;
        if (wellSampled) {
            int lo = Math.max(start, HistogramThresholdUtils.binIdx(h, mu - sigma));
            int hi = Math.min(end - 1, HistogramThresholdUtils.binIdx(h, mu + sigma));
            int empty = 0;
            for (int i = lo; i <= hi; ++i) if (n[i] == 0) ++empty;
            wellSampled = empty <= MAX_EMPTY_FRACTION * (hi - lo + 1);
        }
        if (debug) logger.debug("peak fit: mu: {} sigma: {} (initial: {}, {}) bin size: {} well sampled: {}", mu, sigma, mu0, sigma0, b, wellSampled);
        return new double[]{mu, sigma, wellSampled ? 1 : 0};
    }

    private static double[] solve3(double[][] A, double[] B) { // gauss-jordan elimination with partial pivoting
        double[][] M = new double[3][4];
        for (int i = 0; i < 3; ++i) {
            System.arraycopy(A[i], 0, M[i], 0, 3);
            M[i][3] = B[i];
        }
        for (int c = 0; c < 3; ++c) {
            int p = c;
            for (int i = c + 1; i < 3; ++i) if (Math.abs(M[i][c]) > Math.abs(M[p][c])) p = i;
            double[] t = M[c]; M[c] = M[p]; M[p] = t;
            if (Math.abs(M[c][c]) < 1e-12) return null;
            for (int i = 0; i < 3; ++i) {
                if (i == c) continue;
                double f = M[i][c] / M[c][c];
                for (int k = c; k < 4; ++k) M[i][k] -= f * M[c][k];
            }
        }
        return new double[]{M[0][3] / M[0][0], M[1][3] / M[1][1], M[2][3] / M[2][2]};
    }


    @Override
    public HistogramBinning getHistogramBinning() {
        return binning.getBinning();
    }
    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{sigmaFactor, binning};
    }
}
