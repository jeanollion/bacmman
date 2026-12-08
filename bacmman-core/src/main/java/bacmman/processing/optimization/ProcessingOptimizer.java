package bacmman.processing.optimization;

import bacmman.configuration.parameters.PluginParameter;
import bacmman.data_structure.ProcessingSteps;
import bacmman.data_structure.Region;
import bacmman.data_structure.SegmentedObject;
import bacmman.plugins.*;
import bacmman.plugins.plugins.optimization.AOGMObjective;
import bacmman.plugins.plugins.optimization.SegmentationAccuracyObjective;

import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Optimization of the parameters of the processing pipeline of an object class on curated data, in two separate stages:
 * <ol>
 *     <li>segmentation: segmentation parameters are optimized for a {@link SegmentationObjective} that depends on the objects: e.g. sensitivity and specificity relaxed by quality for spots, over- / under-segmentation and contours for cells. The default criterion is given by the tracker / segmenter ({@link OptimizationObjectiveProvider}) and can be changed</li>
 *     <li>linking: with the segmentation fixed (segmented once, and restored before each evaluation), linking and object-selection parameters are optimized for a {@link TrackingObjective} (default: AOGM) with respect to the curated objects and links</li>
 * </ol>
 * The optimizer works on a copy of the processing pipeline: the configuration is only changed by {@link #apply}. The user chooses the optimized parameters ({@link ParameterSpec}) and their ranges; other parameters keep their configured values.
 * Supported pipelines: see {@link ProcessingSteps} (segmentation then tracking, segmentation only, or joint segmentation and tracking: see {@link #optimizeJoint}). Track post-filters are not applied.
 * The search algorithm is a plugin ({@link ParameterSearch}, default: compass search). The optimization can be cancelled ({@link #cancel}): the best values evaluated so far are kept. Each evaluation is reported to the progress listener ({@link #setProgressListener}).
 */
public class ProcessingOptimizer {
    final PluginParameter<ProcessingPipeline> pipeline;
    final int objectClassIdx;
    final List<CuratedTracks.Track> tracks;
    SegmentationObjective segmentationObjective;
    TrackingObjective trackingObjective;
    int maxEvaluations = 60;
    double minRelativeImprovement = 0;
    Consumer<String> logger = s -> {};
    ParameterSearch parameterSearch;
    Consumer<Progress> progressListener;
    volatile boolean cancelled;
    int evaluationCount;
    /** linking-stage parameters whose change requires to segment again */
    final Set<ParameterSpec> resegment = new HashSet<>();
    final Map<CuratedTracks.Track, Map<SegmentedObject, List<Region>>> candidates = new HashMap<>();
    String candidatesKey;
    /** values of segmentation parameters of the reference candidates (see {@link #setReferenceCandidates}) */
    final Map<ParameterSpec, Double> referenceOverrides = new LinkedHashMap<>();
    final Map<CuratedTracks.Track, Map<Integer, List<SegmentedObject>>> referenceCandidates = new java.util.concurrent.ConcurrentHashMap<>();
    /** linking-stage parameters applied as minimal qualities of the candidates (see {@link #setQualityFilter}) */
    final List<ParameterSpec> qualityFilter = new ArrayList<>();
    /** values of segmentation parameters of the permissive segmentation from which missed objects are injected (see {@link #setInjectedCandidates}) */
    final Map<ParameterSpec, Double> injectionOverrides = new LinkedHashMap<>();
    bacmman.processing.tracking_evaluation.ObjectMatcher injectionMatcher;
    /** injected regions of the candidates of each track (identity) */
    final Map<CuratedTracks.Track, Set<Region>> injected = new HashMap<>();

    /**
     * @param pipeline processing pipeline of the object class: a copy is optimized
     * @param tracks curated tracks used for optimization
     */
    public ProcessingOptimizer(PluginParameter<ProcessingPipeline> pipeline, int objectClassIdx, List<CuratedTracks.Track> tracks) {
        this.pipeline = pipeline.duplicate();
        this.objectClassIdx = objectClassIdx;
        this.tracks = tracks;
        if (!ProcessingSteps.supported(this.pipeline.instantiatePlugin())) throw new IllegalArgumentException("The segmentation and tracking steps of the processing pipeline cannot be run separately");
        for (CuratedTracks.Track t : tracks) monitor.register(t.parentTrack); // cancellation within an evaluation, progress of an evaluation
    }

    /** within a search, cancellation stops the current evaluation (see {@link EvaluationMonitor}); evaluations outside a search (e.g. on evaluation data after a cancellation) are completed */
    volatile boolean searching;
    final EvaluationMonitor monitor = new EvaluationMonitor(() -> cancelled && searching);

    /** @param listener receives the progress within the current evaluation (e.g. frames segmented, step of the tracking) */
    public ProcessingOptimizer setDetailListener(Consumer<String> listener) {
        monitor.setListener(listener);
        return this;
    }

    /**
     * @return how segmentation and tracking steps of the pipeline are run: e.g. {@link ProcessingSteps.MODE#JOINT}: only {@link #optimizeJoint} is relevant
     */
    public ProcessingSteps.MODE getMode() {
        return ProcessingSteps.getMode(pipeline.instantiatePlugin());
    }

    /**
     * Progress of an optimization, reported after each evaluation
     */
    public static class Progress {
        public final String stage;
        /** number of evaluations since the optimizer was created, number of evaluations of the current stage */
        public final int evaluation, stageEvaluation;
        public final ObjectiveScore score;
        /** best score of the current stage */
        public final double bestScore;
        /** values of the optimized parameters (name: value or choice) */
        public final Map<String, Object> values;
        /** evaluation of the configuration at the start of the stage (reference: a configuration is better if its score is lower) */
        public boolean initial;
        /** values of the optimized parameters by path in the processing chain (see {@link ParameterSpec#getPath()}); null when unknown (e.g. progress read from the history of a remote run) */
        public Map<List<String>, Object> pathValues;

        /** separator of the elements of the path of a parameter in the keys of {@link #values} */
        public static final String PATH_SEPARATOR = " › ";

        /** @return key of a parameter in {@link #values} (also in history.csv): its path in the processing chain */
        public static String key(List<String> path) {
            return String.join(PATH_SEPARATOR, path);
        }

        /** @return path of a key of {@link #values} (a key without separator is a parameter name, e.g. history of an earlier version: null) */
        public static List<String> path(String key) {
            return key.contains(PATH_SEPARATOR) ? Arrays.asList(key.split(java.util.regex.Pattern.quote(PATH_SEPARATOR))) : null;
        }

        Progress(String stage, int evaluation, int stageEvaluation, ObjectiveScore score, double bestScore, Map<String, Object> values) {
            this.stage = stage;
            this.evaluation = evaluation;
            this.stageEvaluation = stageEvaluation;
            this.score = score;
            this.bestScore = bestScore;
            this.values = values;
        }

        @Override
        public String toString() {
            return stage + " #" + stageEvaluation + ": " + score + " (best " + bestScore + ") " + values;
        }
    }

    /**
     * @param search search algorithm (default: {@link bacmman.plugins.plugins.optimization.CompassParameterSearch})
     */
    public ProcessingOptimizer setParameterSearch(ParameterSearch search) {
        this.parameterSearch = search;
        return this;
    }

    public ParameterSearch getParameterSearch() {
        if (parameterSearch == null) parameterSearch = new bacmman.plugins.plugins.optimization.CompassParameterSearch();
        return parameterSearch;
    }

    public ProcessingOptimizer setProgressListener(Consumer<Progress> listener) {
        this.progressListener = listener;
        return this;
    }

    /**
     * Cancels the running optimization: the current evaluation finishes, and the best values evaluated so far are set
     */
    public void cancel() {
        cancelled = true;
    }

    public boolean isCancelled() {
        return cancelled;
    }

    /**
     * Allows a cancelled optimizer to run again (e.g. continuous optimization)
     */
    public void resetCancel() {
        cancelled = false;
    }

    /**
     * @return the optimized copy of the processing pipeline: specifications ({@link ParameterSpec}) refer to this tree
     */
    public PluginParameter<ProcessingPipeline> getPipeline() {
        return pipeline;
    }

    /**
     * @param objective criterion of the segmentation stage. Default: given by the tracker of the pipeline if it implements {@link OptimizationObjectiveProvider}, otherwise {@link SegmentationAccuracyObjective}
     */
    public ProcessingOptimizer setSegmentationObjective(SegmentationObjective objective) {
        this.segmentationObjective = objective;
        return this;
    }

    /**
     * @param objective criterion of the linking stage. Default: given by the tracker of the pipeline if it implements {@link OptimizationObjectiveProvider}, otherwise {@link AOGMObjective}
     */
    public ProcessingOptimizer setTrackingObjective(TrackingObjective objective) {
        this.trackingObjective = objective;
        return this;
    }

    public SegmentationObjective getSegmentationObjective() {
        if (segmentationObjective == null) {
            OptimizationObjectiveProvider p = provider();
            if (p != null) segmentationObjective = p.getSegmentationObjective();
            if (segmentationObjective == null) segmentationObjective = new SegmentationAccuracyObjective();
        }
        return segmentationObjective;
    }

    public TrackingObjective getTrackingObjective() {
        if (trackingObjective == null) {
            OptimizationObjectiveProvider p = provider();
            if (p != null) trackingObjective = p.getTrackingObjective();
            if (trackingObjective == null) trackingObjective = new AOGMObjective();
        }
        return trackingObjective;
    }

    OptimizationObjectiveProvider provider() {
        ProcessingPipeline pp = pipeline.instantiatePlugin();
        if (pp instanceof ProcessingPipelineWithTracking) {
            Tracker t = ((ProcessingPipelineWithTracking<?, ?>) pp).getTracker();
            if (t instanceof OptimizationObjectiveProvider) return (OptimizationObjectiveProvider) t;
        }
        if (pp instanceof bacmman.plugins.plugins.processing_pipeline.ProcessingPipelineWithSegmenter) {
            Segmenter seg = ((bacmman.plugins.plugins.processing_pipeline.ProcessingPipelineWithSegmenter) pp).getSegmenter();
            if (seg instanceof OptimizationObjectiveProvider) return (OptimizationObjectiveProvider) seg;
        }
        return null;
    }

    double scoreTolerance = 0;

    /**
     * @param tolerance score differences smaller than this are not significant: after each search, the values are moved to the center of the region of evaluations whose score is within this tolerance of the best one (stable values, away from the edges of the region), see {@link #centerOnPlateau}. 0: the best evaluation is kept
     */
    public ProcessingOptimizer setScoreTolerance(double tolerance) {
        this.scoreTolerance = tolerance;
        return this;
    }

    public double getScoreTolerance() {
        return scoreTolerance;
    }

    /** @param maxEvaluations maximal number of evaluations per combination of choices; 0: automatic, depending on the number of parameters (see {@link OptimizationSettings#automaticEvaluations}) */
    public ProcessingOptimizer setMaxEvaluations(int maxEvaluations) {
        this.maxEvaluations = maxEvaluations;
        return this;
    }

    /**
     * @param minRelativeImprovement see {@link CompassSearch#setMinRelativeImprovement}
     */
    public ProcessingOptimizer setMinRelativeImprovement(double minRelativeImprovement) {
        this.minRelativeImprovement = minRelativeImprovement;
        return this;
    }

    public ProcessingOptimizer setLogger(Consumer<String> logger) {
        this.logger = logger;
        return this;
    }

    /**
     * Copies the parameters of the optimized pipeline to {@param target} (e.g. the processing pipeline of the object class in the experiment)
     */
    public void apply(PluginParameter<ProcessingPipeline> target) {
        target.setContentFrom(pipeline);
    }

    // ---------- segmentation stage ----------

    /**
     * Segments the tracks with the current parameters of the optimized pipeline and evaluates the segmentation with the segmentation objective
     */
    public ObjectiveScore evaluateSegmentation(List<CuratedTracks.Track> tracks) {
        boolean flush = flushPreFilteredImages();
        List<CuratedSample> samples = tracks.parallelStream().map(t -> {
            ProcessingPipeline pp = pipeline.instantiatePlugin();
            synchronized (t) {
                ProcessingSteps.segment(pp, objectClassIdx, t.parentTrack, flush);
                return t.sample(objectClassIdx);
            }
        }).collect(Collectors.toList());
        return getSegmentationObjective().evaluate(samples);
    }

    /**
     * Optimizes the segmentation parameters {@param specs} (stage 1). Best values are set in the optimized pipeline.
     * @return evaluation history (the last one is the best)
     */
    public List<CompassSearch.Evaluation> optimizeSegmentation(List<ParameterSpec> specs) {
        clearCandidates();
        OptimizationContext.start();
        try {
            return search(specs, "segmentation stage", () -> evaluateSegmentation(tracks));
        } finally {
            OptimizationContext.stop();
        }
    }

    // ---------- linking stage ----------

    /**
     * Candidate objects attached to the evaluated samples (see {@link CuratedSample#getCandidates()}), which allow tracking objectives to evaluate the tracking step alone (e.g. {@link AOGMObjective} with reference DETECTED) and the selection of objects.
     * By default, candidates are the objects given to the tracking step. With {@param overrides}, candidates are segmented once (per track, until the segmentation stage is run again) with these values of segmentation-step parameters: e.g. a minimal quality of 0, so that objects removed by the minimal quality count as selection errors of the tracking step
     */
    public ProcessingOptimizer setReferenceCandidates(Map<ParameterSpec, Double> overrides) {
        referenceOverrides.clear();
        referenceOverrides.putAll(overrides);
        clearCandidates();
        return this;
    }

    /**
     * Must be called within a lock on {@param t}. Objects of the track are modified when reference candidates are segmented
     * @return reference candidates of {@param t} (in scope), null if no reference overrides are set
     */
    Map<Integer, List<SegmentedObject>> referenceCandidates(CuratedTracks.Track t, boolean flush) {
        if (referenceOverrides.isEmpty()) return null;
        return referenceCandidates.computeIfAbsent(t, tt -> {
            PluginParameter<ProcessingPipeline> ref = pipeline.duplicate();
            referenceOverrides.forEach((spec, v) -> spec.resolve(ref).setValue(v));
            ProcessingSteps.segment(ref.instantiatePlugin(), objectClassIdx, t.parentTrack, flush);
            return t.result(objectClassIdx);
        });
    }

    java.util.function.Consumer<CuratedTracks.Track> candidateTransform;

    /**
     * Diagnostic: {@param transform} is applied to the candidate objects of each track (objects of its parent track) right before the tracking step, e.g. to replace their quality by an oracle value computed from the curated objects
     */
    public ProcessingOptimizer setCandidateTransform(java.util.function.Consumer<CuratedTracks.Track> transform) {
        this.candidateTransform = transform;
        return this;
    }

    /**
     * Declares linking-stage parameters that change the segmentation step: the tracks are segmented again when their values change. A minimal quality applied after segmentation should rather be declared with {@link #setQualityFilter}, that does not segment again
     */
    public ProcessingOptimizer setResegment(Collection<ParameterSpec> specs) {
        resegment.clear();
        resegment.addAll(specs);
        return this;
    }

    /**
     * Declares a linking-stage parameter that is a minimal quality of the objects applied after segmentation (e.g. <em>Min. Spot Quality</em> of a spot tracker: objects whose region quality is lower are removed before tracking).
     * The tracks are segmented once with the lowest value, and candidates whose quality is below the current value are removed when the segmentation is restored, so that changing it does not segment again.
     * Reference candidates (see {@link #setReferenceCandidates}) whose overrides only concern this parameter are taken from this segmentation.
     * Several parameters can be given (e.g. a minimal quality and a secondary minimal quality): the minimal quality is the lowest of the values of the active ones
     */
    public ProcessingOptimizer setQualityFilter(ParameterSpec... minQuality) {
        qualityFilter.clear();
        qualityFilter.addAll(Arrays.asList(minQuality));
        clearCandidates();
        return this;
    }

    boolean isQualityFilter(ParameterSpec s) {
        return qualityFilter.stream().anyMatch(q -> q.getPath().equals(s.getPath()));
    }

    /** @return current minimal quality of the candidates: lowest value of the active quality filters (see {@link #setQualityFilter}) */
    double minCandidateQuality() {
        return qualityFilter.stream().filter(q -> q.isActive(pipeline)).mapToDouble(q -> q.resolve(pipeline).getDoubleValue()).min().orElse(Double.NEGATIVE_INFINITY);
    }

    /**
     * Option to train the linking stage on candidates that contain (almost) all curated objects, so that it is evaluated independently of the objects missed by the segmentation:
     * the curated objects missed by the segmentation (not matched by a candidate) are injected in the candidates of the linking stage. Injected objects are the objects of a permissive segmentation (with segmentation parameter values {@param permissiveOverrides}, e.g. low seed thresholds) matched with these curated objects, so that their region and quality are given by the segmenter.
     * Curated objects missed even by the permissive segmentation are not injected. Only the linking stage is concerned ({@link #evaluateTracking}); injected objects are not used for the calibration of qualities ({@link #candidateSamples})
     * @param permissiveOverrides values of segmentation parameters of the permissive segmentation; empty: no injection
     * @param matcher matching between curated and candidate objects
     */
    public ProcessingOptimizer setInjectedCandidates(Map<ParameterSpec, Double> permissiveOverrides, bacmman.processing.tracking_evaluation.ObjectMatcher matcher) {
        injectionOverrides.clear();
        injectionOverrides.putAll(permissiveOverrides);
        injectionMatcher = matcher;
        clearCandidates();
        return this;
    }

    void clearCandidates() {
        candidates.clear();
        injected.clear();
        referenceCandidates.clear();
        candidatesKey = null;
    }

    String resegmentKey() {
        return resegment.stream().map(s -> {
            bacmman.configuration.parameters.Parameter p = s.get(pipeline);
            return s.getName() + "=" + (p == null ? "" : p.toString());
        }).sorted().collect(Collectors.joining(";"));
    }

    boolean referenceFromCandidates() {
        return !qualityFilter.isEmpty() && !referenceOverrides.isEmpty() && referenceOverrides.keySet().stream().allMatch(this::isQualityFilter);
    }

    /** @return copy of the optimized pipeline with the given overrides and the lowest minimal quality (see {@link #setQualityFilter}) and the given overrides */
    PluginParameter<ProcessingPipeline> candidatePipeline(Map<ParameterSpec, Double> overrides) {
        PluginParameter<ProcessingPipeline> res = pipeline.duplicate();
        overrides.forEach((spec, v) -> spec.resolve(res).setValue(v));
        if (!qualityFilter.isEmpty()) { // lowest value: that of the reference candidates if given, so that the reference candidates are the segmented candidates
            double lowest = referenceOverrides.entrySet().stream().filter(e -> isQualityFilter(e.getKey())).mapToDouble(Map.Entry::getValue).min().orElse(-Double.MAX_VALUE); // bounded parameters: set to their lower bound
            for (ParameterSpec q : qualityFilter) if (q.get(res) != null) q.resolve(res).setValue(lowest);
        }
        return res;
    }

    void ensureCandidates(List<CuratedTracks.Track> tracks) {
        String key = resegmentKey();
        if (!key.equals(candidatesKey)) {
            clearCandidates();
            candidatesKey = key;
        }
        List<CuratedTracks.Track> missing = tracks.stream().filter(t -> !candidates.containsKey(t)).collect(Collectors.toList());
        if (missing.isEmpty()) return;
        boolean flush = flushPreFilteredImages();
        boolean refFromCand = referenceFromCandidates();
        int[] counts = new int[3]; // curated objects missed by the segmentation, injected, curated objects
        Map<CuratedTracks.Track, Map<SegmentedObject, List<Region>>> seg = missing.parallelStream().collect(Collectors.toMap(t -> t, t -> {
            synchronized (t) {
                ProcessingSteps.segment(candidatePipeline(Collections.emptyMap()).instantiatePlugin(), objectClassIdx, t.parentTrack, flush);
                Map<SegmentedObject, List<Region>> snap = ProcessingSteps.snapshot(t.parentTrack, objectClassIdx);
                if (!injectionOverrides.isEmpty()) {
                    CuratedSample s = t.sample(objectClassIdx);
                    s.setCandidates(s.result);
                    Set<SegmentedObject> detected = s.detectedGroundTruth(injectionMatcher);
                    Map<Integer, List<SegmentedObject>> missed = s.groundTruth.values().stream().flatMap(Collection::stream).filter(o -> !detected.contains(o)).collect(Collectors.groupingBy(SegmentedObject::getFrame));
                    ProcessingSteps.segment(candidatePipeline(injectionOverrides).instantiatePlugin(), objectClassIdx, t.parentTrack, flush);
                    Map<Integer, List<SegmentedObject>> permissive = t.result(objectClassIdx);
                    Set<Region> inj = Collections.newSetFromMap(new IdentityHashMap<>());
                    for (Map.Entry<Integer, List<SegmentedObject>> e : missed.entrySet()) {
                        List<SegmentedObject> c = permissive.get(e.getKey());
                        if (c == null || c.isEmpty()) continue;
                        for (bacmman.processing.tracking_evaluation.ObjectMatcher.Match<SegmentedObject, SegmentedObject> m : injectionMatcher.match(e.getValue(), c, SegmentedObject::getRegion, SegmentedObject::getRegion)) {
                            Region r = m.result.getRegion().duplicate();
                            snap.get(m.result.getParent()).add(r);
                            inj.add(r);
                        }
                    }
                    injected.put(t, inj);
                    synchronized (counts) {
                        counts[0] += missed.values().stream().mapToInt(List::size).sum();
                        counts[1] += inj.size();
                        counts[2] += s.groundTruthCount();
                    }
                }
                if (refFromCand) { // all candidates, injected included, whatever the minimal quality
                    ProcessingSteps.restore(snap, objectClassIdx);
                    referenceCandidates.put(t, t.result(objectClassIdx));
                }
                return snap;
            }
        }));
        candidates.putAll(seg);
        if (!injectionOverrides.isEmpty()) logger.accept(String.format("injected candidates: %d of the %d curated objects missed by the segmentation (curated objects: %d), permissive segmentation: %s", counts[1], counts[0], counts[2], describe(injectionOverrides)));
    }

    /**
     * Restores the candidates of {@param t} (see {@link #ensureCandidates}), without those below the current minimal quality (see {@link #setQualityFilter})
     * @param withInjected whether injected candidates are restored (see {@link #setInjectedCandidates})
     */
    void restoreCandidates(CuratedTracks.Track t, boolean withInjected) {
        Map<SegmentedObject, List<Region>> snap = candidates.get(t);
        Set<Region> inj = injected.getOrDefault(t, Collections.emptySet());
        double minQ = minCandidateQuality();
        if (inj.isEmpty() && qualityFilter.isEmpty()) {
            ProcessingSteps.restore(snap, objectClassIdx);
            return;
        }
        Map<SegmentedObject, List<Region>> filtered = new HashMap<>(snap.size());
        snap.forEach((p, regions) -> filtered.put(p, regions.stream().filter(r -> (withInjected || !inj.contains(r)) && !(r.getQuality() < minQ)).collect(Collectors.toList()))); // same rule as the tracker: removed if quality < minimal quality
        ProcessingSteps.restore(filtered, objectClassIdx);
    }

    /**
     * Segments and tracks the tracks with the current parameters of the optimized pipeline (no cached segmentation) and compares the result with the curated objects and links
     */
    public ObjectiveScore evaluatePipeline(List<CuratedTracks.Track> tracks) {
        boolean flush = flushPreFilteredImages();
        return score(tracks, t -> {
            ProcessingPipeline pp = pipeline.instantiatePlugin();
            Map<Integer, List<SegmentedObject>> ref = referenceCandidates(t, flush);
            ProcessingSteps.segment(pp, objectClassIdx, t.parentTrack, flush);
            Map<Integer, List<SegmentedObject>> cand = ref != null ? ref : t.result(objectClassIdx);
            if (candidateTransform != null) candidateTransform.accept(t);
            ProcessingSteps.track(pp, objectClassIdx, t.parentTrack);
            return cand;
        });
    }

    /**
     * Restores the segmentation of the tracks (segmented once with the current segmentation parameters), tracks them with the current parameters of the optimized pipeline and compares the result with the curated objects and links
     */
    public ObjectiveScore evaluateTracking(List<CuratedTracks.Track> tracks) {
        ensureCandidates(tracks);
        boolean flush = flushPreFilteredImages();
        return score(tracks, t -> {
            ProcessingPipeline pp = pipeline.instantiatePlugin();
            Map<Integer, List<SegmentedObject>> ref = referenceCandidates(t, flush);
            restoreCandidates(t, true);
            Map<Integer, List<SegmentedObject>> cand = ref != null ? ref : t.result(objectClassIdx);
            if (candidateTransform != null) candidateTransform.accept(t);
            ProcessingSteps.track(pp, objectClassIdx, t.parentTrack);
            return cand;
        });
    }

    /**
     * @return candidate objects given to the linking step (segmentation with the current segmentation parameters, see {@link #setResegment}) and curated objects of {@param tracks}
     */
    public List<CuratedSample> candidateSamples(List<CuratedTracks.Track> tracks) {
        ensureCandidates(tracks);
        return tracks.stream().map(t -> {
            synchronized (t) {
                restoreCandidates(t, false);
                return t.sample(objectClassIdx);
            }
        }).collect(Collectors.toList());
    }

    /**
     * Estimates the calibration of object qualities on the candidate objects of the tracks of this optimizer (see {@link QualityCalibration}) and sets it to the plugins of the pipeline that use it ({@link bacmman.plugins.QualityCalibrated}, e.g. a linker)
     * @param matcher matching between curated and candidate objects
     * @return the calibration (null if it could not be estimated)
     */
    public QualityCalibration calibrateQuality(bacmman.processing.tracking_evaluation.ObjectMatcher matcher) {
        QualityCalibration c = QualityCalibration.fit(candidateSamples(tracks), matcher);
        if (c == null || !Double.isFinite(c.q50) || !(c.slope > 0)) {
            logger.accept("quality calibration could not be estimated: " + c);
            return null;
        }
        double ratio = Double.NaN;
        if (getTrackingObjective() instanceof AOGMObjective) {
            bacmman.processing.tracking_evaluation.TrackGraphComparison.Weights w = ((AOGMObjective) getTrackingObjective()).getWeights();
            double fn = w.weights.get(bacmman.processing.tracking_evaluation.TrackGraphComparison.ERROR.FN), fp = w.weights.get(bacmman.processing.tracking_evaluation.TrackGraphComparison.ERROR.FP);
            if (fp > 0) ratio = fn / fp;
        }
        logger.accept(c + (Double.isNaN(ratio) ? "" : ", missed / false object cost ratio of the objective: " + ratio));
        setQualityCalibration(pipeline, c, ratio);
        return c;
    }

    static void setQualityCalibration(bacmman.configuration.parameters.Parameter p, QualityCalibration c, double missedObjectCostRatio) {
        if (p instanceof PluginParameter && ((PluginParameter<?>) p).isOnePluginSet() && bacmman.plugins.QualityCalibrated.class.isAssignableFrom(((PluginParameter<?>) p).getSelectedPluginClass())) {
            PluginParameter pp = (PluginParameter) p;
            bacmman.plugins.Plugin instance = pp.instantiatePlugin();
            ((bacmman.plugins.QualityCalibrated) instance).setQualityCalibration(c.q50, c.slope);
            if (Double.isFinite(missedObjectCostRatio)) ((bacmman.plugins.QualityCalibrated) instance).setMissedObjectCostRatio(missedObjectCostRatio);
            pp.setPlugin(instance);
        }
        if (p instanceof bacmman.configuration.parameters.ContainerParameter) {
            for (Object child : ((bacmman.configuration.parameters.ContainerParameter<?, ?>) p).getChildren()) setQualityCalibration((bacmman.configuration.parameters.Parameter) child, c, missedObjectCostRatio);
        }
    }

    /**
     * @param process processes a track and returns its candidate objects (see {@link CuratedSample#getCandidates()}), or null
     */
    ObjectiveScore score(List<CuratedTracks.Track> tracks, java.util.function.Function<CuratedTracks.Track, Map<Integer, List<SegmentedObject>>> process) {
        List<CuratedSample> samples = tracks.parallelStream().map(t -> {
            synchronized (t) {
                Map<Integer, List<SegmentedObject>> cand = process.apply(t);
                return t.sample(objectClassIdx).setCandidates(cand);
            }
        }).collect(Collectors.toList());
        return getTrackingObjective().evaluate(samples);
    }

    /**
     * Optimizes linking / object selection parameters {@param specs} (stage 2) with the segmentation fixed by the current segmentation parameters. Best values are set in the optimized pipeline.
     * @return evaluation history (the last one is the best)
     */
    public List<CompassSearch.Evaluation> optimizeLinking(List<ParameterSpec> specs) {
        OptimizationContext.start();
        try {
            return search(specs, "linking stage", () -> evaluateTracking(tracks));
        } finally {
            OptimizationContext.stop();
        }
    }

    /**
     * Optimizes {@param specs} with segmentation and tracking run together at each evaluation, scored by the tracking objective. Required when the tracker segments and tracks jointly ({@link ProcessingSteps.MODE#JOINT}); can also be used to optimize segmentation parameters for the tracking result. Best values are set in the optimized pipeline.
     * @return evaluation history (the last one is the best)
     */
    public List<CompassSearch.Evaluation> optimizeJoint(List<ParameterSpec> specs) {
        clearCandidatesForJoint();
        OptimizationContext.start();
        try {
            return search(specs, "joint stage", () -> evaluatePipeline(tracks));
        } finally {
            OptimizationContext.stop();
        }
    }

    void clearCandidatesForJoint() {
        candidates.clear();
        referenceCandidates.clear();
    }

    /**
     * Search over optimized specifications: each combination of choices (choice specifications that are active given previous choices) is explored, and numerical specifications active for this combination are optimized by compass search (at most maxEvaluations evaluations per combination). The best combination and values are set in the optimized pipeline.
     * @param objective evaluation of the current parameters (minimized)
     */
    List<CompassSearch.Evaluation> search(List<ParameterSpec> specs, String stage, java.util.function.Supplier<ObjectiveScore> objective) {
        List<ParameterSpec> opt = specs.stream().filter(ParameterSpec::isOptimized).collect(Collectors.toList());
        List<ParameterSpec> derived = specs.stream().filter(ParameterSpec::isDerived).collect(Collectors.toList());
        optimizedSpecs.clear(); // only parameters of the current stage (see flushPreFilteredImages)
        optimizedSpecs.addAll(derived);
        java.util.function.Supplier<ObjectiveScore> obj = objective;
        int[] stageCount = new int[1];
        double[] stageBest = new double[]{Double.POSITIVE_INFINITY};
        boolean[] initialEvaluation = new boolean[1];
        objective = () -> {
            if (cancelled) throw new OptimizationCancelledException();
            derived.forEach(d -> d.applyDerived(pipeline));
            monitor.startEvaluation(tracks.stream().mapToInt(t -> t.parentTrack.size()).sum());
            ObjectiveScore r;
            try {
                r = obj.get();
            } catch (RuntimeException e) { // cancelled within the evaluation (possibly wrapped, e.g. by a parallel execution)
                OptimizationCancelledException c = EvaluationMonitor.cancellationCause(e);
                if (c != null) throw c;
                throw e;
            }
            ++evaluationCount;
            ++stageCount[0];
            if (r.value < stageBest[0]) stageBest[0] = r.value;
            if (progressListener != null) {
                Map<String, Object> values = new LinkedHashMap<>();
                Map<List<String>, Object> pathValues = new LinkedHashMap<>();
                for (ParameterSpec s : opt) {
                    if (!s.isActive(pipeline)) continue;
                    Object v = s.isChoice(pipeline) ? s.resolveChoice(pipeline).getSelectedItem() : (Object) s.resolve(pipeline).getDoubleValue();
                    values.put(Progress.key(s.getPath()), v); // path: parameters with the same name (e.g. Value of two thresholds) are distinguished
                    pathValues.put(s.getPath(), v);
                }
                Progress p = new Progress(stage, evaluationCount, stageCount[0], r, stageBest[0], values);
                p.pathValues = pathValues;
                p.initial = initialEvaluation[0];
                progressListener.accept(p);
            }
            return r;
        };
        optimizedSpecs.addAll(opt);
        // initial values of numerical parameters (restored at the start of each combination)
        Map<ParameterSpec, Double> initial = new HashMap<>();
        for (ParameterSpec s : opt) if (s.isActive(pipeline) && !s.isChoice(pipeline)) initial.put(s, s.resolve(pipeline).getDoubleValue());
        List<CompassSearch.Evaluation> history = new ArrayList<>();
        Map<ParameterSpec, Object> best = new LinkedHashMap<>();
        double[] bestScore = new double[]{Double.POSITIVE_INFINITY};
        searching = true;
        try {
            if (!opt.isEmpty()) { // configuration at the start: reference score (the result is never worse on the optimization data)
                initialEvaluation[0] = true;
                ObjectiveScore init;
                try {
                    init = objective.get();
                } finally {
                    initialEvaluation[0] = false;
                }
                bestScore[0] = init.value;
                for (ParameterSpec s : opt) {
                    if (!s.isActive(pipeline)) continue;
                    best.put(s, s.isChoice(pipeline) ? s.resolveChoice(pipeline).getSelectedItem() : (Object) s.resolve(pipeline).getDoubleValue());
                }
                logger.accept(stage + ": current configuration: score " + init.value);
            }
            explore(opt, 0, new LinkedHashMap<>(), initial, stage, objective, history, best, bestScore);
        } catch (OptimizationCancelledException e) {
            logger.accept(stage + ": cancelled after " + stageCount[0] + " evaluations");
        } finally {
            searching = false;
        }
        // restore best
        best.forEach((s, v) -> {
            if (v instanceof String) s.resolveChoice(pipeline).setSelectedItem((String) v);
            else if (s.isActive(pipeline)) s.resolve(pipeline).setValue((Double) v);
        });
        derived.forEach(d -> d.applyDerived(pipeline));
        logger.accept(stage + ": best " + describe(best) + " (score " + bestScore[0] + ")");
        return history;
    }

    void explore(List<ParameterSpec> specs, int from, Map<ParameterSpec, String> choices, Map<ParameterSpec, Double> initial, String stage, java.util.function.Supplier<ObjectiveScore> objective, List<CompassSearch.Evaluation> history, Map<ParameterSpec, Object> best, double[] bestScore) {
        if (cancelled) throw new OptimizationCancelledException();
        for (int i = from; i < specs.size(); ++i) {
            ParameterSpec s = specs.get(i);
            if (s.isActive(pipeline) && s.isChoice(pipeline)) {
                for (String c : s.getChoices(pipeline)) {
                    s.resolveChoice(pipeline).setSelectedItem(c);
                    choices.put(s, c);
                    explore(specs, i + 1, choices, initial, stage, objective, history, best, bestScore);
                    choices.remove(s);
                }
                return;
            }
        }
        // leaf: all choices set -> numerical search
        List<ParameterSpec> numeric = specs.stream().filter(s -> s.isActive(pipeline) && !s.isChoice(pipeline)).collect(Collectors.toList());
        List<ParameterSpec> numericAll = numeric;
        numeric = new ArrayList<>(numeric); // influencing parameters first: each pass of the search moves them before the parameters they influence
        numeric.sort(Comparator.comparingInt(s -> numericAll.stream().anyMatch(o -> o.influences(s)) ? 1 : 0));
        for (ParameterSpec s : numeric) if (initial.containsKey(s)) s.resolve(pipeline).setValue(initial.get(s));
        String prefix = stage + (choices.isEmpty() ? "" : " " + describe(new LinkedHashMap<>(choices)));
        double score;
        OptimizationCancelledException cancel = null;
        if (numeric.isEmpty()) {
            ObjectiveScore r = objective.get();
            score = r.value;
            logger.accept(prefix + ": " + r);
            history.add(new CompassSearch.Evaluation(new double[0], score));
        } else {
            List<TunableParameter> params = numeric.stream().map(s -> s.tunable(pipeline)).collect(Collectors.toList());
            for (int i = 0; i < numeric.size(); ++i) for (int j = 0; j < numeric.size(); ++j) if (numeric.get(i).influences(numeric.get(j))) params.get(i).influenced.add(params.get(j));
            if (minRelativeImprovement > 0 && getParameterSearch() instanceof bacmman.plugins.plugins.optimization.CompassParameterSearch) ((bacmman.plugins.plugins.optimization.CompassParameterSearch) getParameterSearch()).setMinRelativeImprovement(minRelativeImprovement);
            List<CompassSearch.Evaluation> leaf = new ArrayList<>(); // evaluations of this leaf, kept if the search is cancelled
            List<CompassSearch.Evaluation> h;
            try {
                java.util.function.ToDoubleFunction<List<TunableParameter>> fn = p -> {
                    ObjectiveScore r = objective.get();
                    logger.accept(prefix + ": " + p + " -> " + r);
                    leaf.add(new CompassSearch.Evaluation(p.stream().mapToDouble(TunableParameter::get).toArray(), r.value));
                    return r.value;
                };
                h = getParameterSearch().minimize(params, fn, maxEvaluations > 0 ? maxEvaluations : OptimizationSettings.automaticEvaluations(params.size()), m -> logger.accept(prefix + ": " + m));
                h = centerOnPlateau(params, h, fn, m -> logger.accept(prefix + ": " + m), scoreTolerance);
            } catch (OptimizationCancelledException e) {
                cancel = e;
                h = new ArrayList<>(leaf);
                CompassSearch.Evaluation b = leaf.stream().min(Comparator.comparingDouble(ev -> ev.score)).orElse(null);
                if (b != null) {
                    for (int i = 0; i < params.size(); ++i) params.get(i).set(b.values[i]);
                    h.add(b);
                }
            }
            history.addAll(h);
            score = h.isEmpty() ? Double.POSITIVE_INFINITY : h.get(h.size() - 1).score; // the search sets the best values
            if (cancel == null) warnings(params, h).forEach(w -> logger.accept(prefix + ": warning: " + w));
        }
        if (score < bestScore[0]) {
            bestScore[0] = score;
            best.clear();
            best.putAll(choices);
            for (ParameterSpec s : numeric) best.put(s, s.resolve(pipeline).getDoubleValue());
        }
        if (cancel != null) throw cancel;
    }

    /** distance (in fractions of the ranges, see {@link TunableParameter#toUnit}) below which two near-best evaluations belong to the same region */
    static final double PLATEAU_LINK_DISTANCE = 0.15;

    /**
     * Stable values: the score is often flat around its minimum (e.g. counts of objects do not change for close values of a threshold), so the best evaluation is an arbitrary point of a region of equivalent values, that depends on the search (e.g. the random seed).
     * The values whose score is within {@param scoreTolerance} of the best one form a region: its edges are searched along each parameter from the best values (expansion, then bisection to {@link #PLATEAU_PRECISION}), and each parameter is set to the middle of its edges if the score stays within the tolerance.
     * Evaluations of the search within the tolerance that are not connected to the best one (farther than {@link #PLATEAU_LINK_DISTANCE} from each other) are logged as alternatives.
     * @param history evaluations of the search, the last one being the best (its values are set)
     * @return history, with the evaluation of the center of the region last if it is kept (its values are then set)
     */
    public static List<CompassSearch.Evaluation> centerOnPlateau(List<TunableParameter> params, List<CompassSearch.Evaluation> history, java.util.function.ToDoubleFunction<List<TunableParameter>> score, Consumer<String> log, double scoreTolerance) {
        if (scoreTolerance <= 0 || history.isEmpty() || params.isEmpty()) return history;
        CompassSearch.Evaluation best = history.get(history.size() - 1);
        if (!Double.isFinite(best.score)) return history;
        int n = params.size();
        List<double[]> near = new ArrayList<>(); // unit coordinates, last value: score
        Set<String> seen = new HashSet<>();
        for (CompassSearch.Evaluation e : history) {
            if (!(e.score <= best.score + scoreTolerance) || !seen.add(Arrays.toString(e.values))) continue;
            double[] u = new double[n + 1];
            for (int i = 0; i < n; ++i) u[i] = params.get(i).toUnit(e.values[i]);
            u[n] = e.score;
            near.add(u);
        }
        // regions: single linkage
        int[] region = new int[near.size()];
        Arrays.fill(region, -1);
        int regions = 0;
        for (int s = 0; s < near.size(); ++s) {
            if (region[s] >= 0) continue;
            Deque<Integer> q = new ArrayDeque<>(Collections.singleton(s));
            region[s] = regions;
            while (!q.isEmpty()) {
                int a = q.poll();
                for (int b = 0; b < near.size(); ++b) if (region[b] < 0 && distance(near.get(a), near.get(b), n) < PLATEAU_LINK_DISTANCE) {
                    region[b] = regions;
                    q.add(b);
                }
            }
            ++regions;
        }
        double[] bestU = new double[n];
        for (int i = 0; i < n; ++i) bestU[i] = params.get(i).toUnit(best.values[i]);
        int bestRegion = -1;
        for (int k = 0; k < near.size() && bestRegion < 0; ++k) if (distance(near.get(k), bestU, n) < 1e-12) bestRegion = region[k];
        for (int r = 0; r < regions; ++r) { // alternatives
            if (r == bestRegion) continue;
            double[] a = null;
            for (int k = 0; k < near.size(); ++k) if (region[k] == r && (a == null || near.get(k)[n] < a[n])) a = near.get(k);
            StringBuilder sb = new StringBuilder("alternative values within the score tolerance (" + String.format("%.3g", scoreTolerance) + "), in another region: ");
            for (int i = 0; i < n; ++i) sb.append(params.get(i).name).append('=').append(String.format("%.4g", params.get(i).fromUnit(a[i]))).append(' ');
            log.accept(sb.append("(score ").append(String.format("%.4f", a[n])).append(')').toString());
        }
        // center of the region along each parameter: its edges are searched from the best values (expansion then bisection), the value is set to the middle of the edges
        double tol = best.score + scoreTolerance;
        List<CompassSearch.Evaluation> added = new ArrayList<>();
        double[] cur = bestU.clone();
        java.util.function.Function<double[], Double> eval = u -> {
            double[] v = new double[n];
            for (int i = 0; i < n; ++i) {
                v[i] = params.get(i).fromUnit(u[i]);
                params.get(i).set(v[i]);
            }
            if (!TunableParameter.allValid(params)) return Double.POSITIVE_INFINITY;
            double sc = score.applyAsDouble(params);
            added.add(new CompassSearch.Evaluation(v, sc));
            return sc;
        };
        double curScore = best.score;
        StringBuilder moved = new StringBuilder();
        for (int i = 0; i < n; ++i) {
            double[] edges = new double[2];
            for (int dir = -1; dir <= 1; dir += 2) {
                double in = cur[i], out = Double.NaN, step = PLATEAU_INITIAL_STEP;
                while (true) { // expansion
                    double t = Math.max(0, Math.min(1, in + dir * step));
                    if (t == in) break; // bound reached inside the region
                    double[] u = cur.clone();
                    u[i] = t;
                    if (eval.apply(u) <= tol) {
                        in = t;
                        step *= 2;
                    } else {
                        out = t;
                        break;
                    }
                }
                if (!Double.isNaN(out)) while (Math.abs(out - in) > PLATEAU_PRECISION) { // bisection
                    double m = (in + out) / 2;
                    double[] u = cur.clone();
                    u[i] = m;
                    if (eval.apply(u) <= tol) in = m;
                    else out = m;
                }
                edges[(dir + 1) / 2] = in;
            }
            double c = (edges[0] + edges[1]) / 2;
            if (Math.abs(c - cur[i]) > PLATEAU_PRECISION / 2) {
                double[] u = cur.clone();
                u[i] = c;
                double sc = eval.apply(u);
                if (sc <= tol) {
                    cur = u;
                    curScore = sc;
                    moved.append(String.format("%s: [%.4g%s; %.4g%s] → %.4g ", params.get(i).name, params.get(i).fromUnit(edges[0]), edges[0] <= 0 ? " (bound of the range)" : "", params.get(i).fromUnit(edges[1]), edges[1] >= 1 ? " (bound of the range)" : "", params.get(i).fromUnit(c)));
                    if (edges[0] <= 0 || edges[1] >= 1) moved.append("(no effect up to the bound: the center depends on the range) ");
                }
            }
        }
        double[] values = new double[n];
        for (int i = 0; i < n; ++i) {
            values[i] = params.get(i).fromUnit(cur[i]);
            params.get(i).set(values[i]);
        }
        List<CompassSearch.Evaluation> res = new ArrayList<>(history.subList(0, history.size() - 1));
        res.addAll(added);
        if (moved.length() == 0) {
            res.add(best);
            for (int i = 0; i < n; ++i) params.get(i).set(best.values[i]);
            log.accept(String.format("score tolerance %.3g: the best values are already at the center of the region of equivalent values (%d evaluations)", scoreTolerance, added.size()));
        } else {
            res.add(best);
            res.add(new CompassSearch.Evaluation(values, curScore));
            log.accept(String.format("score tolerance %.3g: values moved to the center of the region of equivalent values (%d evaluations): %s(score %.4f, best %.4f)", scoreTolerance, added.size(), moved, curScore, best.score));
        }
        return res;
    }

    /** initial step and precision of the search of the edges of the region of equivalent values (fractions of the ranges) */
    static final double PLATEAU_INITIAL_STEP = 0.02, PLATEAU_PRECISION = 0.01;

    static double distance(double[] a, double[] b, int n) {
        double d = 0;
        for (int i = 0; i < n; ++i) d += (a[i] - b[i]) * (a[i] - b[i]);
        return Math.sqrt(d);
    }

    /**
     * @return diagnostics of a compass search: best values at a bound of their range (the range may be too narrow), and parameters that never changed the score (no effect in this configuration, e.g. a parameter that depends on another one)
     */
    static List<String> warnings(List<TunableParameter> params, List<CompassSearch.Evaluation> history) {
        List<String> res = new ArrayList<>();
        if (history.isEmpty()) return res;
        CompassSearch.Evaluation best = history.get(history.size() - 1);
        for (int i = 0; i < params.size(); ++i) {
            TunableParameter p = params.get(i);
            double u = p.toUnit(best.values[i]);
            if (u <= 1e-3 || u >= 1 - 1e-3) res.add(p.name + ": best value " + best.values[i] + " is at a bound of its range [" + p.min + "; " + p.max + "]");
            // pairs of evaluations that differ only by this parameter
            int pairs = 0;
            boolean effect = false;
            for (int a = 0; a < history.size() && !effect; ++a) {
                for (int b = a + 1; b < history.size(); ++b) {
                    if (!differOnlyBy(history.get(a).values, history.get(b).values, i)) continue;
                    ++pairs;
                    if (Math.abs(history.get(a).score - history.get(b).score) > 1e-9 * Math.max(1, Math.abs(history.get(a).score))) {
                        effect = true;
                        break;
                    }
                }
            }
            if (!effect && pairs >= 2) res.add(p.name + ": no effect on the score (" + pairs + " evaluations differing only by this parameter)");
        }
        return res;
    }

    static boolean differOnlyBy(double[] a, double[] b, int i) {
        if (a.length != b.length || a[i] == b[i]) return false;
        for (int j = 0; j < a.length; ++j) if (j != i && a[j] != b[j]) return false;
        return true;
    }

    static String describe(Map<ParameterSpec, ?> values) {
        return values.entrySet().stream().map(e -> e.getKey().getName() + "=" + e.getValue()).collect(Collectors.joining(", "));
    }

    // ---------- utils ----------

    final Set<ParameterSpec> optimizedSpecs = new HashSet<>();

    /**
     * Pre-filtered images are kept between evaluations unless optimized parameters of the current stage are parameters of the pre-filters.
     * Pre-filtered images can also be cached on disk for all pre-filter configurations (see {@link PreFilterCache}, {@link #setPreFilterCache})
     */
    boolean flushPreFilteredImages() {
        Set<String> preFilterNames = new HashSet<>();
        for (bacmman.configuration.parameters.Parameter c : pipeline.getChildren()) if (c instanceof bacmman.configuration.parameters.PreFilterSequence || c instanceof bacmman.configuration.parameters.TrackPreFilterSequence) preFilterNames.add(c.getName());
        for (ParameterSpec s : optimizedSpecs) if (preFilterNames.contains(s.getPath().get(0))) return true;
        return false;
    }

    /**
     * Pre-filtered images of the curated tracks of this optimizer are cached on disk by {@param cache} (it must be closed by the caller when the optimization ends)
     */
    public ProcessingOptimizer setPreFilterCache(PreFilterCache cache) {
        if (cache != null) cache.register(tracks);
        return this;
    }

    public List<CuratedTracks.Track> getTracks() {
        return tracks;
    }
}
