package bacmman.processing.linking.ilp;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.parameters.NumberParameter;
import bacmman.configuration.parameters.PluginParameter;
import bacmman.core.Core;
import bacmman.data_structure.MasterDAOFactory;
import bacmman.data_structure.Region;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.image.*;
import bacmman.plugins.ProcessingPipeline;
import bacmman.plugins.plugins.segmenters.BackgroundEstimation;
import bacmman.plugins.plugins.segmenters.SpotSegmenter;
import bacmman.processing.RadialSymmetryScaleSpace;
import bacmman.processing.gaussian_fit.GaussianFit;
import bacmman.processing.optimization.*;
import bacmman.processing.tracking_evaluation.ObjectMatcher;
import bacmman.utils.geom.Point;
import org.junit.Assume;
import org.junit.Test;

import java.io.PrintWriter;
import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Diagnostics of spot detection on curated data (evaluation half of the stable split):
 * A) localization: for given configurations (preset, scales, thresholds), distance from each curated spot to the closest detected spot, and spots matched with a maximal center distance of 1, 2, 3 pixels;
 * B) scale profiles: for curated spots, values of the normalized Gaussian, Laplacian and radial symmetry maps at their center at each scale, background noise of each map at each scale in their cell, and size / amplitude of a gaussian fitted to the spot (CSV).
 * Run with -Dspot.datasets=DIRS [-Dspot.selection.DIRNAME=...] -Dspot.configs.DIRNAME="NAME|PRESET|SCALES|Param=value;Param=value#..." -Dspot.profile=OUTPUT_DIR. Output lines start with "DIAG"
 */
public class SpotDiagnostic {
    static void log(String s) {
        System.out.println("DIAG " + s);
    }

