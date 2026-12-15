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
import bacmman.plugins.plugins.spot_models.LogisticSpotModel;
import bacmman.plugins.plugins.trackers.GenericTracker;
import bacmman.plugins.plugins.trackers.nested_spot_tracker.SpotFeatures;
import bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable;
import bacmman.processing.optimization.*;
import bacmman.processing.tracking_evaluation.ObjectMatcher;
import org.junit.Assume;
import org.junit.Test;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

import static bacmman.processing.linking.ilp.ProcessingOptimizationBenchmark.*;

/**
 * Exports the default dataset of the spot and link models of {@link GenericTracker} ({@link TrainingDataTable}, resource of the tracker): candidate spots of the curated tracks of the given datasets with the intensity features of a superset of the feature settings (all transforms and statistics at scales 1 to 4 by 0.5; only features that cannot be computed from other stored features, see SpotFeatures#isStoredInDataset), candidate links within generous distances (distance scale 1 µm: distances in µm; 1 µm between successive frames, 1.8 µm with missing frames, at most 3 missing frames).
 * Whole curated tracks are kept (candidate links between their spots), at most -Dilp.maxSpots spots (default 25000), tracks taken regularly in each dataset.
 * Run with -Dilp.datasets=DIR1,DIR2 -Dilp.defaultDataset=FILE [-Dilp.excludeFrames=0] [-Dilp.spotOnlyDatasets=NAME1,NAME2]
 * Spot-only datasets (e.g. a short experiment whose spots are all curated but whose links are not): all the objects of all positions are curated, spots exported without candidate links (they are used by the spot model, not by the link models)
 */
public class DefaultDatasetExport {
    public static final double[] SCALES = {1, 1.5, 2, 2.5, 3, 3.5, 4};

