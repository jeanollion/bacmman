package bacmman.processing.linking.ilp;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.parameters.*;
import bacmman.core.Core;
import bacmman.data_structure.MasterDAOFactory;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.plugins.Linker;
import bacmman.plugins.ProcessingPipeline;
import bacmman.plugins.plugins.linkers.ILPLinker;
import bacmman.plugins.plugins.optimization.AOGMObjective;
import bacmman.plugins.plugins.trackers.NestedSpotTracker;
import bacmman.processing.optimization.*;
import bacmman.processing.tracking_evaluation.ObjectMatcher;
import org.junit.Assume;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

import static bacmman.processing.linking.ilp.ProcessingOptimizationBenchmark.*;

/**
 * Fits the default spot probability model and the default link probability models of {@link NestedSpotTracker} on all the curated tracks of the given datasets (pooled), and writes them as JSON files (to be copied to the resources of the tracker).
 * Same setting as the best benchmark variant (PKZ): segmentation of the benchmark (-Dilp.segmentation.DBNAME), default feature scales, link candidates within the generous fixed distances of the log-odds link cost (1.0 / 1.8, gap distance penalty 0, maximal gap 3).
 * Run with -Dilp.datasets=DIR1,DIR2 -Dilp.defaultModels=OUTDIR [-Dilp.excludeFrames=0]
 */
