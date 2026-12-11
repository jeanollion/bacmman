package bacmman.processing.linking.ilp;

import bacmman.configuration.experiment.Experiment;
import bacmman.core.Core;
import bacmman.data_structure.MasterDAOFactory;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.image.*;
import bacmman.plugins.ProcessingPipeline;
import bacmman.plugins.plugins.segmenters.BackgroundEstimation;
import bacmman.plugins.plugins.segmenters.SpotSegmenter;
import bacmman.plugins.plugins.thresholders.ModeFit;
import bacmman.processing.RadialSymmetryScaleSpace;
import bacmman.processing.optimization.*;
import bacmman.utils.geom.Point;
import org.junit.Assume;
import org.junit.Test;

import java.io.PrintWriter;
import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Background noise of the spot maps (Gaussian, Laplacian, radial symmetry) per cell and scale, on curated data (evaluation half of the stable split):
 * for each cell, map and scale: estimations of the background MEAN / SD on all the values of the cell (ModeFit default window, ModeFit lower side, split normal: SD of each side of the mode),
 * reference tails measured on the background pixels (farther than 4 pixels from curated spots): (q99 - µ) / 2.326 and (µ - q01) / 2.326, skewness; values of the maps at the curated spots.
 * Predicted noise: autocorrelation ρ of the background intensity (pixels farther than 4 pixels from curated spots, minus the background level of the cell) pooled over the cells, offsets up to {@link #RHO_RADIUS};
 * predicted ratio SD(map) / SD(intensity): white noise (ρ = δ), linear maps: Σ ρ(d) A<sub>K</sub>(d) with A<sub>K</sub> the autocorrelation of the impulse response of the map, and simulation (all maps): noise model w·white + (1-w)·white smoothed at τ (ρ(d) = (1-w) exp(-d²/4τ²) for d > 0, fitted on d ≤ 4), maps computed on simulated noise.
 * Findings (2026-12, 500 cells per dataset): noise model w = 0 / 0.05 / 0.80, τ = 0.62 / 0.66 / 0.72 (151127 / 160428 / 63ME); predictions (Σ ρ·A_K for G and L, simulation for all maps) match the background tail as well as the pooled measurement for the Laplacian and the radial symmetry, better for the Gaussian at large scales; white noise is off by up to 2 x (see SpotSegmenter#noiseNormalize).
 * Run with -Dspot.datasets=DIRS [-Dspot.selection.DIRNAME=...] [-Dspot.excludeFrames.DIRNAME=...] -Dspot.noise=OUTPUT_DIR [-Dspot.noise.maxCells=400]. Writes noise-DIRNAME.csv (cells), noisespots-DIRNAME.csv, rho-DIRNAME.csv and pred-DIRNAME.csv
 */
public class SpotNoiseDiagnostic {
    static final double[] SCALES = {1, 1.5, 2, 2.5, 3, 3.5, 4};
    static final String[] MAPS = {"G", "L", "RS", "RSsqrt", "RScbrt"};
    static final int RHO_RADIUS = 10; // RS transformed by a signed power (1/2, 1/3): gaussianization of the skewed background

    static void log(String s) {
        System.out.println("NOISE " + s);
    }

    @Test
    public void run() throws Exception {
        String datasets = System.getProperty("spot.datasets"), output = System.getProperty("spot.noise");
        Assume.assumeTrue(datasets != null && output != null);
        Core.getCore();
        for (String dir : datasets.split(",")) {
            MasterDAO<?, ?> db = MasterDAOFactory.getDAO(Paths.get(dir));
            db.setConfigurationReadOnly(true);
            try {
                Experiment xp = db.getExperiment();
                String name = Paths.get(dir).getFileName().toString();
                int oc = xp.getStructureIdx("Spots");
                String selName = System.getProperty("spot.selection." + name, "*");
                CuratedTracks curated = "*".equals(selName) ? CuratedTracks.fromPositions(db, oc, Arrays.asList(xp.getPositionsAsString()))
                        : CuratedTracks.fromSelection(db, oc, db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals(selName)).findAny().get(), ProcessingPipeline.PARENT_TRACK_MODE.MULTIPLE_INTERVALS);
                String excl = System.getProperty("spot.excludeFrames." + name, "");
                if (!excl.isEmpty()) {
                    Set<Integer> excluded = Arrays.stream(excl.split(",")).map(f -> Integer.parseInt(f.trim())).collect(Collectors.toSet());
                    curated.excludeFrames(excluded::contains);
                }
                List<CuratedTracks.Track> test = curated.stableSplit().get(1);
                // pre-filtered images
                new ProcessingOptimizer(SpotScaleBenchmark.pipeline(xp.getStructure(oc).getProcessingPipelineParameter(), "LAP-PROP", new double[]{2, 2, 0.5}, new double[]{2, 2, 0.5}, "CONE"), oc, test).evaluateSegmentation(test);
                run(name, oc, xp.experimentStructure.getSegmentationParentObjectClassIdx(oc), test, output);
            } finally {
                db.clearCache(true, true, true);
            }
        }
    }

    static void run(String name, int oc, int cellIdx, List<CuratedTracks.Track> test, String output) throws Exception {
        int maxCells = Integer.getInteger("spot.noise.maxCells", 400);
        BackgroundEstimation be = new BackgroundEstimation();
        Random rand = new Random(0);
        List<SegmentedObject> parents = test.stream().flatMap(t -> t.parentTrack.stream()).collect(Collectors.toList());
        Collections.shuffle(parents, rand);
        Map<Integer, List<SegmentedObject>> gtByFrame = new HashMap<>();
        for (CuratedTracks.Track t : test) t.sample(oc).groundTruth.forEach((f, l) -> gtByFrame.computeIfAbsent(f, k -> new ArrayList<>()).addAll(l));
        int cellCount = 0, spotCount = 0;
        int R = RHO_RADIUS, W = 2 * R + 1;
        double[][] covSum = new double[W][W], covCount = new double[W][W];
        bacmman.processing.CorrelatedNoiseModel.Accumulator acc = new bacmman.processing.CorrelatedNoiseModel.Accumulator(); // estimation of SpotSegmenter: no curated spots, values within 3 SD
        long t0 = System.currentTimeMillis();
        try (PrintWriter out = new PrintWriter(Paths.get(output, "noise-" + name + ".csv").toString());
             PrintWriter outS = new PrintWriter(Paths.get(output, "noisespots-" + name + ".csv").toString())) {
            out.println("dataset,cell,nPix,nBg,nSpots,rawMean,rawSD,map,scale,muA,sdA,muL,sdL,sdLeft,sdRight,tailUp,tailDown,skew,median");
            outS.println("dataset,cell,map,scale,value");
            for (SegmentedObject p : parents) {
                if (cellCount >= maxCells) break;
                List<SegmentedObject> cells = p.getStructureIdx() == cellIdx ? Collections.singletonList(p) : p.getChildren(cellIdx).collect(Collectors.toList());
                if (cells.isEmpty()) continue;
                List<SegmentedObject> gts = gtByFrame.getOrDefault(p.getFrame(), Collections.emptyList()).stream().filter(g -> p.getBounds().containsWithOffset(g.getRegion().getCenterOrGeomCenter())).collect(Collectors.toList());
                Image pf = p.getPreFilteredImage(oc);
                final Image im = pf != null ? pf : p.getRawImage(oc);
                Image[][] maps = new Image[MAPS.length][SCALES.length];
                for (int i = 0; i < SCALES.length; ++i) {
                    double s = SCALES[i];
                    maps[0][i] = SpotSegmenter.computeGaussian(im, s, s);
                    maps[1][i] = SpotSegmenter.computeLaplacian(im, s, s, true);
                    maps[2][i] = RadialSymmetryScaleSpace.transform(im, s, 1, false);
                    maps[3][i] = signedPower(maps[2][i], 0.5);
                    maps[4][i] = signedPower(maps[2][i], 1. / 3);
                }
                for (SegmentedObject cell : cells) {
                    if (cellCount >= maxCells) break;
                    ImageMask cellMask = cell.getMask();
                    List<Point> spots = gts.stream().map(g -> g.getRegion().getCenterOrGeomCenter()).filter(c -> {
                        int z = cellMask.sizeZ() == 1 ? cellMask.zMin() : (int) Math.round(c.getWithDimCheck(2));
                        int x = (int) Math.round(c.get(0)), y = (int) Math.round(c.get(1));
                        return cellMask.containsWithOffset(x, y, z) && cellMask.insideMaskWithOffset(x, y, z);
                    }).collect(Collectors.toList());
                    Image rawCrop = im.cropWithOffset(cell.getBounds());
                    double[] ms = be.getMeanAndSigma(rawCrop, cellMask);
                    int id = cellCount++;
                    acc.add(im, cellMask, ms[0], ms[1], 3);
                    // autocovariance of the background intensity
                    BoundingBox cb = cell.getBounds();
                    BoundingBox.loop(cb, (x, y, z) -> {
                        if (!isBg(cellMask, spots, x, y)) return;
                        double v = im.getPixel(x - im.xMin(), y - im.yMin(), 0) - ms[0];
                        for (int dy = -R; dy <= R; ++dy) for (int dx = -R; dx <= R; ++dx) {
                            int xx = x + dx, yy = y + dy;
                            if (xx < cb.xMin() || xx > cb.xMax() || yy < cb.yMin() || yy > cb.yMax() || !isBg(cellMask, spots, xx, yy)) continue;
                            covSum[dy + R][dx + R] += v * (im.getPixel(xx - im.xMin(), yy - im.yMin(), 0) - ms[0]);
                            covCount[dy + R][dx + R] += 1;
                        }
                    });
                    for (int m = 0; m < MAPS.length; ++m) for (int i = 0; i < SCALES.length; ++i) {
                        Image map = maps[m][i];
                        List<Double> all = new ArrayList<>(), bg = new ArrayList<>();
                        BoundingBox.loop(cell.getBounds(), (x, y, z) -> {
                            if (!cellMask.insideMaskWithOffset(x, y, cellMask.sizeZ() == 1 ? cellMask.zMin() : z)) return;
                            double v = map.getPixel(x - map.xMin(), y - map.yMin(), 0);
                            all.add(v);
                            for (Point c : spots) if (Math.hypot(c.get(0) - x, c.get(1) - y) <= 4) return;
                            bg.add(v);
                        });
                        if (all.size() < 20) continue;
                        double[] a = all.stream().mapToDouble(d -> d).toArray();
                        double[] fA = ModeFit.fitValues(a, ModeFit.DEFAULT_LOWER_EXTENT, ModeFit.DEFAULT_UPPER_EXTENT);
                        double[] fL = ModeFit.fitValues(a, 3, 0.5);
                        double[] split = splitSigma(a, fA[0], fA[1]);
                        double tailUp = Double.NaN, tailDown = Double.NaN, skew = Double.NaN, med = Double.NaN;
                        if (bg.size() >= 50) {
                            double[] b = bg.stream().mapToDouble(d -> d).sorted().toArray();
                            tailUp = (quantile(b, 0.99) - fA[0]) / 2.326;
                            tailDown = (fA[0] - quantile(b, 0.01)) / 2.326;
                            skew = skewness(b);
                            med = quantile(b, 0.5);
                        }
                        out.println(String.format(Locale.US, "%s,%d,%d,%d,%d,%.5g,%.5g,%s,%.2f,%.5g,%.5g,%.5g,%.5g,%.5g,%.5g,%.5g,%.5g,%.4f,%.5g", name, id, a.length, bg.size(), spots.size(), ms[0], ms[1], MAPS[m], SCALES[i], fA[0], fA[1], fL[0], fL[1], split[0], split[1], tailUp, tailDown, skew, med));
                        for (Point c : spots) outS.println(String.format(Locale.US, "%s,%d,%s,%.2f,%.5g", name, id, MAPS[m], SCALES[i], SpotDiagnostic.valueAt(map, c.get(0), c.get(1))));
                    }
                    spotCount += spots.size();
                }
            }
        }
        log(String.format("%s: %d cells, %d curated spots, %ds", name, cellCount, spotCount, (System.currentTimeMillis() - t0) / 1000));
        // predicted noise
        double[][] rho = new double[W][W];
        double c0 = covSum[R][R] / covCount[R][R];
        for (int dy = 0; dy < W; ++dy) for (int dx = 0; dx < W; ++dx) rho[dy][dx] = covCount[dy][dx] > 0 ? covSum[dy][dx] / covCount[dy][dx] / c0 : 0;
        double[] model = fitModel(rho);
        log(name + ": noise model of SpotSegmenter (values within 3 SD, spots not excluded): " + acc.fit());
        log(String.format(Locale.US, "%s: noise model white fraction w=%.3f, correlation scale tau=%.2f, rho(1)=%.3f rho(2)=%.3f rho(4)=%.3f", name, model[0], model[1], (rho[R][R+1] + rho[R+1][R]) / 2, (rho[R][R+2] + rho[R+2][R]) / 2, (rho[R][R+4] + rho[R+4][R]) / 2));
        try (PrintWriter out = new PrintWriter(Paths.get(output, "rho-" + name + ".csv").toString())) {
            out.println("dx,dy,rho,count");
            for (int dy = 0; dy < W; ++dy) for (int dx = 0; dx < W; ++dx) out.println(String.format(Locale.US, "%d,%d,%.5g,%.0f", dx - R, dy - R, rho[dy][dx], covCount[dy][dx]));
        }
        Image sim = simulate(model[0], model[1], 400, new Random(1));
        Image simE = acc.empirical().simulate(400, 400, 1, null, new Random(1)); // SpotSegmenter: empirical correlation
        BoundingBox inner = new SimpleBoundingBox(30, sim.sizeX() - 31, 30, sim.sizeY() - 31, 0, 0);
        try (PrintWriter out = new PrintWriter(Paths.get(output, "pred-" + name + ".csv").toString())) {
            out.println("dataset,map,scale,w,tau,white,sum,sim,simRight,simE,simERight");
            for (double s : SCALES) {
                for (String m : new String[]{"G", "L", "RS"}) {
                    double white = Double.NaN, sum = Double.NaN;
                    if (!"RS".equals(m)) {
                        double[][] ak = kernelAutocorrelation(impulse(m, s), R);
                        white = Math.sqrt(ak[R][R]);
                        double v = 0;
                        for (int dy = 0; dy < W; ++dy) for (int dx = 0; dx < W; ++dx) v += rho[dy][dx] * ak[dy][dx];
                        sum = Math.sqrt(Math.max(0, v));
                    }
                    Image sm = map(m, sim, s);
                    List<Double> vals = new ArrayList<>();
                    BoundingBox.loop(inner, (x, y, z) -> vals.add(sm.getPixel(x, y, z)));
                    double[] a = vals.stream().mapToDouble(d -> d).toArray();
                    double[] f = ModeFit.fitValues(a, ModeFit.DEFAULT_LOWER_EXTENT, ModeFit.DEFAULT_UPPER_EXTENT);
                    double right = halfSigma(a, f[0], f[1], 1, 1.5);
                    Image smE = map(m, simE, s);
                    List<Double> valsE = new ArrayList<>();
                    BoundingBox.loop(inner, (x, y, z) -> valsE.add(smE.getPixel(x, y, z)));
                    double[] aE = valsE.stream().mapToDouble(d -> d).toArray();
                    double[] fE = ModeFit.fitValues(aE, ModeFit.DEFAULT_LOWER_EXTENT, ModeFit.DEFAULT_UPPER_EXTENT);
                    double rightE = halfSigma(aE, fE[0], fE[1], 1, 1.5);
                    out.println(String.format(Locale.US, "%s,%s,%.2f,%.4f,%.3f,%.5g,%.5g,%.5g,%.5g,%.5g,%.5g", name, m, s, model[0], model[1], white, sum, f[1], right, fE[1], rightE));
                }
            }
        }
    }

    static boolean isBg(ImageMask cellMask, List<Point> spots, int x, int y) {
        if (!cellMask.containsWithOffset(x, y, cellMask.zMin()) || !cellMask.insideMaskWithOffset(x, y, cellMask.zMin())) return false;
        for (Point c : spots) if (Math.hypot(c.get(0) - x, c.get(1) - y) <= 4) return false;
        return true;
    }

    static Image map(String m, Image im, double s) {
        switch (m) {
            case "G": return SpotSegmenter.computeGaussian(im, s, s);
            case "L": return SpotSegmenter.computeLaplacian(im, s, s, true);
            default: return RadialSymmetryScaleSpace.transform(im, s, 1, false);
        }
    }

    static Image impulse(String m, double s) {
        ImageFloat delta = new ImageFloat("", 121, 121, 1);
        delta.setPixel(60, 60, 0, 1);
        return map(m, delta, s);
    }

    /** autocorrelation of the kernel {@param k} (impulse response), offsets up to {@param R} */
    static double[][] kernelAutocorrelation(Image k, int R) {
        int W = 2 * R + 1;
        double[][] res = new double[W][W];
        for (int dy = -R; dy <= R; ++dy) for (int dx = -R; dx <= R; ++dx) {
            double v = 0;
            for (int y = Math.max(0, -dy); y < Math.min(k.sizeY(), k.sizeY() - dy); ++y) for (int x = Math.max(0, -dx); x < Math.min(k.sizeX(), k.sizeX() - dx); ++x) v += k.getPixel(x, y, 0) * k.getPixel(x + dx, y + dy, 0);
            res[dy + R][dx + R] = v;
        }
        return res;
    }

    /**
     * fits ρ(d) = (1-w) exp(-d²/(4τ²)) for 0 < d ≤ 4 (white noise fraction w, plus white noise smoothed by a gaussian of scale τ)
     * @return {w, τ}
     */
    static double[] fitModel(double[][] rho) {
        int R = (rho.length - 1) / 2;
        double best = Double.POSITIVE_INFINITY, bw = 1, bt = 0.5;
        for (double tau = 0.3; tau <= 4; tau += 0.02) {
            double num = 0, den = 0;
            for (int dy = -4; dy <= 4; ++dy) for (int dx = -4; dx <= 4; ++dx) {
                double d2 = dx * dx + dy * dy;
                if (d2 == 0 || d2 > 16) continue;
                double e = Math.exp(-d2 / (4 * tau * tau));
                num += e * rho[dy + R][dx + R]; den += e * e;
            }
            double a = Math.max(0, Math.min(1, num / den)), err = 0;
            for (int dy = -4; dy <= 4; ++dy) for (int dx = -4; dx <= 4; ++dx) {
                double d2 = dx * dx + dy * dy;
                if (d2 == 0 || d2 > 16) continue;
                double r = rho[dy + R][dx + R] - a * Math.exp(-d2 / (4 * tau * tau));
                err += r * r;
            }
            if (err < best) {best = err; bw = 1 - a; bt = tau;}
        }
        return new double[]{bw, bt};
    }

    /** noise of unit SD: √w · white + √(1-w) · white smoothed at τ (normalized to unit SD) */
    static Image simulate(double w, double tau, int size, Random r) {
        ImageFloat white = new ImageFloat("", size, size, 1), white2 = new ImageFloat("", size, size, 1);
        BoundingBox.loop(new SimpleBoundingBox(white), (x, y, z) -> {white.setPixel(x, y, z, r.nextGaussian()); white2.setPixel(x, y, z, r.nextGaussian());});
        Image smooth = SpotSegmenter.computeGaussian(white2, tau, tau);
        double sd = Math.sqrt(smooth.stream().map(v -> v * v).average().getAsDouble());
        ImageFloat res = new ImageFloat("", size, size, 1);
        BoundingBox.loop(new SimpleBoundingBox(res), (x, y, z) -> res.setPixel(x, y, z, Math.sqrt(w) * white.getPixel(x, y, z) + Math.sqrt(1 - w) * smooth.getPixel(x, y, z) / sd));
        return res;
    }

    static Image signedPower(Image map, double p) {
        Image res = new ImageFloat("", map);
        BoundingBox.loop(new SimpleBoundingBox(map).resetOffset(), (x, y, z) -> {
            double v = map.getPixel(x, y, z);
            res.setPixel(x, y, z, Math.signum(v) * Math.pow(Math.abs(v), p));
        });
        return res;
    }

    /**
     * Split normal: SD of each side of the mode {@param mu}, each estimated on the core of its side ([µ - 3σl ; µ] and [µ ; µ + 1.5σr]) as a truncated half normal, iteratively from {@param sigma}
     * @return {σ left, σ right}
     */
    static double[] splitSigma(double[] values, double mu, double sigma) {
        return new double[]{halfSigma(values, mu, sigma, -1, 3), halfSigma(values, mu, sigma, 1, 1.5)};
    }

    static double halfSigma(double[] values, double mu, double sigma, int side, double extent) {
        double phi = Math.exp(-extent * extent / 2) / Math.sqrt(2 * Math.PI), c = 1 - extent * phi / (normalCdf(extent) - 0.5); // E[y²] / σ² of a half normal truncated to [0 ; extent σ]
        double s = sigma;
        for (int it = 0; it < 50; ++it) {
            double s2 = 0; int n = 0;
            for (double v : values) {
                double y = side * (v - mu);
                if (y < 0 || y > extent * s) continue;
                s2 += y * y; ++n;
            }
            if (n < 3) return Double.NaN;
            double ns = Math.sqrt(s2 / n / c);
            boolean conv = Math.abs(ns - s) < 1e-3 * s;
            s = ns;
            if (conv) break;
        }
        return s;
    }

    static double normalCdf(double x) {
        return 0.5 * (1 + erf(x / Math.sqrt(2)));
    }

    static double erf(double x) {
        double t = 1 / (1 + 0.5 * Math.abs(x));
        double y = 1 - t * Math.exp(-x * x - 1.26551223 + t * (1.00002368 + t * (0.37409196 + t * (0.09678418 + t * (-0.18628806 + t * (0.27886807 + t * (-1.13520398 + t * (1.48851587 + t * (-0.82215223 + t * 0.17087277)))))))));
        return x >= 0 ? y : -y;
    }

    static double quantile(double[] sorted, double f) {
        double p = f * (sorted.length - 1);
        int i = (int) Math.floor(p);
        return i + 1 < sorted.length ? sorted[i] + (p - i) * (sorted[i + 1] - sorted[i]) : sorted[i];
    }

    static double skewness(double[] v) {
        double m = Arrays.stream(v).average().orElse(0), m2 = 0, m3 = 0;
        for (double x : v) { double d = x - m; m2 += d * d; m3 += d * d * d; }
        m2 /= v.length; m3 /= v.length;
        return m3 / Math.pow(m2, 1.5);
    }
}