    @Test
    public void run() throws Exception {
        String datasets = System.getProperty("spot.datasets");
        Assume.assumeTrue(datasets != null);
        Core.getCore();
        for (String dir : datasets.split(",")) {
            MasterDAO<?, ?> db = MasterDAOFactory.getDAO(Paths.get(dir));
            db.setConfigurationReadOnly(true);
            try {
                Experiment xp = db.getExperiment();
                String name = Paths.get(dir).getFileName().toString();
                int oc = xp.getStructureIdx("Spots");
                PluginParameter<ProcessingPipeline> configured = xp.getStructure(oc).getProcessingPipelineParameter();
                String selName = System.getProperty("spot.selection." + name, "*");
                CuratedTracks curated = "*".equals(selName) ? CuratedTracks.fromPositions(db, oc, Arrays.asList(xp.getPositionsAsString()))
                        : CuratedTracks.fromSelection(db, oc, db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals(selName)).findAny().get(), ProcessingPipeline.PARENT_TRACK_MODE.MULTIPLE_INTERVALS);
                String excl = System.getProperty("spot.excludeFrames." + name, "");
                if (!excl.isEmpty()) {
                    Set<Integer> excluded = Arrays.stream(excl.split(",")).map(f -> Integer.parseInt(f.trim())).collect(Collectors.toSet());
                    curated.excludeFrames(excluded::contains);
                }
                List<CuratedTracks.Track> test = curated.stableSplit().get(1);
                String configs = System.getProperty("spot.configs." + name, "");
                PluginParameter<ProcessingPipeline> last = null;
                for (String c : configs.split("#")) {
                    if (c.isEmpty()) continue;
                    String[] f = c.split("\\|");
                    double[][] sc = SpotScaleBenchmark.parseScales(f[2]);
                    PluginParameter<ProcessingPipeline> pp = SpotScaleBenchmark.pipeline(configured, f[1], sc[0], sc[1], "CONE");
                    if (f.length > 3) for (String kv : f[3].split(";")) {
                        String[] e = kv.split("=");
                        NumberParameter<?> p = ParameterSpec.find(pp, e[0].trim().replace("_", " "));
                        p.setValue(Double.parseDouble(e[1].trim()));
                    }
                    localization(name + " " + f[0], pp, oc, test);
                    last = pp;
                }
                String profile = System.getProperty("spot.profile");
                if (profile != null) {
                    if (last == null) {
                        last = SpotScaleBenchmark.pipeline(configured, "LAP-PROP", new double[]{2, 2, 0.5}, new double[]{2, 2, 0.5}, "CONE");
                        new ProcessingOptimizer(last, oc, test).evaluateSegmentation(test); // pre-filtered images
                    }
                    profiles(name, oc, test, Paths.get(profile, "spotprofile-" + name + ".csv").toString());
                }
            } finally {
                db.clearCache(true, true, true);
            }
        }
    }

    static void localization(String id, PluginParameter<ProcessingPipeline> pp, int oc, List<CuratedTracks.Track> test) {
        long t0 = System.currentTimeMillis();
        ProcessingOptimizer opt = new ProcessingOptimizer(pp, oc, test);
        if ("overlap".equals(System.getProperty("spot.matching"))) ((bacmman.plugins.plugins.optimization.SpotDetectionObjective) opt.getSegmentationObjective()).setOverlapMatching(0.5);
        ObjectiveScore score = opt.evaluateSegmentation(test);
        long t1 = System.currentTimeMillis();
        double[] bins = {0.5, 1, 1.5, 2, 3, 5};
        int[] hist = new int[bins.length + 1];
        int[] matched = new int[3];
        int matchedOverlap = 0;
        ObjectMatcher overlap = ObjectMatcher.overlap(0.5, ObjectMatcher.OVERLAP_REFERENCE.SMALLER_OBJECT, ObjectMatcher.ABSOLUTE_CRITERION.NONE, 0, Double.NaN);
        int nGt = 0, nRes = 0;
        double sumD = 0; int nD = 0;
        List<Double> iou = new ArrayList<>(), sizeRatio = new ArrayList<>();
        for (CuratedTracks.Track t : test) {
            CuratedSample s = t.sample(oc);
            for (Map.Entry<Integer, List<SegmentedObject>> e : s.groundTruth.entrySet()) {
                List<SegmentedObject> gt = e.getValue(), res = s.result.getOrDefault(e.getKey(), Collections.emptyList());
                nGt += gt.size();
                nRes += res.size();
                for (SegmentedObject g : gt) {
                    Point cg = g.getRegion().getCenterOrGeomCenter();
                    double d = res.stream().mapToDouble(r -> dist(cg, r.getRegion().getCenterOrGeomCenter())).min().orElse(Double.POSITIVE_INFINITY);
                    int b = 0;
                    while (b < bins.length && d > bins[b]) ++b;
                    hist[b]++;
                    if (d <= 3) { sumD += d; nD++; }
                }
                List<ObjectMatcher.Match<SegmentedObject, SegmentedObject>> pairs = overlap.match(gt, res, SegmentedObject::getRegion, SegmentedObject::getRegion);
                matchedOverlap += pairs.size();
                for (ObjectMatcher.Match<SegmentedObject, SegmentedObject> m : pairs) { // contours: intersection over union, size ratio
                    Region rg = m.groundTruth.getRegion(), rr = m.result.getRegion();
                    double inter = Double.isNaN(m.overlap) ? rg.getOverlapArea(rr) : m.overlap, sg = rg.size(), sr = rr.size();
                    iou.add(inter / (sg + sr - inter));
                    sizeRatio.add(sr / sg);
                }
                for (int i = 0; i < 3; ++i) matched[i] += ObjectMatcher.distance(ObjectMatcher.MODE.CENTER_TO_CENTER, i + 1, false).match(gt, res, SegmentedObject::getRegion, SegmentedObject::getRegion).size();
            }
        }
        StringBuilder h = new StringBuilder();
        for (int i = 0; i < hist.length; ++i) h.append(i < bins.length ? "<=" + bins[i] : ">" + bins[bins.length - 1]).append(":").append(hist[i]).append(" ");
        log(String.format("%s score=%s | curated=%d detected=%d matched@1=%d @2=%d @3=%d overlap=%d | mean distance (<=3)=%.2f | nearest detection: %s| contours (overlap pairs): mean IoU=%.3f median IoU=%.3f median size ratio (detected / curated)=%.2f | %ds", id, score.value, nGt, nRes, matched[0], matched[1], matched[2], matchedOverlap, sumD / Math.max(1, nD), h, iou.stream().mapToDouble(d -> d).average().orElse(Double.NaN), median(iou), median(sizeRatio), (t1 - t0) / 1000));
    }

    static double median(List<Double> v) {
        if (v.isEmpty()) return Double.NaN;
        double[] a = v.stream().mapToDouble(d -> d).sorted().toArray();
        return a.length % 2 == 1 ? a[a.length / 2] : (a[a.length / 2 - 1] + a[a.length / 2]) / 2;
    }

    static double dist(Point a, Point b) {
        double dx = a.get(0) - b.get(0), dy = a.get(1) - b.get(1);
        return Math.sqrt(dx * dx + dy * dy);
    }

    static final double[] SCALES = {1, 1.25, 1.5, 1.75, 2, 2.25, 2.5, 2.75, 3, 3.5, 4};

    /** maps of a parent at all scales, not normalized: [G, L, RS][scale] */
    static Image[][] maps(Image im) {
        Image[][] res = new Image[3][SCALES.length];
        for (int i = 0; i < SCALES.length; ++i) {
            double s = SCALES[i];
            res[0][i] = SpotSegmenter.computeGaussian(im, s, s);
            res[1][i] = SpotSegmenter.computeLaplacian(im, s, s, true);
            res[2][i] = RadialSymmetryScaleSpace.transform(im, s, 1, false);
        }
        return res;
    }

    static double valueAt(Image im, double x, double y) { // max in a 3x3 neighborhood of the center (absolute coordinates)
        int cx = (int) Math.round(x) - im.xMin(), cy = (int) Math.round(y) - im.yMin();
        double max = Double.NEGATIVE_INFINITY;
        for (int dy = -1; dy <= 1; ++dy) for (int dx = -1; dx <= 1; ++dx) {
            int xx = cx + dx, yy = cy + dy;
            if (xx >= 0 && yy >= 0 && xx < im.sizeX() && yy < im.sizeY()) max = Math.max(max, im.getPixel(xx, yy, 0));
        }
        return max;
    }

    static void profiles(String name, int oc, List<CuratedTracks.Track> test, String output) throws Exception {
        int maxSpots = Integer.getInteger("spot.profile.maxSpots", 600);
        BackgroundEstimation be = new BackgroundEstimation();
        String[] mapNames = {"G", "L", "RS"};
        int count = 0;
        Random rand = new Random(0);
        try (PrintWriter out = new PrintWriter(output)) {
            StringBuilder header = new StringBuilder("dataset,frame,x,y,fitSigma,fitAmplitude,cellSD");
            for (String m : mapNames) for (double s : SCALES) header.append(",").append(m).append("_").append(s).append(",").append(m).append("_").append(s).append("_noise");
            out.println(header);
            List<SegmentedObject> parents = test.stream().flatMap(t -> t.parentTrack.stream()).collect(Collectors.toList());
            Collections.shuffle(parents, rand);
            Map<Integer, List<SegmentedObject>> gtByFrame = new HashMap<>();
            for (CuratedTracks.Track t : test) t.sample(oc).groundTruth.forEach((f, l) -> gtByFrame.computeIfAbsent(f, k -> new ArrayList<>()).addAll(l));
            for (SegmentedObject p : parents) {
                if (count >= maxSpots) break;
                List<SegmentedObject> gts = gtByFrame.getOrDefault(p.getFrame(), Collections.emptyList()).stream().filter(g -> p.getBounds().containsWithOffset(g.getRegion().getCenterOrGeomCenter())).collect(Collectors.toList());
                if (gts.isEmpty()) continue;
                Image pf = p.getPreFilteredImage(oc);
                final Image im = pf != null ? pf : p.getRawImage(oc);
                Image[][] maps = maps(im);
                GaussianFit.GaussianFitConfig fc = new GaussianFit.GaussianFitConfig(2, 2, true).setMaxCenterDisplacement(1.5).setFittingBoxRadius(5).setCoFitDistance(5);
                List<Point> centers = gts.stream().map(g -> g.getRegion().getCenterOrGeomCenter().duplicate().translateRev(im)).collect(Collectors.toList());
                Map<Point, double[]> fit = GaussianFit.run(im, centers, fc, null, false);
                // cells: segmentation parents (parent of the curated spots)
                Map<SegmentedObject, List<SegmentedObject>> byCell = gts.stream().collect(Collectors.groupingBy(g -> g.getParent(g.getExperimentStructure().getSegmentationParentObjectClassIdx(oc))));
                for (Map.Entry<SegmentedObject, List<SegmentedObject>> e : byCell.entrySet()) {
                    SegmentedObject cell = e.getKey();
                    ImageMask cellMask = cell.getMask();
                    Image crop = im.cropWithOffset(cell.getBounds());
                    double[] ms = be.getMeanAndSigma(crop, cellMask);
                    // background noise of each map in the cell (pixels farther than 4 pixels from curated spots), robust estimate (MAD)
                    List<SegmentedObject> cellSpots = e.getValue();
                    double[][] noise = new double[3][SCALES.length];
                    for (int m = 0; m < 3; ++m) for (int i = 0; i < SCALES.length; ++i) {
                        List<Double> values = new ArrayList<>();
                        Image map = maps[m][i];
                        BoundingBox.loop(cell.getBounds(), (x, y, z) -> {
                            if (!cellMask.insideMaskWithOffset(x, y, cellMask.sizeZ() == 1 ? cellMask.zMin() : z)) return;
                            for (SegmentedObject g : cellSpots) {
                                Point c = g.getRegion().getCenterOrGeomCenter();
                                if (Math.hypot(c.get(0) - x, c.get(1) - y) <= 4) return;
                            }
                            values.add((double) map.getPixel(x - map.xMin(), y - map.yMin(), 0));
                        });
                        noise[m][i] = mad(values) * normalization(m, SCALES[i], ms);
                    }
                    for (SegmentedObject g : cellSpots) {
                        Point c = g.getRegion().getCenterOrGeomCenter();
                        double[] fp = fit.get(centers.get(gts.indexOf(g)));
                        double fitSigma = fp == null ? Double.NaN : 1 / Math.sqrt(2 * fp[3]);
                        double fitAmp = fp == null ? Double.NaN : fp[2] / ms[1];
                        StringBuilder line = new StringBuilder(String.format(Locale.US, "%s,%d,%.2f,%.2f,%.3f,%.3f,%.3f", name, p.getFrame(), c.get(0), c.get(1), fitSigma, fitAmp, ms[1]));
                        for (int m = 0; m < 3; ++m) for (int i = 0; i < SCALES.length; ++i) {
                            double v = valueAt(maps[m][i], c.get(0), c.get(1));
                            double norm = m == 0 ? (v - ms[0]) * normalization(0, SCALES[i], ms) : v * normalization(m, SCALES[i], ms);
                            line.append(String.format(Locale.US, ",%.4f,%.4f", norm, noise[m][i]));
                        }
                        out.println(line);
                        ++count;
                    }
                }
            }
        }
        log(name + " profiles of " + count + " curated spots written to " + output);
    }

    /** normalization of the maps as in SpotSegmenter (CENTER_SCALE): Gaussian x σ (2D) / SD, Laplacian and radial symmetry / SD */
    static double normalization(int map, double scale, double[] ms) {
        return (map == 0 ? SpotSegmenter.gaussianScaleNormalization(scale, 2) : 1) / ms[1];
    }

    static double mad(List<Double> values) {
        if (values.size() < 5) return Double.NaN;
        double[] v = values.stream().mapToDouble(d -> d).sorted().toArray();
        double med = v[v.length / 2];
        double[] dev = Arrays.stream(v).map(x -> Math.abs(x - med)).sorted().toArray();
        return 1.4826 * dev[dev.length / 2];
    }
}
