package bacmman.processing.linking.ilp;

import bacmman.plugins.plugins.spot_models.LogisticSpotModel;
import bacmman.plugins.plugins.trackers.GenericTracker;
import bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable;
import bacmman.processing.optimization.LogisticModel;
import bacmman.processing.optimization.ModelFitting;
import org.junit.Test;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/**
 * Default models of GenericTracker and the default dataset resource, from tables exported by {@link DefaultDatasetExport} (no segmentation: fast refit when the default feature settings change).
 * <ul>
 *     <li>spot model: features of the default LogisticSpotModel, fitted on all the spots of the tables (L2 = {@link ModelFitting#L2})</li>
 *     <li>link models DISTANCE and DISTANCE_PROBABILITY: candidate links of the tables within the default linking distances (1 µm, 1.8 µm with up to 3 missing frames; distances in µm), as GenericTracker#fitOnDefaultDataset</li>
 *     <li>default dataset: whole groups (curated tracks) taken regularly in each dataset, at most -Dilp.maxSpots spots (default 25000), all the stored columns, links remapped</li>
 * </ul>
 * Results (2026-12-15, exports with the correlated-noise normalization, 213,448 spots, 1,660,339 candidate links, default features G / Hs Hw / Hratio at scales 1–4, 91 features), in sample:
 * <ul>
 *     <li>spot model: log-likelihood -0.0664 / -0.0739 / -0.0600, AUC 0.993 / 0.987 / 0.991 (fluo151127, fluo160428, 63ME121R)</li>
 *     <li>link model DISTANCE: log-likelihood -0.0339, AUC 0.957; DISTANCE_PROBABILITY: -0.0137, AUC 0.990 (it diverged with undamped Newton steps: LogisticModel.fit now halves steps that decrease the penalized log-likelihood)</li>
 *     <li>default dataset: 27,522 spots (whole curated tracks of each dataset in proportion to their spots), 244,099 links</li>
 * </ul>
 * -Dilp.tables: comma-separated exported tables (the one with links first: its header is kept), -Dilp.out: output directory. Skipped if not set.
 */
public class DefaultModelsFromExport {
    static void log(String m) {
        System.out.println("[DefaultModelsFromExport] " + m);
    }

