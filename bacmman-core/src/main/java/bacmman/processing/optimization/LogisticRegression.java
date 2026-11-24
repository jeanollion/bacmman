package bacmman.processing.optimization;

import java.util.List;

/**
 * Logistic regression with a few features (Newton iterations, small L2 penalty for separable data): P(y = 1 | x) = 1 / (1 + exp(-(w·x + b))). Used to calibrate evidences of a processing step (e.g. link candidates) on curated data
 */
public class LogisticRegression {
    /** coefficients, then intercept */
    public final double[] weights;
    public final int samples, positives;
    public final double meanLogLikelihood;

    LogisticRegression(double[] weights, int samples, int positives, double meanLogLikelihood) {
        this.weights = weights;
        this.samples = samples;
        this.positives = positives;
        this.meanLogLikelihood = meanLogLikelihood;
    }

    public double logOdds(double[] x) {
        double s = weights[weights.length - 1];
        for (int i = 0; i < x.length; ++i) s += weights[i] * x[i];
        return s;
    }

    /**
     * @param x features of each sample
     * @param y 1 for positive samples, 0 otherwise
     * @param l2 penalty on the coefficients (not on the intercept), e.g. 1e-3
     * @return the fit, or null if there are no positive or no negative samples
     */
    public static LogisticRegression fit(List<double[]> x, List<Integer> y, double l2) {
        int n = x.size();
        if (n == 0) return null;
        int d = x.get(0).length, pos = 0;
        for (int v : y) pos += v;
        if (pos == 0 || pos == n) return null;
        double[] w = new double[d + 1];
        w[d] = Math.log((double) pos / (n - pos));
        for (int it = 0; it < 100; ++it) {
            double[] g = new double[d + 1];
            double[][] h = new double[d + 1][d + 1];
            for (int k = 0; k < n; ++k) {
                double[] xi = x.get(k);
                double s = w[d];
                for (int i = 0; i < d; ++i) s += w[i] * xi[i];
                double p = 1 / (1 + Math.exp(-s)), r = y.get(k) - p, q = p * (1 - p);
                for (int i = 0; i <= d; ++i) {
                    double xa = i < d ? xi[i] : 1;
                    g[i] += r * xa;
                    for (int j = 0; j <= d; ++j) h[i][j] += q * xa * (j < d ? xi[j] : 1);
                }
            }
            for (int i = 0; i < d; ++i) {
                g[i] -= l2 * n * w[i];
                h[i][i] += l2 * n;
            }
            double[] step = solve(h, g);
            if (step == null) break;
            double norm = 0;
            for (double s : step) norm += Math.abs(s);
            double scale = Math.min(1, 5 / norm);
            for (int i = 0; i <= d; ++i) w[i] += scale * step[i];
            if (norm < 1e-9) break;
        }
        double ll = 0;
        for (int k = 0; k < n; ++k) {
            double s = w[d];
            for (int i = 0; i < d; ++i) s += w[i] * x.get(k)[i];
            double p = Math.min(Math.max(1 / (1 + Math.exp(-s)), 1e-12), 1 - 1e-12);
            ll += y.get(k) == 1 ? Math.log(p) : Math.log(1 - p);
        }
        return new LogisticRegression(w, n, pos, ll / n);
    }

    /** Gaussian elimination with partial pivoting; null if singular */
    static double[] solve(double[][] a0, double[] b0) {
        int n = b0.length;
        double[][] a = new double[n][];
        for (int i = 0; i < n; ++i) a[i] = a0[i].clone();
        double[] b = b0.clone();
        for (int c = 0; c < n; ++c) {
            int p = c;
            for (int r = c + 1; r < n; ++r) if (Math.abs(a[r][c]) > Math.abs(a[p][c])) p = r;
            if (Math.abs(a[p][c]) < 1e-12) return null;
            double[] t = a[c]; a[c] = a[p]; a[p] = t;
            double tb = b[c]; b[c] = b[p]; b[p] = tb;
            for (int r = c + 1; r < n; ++r) {
                double f = a[r][c] / a[c][c];
                for (int k = c; k < n; ++k) a[r][k] -= f * a[c][k];
                b[r] -= f * b[c];
            }
        }
        double[] x = new double[n];
        for (int r = n - 1; r >= 0; --r) {
            double s = b[r];
            for (int k = r + 1; k < n; ++k) s -= a[r][k] * x[k];
            x[r] = s / a[r][r];
        }
        return x;
    }

    @Override
    public String toString() {
        return String.format("logistic regression: weights %s (samples: %d, positives: %d, mean log-likelihood: %.4f)", java.util.Arrays.toString(weights), samples, positives, meanLogLikelihood);
    }
}
