package bacmman.processing.linking.ilp;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.parameters.PluginParameter;
import bacmman.core.Core;
import bacmman.data_structure.MasterDAOFactory;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.plugins.ProcessingPipeline;
import bacmman.plugins.plugins.optimization.AOGMObjective;
import bacmman.processing.optimization.CuratedSample;
import bacmman.processing.optimization.CuratedTracks;
import bacmman.processing.optimization.ObjectiveScore;
import bacmman.processing.optimization.ProcessingOptimizer;
import org.junit.Assume;
import org.junit.Test;

import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Collectors;

import static bacmman.processing.linking.ilp.ProcessingOptimizationBenchmark.log;
import static org.junit.Assert.assertEquals;

/**
 * Checks the DETECTED reference of {@link AOGMObjective} on curated data: the result is the set of curated spots detected by the configured segmentation (with their curated links).
 * Expected: no object error and no wrong link relative to the detected reference; missing links = links bridged across undetected spots (not in the result)
 */
public class DetectedReferenceCheck {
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
                CuratedTracks curated = CuratedTracks.fromSelection(db, oc, db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals("curated_bacteria")).findAny().orElseThrow(IllegalArgumentException::new));
                curated.excludeFrames(f -> f == 0);
                List<CuratedTracks.Track> test = curated.split().get(1);
                PluginParameter<ProcessingPipeline> pp = xp.getStructure(oc).getProcessingPipelineParameter().duplicate();
                ProcessingOptimizer opt = new ProcessingOptimizer(pp, oc, test);
                AOGMObjective aogm = (AOGMObjective) opt.getTrackingObjective();
                List<CuratedSample> candidates = opt.candidateSamples(test);
                List<CuratedSample> oracle = new ArrayList<>();
                int bridged = 0;
                for (CuratedSample s : candidates) {
                    CuratedSample c = new CuratedSample(s.groundTruth, s.result).setCandidates(s.result);
                    Set<SegmentedObject> detected = c.detectedGroundTruth(aogm.getMatcher());
                    Map<Integer, List<SegmentedObject>> res = s.groundTruth.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, e -> e.getValue().stream().filter(detected::contains).collect(Collectors.toList())));
                    CuratedSample o = new CuratedSample(s.groundTruth, res).setCandidates(s.result);
                    oracle.add(o);
                    // bridged links: links of the detected reference that are not curated links between detected spots
                    CuratedSample ref = o.detectedReference(detected, 3);
                    for (SegmentedObject g : detected) {
                        Set<SegmentedObject> direct = bacmman.data_structure.SegmentedObjectEditor.getNext(g).filter(detected::contains).collect(Collectors.toSet());
                        bridged += (int) ref.groundTruthView(true).next(g).filter(n -> !direct.contains(n)).count();
                    }
                }
                ObjectiveScore score = aogm.evaluate(oracle);
                log(name, "oracle (detected curated spots and their curated links), bridged links: " + bridged + " -> " + score);
                assertEquals(0, score.metrics.get("T_FN"), 0);
                assertEquals(0, score.metrics.get("T_FP"), 0);
                assertEquals(0, score.metrics.get("T_ED"), 0);
                assertEquals(bridged, score.metrics.get("T_EA"), 0);
                assertEquals(1, score.metrics.get("SelTrueKeptRate"), 0);
            } finally {
                db.unlockConfiguration();
                db.clearCache(false, false, true);
            }
        }
    }
}