public class DefaultSpotLinkModels {
    @Test
    public void fit() throws Exception {
        String datasets = System.getProperty("ilp.datasets"), out = System.getProperty("ilp.defaultModels");
        Assume.assumeTrue(datasets != null && out != null);
        Core.getCore();
        double l2 = Double.parseDouble(System.getProperty("ilp.modelL2", "1"));
        List<double[]> spotX = new ArrayList<>();
        List<Boolean> spotY = new ArrayList<>();
        List<double[][]> linkRaw = new ArrayList<>(); // {distance features, source spot features, target spot features}
        List<Boolean> linkY = new ArrayList<>();
        String[] spotNames = null;
        Map<String, int[]> perDataset = new LinkedHashMap<>(); // name -> {spot start, spot end, link start, link end}
        for (String dir : datasets.split(",")) {
            MasterDAO<?, ?> db = MasterDAOFactory.getDAO(Paths.get(dir));
            db.setConfigurationReadOnly(true);
            try {
                Experiment xp = db.getExperiment();
                String name = db.getDBName();
                int oc = xp.getStructureIdx("Spots");
                CuratedTracks curated = CuratedTracks.fromSelection(db, oc, db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals("curated_bacteria")).findAny().orElseThrow(IllegalArgumentException::new));
                String excl = System.getProperty("ilp.excludeFrames", "0");
                Set<Integer> excluded = new HashSet<>();
                for (String f : excl.split(",")) if (!f.trim().isEmpty()) excluded.add(Integer.parseInt(f.trim()));
                curated.excludeFrames(excluded::contains);
                List<CuratedTracks.Track> tracks = curated.getTracks();
                PluginParameter<ProcessingPipeline> pp = xp.getStructure(oc).getProcessingPipelineParameter().duplicate();
                String fixedSeg = System.getProperty("ilp.segmentation." + name);
                if (fixedSeg != null) for (String kv : fixedSeg.split(";")) {
                    String[] e = kv.split("=");
                    Parameter p = findByName(pp, e[0].trim());
                    if (p instanceof AbstractChoiceParameter) ((AbstractChoiceParameter<?, ?>) p).setSelectedItem(e[1].trim());
                    else ((NumberParameter<?>) p).setValue(Double.parseDouble(e[1].trim()));
                }
                ((PostFilterSequence) findByName(pp, "Post-Filters")).removeAll();
                set(pp, "Min. Spot Quality", 0);
                ((PluginParameter<Linker>) findByName(pp, "Linking Algorithm")).setPlugin(new ILPLinker());
                set(pp, "Maximum Linking Distance (FTF)", 1.0);
                set(pp, "Maximum Linking Distance", 1.8);
                set(pp, "Maximum Frame Gap", 3);
                set(pp, "Gap Distance Penalty", 0);
                Parameter pm = findByName(pp, "Spot Probability Model");
                ((BooleanParameter) (pm instanceof ConditionalParameterAbstract ? ((ConditionalParameterAbstract<?, ?>) pm).getActionableParameter() : pm)).setSelected(true); // all spots kept by the segmentation
                ProcessingOptimizer opt = new ProcessingOptimizer(pp, oc, tracks);
                ObjectMatcher matcher = ((AOGMObjective) opt.getTrackingObjective()).getMatcher();
                NestedSpotTracker tracker = (NestedSpotTracker) ((bacmman.plugins.ProcessingPipelineWithTracking<?, ?>) pp.instantiatePlugin()).getTracker();
                spotNames = tracker.featureNames();
                int s0 = spotX.size(), l0 = linkRaw.size();
                for (CuratedTracks.Track t : tracks) {
                    synchronized (t) {
                        CuratedSample s = opt.candidateSamples(Collections.singletonList(t)).get(0);
                        Map<SegmentedObject, SegmentedObject> toGt = new HashMap<>();
                        s.groundTruth.forEach((fr, gt) -> {
                            List<SegmentedObject> r = s.result.get(fr);
                            if (r != null && !r.isEmpty()) for (ObjectMatcher.Match<SegmentedObject, SegmentedObject> m : matcher.match(gt, r, SegmentedObject::getRegion, SegmentedObject::getRegion)) toGt.put(m.result, m.groundTruth);
                        });
                        Set<SegmentedObject> inScope = new HashSet<>();
                        s.result.values().forEach(inScope::addAll);
                        Map<SegmentedObject, double[]> f = tracker.spotFeatures(oc, t.parentTrack);
                        for (SegmentedObject c : inScope) {
                            double[] x = f.get(c);
                            if (x == null) continue;
                            spotX.add(x);
                            spotY.add(toGt.containsKey(c));
                        }
                        Set<SegmentedObject> gtAll = new HashSet<>();
                        s.groundTruth.values().forEach(gtAll::addAll);
                        Set<SegmentedObject> detected = new HashSet<>(toGt.values());
                        for (Object[] l : tracker.candidateLinks(oc, t.parentTrack)) { // link features DISTANCE (default of the tracker): distance, distance², gap
                            SegmentedObject a = (SegmentedObject) l[0], b = (SegmentedObject) l[1];
                            if (!inScope.contains(a) || !inScope.contains(b) || f.get(a) == null || f.get(b) == null) continue;
                            linkRaw.add(new double[][]{(double[]) l[2], f.get(a), f.get(b)});
                            linkY.add(curatedPath(toGt.get(a), toGt.get(b), gtAll, detected));
                        }
                    }
                }
                perDataset.put(name, new int[]{s0, spotX.size(), l0, linkRaw.size()});
                for (int gap = 0; gap <= 2; ++gap) { // displacement of the true links (µm: distances relative to a maximal frame-to-frame distance of 1 µm)
                    List<Double> d = new ArrayList<>();
                    for (int i = l0; i < linkRaw.size(); ++i) if (linkY.get(i) && Math.round(linkRaw.get(i)[0][2]) == gap) d.add(linkRaw.get(i)[0][0]);
                    Collections.sort(d);
                    if (d.isEmpty()) continue;
                    java.util.function.DoubleFunction<Double> q = f -> d.get(Math.min(d.size() - 1, (int) (f * d.size())));
                    log(name, String.format("true links with %d missing frames: %d, displacement quantiles 10%% %.3f 25%% %.3f 50%% %.3f 75%% %.3f 90%% %.3f 99%% %.3f mean %.3f", gap, d.size(), q.apply(0.1), q.apply(0.25), q.apply(0.5), q.apply(0.75), q.apply(0.9), q.apply(0.99), d.stream().mapToDouble(x -> x).average().orElse(Double.NaN)));
                }
                log(name, String.format("default models: %d spot candidates (%d true), %d candidate links (%d true)", spotX.size() - s0, spotY.subList(s0, spotY.size()).stream().filter(v -> v).count(), linkRaw.size() - l0, linkY.subList(l0, linkY.size()).stream().filter(v -> v).count()));
            } finally {
                db.unlockConfiguration();
                db.clearCache(false, false, true);
            }
        }
        Path outDir = Paths.get(out);
        Files.createDirectories(outDir);
        LogisticModel spot = LogisticModel.fit(spotNames, spotX, spotY, l2);
        log("ALL", "default spot model: " + spot);
        Files.write(outDir.resolve("default_spot_model.json"), spot.toJSON().toJSONString().getBytes());
        for (NestedSpotTracker.LINK_FEATURE_SET set : new NestedSpotTracker.LINK_FEATURE_SET[]{NestedSpotTracker.LINK_FEATURE_SET.DISTANCE, NestedSpotTracker.LINK_FEATURE_SET.DISTANCE_PROBABILITY}) {
            List<double[]> X = new ArrayList<>();
            for (double[][] r : linkRaw) {
                double[] d = r[0];
                if (set == NestedSpotTracker.LINK_FEATURE_SET.DISTANCE) X.add(d);
                else {
                    double la = spot.logit(r[1]), lb = spot.logit(r[2]);
                    X.add(new double[]{d[0], d[1], d[2], la, lb, Math.min(la, lb)});
                }
            }
            LogisticModel link = LogisticModel.fit(NestedSpotTracker.linkFeatureNames(set), X, linkY, l2);
            log("ALL", "default link model " + set + ": " + link);
            Files.write(outDir.resolve("default_link_model_" + set.name().toLowerCase() + ".json"), link.toJSON().toJSONString().getBytes());
            for (Map.Entry<String, int[]> e : perDataset.entrySet()) {
                int[] r = e.getValue();
                log(e.getKey(), String.format("default link model %s (in sample): log-likelihood %.4f AUC %.4f", set, link.meanLogLikelihood(X.subList(r[2], r[3]), linkY.subList(r[2], r[3])), link.auc(X.subList(r[2], r[3]), linkY.subList(r[2], r[3]))));
            }
        }
        for (Map.Entry<String, int[]> e : perDataset.entrySet()) {
            int[] r = e.getValue();
            log(e.getKey(), String.format("default spot model (in sample): log-likelihood %.4f AUC %.4f", spot.meanLogLikelihood(spotX.subList(r[0], r[1]), spotY.subList(r[0], r[1])), spot.auc(spotX.subList(r[0], r[1]), spotY.subList(r[0], r[1]))));
        }
    }
}
