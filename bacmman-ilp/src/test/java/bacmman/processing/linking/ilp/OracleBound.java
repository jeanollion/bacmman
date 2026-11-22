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
 * Lower bound of the AOGM given the segmentation (test half, same split and segmentation as {@link ProcessingOptimizationBenchmark}; seed thresholds multiplied by -Dilp.seedFactors): curated spots matched by a candidate are kept with their curated links (perfect selection and linking). Remaining errors: curated spots without candidate (FN) and their curated links (EA)
 */
public class OracleBound {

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
                List<CuratedTracks.Track> test = curated.split().get(1);
                bacmman.plugins.plugins.optimization.AOGMObjective aogm = new bacmman.plugins.plugins.optimization.AOGMObjective().setMatching(ObjectMatcher.MODE.CENTER_TO_CENTER, 3, false);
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
                    for (double minQ : new double[]{0, 1}) {
                        set(pp, "Min. Spot Quality", minQ);
                        ProcessingOptimizer opt = new ProcessingOptimizer(pp, oc, test);
                        List<CuratedSample> candidates = opt.candidateSamples(test);
                        // oracle: curated objects matched by a candidate, with the curated links between them
                        List<CuratedSample> oracle = new ArrayList<>();
                        int cand = 0;
                        for (CuratedSample s : candidates) {
                            Map<Integer, List<SegmentedObject>> kept = new HashMap<>();
                            for (Map.Entry<Integer, List<SegmentedObject>> e : s.groundTruth.entrySet()) {
                                List<SegmentedObject> res = s.result.get(e.getKey());
                                if (res != null) cand += res.size();
                                List<SegmentedObject> k = new ArrayList<>();
                                if (res != null) for (ObjectMatcher.Match<SegmentedObject, SegmentedObject> match : m.match(e.getValue(), res, SegmentedObject::getRegion, SegmentedObject::getRegion)) k.add(match.groundTruth);
                                kept.put(e.getKey(), k);
                            }
                            oracle.add(new CuratedSample(s.groundTruth, kept));
                        }
                        ObjectiveScore score = aogm.evaluate(oracle);
                        log(label, String.format("min. spot quality %.1f: candidates %d, oracle (perfect selection and linking of the candidates): %s", minQ, cand, score));
                    }
                }
            } finally {
                db.unlockConfiguration();
                db.clearCache(false, false, true);
            }
        }
    }

}
