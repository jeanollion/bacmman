package bacmman.processing.optimization;

import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.json.simple.parser.ParseException;

import java.util.Arrays;
import java.util.List;

/**
 * Multivariate logistic regression: log-odds = b0 + Σ b_i (x_i - mean_i) / sd_i, fitted by Newton iterations (IRLS) with an L2 penalty on standardized features.
 * Used to calibrate the probability that a candidate object is true from several features (e.g. spot features). Serializable as JSON so that it can be stored in a parameter
 */
public class LogisticModel {
    public final String[] names;
    final double[] mean, sd, coef; // coef[0]: intercept

    LogisticModel(String[] names, double[] mean, double[] sd, double[] coef) {
        this.names = names;
        this.mean = mean;
        this.sd = sd;
        this.coef = coef;
    }

    /**
     * @param factor ratio of the old unit to the new unit of the features named {@param names} (e.g. distances in µm given in units of a scale s µm: factor = 1 / s)
     * @param power power of the unit of each feature (1: distance, 2: squared distance)
     * @return a copy of this model that expects these features in the new unit, with the same predictions
     */
    public LogisticModel withFeatureUnit(double factor, java.util.Map<String, Integer> power) {
        double[] m = mean.clone(), s = sd.clone();
        for (int i = 0; i < names.length; ++i) {
            Integer p = power.get(names[i]);
            if (p == null) continue;
            double f = Math.pow(factor, p);
            m[i] *= f;
            s[i] *= f;
        }
        return new LogisticModel(names, m, s, coef);
    }

    /**
     * @param names feature names
     * @param mean mean of each feature (standardization)
     * @param sd standard deviation of each feature (standardization)
     * @param coef intercept then one coefficient per standardized feature
     */
    public static LogisticModel of(String[] names, double[] mean, double[] sd, double[] coef) {
        if (mean.length != names.length || sd.length != names.length || coef.length != names.length + 1) throw new IllegalArgumentException("Logistic model: " + names.length + " features, " + mean.length + " means, " + sd.length + " standard deviations, " + coef.length + " coefficients (intercept included)");
        return new LogisticModel(names, mean.clone(), sd.clone(), coef.clone());
    }

    public double[] getMean() {
        return mean.clone();
    }

    public double[] getSd() {
        return sd.clone();
    }

    /** @return intercept then one coefficient per standardized feature */
    public double[] getCoefficients() {
        return coef.clone();
    }

    public int numFeatures() {
        return names.length;
    }

    /**
     * @return log-odds of {@param x} (features in the order of {@link #names}). Non-finite features are replaced by the training mean
     */
    public double logit(double[] x) {
        double l = coef[0];
        for (int i = 0; i < mean.length; ++i) {
            double v = Double.isFinite(x[i]) ? (x[i] - mean[i]) / sd[i] : 0;
            l += coef[i + 1] * v;
        }
        return l;
    }

    public double probability(double[] x) {
        return 1 / (1 + Math.exp(-logit(x)));
    }

    /**
     * @param X features (rows: samples)
     * @param y labels
     * @param l2 penalty on the coefficients of standardized features (not on the intercept)
     */
    public static LogisticModel fit(String[] names, List<double[]> X, List<Boolean> y, double l2) {
        int n = X.size(), p = names.length;
        if (n == 0) throw new IllegalArgumentException("no samples");
        double[] mean = new double[p], sd = new double[p];
        int[] count = new int[p];
        for (double[] x : X) for (int j = 0; j < p; ++j) if (Double.isFinite(x[j])) {
            mean[j] += x[j];
            ++count[j];
        }
        for (int j = 0; j < p; ++j) mean[j] = count[j] == 0 ? 0 : mean[j] / count[j];
        for (double[] x : X) for (int j = 0; j < p; ++j) if (Double.isFinite(x[j])) sd[j] += (x[j] - mean[j]) * (x[j] - mean[j]);
        for (int j = 0; j < p; ++j) {
            sd[j] = count[j] < 2 ? 1 : Math.sqrt(sd[j] / (count[j] - 1));
            if (!(sd[j] > 1e-12)) sd[j] = 1;
        }
        double[][] Z = new double[n][p + 1];
        for (int i = 0; i < n; ++i) {
            Z[i][0] = 1;
            for (int j = 0; j < p; ++j) Z[i][j + 1] = Double.isFinite(X.get(i)[j]) ? (X.get(i)[j] - mean[j]) / sd[j] : 0;
        }
        double[] b = new double[p + 1];
        long pos = y.stream().filter(v -> v).count();
        b[0] = Math.log((pos + 0.5) / (n - pos + 0.5));
        for (int it = 0; it < 50; ++it) {
            double[] g = new double[p + 1];
            double[][] H = new double[p + 1][p + 1];
            for (int i = 0; i < n; ++i) {
                double l = 0;
                for (int j = 0; j <= p; ++j) l += b[j] * Z[i][j];
                double pr = 1 / (1 + Math.exp(-l));
                double w = Math.max(pr * (1 - pr), 1e-9);
                double r = (y.get(i) ? 1 : 0) - pr;
                for (int j = 0; j <= p; ++j) {
                    g[j] += r * Z[i][j];
                    for (int k = j; k <= p; ++k) H[j][k] += w * Z[i][j] * Z[i][k];
                }
            }
            for (int j = 1; j <= p; ++j) {
                g[j] -= l2 * b[j];
                H[j][j] += l2;
            }
            for (int j = 0; j <= p; ++j) for (int k = 0; k < j; ++k) H[j][k] = H[k][j];
            double[] step = solve(H, g);
            // step halving: undamped Newton steps can diverge (e.g. nearly separable data with correlated features); a full step that improves the penalized log-likelihood is taken as is
            double f0 = penalizedLogLikelihood(Z, y, b, l2), max = 0;
            double[] nb = new double[p + 1];
            for (int half = 0; half < 30; ++half) {
                for (int j = 0; j <= p; ++j) nb[j] = b[j] + step[j];
                if (penalizedLogLikelihood(Z, y, nb, l2) >= f0 - 1e-12 * Math.abs(f0)) break;
                for (int j = 0; j <= p; ++j) step[j] /= 2;
            }
            for (int j = 0; j <= p; ++j) {
                b[j] += step[j];
                max = Math.max(max, Math.abs(step[j]));
            }
            if (max < 1e-8) break;
        }
        return new LogisticModel(names, mean, sd, b);
    }

