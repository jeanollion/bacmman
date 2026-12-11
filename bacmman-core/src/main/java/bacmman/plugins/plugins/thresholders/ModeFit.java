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
import bacmman.image.HistogramFactory.BIN_SIZE_METHOD;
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
 * Estimates mean and standard deviation of the main peak of the distribution (assumed to be the background) by fitting a gaussian on the core of the peak, and returns µ + k x σ.
 * @author Jean Ollion
 */
public class ModeFit implements ThresholderHisto, SimpleThresholder, MultiThreaded, Hint {
    public static boolean debug = false;
    /** default window of the fit: [µ - DEFAULT_LOWER_EXTENT σ ; µ + DEFAULT_UPPER_EXTENT σ] */
    public static final double DEFAULT_LOWER_EXTENT = 3, DEFAULT_UPPER_EXTENT = 1.5;
    public static final String LOWER_EXTENT_HINT = "The gaussian is fitted on the values within [µ - <em>Lower extent</em> x σ ; µ + <em>Upper extent</em> x σ]. A wide window gives a precise estimation (especially with few values, e.g. cells), but values of other populations within the window bias the estimation. The lower side of the background peak is usually not contaminated: a wide lower extent is recommended";
    public static final String UPPER_EXTENT_HINT = "The gaussian is fitted on the values within [µ - <em>Lower extent</em> x σ ; µ + <em>Upper extent</em> x σ]. The foreground (e.g. spots, objects) contaminates the upper side of the background peak: decrease the upper extent when the foreground is dense and dim (overlapping the background peak), increase it for a more precise estimation when the foreground is sparse or bright";
    BoundedNumberParameter sigmaFactor = new BoundedNumberParameter("Sigma factor", 2, 5, 0, null).setEmphasized(true).setHint("Threshold = µ + <em>Sigma factor</em> x σ, where µ and σ are the mean and standard deviation of the main peak of the histogram");
    BoundedNumberParameter lowerExtent = new BoundedNumberParameter("Lower extent", 2, DEFAULT_LOWER_EXTENT, 0.5, 10).setHint(LOWER_EXTENT_HINT);
    BoundedNumberParameter upperExtent = new BoundedNumberParameter("Upper extent", 2, DEFAULT_UPPER_EXTENT, 0.5, 10).setHint(UPPER_EXTENT_HINT);
    HistogramBinningParameter binning = new HistogramBinningParameter(BIN_SIZE_METHOD.MAIN_PEAK, HistogramBinning.FUNCTION.LINEAR, false);
    public static int MAX_ITERATIONS = 50;
    /** non-integer sets with at most this number of values are fitted on the values (no histogram). Both fits have the same precision; the fit on the values is faster below ~1e4 values (sorting), the histogram is faster above */
    public static int VALUES_MAX_COUNT = 10000;

    public ModeFit() {}

    public ModeFit(double sigmaFactor) {
        this.sigmaFactor.setValue(sigmaFactor);
    }

    public ModeFit setExtent(double lower, double upper) {
        lowerExtent.setValue(lower);
        upperExtent.setValue(upper);
        return this;
    }

    @Override
    public String getHintText() {
        return "Estimates the mean (µ) and standard deviation (σ) of the main peak of the distribution of values (e.g. background) and returns µ + <em>Sigma factor</em> x σ." +
                "<br/>A gaussian is fitted on the core of the peak: the values within [µ - <em>Lower extent</em> x σ ; µ + <em>Upper extent</em> x σ], the window being updated iteratively. Mean and variance of the values within the window are corrected for the truncation of the gaussian by the window. " +
                "As only the core of the peak is used, the estimation is not influenced by the foreground (upper tail) nor by the outliers." +
                "<br/>The fit is initialized on the main peak: the densest interval of values (not the median, which can be outside the peak when the foreground is dense), and the width of the lower side of the peak." +
                "<br/>Sets of fewer than " + VALUES_MAX_COUNT + " non-integer values (e.g. cells) are fitted on the values; other sets are fitted on their histogram, each bin being considered as a uniform density (integer values: bins are centered on integer values, which models the quantization). The recommended binning is MAIN_PEAK, which adapts the bin size to the width of the main peak" +
                "<br/>Assumes that the main peak of the distribution corresponds to the background and that its core is approximately gaussian. If the fit fails, the initial estimation is returned";
    }

    boolean parallel;
    @Override
    public void setMultiThread(boolean parallel) {
        this.parallel = parallel;
    }

    public double getLowerExtent() {
        return lowerExtent.getDoubleValue();
    }

    public double getUpperExtent() {
        return upperExtent.getDoubleValue();
    }

