package bacmman.processing.linking.ilp;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.parameters.*;
import bacmman.core.Core;
import bacmman.data_structure.Selection;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.data_structure.MasterDAOFactory;
import bacmman.plugins.Linker;
import bacmman.plugins.ProcessingPipeline;
import bacmman.plugins.TrackingObjective;
import bacmman.plugins.plugins.linkers.ILPLinker;
import bacmman.plugins.plugins.optimization.SegmentationAndTrackingMetricsObjective;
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
 * Run with -Dilp.datasets=DIR1,DIR2 [-Dilp.selection=curated_bacteria (*: whole dataset)] [-Dilp.maxEvaluations=60] [-Dilp.excludeFrames=0,1] [-Dilp.linkers=LAP,ILP] [-Dilp.segmentation.DBNAME=Quality Formula=GL;Seed Laplacian Threshold=1.16 (skips the segmentation stage)] [-Dilp.maxDist=0.7 -Dilp.maxDistGC=1.1 -Dilp.maxGap=3]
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
                String selName = System.getProperty("ilp.selection", "curated_bacteria");
                long t0 = System.currentTimeMillis();
                CuratedTracks curated = "*".equals(selName) ? CuratedTracks.fromPositions(db, oc, Arrays.asList(xp.getPositionsAsString())) // whole dataset curated
                        : CuratedTracks.fromSelection(db, oc, db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals(selName)).findAny().orElseThrow(() -> new IllegalArgumentException("selection not found")));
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
                if (!Boolean.getBoolean("ilp.skipBaseline")) {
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
                }

                ProcessingOptimizer opt = new ProcessingOptimizer(configured, oc, train).setMaxEvaluations(maxEval).setLogger(s -> log(name, s));
                PluginParameter<ProcessingPipeline> pp = opt.getPipeline();
                // stage 1: segmentation, all segmented spots kept (quality post-filter removed, minimal quality 0)
                set(pp, "Min. Spot Quality", 0);
                // the quality post-filter is replaced by the minimal quality of the tracker
                PostFilterSequence pfs = (PostFilterSequence) findByName(pp, "Post-Filters");
                log(name, "removed post-filters: " + pfs.getChildCount());
                pfs.removeAll();
                log(name, "test segmentation (configured, min quality 0): " + new ProcessingOptimizer(pp, oc, test).evaluateSegmentation(test));
                List<ParameterSpec> segSpecs = Collections.emptyList();
                if (ParameterSpec.find(pp, "Seed Laplacian Threshold") == null) { // other spot segmenter: configured segmentation
                    log(name, "segmentation stage skipped: segmenter without seed thresholds, configured segmentation");
                } else {
                    // propagation threshold (sets the spot size): kept at the configured ratio of the seed threshold of the map it propagates on (Laplacian or Gaussian)
                    ParameterSpec seedLap = spec(pp, "Seed Laplacian Threshold", 1, 6, false);
                    ParameterSpec seed = spec(pp, "Seed Threshold", 0.5, 5, false);
                    Parameter wsMap = findByName(pp, "Watershed Map");
                    boolean laplacianMap = !(wsMap instanceof AbstractChoiceParameter) || "LAPLACIAN".equals(((AbstractChoiceParameter<?, ?>) wsMap).getSelectedItem());
                    ParameterSpec propSource = laplacianMap ? seedLap : seed;
                    double propRatio = ParameterSpec.find(pp, "Propagation Threshold").getDoubleValue() / propSource.resolve(pp).getDoubleValue();
                    segSpecs = Arrays.asList(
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
                }
                log(name, "test segmentation (optimized): " + new ProcessingOptimizer(pp, oc, test).evaluateSegmentation(test));

                // stage 2: linking, for each linker on the same segmentation, same budget and same linking limits
                for (String linkerName : linkers) {
                    // ILP: all costs optimized; ILPQ: quality threshold optimized (start / end costs and selection reward fixed: the threshold is the quality above which an isolated object is kept), ILPQH: ILPQ + at least one high-quality object per track
                    // calibrated object rewards: quality calibrated on the training candidates (logistic regression), missed / false object cost ratio of the objective, only the reward weight is optimized. ILPL: LOG_ODDS; ILPE: PROBABILITY (expected error); suffix H: at least one high-quality object per track
                    boolean ilp = linkerName.startsWith("ILP"), ilpQ = linkerName.startsWith("ILPQ"), ilpP = linkerName.startsWith("ILPL") || linkerName.startsWith("ILPE"), ilpHQ = ilp && linkerName.substring(3).contains("H");
                    referenceCandidates = Collections.singletonMap(spec(pp, "Min. Spot Quality", 0, 3, false), 0.);
                    ProcessingOptimizer optL = new ProcessingOptimizer(pp, oc, train).setMaxEvaluations(maxEval).setLogger(m -> log(name + " " + linkerName, m)).setReferenceCandidates(referenceCandidates);
                    if (linkerName.length() > 3 && linkerName.substring(3).contains("R")) { // R: linking stage optimized on the tracking step alone (reference: curated spots detected by the segmentation, links bridged across missed spots)
                        bacmman.plugins.plugins.optimization.AOGMObjective obj = (bacmman.plugins.plugins.optimization.AOGMObjective) optL.getTrackingObjective();
                        obj.setReference(bacmman.plugins.plugins.optimization.AOGMObjective.REFERENCE.DETECTED, Integer.parseInt(System.getProperty("ilp.maxGap", "3")));
                        optL.setTrackingObjective(obj);
                    }
                    PluginParameter<ProcessingPipeline> ppL = optL.getPipeline();
                    PluginParameter<Linker> linkerParam = (PluginParameter<Linker>) findByName(ppL, "Linking Algorithm");
                    NumberParameter<?> lapQT = ParameterSpec.find(ppL, "Spot Quality Threshold");
                    double configuredQT = lapQT == null ? 2 : lapQT.getDoubleValue();
                    if (ilp) linkerParam.setPlugin(new ILPLinker());
                    log(name, linkerName + " linker: " + linkerParam.getPluginName());
                    setLimits(ppL);
                    set(ppL, "Min. Spot Quality", 1);
                    ParameterSpec minQ = spec(ppL, "Min. Spot Quality", 0, 3, false);
                    // secondary spots (below the minimal quality): Y: gap filling only, A: continuation (gap filling or track extension, with a continuation bonus of low-quality spots), B: post-step (gaps filled and tracks extended after the optimization)
                    String secFlags = linkerName.length() > 4 ? linkerName.substring(4) : "";
                    String secMode = !ilp ? null : secFlags.contains("Y") ? "GAP_FILL" : secFlags.contains("A") ? "CONTINUATION" : secFlags.contains("B") ? "POST_STEP" : null;
                    ParameterSpec secRatio = null;
                    if (secMode != null) { // secondary spots: number relative to the spots above the minimal quality (M: relative to the low-quality spots above the minimal quality)
                        Parameter secP = findByName(ppL, "Secondary Spots");
                        ((BooleanParameter) (secP instanceof ConditionalParameterAbstract ? ((ConditionalParameterAbstract<?, ?>) secP).getActionableParameter() : secP)).setSelected(true);
                        set(ppL, "Secondary Spot Ratio", Double.parseDouble(System.getProperty("ilp.secondaryRatio", "0.25")));
                        findChoice(ppL, "Ratio Reference").setSelectedItem(secFlags.contains("M") ? "MEDIUM" : "ALL");
                        findChoice(ppL, "Secondary Objects").setSelectedItem(secMode);
                        if (secMode.equals("CONTINUATION")) set(ppL, "Continuation Bonus", 0);
                        if (secMode.equals("POST_STEP")) set(ppL, "Max. Extension", Integer.parseInt(System.getProperty("ilp.maxExtension", "3")));
                        secRatio = spec(ppL, "Secondary Spot Ratio", 0, 2, false);
                        log(name, linkerName + " secondary spots: " + secMode + ", ratio reference: " + (secFlags.contains("M") ? "MEDIUM" : "ALL"));
                    }
                    if (secRatio != null && secFlags.contains("W")) { // W: wider pool of secondary spots: seed thresholds lowered (the seed thresholds are a floor of the quality, e.g. quality formula L: quality = laplacian at the seed), minimal quality at least the former floor so that the other spots are unchanged
                        double f = Double.parseDouble(System.getProperty("ilp.secondarySeedFactor", "0.7"));
                        double floor = optL.candidateSamples(train).stream().flatMap(sm -> sm.result.values().stream()).flatMap(List::stream).mapToDouble(o -> o.getRegion().getQuality()).filter(Double::isFinite).min().orElse(Double.NEGATIVE_INFINITY);
                        if (floor < minQ.resolve(ppL).getDoubleValue()) { // the seed thresholds are not a floor of the minimal quality: spots below the minimal quality already exist, the segmentation is unchanged (lowering the seeds would multiply the candidates)
                            log(name, String.format("%s secondary seed thresholds unchanged: quality floor %.3f below the minimal quality %.3f", linkerName, floor, minQ.resolve(ppL).getDoubleValue()));
                            f = 1;
                        }
                        if (f != 1) for (String n : new String[]{"Seed Laplacian Threshold", "Seed Threshold"}) {
                            NumberParameter<?> np = ParameterSpec.find(ppL, n);
                            if (np != null) np.setValue(np.getDoubleValue() * f);
                        }
                        if (floor > minQ.resolve(ppL).getDoubleValue()) set(ppL, "Min. Spot Quality", floor);
                        optL.setQualityFilter(); // clears the cached candidates (segmented again with the lowered seed thresholds)
                        log(name, String.format("%s secondary seed thresholds x%.2f: %s, %s; quality floor of the former segmentation: %.3f, initial minimal quality: %.3f", linkerName, f, ParameterSpec.find(ppL, "Seed Laplacian Threshold"), ParameterSpec.find(ppL, "Seed Threshold"), floor, minQ.resolve(ppL).getDoubleValue()));
                    }
                    if (secRatio == null) optL.setQualityFilter(minQ); // minimal quality applied to candidates segmented once (no segmentation in the linking stage)
                    // with secondary spots, the segmentation keeps all spots: the minimal quality and the secondary spots are applied before linking (no segmentation in the linking stage either)
                    if (ilpQ) {
                        set(ppL, "Quality Threshold", configuredQT);
                        log(name, linkerName + " initial quality threshold (configured LAP): " + configuredQT);
                    }
                    if (ilpP) {
                        ((AbstractChoiceParameter<?, ?>) findChoice(ppL, "Object Reward")).setSelectedItem(linkerName.startsWith("ILPL") ? "LOG_ODDS" : "PROBABILITY");
                        bacmman.processing.optimization.QualityCalibration cal = optL.calibrateQuality(((bacmman.plugins.plugins.optimization.AOGMObjective) optL.getTrackingObjective()).getMatcher());
                        log(name, linkerName + " " + cal);
                        if (cal == null) throw new IllegalStateException("quality calibration failed");
                        if (linkerName.substring(4).contains("C")) set(ppL, "Context Bonus", 2.5);
                    }
                    double[] lengthInit = null; // mean, sd of the expected track length
                    if (ilp && linkerName.length() > 4 && linkerName.substring(4).contains("T")) { // T: expected track length (gaussian, mean = modal length of curated interior tracks of the training half, sd of these tracks; with L: log-normal of same mode), weight relative to start + end costs (≥ 1: a track of twice the mode is split); borders: F: first / last frames, N: none (symmetric), default: tracker (bacterium without previous / next, or first / last frame)
                        LengthStats curatedStats = curatedLengthStats(train, oc, xp.getStructureIdx("Bacteria"));
                        log(name, linkerName + " curated track lengths (training half): " + curatedStats);
                        List<Integer> lengths = curatedStats.interiorNatural;
                        double mode = mode(lengths, 1), mean = lengths.stream().mapToInt(i -> i).average().orElse(mode);
                        double sd = Math.sqrt(lengths.stream().mapToDouble(l -> (l - mean) * (l - mean)).sum() / Math.max(1, lengths.size() - 1));
                        double cv = sd / mean;
                        boolean logNormal = linkerName.substring(4).contains("L"), splitGaussian = linkerName.substring(4).contains("G"); // G: split gaussian (short / long sides tuned independently)
                        double lnMean = mode * Math.pow(1 + cv * cv, 1.5); // mean of the log-normal distribution of coefficient of variation cv whose mode is the observed mode
                        lengthInit = logNormal ? new double[]{lnMean, cv * lnMean} : new double[]{mode, sd};
                        log(name, String.format("%s curated interior tracks (training half): %d, length mode: %.1f mean: %.1f sd: %.1f (cv %.2f) histogram: %s -> %s mean %.1f sd %.1f", linkerName, lengths.size(), mode, mean, sd, cv, histogram(lengths), logNormal ? "log-normal" : "gaussian", lengthInit[0], lengthInit[1]));
                        findChoice(ppL, "Expected Track Length").setSelectedItem(logNormal ? "LOG_NORMAL" : splitGaussian ? "SPLIT_GAUSSIAN" : "GAUSSIAN");
                        set(ppL, "Mean Length", lengthInit[0]);
                        set(ppL, "Standard Deviation", lengthInit[1]);
                        if (splitGaussian) set(ppL, "Short-Side Standard Deviation", lengthInit[1]);
                        ((BooleanParameter) findByName(ppL, "Weight Relative to Start / End Costs")).setSelected(true);
                        ParameterSpec.find((Parameter) findByName(ppL, "Track Length"), "Weight").setValue(1.5);
                        String flags = linkerName.substring(4);
                        findChoice(ppL, "Length Borders").setSelectedItem(flags.contains("F") ? "FRAMES" : flags.contains("N") ? "NONE" : "TRACKER");
                    }
                    if (ilpHQ) {
                        set(ppL, "Min. High-Quality Objects", 1);
                        findChoice(ppL, "Method").setSelectedItem("COLUMN_GENERATION");
                    }
                    ObjectiveScore segOnly = evaluateWithMetrics(ppL, oc, test);
                    log(name, linkerName + " test optimized segmentation, initial linking: " + segOnly);
                    add(totSeg.get(linkerName), segOnly);
                    List<ParameterSpec> linkSpecs = new ArrayList<>();
                    linkSpecs.add(minQ);
                    linkSpecs.add(spec(ppL, "Gap Distance Penalty", 0.01, 4, true)); // tracker distance, used by both linkers
                    if (ilpP) {
                        linkSpecs.add(spec(ppL, "Object Reward Weight", 0.05, 20, true));
                        linkSpecs.add(spec(ppL, "Gap Cost", 0.005, 2, true));
                        String flags = linkerName.substring(4); // C: context bonus, S: start / end costs
                        if (flags.contains("C")) {
                            linkSpecs.add(spec(ppL, "Context Bonus", 0, 6, false));
                        }
                        if (flags.contains("S")) { // track start cost optimized, end cost equal to it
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
                    if (lengthInit != null) { // mean optimized from the curated mode, sd proportional to the mean (constant coefficient of variation), weight
                        if (findChoice(ppL, "Expected Track Length").getSelectedItem().equals("SPLIT_GAUSSIAN")) { // most likely length near the curated mode, the two sides independent
                            linkSpecs.add(spec(ppL, "Mean Length", Math.max(1, lengthInit[0] * 0.8), lengthInit[0] * 1.5, true));
                            linkSpecs.add(spec(ppL, "Standard Deviation", Math.max(0.5, lengthInit[0] / 8), lengthInit[0], true));
                            linkSpecs.add(spec(ppL, "Short-Side Standard Deviation", Math.max(0.5, lengthInit[0] / 8), lengthInit[0] * 4, true));
                        } else {
                            ParameterSpec meanL = spec(ppL, "Mean Length", Math.max(1, lengthInit[0] / 2), lengthInit[0] * 2, true);
                            linkSpecs.add(meanL);
                            linkSpecs.add(ParameterSpec.of(ppL, ParameterSpec.find(ppL, "Standard Deviation")).setRelativeTo(meanL, lengthInit[1] / lengthInit[0]));
                        }
                        NumberParameter<?> w = ParameterSpec.find((Parameter) findByName(ppL, "Track Length"), "Weight");
                        linkSpecs.add(ParameterSpec.of(ppL, w).setRange(1, 10).setLogScale(true)); // relative to start + end costs: ≥ 1 so that long tracks are split
                    }
                    if (secRatio != null) {
                        linkSpecs.add(secRatio);
                        if ("CONTINUATION".equals(secMode)) linkSpecs.add(spec(ppL, "Continuation Bonus", 0, 3, false));
                    }
                    if (linkerName.length() > 4 && linkerName.substring(4).contains("D")) { // D: maximal linking distances optimized
                        linkSpecs.add(spec(ppL, "Maximum Linking Distance (FTF)", 0.3, 2, true));
                        linkSpecs.add(spec(ppL, "Maximum Linking Distance", 0.4, 3, true));
                    }
                    String fixedLink = System.getProperty("ilp.linking." + name + "." + linkerName);
                    if (fixedLink != null) { // linking stage skipped: given values (name=value;...) of the linking parameters (derived ones included)
                        for (String kv : fixedLink.split(";")) {
                            String[] e = kv.split("=");
                            ParameterSpec sp = linkSpecs.stream().filter(x -> x.getName().equals(e[0].trim())).findAny().orElseThrow(() -> new IllegalArgumentException("linking parameter not found: " + e[0]));
                            sp.resolve(ppL).setValue(Double.parseDouble(e[1].trim()));
                        }
                        log(name, linkerName + " linking stage skipped, fixed values: " + fixedLink);
                    } else {
                        long t2 = System.currentTimeMillis();
                        optL.optimizeLinking(linkSpecs);
                        log(name, String.format("%s linking stage done in %ds", linkerName, (System.currentTimeMillis() - t2) / 1000));
                    }
                    LengthStats[] lengths = new LengthStats[]{new LengthStats(), new LengthStats()};
                    long tEval = System.currentTimeMillis();
                    ObjectiveScore fin = evaluateWithMetrics(ppL, oc, test, lengths, xp.getStructureIdx("Bacteria"));
                    log(name, String.format("%s test evaluation (segmentation + tracking + metrics) done in %ds", linkerName, (System.currentTimeMillis() - tEval) / 1000));
                    log(name, linkerName + " test track lengths, curated: " + lengths[0]);
                    log(name, linkerName + " test track lengths, result: " + lengths[1]);
                    log(name, linkerName + " test optimized pipeline: " + fin);
                    if (Boolean.getBoolean("ilp.missedDiag")) missedSpotDiagnostic(ppL, oc, test, name + " " + linkerName);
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

    /**
     * @return lengths (frames, gaps included) of the curated interior tracks of {@param tracks} used to estimate the expected track length: tracks (chains of objects without split or merge) that are not at a border (first / last curated frame, bacterium without previous / next bacterium, divisions included),
     * that start without previous object and end without next object: tracks partly out of the curated scope (previous or next object outside the scope, e.g. in a bacterium not selected) and tracks that start or end at a split / merge are excluded. See {@link LengthStats}
     */
    static List<Integer> curatedInteriorTrackLengths(List<CuratedTracks.Track> tracks, int oc, int bacteriaIdx) {
        LengthStats st = curatedLengthStats(tracks, oc, bacteriaIdx);
        return st.interiorNatural;
    }

    static LengthStats curatedLengthStats(List<CuratedTracks.Track> tracks, int oc, int bacteriaIdx) {
        LengthStats st = new LengthStats();
        for (CuratedTracks.Track t : tracks) st.add(t.sample(oc).groundTruth, bacteriaIdx);
        return st;
    }

    /** @return the object of class {@param bacteriaIdx} of the parent of {@param o} that {@param o} overlaps most, null if none */
    static bacmman.data_structure.SegmentedObject bacterium(bacmman.data_structure.SegmentedObject o, int bacteriaIdx) {
        if (o.getParent() == null) return null;
        java.util.stream.Stream<bacmman.data_structure.SegmentedObject> cands = o.getParent().getChildren(bacteriaIdx);
        if (cands == null) return null;
        bacmman.data_structure.SegmentedObject best = null;
        double bestOverlap = 0;
        for (bacmman.data_structure.SegmentedObject c : (Iterable<bacmman.data_structure.SegmentedObject>) cands::iterator) {
            double ov = o.getRegion().getOverlapArea(c.getRegion(), null, null);
            if (ov > bestOverlap) {
                bestOverlap = ov;
                best = c;
            }
        }
        return best;
    }

    /** @return mode of {@param values} after a moving average of radius {@param smoothRadius} of the histogram */
    static double mode(List<Integer> values, int smoothRadius) {
        if (values.isEmpty()) return Double.NaN;
        int max = Collections.max(values);
        double[] h = new double[max + 1];
        for (int v : values) ++h[v];
        int best = 1;
        double bestV = -1;
        for (int l = 1; l <= max; ++l) {
            double v = 0;
            for (int d = -smoothRadius; d <= smoothRadius; ++d) if (l + d >= 1 && l + d <= max) v += h[l + d];
            if (v > bestV) {
                bestV = v;
                best = l;
            }
        }
        return best;
    }

    static String histogram(List<Integer> values) {
        TreeMap<Integer, Integer> h = new TreeMap<>();
        for (int v : values) h.merge(v, 1, Integer::sum);
        return h.toString();
    }

    static void setLimits(PluginParameter<ProcessingPipeline> pp) {
        for (String[] o : new String[][]{{"Maximum Linking Distance (FTF)", "ilp.maxDist", "0.7"}, {"Maximum Linking Distance", "ilp.maxDistGC", "1.1"}, {"Maximum Frame Gap", "ilp.maxGap", "3"}}) set(pp, o[0], Double.parseDouble(System.getProperty(o[1], o[2])));
    }

    /**
     * Evaluates the pipeline on {@param tracks} with the tracking objective of the optimizer (AOGM), plus the metrics of {@link SegmentationAndTrackingMetricsObjective} (prefix STM_)
     */
    static ObjectiveScore evaluateWithMetrics(PluginParameter<ProcessingPipeline> pp, int oc, List<CuratedTracks.Track> tracks) {
        return evaluateWithMetrics(pp, oc, tracks, null);
    }

    /**
     * Track-length statistics of the tracks of a sample (curated or result), a track being a chain of objects without split or merge (gaps included).
     * Interior tracks: neither at the first / last frame of the sample nor in a bacterium without previous / next bacterium (divisions included). Ends of interior tracks are classified:
     * end (no next object at all), split / merge (track ends at an event), out of scope (the next object exists but is outside the curated scope, e.g. in a bacterium not selected: censored). Same for starts.
     */
    static class LengthStats {
        final List<Integer> all = new ArrayList<>(), interior = new ArrayList<>(), interiorNatural = new ArrayList<>(), withGap = new ArrayList<>();
        final Map<String, Integer> startKind = new TreeMap<>(), endKind = new TreeMap<>();
        int edge;

        void add(Map<Integer, List<bacmman.data_structure.SegmentedObject>> objects, int bacteriaIdx) {
            if (objects.isEmpty()) return;
            Set<bacmman.data_structure.SegmentedObject> in = objects.values().stream().flatMap(Collection::stream).collect(java.util.stream.Collectors.toSet());
            int minF = Collections.min(objects.keySet()), maxF = Collections.max(objects.keySet());
            java.util.function.Function<bacmman.data_structure.SegmentedObject, List<bacmman.data_structure.SegmentedObject>> next = o -> bacmman.data_structure.SegmentedObjectEditor.getNext(o).collect(java.util.stream.Collectors.toList());
            java.util.function.Function<bacmman.data_structure.SegmentedObject, List<bacmman.data_structure.SegmentedObject>> prev = o -> bacmman.data_structure.SegmentedObjectEditor.getPrevious(o).collect(java.util.stream.Collectors.toList());
            java.util.function.Function<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject> cont = o -> { // continuation in the same track (in scope, no split / merge)
                List<bacmman.data_structure.SegmentedObject> n = next.apply(o);
                if (n.size() != 1 || !in.contains(n.get(0))) return null;
                return prev.apply(n.get(0)).size() == 1 ? n.get(0) : null;
            };
            Set<bacmman.data_structure.SegmentedObject> hasPrevCont = new HashSet<>();
            for (bacmman.data_structure.SegmentedObject o : in) {
                bacmman.data_structure.SegmentedObject n = cont.apply(o);
                if (n != null) hasPrevCont.add(n);
            }
            for (bacmman.data_structure.SegmentedObject first : in) {
                if (hasPrevCont.contains(first)) continue;
                bacmman.data_structure.SegmentedObject last = first;
                boolean gap = false;
                for (bacmman.data_structure.SegmentedObject n = cont.apply(last); n != null; n = cont.apply(last)) {
                    if (n.getFrame() > last.getFrame() + 1) gap = true;
                    last = n;
                }
                int length = last.getFrame() - first.getFrame() + 1;
                all.add(length);
                bacmman.data_structure.SegmentedObject bFirst = bacterium(first, bacteriaIdx), bLast = bacterium(last, bacteriaIdx);
                boolean isEdge = first.getFrame() <= minF || last.getFrame() >= maxF || bFirst == null || !bacmman.data_structure.SegmentedObjectEditor.getPrevious(bFirst).findAny().isPresent() || bLast == null || !bacmman.data_structure.SegmentedObjectEditor.getNext(bLast).findAny().isPresent();
                if (isEdge) {
                    ++edge;
                    continue;
                }
                interior.add(length);
                if (gap) withGap.add(length);
                List<bacmman.data_structure.SegmentedObject> p = prev.apply(first), n = next.apply(last);
                String sk = p.isEmpty() ? "start" : p.stream().noneMatch(in::contains) ? "outOfScope" : p.size() > 1 ? "merge" : "split";
                String ek = n.isEmpty() ? "end" : n.stream().noneMatch(in::contains) ? "outOfScope" : n.size() > 1 ? "split" : "merge";
                startKind.merge(sk, 1, Integer::sum);
                endKind.merge(ek, 1, Integer::sum);
                if (sk.equals("start") && ek.equals("end")) interiorNatural.add(length);
            }
        }

        /** for result tracks: number of distinct curated tracks spanned (objects matched to curated objects), by length class */
        final Map<String, int[]> spanned = new TreeMap<>(); // length class -> {tracks, spanning ≥ 2 curated tracks, with unmatched objects, sum of curated tracks spanned}

        /**
         * Composition of the result tracks: curated tracks spanned by each result track (chain), by length class relative to {@param mode}
         */
        void addComposition(bacmman.processing.optimization.CuratedSample s, bacmman.processing.tracking_evaluation.ObjectMatcher matcher, int mode) {
            Map<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject> gtHead = chainHeads(s.groundTruth);
            Map<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject> resHead = chainHeads(s.result);
            Map<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject> match = new HashMap<>(); // result -> curated
            for (Map.Entry<Integer, List<bacmman.data_structure.SegmentedObject>> e : s.result.entrySet()) {
                List<bacmman.data_structure.SegmentedObject> gt = s.groundTruth.get(e.getKey());
                if (gt == null) continue;
                for (bacmman.processing.tracking_evaluation.ObjectMatcher.Match<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject> m : matcher.match(gt, e.getValue(), bacmman.data_structure.SegmentedObject::getRegion, bacmman.data_structure.SegmentedObject::getRegion)) match.put(m.result, m.groundTruth);
            }
            Map<bacmman.data_structure.SegmentedObject, List<bacmman.data_structure.SegmentedObject>> chains = resHead.keySet().stream().collect(java.util.stream.Collectors.groupingBy(resHead::get));
            for (List<bacmman.data_structure.SegmentedObject> chain : chains.values()) {
                int first = chain.stream().mapToInt(bacmman.data_structure.SegmentedObject::getFrame).min().getAsInt(), last = chain.stream().mapToInt(bacmman.data_structure.SegmentedObject::getFrame).max().getAsInt();
                int length = last - first + 1;
                String cls = length <= mode ? "a: <= mode" : length <= 2 * mode ? "b: mode..2 mode" : "c: > 2 mode";
                Set<bacmman.data_structure.SegmentedObject> gtTracks = new HashSet<>();
                boolean unmatched = false;
                for (bacmman.data_structure.SegmentedObject o : chain) {
                    bacmman.data_structure.SegmentedObject g = match.get(o);
                    if (g == null) unmatched = true;
                    else gtTracks.add(gtHead.get(g));
                }
                int[] c = spanned.computeIfAbsent(cls, k -> new int[4]);
                c[0]++;
                if (gtTracks.size() >= 2) c[1]++;
                if (unmatched) c[2]++;
                c[3] += gtTracks.size();
            }
        }

        /** @return first object of the chain (track without split or merge, in {@param objects}) of each object */
        static Map<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject> chainHeads(Map<Integer, List<bacmman.data_structure.SegmentedObject>> objects) {
            Set<bacmman.data_structure.SegmentedObject> in = objects.values().stream().flatMap(Collection::stream).collect(java.util.stream.Collectors.toSet());
            List<bacmman.data_structure.SegmentedObject> sorted = in.stream().sorted(Comparator.comparingInt(bacmman.data_structure.SegmentedObject::getFrame)).collect(java.util.stream.Collectors.toList());
            Map<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject> head = new HashMap<>();
            for (bacmman.data_structure.SegmentedObject o : sorted) {
                List<bacmman.data_structure.SegmentedObject> p = bacmman.data_structure.SegmentedObjectEditor.getPrevious(o).filter(in::contains).collect(java.util.stream.Collectors.toList());
                bacmman.data_structure.SegmentedObject h = o;
                if (p.size() == 1 && bacmman.data_structure.SegmentedObjectEditor.getNext(p.get(0)).filter(in::contains).count() == 1 && head.containsKey(p.get(0))) h = head.get(p.get(0));
                head.put(o, h);
            }
            return head;
        }

        String composition() {
            return spanned.entrySet().stream().map(e -> String.format("%s: %d tracks, %d spanning >= 2 curated tracks, %d with unmatched spots, %.2f curated tracks per track", e.getKey(), e.getValue()[0], e.getValue()[1], e.getValue()[2], e.getValue()[0] == 0 ? 0 : (double) e.getValue()[3] / e.getValue()[0])).collect(java.util.stream.Collectors.joining(" | "));
        }

        static String summary(List<Integer> l) {
            if (l.isEmpty()) return "n=0";
            double mean = l.stream().mapToInt(i -> i).average().orElse(0);
            double sd = Math.sqrt(l.stream().mapToDouble(v -> (v - mean) * (v - mean)).sum() / Math.max(1, l.size() - 1));
            return String.format("n=%d mode=%.0f mean=%.1f sd=%.1f %s", l.size(), mode(l, 1), mean, sd, histogram(l));
        }

        public String toString() {
            return String.format("tracks: %d (edge %d) | interior: %s | interior starts: %s ends: %s | interior with gap: %d | interior start->end (not censored, no event): %s", all.size(), edge, summary(interior), startKind, endKind, withGap.size(), summary(interiorNatural)) + (spanned.isEmpty() ? "" : " | composition (all tracks): " + composition());
        }
    }

    /**
     * @param lengths if not null: track-length statistics of the curated tracks (index 0) and of the result (index 1) are accumulated
     */
    static ObjectiveScore evaluateWithMetrics(PluginParameter<ProcessingPipeline> pp, int oc, List<CuratedTracks.Track> tracks, LengthStats[] lengths, int bacteriaIdx) {
        ObjectiveScore res = evaluateWithMetrics(pp, oc, tracks, lengths == null ? null : (samples, matcher) -> {
            for (bacmman.processing.optimization.CuratedSample s : samples) {
                lengths[0].add(s.groundTruth, bacteriaIdx);
                lengths[1].add(s.result, bacteriaIdx);
            }
            int m = (int) Math.round(mode(lengths[0].interiorNatural, 1));
            if (matcher != null) for (bacmman.processing.optimization.CuratedSample s : samples) lengths[1].addComposition(s, matcher, m);
        });
        return res;
    }

    /**
     * Where are the curated spots that are missing from the tracking result (not matched by a result spot)? Each one is classified
     * by its cause: removed by the selection (in the candidates segmented with minimal quality 0, removed by the minimal quality or the linker), or not segmented (then: found or not by a permissive segmentation, seed / propagation thresholds × ilp.injectFactor),
     * and by its position in its curated track, given the nearest matched curated spots before (P) and after (N) it in the track (no split / merge on the way):
     * BRIDGED: P and N matched and their result spots are linked (the result links across the missing spot), BROKEN: P and N matched but their result spots are not linked, EXTREMITY: only P or only N (the spot is at the start / end of the detected part of the track), TRACK: neither (whole track missing).
     * Also: length (frames) of the run of consecutive missing spots containing it
     */
    static void missedSpotDiagnostic(PluginParameter<ProcessingPipeline> pp, int oc, List<CuratedTracks.Track> tracks, String name) {
        Map<bacmman.data_structure.SegmentedObject, String[]> missed = new LinkedHashMap<>(); // curated spot -> {position, cause}
        Map<bacmman.data_structure.SegmentedObject, Integer> runLength = new HashMap<>();
        Map<bacmman.data_structure.SegmentedObject, Double> candQuality = new HashMap<>();
        ObjectMatcher[] matcherH = new ObjectMatcher[1];
        evaluateWithMetrics(pp, oc, tracks, (samples, matcher) -> {
            matcherH[0] = matcher;
            for (bacmman.processing.optimization.CuratedSample s : samples) {
                Map<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject> gtToRes = new HashMap<>();
                s.groundTruth.forEach((f, gt) -> {
                    List<bacmman.data_structure.SegmentedObject> r = s.result.get(f);
                    if (r != null && !r.isEmpty()) for (ObjectMatcher.Match<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject> m : matcher.match(gt, r, bacmman.data_structure.SegmentedObject::getRegion, bacmman.data_structure.SegmentedObject::getRegion)) gtToRes.put(m.groundTruth, m.result);
                });
                Map<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject> gtToCand = new HashMap<>();
                if (s.getCandidates() != null) s.groundTruth.forEach((f, gt) -> {
                    List<bacmman.data_structure.SegmentedObject> c = s.getCandidates().get(f);
                    if (c != null && !c.isEmpty()) for (ObjectMatcher.Match<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject> m : matcher.match(gt, c, bacmman.data_structure.SegmentedObject::getRegion, bacmman.data_structure.SegmentedObject::getRegion)) gtToCand.put(m.groundTruth, m.result);
                });
                Set<bacmman.data_structure.SegmentedObject> in = s.groundTruth.values().stream().flatMap(Collection::stream).collect(java.util.stream.Collectors.toSet());
                java.util.function.BiFunction<bacmman.data_structure.SegmentedObject, Boolean, bacmman.data_structure.SegmentedObject> step = (o, next) -> { // continuation in the curated track (no split / merge), null otherwise
                    List<bacmman.data_structure.SegmentedObject> n = (next ? bacmman.data_structure.SegmentedObjectEditor.getNext(o) : bacmman.data_structure.SegmentedObjectEditor.getPrevious(o)).filter(in::contains).collect(java.util.stream.Collectors.toList());
                    if (n.size() != 1) return null;
                    long back = (next ? bacmman.data_structure.SegmentedObjectEditor.getPrevious(n.get(0)) : bacmman.data_structure.SegmentedObjectEditor.getNext(n.get(0))).filter(in::contains).count();
                    return back == 1 ? n.get(0) : null;
                };
                for (bacmman.data_structure.SegmentedObject g : in) {
                    if (gtToRes.containsKey(g)) continue;
                    bacmman.data_structure.SegmentedObject p = step.apply(g, false), n = step.apply(g, true);
                    int first = g.getFrame(), last = g.getFrame();
                    while (p != null && !gtToRes.containsKey(p)) { first = p.getFrame(); p = step.apply(p, false); }
                    while (n != null && !gtToRes.containsKey(n)) { last = n.getFrame(); n = step.apply(n, true); }
                    String pos;
                    if (p != null && n != null) {
                        bacmman.data_structure.SegmentedObject rp = gtToRes.get(p), rn = gtToRes.get(n);
                        pos = bacmman.data_structure.SegmentedObjectEditor.getNext(rp).anyMatch(x -> x == rn) ? "BRIDGED" : "BROKEN";
                    } else pos = p != null || n != null ? "EXTREMITY" : "TRACK";
                    bacmman.data_structure.SegmentedObject c = gtToCand.get(g);
                    String cause = c != null ? "removedBySelection" : s.getCandidates() == null ? "unknown" : "notSegmented";
                    if (c != null) candQuality.put(g, c.getRegion().getQuality());
                    missed.put(g, new String[]{pos, cause});
                    runLength.put(g, last - first + 1);
                }
            }
        });
        // permissive segmentation of the spots that were not segmented
        double f = Double.parseDouble(System.getProperty("ilp.injectFactor", "0.3"));
        PluginParameter<ProcessingPipeline> perm = pp.duplicate();
        for (String n : new String[]{"Seed Laplacian Threshold", "Seed Threshold", "Propagation Threshold"}) {
            NumberParameter<?> np = ParameterSpec.find(perm, n);
            if (np != null) np.setValue(np.getDoubleValue() * f);
        }
        set(perm, "Min. Spot Quality", 0);
        Map<bacmman.data_structure.SegmentedObject, Double> permQuality = new HashMap<>();
        for (bacmman.processing.optimization.CuratedSample s : new ProcessingOptimizer(perm, oc, tracks).candidateSamples(tracks)) {
            s.groundTruth.forEach((fr, gt) -> {
                List<bacmman.data_structure.SegmentedObject> c = s.result.get(fr);
                List<bacmman.data_structure.SegmentedObject> m = gt.stream().filter(g -> missed.containsKey(g) && missed.get(g)[1].equals("notSegmented")).collect(java.util.stream.Collectors.toList());
                if (c != null && !c.isEmpty() && !m.isEmpty()) for (ObjectMatcher.Match<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject> mm : matcherH[0].match(m, c, bacmman.data_structure.SegmentedObject::getRegion, bacmman.data_structure.SegmentedObject::getRegion)) permQuality.put(mm.groundTruth, mm.result.getRegion().getQuality());
            });
        }
        missed.forEach((g, v) -> { if (v[1].equals("notSegmented")) v[1] = permQuality.containsKey(g) ? "notSegmented-permissiveFound" : "notSegmented-notFound"; });
        int curated = tracks.stream().mapToInt(CuratedTracks.Track::groundTruthObjects).sum();
        log(name, String.format("MISSED curated spots missing from the result: %d of %d", missed.size(), curated));
        String[] positions = {"BRIDGED", "BROKEN", "EXTREMITY", "TRACK"};
        String[] causes = {"removedBySelection", "notSegmented-permissiveFound", "notSegmented-notFound", "unknown"};
        for (String pos : positions) {
            StringBuilder sb = new StringBuilder();
            int tot = 0;
            for (String cause : causes) {
                List<bacmman.data_structure.SegmentedObject> l = missed.entrySet().stream().filter(e -> e.getValue()[0].equals(pos) && e.getValue()[1].equals(cause)).map(Map.Entry::getKey).collect(java.util.stream.Collectors.toList());
                tot += l.size();
                if (l.isEmpty()) continue;
                Map<bacmman.data_structure.SegmentedObject, Double> q = cause.equals("removedBySelection") ? candQuality : permQuality;
                double[] qs = l.stream().filter(q::containsKey).mapToDouble(q::get).sorted().toArray();
                String qStr = qs.length == 0 ? "" : String.format(" quality median %.2f [q10 %.2f, q90 %.2f]", qs[qs.length / 2], qs[(int) (qs.length * 0.1)], qs[Math.min(qs.length - 1, (int) (qs.length * 0.9))]);
                sb.append(String.format(" | %s: %d%s", cause, l.size(), qStr));
            }
            List<Integer> runs = missed.entrySet().stream().filter(e -> e.getValue()[0].equals(pos)).map(e -> runLength.get(e.getKey())).collect(java.util.stream.Collectors.toList());
            log(name, String.format("MISSED %s: %d (%.1f%%)%s | run length (missing frames) histogram: %s", pos, tot, 100. * tot / Math.max(1, missed.size()), sb, histogram(runs)));
        }
    }

    /** segmentation values of the reference candidates of the evaluations (see {@link ProcessingOptimizer#setReferenceCandidates}): minimal spot quality 0, so that spots removed by the minimal quality count as selection errors */
    static volatile Map<ParameterSpec, Double> referenceCandidates = Collections.emptyMap();

    static ObjectiveScore evaluateWithMetrics(PluginParameter<ProcessingPipeline> pp, int oc, List<CuratedTracks.Track> tracks, java.util.function.BiConsumer<List<bacmman.processing.optimization.CuratedSample>, bacmman.processing.tracking_evaluation.ObjectMatcher> inspect) {
        ProcessingOptimizer opt = new ProcessingOptimizer(pp, oc, tracks).setReferenceCandidates(referenceCandidates);
        TrackingObjective main = opt.getTrackingObjective();
        SegmentationAndTrackingMetricsObjective stm = new SegmentationAndTrackingMetricsObjective();
        opt.setTrackingObjective(new TrackingObjective() {
            public ObjectiveScore evaluate(List<bacmman.processing.optimization.CuratedSample> samples) {
                ObjectiveScore res = main.evaluate(samples);
                if (inspect != null) {
                    try {
                        inspect.accept(samples, main instanceof bacmman.plugins.plugins.optimization.AOGMObjective ? ((bacmman.plugins.plugins.optimization.AOGMObjective) main).getMatcher() : null);
                    } catch (RuntimeException e) {
                        log("LENGTHS", "could not be computed: " + e);
                    }
                }
                try {
                    stm.evaluate(samples).metrics.forEach((k, v) -> res.put("STM_" + k, v));
                } catch (RuntimeException e) {
                    log("STM", "metrics could not be computed: " + e);
                }
                return res;
            }
            public Parameter[] getParameters() {
                return new Parameter[0];
            }
        });
        return opt.evaluatePipeline(tracks);
    }

    static void add(Map<String, Double> total, ObjectiveScore s) {
        s.metrics.forEach((k, v) -> {
            if (!k.endsWith("TRA") && !k.endsWith("Rate") && !k.endsWith("Accuracy")) total.merge(k, v, Double::sum); // ratios are recomputed from the sums, see total
        });
    }

    static String total(Map<String, Double> t) {
        double aogm = t.getOrDefault("AOGM", 0.), aogm0 = t.getOrDefault("AOGM0", 0.);
        String res = String.format("TRA=%.4f ", aogm0 == 0 ? Double.NaN : 1 - Math.min(aogm, aogm0) / aogm0);
        if (t.containsKey("T_AOGM")) {
            double ta = t.get("T_AOGM"), ta0 = t.getOrDefault("T_AOGM0", 0.);
            res += String.format("T_TRA=%.4f ", ta0 == 0 ? Double.NaN : 1 - Math.min(ta, ta0) / ta0);
        }
        if (t.containsKey("SelCandidates")) {
            double c = t.get("SelCandidates"), tc = t.get("SelTrueCandidates"), tk = t.get("SelTrueKept"), fk = t.get("SelFalseKept"), fc = c - tc;
            res += String.format("SelTrueKeptRate=%.4f SelFalseRemovedRate=%.4f SelAccuracy=%.4f ", tk / tc, (fc - fk) / fc, (tk + fc - fk) / c);
        }
        return res + t;
    }
}
