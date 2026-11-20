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
 * The tracker of the pipeline must run segmentation and tracking separately ({@link bacmman.plugins.TrackerSegmenterSteps}). Track post-filters are not applied.
 */
public class ProcessingOptimizer {
    final PluginParameter<ProcessingPipeline> pipeline;
    final int objectClassIdx;
    final List<CuratedTracks.Track> tracks;
    SegmentationObjective segmentationObjective;
    TrackingObjective trackingObjective;
    int maxEvaluations = 60;
    Consumer<String> logger = s -> {};
    /** linking-stage parameters whose change requires to segment again */
    final Set<ParameterSpec> resegment = new HashSet<>();
    final Map<CuratedTracks.Track, Map<SegmentedObject, List<Region>>> candidates = new HashMap<>();
    String candidatesKey;

    /**
     * @param pipeline processing pipeline of the object class: a copy is optimized
     * @param tracks curated tracks used for optimization
     */
    public ProcessingOptimizer(PluginParameter<ProcessingPipeline> pipeline, int objectClassIdx, List<CuratedTracks.Track> tracks) {
        this.pipeline = pipeline.duplicate();
        this.objectClassIdx = objectClassIdx;
        this.tracks = tracks;
        if (!ProcessingSteps.supported(this.pipeline.instantiatePlugin())) throw new IllegalArgumentException("The tracker of the processing pipeline cannot run segmentation and tracking separately");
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
        return null;
    }

    public ProcessingOptimizer setMaxEvaluations(int maxEvaluations) {
        this.maxEvaluations = maxEvaluations;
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
        candidates.clear();
        OptimizationContext.start();
        try {
            return search(specs, "segmentation stage", () -> evaluateSegmentation(tracks));
        } finally {
            OptimizationContext.stop();
        }
    }

    // ---------- linking stage ----------

    /**
     * Declares linking-stage parameters that change the segmentation step (e.g. a minimal quality applied after segmentation): the tracks are segmented again when their values change
     */
    public ProcessingOptimizer setResegment(Collection<ParameterSpec> specs) {
        resegment.clear();
        resegment.addAll(specs);
        return this;
    }

    String resegmentKey() {
        return resegment.stream().map(s -> {
            bacmman.configuration.parameters.Parameter p = s.get(pipeline);
            return s.getName() + "=" + (p == null ? "" : p.toString());
        }).sorted().collect(Collectors.joining(";"));
    }

    void ensureCandidates(List<CuratedTracks.Track> tracks) {
        String key = resegmentKey();
        if (!key.equals(candidatesKey)) {
            candidates.clear();
            candidatesKey = key;
        }
        List<CuratedTracks.Track> missing = tracks.stream().filter(t -> !candidates.containsKey(t)).collect(Collectors.toList());
        if (missing.isEmpty()) return;
        boolean flush = flushPreFilteredImages();
        Map<CuratedTracks.Track, Map<SegmentedObject, List<Region>>> seg = missing.parallelStream().collect(Collectors.toMap(t -> t, t -> {
            ProcessingPipeline pp = pipeline.instantiatePlugin();
            synchronized (t) {
                ProcessingSteps.segment(pp, objectClassIdx, t.parentTrack, flush);
                return ProcessingSteps.snapshot(t.parentTrack, objectClassIdx);
            }
        }));
        candidates.putAll(seg);
    }

    /**
     * Segments and tracks the tracks with the current parameters of the optimized pipeline (no cached segmentation) and compares the result with the curated objects and links
     */
    public ObjectiveScore evaluatePipeline(List<CuratedTracks.Track> tracks) {
        boolean flush = flushPreFilteredImages();
        return score(tracks, t -> {
            ProcessingPipeline pp = pipeline.instantiatePlugin();
            ProcessingSteps.segment(pp, objectClassIdx, t.parentTrack, flush);
            ProcessingSteps.track(pp, objectClassIdx, t.parentTrack);
        });
    }

    /**
     * Restores the segmentation of the tracks (segmented once with the current segmentation parameters), tracks them with the current parameters of the optimized pipeline and compares the result with the curated objects and links
     */
    public ObjectiveScore evaluateTracking(List<CuratedTracks.Track> tracks) {
        ensureCandidates(tracks);
        return score(tracks, t -> {
            ProcessingPipeline pp = pipeline.instantiatePlugin();
            ProcessingSteps.restore(candidates.get(t), objectClassIdx);
            ProcessingSteps.track(pp, objectClassIdx, t.parentTrack);
        });
    }

