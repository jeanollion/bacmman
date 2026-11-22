package bacmman.processing.linking;

import java.util.Arrays;

/**
 * Expected distribution of track lengths, in frames (gaps included: length = last frame - first frame + 1).
 * Used to define a soft cost on track lengths: cost(L) = -log p(L) + log p(mode), which is 0 at the most likely length and grows when p decreases.
 * A track whose start (or end) is at a temporal border is only penalized for being too long ({@link #tooLongCost}).
 */
public class TrackLengthDistribution {
    /** probability of each length; index = length (index 0 unused) */
    final double[] p;
    final int mode;

    /**
     * @param probabilities probability (or any positive weight) of each length; index = length (index 0 is ignored)
     */
    public TrackLengthDistribution(double[] probabilities) {
        if (probabilities.length < 2) throw new IllegalArgumentException("At least one length must be defined");
        this.p = Arrays.copyOf(probabilities, probabilities.length);
        this.p[0] = 0;
        int m = 1;
        for (int l = 1; l < p.length; ++l) if (p[l] > p[m]) m = l;
        this.mode = m;
        if (p[mode] <= 0) throw new IllegalArgumentException("Probabilities must not be all zero");
    }

    /**
     * @param mean mean length (frames)
     * @param sd standard deviation (frames)
     * @param maxLength largest length represented
     */
    public static TrackLengthDistribution gaussian(double mean, double sd, int maxLength) {
        double[] p = new double[maxLength + 1];
        for (int l = 1; l <= maxLength; ++l) p[l] = Math.exp(-0.5 * Math.pow((l - mean) / sd, 2));
        return new TrackLengthDistribution(p);
    }

    /**
     * Split gaussian: gaussian of standard deviation {@param sdShort} below the mean and {@param sdLong} above it. The two sides of the cost are independent: penalty of short tracks (fragments) and of long tracks (merged tracks)
     * @param mean most likely length (frames)
     */
    public static TrackLengthDistribution splitGaussian(double mean, double sdShort, double sdLong, int maxLength) {
        double[] p = new double[maxLength + 1];
        for (int l = 1; l <= maxLength; ++l) p[l] = Math.exp(-0.5 * Math.pow((l - mean) / (l < mean ? sdShort : sdLong), 2));
        return new TrackLengthDistribution(p);
    }

    /**
     * Log-normal distribution with given mean and standard deviation (of the length, not of its logarithm): right-skewed, suited to cell-cycle durations
     */
    public static TrackLengthDistribution logNormal(double mean, double sd, int maxLength) {
        double s2 = Math.log(1 + (sd * sd) / (mean * mean));
        double mu = Math.log(mean) - s2 / 2;
        double[] p = new double[maxLength + 1];
        for (int l = 1; l <= maxLength; ++l) p[l] = Math.exp(-Math.pow(Math.log(l) - mu, 2) / (2 * s2)) / l;
        return new TrackLengthDistribution(p);
    }

    /**
     * Gamma distribution with given mean and standard deviation
     */
    public static TrackLengthDistribution gamma(double mean, double sd, int maxLength) {
        double k = (mean * mean) / (sd * sd);
        double theta = (sd * sd) / mean;
        double[] p = new double[maxLength + 1];
        for (int l = 1; l <= maxLength; ++l) p[l] = Math.exp((k - 1) * Math.log(l) - l / theta);
        return new TrackLengthDistribution(p);
    }

    /**
     * @param counts number of tracks of each length (index = length), e.g. estimated from curated tracks. Zero counts are given a small pseudo-count
     * @param smoothRadius radius (frames) of a moving average applied to the counts (0: none)
     */
    public static TrackLengthDistribution fromHistogram(double[] counts, int smoothRadius) {
        double[] p = new double[counts.length];
        for (int l = 1; l < counts.length; ++l) {
            double s = 0;
            int n = 0;
            for (int d = -smoothRadius; d <= smoothRadius; ++d) {
                int i = l + d;
                if (i < 1 || i >= counts.length) continue;
                s += counts[i];
                ++n;
            }
            p[l] = s / n;
        }
        double max = Arrays.stream(p).max().orElse(1);
        for (int l = 1; l < p.length; ++l) p[l] = Math.max(p[l], max * 1e-3);
        return new TrackLengthDistribution(p);
    }

    public int getMaxLength() {
        return p.length - 1;
    }

    public int getMode() {
        return mode;
    }

    /**
     * @return -log p(length) + log p(mode) (≥ 0). Lengths beyond the represented range get the cost of the largest represented length plus a linear extrapolation
     */
    public double cost(int length) {
        if (length < 1) length = 1;
        if (length >= p.length) {
            int last = p.length - 1;
            double slope = last > 1 ? Math.max(0, cost(last) - cost(last - 1)) : 0;
            return cost(last) + slope * (length - last);
        }
        if (p[length] <= 0) return Double.POSITIVE_INFINITY;
        return Math.log(p[mode]) - Math.log(p[length]);
    }

    /**
     * @return cost of a track whose real length may be larger than the observed length (track at a temporal border): only the part of the cost due to being too long
     */
    public double tooLongCost(int length) {
        return length <= mode ? 0 : cost(length);
    }
}
