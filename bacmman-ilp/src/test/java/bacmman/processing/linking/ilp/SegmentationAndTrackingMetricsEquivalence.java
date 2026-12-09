package bacmman.processing.linking.ilp;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.parameters.ObjectClassParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.TextParameter;
import bacmman.core.Core;
import bacmman.data_structure.MasterDAOFactory;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.SegmentedObjectUtils;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.plugins.plugins.measurements.SegmentationAndTrackingMetrics;
import org.junit.Assume;
import org.junit.Test;

import java.nio.file.Paths;
import java.util.*;

import static bacmman.processing.linking.ilp.ProcessingOptimizationBenchmark.log;
import static org.junit.Assert.assertEquals;

/**
 * Equivalence of the modified {@link SegmentationAndTrackingMetrics} (ground truth objects identified by membership) with the original module ({@link SegmentationAndTrackingMetricsOriginal}: identified by object class), on two stored object classes of the same parent (e.g. Spots vs SpotsDN): original measurement, modified measurement and {@link SegmentationAndTrackingMetrics#compute} must give the same metrics.
 * Measurement values are only set in memory (never stored: the dataset is opened read-only and nothing is saved).
 * Run with -Dilp.datasets=DIR -Dilp.gtClass=Spots -Dilp.predClass=SpotsDN [-Dilp.checkTracks=4]
 */
public class SegmentationAndTrackingMetricsEquivalence {
    static final String[] KEYS = new String[]{"GtCount", "PredictionCount", "FalsePositive", "FalseNegative", "OverSegmentation", "UnderSegmentationInter", "UnderSegmentationIntra", "Intersection", "Union", "GtLinkCount", "FalsePositiveLink", "FalseNegativeLink"};

    @Test
    public void run() throws Exception {
        String datasets = System.getProperty("ilp.datasets");
        Assume.assumeTrue(datasets != null);
        Core.getCore();
        int nTracks = Integer.parseInt(System.getProperty("ilp.checkTracks", "4"));
        for (String dir : datasets.split(",")) {
            MasterDAO<?, ?> db = MasterDAOFactory.getDAO(Paths.get(dir));
            db.setConfigurationReadOnly(true);
            try {
                Experiment xp = db.getExperiment();
                int gt = xp.getStructureIdx(System.getProperty("ilp.gtClass", "Spots")), pred = xp.getStructureIdx(System.getProperty("ilp.predClass", "SpotsDN"));
                int parentClass = xp.experimentStructure.getParentObjectClassIdx(gt);
                assertEquals("both object classes must have the same parent", parentClass, xp.experimentStructure.getParentObjectClassIdx(pred));
                Map<String, Double> origTotal = new TreeMap<>(), newTotal = new TreeMap<>(), computeTotal = new TreeMap<>();
                int checked = 0;
                for (String position : xp.getPositionsAsString()) {
                    List<SegmentedObject> roots = db.getDao(position).getRoots();
                    if (roots == null || roots.isEmpty()) continue;
                    for (List<SegmentedObject> parentTrack : SegmentedObjectUtils.getAllTracks(roots, parentClass).values()) {
                        if (checked >= nTracks) break;
                        if (SegmentedObjectUtils.getAllChildrenAsStream(parentTrack.stream(), gt).findAny().isEmpty() || SegmentedObjectUtils.getAllChildrenAsStream(parentTrack.stream(), pred).count() < 10) continue;
                        ++checked;
                        SegmentationAndTrackingMetricsOriginal orig = new SegmentationAndTrackingMetricsOriginal();
                        orig.groundTruth.setSelectedClassIdx(gt);
                        orig.objectClass.setSelectedClassIdx(pred);
                        orig.prefix.setValue("orig_");
                        orig.mitosisFrameTolerance.setValue(0);
                        SegmentationAndTrackingMetrics mod = new SegmentationAndTrackingMetrics().setDivisionFrameTolerance(0);
                        Parameter[] p = mod.getParameters();
                        ((ObjectClassParameter) p[0]).setSelectedClassIdx(gt);
                        ((ObjectClassParameter) p[1]).setSelectedClassIdx(pred);
                        ((TextParameter) p[6]).setValue("new_");
                        orig.performMeasurement(parentTrack);
                        mod.performMeasurement(parentTrack);
                        Map<String, Double> c = new SegmentationAndTrackingMetrics().setDivisionFrameTolerance(0).compute(
                                SegmentedObjectUtils.splitByFrame(SegmentedObjectUtils.getAllChildrenAsStream(parentTrack.stream(), gt)),
                                SegmentedObjectUtils.splitByFrame(SegmentedObjectUtils.getAllChildrenAsStream(parentTrack.stream(), pred)),
                                pred, parentTrack.get(0).getFrame());
                        Map<String, Double> o = new TreeMap<>(), n = new TreeMap<>();
                        for (String k : KEYS) for (SegmentedObject parent : parentTrack) {
                            o.merge(k, value(parent, "orig_" + k), Double::sum);
                            n.merge(k, value(parent, "new_" + k), Double::sum);
                        }
                        for (String k : new String[]{"TrackCount", "CompleteTrackCount_0"}) {
                            o.put(k, value(parentTrack.get(0), "orig_" + k));
                            n.put(k, value(parentTrack.get(0), "new_" + k));
                        }
                        log(db.getDBName(), parentTrack.get(0) + " original: " + o);
                        log(db.getDBName(), parentTrack.get(0) + " modified: " + n);
                        log(db.getDBName(), parentTrack.get(0) + " compute:  " + new TreeMap<>(c));
                        o.forEach((k, v) -> origTotal.merge(k, v, Double::sum));
                        n.forEach((k, v) -> newTotal.merge(k, v, Double::sum));
                        o.keySet().forEach(k -> computeTotal.merge(k, c.getOrDefault(k, Double.NaN), Double::sum));
                    }
                    if (checked >= nTracks) break;
                }
                log(db.getDBName(), "tracks: " + checked + ", original: " + origTotal);
                log(db.getDBName(), "tracks: " + checked + ", modified: " + newTotal);
                log(db.getDBName(), "tracks: " + checked + ", compute:  " + computeTotal);
                for (String k : origTotal.keySet()) {
                    assertEquals("modified measurement: " + k, origTotal.get(k), newTotal.get(k), 1e-6);
                    assertEquals("compute: " + k, origTotal.get(k), computeTotal.get(k), 1e-6);
                }
            } finally {
                db.unlockConfiguration();
                db.clearCache(false, false, true);
            }
        }
    }

