package bacmman.processing;

import bacmman.image.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Model of the spatial correlation of the background noise of an image (in XY): noise = √w · white + √(1-w) · white smoothed by a gaussian of scale τ (normalized to unit SD).
 * Its autocorrelation is ρ(d) = (1-w) ρ<sub>τ</sub>(d) for d > 0, where ρ<sub>τ</sub> is the autocorrelation of the (sampled) gaussian kernel used for smoothing (≈ exp(-d²/(4τ²)); the exact sampled kernel is used so that simulated noise reproduces the fitted correlation). The model is fitted on the autocorrelation of the background at small offsets (d ≤ {@link #MAX_OFFSET}), which have many pixel pairs even in small objects (e.g. cells), and the noise of any transform of the image (e.g. scale-space maps, linear or not) is predicted by applying the transform to simulated noise ({@link #simulate}).
 * Empirical variant ({@link Accumulator#empirical()}): noise simulated with the measured correlation itself (offsets up to {@link #EMPIRICAL_RADIUS}), no assumption on its shape. The correlation is set to 0 beyond the radius: suited to correlations that vanish within it (τ ≲ 1).
 * <br>Findings (2026-12, SpotNoiseDiagnostic, background of 500 cells per dataset): fluo151127: w = 0, τ = 0.62; fluo160428: w = 0.05, τ = 0.66; 63ME121R: w = 0.80, τ = 0.72: the noise is far from white on some datasets, and a white-noise prediction of the noise of scale-space maps is wrong by up to 2 x; the predictions of this model match the tails of the background of the maps (Gaussian, Laplacian, radial symmetry, scales 1–4) within ~20%; the model is estimated equally well without known spots (values within 3 SD). Limit: on correlated noise (151127, 160428), the noise of the Laplacian at scales 1–2 is underestimated by ~10% (the shape of the measured correlation differs from the model), see SpotSegmenter#noiseNormalize. The empirical variant removes this error (tail / predicted SD of the Laplacian 1.03–1.12, nearly constant over scales 1–3.5) but ignores the correlation beyond {@link #EMPIRICAL_RADIUS} (Gaussian noise at scales ≥ 2.5 underestimated by up to ~20% on the correlated datasets); in spot detection it performs on par with or better than the noise measured on the maps
 */
public class CorrelatedNoiseModel {
    public static final int MAX_OFFSET = 4, EMPIRICAL_RADIUS = 6;
    public final double whiteFraction, tau;
    final double[][] empiricalKernel; // null: parametric model

    public CorrelatedNoiseModel(double whiteFraction, double tau) {
        this.whiteFraction = whiteFraction;
        this.tau = tau;
        this.empiricalKernel = null;
    }

    /**
     * Empirical model: noise = white noise convolved by a kernel h whose autocorrelation equals the measured correlation ρ within {@link #EMPIRICAL_RADIUS} (and 0 beyond): h = inverse DFT of √max(0, DFT(ρ)) (zero phase), on a periodic grid of {@link #EMPIRICAL_GRID} pixels
     * @param rho measured autocorrelation, rho[dy + R][dx + R] for |dx|, |dy| ≤ R = {@link #EMPIRICAL_RADIUS}, NaN: unknown (set to 0)
     */
    CorrelatedNoiseModel(double[][] rho, CorrelatedNoiseModel parametric) {
        this.whiteFraction = parametric == null ? Double.NaN : parametric.whiteFraction;
        this.tau = parametric == null ? Double.NaN : parametric.tau;
        this.empiricalKernel = kernelFromCorrelation(rho);
    }

    public boolean isEmpirical() {
        return empiricalKernel != null;
    }

    static final int EMPIRICAL_GRID = 32;

    /** @return centered kernel (size EMPIRICAL_GRID - 1) whose autocorrelation is {@param rho} (exactly when the power spectrum of rho is non-negative) */
    static double[][] kernelFromCorrelation(double[][] rho) {
        int N = EMPIRICAL_GRID, R = (rho.length - 1) / 2;
        double[] cos = new double[N];
        for (int i = 0; i < N; ++i) cos[i] = Math.cos(2 * Math.PI * i / N);
        // power spectrum (real: rho is symmetric)
        double[][] P = new double[N][N];
        for (int ky = 0; ky < N; ++ky) for (int kx = 0; kx < N; ++kx) {
            double v = 0;
            for (int dy = -R; dy <= R; ++dy) for (int dx = -R; dx <= R; ++dx) {
                double r = rho[dy + R][dx + R];
                if (Double.isNaN(r) || dx * dx + dy * dy > R * R) continue;
                v += r * cos[Math.floorMod(kx * dx + ky * dy, N)];
            }
            P[ky][kx] = Math.sqrt(Math.max(0, v));
        }
        int H = N / 2 - 1, W = 2 * H + 1;
        double[][] h = new double[W][W];
        for (int y = -H; y <= H; ++y) for (int x = -H; x <= H; ++x) {
            double v = 0;
            for (int ky = 0; ky < N; ++ky) for (int kx = 0; kx < N; ++kx) v += P[ky][kx] * cos[Math.floorMod(kx * x + ky * y, N)];
            h[y + H][x + H] = v / (N * N);
        }
        return h;
    }

    /**
     * Pooled autocorrelation of the background in XY, for offsets up to {@link #MAX_OFFSET} (half-plane: the autocorrelation is symmetric)
     */
    public static class Accumulator {
        final int R = EMPIRICAL_RADIUS, W = 2 * EMPIRICAL_RADIUS + 1;
        final double[][] sum = new double[R + 1][W], count = new double[R + 1][W];
        double sum0, count0;

        /**
         * Adds the pixel pairs of {@param mask} (located with offsets in {@param intensity}) whose values are within {@param clip} SD of the background level {@param mean}: values normalized by the background SD {@param sd}; values outside (e.g. spots) are ignored
         */
        public synchronized void add(Image intensity, ImageMask mask, double mean, double sd, double clip) {
            if (!(sd > 0)) return;
            for (int z = 0; z < mask.sizeZ(); ++z) {
                int zz = z + mask.zMin() - intensity.zMin();
                if (zz < 0 || zz >= intensity.sizeZ()) continue;
                for (int y = 0; y < mask.sizeY(); ++y) for (int x = 0; x < mask.sizeX(); ++x) {
                    if (!mask.insideMask(x + y * mask.sizeX(), z)) continue;
                    double v = value(intensity, mask, x, y, zz, mean, sd, clip);
                    if (Double.isNaN(v)) continue;
                    sum0 += v * v; count0 += 1;
                    for (int dy = 0; dy <= R; ++dy) for (int dx = -R; dx <= R; ++dx) {
                        if (dy == 0 && dx <= 0 || dx * dx + dy * dy > R * R) continue;
                        int xx = x + dx, yy = y + dy;
                        if (xx < 0 || yy < 0 || xx >= mask.sizeX() || yy >= mask.sizeY() || !mask.insideMask(xx + yy * mask.sizeX(), z)) continue;
                        double v2 = value(intensity, mask, xx, yy, zz, mean, sd, clip);
                        if (Double.isNaN(v2)) continue;
                        sum[dy][dx + R] += v * v2; count[dy][dx + R] += 1;
                    }
                }
            }
        }

        static double value(Image intensity, ImageMask mask, int x, int y, int z, double mean, double sd, double clip) {
            int xx = x + mask.xMin() - intensity.xMin(), yy = y + mask.yMin() - intensity.yMin();
            if (xx < 0 || yy < 0 || xx >= intensity.sizeX() || yy >= intensity.sizeY()) return Double.NaN;
            double v = (intensity.getPixel(xx, yy, z) - mean) / sd;
            return Math.abs(v) <= clip ? v : Double.NaN;
        }

        /** @return autocorrelation at offset (dx, dy), NaN if no pair */
        public double rho(int dx, int dy) {
            if (dy < 0 || dy == 0 && dx < 0) {dx = -dx; dy = -dy;}
            if (dx == 0 && dy == 0) return 1;
            if (dy > R || Math.abs(dx) > R || count[dy][dx + R] == 0 || count0 == 0) return Double.NaN;
            return sum[dy][dx + R] / count[dy][dx + R] / (sum0 / count0);
        }

        /** least-square fit of ρ(d) = (1-w) ρ<sub>τ</sub>(d) for 0 < d ≤ {@link #MAX_OFFSET}; null if no pair */
        public CorrelatedNoiseModel fit() {
            if (count0 == 0) return null;
            double best = Double.POSITIVE_INFINITY, bw = 1, bt = 0.5;
            for (int ti = 0; ti < TAU_GRID.length; ++ti) {
                double tau = TAU_GRID[ti];
                double[][] kr = kernelCorrelation(ti);
                double num = 0, den = 0;
                List<double[]> obs = new ArrayList<>();
                int M = MAX_OFFSET;
                for (int dy = 0; dy <= M; ++dy) for (int dx = -M; dx <= M; ++dx) {
                    double r = rho(dx, dy), d2 = dx * dx + dy * dy;
                    if (dy == 0 && dx <= 0 || d2 > M * M || Double.isNaN(r)) continue;
                    double e = kr[dy][dx + M];
                    num += e * r; den += e * e;
                    obs.add(new double[]{e, r});
                }
                if (den == 0) return null;
                double a = Math.max(0, Math.min(1, num / den)), err = 0;
                for (double[] o : obs) err += Math.pow(o[1] - a * o[0], 2);
                if (err < best) {best = err; bw = 1 - a; bt = tau;}
            }
            return new CorrelatedNoiseModel(bw, bt);
        }

        /** @return empirical model: simulated noise reproduces the measured correlation within {@link #EMPIRICAL_RADIUS} (see {@link CorrelatedNoiseModel#CorrelatedNoiseModel(double[][], CorrelatedNoiseModel)}); null if no pair */
        public CorrelatedNoiseModel empirical() {
            if (count0 == 0) return null;
            double[][] rho = new double[W][W];
            for (int dy = -R; dy <= R; ++dy) for (int dx = -R; dx <= R; ++dx) rho[dy + R][dx + R] = rho(dx, dy);
            return new CorrelatedNoiseModel(rho, fit());
        }
    }

    static final double[] TAU_GRID = java.util.stream.IntStream.rangeClosed(0, 185).mapToDouble(i -> 0.3 + 0.02 * i).toArray();
    static final double[][][] KERNEL_CORRELATION = new double[TAU_GRID.length][][];

    /** @return autocorrelation of the sampled gaussian kernel of scale TAU_GRID[tauIdx] (impulse response of the smoothing of {@link #simulate}), normalized at offset 0, for offsets [0, R] x [-R, R] */
    static synchronized double[][] kernelCorrelation(int tauIdx) {
        if (KERNEL_CORRELATION[tauIdx] != null) return KERNEL_CORRELATION[tauIdx];
        int R = MAX_OFFSET, W = 2 * R + 1, size = 2 * (int) Math.ceil(5 * TAU_GRID[tauIdx]) + 2 * R + 1, c = size / 2;
        ImageFloat delta = new ImageFloat("", size, size, 1);
        delta.setPixel(c, c, 0, 1);
        Image k = smooth(delta, TAU_GRID[tauIdx]);
        double[][] res = new double[R + 1][W];
        for (int dy = 0; dy <= R; ++dy) for (int dx = -R; dx <= R; ++dx) {
            double v = 0;
            for (int y = Math.max(0, -dy); y < Math.min(size, size - dy); ++y) for (int x = Math.max(0, -dx); x < Math.min(size, size - dx); ++x) v += k.getPixel(x, y, 0) * k.getPixel(x + dx, y + dy, 0);
            res[dy][dx + R] = v;
        }
        double v0 = res[0][R];
        for (double[] r : res) for (int i = 0; i < W; ++i) r[i] /= v0;
        KERNEL_CORRELATION[tauIdx] = res;
        return res;
    }

    static Image smooth(Image image, double tau) {
        return ImageDerivatives.gaussianSmooth(image, ImageDerivatives.getScaleArray(tau, image), false);
    }

    /**
     * @return simulated noise of unit SD, with the same calibration as {@param calibration} (if not null); planes are independent (no correlation in Z)
     */
    public Image simulate(int sizeX, int sizeY, int sizeZ, ImageProperties calibration, Random r) {
        List<ImageFloat> planes = new ArrayList<>(sizeZ);
        for (int z = 0; z < sizeZ; ++z) {
            if (empiricalKernel != null) {planes.add(convolve(empiricalKernel, sizeX, sizeY, r)); continue;}
            ImageFloat white = new ImageFloat("", sizeX, sizeY, 1), white2 = new ImageFloat("", sizeX, sizeY, 1);
            for (int i = 0; i < sizeX * sizeY; ++i) {white.setPixel(i, 0, r.nextGaussian()); white2.setPixel(i, 0, r.nextGaussian());}
            Image smooth = smooth(white2, tau);
            double sd = Math.sqrt(smooth.stream().map(v -> v * v).average().orElse(1));
            double a = Math.sqrt(whiteFraction), b = Math.sqrt(1 - whiteFraction) / sd;
            for (int i = 0; i < sizeX * sizeY; ++i) white.setPixel(i, 0, a * white.getPixel(i, 0) + b * smooth.getPixel(i, 0));
            planes.add(white);
        }
        ImageFloat res = sizeZ == 1 ? planes.get(0) : Image.mergeZPlanes(planes);
        if (calibration != null) res.setCalibration(calibration);
        return res;
    }

    /** white noise convolved by {@param h}, normalized to unit SD */
    static ImageFloat convolve(double[][] h, int sizeX, int sizeY, Random r) {
        int H = (h.length - 1) / 2, sx = sizeX + 2 * H, sy = sizeY + 2 * H;
        double[] white = new double[sx * sy];
        for (int i = 0; i < white.length; ++i) white[i] = r.nextGaussian();
        ImageFloat res = new ImageFloat("", sizeX, sizeY, 1);
        double ss = 0;
        for (int y = 0; y < sizeY; ++y) for (int x = 0; x < sizeX; ++x) {
            double v = 0;
            for (int dy = -H; dy <= H; ++dy) {
                int off = (y + H + dy) * sx + x + H;
                double[] hr = h[dy + H];
                for (int dx = -H; dx <= H; ++dx) v += hr[dx + H] * white[off + dx];
            }
            res.setPixel(x, y, 0, v);
            ss += v * v;
        }
        double sd = Math.sqrt(ss / (sizeX * sizeY));
        if (sd > 0) for (int i = 0; i < sizeX * sizeY; ++i) res.setPixel(i, 0, res.getPixel(i, 0) / sd);
        return res;
    }

    @Override
    public String toString() {
        if (empiricalKernel != null) return String.format(java.util.Locale.US, "empirical correlation (radius %d; fitted model: white fraction=%.3f, tau=%.2f)", EMPIRICAL_RADIUS, whiteFraction, tau);
        return String.format(java.util.Locale.US, "white fraction=%.3f, tau=%.2f", whiteFraction, tau);
    }
}
