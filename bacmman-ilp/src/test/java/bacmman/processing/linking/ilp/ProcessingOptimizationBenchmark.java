package bacmman.processing.linking.ilp;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.parameters.*;
import bacmman.core.Core;
import bacmman.data_structure.Selection;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.data_structure.MasterDAOFactory;
import bacmman.plugins.Linker;
import bacmman.plugins.ProcessingPipeline;
import bacmman.plugins.plugins.linkers.ILPLinker;
import bacmman.processing.optimization.CuratedTracks;
import bacmman.processing.optimization.ParameterSpec;
import bacmman.processing.optimization.ProcessingOptimizer;
import bacmman.processing.optimization.ObjectiveScore;
import bacmman.processing.tracking_evaluation.ObjectMatcher;
import org.junit.Assume;
import org.junit.Test;

import java.nio.file.Paths;
import java.util.*;

/**
 * Two-stage optimization of the NestedSpotTracker pipeline with the generic {@link ProcessingOptimizer} (as it would run from the GUI), on curated parent tracks (first half), evaluated on the other half against the configured pipeline:
 * 1) segmentation parameters (sensitivity + specificity relaxed by quality), minimal spot quality fixed at 0;
 * 2) linking: ILPLinker (or the LAP linker of the configuration) with the minimal spot quality, linking costs and quality threshold.
 * Run with -Dilp.datasets=DIR1,DIR2 [-Dilp.selection=curated_bacteria] [-Dilp.maxEvaluations=60] [-Dilp.excludeFrames=0,1] [-Dilp.linker=ILP|LAP] [-Dilp.maxDist=0.7 -Dilp.maxDistGC=1.1 -Dilp.maxGap=3]
 */
public class ProcessingOptimizationBenchmark {

    static Parameter findByName(Parameter root, String name) {
        if (root.getName().equals(name)) return root;
        if (root instanceof ContainerParameter) {
            for (Object c : ((ContainerParameter<?, ?>) root).getChildren()) {
                Parameter r = findByName((Parameter) c, name);
                if (r != null) return r;
            }
        }
        return null;
    }

    static ParameterSpec spec(PluginParameter<ProcessingPipeline> root, String name, double min, double max, boolean log) {
        NumberParameter<?> p = ParameterSpec.find(root, name);
        if (p == null) throw new IllegalArgumentException("Parameter not found: " + name);
        return ParameterSpec.of(root, p).setRange(min, max).setLogScale(log);
    }

    static void set(PluginParameter<ProcessingPipeline> root, String name, double value) {
        NumberParameter<?> p = ParameterSpec.find(root, name);
        if (p == null) throw new IllegalArgumentException("Parameter not found: " + name);
        p.setValue(value);
    }

    static void log(String ds, String s) {
        System.out.println("POPT " + ds + " " + s);
    }