    ObjectiveScore score(List<CuratedTracks.Track> tracks, Consumer<CuratedTracks.Track> process) {
        List<CuratedSample> samples = tracks.parallelStream().map(t -> {
            synchronized (t) {
                process.accept(t);
                return t.sample(objectClassIdx);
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
     * Search over optimized specifications: each combination of choices (choice specifications that are active given previous choices) is explored, and numerical specifications active for this combination are optimized by compass search (at most maxEvaluations evaluations per combination). The best combination and values are set in the optimized pipeline.
     * @param objective evaluation of the current parameters (minimized)
     */
    List<CompassSearch.Evaluation> search(List<ParameterSpec> specs, String stage, java.util.function.Supplier<ObjectiveScore> objective) {
        List<ParameterSpec> opt = specs.stream().filter(ParameterSpec::isOptimized).collect(Collectors.toList());
        List<ParameterSpec> derived = specs.stream().filter(ParameterSpec::isDerived).collect(Collectors.toList());
        optimizedSpecs.addAll(derived);
        java.util.function.Supplier<ObjectiveScore> obj = objective;
        objective = () -> {
            derived.forEach(d -> d.applyDerived(pipeline));
            return obj.get();
        };
        optimizedSpecs.addAll(opt);
        // initial values of numerical parameters (restored at the start of each combination)
        Map<ParameterSpec, Double> initial = new HashMap<>();
        for (ParameterSpec s : opt) if (s.isActive(pipeline) && !s.isChoice(pipeline)) initial.put(s, s.resolve(pipeline).getDoubleValue());
        List<CompassSearch.Evaluation> history = new ArrayList<>();
        Map<ParameterSpec, Object> best = new LinkedHashMap<>();
        double[] bestScore = new double[]{Double.POSITIVE_INFINITY};
        explore(opt, 0, new LinkedHashMap<>(), initial, stage, objective, history, best, bestScore);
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
        for (ParameterSpec s : numeric) if (initial.containsKey(s)) s.resolve(pipeline).setValue(initial.get(s));
        String prefix = stage + (choices.isEmpty() ? "" : " " + describe(new LinkedHashMap<>(choices)));
        double score;
        if (numeric.isEmpty()) {
            ObjectiveScore r = objective.get();
            score = r.value;
            logger.accept(prefix + ": " + r);
            history.add(new CompassSearch.Evaluation(new double[0], score));
        } else {
            List<TunableParameter> params = numeric.stream().map(s -> s.tunable(pipeline)).collect(Collectors.toList());
            List<CompassSearch.Evaluation> h = new CompassSearch(params).setMaxEvaluations(maxEvaluations).setLogger(m -> logger.accept(prefix + ": " + m)).minimize(p -> {
                ObjectiveScore r = objective.get();
                logger.accept(prefix + ": " + p + " -> " + r);
                return r.value;
            });
            history.addAll(h);
            score = h.get(h.size() - 1).score; // compass search sets the best values
        }
        if (score < bestScore[0]) {
            bestScore[0] = score;
            best.clear();
            best.putAll(choices);
            for (ParameterSpec s : numeric) best.put(s, s.resolve(pipeline).getDoubleValue());
        }
    }

    static String describe(Map<ParameterSpec, ?> values) {
        return values.entrySet().stream().map(e -> e.getKey().getName() + "=" + e.getValue()).collect(Collectors.joining(", "));
    }

    // ---------- utils ----------

    final Set<ParameterSpec> optimizedSpecs = new HashSet<>();

    /**
     * Pre-filtered images are kept between evaluations unless optimized parameters lie outside the tracker (e.g. pre-filters)
     */
    boolean flushPreFilteredImages() {
        ProcessingPipeline pp = pipeline.instantiatePlugin();
        if (!(pp instanceof bacmman.plugins.ProcessingPipelineWithTracking)) return true;
        String trackerName = null;
        for (bacmman.configuration.parameters.Parameter c : pipeline.getChildren()) if (c instanceof PluginParameter && bacmman.plugins.Tracker.class.isAssignableFrom(((PluginParameter<?>) c).getPluginType())) trackerName = c.getName();
        if (trackerName == null) return true;
        for (ParameterSpec s : optimizedSpecs) if (!s.getPath().get(0).equals(trackerName)) return true;
        return false;
    }
}