    @Test
    public void fit() throws Exception {
        String tables = System.getProperty("ilp.tables"), out = System.getProperty("ilp.out");
        if (tables == null || out == null) return;
        int maxSpots = Integer.getInteger("ilp.maxSpots", 25000);
        List<TrainingDataTable> ts = new ArrayList<>();
        for (String f : tables.split(",")) try (InputStream is = new FileInputStream(f.trim())) { ts.add(TrainingDataTable.read(is)); }
        TrainingDataTable t = SpotFeatureStudy.merge(ts);
        LogisticSpotModel lsm = new LogisticSpotModel();
        if (!t.featureSettings.equals(lsm.featureSettings())) throw new IllegalStateException("feature settings of the tables: " + t.featureSettings + " default: " + lsm.featureSettings());
        String[] names = lsm.featureNames();
        List<String> missing = t.missing(names);
        if (!missing.isEmpty()) throw new IllegalStateException("missing features: " + missing);
        log(String.format("%d spots (%d curated), %d links, %d spot features", t.features.length, count(t.curated), t.source.length, names.length));
        Path outDir = Paths.get(out);
        Files.createDirectories(outDir);
        double l2 = ModelFitting.L2;
        // spot model
        double[][] X = t.spotFeatures(names);
        List<double[]> XL = Arrays.asList(X);
        List<Boolean> y = new ArrayList<>(X.length);
        for (boolean b : t.curated) y.add(b);
        LogisticModel spot = LogisticModel.fit(names, XL, y, l2);
        Files.write(outDir.resolve("default_spot_model.json"), spot.toJSON().toJSONString().getBytes());
        for (int d = 0; d < t.datasetNames.length; ++d) {
            List<double[]> xd = new ArrayList<>(); List<Boolean> yd = new ArrayList<>();
            for (int i = 0; i < X.length; ++i) if (t.dataset[i] == d) { xd.add(X[i]); yd.add(t.curated[i]); }
            if (!xd.isEmpty()) log(String.format("%s spot model (in sample): %d spots, log-likelihood %.4f AUC %.4f", t.datasetNames[d], xd.size(), spot.meanLogLikelihood(xd, yd), spot.auc(xd, yd)));
        }
        // link models (distances in µm)
        double maxD = 1, maxGD = 1.8; int maxGap = 3;
        double[] logit = new double[X.length];
        for (int i = 0; i < X.length; ++i) logit[i] = spot.logit(X[i]);
        double[] sl = Arrays.stream(logit).filter(Double::isFinite).sorted().toArray();
        log(String.format("spot log-odds: %d not finite, quantiles 0 %.3g 0.001 %.3g 0.5 %.3g 0.999 %.3g 1 %.3g", logit.length - sl.length, sl[0], sl[(int) (0.001 * sl.length)], sl[sl.length / 2], sl[(int) (0.999 * sl.length)], sl[sl.length - 1]));
        for (GenericTracker.LINK_FEATURE_SET set : new GenericTracker.LINK_FEATURE_SET[]{GenericTracker.LINK_FEATURE_SET.DISTANCE, GenericTracker.LINK_FEATURE_SET.DISTANCE_PROBABILITY}) {
            List<double[]> LX = new ArrayList<>(); List<Boolean> LY = new ArrayList<>();
            for (int l = 0; l < t.source.length; ++l) {
                int g = t.gap[l];
                if (g > maxGap || !(t.linkDistance[l] <= (g == 0 ? maxD : maxGD))) continue;
                double d = t.linkDistance[l];
                if (set == GenericTracker.LINK_FEATURE_SET.DISTANCE) LX.add(new double[]{d, d * d, g});
                else {
                    double la = logit[t.source[l]], lb = logit[t.target[l]];
                    LX.add(new double[]{d, d * d, g, la, lb, Math.min(la, lb)});
                }
                LY.add(t.curatedLink[l]);
            }
            LogisticModel link = LogisticModel.fit(GenericTracker.linkFeatureNames(set), LX, LY, l2);
            log(String.format("link model %s: %d links (%d curated), in sample log-likelihood %.4f AUC %.4f: %s", set, LX.size(), LY.stream().filter(b -> b).count(), link.meanLogLikelihood(LX, LY), link.auc(LX, LY), link));
            Files.write(outDir.resolve("default_link_model_" + set.name().toLowerCase() + ".json"), link.toJSON().toJSONString().getBytes());
        }
        // default dataset: whole groups taken regularly in each dataset, in proportion to their number of spots
        double keep = Math.min(1, maxSpots / (double) t.features.length);
        boolean[] kept = new boolean[t.features.length];
        Map<Long, List<Integer>> groups = new LinkedHashMap<>(); // key: dataset, group (spots without group: one group each)
        for (int i = 0; i < t.features.length; ++i) {
            long key = t.group[i] < 0 ? -1 - i : ((long) t.dataset[i] << 32) | t.group[i];
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(i);
        }
        double[] total = new double[t.datasetNames.length], keptCount = new double[t.datasetNames.length];
        for (List<Integer> g : groups.values()) {
            int d = t.dataset[g.get(0)];
            total[d] += g.size();
            if (keptCount[d] + 0.5 * g.size() > keep * total[d]) continue; // kept spots follow the fraction keep of the spots seen
            keptCount[d] += g.size();
            for (int i : g) kept[i] = true;
        }
        for (int d = 0; d < total.length; ++d) {
            int dd = d;
            log(String.format("%s: %d groups", t.datasetNames[d], groups.values().stream().filter(g -> t.dataset[g.get(0)] == dd).count()));
        }
        int[] newIdx = new int[t.features.length];
        int n = 0;
        for (int i = 0; i < kept.length; ++i) newIdx[i] = kept[i] ? n++ : -1;
        TrainingDataTable r = new TrainingDataTable();
        r.names = t.names; r.featureSettings = t.featureSettings; r.distance = t.distance; r.maxDistance = t.maxDistance; r.maxGapDistance = t.maxGapDistance; r.maxGap = t.maxGap; r.dimensions = t.dimensions;
        r.description = t.description + String.format(Locale.US, " (whole groups, fraction %.3f)", keep);
        r.datasetNames = t.datasetNames;
        r.features = new float[n][]; r.curated = new boolean[n]; r.previousDistance = new float[n]; r.nextDistance = new float[n]; r.group = new int[n]; r.dataset = new byte[n];
        for (int i = 0; i < kept.length; ++i) if (kept[i]) {
            int j = newIdx[i];
            r.features[j] = t.features[i]; r.curated[j] = t.curated[i]; r.previousDistance[j] = t.previousDistance[i]; r.nextDistance[j] = t.nextDistance[i]; r.group[j] = t.group[i]; r.dataset[j] = t.dataset[i];
        }
        List<Integer> links = new ArrayList<>();
        for (int l = 0; l < t.source.length; ++l) if (kept[t.source[l]] && kept[t.target[l]]) links.add(l);
        int m = links.size();
        r.source = new int[m]; r.target = new int[m]; r.linkDistance = new float[m]; r.gap = new byte[m]; r.curatedLink = new boolean[m];
        for (int k = 0; k < m; ++k) {
            int l = links.get(k);
            r.source[k] = newIdx[t.source[l]]; r.target[k] = newIdx[t.target[l]]; r.linkDistance[k] = t.linkDistance[l]; r.gap[k] = t.gap[l]; r.curatedLink[k] = t.curatedLink[l];
        }
        try (FileOutputStream os = new FileOutputStream(outDir.resolve("default_dataset.bin.gz").toFile())) { r.write(os); }
        for (int d = 0; d < r.datasetNames.length; ++d) {
            int dd = d;
            log(String.format("default dataset %s: %d spots", r.datasetNames[d], java.util.stream.IntStream.range(0, n).filter(i -> r.dataset[i] == dd).count()));
        }
        log(String.format("default dataset: %d spots (%d curated), %d links (%d curated), %d columns", n, count(r.curated), m, count(r.curatedLink), r.names.length));
    }

    static int count(boolean[] b) {
        int c = 0;
        for (boolean v : b) if (v) ++c;
        return c;
    }
}
