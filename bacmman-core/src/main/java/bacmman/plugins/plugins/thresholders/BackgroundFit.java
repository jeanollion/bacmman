/* 
 * Copyright (C) 2018 Jean Ollion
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
import bacmman.configuration.parameters.NumberParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.image.HistogramBinning;
import bacmman.image.Histogram;
import bacmman.image.HistogramFactory;
import bacmman.image.Image;
import bacmman.image.ImageMask;
import bacmman.plugins.SimpleThresholder;
import bacmman.plugins.Thresholder;
import bacmman.plugins.MultiThreaded;
import bacmman.plugins.ThresholderHisto;
import bacmman.plugins.Hint;
import bacmman.utils.Utils;

/**
 * @author Jean Ollion
 */
public class BackgroundFit implements ThresholderHisto, SimpleThresholder, MultiThreaded, Thresholder, Hint {
    public static boolean debug;
    NumberParameter sigmaFactor = new BoundedNumberParameter("Sigma factor", 3, 10, 0, null).setEmphasized(true).setHint("Multiplication factor applied to background σ to compute the threshold (see module description).");
    HistogramBinningParameter binning = new HistogramBinningParameter(HistogramFactory.BIN_SIZE_METHOD.MAIN_PEAK, HistogramBinning.FUNCTION.LINEAR, false);
    
    public BackgroundFit() {
        
    }
    public BackgroundFit(double sigmaFactor) {
        this.sigmaFactor.setValue(sigmaFactor);
    }
    public double getSigmaFactor() {
        return sigmaFactor.getValue().doubleValue();
    }
    @Override
    public String getHintText() {
        return "This method estimates the two first moments of the background pixel intensity: Mean (µ) and Standard deviation (σ), by fitting a half-gaussian on the lower half of the main peak of the distribution of pixel intensity" +
                "<br />Resulting Threshold = µ + <em>Sigma Factor</em> * σ<br />" +
                "<br />µ is the mode of the main peak of the distribution (densest population, refined by mean-shift, see Histogram binning MAIN_PEAK), the first and last bins of the histogram being excluded (e.g. null or saturated values). σ is estimated on the values within [µ - " + LOWER_EXTENT + "σ ; µ] (lower half of the peak, not influenced by the foreground), corrected for the truncation of the half-gaussian, each bin being considered as a uniform density (precision below the bin size)" +
                "<br />This method assumes that the mode of the pixel intensity distribution corresponds to the background and that the lower half of the background peak is not too far from a gaussian distribution" +
                "<br >Caution: this assumption can be wrong if a rotation added many null values on the sides of the images." +
                "<br />Adapted from: T. Panier et al., “Fast functional imaging of multiple brain regions in intact zebrafish larvae using selective plane illumination microscopy” Frontiers in neural circuits, vol. 7. p. 65, 2013";
    }
    
    
    boolean parallel;
    @Override
    public void setMultiThread(boolean parallel) {
        this.parallel = parallel;
    }
    
    @Override
    public double runThresholderHisto(Histogram histogram) {
        return backgroundFit(histogram, sigmaFactor.getValue().doubleValue(), null);
    }
    
    @Override
    public double runSimpleThresholder(Image input, ImageMask mask) {
        return runThresholderHisto(HistogramFactory.getHistogram(()->Utils.parallel(input.stream(mask, true), parallel), getHistogramBinning().getMethod()));
    }

    /** the half-gaussian is fitted on the values within [µ - LOWER_EXTENT σ ; µ] */
    public static double LOWER_EXTENT = 3;
    public static int MAX_ITERATIONS = 50;

    public static double backgroundFit(Histogram histo, double sigmaFactor) {
        return backgroundFit(histo, sigmaFactor, null);
    }

    /**
     * @param meanSigma if not null, receives the mean and standard deviation of the background
     * @return threshold: µ + sigmaFactor x σ
     */
    public static double backgroundFit(Histogram histo, double sigmaFactor, double[] meanSigma) {
        double[] ms = fit(histo);
        if (meanSigma!=null) {
            meanSigma[0] = ms[0];
            meanSigma[1] = ms[1];
        }
        if (debug) logger.debug("background fit: mean: {} sigma: {}", ms[0], ms[1]);
        return ms[0] + sigmaFactor * ms[1];
    }

    /**
     * Fits a half-gaussian on the lower half of the main peak of the histogram. The first and last bins are excluded (e.g. null or saturated values).
     * µ: mode of the main peak (see {@link Histogram#getMainPeak(int, int)}). σ: second moment of the values within [µ - {@link #LOWER_EXTENT} σ ; µ] around µ, corrected for the truncation of the half-gaussian, iteratively. Bins are considered as uniform densities
     * @return {µ, σ}
     */
    public static double[] fit(Histogram histo) {
        long[] d = histo.getData();
        int from = d.length > 2 ? 1 : 0, to = d.length > 2 ? d.length - 1 : d.length;
        double[] peak = histo.getMainPeak(from, to);
        double mu = peak[0];
        int modeIdx = (int)histo.getIdxFromValue(mu);
        double binWidth = histo.getValueFromIdx(modeIdx + 1) - histo.getValueFromIdx(modeIdx);
        double sigma = peak[1] > binWidth ? peak[1] : binWidth;
        // second moment of the standard normal distribution truncated to [-LOWER_EXTENT ; 0]
        double L = LOWER_EXTENT;
        double v = 1 - L * ModeFit.normalDensity(L) / (0.5 - ModeFit.normalCdf(-L));
        for (int it = 0; it<MAX_ITERATIONS; ++it) {
            double lo = mu - L * sigma, c = 0, s2 = 0;
            int i0 = Math.max(from, (int)histo.getIdxFromValue(lo)), i1 = Math.min(to - 1, modeIdx);
            for (int i = i0; i<=i1; ++i) {
                if (d[i] == 0) continue;
                double e0 = histo.getValueFromIdx(i), e1 = histo.getValueFromIdx(i + 1);
                double a = Math.max(e0, lo) - mu, b = Math.min(e1, mu) - mu;
                if (b <= a) continue;
                double w = d[i] * (b - a) / (e1 - e0); // part of the bin within the window (uniform density)
                c += w;
                s2 += w * (a * a + a * b + b * b) / 3;
            }
            if (c < 3) break;
            double newSigma = Math.sqrt(s2 / c / v);
            if (!(newSigma > 0)) break;
            boolean converged = Math.abs(newSigma - sigma) < 1e-3 * sigma;
            sigma = newSigma;
            if (converged) break;
        }
        return new double[]{mu, sigma};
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
