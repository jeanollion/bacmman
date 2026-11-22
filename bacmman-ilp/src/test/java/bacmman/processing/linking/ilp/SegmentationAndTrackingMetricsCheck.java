package bacmman.processing.linking.ilp;

import bacmman.core.Core;
import bacmman.data_structure.MasterDAOFactory;
import bacmman.data_structure.Selection;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.plugins.plugins.optimization.SegmentationAndTrackingMetricsObjective;
import bacmman.processing.optimization.CuratedTracks;
import bacmman.processing.optimization.ObjectiveScore;
import org.junit.Assume;
import org.junit.Test;

import java.nio.file.Paths;
import java.util.*;

import static bacmman.processing.linking.ilp.ProcessingOptimizationBenchmark.log;
import static org.junit.Assert.assertEquals;

/**
 * Sanity check of {@link SegmentationAndTrackingMetricsObjective} on curated data: configured pipeline on a few curated tracks, link errors compared with those of AOGM
 */
public class SegmentationAndTrackingMetricsCheck {
    @Test
    public void run() throws Exception {
        String datasets = System.getProperty("ilp.datasets");
        Assume.assumeTrue(datasets != null);
        Core.getCore();
        for (String dir : datasets.split(",")) {
            MasterDAO<?, ?> db = MasterDAOFactory.getDAO(Paths.get(dir));
            db.setConfigurationReadOnly(true);
            try {
                int oc = db.getExperiment().getStructureIdx("Spots");
                Selection sel = db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals(System.getProperty("ilp.selection", "curated_bacteria"))).findAny().orElseThrow(() -> new IllegalArgumentException("selection not found"));
                CuratedTracks curated = CuratedTracks.fromSelection(db, oc, sel);
                curated.excludeFrames(f -> f == 0);
                List<CuratedTracks.Track> tracks = curated.getTracks().subList(0, Math.min(Integer.parseInt(System.getProperty("ilp.checkTracks", "4")), curated.getTracks().size()));
                ObjectiveScore score = ProcessingOptimizationBenchmark.evaluateWithMetrics(db.getExperiment().getStructure(oc).getProcessingPipelineParameter(), oc, tracks);
                log(db.getDBName(), "configured pipeline on " + tracks.size() + " tracks: " + score);
                assertEquals(false, score.metrics.containsKey("STM_LinkErrorsNotComputed"));
                // link errors of both metrics are comparable (matching and gap handling differ)
                log(db.getDBName(), String.format("links: AOGM ED=%.0f EA=%.0f | STM FP links=%.0f FN links=%.0f (curated links between consecutive frames: %.0f), complete tracks %.0f / %.0f", score.get("ED"), score.get("EA"), score.get("STM_FalsePositiveLink"), score.get("STM_FalseNegativeLink"), score.get("STM_GtLinkCount"), score.get("STM_CompleteTrackCount_0"), score.get("STM_TrackCount")));
            } finally {
                db.unlockConfiguration();
                db.clearCache(false, false, true);
            }
        }
    }
}
