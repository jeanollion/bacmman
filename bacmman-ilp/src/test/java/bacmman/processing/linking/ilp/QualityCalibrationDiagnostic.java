package bacmman.processing.linking.ilp;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.parameters.*;
import bacmman.core.Core;
import bacmman.data_structure.MasterDAOFactory;
import bacmman.data_structure.Selection;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.plugins.ProcessingPipeline;
import bacmman.plugins.SegmentationObjective;
import bacmman.processing.optimization.CuratedSample;
import bacmman.processing.optimization.CuratedTracks;
import bacmman.processing.optimization.ObjectiveScore;
import bacmman.processing.optimization.ProcessingOptimizer;
import bacmman.processing.tracking_evaluation.ObjectMatcher;
import org.junit.Assume;
import org.junit.Test;

import java.nio.file.Paths;
import java.util.*;

import static bacmman.processing.linking.ilp.ProcessingOptimizationBenchmark.*;

/**
 * Probability that a segmented spot is a curated spot as a function of its quality, on curated tracks, with the segmentation given by -Dilp.segmentation.DBNAME (as {@link ProcessingOptimizationBenchmark}), all spots kept. Logistic fits on quality and on log(quality) are compared.
 */
public class QualityCalibrationDiagnostic {

    @Test
    public void run() throws Exception {
        String datasets = System.getProperty("ilp.datasets");
        Assume.assumeTrue(datasets != null);
        Core.getCore();
        for (String dir : datasets.split(",")) {
            MasterDAO<?, ?> db = MasterDAOFactory.getDAO(Paths.get(dir));
            db.setConfigurationReadOnly(true);
            try {
                Experiment xp = db.getExperiment();
                String name = db.getDBName();
                int oc = xp.getStructureIdx("Spots");
                Selection sel = db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals(System.getProperty("ilp.selection", "curated_bacteria"))).findAny().orElseThrow(() -> new IllegalArgumentException("selection not found"));
                CuratedTracks curated = CuratedTracks.fromSelection(db, oc, sel);
                curated.excludeFrames(f -> f == 0);
                List<CuratedTracks.Track> tracks = curated.getTracks();
                PluginParameter<ProcessingPipeline> pp = xp.getStructure(oc).getProcessingPipelineParameter().duplicate();
                set(pp, "Min. Spot Quality", 0);
                ((PostFilterSequence) findByName(pp, "Post-Filters")).removeAll();
                Parameter wsMap = findByName(pp, "Watershed Map");
                boolean laplacianMap = !(wsMap instanceof AbstractChoiceParameter) || "LAPLACIAN".equals(((AbstractChoiceParameter<?, ?>) wsMap).getSelectedItem());
                NumberParameter<?> propSource = bacmman.processing.optimization.ParameterSpec.find(pp, laplacianMap ? "Seed Laplacian Threshold" : "Seed Threshold");
                NumberParameter<?> prop = bacmman.processing.optimization.ParameterSpec.find(pp, "Propagation Threshold");
                double propRatio = prop.getDoubleValue() / propSource.getDoubleValue();
                String fixedSeg = System.getProperty("ilp.segmentation." + name);
                if (fixedSeg != null) for (String kv : fixedSeg.split(";")) {
                    String[] e = kv.split("=");
                    Parameter p = findByName(pp, e[0].trim());
                    if (p instanceof AbstractChoiceParameter) ((AbstractChoiceParameter<?, ?>) p).setSelectedItem(e[1].trim());
                    else ((NumberParameter<?>) p).setValue(Double.parseDouble(e[1].trim()));
                }
                NumberParameter<?> seedLap = bacmman.processing.optimization.ParameterSpec.find(pp, "Seed Laplacian Threshold"), seed = bacmman.processing.optimization.ParameterSpec.find(pp, "Seed Threshold");
                double seedLap0 = seedLap.getDoubleValue(), seed0 = seed.getDoubleValue();
                ObjectMatcher m = ObjectMatcher.distance(ObjectMatcher.MODE.CENTER_TO_CENTER, 3, false);
                // seed thresholds multiplied by these factors (more permissive segmentation for factors < 1)
                for (String fs : System.getProperty("ilp.seedFactors", "1").split(",")) {
                    double f = Double.parseDouble(fs);
                    seedLap.setValue(seedLap0 * f);
                    seed.setValue(seed0 * f);
                    prop.setValue(propRatio * propSource.getDoubleValue()); // configured ratio (see benchmark)
                    String label = name + " x" + fs;
                    log(label, "segmentation: " + fixedSeg + ", seed factor " + f + ": seed laplacian threshold " + seedLap.getDoubleValue() + ", seed threshold " + seed.getDoubleValue() + ", propagation threshold: " + prop.getDoubleValue());
                    List<double[]> data = Collections.synchronizedList(new ArrayList<>()); // quality, label
                    int[] curatedCount = new int[1];
                    SegmentationObjective collect = new SegmentationObjective() {
                        public ObjectiveScore evaluate(List<CuratedSample> samples) {
                            for (CuratedSample s : samples) {
                                synchronized (curatedCount) {
                                    curatedCount[0] += s.groundTruthCount();
                                }
                                for (Map.Entry<Integer, List<SegmentedObject>> e : s.result.entrySet()) {
                                    List<SegmentedObject> gt = s.groundTruth.get(e.getKey());
                                    Set<SegmentedObject> matched = new HashSet<>();
                                    if (gt != null) for (ObjectMatcher.Match<SegmentedObject, SegmentedObject> match : m.match(gt, e.getValue(), SegmentedObject::getRegion, SegmentedObject::getRegion)) matched.add(match.result);
                                    List<SegmentedObject> prev = s.result.get(e.getKey() - 1), next = s.result.get(e.getKey() + 1);
                                    for (SegmentedObject o : e.getValue()) data.add(new double[]{o.getRegion().getQuality(), matched.contains(o) ? 1 : 0, Math.min(maxQualityNear(o, prev), maxQualityNear(o, next))});
                                }
                            }
                            return new ObjectiveScore(0);
                        }
                        public Parameter[] getParameters() {
                            return new Parameter[0];
                        }
                    };
                    new ProcessingOptimizer(pp, oc, tracks).setSegmentationObjective(collect).evaluateSegmentation(tracks);
                    log(label, "curated spots: " + curatedCount[0]);
                    report(label, data);
                    double q50 = -fit(data, false)[0] / fit(data, false)[1];
                    contextReport(label, data, q50, q50 + 0.5);
                }
            } finally {
                db.unlockConfiguration();
                db.clearCache(false, false, true);
            }
        }
    }

    static double contextRadius = Double.parseDouble(System.getProperty("ilp.contextRadius", "5"));

    /** @return maximal quality of the objects of {@param others} whose center is within the context radius (pixels) of the center of {@param o}, -infinity if none */
    static double maxQualityNear(SegmentedObject o, List<SegmentedObject> others) {
        if (others == null) return Double.NEGATIVE_INFINITY;
        bacmman.utils.geom.Point c = o.getRegion().getCenterOrGeomCenter();
        double res = Double.NEGATIVE_INFINITY;
        for (SegmentedObject n : others) if (n.getRegion().getCenterOrGeomCenter().distSq(c) <= contextRadius * contextRadius) res = Math.max(res, n.getRegion().getQuality());
        return res;
    }

    /** P(curated) by quality bin, for objects between two objects (previous and next frames, within the context radius) whose quality is at least {@param ctxQuality}, and for the others */
    static void contextReport(String name, List<double[]> data, double ctxQuality, double qMax) {
        double[] edges = new double[]{0, 1, 1.5, 1.75, 2, 2.25, 2.5, 2.75, 3, 1e9};
        for (int b = 0; b + 1 < edges.length && edges[b] < qMax; ++b) {
            int[] n = new int[2], p = new int[2];
            for (double[] d : data) {
                if (d[0] < edges[b] || d[0] >= edges[b + 1]) continue;
                int c = d[2] >= ctxQuality ? 1 : 0;
                ++n[c];
                if (d[1] == 1) ++p[c];
            }
            log(name, String.format("quality [%.2f; %.2f): between two objects of quality ≥ %.2f: n=%d P(curated)=%.3f | others: n=%d P(curated)=%.3f", edges[b], edges[b + 1], ctxQuality, n[1], n[1] == 0 ? Double.NaN : (double) p[1] / n[1], n[0], n[0] == 0 ? Double.NaN : (double) p[0] / n[0]));
        }
    }

    static void report(String name, List<double[]> data) {
        data.sort(Comparator.comparingDouble(d -> d[0]));
        int n = data.size();
        int pos = (int) data.stream().filter(d -> d[1] == 1).count();
        log(name, String.format("spots: %d, curated: %d, false: %d", n, pos, n - pos));
        int bins = 20;
        for (int b = 0; b < bins; ++b) {
            int s = b * n / bins, e = (b + 1) * n / bins;
            int p = 0;
            for (int i = s; i < e; ++i) p += (int) data.get(i)[1];
            log(name, String.format("quality [%.3f; %.3f]: n=%d, P(curated)=%.3f", data.get(s)[0], data.get(e - 1)[0], e - s, (double) p / (e - s)));
        }
        for (boolean logQ : new boolean[]{false, true}) {
            double[] ab = fit(data, logQ);
            double ll = logLikelihood(data, logQ, ab);
            double q50 = -ab[0] / ab[1];
            if (logQ) q50 = Math.exp(q50);
            log(name, String.format("logistic on %s: a=%.4f b=%.4f, quality at P=0.5: %.3f, mean log-likelihood: %.5f", logQ ? "log(quality)" : "quality", ab[0], ab[1], q50, ll / n));
            double t = q50;
            long fpAbove = data.stream().filter(d -> d[1] == 0 && d[0] >= t).count(), tpBelow = data.stream().filter(d -> d[1] == 1 && d[0] < t).count();
            log(name, String.format("threshold at P=0.5: false spots kept %d, curated spots removed %d (AOGM-weighted errors: %d)", fpAbove, tpBelow, fpAbove + 10 * tpBelow));
        }
    }

    static double x(double q, boolean logQ) {
        return logQ ? Math.log(Math.max(q, 1e-3)) : q;
    }

    /** logistic regression P = 1 / (1 + exp(-(a + b x))) by Newton iterations */
    static double[] fit(List<double[]> data, boolean logQ) {
        double a = 0, b = 0;
        for (int it = 0; it < 100; ++it) {
            double ga = 0, gb = 0, haa = 0, hab = 0, hbb = 0;
            for (double[] d : data) {
                double x = x(d[0], logQ);
                double p = 1 / (1 + Math.exp(-(a + b * x)));
                double w = p * (1 - p);
                ga += d[1] - p;
                gb += (d[1] - p) * x;
                haa += w;
                hab += w * x;
                hbb += w * x * x;
            }
            double det = haa * hbb - hab * hab;
            if (det <= 0) break;
            double da = (hbb * ga - hab * gb) / det, db = (haa * gb - hab * ga) / det;
            a += da;
            b += db;
            if (Math.abs(da) + Math.abs(db) < 1e-9) break;
        }
        return new double[]{a, b};
    }

    static double logLikelihood(List<double[]> data, boolean logQ, double[] ab) {
        double ll = 0;
        for (double[] d : data) {
            double p = 1 / (1 + Math.exp(-(ab[0] + ab[1] * x(d[0], logQ))));
            p = Math.min(Math.max(p, 1e-12), 1 - 1e-12);
            ll += d[1] == 1 ? Math.log(p) : Math.log(1 - p);
        }
        return ll;
    }
}
