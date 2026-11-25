package bacmman.processing.linking.ilp;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.parameters.*;
import bacmman.core.Core;
import bacmman.data_structure.MasterDAOFactory;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.Selection;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.plugins.ProcessingPipeline;
import bacmman.plugins.plugins.optimization.AOGMObjective;
import bacmman.plugins.plugins.trackers.NestedSpotTracker;
import bacmman.processing.optimization.AnnotationReview;
import bacmman.processing.optimization.CuratedTracks;
import org.junit.Assume;
import org.junit.Test;

import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Annotation review of curated spot datasets (read only: nothing is written), current and cross-validated models: numbers of suspicious curated objects / links and most suspicious objects.
 * -Dilp.datasets=dir1,dir2 [-Dilp.selection=curated_bacteria] [-Dreview.probabilityModel=true] [-Dreview.linkModel=true] [-Dreview.threshold=0.2]
 */
public class AnnotationReviewDiagnostic {
    @Test
    public void run() throws Exception {
        String datasets = System.getProperty("ilp.datasets");
        Assume.assumeTrue(datasets != null);
        Core.getCore();
        double threshold = Double.parseDouble(System.getProperty("review.threshold", "0.2"));
        for (String dir : datasets.split(",")) {
            MasterDAO<?, ?> db = MasterDAOFactory.getDAO(Paths.get(dir));
            db.setConfigurationReadOnly(true);
            try {
                Experiment xp = db.getExperiment();
                String name = db.getDBName();
                int oc = xp.getStructureIdx("Spots");
                Selection sel = db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals(System.getProperty("ilp.selection", "curated_bacteria"))).findAny().orElseThrow(() -> new IllegalArgumentException("selection not found"));
                PluginParameter<ProcessingPipeline> pp = xp.getStructure(oc).getProcessingPipelineParameter().duplicate();
                setBoolean(pp, "Spot Probability Model", Boolean.parseBoolean(System.getProperty("review.probabilityModel", "true")));
                setBoolean(pp, "Link Probability Model", Boolean.parseBoolean(System.getProperty("review.linkModel", "true")));
                NestedSpotTracker tracker = (NestedSpotTracker) ((bacmman.plugins.ProcessingPipelineWithTracking<?, ?>) pp.instantiatePlugin()).getTracker();
                bacmman.processing.tracking_evaluation.ObjectMatcher matcher = ((AOGMObjective) tracker.getTrackingObjective()).getMatcher();
                for (AnnotationReview.MODE mode : AnnotationReview.MODE.values()) {
                    CuratedTracks curated = CuratedTracks.fromSelection(db, oc, sel);
                    curated.excludeFrames(f -> f == 0);
                    List<CuratedTracks.Track> tracks = curated.getTracks();
                    long t0 = System.currentTimeMillis();
                    AnnotationReview.Result res = new AnnotationReview(pp, oc, matcher).setMode(mode).setThreshold(threshold).setMissedObjects(true)
                            .setLogger(s -> System.out.println("[" + name + " " + mode + "] " + s)).run(tracks, tracks);
                    long t1 = System.currentTimeMillis();
                    int gt = tracks.stream().mapToInt(CuratedTracks.Track::groundTruthObjects).sum();
                    System.out.println(String.format("REVIEW %s %s: %d curated objects, %s (%.1fs)", name, mode, gt, res.summary, (t1 - t0) / 1000.));
                    System.out.println("REVIEW " + name + " " + mode + " segmentation (most suspicious): " + top(res.segmentation, 15));
                    System.out.println("REVIEW " + name + " " + mode + " tracking (most suspicious): " + top(res.tracking, 15));
                    System.out.println("REVIEW " + name + " " + mode + " missed (most likely): " + top(res.missed.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, e -> -e.getValue())), 15));
                }
            } finally {
                db.unlockConfiguration();
                db.clearCache(false, false, true);
            }
        }
    }

    static String top(Map<SegmentedObject, Double> m, int n) {
        return m.entrySet().stream().sorted(Map.Entry.comparingByValue()).limit(n).map(e -> String.format("%s f%d p=%.3f", e.getKey().getParent() == null ? "?" : e.getKey().getParent().toString(), e.getKey().getFrame(), Math.abs(e.getValue()))).collect(Collectors.joining("; "));
    }

    static void setBoolean(Parameter root, String name, boolean value) {
        Parameter p = find(root, name);
        if (p == null) throw new IllegalArgumentException("parameter not found: " + name);
        ((BooleanParameter) (p instanceof ConditionalParameterAbstract ? ((ConditionalParameterAbstract<?, ?>) p).getActionableParameter() : p)).setSelected(value);
    }

    static Parameter find(Parameter p, String name) {
        if (name.equals(p.getName())) return p;
        if (p instanceof ContainerParameter) for (Object c : ((ContainerParameter<?, ?>) p).getChildren()) {
            Parameter r = find((Parameter) c, name);
            if (r != null) return r;
        }
        return null;
    }
}
