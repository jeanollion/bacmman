package bacmman.processing.linking.ilp;

import bacmman.core.Core;
import bacmman.data_structure.MasterDAOFactory;
import bacmman.data_structure.Selection;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.processing.optimization.CuratedTracks;
import bacmman.processing.tracking_evaluation.TrackGraphView;
import org.junit.Assume;
import org.junit.Test;

import java.nio.file.Paths;
import java.util.*;

import static bacmman.processing.linking.ilp.ProcessingOptimizationBenchmark.log;

/**
 * Statistics of the curated links: continuations, splits, merges, gaps, track starts / ends, track lengths
 */
public class CuratedLinkStats {
    @Test
    public void run() throws Exception {
        String datasets = System.getProperty("ilp.datasets");
        Assume.assumeTrue(datasets != null);
        Core.getCore();
        for (String dir : datasets.split(",")) {
            MasterDAO<?, ?> db = MasterDAOFactory.getDAO(Paths.get(dir));
            db.setConfigurationReadOnly(true);
            try {
                String name = db.getDBName();
                int oc = db.getExperiment().getStructureIdx("Spots");
                Selection sel = db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals(System.getProperty("ilp.selection", "curated_bacteria"))).findAny().orElseThrow(() -> new IllegalArgumentException("selection not found"));
                CuratedTracks curated = CuratedTracks.fromSelection(db, oc, sel);
                curated.excludeFrames(f -> f == 0);
                int objects = 0, links = 0, gapLinks = 0, splits = 0, merges = 0, starts = 0, ends = 0;
                Map<Integer, Integer> nextCount = new TreeMap<>(), gapLength = new TreeMap<>();
                for (CuratedTracks.Track t : curated.getTracks()) {
                    TrackGraphView<SegmentedObject> g = t.groundTruthView();
                    int firstFrame = t.parentTrack.get(0).getFrame(), lastFrame = t.parentTrack.get(t.parentTrack.size() - 1).getFrame();
                    for (SegmentedObject o : (Iterable<SegmentedObject>) g.objectsByFrame().values().stream().flatMap(Collection::stream)::iterator) {
                        ++objects;
                        List<SegmentedObject> next = g.next(o).collect(java.util.stream.Collectors.toList()), prev = g.previous(o).collect(java.util.stream.Collectors.toList());
                        nextCount.merge(next.size(), 1, Integer::sum);
                        if (next.size() > 1) ++splits;
                        if (prev.size() > 1) ++merges;
                        if (prev.isEmpty() && o.getFrame() > firstFrame + 1) ++starts;
                        if (next.isEmpty() && o.getFrame() < lastFrame) ++ends;
                        for (SegmentedObject n : next) {
                            ++links;
                            int gap = n.getFrame() - o.getFrame() - 1;
                            if (gap > 0) {
                                ++gapLinks;
                                gapLength.merge(gap, 1, Integer::sum);
                            }
                        }
                    }
                }
                log(name, String.format("curated objects: %d, links: %d (across gaps: %d %s), splits: %d, merges: %d, track starts (not at the first frames): %d, track ends (not at the last frame): %d, objects by number of next objects: %s", objects, links, gapLinks, gapLength, splits, merges, starts, ends, nextCount));
            } finally {
                db.unlockConfiguration();
                db.clearCache(false, false, true);
            }
        }
    }
}
