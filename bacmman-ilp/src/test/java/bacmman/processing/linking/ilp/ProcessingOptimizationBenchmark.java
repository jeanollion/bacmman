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
 * Two-stage optimization of the DistanceTracker pipeline with the generic {@link ProcessingOptimizer} (as it would run from the GUI), on curated parent tracks (first half), evaluated on the other half against the configured pipeline:
 * 1) segmentation parameters (sensitivity + specificity relaxed by quality), minimal spot quality fixed at 0;
 * 2) linking: ILPLinker (or the LAP linker of the configuration) with the minimal spot quality, linking costs and quality threshold.
 * Run with -Dilp.datasets=DIR1,DIR2 [-Dilp.selection=curated_bacteria (*: whole dataset)] [-Dilp.maxEvaluations=60] [-Dilp.excludeFrames=0,1] [-Dilp.linkers=LAP,ILP] [-Dilp.segmentation.DBNAME=Quality Formula=GL;Seed Laplacian Threshold=1.16 (skips the segmentation stage)] [-Dilp.maxDist=0.7 -Dilp.maxDistGC=1.1 -Dilp.maxGap=3]
 */
public class ProcessingOptimizationBenchmark {

    static Parameter findByName(Parameter root, String name) {
        if (name.equals(root.getName())) return root; // some list children have no name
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

    /** sets the boolean parameter {@param name} (or the boolean of a conditional parameter); false if not found */
    static boolean setBoolean(Parameter root, String name, boolean value) {
        Parameter p = findByName(root, name);
        if (p instanceof ConditionalParameterAbstract) p = (Parameter) ((ConditionalParameterAbstract<?, ?>) p).getActionableParameter();
        if (!(p instanceof BooleanParameter)) return false;
        ((BooleanParameter) p).setSelected(value);
        return true;
    }

    /** track-length terms of the linker on, with the expected track length distribution {@param distribution} (e.g. GAUSSIAN) */
    static void setTrackLength(Parameter root, String distribution) {
        if (!setBoolean(root, "Track Length", true)) throw new IllegalArgumentException("No track length parameter");
        findChoice(root, "Distribution").setSelectedItem(distribution);
    }

    static ParameterSpec spec(PluginParameter<ProcessingPipeline> root, String name, double min, double max, boolean log) {
        double f = distanceFactor(root, name);
        name = translate(root, name);
        NumberParameter<?> p = ParameterSpec.find(root, name);
        if (p == null) throw new IllegalArgumentException("Parameter not found: " + name);
        return ParameterSpec.of(root, p).setRange(min * f, max * f).setLogScale(log);
    }

    static void set(PluginParameter<ProcessingPipeline> root, String name, double value) {
        double f = distanceFactor(root, name);
        name = translate(root, name);
        NumberParameter<?> p = ParameterSpec.find(root, name);
        if (p == null) throw new IllegalArgumentException("Parameter not found: " + name);
        p.setValue(value * f);
    }

    /** absolute distances of the former NestedSpotTracker / linkers, given to linkers whose distances are multiples of the distance scale */
    static final Map<String, String> DISTANCE_NAMES = new HashMap<String, String>() {{
        put("Maximum Linking Distance (FTF)", "Max. Distance"); put("Maximum Linking Distance", "Max. Gap Distance"); put("Gap Distance Penalty", "Gap Distance Penalty");
    }};

    static boolean scaledLinker(PluginParameter<ProcessingPipeline> root) {
        return ParameterSpec.find(root, "Distance Scale") != null;
    }

    /** @return factor converting a value of the former parameter {@param name} (absolute distance) into the value of its parameter in a linker with a distance scale (1 otherwise) */
    static double distanceFactor(PluginParameter<ProcessingPipeline> root, String name) {
        if (!DISTANCE_NAMES.containsKey(name) || !scaledLinker(root)) return 1;
        return 1 / ParameterSpec.find(root, "Distance Scale").getDoubleValue();
    }

    /**
     * @return the name of the parameter corresponding to {@param name} in the current configuration: former names of NestedSpotTracker / linkers are translated to the parameters of DistanceTracker and of the object selection of its linker (minimal quality and quality threshold in the units of the current selection mode)
     */
    static String translate(PluginParameter<ProcessingPipeline> root, String name) {
        if (ParameterSpec.find(root, name) != null && !DISTANCE_NAMES.containsKey(name)) return name;
        if (DISTANCE_NAMES.containsKey(name) && scaledLinker(root)) return DISTANCE_NAMES.get(name);
        AbstractChoiceParameter<?, ?> mode = findChoice(root, "Object Selection");
        if (mode == null) return name;
        switch (name) {
            case "Min. Spot Quality":
                if ("NONE".equals(mode.getSelectedItem())) mode.setSelectedItem("QUALITY");
                return "PROBABILITY_MODEL".equals(mode.getSelectedItem()) ? "Min. Log-Odds" : "Min. Quality";
            case "Quality Threshold":
            case "Spot Quality Threshold":
                if ("NONE".equals(mode.getSelectedItem())) mode.setSelectedItem("QUALITY");
                return "PROBABILITY_MODEL".equals(mode.getSelectedItem()) ? "Log-Odds Threshold" : "Quality Threshold";
            case "Secondary Spot Ratio": return "Secondary Ratio";
            default: return name;
        }
    }

    /**
     * Sets an ILPLinker as linking algorithm, keeping the object selection of the previous linker (QUALITY mode with its minimal quality; quality threshold 0 as the former default of ILPLinker)
     */
    static void setILPLinker(PluginParameter<ProcessingPipeline> pp) {
        PluginParameter<Linker> linkerParam = (PluginParameter<Linker>) findByName(pp, "Linking Algorithm");
        AbstractChoiceParameter<?, ?> mode = findChoice(pp, "Object Selection");
        String m = mode == null ? "QUALITY" : mode.getSelectedItem();
        NumberParameter<?> mq = ParameterSpec.find(pp, "Min. Quality");
        double minQ = mq == null ? 0 : mq.getDoubleValue();
        double[] d = {ParameterSpec.find(pp, "Distance Scale").getDoubleValue(), ParameterSpec.find(pp, "Max. Distance").getDoubleValue(), ParameterSpec.find(pp, "Maximum Frame Gap").getDoubleValue(), ParameterSpec.find(pp, "Max. Gap Distance").getDoubleValue(), ParameterSpec.find(pp, "Gap Distance Penalty").getDoubleValue()};
        linkerParam.setPlugin(new ILPLinker().setDistances(d[0], d[1], (int) d[2], d[3], d[4]));
        findChoice(pp, "Object Selection").setSelectedItem("NONE".equals(m) ? "QUALITY" : m);
        set(pp, "Min. Spot Quality", minQ);
        set(pp, "Quality Threshold", 0);
    }

    /**
     * Replaces the tracker of the pipeline (NestedSpotTracker in the curated datasets) by DistanceTracker, whose parameters with the same names (segmenter, bacteria class, growth mode...) are copied
     */
    static void useDistanceTracker(PluginParameter<ProcessingPipeline> pp) {
        if (!"SegmentThenTrack".equals(pp.getPluginName())) pp.setPlugin("SegmentThenTrack"); // DistanceTracker has no segmenter: the segmenter of the tracker becomes the segmenter of the pipeline
        PluginParameter<?> tracker = (PluginParameter<?>) findByName(pp, "Tracker");
        if (tracker == null || "DistanceTracker".equals(tracker.getPluginName())) return;
        // LAP configuration of the former tracker (parameters of the tracker): kept with LAPLinker and the QUALITY object selection
        Map<String, Double> lap = new HashMap<>();
        for (String n : new String[]{"Maximum Linking Distance (FTF)", "Maximum Linking Distance", "Maximum Frame Gap", "Gap Distance Penalty", "Spot Quality Threshold", "Min. Spot Quality"}) {
            NumberParameter<?> np = ParameterSpec.find(tracker, n);
            if (np != null) lap.put(n, np.getDoubleValue());
        }
        List<Parameter> previous = new ArrayList<>((List<Parameter>) tracker.getChildren());
        tracker.setPlugin("DistanceTracker");
        ParameterUtils.setContent(new ArrayList<>((List<Parameter>) tracker.getChildren()), previous);
        // parameters of the spine distance: top-level parameters of the former tracker, within the distance choice of DistanceTracker
        for (String n : new String[]{"Bacteria Object Class", "Bacteria Growth Mode", "Correct Rotation", "Distance Direction", "3D Coordinate System"}) {
            Parameter src = previous.stream().filter(p -> n.equals(p.getName())).findAny().orElse(null), dest = findByName(tracker, n);
            if (src != null && dest != null && src.getClass().equals(dest.getClass())) dest.setContentFrom(src);
        }
        if (lap.containsKey("Maximum Linking Distance (FTF)")) {
            ((PluginParameter<?>) findByName(pp, "Linking Algorithm")).setPlugin("LAPLinker");
            setDistances(pp, 0.19, lap.get("Maximum Linking Distance (FTF)"), lap.getOrDefault("Maximum Frame Gap", 1.).intValue(), lap.getOrDefault("Maximum Linking Distance", lap.get("Maximum Linking Distance (FTF)")), lap.getOrDefault("Gap Distance Penalty", 0.));
            findChoice(pp, "Object Selection").setSelectedItem("QUALITY");
            if (lap.containsKey("Min. Spot Quality")) set(pp, "Min. Quality", lap.get("Min. Spot Quality"));
            if (lap.containsKey("Spot Quality Threshold")) set(pp, "Quality Threshold", lap.get("Spot Quality Threshold"));
        }
    }

    /**
     * Sets the distances of the linking algorithm (ILPLinker or LAPLinker), given in absolute units: the maximal distances and the gap penalty are set as multiples of {@param scale}
     */
    static void setDistances(PluginParameter<ProcessingPipeline> pp, double scale, double maxDistance, int maxGap, double maxGapDistance, double gapPenalty) {
        ParameterSpec.find(pp, "Distance Scale").setValue(scale);
        ParameterSpec.find(pp, "Max. Distance").setValue(maxDistance / scale);
        setBoolean(pp, "Allow Gaps", maxGap > 0); // ILPLinker
        if (maxGap > 0 || findByName(pp, "Allow Gaps") == null) ParameterSpec.find(pp, "Maximum Frame Gap").setValue(maxGap);
        ParameterSpec.find(pp, "Max. Gap Distance").setValue(maxGapDistance / scale);
        ParameterSpec.find(pp, "Gap Distance Penalty").setValue(gapPenalty / scale);
    }

    /** object selection of the linking algorithm with the logistic spot model (default model until it is fitted) */
    static void selectWithLogisticModel(PluginParameter<ProcessingPipeline> pp) {
        findChoice(pp, "Object Selection").setSelectedItem("PROBABILITY_MODEL");
        PluginParameter<?> model = (PluginParameter<?>) findByName(pp, "Model");
        if (!"LogisticSpotModel".equals(model.getPluginName())) model.setPlugin("LogisticSpotModel");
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
                useDistanceTracker(pp); // DistanceTracker with the LAP configuration of the dataset (LAPLinker, QUALITY selection)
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
                    java.util.function.Consumer<CuratedTracks.Track> oracle = null;
                    boolean probabilityModel = false, linkModel = false;
                    candidateTransform = null;
                    referenceCandidates = Collections.singletonMap(spec(pp, "Min. Spot Quality", 0, 3, false), 0.);
                    ProcessingOptimizer optL = new ProcessingOptimizer(pp, oc, train).setMaxEvaluations(maxEval).setLogger(m -> log(name + " " + linkerName, m)).setReferenceCandidates(referenceCandidates);
                    if (linkerName.length() > 3 && linkerName.substring(3).contains("R")) { // R: linking stage optimized on the tracking step alone (reference: curated spots detected by the segmentation, links bridged across missed spots)
                        bacmman.plugins.plugins.optimization.AOGMObjective obj = (bacmman.plugins.plugins.optimization.AOGMObjective) optL.getTrackingObjective();
                        obj.setReference(bacmman.plugins.plugins.optimization.AOGMObjective.REFERENCE.DETECTED, Integer.parseInt(System.getProperty("ilp.maxGap", "3")));
                        optL.setTrackingObjective(obj);
                    }
                    bacmman.plugins.plugins.optimization.AOGMObjective aogmObj = (bacmman.plugins.plugins.optimization.AOGMObjective) optL.getTrackingObjective();
                    if ("STM".equals(System.getProperty("ilp.objective"))) { // objective: unweighted number of errors of SegmentationAndTrackingMetrics (AOGM metrics kept for information)
                        SegmentationAndTrackingMetricsObjective stmObj = new SegmentationAndTrackingMetricsObjective();
                        optL.setTrackingObjective(new TrackingObjective() {
                            public ObjectiveScore evaluate(List<bacmman.processing.optimization.CuratedSample> samples) {
                                ObjectiveScore stm = stmObj.evaluate(samples), a = aogmObj.evaluate(samples);
                                ObjectiveScore res = new ObjectiveScore(stm.value);
                                res.put("STM_errors", stm.value);
                                a.metrics.forEach(res::put);
                                return res;
                            }
                            public Parameter[] getParameters() {
                                return new Parameter[0];
                            }
                        });
                        log(name, linkerName + " linking-stage objective: STM errors");
                    }
                    PluginParameter<ProcessingPipeline> ppL = optL.getPipeline();
                    PluginParameter<Linker> linkerParam = (PluginParameter<Linker>) findByName(ppL, "Linking Algorithm");
                    NumberParameter<?> lapQT = ParameterSpec.find(ppL, translate(ppL, "Spot Quality Threshold")); // quality threshold of the LAP selection (configuration of the dataset)
                    double configuredQT = lapQT == null ? 2 : lapQT.getDoubleValue();
                    if (ilp) setILPLinker(ppL);
                    log(name, linkerName + " linker: " + linkerParam.getPluginName());
                    setLimits(ppL);
                    set(ppL, "Min. Spot Quality", 1);
                    ParameterSpec minQ = spec(ppL, "Min. Spot Quality", 0, 3, false);
                    // secondary spots (below the minimal quality): Y: gap filling only, A: continuation (gap filling or track extension, with a continuation bonus of low-quality spots), B: post-step (gaps filled and tracks extended after the optimization)
                    String secFlags = linkerName.length() > 4 ? linkerName.substring(4) : "";
                    String secMode = !ilp ? null : secFlags.contains("Y") ? "GAP_FILL" : secFlags.contains("A") ? "CONTINUATION" : secFlags.contains("B") ? "POST_STEP" : null;
                    ParameterSpec secRatio = null;
                    if (secMode != null) { // secondary spots: number relative to the spots above the minimal quality (M: relative to the low-quality spots above the minimal quality)
                        findChoice(ppL, "Secondary Objects").setSelectedItem(secMode); // secondary spots of the object selection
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
                    if (secRatio == null && !(ilpP && linkerName.substring(4).contains("P"))) optL.setQualityFilter(minQ); // with the probability model, the segmentation keeps all spots and the minimal quality (log-odds) is applied before linking // minimal quality applied to candidates segmented once (no segmentation in the linking stage)
                    // with secondary spots, the segmentation keeps all spots: the minimal quality and the secondary spots are applied before linking (no segmentation in the linking stage either)
                    if (ilpQ) {
                        set(ppL, "Quality Threshold", configuredQT);
                        log(name, linkerName + " initial quality threshold (configured LAP): " + configuredQT);
                    }
                    if (ilpP) {
                        ((AbstractChoiceParameter<?, ?>) findChoice(ppL, "Object Reward")).setSelectedItem(linkerName.startsWith("ILPL") ? "LOG_ODDS" : "PROBABILITY");
                        bacmman.processing.optimization.QualityCalibration cal = optL.calibrateQuality(aogmObj.getMatcher());
                        log(name, linkerName + " " + cal);
                        if (cal == null) throw new IllegalStateException("quality calibration failed");
                        if (linkerName.substring(4).contains("C")) set(ppL, "Context Bonus", 2.5);
                        if (linkerName.substring(4).contains("P")) { // P: spot probability model (logistic model of spot features fitted on the training candidates): quality = log-odds
                            fitProbabilityModel(name + " " + linkerName, ppL, oc, optL, train, test, aogmObj.getMatcher());
                            set(ppL, "Quality Threshold", 0);
                            set(ppL, "Quality Slope", 1);
                            set(ppL, "Min. Spot Quality", -3);
                            probabilityModel = true;
                        }
                        if (linkerName.substring(4).contains("J")) { // J: spot classifier DNN (DLSpotModel, TF2 engine, SavedModel -Dilp.spotModel=DIR trained with spot_class): quality = calibrated log-odds of the DNN
                            setDNNSpotModel(name + " " + linkerName, ppL, xp);
                            optL.setQualityFilter(); // clears the cached candidates: the segmentation keeps all spots
                            set(ppL, "Quality Threshold", 0);
                            set(ppL, "Quality Slope", 1);
                            set(ppL, "Min. Spot Quality", -3);
                            probabilityModel = true;
                        }
                        if (linkerName.substring(4).contains("Q") && System.getProperty("ilp.spotExport") != null) { // Q: export of the candidates of the training and test tracks (crops, labels, curated links, log-odds of the logistic spot model if P) for the spot classifier DNN, -Dilp.spotExport=DIR
                            exportSpotCandidates(name + " " + linkerName, ppL, oc, optL, train, test, aogmObj.getMatcher(), xp, db.getDBName(), Paths.get(System.getProperty("ilp.spotExport"), db.getDBName() + ".h5").toString());
                        }
                        if (linkerName.substring(4).contains("K") && linkerName.substring(4).contains("Z")) { // Z: link cost as log-odds replacing the distance costs: distance cost, gap cost and gap distance penalty 0, generous fixed maximal distances (the link model is fitted on these candidates)
                            set(ppL, "Distance Cost", 0);
                            set(ppL, "Gap Cost", 0);
                            set(ppL, "Gap Distance Penalty", 0);
                            set(ppL, "Maximum Linking Distance (FTF)", Double.parseDouble(System.getProperty("ilp.zMaxDist", "1.0")));
                            set(ppL, "Maximum Linking Distance", Double.parseDouble(System.getProperty("ilp.zMaxDistGC", "1.8")));
                        }
                        if (linkerName.substring(4).contains("K")) { // K: link probability model (logistic model of the link features fitted on the candidate links of the training tracks), link cost w × (-log P)
                            String lf = linkerName.substring(4).contains("P") || linkerName.substring(4).contains("J") ? (linkerName.substring(4).contains("V") ? "DISTANCE_PROBABILITY_VECTOR" : "DISTANCE_PROBABILITY") : linkerName.substring(4).contains("U") ? "DISTANCE_BRIGHTNESS" : "DISTANCE"; // K: link model; with the spot model (P): log-odds of the spots (V: and spot vector differences); without: distance only (U: and brightness)
                            fitLinkModel(name + " " + linkerName, ppL, oc, optL, train, test, aogmObj.getMatcher(), lf);
                            set(ppL, "Link Probability Weight", 1);
                            linkModel = true;
                        }
                        if (linkerName.substring(4).contains("O")) { // O: oracle spot probability (0.99 if the spot matches a curated spot, 0.01 otherwise): upper bound of what a better spot classifier can bring
                            set(ppL, "Quality Threshold", 0);
                            set(ppL, "Quality Slope", 1);
                            set(ppL, "Min. Spot Quality", -10);
                            oracle = oracleTransform(oc, aogmObj.getMatcher(), Double.parseDouble(System.getProperty("ilp.oracleP", "0.99")));
                            optL.setCandidateTransform(oracle);
                            log(name, linkerName + " oracle spot probability: " + System.getProperty("ilp.oracleP", "0.99"));
                        }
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
                        setTrackLength(ppL, logNormal ? "LOG_NORMAL" : splitGaussian ? "SPLIT_GAUSSIAN" : "GAUSSIAN");
                        set(ppL, "Mean Length", lengthInit[0]);
                        set(ppL, "Relative Standard Deviation", lengthInit[1] / lengthInit[0]);
                        if (splitGaussian) set(ppL, "Short-Side Relative Standard Deviation", lengthInit[1] / lengthInit[0]);
                        ((BooleanParameter) findByName(ppL, "Weight Relative to Start / End Costs")).setSelected(true);
                        ParameterSpec.find((Parameter) findByName(ppL, "Track Length"), "Weight").setValue(1.5);
                        String flags = linkerName.substring(4);
                        findChoice(ppL, "Length Borders").setSelectedItem(flags.contains("F") ? "PARENT" : flags.contains("N") ? "NONE" : "OBJECT_CLASS");
                        if (!flags.contains("F") && !flags.contains("N")) { // borders of the bacteria (previously given by the tracker)
                            Parameter bac = findByName(ppL, "Bacteria Object Class"), border = findByName(ppL, "Border Object Class");
                            ((ObjectClassOrChannelParameter<?>) border).setSelectedClassIdx(((ObjectClassOrChannelParameter<?>) bac).getSelectedClassIdx());
                        }
                    }
                    if (ilpHQ) {
                        set(ppL, "Min. Reliable Objects", 1);
                        findChoice(ppL, "Method").setSelectedItem("COLUMN_GENERATION");
                    }
                    ObjectiveScore segOnly = evaluateWithMetrics(ppL, oc, test);
                    log(name, linkerName + " test optimized segmentation, initial linking: " + segOnly);
                    add(totSeg.get(linkerName), segOnly);
                    List<ParameterSpec> linkSpecs = new ArrayList<>();
                    if (linkModel && linkerName.substring(4).contains("Z")) {
                        linkSpecs.removeIf(sp -> Arrays.asList("Gap Distance Penalty", "Gap Cost", "Distance Cost", "Maximum Linking Distance (FTF)", "Maximum Linking Distance").contains(sp.getName()));
                        linkSpecs.add(spec(ppL, "Link Probability Weight", 0.1, 10, true));
                    } else if (linkModel) {
                        linkSpecs.add(spec(ppL, "Link Probability Weight", 0.05, 20, true));
                        linkSpecs.add(spec(ppL, "Distance Cost", 0.01, 10, true));
                    }
                    ParameterSpec minQS = probabilityModel ? spec(ppL, "Min. Spot Quality", -8, 3, false) : minQ; // log-odds units (minimal log-odds of the probability model)
                    if (oracle == null) linkSpecs.add(minQS); // oracle: all candidates kept, the oracle probability selects them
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
                        if (findChoice(ppL, "Distribution").getSelectedItem().equals("SPLIT_GAUSSIAN")) { // most likely length near the curated mode, the two sides independent
                            linkSpecs.add(spec(ppL, "Mean Length", Math.max(1, lengthInit[0] * 0.8), lengthInit[0] * 1.5, true));
                            linkSpecs.add(spec(ppL, "Relative Standard Deviation", 0.1, 1, true));
                            linkSpecs.add(spec(ppL, "Short-Side Relative Standard Deviation", 0.1, 4, true));
                        } else {
                            ParameterSpec meanL = spec(ppL, "Mean Length", Math.max(1, lengthInit[0] / 2), lengthInit[0] * 2, true);
                            linkSpecs.add(meanL); // relative standard deviation: constant coefficient of variation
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
                    candidateTransform = oracle;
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
    /**
     * Fits the spot probability model of the tracker (see DistanceTracker#spotFeatures) on the candidates of the training tracks (label: matched to a curated spot), sets it in {@param pp} and logs its discrimination and calibration on the training and test candidates, compared with a logistic model of the segmenter quality alone
     */
    static void fitProbabilityModel(String name, PluginParameter<ProcessingPipeline> pp, int oc, ProcessingOptimizer opt, List<CuratedTracks.Track> train, List<CuratedTracks.Track> test, ObjectMatcher matcher) {
        selectWithLogisticModel(pp);
        if (System.getProperty("ilp.logisticTemporal") != null) ((BooleanParameter) findByName(pp, "Temporal Features")).setSelected(Boolean.getBoolean("ilp.logisticTemporal")); // -Dilp.logisticTemporal=true: logistic spot probability model with temporal features (default: off)
        if (Boolean.getBoolean("ilp.spotNoTemporal")) ((BooleanParameter) findByName(pp, "Temporal Features")).setSelected(false);
        boolean temporal = ((BooleanParameter) findByName(pp, "Temporal Features")).getSelected();
        opt.setQualityFilter(); // clears the cached candidates: with the model, the segmentation keeps all spots
        List<double[]>[] X = new List[]{new ArrayList<>(), new ArrayList<>()};
        List<Boolean>[] y = new List[]{new ArrayList<>(), new ArrayList<>()};
        List<double[]>[] Xq = new List[]{new ArrayList<>(), new ArrayList<>()}; // segmenter quality alone (reference)
        for (int k = 0; k < 2; ++k) {
            List<CuratedTracks.Track> tracks = k == 0 ? train : test;
            ProcessingOptimizer o = k == 0 ? opt : new ProcessingOptimizer(pp, oc, test);
            bacmman.plugins.plugins.trackers.DistanceTracker tracker = (bacmman.plugins.plugins.trackers.DistanceTracker) ((bacmman.plugins.ProcessingPipelineWithTracking<?, ?>) pp.instantiatePlugin()).getTracker();
            o.candidateSamples(tracks); // segmentation cached
            for (CuratedTracks.Track t : tracks) {
                synchronized (t) {
                    bacmman.processing.optimization.CuratedSample s = o.candidateSamples(Collections.singletonList(t)).get(0);
                    Map<bacmman.data_structure.SegmentedObject, double[]> f = tracker.spotFeatures(oc, t.parentTrack);
                    Set<bacmman.data_structure.SegmentedObject> matched = new HashSet<>();
                    s.groundTruth.forEach((fr, gt) -> {
                        List<bacmman.data_structure.SegmentedObject> r = s.result.get(fr);
                        if (r != null && !r.isEmpty()) for (ObjectMatcher.Match<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject> m : matcher.match(gt, r, bacmman.data_structure.SegmentedObject::getRegion, bacmman.data_structure.SegmentedObject::getRegion)) matched.add(m.result);
                    });
                    for (List<bacmman.data_structure.SegmentedObject> l : s.result.values()) for (bacmman.data_structure.SegmentedObject c : l) {
                        double[] x = f.get(c);
                        if (x == null) continue;
                        X[k].add(x);
                        Xq[k].add(new double[]{c.getRegion().getQuality()});
                        y[k].add(matched.contains(c));
                    }
                }
            }
        }
        String[] names = ((bacmman.plugins.plugins.trackers.DistanceTracker) ((bacmman.plugins.ProcessingPipelineWithTracking<?, ?>) pp.instantiatePlugin()).getTracker()).featureNames();
        double l2 = Double.parseDouble(System.getProperty("ilp.modelL2", "1"));
        bacmman.processing.optimization.LogisticModel model = bacmman.processing.optimization.LogisticModel.fit(names, X[0], y[0], l2);
        bacmman.processing.optimization.LogisticModel qModel = bacmman.processing.optimization.LogisticModel.fit(new String[]{"segmenter quality"}, Xq[0], y[0], l2);
        log(name, "spot probability model: " + model);
        for (int k = 0; k < 2; ++k) log(name, String.format("spot probability model, %s candidates: %d (true %d): features: log-likelihood %.4f AUC %.4f | segmenter quality alone: log-likelihood %.4f AUC %.4f", k == 0 ? "training" : "test", X[k].size(), y[k].stream().filter(v -> v).count(), model.meanLogLikelihood(X[k], y[k]), model.auc(X[k], y[k]), qModel.meanLogLikelihood(Xq[k], y[k]), qModel.auc(Xq[k], y[k])));
        if (temporal) { // reference: same model without the temporal features (the last 6: previous / next frames), comparable with a spot classifier without temporal inputs
            int nI = names.length - 6;
            List<double[]>[] Xi = new List[]{X[0].stream().map(x -> Arrays.copyOf(x, nI)).collect(java.util.stream.Collectors.toList()), X[1].stream().map(x -> Arrays.copyOf(x, nI)).collect(java.util.stream.Collectors.toList())};
            bacmman.processing.optimization.LogisticModel iModel = bacmman.processing.optimization.LogisticModel.fit(Arrays.copyOf(names, nI), Xi[0], y[0], l2);
            for (int k = 0; k < 2; ++k) log(name, String.format("spot probability model without temporal features, %s candidates: log-likelihood %.4f AUC %.4f", k == 0 ? "training" : "test", iModel.meanLogLikelihood(Xi[k], y[k]), iModel.auc(Xi[k], y[k])));
        }
        log(name, "spot probability model JSON: " + model.toJSON().toJSONString());
        bacmman.processing.optimization.LogisticModelParameter.setModel((bacmman.processing.optimization.LogisticModelGroup) findByName(pp, "Logistic Model"), model);
    }

    /** mean and sd of each spot feature over the sources and targets of the training links (NaN ignored) */
    static double[][] meanSd(List<double[]> fa, List<double[]> fb) {
        int n = fa.get(0).length;
        double[] s = new double[n], s2 = new double[n], c = new double[n];
        for (List<double[]> l : Arrays.asList(fa, fb)) for (double[] f : l) for (int j = 0; j < n; ++j) if (Double.isFinite(f[j])) {s[j] += f[j]; s2[j] += f[j] * f[j]; ++c[j];}
        double[][] res = new double[2][n];
        for (int j = 0; j < n; ++j) {res[0][j] = c[j] > 0 ? s[j] / c[j] : 0; double v = c[j] > 0 ? s2[j] / c[j] - res[0][j] * res[0][j] : 1; res[1][j] = v > 1e-12 ? Math.sqrt(v) : 1;}
        return res;
    }

    /** standardized feature difference (NaN -> 0) */
    static double[] delta(double[] a, double[] b, double[][] ms) {
        double[] d = new double[a.length];
        for (int j = 0; j < a.length; ++j) {double v = (a[j] - b[j]) / ms[1][j]; d[j] = Double.isFinite(v) ? v : 0;}
        return d;
    }

    static double metricSq(double[][] W, double[] a, double[] b, double[][] ms) {
        double[] d = delta(a, b, ms);
        double n2 = 0;
        for (double[] w : W) {double v = 0; for (int j = 0; j < d.length; ++j) v += w[j] * d[j]; n2 += v * v;}
        return n2;
    }

    /**
     * Fits W (D x number of spot features) and w0 maximizing the likelihood of sigmoid(w0 - |W (za - zb)|²) on the candidate links (Adam, full batch), z: standardized spot features
     * @return W
     */
    static double[][] fitLinearMetric(List<double[]> fa, List<double[]> fb, List<Boolean> y, int D, String name) {
        double[][] ms = meanSd(fa, fb);
        int n = fa.size(), F = fa.get(0).length;
        double[][] dl = new double[n][];
        for (int i = 0; i < n; ++i) dl[i] = delta(fa.get(i), fb.get(i), ms);
        Random r = new Random(0);
        double[][] W = new double[D][F];
        for (double[] w : W) for (int j = 0; j < F; ++j) w[j] = r.nextGaussian() * 0.1;
        double w0 = 0;
        int P = D * F + 1;
        double[] m = new double[P], v = new double[P];
        double lr = 0.05, b1 = 0.9, b2 = 0.999;
        double loss = Double.NaN;
        for (int it = 1; it <= Integer.getInteger("ilp.linkMetricIterations", 300); ++it) {
            double[] g = new double[P];
            loss = 0;
            for (int i = 0; i < n; ++i) {
                double[] d = dl[i];
                double[] wd = new double[D];
                double n2 = 0;
                for (int k = 0; k < D; ++k) {double s = 0; for (int j = 0; j < F; ++j) s += W[k][j] * d[j]; wd[k] = s; n2 += s * s;}
                double z = w0 - n2, p = 1 / (1 + Math.exp(-z)), t = y.get(i) ? 1 : 0;
                loss += -(t * Math.log(Math.max(p, 1e-12)) + (1 - t) * Math.log(Math.max(1 - p, 1e-12)));
                double e = p - t; // dL/dz
                g[P - 1] += e;
                for (int k = 0; k < D; ++k) for (int j = 0; j < F; ++j) g[k * F + j] += e * -2 * wd[k] * d[j];
            }
            for (int q = 0; q < P; ++q) {
                double gq = g[q] / n;
                m[q] = b1 * m[q] + (1 - b1) * gq;
                v[q] = b2 * v[q] + (1 - b2) * gq * gq;
                double step = lr * (m[q] / (1 - Math.pow(b1, it))) / (Math.sqrt(v[q] / (1 - Math.pow(b2, it))) + 1e-8);
                if (q == P - 1) w0 -= step; else W[q / F][q % F] -= step;
            }
        }
        log(name, String.format("learned metric: D=%d, %d features, %d training links, pair log-loss %.4f, w0 %.3f", D, F, n, loss / n, w0));
        return W;
    }

    /**
     * Sets the spot model plugin of the tracker to the spot classifier DNN {@code -Dilp.spotModel=DIR} (DLSpotModel, TF2 engine; crop size -Dilp.spotCrop=16, normalization compartment: Bacteria, pre-filtered image unless -Dilp.spotSource=RAW, temporal channels with -Dilp.spotTemporal=true)
     */
    static void setDNNSpotModel(String name, PluginParameter<ProcessingPipeline> pp, Experiment xp) {
        String dir = System.getProperty("ilp.spotModel");
        if (dir == null) throw new IllegalArgumentException("spot classifier DNN: set -Dilp.spotModel=DIR");
        findChoice(pp, "Object Selection").setSelectedItem("PROBABILITY_MODEL");
        bacmman.plugins.plugins.spot_models.DLSpotModel model = new bacmman.plugins.plugins.spot_models.DLSpotModel()
                .setEngine(new bacmman.plugins.plugins.dl_engines.TF2engine().setModelPath(dir).setBatchSize(Integer.getInteger("ilp.spotBatch", 1024)))
                .setCompartment(xp.getStructureIdx("Bacteria"))
                .setCropSize(Integer.getInteger("ilp.spotCrop", 16))
                .setSource(bacmman.plugins.plugins.spot_models.DLSpotModel.SOURCE.valueOf(System.getProperty("ilp.spotSource", "PRE_FILTERED")))
                .setTemporal(Boolean.getBoolean("ilp.spotTemporal"), null, Boolean.getBoolean("ilp.spotAvailability"));
        ((PluginParameter<bacmman.plugins.SpotProbabilityModel>) findByName(pp, "Model")).setPlugin(model);
        log(name, "spot classifier DNN: " + dir);
    }

    /**
     * Exports the candidates of the training and test tracks for the spot classifier DNN (groups "train" and "test", see SpotCandidateExporter), with the log-odds of the logistic spot model of the tracker if set: same candidates and matching as the processing optimization
     */
    static void exportSpotCandidates(String name, PluginParameter<ProcessingPipeline> pp, int oc, ProcessingOptimizer opt, List<CuratedTracks.Track> train, List<CuratedTracks.Track> test, ObjectMatcher matcher, Experiment xp, String dbName, String file) {
        long t0 = System.currentTimeMillis();
        bacmman.plugins.plugins.docker_dl_trainers.SpotClassTraining trainer = new bacmman.plugins.plugins.docker_dl_trainers.SpotClassTraining()
                .setSpotClass(oc).setCompartment(xp.getStructureIdx("Bacteria"))
                .setCrop(Integer.getInteger("ilp.spotCrop", 16), Integer.getInteger("ilp.spotMargin", 4))
                .setSource(bacmman.plugins.plugins.spot_models.DLSpotModel.SOURCE.valueOf(System.getProperty("ilp.spotSource", "PRE_FILTERED")))
                .setExportLinks(true);
        if (Boolean.getBoolean("ilp.spotTemporal")) {
            bacmman.plugins.plugins.trackers.DistanceTracker tracker = (bacmman.plugins.plugins.trackers.DistanceTracker) ((bacmman.plugins.ProcessingPipelineWithTracking<?, ?>) pp.instantiatePlugin()).getTracker();
            trainer.setTemporal(true, new bacmman.plugins.plugins.spot_projection.BacteriaSpineProjection(xp.getStructureIdx("Bacteria"), bacmman.processing.bacteria_spine.BacteriaSpineLocalizer.PROJECTION.valueOf(findChoice(pp, "Bacteria Growth Mode").getSelectedItem()), bacmman.processing.bacteria_spine.BacteriaSpineLocalizer.COORDINATES_3D.valueOf(findChoice(pp, "3D Coordinate System").getSelectedItem())), Boolean.getBoolean("ilp.spotAvailability"));
        }
        PluginParameter<?> pm = (PluginParameter<?>) findByName(pp, "Model");
        boolean logistic = pm != null && "LogisticSpotModel".equals(pm.getPluginName());
        bacmman.processing.optimization.LogisticModel lm = logistic ? bacmman.processing.optimization.LogisticModel.fromJSON(((TextParameter) findByName(pp, "Model")).getValue()) : null;
        int[] n = new int[2];
        try (bacmman.plugins.DatasetWriter writer = bacmman.plugins.DatasetWriter.create(Paths.get(file), false)) {
            for (int k = 0; k < 2; ++k) {
                List<CuratedTracks.Track> tracks = k == 0 ? train : test;
                ProcessingOptimizer o = k == 0 ? opt : new ProcessingOptimizer(pp, oc, test);
                bacmman.plugins.plugins.trackers.DistanceTracker tracker = (bacmman.plugins.plugins.trackers.DistanceTracker) ((bacmman.plugins.ProcessingPipelineWithTracking<?, ?>) pp.instantiatePlugin()).getTracker();
                java.util.function.Function<CuratedTracks.Track, Map<bacmman.data_structure.SegmentedObject, Double>> lo = lm == null ? null : t -> {
                    Map<bacmman.data_structure.SegmentedObject, Double> res = new HashMap<>();
                    tracker.spotFeatures(oc, t.parentTrack).forEach((c, f) -> res.put(c, lm.logit(f)));
                    return res;
                };
                n[k] = bacmman.processing.spot_dnn.SpotCandidateExportTask.export(writer, k == 0 ? "train" : "test", dbName, tracks, o, oc, trainer, matcher, lo, 0);
            }
        }
        log(name, String.format("spot candidates exported to %s: train %d, test %d candidates (%ds)", file, n[0], n[1], (System.currentTimeMillis() - t0) / 1000));
    }

    /**
     * Fits the link probability model of the tracker (see DistanceTracker#candidateLinks) on the candidate links of the training tracks, sets it in {@param pp} and logs its discrimination and calibration on training and test links, compared with a model of the distance alone.
     * A candidate link is true if its two spots match curated spots linked by curated links, possibly across curated spots that were not segmented (bridged gap)
     */
    static void fitLinkModel(String name, PluginParameter<ProcessingPipeline> pp, int oc, ProcessingOptimizer opt, List<CuratedTracks.Track> train, List<CuratedTracks.Track> test, ObjectMatcher matcher, String linkFeatureSet) {
        findChoice(pp, "Link Model").setSelectedItem(linkFeatureSet); // in the current mode of the object selection
        AbstractChoiceParameter<?, ?> vd = findChoice(pp, "Vector Difference"); // only with the spot vector features
        if (vd != null) vd.setSelectedItem(System.getProperty("ilp.vectorDiff", "PER_COMPONENT")); // NORM: |delta vector| and its square; PER_COMPONENT: |delta| per component (hand-crafted vector: former behaviour)
        log(name, "link features: " + linkFeatureSet + (linkFeatureSet.endsWith("VECTOR") ? ", vector difference: " + System.getProperty("ilp.vectorDiff", "PER_COMPONENT") : ""));
        bacmman.plugins.plugins.trackers.DistanceTracker[] lastTracker = new bacmman.plugins.plugins.trackers.DistanceTracker[1];
        List<double[]>[] X = new List[]{new ArrayList<>(), new ArrayList<>()};
        List<Boolean>[] y = new List[]{new ArrayList<>(), new ArrayList<>()};
        boolean metric = Boolean.getBoolean("ilp.linkMetric"); // learned linear metric on the spot features (see fitLinearMetric)
        List<double[]>[] FA = new List[]{new ArrayList<>(), new ArrayList<>()}, FB = new List[]{new ArrayList<>(), new ArrayList<>()};
        for (int k = 0; k < 2; ++k) {
            List<CuratedTracks.Track> tracks = k == 0 ? train : test;
            ProcessingOptimizer o = k == 0 ? opt : new ProcessingOptimizer(pp, oc, test);
            bacmman.plugins.plugins.trackers.DistanceTracker tracker = (bacmman.plugins.plugins.trackers.DistanceTracker) ((bacmman.plugins.ProcessingPipelineWithTracking<?, ?>) pp.instantiatePlugin()).getTracker();
            lastTracker[0] = tracker;
            for (CuratedTracks.Track t : tracks) {
                synchronized (t) {
                    bacmman.processing.optimization.CuratedSample s = o.candidateSamples(Collections.singletonList(t)).get(0);
                    Map<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject> toGt = new HashMap<>();
                    s.groundTruth.forEach((fr, gt) -> {
                        List<bacmman.data_structure.SegmentedObject> r = s.result.get(fr);
                        if (r != null && !r.isEmpty()) for (ObjectMatcher.Match<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject> m : matcher.match(gt, r, bacmman.data_structure.SegmentedObject::getRegion, bacmman.data_structure.SegmentedObject::getRegion)) toGt.put(m.result, m.groundTruth);
                    });
                    Set<bacmman.data_structure.SegmentedObject> inScope = s.result.values().stream().flatMap(List::stream).collect(java.util.stream.Collectors.toSet());
                    Set<bacmman.data_structure.SegmentedObject> gtAll = s.groundTruth.values().stream().flatMap(List::stream).collect(java.util.stream.Collectors.toSet());
                    Set<bacmman.data_structure.SegmentedObject> detected = new HashSet<>(toGt.values());
                    Map<bacmman.data_structure.SegmentedObject, double[]> sfE = metric ? tracker.spotFeatures(oc, t.parentTrack) : null;
                    for (Object[] l : tracker.candidateLinks(oc, t.parentTrack)) {
                        bacmman.data_structure.SegmentedObject a = (bacmman.data_structure.SegmentedObject) l[0], b = (bacmman.data_structure.SegmentedObject) l[1];
                        if (!inScope.contains(a) || !inScope.contains(b)) continue;
                        if (metric) {
                            FA[k].add(sfE.get(a));
                            FB[k].add(sfE.get(b));
                        }
                        X[k].add((double[]) l[2]);
                        y[k].add(curatedPath(toGt.get(a), toGt.get(b), gtAll, detected));
                    }
                }
            }
        }
        String[] names = lastTracker[0].linkFeatureNames(); // depends on the vector difference and on the dimension of the vector of the spot model plugin
        double l2 = Double.parseDouble(System.getProperty("ilp.modelL2", "1"));
        bacmman.processing.optimization.LogisticModel model = bacmman.processing.optimization.LogisticModel.fit(names, X[0], y[0], l2);
        List<double[]>[] Xd = new List[]{X[0].stream().map(x -> new double[]{x[0], x[1], x[2]}).collect(java.util.stream.Collectors.toList()), X[1].stream().map(x -> new double[]{x[0], x[1], x[2]}).collect(java.util.stream.Collectors.toList())};
        bacmman.processing.optimization.LogisticModel dModel = bacmman.processing.optimization.LogisticModel.fit(new String[]{"distance", "distance^2", "gap"}, Xd[0], y[0], l2);
        log(name, "link probability model: " + model);
        for (int k = 0; k < 2; ++k) log(name, String.format("link probability model, %s candidate links: %d (true %d): features: log-likelihood %.4f AUC %.4f | distance and gap alone: log-likelihood %.4f AUC %.4f", k == 0 ? "training" : "test", X[k].size(), y[k].stream().filter(v -> v).count(), model.meanLogLikelihood(X[k], y[k]), model.auc(X[k], y[k]), dModel.meanLogLikelihood(Xd[k], y[k]), dModel.auc(Xd[k], y[k])));
        if (metric) { // link model where the spot vector is a linear projection v = W z of the standardized spot features, W fitted on the training candidate links with the pair loss sigmoid(w0 - |W (za - zb)|²) (the spot logistic model and W have no shared parameter: fitting them jointly is fitting them separately)
            int D = Integer.getInteger("ilp.linkMetricDim", 4);
            double[][] W = fitLinearMetric(FA[0], FB[0], y[0], D, name);
            double[][] ms = meanSd(FA[0], FB[0]);
            List<double[]>[] Xm = new List[2];
            for (int k = 0; k < 2; ++k) {
                Xm[k] = new ArrayList<>();
                for (int i = 0; i < X[k].size(); ++i) {
                    double n2 = metricSq(W, FA[k].get(i), FB[k].get(i), ms);
                    double[] x = X[k].get(i);
                    Xm[k].add(new double[]{x[0], x[1], x[2], x[3], x[4], x[5], Math.sqrt(n2), n2});
                }
            }
            bacmman.processing.optimization.LogisticModel mm = bacmman.processing.optimization.LogisticModel.fit(new String[]{"distance", "distance^2", "gap", "source log-odds", "target log-odds", "min log-odds", "|W delta|", "|W delta|^2"}, Xm[0], y[0], l2);
            for (int k = 0; k < 2; ++k) log(name, String.format("link probability model with learned metric (D=%d), %s candidate links: log-likelihood %.4f AUC %.4f", D, k == 0 ? "training" : "test", mm.meanLogLikelihood(Xm[k], y[k]), mm.auc(Xm[k], y[k])));
            if (Boolean.getBoolean("ilp.linkMetricUse")) { // the tracker uses the learned spot vector: projection set, NORM vector difference, link model = this model
                ((TextParameter) findByName(pp, "Vector Projection")).setValue(bacmman.plugins.plugins.trackers.DistanceTracker.vectorProjectionToJSON(ms[0], ms[1], W));
                findChoice(pp, "Vector Difference").setSelectedItem("NORM");
                bacmman.processing.optimization.LogisticModelParameter.setModel((bacmman.processing.optimization.LogisticModelGroup) findByName(pp, "Link Logistic Model"), mm);
                log(name, "link model with the learned metric set in the tracker");
                return;
            }
        }
        log(name, "link probability model JSON: " + model.toJSON().toJSONString());
        bacmman.processing.optimization.LogisticModelParameter.setModel((bacmman.processing.optimization.LogisticModelGroup) findByName(pp, "Link Logistic Model"), model);
    }

    /** @return whether curated object {@param gb} follows {@param ga} by curated links, possibly through curated objects that are not detected */
    static boolean curatedPath(bacmman.data_structure.SegmentedObject ga, bacmman.data_structure.SegmentedObject gb, Set<bacmman.data_structure.SegmentedObject> gtAll, Set<bacmman.data_structure.SegmentedObject> detected) {
        if (ga == null || gb == null || gb.getFrame() <= ga.getFrame()) return false;
        Deque<bacmman.data_structure.SegmentedObject> queue = new ArrayDeque<>(Collections.singleton(ga));
        Set<bacmman.data_structure.SegmentedObject> seen = new HashSet<>();
        while (!queue.isEmpty()) {
            bacmman.data_structure.SegmentedObject c = queue.poll();
            for (bacmman.data_structure.SegmentedObject n : (Iterable<bacmman.data_structure.SegmentedObject>) bacmman.data_structure.SegmentedObjectEditor.getNext(c)::iterator) {
                if (!gtAll.contains(n) || !seen.add(n) || n.getFrame() > gb.getFrame()) continue;
                if (n == gb) return true;
                if (!detected.contains(n) && n.getFrame() < gb.getFrame()) queue.add(n); // missed curated object: the path continues across it
            }
        }
        return false;
    }

    static volatile Map<ParameterSpec, Double> referenceCandidates = Collections.emptyMap();
    /** transform of the candidates of the evaluations (see {@link ProcessingOptimizer#setCandidateTransform}), e.g. oracle qualities */
    static volatile java.util.function.Consumer<CuratedTracks.Track> candidateTransform;

    /**
     * @return transform that sets the quality of each candidate to the log-odds of {@param p} if it matches a curated object, of 1 - {@param p} otherwise (oracle spot probability, with a quality threshold 0 and a quality slope 1)
     */
    static java.util.function.Consumer<CuratedTracks.Track> oracleTransform(int oc, ObjectMatcher matcher, double p) {
        double l = Math.log(p / (1 - p));
        return t -> {
            bacmman.processing.optimization.CuratedSample s = t.sample(oc);
            Set<bacmman.data_structure.SegmentedObject> matched = new HashSet<>();
            s.groundTruth.forEach((f, gt) -> {
                List<bacmman.data_structure.SegmentedObject> r = s.result.get(f);
                if (r != null && !r.isEmpty()) for (ObjectMatcher.Match<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject> m : matcher.match(gt, r, bacmman.data_structure.SegmentedObject::getRegion, bacmman.data_structure.SegmentedObject::getRegion)) matched.add(m.result);
            });
            for (bacmman.data_structure.SegmentedObject p0 : t.parentTrack) {
                java.util.stream.Stream<bacmman.data_structure.SegmentedObject> children = p0.getChildren(oc);
                if (children != null) children.forEach(o -> o.getRegion().setQuality(matched.contains(o) ? l : -l)); // objects out of the curated scope: unlikely
            }
        };
    }

    static ObjectiveScore evaluateWithMetrics(PluginParameter<ProcessingPipeline> pp, int oc, List<CuratedTracks.Track> tracks, java.util.function.BiConsumer<List<bacmman.processing.optimization.CuratedSample>, bacmman.processing.tracking_evaluation.ObjectMatcher> inspect) {
        ProcessingOptimizer opt = new ProcessingOptimizer(pp, oc, tracks).setReferenceCandidates(referenceCandidates).setCandidateTransform(candidateTransform);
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