    /** log-likelihood of the standardized data {@param Z} (first column: 1) minus the L2 penalty of the coefficients (intercept excluded) */
    static double penalizedLogLikelihood(double[][] Z, List<Boolean> y, double[] b, double l2) {
        double ll = 0;
        for (int i = 0; i < Z.length; ++i) {
            double l = 0;
            for (int j = 0; j < b.length; ++j) l += b[j] * Z[i][j];
            double m = y.get(i) ? l : -l; // log sigmoid(m), stable for large |m|
            ll += m < 0 ? m - Math.log1p(Math.exp(m)) : -Math.log1p(Math.exp(-m));
        }
        for (int j = 1; j < b.length; ++j) ll -= 0.5 * l2 * b[j] * b[j];
        return ll;
    }

    static double[] solve(double[][] A, double[] b) {
        int n = b.length;
        double[][] M = new double[n][n + 1];
        for (int i = 0; i < n; ++i) {
            System.arraycopy(A[i], 0, M[i], 0, n);
            M[i][n] = b[i];
        }
        for (int c = 0; c < n; ++c) {
            int piv = c;
            for (int r = c + 1; r < n; ++r) if (Math.abs(M[r][c]) > Math.abs(M[piv][c])) piv = r;
            double[] t = M[c]; M[c] = M[piv]; M[piv] = t;
            if (Math.abs(M[c][c]) < 1e-14) continue;
            for (int r = 0; r < n; ++r) if (r != c) {
                double f = M[r][c] / M[c][c];
                for (int k = c; k <= n; ++k) M[r][k] -= f * M[c][k];
            }
        }
        double[] x = new double[n];
        for (int i = 0; i < n; ++i) x[i] = Math.abs(M[i][i]) < 1e-14 ? 0 : M[i][n] / M[i][i];
        return x;
    }

    /**
     * @return mean log-likelihood of the labels
     */
    public double meanLogLikelihood(List<double[]> X, List<Boolean> y) {
        double s = 0;
        for (int i = 0; i < X.size(); ++i) {
            double p = Math.min(1 - 1e-12, Math.max(1e-12, probability(X.get(i))));
            s += y.get(i) ? Math.log(p) : Math.log(1 - p);
        }
        return s / X.size();
    }

    /**
     * @return area under the ROC curve of the log-odds (rank statistic)
     */
    public double auc(List<double[]> X, List<Boolean> y) {
        int n = X.size();
        Integer[] idx = new Integer[n];
        double[] s = new double[n];
        for (int i = 0; i < n; ++i) {
            idx[i] = i;
            s[i] = logit(X.get(i));
        }
        Arrays.sort(idx, (a, b) -> Double.compare(s[a], s[b]));
        double rankSum = 0;
        long pos = 0;
        for (int r = 0; r < n; ) {
            int e = r;
            while (e + 1 < n && s[idx[e + 1]] == s[idx[r]]) ++e;
            double avgRank = (r + e) / 2. + 1;
            for (int k = r; k <= e; ++k) if (y.get(idx[k])) {
                rankSum += avgRank;
                ++pos;
            }
            r = e + 1;
        }
        long neg = n - pos;
        if (pos == 0 || neg == 0) return Double.NaN;
        return (rankSum - pos * (pos + 1) / 2.) / (pos * (double) neg);
    }

    public JSONObject toJSON() {
        JSONObject o = new JSONObject();
        JSONArray n = new JSONArray(), m = new JSONArray(), s = new JSONArray(), c = new JSONArray();
        n.addAll(Arrays.asList(names));
        for (double v : mean) m.add(v);
        for (double v : sd) s.add(v);
        for (double v : coef) c.add(v);
        o.put("features", n);
        o.put("mean", m);
        o.put("sd", s);
        o.put("coef", c);
        return o;
    }

    public static LogisticModel fromJSON(String json) {
        try {
            JSONObject o = (JSONObject) new JSONParser().parse(json);
            JSONArray n = (JSONArray) o.get("features"), m = (JSONArray) o.get("mean"), s = (JSONArray) o.get("sd"), c = (JSONArray) o.get("coef");
            String[] names = new String[n.size()];
            for (int i = 0; i < names.length; ++i) names[i] = (String) n.get(i);
            return new LogisticModel(names, toArray(m), toArray(s), toArray(c));
        } catch (ParseException | ClassCastException | NullPointerException e) {
            throw new IllegalArgumentException("invalid logistic model: " + json, e);
        }
    }

    static double[] toArray(JSONArray a) {
        double[] r = new double[a.size()];
        for (int i = 0; i < r.length; ++i) r[i] = ((Number) a.get(i)).doubleValue();
        return r;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder(String.format("intercept %.3f", coef[0]));
        for (int i = 0; i < names.length; ++i) sb.append(String.format(", %s %.3f", names[i], coef[i + 1]));
        return sb.toString();
    }
}