    /**
     * @return {mean, standard deviation} of the main peak of the values of {@param input} within {@param mask}
     */
    public double[] getMeanAndSigma(Image input, ImageMask mask) {
        return fit(() -> Utils.parallel(input.stream(mask, true), parallel), getHistogramBinning(), getLowerExtent(), getUpperExtent());
    }

    @Override
    public double runSimpleThresholder(Image input, ImageMask mask) {
        return threshold(getMeanAndSigma(input, mask));
    }

    @Override
    public double runThresholderHisto(HistogramSource source) {
        double[] values = source.getValuesIfFewerThan(VALUES_MAX_COUNT + 1);
        if (values != null) return threshold(fit(values, getHistogramBinning(), getLowerExtent(), getUpperExtent()));
        return runThresholderHisto(source.getHistogram(getHistogramBinning()));
    }

    double threshold(double[] ms) {
        return ms[0] + sigmaFactor.getDoubleValue() * ms[1];
    }

    @Override
    public double runThresholderHisto(Histogram histogram) {
        return threshold(fitHistogram(histogram, getLowerExtent(), getUpperExtent()));
    }

    /**
     * Fits a gaussian on the core of the main peak of the distribution of the values, with MAIN_PEAK histogram binning method and with the default window (see {@link #DEFAULT_LOWER_EXTENT}, {@link #DEFAULT_UPPER_EXTENT})
     * @see #fit(Supplier, HistogramBinning, double, double)
     */
    public static double[] fit(Supplier<DoubleStream> values) {
        return fit(values, HistogramBinning.linear(BIN_SIZE_METHOD.MAIN_PEAK));
    }

    /**
     * Fits a gaussian on the core of the main peak of the distribution of the values, with the default window (see {@link #DEFAULT_LOWER_EXTENT}, {@link #DEFAULT_UPPER_EXTENT})
     * @see #fit(Supplier, HistogramBinning, double, double)
     */
    public static double[] fit(Supplier<DoubleStream> values, HistogramBinning binning) {
        return fit(values, binning, DEFAULT_LOWER_EXTENT, DEFAULT_UPPER_EXTENT);
    }

    /**
     * Fits a gaussian on the core of the main peak of the distribution of the values: on the values themselves when they are few and non-integer (see {@link #VALUES_MAX_COUNT}), else on their histogram
     * @param values supplier of the values (called once or twice when there are few values, otherwise at least twice)
     * @param binning binning of the histogram (bin size method)
     * @param lowerExtent lower extent of the window in σ units
     * @param upperExtent upper extent of the window in σ units
     * @return {mean, standard deviation}
     */
    public static double[] fit(Supplier<DoubleStream> values, HistogramBinning binning, double lowerExtent, double upperExtent) {
        long n = values.get().filter(Double::isFinite).limit(VALUES_MAX_COUNT + 1).count();
        if (n <= VALUES_MAX_COUNT) return fit(values.get().filter(Double::isFinite).toArray(), binning, lowerExtent, upperExtent);
        return fitHistogram(HistogramFactory.getHistogram(values, binning.getMethod()), lowerExtent, upperExtent);
    }

    /**
     * Fits a gaussian on the core of the main peak of the distribution of {@param values}: on the values themselves when they are few and non-integer (see {@link #VALUES_MAX_COUNT}), else on their histogram computed with {@param binning}. Integer values are fitted on the histogram whatever their number: bins centered on integer values model the quantization (a fit on the integer values is biased by the discreteness when σ is a few units)
     * @return {mean, standard deviation}
     */
    public static double[] fit(double[] values, HistogramBinning binning, double lowerExtent, double upperExtent) {
        if (values.length <= VALUES_MAX_COUNT && !isInteger(values)) return fitValues(values, lowerExtent, upperExtent);
        return fitHistogram(HistogramFactory.getHistogram(() -> Arrays.stream(values), binning.getMethod()), lowerExtent, upperExtent);
    }

    /**
     * Fit with the default window
     * @see #fit(double[], HistogramBinning, double, double)
     */
    public static double[] fit(double[] values, HistogramBinning binning) {
        return fit(values, binning, DEFAULT_LOWER_EXTENT, DEFAULT_UPPER_EXTENT);
    }

    private static boolean isInteger(double[] values) {
        for (double v : values) if (v != Math.rint(v)) return false;
        return true;
    }

    /**
     * Fits a gaussian on the core of the main peak of the histogram, with the default window
     * @see #fitHistogram(Histogram, double, double)
     */
    public static double[] fit(Histogram h) {
        return fitHistogram(h, DEFAULT_LOWER_EXTENT, DEFAULT_UPPER_EXTENT);
    }