    /**
     * Equivalence on curated data without a stored prediction class: the configured pipeline is run on in-memory copies of curated parent tracks (as during optimization), and the curated objects are copied, with their links, to another object class of the same parent (-Dilp.copyClass, default SpotsDN) of the in-memory parent tracks. Original and modified measurements (copied curated class vs predicted class) and {@link SegmentationAndTrackingMetrics#compute} with the original curated objects (same object class as the predicted objects, i.e. as in the benchmark) must give the same metrics. Nothing is stored.
     */
    @Test
    public void inMemoryCopy() throws Exception {
        String datasets = System.getProperty("ilp.datasets");
        Assume.assumeTrue(datasets != null);
        Core.getCore();
        int nTracks = Integer.parseInt(System.getProperty("ilp.checkTracks", "4"));
        for (String dir : datasets.split(",")) {
            MasterDAO<?, ?> db = MasterDAOFactory.getDAO(Paths.get(dir));
            db.setConfigurationReadOnly(true);
            try {
                Experiment xp = db.getExperiment();
                int oc = xp.getStructureIdx("Spots"), copyClass = xp.getStructureIdx(System.getProperty("ilp.copyClass", "SpotsDN"));
                assertEquals("both object classes must have the same parent", xp.experimentStructure.getParentObjectClassIdx(oc), xp.experimentStructure.getParentObjectClassIdx(copyClass));
                bacmman.data_structure.Selection sel = db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals(System.getProperty("ilp.selection", "curated_bacteria"))).findAny().orElseThrow(() -> new IllegalArgumentException("selection not found"));
                bacmman.processing.optimization.CuratedTracks curated = bacmman.processing.optimization.CuratedTracks.fromSelection(db, oc, sel);
                List<bacmman.processing.optimization.CuratedTracks.Track> tracks = curated.getTracks().subList(0, Math.min(nTracks, curated.getTracks().size()));
                new bacmman.processing.optimization.ProcessingOptimizer(xp.getStructure(oc).getProcessingPipelineParameter(), oc, tracks).evaluatePipeline(tracks); // predicted objects in the in-memory parent tracks
                java.lang.reflect.Constructor<bacmman.data_structure.SegmentedObjectFactory> fc = bacmman.data_structure.SegmentedObjectFactory.class.getDeclaredConstructor(int.class);
                fc.setAccessible(true);
                bacmman.data_structure.SegmentedObjectFactory factory = fc.newInstance(copyClass);
                java.lang.reflect.Constructor<bacmman.data_structure.TrackLinkEditor> ec = bacmman.data_structure.TrackLinkEditor.class.getDeclaredConstructor(int.class);
                ec.setAccessible(true);
                bacmman.data_structure.TrackLinkEditor editor = ec.newInstance(copyClass);
                Map<String, Double> origTotal = new TreeMap<>(), newTotal = new TreeMap<>(), computeTotal = new TreeMap<>();
                for (bacmman.processing.optimization.CuratedTracks.Track t : tracks) {
                    Map<Integer, List<SegmentedObject>> gt = t.sample(oc).groundTruth;
                    // copy of the curated objects to the other object class, with links
                    Map<SegmentedObject, SegmentedObject> copy = new HashMap<>();
                    for (SegmentedObject parent : t.parentTrack) {
                        List<SegmentedObject> g = gt.getOrDefault(parent.getFrame(), Collections.emptyList());
                        List<SegmentedObject> c = factory.setChildObjects(parent, new bacmman.data_structure.RegionPopulation(g.stream().map(o -> o.getRegion().duplicate()).collect(java.util.stream.Collectors.toList()), parent.getMaskProperties()));
                        for (int i = 0; i < g.size(); ++i) copy.put(g.get(i), c.get(i));
                    }
                    List<SegmentedObject> byFrame = new ArrayList<>(copy.keySet());
                    byFrame.sort(Comparator.comparingInt(SegmentedObject::getFrame));
                    for (SegmentedObject g : byFrame) { // links in frame order: track heads are propagated
                        SegmentedObject prev = g.getPrevious();
                        if (prev != null && copy.containsKey(prev)) editor.setTrackLinks(copy.get(prev), copy.get(g), true, true, true);
                    }
                    SegmentationAndTrackingMetricsOriginal orig = new SegmentationAndTrackingMetricsOriginal();
                    orig.groundTruth.setSelectedClassIdx(copyClass);
                    orig.objectClass.setSelectedClassIdx(oc);
                    orig.prefix.setValue("orig_");
                    orig.mitosisFrameTolerance.setValue(0);
                    SegmentationAndTrackingMetrics mod = new SegmentationAndTrackingMetrics().setDivisionFrameTolerance(0);
                    Parameter[] p = mod.getParameters();
                    ((ObjectClassParameter) p[0]).setSelectedClassIdx(copyClass);
                    ((ObjectClassParameter) p[1]).setSelectedClassIdx(oc);
                    ((TextParameter) p[6]).setValue("new_");
                    orig.performMeasurement(t.parentTrack);
                    mod.performMeasurement(t.parentTrack);
                    Map<Integer, List<SegmentedObject>> predicted = SegmentedObjectUtils.splitByFrame(SegmentedObjectUtils.getAllChildrenAsStream(t.parentTrack.stream(), oc));
                    Map<String, Double> c = new SegmentationAndTrackingMetrics().setDivisionFrameTolerance(0).compute(gt, predicted, oc, t.parentTrack.get(0).getFrame());
                    Map<String, Double> o = new TreeMap<>(), n = new TreeMap<>();
                    for (String k : KEYS) for (SegmentedObject parent : t.parentTrack) {
                        o.merge(k, value(parent, "orig_" + k), Double::sum);
                        n.merge(k, value(parent, "new_" + k), Double::sum);
                    }
                    for (String k : new String[]{"TrackCount", "CompleteTrackCount_0"}) {
                        o.put(k, value(t.parentTrack.get(0), "orig_" + k));
                        n.put(k, value(t.parentTrack.get(0), "new_" + k));
                    }
                    log(db.getDBName(), t + " original: " + o);
                    log(db.getDBName(), t + " modified: " + n);
                    log(db.getDBName(), t + " compute:  " + new TreeMap<>(c));
                    o.forEach((k, v) -> origTotal.merge(k, v, Double::sum));
                    n.forEach((k, v) -> newTotal.merge(k, v, Double::sum));
                    o.keySet().forEach(k -> computeTotal.merge(k, c.getOrDefault(k, Double.NaN), Double::sum));
                }
                log(db.getDBName(), "in-memory copy, tracks: " + tracks.size() + ", original: " + origTotal);
                log(db.getDBName(), "in-memory copy, tracks: " + tracks.size() + ", modified: " + newTotal);
                log(db.getDBName(), "in-memory copy, tracks: " + tracks.size() + ", compute:  " + computeTotal);
                for (String k : origTotal.keySet()) {
                    assertEquals("modified measurement: " + k, origTotal.get(k), newTotal.get(k), 1e-6);
                    assertEquals("compute: " + k, origTotal.get(k), computeTotal.get(k), 1e-6);
                }
            } finally {
                db.unlockConfiguration();
                db.clearCache(false, false, true);
            }
        }
    }

    static double value(SegmentedObject o, String key) {
        Object v = o.getMeasurements().getValue(key);
        return v instanceof Number ? ((Number) v).doubleValue() : v instanceof Boolean ? ((Boolean) v ? 1 : 0) : 0;
    }
}