    @Test
    public void export() throws Exception {
        String datasets = System.getProperty("ilp.datasets"), out = System.getProperty("ilp.defaultDataset");
        Assume.assumeTrue(datasets != null && out != null);
        Core.getCore();
        int maxSpots = Integer.getInteger("ilp.maxSpots", 25000);
        // per dataset, per track: spots and links
        class TrackData {
            final List<float[]> f = new ArrayList<>();
            final List<Boolean> y = new ArrayList<>();
            final List<float[]> dist = new ArrayList<>(); // previous / next distance
            final List<int[]> links = new ArrayList<>(); // local indices
            final List<float[]> linkD = new ArrayList<>(); // distance, gap
            final List<Boolean> linkY = new ArrayList<>();
        }
        Map<String, List<TrackData>> data = new LinkedHashMap<>();
        String[] names = null, settings = new String[1];
        for (String dir : datasets.split(",")) {
            MasterDAO<?, ?> db = MasterDAOFactory.getDAO(Paths.get(dir));
            db.setConfigurationReadOnly(true);
            try {
                Experiment xp = db.getExperiment();
                String name = db.getDBName();
                int oc = xp.getStructureIdx("Spots");
                boolean spotOnly = Arrays.asList(System.getProperty("ilp.spotOnlyDatasets", "").split(",")).contains(name);
                CuratedTracks curated = spotOnly ? CuratedTracks.fromPositions(db, oc, Arrays.asList(xp.getPositionsAsString())) : CuratedTracks.fromSelection(db, oc, db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals("curated_bacteria")).findAny().orElseThrow(IllegalArgumentException::new));
                Set<Integer> excluded = new HashSet<>();
                for (String f : System.getProperty("ilp.excludeFrames", "0").split(",")) if (!f.trim().isEmpty()) excluded.add(Integer.parseInt(f.trim()));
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
                useGenericTracker(pp);
                ((PluginParameter<Linker>) findByName(pp, "Linking Algorithm")).setPlugin(new ILPLinker());
                setDistances(pp, 1.0, 1.0, 3, 1.8, 0); // distance scale 1 µm: distances in µm
                selectWithLogisticModel(pp);
                PluginParameter<LogisticSpotModel> model = (PluginParameter<LogisticSpotModel>) findByName(pp, "Model");
                LogisticSpotModel lsm = model.instantiatePlugin();
                lsm.setFeatures(LogisticSpotModel.TRANSFORM.values(), LogisticSpotModel.STATISTIC.values(), SCALES).setScaleSpaceFeatures(false); // scale-space features are derived from the per-scale features when the dataset is read // all transforms and statistics at every scale: superset of the features of the settings
                model.setPlugin(lsm);
                ProcessingOptimizer opt = new ProcessingOptimizer(pp, oc, tracks);
                ObjectMatcher matcher = ((AOGMObjective) opt.getTrackingObjective()).getMatcher();
                GenericTracker tracker = (GenericTracker) ((bacmman.plugins.ProcessingPipelineWithTracking<?, ?>) pp.instantiatePlugin()).getTracker();
                String[] all = tracker.featureNames();
                // stored: features that cannot be computed from other stored features (e.g. L at the center = Hs + Hw, see SpotFeatures.perScaleSources)
                int[] storedIdx = java.util.stream.IntStream.range(0, all.length).filter(k -> bacmman.plugins.plugins.trackers.nested_spot_tracker.SpotFeatures.isStoredInDataset(all[k])).toArray();
                int nI = storedIdx.length + 1; // + size (log size is computed from it)
                names = java.util.stream.Stream.concat(java.util.Arrays.stream(storedIdx).mapToObj(k -> all[k]), java.util.stream.Stream.of(bacmman.plugins.plugins.trackers.nested_spot_tracker.SpotFeatures.SIZE)).toArray(String[]::new);
                settings[0] = lsm.featureSettings();
                List<TrackData> tds = new ArrayList<>();
                for (CuratedTracks.Track t : tracks) {
                    synchronized (t) {
                        CuratedSample s;
                        try {
                            s = opt.candidateSamples(Collections.singletonList(t)).get(0);
                        } catch (RuntimeException e) {
                            log(name, "track skipped: " + e.getMessage());
                            continue;
                        }
                        Map<SegmentedObject, SegmentedObject> toGt = new HashMap<>();
                        s.groundTruth.forEach((fr, gt) -> {
                            List<SegmentedObject> r = s.result.get(fr);
                            if (r != null && !r.isEmpty()) for (ObjectMatcher.Match<SegmentedObject, SegmentedObject> m : matcher.match(gt, r, SegmentedObject::getRegion, SegmentedObject::getRegion)) toGt.put(m.result, m.groundTruth);
                        });
                        Set<SegmentedObject> inScope = new HashSet<>();
                        s.result.values().forEach(inScope::addAll);
                        Map<SegmentedObject, double[]> f = tracker.spotFeatures(oc, t.parentTrack);
                        TrackData td = new TrackData();
                        Map<SegmentedObject, Integer> idx = new HashMap<>();
                        for (SegmentedObject c : inScope) {
                            double[] x = f.get(c);
                            if (x == null) continue;
                            idx.put(c, td.f.size());
                            float[] xf = new float[nI];
                            for (int k = 0; k < storedIdx.length; ++k) xf[k] = (float) x[storedIdx[k]];
                            xf[storedIdx.length] = (float) c.getRegion().size();
                            td.f.add(xf);
                            td.y.add(toGt.containsKey(c));
                            td.dist.add(new float[]{Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY}); // distances to the previous / next spots: no longer used (no temporal features)
                        }
                        Set<SegmentedObject> gtAll = new HashSet<>();
                        s.groundTruth.values().forEach(gtAll::addAll);
                        Set<SegmentedObject> detected = new HashSet<>(toGt.values());
                        if (!spotOnly) for (Object[] l : tracker.candidateLinks(oc, t.parentTrack)) { // link features DISTANCE: distance (µm), distance², gap
                            SegmentedObject a = (SegmentedObject) l[0], b = (SegmentedObject) l[1];
                            Integer ia = idx.get(a), ib = idx.get(b);
                            if (ia == null || ib == null) continue;
                            double[] lf = (double[]) l[2];
                            td.links.add(new int[]{ia, ib});
                            td.linkD.add(new float[]{(float) lf[0], (float) lf[2]});
                            td.linkY.add(AnnotationReview.curatedPath(toGt.get(a), toGt.get(b), gtAll, detected));
                        }
                        tds.add(td);
                    }
                }
                data.put(name, tds);
                log(name, String.format("training data: %d tracks, %d spots (%d curated), %d links (%d curated)", tds.size(), tds.stream().mapToInt(td -> td.f.size()).sum(), tds.stream().mapToLong(td -> td.y.stream().filter(v -> v).count()).sum(), tds.stream().mapToInt(td -> td.links.size()).sum(), tds.stream().mapToLong(td -> td.linkY.stream().filter(v -> v).count()).sum()));
            } finally {
                db.unlockConfiguration();
                db.clearCache(false, false, true);
            }
        }
        // whole tracks, taken regularly, at most maxSpots spots
        int total = data.values().stream().flatMap(List::stream).mapToInt(td -> td.f.size()).sum();
        double keep = Math.min(1, maxSpots / (double) total);
        TrainingDataTable table = new TrainingDataTable();
        table.names = names;
        table.featureSettings = settings[0];
        table.distance = GenericTracker.DISTANCE.BACTERIA_SPINE.name();
        table.maxDistance = 1;
        table.maxGapDistance = 1.8;
        table.maxGap = 3;
        table.description = "curated spots of " + String.join(", ", data.keySet()) + " (whole curated tracks, fraction " + String.format(Locale.US, "%.3f", keep) + ")";
        List<float[]> F = new ArrayList<>(), D = new ArrayList<>(), LD = new ArrayList<>();
        List<Boolean> Y = new ArrayList<>(), LY = new ArrayList<>();
        List<int[]> L = new ArrayList<>();
        List<Integer> G = new ArrayList<>(), DS = new ArrayList<>();
        int groupIdx = 0, dsIdx = 0;
        for (List<TrackData> tds : data.values()) {
            double acc = 0;
            for (TrackData td : tds) {
                acc += keep;
                if (acc < 1) continue;
                acc -= 1;
                int off = F.size();
                for (int i = 0; i < td.f.size(); ++i) {
                    G.add(groupIdx);
                    DS.add(dsIdx);
                }
                ++groupIdx;
                F.addAll(td.f);
                Y.addAll(td.y);
                D.addAll(td.dist);
                for (int i = 0; i < td.links.size(); ++i) {
                    L.add(new int[]{td.links.get(i)[0] + off, td.links.get(i)[1] + off});
                    LD.add(td.linkD.get(i));
                    LY.add(td.linkY.get(i));
                }
            }
            ++dsIdx;
        }
        int n = F.size(), m = L.size();
        table.features = F.toArray(new float[0][]);
        table.curated = new boolean[n];
        table.previousDistance = new float[n];
        table.nextDistance = new float[n];
        table.group = new int[n];
        table.dataset = new byte[n];
        table.datasetNames = data.keySet().toArray(new String[0]);
        for (int i = 0; i < n; ++i) {
            table.group[i] = G.get(i);
            table.dataset[i] = (byte) (int) DS.get(i);
            table.curated[i] = Y.get(i);
            table.previousDistance[i] = D.get(i)[0];
            table.nextDistance[i] = D.get(i)[1];
        }
        table.source = new int[m];
        table.target = new int[m];
        table.linkDistance = new float[m];
        table.gap = new byte[m];
        table.curatedLink = new boolean[m];
        for (int i = 0; i < m; ++i) {
            table.source[i] = L.get(i)[0];
            table.target[i] = L.get(i)[1];
            table.linkDistance[i] = LD.get(i)[0];
            table.gap[i] = (byte) Math.round(LD.get(i)[1]);
            table.curatedLink[i] = LY.get(i);
        }
        Path p = Paths.get(out);
        if (p.getParent() != null) Files.createDirectories(p.getParent());
        try (OutputStream os = Files.newOutputStream(p)) {
            table.write(os);
        }
        log("ALL", String.format("default dataset: %d features, %d spots (%d curated), %d links (%d curated), %d bytes: %s", names.length, n, Y.stream().filter(v -> v).count(), m, LY.stream().filter(v -> v).count(), Files.size(p), table.description));
    }
}