    // moments of the standard normal distribution truncated to the window [-a ; b]: {mean, variance}
    static double[] truncatedMoments(double a, double b) {
        double pa = normalDensity(-a), pb = normalDensity(b), z = normalCdf(b) - normalCdf(-a);
        double mean = (pa - pb) / z;
        return new double[]{mean, 1 + (-a * pa - b * pb) / z - mean * mean};
    }
    static double normalDensity(double x) {
        return Math.exp(-x * x / 2) / Math.sqrt(2 * Math.PI);
    }
    static double normalCdf(double x) {
        double z = -x / Math.sqrt(2), t = 1 / (1 + 0.5 * Math.abs(z)); // erfc: Numerical Recipes approximation (relative error < 1.2e-7)
        double erfc = t * Math.exp(-z * z - 1.26551223 + t * (1.00002368 + t * (0.37409196 + t * (0.09678418 + t * (-0.18628806 + t * (0.27886807 + t * (-1.13520398 + t * (1.48851587 + t * (-0.82215223 + t * 0.17087277)))))))));
        return 0.5 * (z >= 0 ? erfc : 2 - erfc);
    }

    /**
     * Fits a gaussian on the values within the window [µ - lowerExtent σ ; µ + upperExtent σ], iteratively: mean and variance of the values within the window are corrected for the truncation of the gaussian by the window. Initialized with the mode (densest interval) and the deviation of the lower side of the peak
     * @return {mean, standard deviation}
     */
    public static double[] fitValues(double[] values, double lowerExtent, double upperExtent) {
        int n = values.length;
        if (n == 0) return new double[]{Double.NaN, Double.NaN};
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        // initialization on the main peak: mode (densest interval) and deviation of the lower side of the peak (not influenced by the foreground). The median is not used: it is outside the main peak when the foreground is dense (e.g. 40% of the values)
        double mu = densestIntervalMode(sorted), sigma = lowerSideSigma(sorted, mu);
        if (!(sigma > 0)) { // mode at the lowest values: median and median absolute deviation
            mu = quantile(sorted, 0.5);
            double[] dev = new double[n];
            for (int i = 0; i < n; ++i) dev[i] = Math.abs(sorted[i] - mu);
            Arrays.sort(dev);
            sigma = 1.4826 * quantile(dev, 0.5);
        }
        if (!(sigma > 0)) { // more than half of the values are equal: sd from all the values
            double s = 0, s2 = 0;
            for (double v : sorted) { s += v; s2 += v * v; }
            double var = s2 / n - (s / n) * (s / n);
            sigma = Math.sqrt(Math.max(0, var));
            if (!(sigma > 0)) return new double[]{mu, 0};
        }
        double[] tm = truncatedMoments(lowerExtent, upperExtent);
        for (int it = 0; it < MAX_ITERATIONS; ++it) {
            double lo = mu - lowerExtent * sigma, hi = mu + upperExtent * sigma, s = 0, s2 = 0;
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
        return new double[]{mu, sigma};
    }

    /**
     * Standard deviation of the upper side of a peak centered on {@param mu}: the values within [µ ; µ + extent x σ] are considered as a half normal distribution truncated by the window (iterative, from {@param sigma}). For right-skewed distributions (e.g. radial symmetry), whose upper side is wider than the lower side: the upper side determines the false positive rate of a threshold
     * <br>Findings (2026-12, radial symmetry maps of spot images): the background of the radial symmetry is very right-skewed (skewness ≈ 2): the default fit underestimates its upper tail 10–18 x, a fit on the lower side 25–50 x; after a cube root, this upper-side SD predicts the 99% quantile of the background within 1.1–1.4 x
     * @return standard deviation of the upper side, NaN if fewer than 3 values in the window
     */
    public static double upperSideSigma(double[] values, double mu, double sigma, double extent) {
        double c = 1 - extent * normalDensity(extent) / (normalCdf(extent) - 0.5); // E[y²] / σ² of a half normal truncated to [0 ; extent σ]
        double s = sigma;
        if (!(s > 0)) return Double.NaN;
        for (int it = 0; it < MAX_ITERATIONS; ++it) {
            double s2 = 0;
            int n = 0;
            for (double v : values) {
                double y = v - mu;
                if (y < 0 || y > extent * s) continue;
                s2 += y * y;
                ++n;
            }
            if (n < 3) return Double.NaN;
            double ns = Math.sqrt(s2 / n / c);
            boolean converged = Math.abs(ns - s) < 1e-3 * s;
            s = ns;
            if (converged || !(s > 0)) break;
        }
        return s;
    }

    /**
     * Mode: median of the values within the shortest interval that contains a fraction {@link Histogram#MAIN_PEAK_FRACTION} of the values (at least 5 values), same definition as {@link Histogram#getMainPeak()}. O(n) on sorted values
     */
    static double densestIntervalMode(double[] sorted) {
        int n = sorted.length;
        int k = Math.min(n, Math.max(5, (int) Math.round(Histogram.MAIN_PEAK_FRACTION * n)));
        int best = 0;
        double w = Double.POSITIVE_INFINITY;
        for (int i = 0; i + k - 1 < n; ++i) {
            double wi = sorted[i + k - 1] - sorted[i];
            if (wi < w) { w = wi; best = i; }
        }
        int c = best + (k - 1) / 2;
        return k % 2 == 1 ? sorted[c] : (sorted[c] + sorted[c + 1]) / 2;
    }

    /**
     * @return standard deviation of a gaussian centered on {@param mode} estimated from the values below the mode: median of (mode - x) / 0.6745. NaN if there are fewer than 3 values below the mode
     */
    static double lowerSideSigma(double[] sorted, double mode) {
        int k = 0;
        while (k < sorted.length && sorted[k] < mode) ++k; // values below the mode: sorted[0..k-1]
        if (k < 3) return Double.NaN;
        // median of (mode - x) for x in sorted[0..k-1]: (mode - x) is decreasing with the index
        double p = 0.5 * (k - 1);
        int i = (int) Math.floor(p);
        double medX = i + 1 < k ? sorted[i] + (p - i) * (sorted[i + 1] - sorted[i]) : sorted[i];
        return (mode - medX) / 0.6745;
    }

    private static double quantile(double[] sorted, double f) {
        double p = f * (sorted.length - 1);
        int i = (int) Math.floor(p);
        return i + 1 < sorted.length ? sorted[i] + (p - i) * (sorted[i + 1] - sorted[i]) : sorted[i];
    }

    /**
     * Fits a gaussian on the core of the main peak of the histogram, same estimation as {@link #fitValues(double[], double, double)}: each bin is considered as a uniform density, so that the part of a bin within the window is taken into account (precision below the bin size) and the bin width is accounted for. Also valid for histograms with non-constant bin width (e.g. {@link bacmman.image.TransformedHistogram}).
     * Initialized with the main peak (see {@link Histogram#getMainPeak()})
     * @return {mean, standard deviation}
     */
    public static double[] fitHistogram(Histogram h, double lowerExtent, double upperExtent) {
        if (h.count() == 0) return new double[]{Double.NaN, Double.NaN};
        long[] d = h.getData();
        double[] peak = h.getMainPeak();
        double mu = peak[0];
        int modeIdx = (int) h.getIdxFromValue(mu);
        double modeBinWidth = h.getValueFromIdx(modeIdx + 1) - h.getValueFromIdx(modeIdx);
        double sigma = peak[1] > modeBinWidth ? peak[1] : modeBinWidth; // at least the bin width: peak narrower than bins
        double mu0 = mu, sigma0 = sigma;
        double[] tm = truncatedMoments(lowerExtent, upperExtent);
        boolean success = false;
        for (int it = 0; it < MAX_ITERATIONS; ++it) {
            double lo = mu - lowerExtent * sigma, hi = mu + upperExtent * sigma, s = 0, s2 = 0, c = 0;
            int i0 = (int) h.getIdxFromValue(lo), i1 = (int) h.getIdxFromValue(hi);
            for (int i = i0; i <= i1; ++i) {
                if (d[i] == 0) continue;
                double e0 = h.getValueFromIdx(i), e1 = h.getValueFromIdx(i + 1);
                double a = Math.max(e0, lo), b = Math.min(e1, hi);
                if (b <= a) continue;
                double w = d[i] * (b - a) / (e1 - e0); // part of the bin within the window (uniform density)
                s += w * (a + b) / 2;
                s2 += w * (a * a + a * b + b * b) / 3;
                c += w;
            }
            if (c < 3) break;
            double m = s / c, var = Math.max(0, s2 / c - m * m);
            double newSigma = Math.sqrt(var / tm[1]), newMu = m - newSigma * tm[0];
            if (!(newSigma > 0) || !Double.isFinite(newMu)) break;
            boolean converged = Math.abs(newMu - mu) < 1e-3 * sigma && Math.abs(newSigma - sigma) < 1e-3 * sigma;
            mu = newMu;
            sigma = newSigma;
            success = true;
            if (converged) break;
        }
        if (!success) {
            if (debug) logger.debug("peak fit failed: returning initial estimates mode: {} sigma: {}", mu0, sigma0);
            return new double[]{mu0, sigma0};
        }
        if (debug) logger.debug("peak fit: mu: {} sigma: {} (initial: {}, {})", mu, sigma, mu0, sigma0);
        return new double[]{mu, sigma};
    }

    @Override
    public HistogramBinning getHistogramBinning() {
        return binning.getBinning();
    }
    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{sigmaFactor, lowerExtent, upperExtent, binning};
    }
}
