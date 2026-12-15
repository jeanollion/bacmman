package bacmman.processing.linking.ilp;

import bacmman.image.Histogram;
import bacmman.image.HistogramFactory;
import bacmman.plugins.plugins.thresholders.ModeFit;
import bacmman.configuration.experiment.Experiment;
import bacmman.core.Core;
import bacmman.data_structure.MasterDAOFactory;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.image.Image;
import bacmman.image.ImageMask;
import bacmman.image.ImageMask2D;
import bacmman.plugins.ProcessingPipeline;
import bacmman.processing.optimization.CuratedTracks;
import org.junit.Assume;
import org.junit.Test;

import java.util.*;
import java.util.function.Function;

/**
 * Background estimation (mean, sd) of small cells: simulation.
 * Cells of N pixels: gaussian background (mean 100, sd 10), a fraction of pixels covered by spots (amplitude A sd, gaussian profile), and a fraction of edge pixels with a lower mean (blurred cell border).
 * Estimators: ModeFit (histogram, default binning), truncated gaussian fit on the raw values (no histogram), median / MAD.
 * Run with -Dilp.bgSim=true
 * Real data ({@link #realCells}): bacteria of the curated tracks, pre-filtered spot channel: temporal jitter of the estimates (|log sd(t+1) - log sd(t)| for the same bacterium) and error relative to a reference estimated on the pixels of frames t-2..t+2 of the bacterium (each frame centered on its median), by cell size; full mask and mask without its border pixels. Run with -Dilp.datasets=DIR1,DIR2 -Dilp.bgReal=true
 */
public class BackgroundSmallCellsDiagnostic {
    static final double MU = 100, SD = 10;

    @Test
    public void simulate() {
        Assume.assumeTrue(Boolean.getBoolean("ilp.bgSim"));
        int reps = Integer.getInteger("ilp.bgReps", 2000);
        Map<String, Function<double[], double[]>> est = new LinkedHashMap<>();
        est.put("ModeFitHisto", v -> ModeFit.fitHistogram(HistogramFactory.getHistogram(() -> Arrays.stream(v)), ModeFit.DEFAULT_LOWER_EXTENT, ModeFit.DEFAULT_UPPER_EXTENT));
        est.put("ModeFit", v -> ModeFit.fit(v, bacmman.image.HistogramBinning.linear(HistogramFactory.BIN_SIZE_METHOD.DEFAULT)));
        est.put("MedianMAD", BackgroundSmallCellsDiagnostic::medianMAD);
        for (double spotFrac : new double[]{0, 0.1, 0.25}) {
            for (double edgeFrac : new double[]{0, 0.3}) {
                for (int n : new int[]{25, 50, 100, 200, 300, 400, 500, 1000}) {
                    StringBuilder sb = new StringBuilder(String.format("N=%4d spots=%.2f edges=%.1f |", n, spotFrac, edgeFrac));
                    for (Map.Entry<String, Function<double[], double[]>> e : est.entrySet()) {
                        Random r = new Random(n * 31L + (long) (spotFrac * 100) * 7 + (long) (edgeFrac * 10));
                        double sm = 0, sm2 = 0, ss = 0, ss2 = 0; // error of mean / sd, in units of SD ; log ratio of sd
                        double worst = 0;
                        for (int i = 0; i < reps; ++i) {
                            double[] v = cell(r, n, spotFrac, edgeFrac);
                            double[] ms = e.getValue().apply(v);
                            double em = (ms[0] - MU) / SD, es = Math.log(ms[1] / SD);
                            sm += em; sm2 += em * em; ss += es; ss2 += es * es;
                            worst = Math.max(worst, Math.abs(es));
                        }
                        sb.append(String.format(" %s mean bias %+.2f rmse %.2f | sd log-bias %+.2f log-rmse %.2f |", e.getKey(), sm / reps, Math.sqrt(sm2 / reps), ss / reps, Math.sqrt(ss2 / reps)));
                    }
                    System.out.println("BGSIM " + sb);
                }
            }
        }
    }