    @Test
    public void run() throws Exception {
        String datasets = System.getProperty("ilp.datasets");
        Assume.assumeTrue(datasets != null);
        Core.getCore();
        int maxEval = Integer.getInteger("ilp.maxEvaluations", 60);
        boolean ilp = !"LAP".equals(System.getProperty("ilp.linker", "ILP"));
        Map<String, Double> totBase = new LinkedHashMap<>(), totBaseLimits = new LinkedHashMap<>(), totSeg = new LinkedHashMap<>(), totFinal = new LinkedHashMap<>();
        for (String dir : datasets.split(",")) {
            MasterDAO<?, ?> db = MasterDAOFactory.getDAO(Paths.get(dir));
            db.setConfigurationReadOnly(true);
            try {
                Experiment xp = db.getExperiment();
                String name = db.getDBName();
                int oc = xp.getStructureIdx("Spots");
                Selection sel = db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals(System.getProperty("ilp.selection", "curated_bacteria"))).findAny().orElseThrow(() -> new IllegalArgumentException("selection not found"));
                long t0 = System.currentTimeMillis();
                CuratedTracks curated = CuratedTracks.fromSelection(db, oc, sel);
                String excl = System.getProperty("ilp.excludeFrames", "");
                if (!excl.isEmpty()) {
                    Set<Integer> excluded = new HashSet<>();
                    for (String f : excl.split(",")) excluded.add(Integer.parseInt(f.trim()));
                    curated.excludeFrames(excluded::contains);
                    log(name, "excluded frames: " + excluded);
                }
                List<List<CuratedTracks.Track>> split = curated.split();
                List<CuratedTracks.Track> train = split.get(0), test = split.get(1);
                log(name, String.format("curated tracks: %d (train %d, test %d), curated objects: %d, loaded in %ds", curated.getTracks().size(), train.size(), test.size(), curated.getTracks().stream().mapToInt(CuratedTracks.Track::groundTruthObjects).sum(), (System.currentTimeMillis() - t0) / 1000));
                PluginParameter<ProcessingPipeline> configured = xp.getStructure(oc).getProcessingPipelineParameter();

                // baseline: configured pipeline
                ProcessingOptimizer baseline = new ProcessingOptimizer(configured, oc, test);
                ObjectiveScore base = baseline.evaluatePipeline(test);
                log(name, "test configured pipeline: " + base);
                add(totBase, base);
                // configured pipeline with the same linking limits as the optimized one
                PluginParameter<ProcessingPipeline> limits = configured.duplicate();
                setLimits(limits);
                ObjectiveScore baseLimits = new ProcessingOptimizer(limits, oc, test).evaluatePipeline(test);
                log(name, "test configured pipeline with linking limits: " + baseLimits);
                add(totBaseLimits, baseLimits);

                ProcessingOptimizer opt = new ProcessingOptimizer(configured, oc, train).setMaxEvaluations(maxEval).setLogger(s -> log(name, s));
                PluginParameter<ProcessingPipeline> pp = opt.getPipeline();
                // stage 1: segmentation, all segmented spots kept (quality post-filter removed, minimal quality 0)
                set(pp, "Min. Spot Quality", 0);
                // the quality post-filter is replaced by the minimal quality of the tracker
                PostFilterSequence pfs = (PostFilterSequence) findByName(pp, "Post-Filters");
                log(name, "removed post-filters: " + pfs.getChildCount());
                pfs.removeAll();
                log(name, "test segmentation (configured, min quality 0): " + new ProcessingOptimizer(pp, oc, test).evaluateSegmentation(test));
                // propagation threshold (sets the spot size): kept at the configured ratio of the seed threshold of the map it propagates on (Laplacian or Gaussian)
                ParameterSpec seedLap = spec(pp, "Seed Laplacian Threshold", 1, 6, false);
                ParameterSpec seed = spec(pp, "Seed Threshold", 0.5, 5, false);
                Parameter wsMap = findByName(pp, "Watershed Map");
                boolean laplacianMap = !(wsMap instanceof AbstractChoiceParameter) || "LAPLACIAN".equals(((AbstractChoiceParameter<?, ?>) wsMap).getSelectedItem());
                ParameterSpec propSource = laplacianMap ? seedLap : seed;
                double propRatio = ParameterSpec.find(pp, "Propagation Threshold").getDoubleValue() / propSource.resolve(pp).getDoubleValue();
                List<ParameterSpec> segSpecs = Arrays.asList(
                        ParameterSpec.of(pp, findByName(pp, "Quality Formula")),
                        seedLap,
                        seed,
                        ParameterSpec.of(pp, ParameterSpec.find(pp, "Propagation Threshold")).setRelativeTo(propSource, propRatio));
                log(name, "watershed map: " + wsMap);
                log(name, "segmentation parameters: " + segSpecs);
                long t1 = System.currentTimeMillis();
                opt.optimizeSegmentation(segSpecs);
                log(name, String.format("segmentation stage done in %ds", (System.currentTimeMillis() - t1) / 1000));
                log(name, "test segmentation (optimized): " + new ProcessingOptimizer(pp, oc, test).evaluateSegmentation(test));

                // stage 2: linking
                PluginParameter<Linker> linkerParam = (PluginParameter<Linker>) findByName(pp, "Linking Algorithm");
                if (ilp) {
                    ILPLinker l = new ILPLinker();
                    linkerParam.setPlugin(l);
                }
                setLimits(pp);
                set(pp, "Min. Spot Quality", 1);
                ObjectiveScore segOnly = new ProcessingOptimizer(pp, oc, test).evaluatePipeline(test);
                log(name, "test optimized segmentation, initial linking: " + segOnly);
                add(totSeg, segOnly);
                ParameterSpec minQ = spec(pp, "Min. Spot Quality", 0, 3, false);
                List<ParameterSpec> linkSpecs = new ArrayList<>();
                linkSpecs.add(minQ);
                if (ilp) {
                    linkSpecs.add(spec(pp, "Track Start Cost", 0.02, 5, true));
                    linkSpecs.add(spec(pp, "Track End Cost", 0.02, 5, true));
                    linkSpecs.add(spec(pp, "Gap Cost", 0.005, 2, true));
                    linkSpecs.add(spec(pp, "Selection Reward", 0.1, 10, true));
                    linkSpecs.add(spec(pp, "Quality Weight", 0.001, 100, true));
                } else {
                    linkSpecs.add(spec(pp, "Spot Quality Threshold", 1, 10, false));
                }
                opt.setResegment(Collections.singleton(minQ));
                long t2 = System.currentTimeMillis();
                opt.optimizeLinking(linkSpecs);
                log(name, String.format("linking stage done in %ds", (System.currentTimeMillis() - t2) / 1000));
                ObjectiveScore fin = new ProcessingOptimizer(pp, oc, test).evaluatePipeline(test);
                log(name, "test optimized pipeline: " + fin);
                add(totFinal, fin);
                log(name, "optimized parameters: " + segSpecs.stream().map(s -> s.getName() + "=" + s.get(pp)).reduce((a, b) -> a + ", " + b).orElse("") + " | " + linkSpecs.stream().map(s -> s.getName() + "=" + s.resolve(pp).getDoubleValue()).reduce((a, b) -> a + ", " + b).orElse(""));
            } finally {
                db.unlockConfiguration();
                db.clearCache(false, false, true);
            }
        }
        log("ALL", "test configured pipeline: " + total(totBase));
        log("ALL", "test configured pipeline with linking limits: " + total(totBaseLimits));
        log("ALL", "test optimized segmentation, initial linking: " + total(totSeg));
        log("ALL", "test optimized pipeline: " + total(totFinal));
    }

    static void setLimits(PluginParameter<ProcessingPipeline> pp) {
        for (String[] o : new String[][]{{"Maximum Linking Distance (FTF)", "ilp.maxDist", "0.7"}, {"Maximum Linking Distance", "ilp.maxDistGC", "1.1"}, {"Maximum Frame Gap", "ilp.maxGap", "3"}}) set(pp, o[0], Double.parseDouble(System.getProperty(o[1], o[2])));
    }

    static void add(Map<String, Double> total, ObjectiveScore s) {
        s.metrics.forEach((k, v) -> {
            if (!k.equals("TRA")) total.merge(k, v, Double::sum);
        });
    }

    static String total(Map<String, Double> t) {
        double aogm = t.getOrDefault("AOGM", 0.), aogm0 = t.getOrDefault("AOGM0", 0.);
        return String.format("TRA=%.4f ", aogm0 == 0 ? Double.NaN : 1 - Math.min(aogm, aogm0) / aogm0) + t;
    }
}
