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
 * Run with -Dilp.datasets=DIR1,DIR2 [-Dilp.selection=curated_bacteria] [-Dilp.maxEvaluations=60] [-Dilp.excludeFrames=0,1] [-Dilp.linkers=LAP,ILP] [-Dilp.segmentation.DBNAME=Quality Formula=GL;Seed Laplacian Threshold=1.16 (skips the segmentation stage)] [-Dilp.maxDist=0.7 -Dilp.maxDistGC=1.1 -Dilp.maxGap=3]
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

    static AbstractChoiceParameter<?, ?> findChoice(Parameter root, String name) {
        if (root instanceof AbstractChoiceParameter && root.getName().equals(name)) return (AbstractChoiceParameter<?, ?>) root;
        if (root instanceof ConditionalParameterAbstract && ((ConditionalParameterAbstract<?, ?>) root).getActionableParameter() instanceof AbstractChoiceParameter && root.getName().equals(name)) return (AbstractChoiceParameter<?, ?>) ((ConditionalParameterAbstract<?, ?>) root).getActionableParameter();
        if (root instanceof ContainerParameter) {
            for (Object c : ((ContainerParameter<?, ?>) root).getChildren()) {
                AbstractChoiceParameter<?, ?> r = findChoice((Parameter) c, name);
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
        List<String> linkers = Arrays.asList(System.getProperty("ilp.linkers", "LAP,ILP").split(","));
        Map<String, Double> totBase = new LinkedHashMap<>(), totBaseLimits = new LinkedHashMap<>();
        Map<String, Map<String, Double>> totSeg = new LinkedHashMap<>(), totFinal = new LinkedHashMap<>();
        for (String l : linkers) {
            totSeg.put(l, new LinkedHashMap<>());
            totFinal.put(l, new LinkedHashMap<>());
        }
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
                String fixedSeg = System.getProperty("ilp.segmentation." + name);
                if (fixedSeg != null) { // segmentation stage skipped: given values (name=value;...)
                    for (String kv : fixedSeg.split(";")) {
                        String[] e = kv.split("=");
                        Parameter p = findByName(pp, e[0].trim());
                        if (p instanceof AbstractChoiceParameter) ((AbstractChoiceParameter<?, ?>) p).setSelectedItem(e[1].trim());
                        else ((NumberParameter<?>) p).setValue(Double.parseDouble(e[1].trim()));
                    }
                    segSpecs.forEach(sp -> sp.applyDerived(pp));
                    log(name, "segmentation stage skipped, fixed values: " + segSpecs.stream().map(sp -> String.valueOf(sp.get(pp))).reduce((a, b) -> a + ", " + b).orElse(""));
                } else {
                    long t1 = System.currentTimeMillis();
                    opt.optimizeSegmentation(segSpecs);
                    log(name, String.format("segmentation stage done in %ds", (System.currentTimeMillis() - t1) / 1000));
                }
                log(name, "test segmentation (optimized): " + new ProcessingOptimizer(pp, oc, test).evaluateSegmentation(test));

                // stage 2: linking, for each linker on the same segmentation, same budget and same linking limits
                for (String linkerName : linkers) {
                    // ILP: all costs optimized; ILPQ: quality threshold optimized (start / end costs and selection reward fixed: the threshold is the quality above which an isolated object is kept), ILPQH: ILPQ + at least one high-quality object per track
                    // calibrated object rewards: quality calibrated on the training candidates (logistic regression), missed / false object cost ratio of the objective, only the reward weight is optimized. ILPL: LOG_ODDS; ILPE: PROBABILITY (expected error); suffix H: at least one high-quality object per track
                    boolean ilp = linkerName.startsWith("ILP"), ilpQ = linkerName.startsWith("ILPQ"), ilpP = linkerName.startsWith("ILPL") || linkerName.startsWith("ILPE"), ilpHQ = ilp && linkerName.endsWith("H");
                    ProcessingOptimizer optL = new ProcessingOptimizer(pp, oc, train).setMaxEvaluations(maxEval).setLogger(m -> log(name + " " + linkerName, m));
                    PluginParameter<ProcessingPipeline> ppL = optL.getPipeline();
                    PluginParameter<Linker> linkerParam = (PluginParameter<Linker>) findByName(ppL, "Linking Algorithm");
                    NumberParameter<?> lapQT = ParameterSpec.find(ppL, "Spot Quality Threshold");
                    double configuredQT = lapQT == null ? 2 : lapQT.getDoubleValue();
                    if (ilp) linkerParam.setPlugin(new ILPLinker());
                    log(name, linkerName + " linker: " + linkerParam.getPluginName());
                    setLimits(ppL);
                    set(ppL, "Min. Spot Quality", 1);
                    if (ilpQ) {
                        set(ppL, "Quality Threshold", configuredQT);
                        log(name, linkerName + " initial quality threshold (configured LAP): " + configuredQT);
                    }
                    if (ilpP) {
                        ((AbstractChoiceParameter<?, ?>) findChoice(ppL, "Object Reward")).setSelectedItem(linkerName.startsWith("ILPL") ? "LOG_ODDS" : "PROBABILITY");
                        bacmman.processing.optimization.QualityCalibration cal = optL.calibrateQuality(((bacmman.plugins.plugins.optimization.AOGMObjective) optL.getTrackingObjective()).getMatcher());
                        log(name, linkerName + " " + cal);
                    }
                    if (ilpHQ) {
                        set(ppL, "Min. High-Quality Objects", 1);
                        findChoice(ppL, "Method").setSelectedItem("COLUMN_GENERATION");
                    }
                    ObjectiveScore segOnly = new ProcessingOptimizer(ppL, oc, test).evaluatePipeline(test);
                    log(name, linkerName + " test optimized segmentation, initial linking: " + segOnly);
                    add(totSeg.get(linkerName), segOnly);
                    ParameterSpec minQ = spec(ppL, "Min. Spot Quality", 0, 3, false);
                    List<ParameterSpec> linkSpecs = new ArrayList<>();
                    linkSpecs.add(minQ);
                    linkSpecs.add(spec(ppL, "Gap Distance Penalty", 0.01, 4, true)); // tracker distance, used by both linkers
                    if (ilpP) {
                        linkSpecs.add(spec(ppL, "Object Reward Weight", 0.05, 20, true));
                        linkSpecs.add(spec(ppL, "Gap Cost", 0.005, 2, true));
                        if (linkerName.endsWith("S")) { // track start cost optimized, end cost equal to it
                            ParameterSpec start = spec(ppL, "Track Start Cost", 0.05, 5, true);
                            linkSpecs.add(start);
                            linkSpecs.add(ParameterSpec.of(ppL, ParameterSpec.find(ppL, "Track End Cost")).setRelativeTo(start, 1));
                        }
                    } else if (ilpQ) {
                        linkSpecs.add(spec(ppL, "Quality Threshold", 0.5, 10, false));
                        linkSpecs.add(spec(ppL, "Quality Weight", 0.01, 10, true));
                        linkSpecs.add(spec(ppL, "Gap Cost", 0.005, 2, true));
                    } else if (ilp) {
                        linkSpecs.add(spec(ppL, "Track Start Cost", 0.02, 5, true));
                        linkSpecs.add(spec(ppL, "Track End Cost", 0.02, 5, true));
                        linkSpecs.add(spec(ppL, "Gap Cost", 0.005, 2, true));
                        linkSpecs.add(spec(ppL, "Selection Reward", 0.1, 10, true));
                        linkSpecs.add(spec(ppL, "Quality Weight", 0.001, 100, true));
                    } else {
                        linkSpecs.add(spec(ppL, "Spot Quality Threshold", 1, 10, false));
                    }
                    optL.setResegment(Collections.singleton(minQ));
                    long t2 = System.currentTimeMillis();
                    optL.optimizeLinking(linkSpecs);
                    log(name, String.format("%s linking stage done in %ds", linkerName, (System.currentTimeMillis() - t2) / 1000));
                    ObjectiveScore fin = new ProcessingOptimizer(ppL, oc, test).evaluatePipeline(test);
                    log(name, linkerName + " test optimized pipeline: " + fin);
                    add(totFinal.get(linkerName), fin);
                    log(name, linkerName + " optimized parameters: " + segSpecs.stream().map(sp -> String.valueOf(sp.get(ppL))).reduce((a, b) -> a + ", " + b).orElse("") + " | " + linkSpecs.stream().map(sp -> sp.getName() + "=" + sp.resolve(ppL).getDoubleValue()).reduce((a, b) -> a + ", " + b).orElse(""));
                }
            } finally {
                db.unlockConfiguration();
                db.clearCache(false, false, true);
            }
        }
        log("ALL", "test configured pipeline: " + total(totBase));
        log("ALL", "test configured pipeline with linking limits: " + total(totBaseLimits));
        for (String l : linkers) {
            log("ALL", l + " test optimized segmentation, initial linking: " + total(totSeg.get(l)));
            log("ALL", l + " test optimized pipeline: " + total(totFinal.get(l)));
        }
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