    @Test
    public void realCells() throws Exception {
        String datasets = System.getProperty("ilp.datasets");
        Assume.assumeTrue(datasets != null && Boolean.getBoolean("ilp.bgReal"));
        Core.getCore();
        Map<String, Function<double[], double[]>> est = new LinkedHashMap<>();
        est.put("ModeFit", v -> ModeFit.fit(HistogramFactory.getHistogram(() -> Arrays.stream(v))));
        est.put("TruncGauss", BackgroundSmallCellsDiagnostic::truncatedGaussian);
        est.put("MedianMAD", BackgroundSmallCellsDiagnostic::medianMAD);
        int[] bins = {0, 50, 100, 200, 400, 100000};
        for (String dir : datasets.split(",")) {
            MasterDAO<?, ?> db = MasterDAOFactory.getDAO(java.nio.file.Paths.get(dir));
            db.setConfigurationReadOnly(true);
            try {
                Experiment xp = db.getExperiment();
                int oc = xp.getStructureIdx("Spots"), boc = xp.getStructureIdx("Bacteria");
                CuratedTracks curated = CuratedTracks.fromSelection(db, oc, db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals("curated_bacteria")).findAny().orElseThrow(IllegalArgumentException::new));
                ProcessingPipeline<?> pp = xp.getStructure(oc).getProcessingScheme();
                // per mask type, estimator, size bin: {count, sum jitter, sum |err ref|, sum err ref}
                Map<String, double[][]> stats = new LinkedHashMap<>();
                List<Integer> sizes = new ArrayList<>();
                for (CuratedTracks.Track t : curated.getTracks()) {
                    synchronized (t) {
                        pp.getTrackPreFilters(true).filter(oc, t.parentTrack);
                        Map<SegmentedObject, double[][]> values = new HashMap<>(); // bacterium -> {full, inner}
                        for (SegmentedObject p : t.parentTrack) {
                            Image im = p.getPreFilteredImage(oc);
                            p.getChildren(boc).forEach(b -> values.put(b, pixels(im, b)));
                        }
                        for (int inner = 0; inner <= 1; ++inner) {
                            for (Map.Entry<String, Function<double[], double[]>> e : est.entrySet()) {
                                double[][] st = stats.computeIfAbsent((inner == 1 ? "inner " : "full  ") + e.getKey(), k -> new double[bins.length - 1][4]);
                                Map<SegmentedObject, Double> logSd = new HashMap<>();
                                for (Map.Entry<SegmentedObject, double[][]> v : values.entrySet()) if (v.getValue()[inner].length >= 5) logSd.put(v.getKey(), Math.log(e.getValue().apply(v.getValue()[inner])[1]));
                                for (Map.Entry<SegmentedObject, Double> v : logSd.entrySet()) {
                                    SegmentedObject b = v.getKey();
                                    int n = values.get(b)[inner].length;
                                    if (inner == 0 && e.getKey().equals("ModeFit")) sizes.add(n);
                                    int bin = 0;
                                    while (bin < bins.length - 2 && n >= bins[bin + 1]) ++bin;
                                    // reference: pooled pixels of frames t-2..t+2 (same bacterium track), each centered on its median
                                    List<double[]> pool = new ArrayList<>();
                                    SegmentedObject c = b;
                                    for (int k = 0; k < 2 && c.getPrevious() != null && c.getPrevious().getNext() == c; ++k) c = c.getPrevious();
                                    for (int k = 0; k < 5 && c != null; ++k) {
                                        double[] vv = values.get(c) == null ? null : values.get(c)[inner];
                                        if (vv != null && vv.length >= 5) pool.add(vv);
                                        SegmentedObject nx = c.getNext();
                                        c = nx != null && nx.getPrevious() == c ? nx : null;
                                    }
                                    if (pool.size() < 4) continue;
                                    double[] pooled = pool.stream().flatMapToDouble(a -> { double m = medianMAD(a)[0]; return Arrays.stream(a).map(x -> x - m); }).toArray();
                                    double ref = Math.log(truncatedGaussian(pooled)[1]);
                                    SegmentedObject nx = b.getNext();
                                    Double next = nx != null && nx.getPrevious() == b ? logSd.get(nx) : null;
                                    if (next == null) continue;
                                    st[bin][0]++;
                                    st[bin][1] += Math.abs(next - v.getValue());
                                    st[bin][2] += Math.abs(v.getValue() - ref);
                                    st[bin][3] += v.getValue() - ref;
                                }
                            }
                        }
                    }
                }
                Collections.sort(sizes);
                System.out.println("BGREAL " + db.getDBName() + " bacteria sizes (pixels): " + String.format("10%% %d 25%% %d 50%% %d 75%% %d 90%% %d n=%d", sizes.get(sizes.size() / 10), sizes.get(sizes.size() / 4), sizes.get(sizes.size() / 2), sizes.get(3 * sizes.size() / 4), sizes.get(9 * sizes.size() / 10), sizes.size()));
                for (Map.Entry<String, double[][]> e : stats.entrySet()) {
                    StringBuilder sb = new StringBuilder("BGREAL " + db.getDBName() + " " + e.getKey() + " |");
                    for (int bin = 0; bin < bins.length - 1; ++bin) {
                        double[] st = e.getValue()[bin];
                        if (st[0] == 0) continue;
                        sb.append(String.format(" N[%d,%d) n=%d jitter %.3f |err| %.3f bias %+.3f |", bins[bin], bins[bin + 1], (int) st[0], st[1] / st[0], st[2] / st[0], st[3] / st[0]));
                    }
                    System.out.println(sb);
                }
            } finally {
                db.unlockConfiguration();
                db.clearCache(false, false, true);
            }
        }
    }

    /** @return {pixels of the bacterium, pixels of the bacterium that have their 4 neighbors in the mask} */
    static double[][] pixels(Image im, SegmentedObject b) {
        Image crop = im.cropWithOffset(b.getBounds());
        ImageMask mask = b.getMask().sizeZ() != crop.sizeZ() ? new ImageMask2D(b.getMask()) : b.getMask();
        List<Double> full = new ArrayList<>(), inner = new ArrayList<>();
        for (int z = 0; z < mask.sizeZ(); ++z) for (int y = 0; y < mask.sizeY(); ++y) for (int x = 0; x < mask.sizeX(); ++x) {
            if (!mask.insideMask(x, y, z)) continue;
            double v = crop.getPixel(x, y, z);
            full.add(v);
            boolean in = x > 0 && y > 0 && x < mask.sizeX() - 1 && y < mask.sizeY() - 1 && mask.insideMask(x - 1, y, z) && mask.insideMask(x + 1, y, z) && mask.insideMask(x, y - 1, z) && mask.insideMask(x, y + 1, z);
            if (in) inner.add(v);
        }
        return new double[][]{full.stream().mapToDouble(d -> d).toArray(), inner.stream().mapToDouble(d -> d).toArray()};
    }

    static double[] cell(Random r, int n, double spotFrac, double edgeFrac) {
        double[] v = new double[n];
        int nSpot = (int) Math.round(spotFrac * n), nEdge = (int) Math.round(edgeFrac * n);
        for (int i = 0; i < n; ++i) {
            double x = MU + SD * r.nextGaussian();
            if (i < nSpot) { // spot pixels: profile exp(-d²/2) of amplitude 3-8 sd, pixels at radius uniform in [0, 2]
                double amp = (3 + 5 * r.nextDouble()) * SD, d = 2 * r.nextDouble();
                x += amp * Math.exp(-d * d / 2);
            } else if (i >= n - nEdge) { // edge: lower intensity (blur of the cell border): 30-90% of the background signal above an offset of 0.5 MU
                x -= (0.1 + 0.6 * r.nextDouble()) * 0.5 * MU;
            }
            v[i] = x;
        }
        return v;
    }

    // truncated normal on [mu - A sd, mu + B sd]: moments of the standard normal truncated to [-A, B]
    static final double A = 2, B = 1;
    static final double TM, TV;
    static {
        double pa = phi(-A), pb = phi(B), Z = cdf(B) - cdf(-A);
        TM = (pa - pb) / Z;
        TV = 1 + (-A * pa - B * pb) / Z - TM * TM;
    }
    static double phi(double x) { return Math.exp(-x * x / 2) / Math.sqrt(2 * Math.PI); }
    static double cdf(double x) { return 0.5 * erfc(-x / Math.sqrt(2)); }
    static double erfc(double z) { // Numerical Recipes erfc approximation
        double t = 1 / (1 + 0.5 * Math.abs(z));
        double ans = t * Math.exp(-z * z - 1.26551223 + t * (1.00002368 + t * (0.37409196 + t * (0.09678418 + t * (-0.18628806 + t * (0.27886807 + t * (-1.13520398 + t * (1.48851587 + t * (-0.82215223 + t * 0.17087277)))))))));
        return z >= 0 ? ans : 2 - ans;
    }

    /** iterative fit of a gaussian on the values within [mu - A sd, mu + B sd] (same window as ModeFit), corrected for the truncation; initialized with median / MAD */
    public static double[] truncatedGaussian(double[] v) {
        double[] ms = medianMAD(v);
        double mu = ms[0], sd = ms[1];
        for (int it = 0; it < 50; ++it) {
            double lo = mu - A * sd, hi = mu + B * sd, s = 0, s2 = 0;
            int c = 0;
            for (double x : v) if (x >= lo && x <= hi) { s += x; s2 += x * x; ++c; }
            if (c < 3) break;
            double m = s / c, var = Math.max(0, s2 / c - m * m);
            double nsd = Math.sqrt(var / TV), nmu = m - nsd * TM;
            boolean conv = Math.abs(nmu - mu) < 1e-3 * sd && Math.abs(nsd - sd) < 1e-3 * sd;
            mu = nmu; sd = nsd;
            if (conv) break;
        }
        return new double[]{mu, sd};
    }

    public static double[] medianMAD(double[] v) {
        double[] s = v.clone();
        Arrays.sort(s);
        double med = q(s, 0.5);
        double[] d = new double[s.length];
        for (int i = 0; i < s.length; ++i) d[i] = Math.abs(s[i] - med);
        Arrays.sort(d);
        return new double[]{med, 1.4826 * q(d, 0.5)};
    }

    static double q(double[] sorted, double f) {
        double p = f * (sorted.length - 1);
        int i = (int) Math.floor(p);
        return i + 1 < sorted.length ? sorted[i] + (p - i) * (sorted[i + 1] - sorted[i]) : sorted[i];
    }
}
