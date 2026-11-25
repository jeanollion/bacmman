package bacmman.processing.linking.ilp;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.parameters.*;
import bacmman.core.Core;
import bacmman.data_structure.MasterDAOFactory;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.plugins.ProcessingPipeline;
import org.junit.Assume;
import org.junit.Test;

import java.nio.file.Paths;

import static bacmman.processing.linking.ilp.ProcessingOptimizationBenchmark.*;

/**
 * Prints the segmenter of the processing pipeline of the datasets before and after the conversion to SegmentThenTrack / DistanceTracker of the benchmarks ({@link ProcessingOptimizationBenchmark#useDistanceTracker}). Run with -Dilp.datasets=DIR1,DIR2
 */
public class PipelineConversionCheck {
    @Test
    public void check() throws Exception {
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
                PluginParameter<ProcessingPipeline> pp = xp.getStructure(oc).getProcessingPipelineParameter().duplicate();
                String fixedSeg = System.getProperty("ilp.segmentation." + name);
                if (fixedSeg != null) for (String kv : fixedSeg.split(";")) {
                    String[] e = kv.split("=");
                    Parameter p = findByName(pp, e[0].trim());
                    if (p instanceof AbstractChoiceParameter) ((AbstractChoiceParameter<?, ?>) p).setSelectedItem(e[1].trim());
                    else ((NumberParameter<?>) p).setValue(Double.parseDouble(e[1].trim()));
                }
                log(name, "BEFORE " + pp.getPluginName() + " segmenter: " + findByName(pp, "Segmentation algorithm").toJSONEntry());
                useDistanceTracker(pp);
                log(name, "AFTER " + pp.getPluginName() + " segmenter: " + findByName(pp, "Segmentation algorithm").toJSONEntry());
                log(name, "AFTER tracker: " + findByName(pp, "Tracker").toJSONEntry());
                if (Boolean.getBoolean("ilp.countCandidates")) { // candidates of the curated tracks: original pipeline vs converted
                    bacmman.processing.optimization.CuratedTracks curated = bacmman.processing.optimization.CuratedTracks.fromSelection(db, oc, db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals("curated_bacteria")).findAny().orElseThrow(IllegalArgumentException::new));
                    curated.excludeFrames(f -> f == 0);
                    java.util.List<bacmman.processing.optimization.CuratedTracks.Track> tracks = curated.getTracks().subList(0, Math.min(4, curated.getTracks().size()));
                    PluginParameter<ProcessingPipeline> orig = xp.getStructure(oc).getProcessingPipelineParameter().duplicate();
                    if (fixedSeg != null) for (String kv : fixedSeg.split(";")) {
                        String[] e = kv.split("=");
                        Parameter p = findByName(orig, e[0].trim());
                        if (p instanceof AbstractChoiceParameter) ((AbstractChoiceParameter<?, ?>) p).setSelectedItem(e[1].trim());
                        else ((NumberParameter<?>) p).setValue(Double.parseDouble(e[1].trim()));
                    }
                    for (PluginParameter<ProcessingPipeline> p : java.util.Arrays.asList(orig, pp)) {
                        ((PostFilterSequence) findByName(p, "Post-Filters")).removeAll();
                        bacmman.processing.optimization.ProcessingOptimizer opt = new bacmman.processing.optimization.ProcessingOptimizer(p, oc, tracks);
                        int n = 0, gt = 0;
                        for (bacmman.processing.optimization.CuratedSample s : opt.candidateSamples(tracks)) {
                            n += s.result.values().stream().mapToInt(java.util.List::size).sum();
                            gt += s.groundTruth.values().stream().mapToInt(java.util.List::size).sum();
                        }
                        log(name, "CANDIDATES " + p.getPluginName() + " / " + ((PluginParameter<?>) findByName(p, "Tracker")).getPluginName() + ": " + n + " candidates, " + gt + " curated, " + tracks.size() + " tracks");
                    }
                }
            } finally {
                db.unlockConfiguration();
            }
        }
    }
}
