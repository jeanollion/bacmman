package bacmman.processing.optimization;

import bacmman.configuration.experiment.ProcessingChain;
import bacmman.configuration.parameters.ContainerParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.PluginParameter;
import bacmman.data_structure.ProcessingSteps;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.plugins.*;
import bacmman.plugins.plugins.optimization.AOGMObjective;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * A parameter optimization of the processing chain of an object class, run in the background on curated data ({@link CuratedSetReference}), with the settings of the processing chain ({@link OptimizationSettings}).
 * <ul>
 *     <li>The processing chain is copied when the job starts: the configuration is not modified by the job; results are applied with {@link OptimizationLibrary#apply}</li>
 *     <li>Stages are given by the pipeline ({@link ProcessingSteps#getMode}): segmentation, then tracking with the segmentation fixed (a quality calibration is estimated before tracking if a plugin uses it), or a single joint stage. The run optimizes the stages of {@link OptimizationRun#stages} (all by default), each with its own settings: problem type (objective), search and budget ({@link OptimizationSettings})</li>
 *     <li>Progress is reported after each evaluation; the job can be cancelled (best values so far are kept, status CANCELLED)</li>
 *     <li>The run file, the initial and optimized processing chains and the history are written to the library of the dataset ({@link OptimizationLibrary}); pre-filtered images are cached on disk in the library and deleted when the job ends</li>
 * </ul>
 * The job only depends on its run file and the processing chain: it can be executed headless ({@link OptimizationRunner}).
 */
public class OptimizationJob implements Runnable {
    static final Logger logger = LoggerFactory.getLogger(OptimizationJob.class);
    final MasterDAO<?, ?> db;
    final ProcessingChain chain;
    final OptimizationRun run;
    final OptimizationLibrary library;
    Consumer<ProcessingOptimizer.Progress> progressListener;
    Consumer<String> log = logger::info;
    boolean initialPublished;
    boolean cachePreFilteredImages = true;
    volatile ProcessingOptimizer optimizer;
    volatile boolean cancelled, paused;
    JobControl control;
    long lastStatus;
    PluginParameter<ProcessingPipeline> current;

    /**
     * @param db dataset of the processing chain
     * @param objectClassIdx optimized object class
     * @param curatedSets curated data
     * @param runName name of the run in the library (null: date)
     */
    public OptimizationJob(MasterDAO<?, ?> db, int objectClassIdx, List<CuratedSetReference> curatedSets, String runName) {
        this.db = db;
        this.chain = db.getExperiment().getStructure(objectClassIdx).getProcessingPipelineParameter();
        this.library = new OptimizationLibrary(db.getDatasetDir());
        this.run = new OptimizationRun();
        run.objectClassIdx = objectClassIdx;
        run.objectClass = db.getExperiment().getStructure(objectClassIdx).getName();
        run.dataset = db.getDatasetDir().toAbsolutePath().toString();
        run.name = runName != null ? runName : library.newRunName(run.objectClass);
        run.curatedSets.addAll(curatedSets);
        run.settings.setContentFrom(chain.getOptimizationSettings());
    }

    /**
     * Job of an existing run file (e.g. created on another computer, see {@link OptimizationRunner}): the optimized processing chain is the one of {@param db}, the settings and curated sets are those of the run file
     */
    public OptimizationJob(MasterDAO<?, ?> db, OptimizationRun run) {
        this.db = db;
        int oc = run.objectClass != null ? db.getExperiment().getStructureIdx(run.objectClass) : run.objectClassIdx;
        if (oc < 0) throw new IllegalArgumentException("Object class " + run.objectClass + " not found");
        run.objectClassIdx = oc;
        run.objectClass = db.getExperiment().getStructure(oc).getName();
        this.chain = db.getExperiment().getStructure(oc).getProcessingPipelineParameter();
        this.library = new OptimizationLibrary(db.getDatasetDir());
        this.run = run;
        if (run.name == null) run.name = library.newRunName(run.objectClass);
    }

    public OptimizationRun getRun() {
        return run;
    }

    public OptimizationLibrary getLibrary() {
        return library;
    }

    public OptimizationJob setProgressListener(Consumer<ProcessingOptimizer.Progress> listener) {
        this.progressListener = listener;
        return this;
    }

    public OptimizationJob setLogger(Consumer<String> log) {
        this.log = log;
        return this;
    }

    public OptimizationJob setCachePreFilteredImages(boolean cache) {
        this.cachePreFilteredImages = cache;
        return this;
    }

    public void cancel() {
        cancelled = true;
        paused = false;
        ProcessingOptimizer o = optimizer;
        if (o != null) o.cancel();
    }

    /**
     * Pauses the job after the current evaluation (see {@link #resume})
     */
    public void pause() {
        paused = true;
    }

    public void resume() {
        paused = false;
    }

    public boolean isPaused() {
        return paused;
    }

    /**
     * Applies commands of the control file ({@link JobControl}) and blocks while the job is paused. Called after each evaluation
     */
    void checkControl(ProcessingOptimizer.Progress p) {
        JobControl c = control;
        if (c == null) return;
        applyCommand(c.poll());
        if (paused) {
            writeStatus("paused", p, true);
            while (paused && !cancelled) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    cancel();
                    break;
                }
                applyCommand(c.poll());
            }
            if (!cancelled) writeStatus("running", p, true);
        }
    }

    void applyCommand(JobControl.COMMAND command) {
        if (command == null) return;
        log.accept("command: " + command);
        switch (command) {
            case cancel:
                cancel();
                break;
            case pause:
                pause();
                break;
            case resume:
                resume();
                break;
        }
    }

    void writeStatus(String state, ProcessingOptimizer.Progress p, boolean force) {
        JobControl c = control;
        if (c == null) return;
        long now = System.currentTimeMillis();
        if (!force && now - lastStatus < 1000) return;
        lastStatus = now;
        Map<String, Object> progress = new LinkedHashMap<>();
        if (p != null) {
            progress.put("stage", p.stage);
            progress.put("evaluation", p.evaluation);
            progress.put("stageEvaluation", p.stageEvaluation);
            progress.put("score", p.score.value);
            progress.put("bestScore", p.bestScore);
            progress.put("values", new org.json.simple.JSONObject(p.values));
        }
        try {
            c.writeStatus(state, progress);
        } catch (IOException e) {
            logger.debug("could not write status", e);
        }
    }

    public boolean isCancelled() {
        return cancelled;
    }

    /**
     * @return current best values of the optimized parameters (null before the first stage)
     */
    public Map<List<String>, Object> currentBest() {
        ProcessingOptimizer o = optimizer;
        if (o == null) return null;
        synchronized (run) {
            return new LinkedHashMap<>(run.optimizedValues);
        }
    }

    /**
     * Adds the processing chain at the start of the run to the configuration library of the object class (unless an identical chain is already there), so that it can be restored
     */
    public synchronized void publishInitialChain() {
        if (initialPublished) return;
        initialPublished = true;
        try {
            String existing = library.publishChainIfNew(run.objectClass, run.name + "-initial", "Processing chain at the start of the optimization run " + run.name, chain);
            log.accept(existing == null ? "processing chain at start added to the library of " + run.objectClass + " (" + run.name + "-initial)" : "processing chain at start already in the library of " + run.objectClass + " (" + existing + ")");
        } catch (Exception e) {
            log.accept("could not add the processing chain at start to the library: " + e);
        }
    }

    @Override
    public void run() {
        Map<java.nio.file.Path, MasterDAO<?, ?>> opened = new HashMap<>();
        PreFilterCache cache = null;
        BufferedWriter history = null;
        run.status = OptimizationRun.STATUS.RUNNING;
        run.started = System.currentTimeMillis();
        try {
            // snapshot of the processing chain
            PluginParameter<ProcessingPipeline> pipeline = chain.duplicate();
            library.writeRun(run);
            library.writeProcessingChain(run, OptimizationLibrary.INITIAL_FILE, chain);
            publishInitialChain();
            Path runDir = library.getRunDirectory(run.objectClass, run.name);
            control = new JobControl(runDir).ignoreExistingCommands();
            writeStatus("running", null, true);
            history = Files.newBufferedWriter(runDir.resolve(OptimizationLibrary.HISTORY_FILE), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            history.write("evaluation;stage;stageEvaluation;score;bestScore;values;metrics\n");
            // curated data: each set is used for the segmentation stage, the tracking stage or both
            ProcessingPipeline.PARENT_TRACK_MODE trackMode = ProcessingPipeline.parentTrackMode(pipeline.instantiatePlugin());
            List<CuratedTracks.Track> segTrain = new ArrayList<>(), segTest = new ArrayList<>(), trackTrain = new ArrayList<>(), trackTest = new ArrayList<>();
            for (CuratedSetReference ref : run.curatedSets) {
                CuratedTracks ct = ref.load(db, opened, run.objectClassIdx, trackMode);
                List<CuratedTracks.Track> train = new ArrayList<>(), test = new ArrayList<>();
                switch (ref.role) {
                    case TRAIN:
                        train.addAll(ct.getTracks());
                        break;
                    case TEST:
                        test.addAll(ct.getTracks());
                        break;
                    default:
                        List<List<CuratedTracks.Track>> split = ct.getTracks().size() > 1 ? ct.split() : Arrays.asList(ct.getTracks(), Collections.emptyList());
                        train.addAll(split.get(0));
                        test.addAll(split.get(1));
                }
                if (ref.use.segmentation()) {
                    segTrain.addAll(train);
                    segTest.addAll(test);
                }
                if (ref.use.tracking()) {
                    trackTrain.addAll(train);
                    trackTest.addAll(test);
                }
            }
            OptimizationSettings settings = run.settings;
            ProcessingSteps.MODE mode = ProcessingSteps.getMode(pipeline.instantiatePlugin());
            if (mode == null) throw new IllegalArgumentException("The processing pipeline cannot be optimized");
            boolean joint = mode == ProcessingSteps.MODE.JOINT || run.joint && mode == ProcessingSteps.MODE.SEGMENT_THEN_TRACK; // one stage: segmentation and tracking run together at each evaluation
            boolean segStage = !joint && isSelected(OptimizationHint.STAGE.SEGMENTATION);
            boolean trackStage = mode != ProcessingSteps.MODE.SEGMENT_ONLY && isSelected(OptimizationHint.STAGE.TRACKING);
            // parameters
            List<OptimizationSettings.Resolved> resolved = settings.resolve(pipeline);
            List<ParameterSpec> all = OptimizationSettings.specs(resolved, OptimizationHint.STAGE.ANY);
            List<ParameterSpec> seg = joint ? Collections.emptyList() : OptimizationSettings.specs(resolved, OptimizationHint.STAGE.SEGMENTATION);
            List<ParameterSpec> track = joint ? all : OptimizationSettings.specs(resolved, OptimizationHint.STAGE.TRACKING);
            segStage = segStage && seg.stream().anyMatch(ParameterSpec::isOptimized);
            if (mode == ProcessingSteps.MODE.SEGMENT_ONLY || !trackStage) {
                if (isSelected(OptimizationHint.STAGE.TRACKING) && mode == ProcessingSteps.MODE.SEGMENT_ONLY && track.stream().anyMatch(ParameterSpec::isOptimized)) log.accept("tracking parameters are not optimized: the pipeline has no tracker");
            }
            trackStage = trackStage && track.stream().anyMatch(ParameterSpec::isOptimized);
            Set<ModelFitting.TASK> fitTasks = settings.fitTasks(pipeline); // fitted models: fitted first, on the curated data
            if (!segStage && !trackStage && fitTasks.isEmpty()) throw new IllegalArgumentException("No parameter selected for optimization in the selected stage(s), and no model selected for fitting");
            if (segStage && segTrain.isEmpty()) throw new IllegalArgumentException("No curated track for the segmentation stage (curated data used for segmentation, role TRAIN or SPLIT)");
            if (trackStage && trackTrain.isEmpty()) throw new IllegalArgumentException("No curated track for the tracking stage (curated data used for tracking, role TRAIN or SPLIT)");
            List<ParameterSpec> optimized = new ArrayList<>();
            if (segStage) optimized.addAll(seg);
            if (trackStage) optimized.addAll(track);
            for (ParameterSpec sp : optimized) if (sp.isOptimized() && sp.isActive(pipeline)) run.initialValues.put(sp.getPath(), OptimizationRun.getValue(sp.get(pipeline)));
            if (cachePreFilteredImages) {
                try {
                    cache = new PreFilterCache(library.getDirectory());
                } catch (IOException e) {
                    log.accept("pre-filtered images will not be cached: " + e.getMessage());
                }
            }
            if (cache != null) {
                int n = configureOptimizationCache(pipeline, cache.getDirectory().resolve("plugins"), new int[1]);
                if (n > 0) log.accept("intermediate results of " + n + " plugin(s) (e.g. predictions) are cached during the run");
            }
            OptimizationProblem segProblem = settings.getProblem(pipeline, OptimizationHint.STAGE.SEGMENTATION), trackProblem = settings.getProblem(pipeline, OptimizationHint.STAGE.TRACKING);
            BufferedWriter h = history;
            PreFilterCache fcache = cache;
            java.util.function.BiFunction<PluginParameter<ProcessingPipeline>, List<CuratedTracks.Track>, ProcessingOptimizer> newOptimizer = (pp, tracks) -> {
                ProcessingOptimizer o = new ProcessingOptimizer(pp, run.objectClassIdx, tracks);
                if (segProblem instanceof SegmentationProblem) o.setSegmentationObjective(((SegmentationProblem) segProblem).getObjective());
                if (trackProblem instanceof TrackingProblem) o.setTrackingObjective(((TrackingProblem) trackProblem).getObjective());
                o.setLogger(log);
                o.setProgressListener(p -> {
                    try {
                        synchronized (h) {
                            h.write(p.evaluation + ";" + p.stage + ";" + p.stageEvaluation + ";" + p.score.value + ";" + p.bestScore + ";" + new org.json.simple.JSONObject(p.values).toJSONString() + ";" + new org.json.simple.JSONObject(p.score.metrics).toJSONString() + "\n");
                            h.flush();
                        }
                    } catch (IOException e) {
                        logger.error("Could not write history", e);
                    }
                    synchronized (run) {
                        run.evaluations = Math.max(run.evaluations, p.evaluation);
                    }
                    if (progressListener != null) progressListener.accept(p);
                    writeStatus("running", p, false);
                    checkControl(p);
                });
                if (fcache != null) o.setPreFilterCache(fcache);
                optimizer = o;
                current = o.getPipeline();
                if (cancelled) o.cancel();
                return o;
            };
            if (!fitTasks.isEmpty()) fitModels(pipeline, fitTasks, segTrain, trackTrain, segProblem, trackProblem);
            log.accept(String.format("optimization of %s: segmentation stage: %s, tracking stage: %s", run.objectClass, segStage ? describe(segTrain, segTest) : "no", trackStage ? describe(trackTrain, trackTest) : "no"));
            PluginParameter<ProcessingPipeline> stagePipeline = pipeline;
            if (segStage) {
                ProcessingOptimizer opt = newOptimizer.apply(stagePipeline, segTrain);
                configureStage(opt, OptimizationHint.STAGE.SEGMENTATION);
                runStage(opt, "segmentation stage", seg, segTest, () -> opt.optimizeSegmentation(seg), tr -> opt.evaluateSegmentation(tr));
                stagePipeline = opt.getPipeline(); // the tracking stage starts from the optimized segmentation
            }
            if (trackStage && !cancelled) {
                ProcessingOptimizer opt = newOptimizer.apply(stagePipeline, trackTrain);
                if (joint) {
                    configureStage(opt, OptimizationHint.STAGE.TRACKING);
                    runStage(opt, "joint stage", track, trackTest, () -> opt.optimizeJoint(track), tr -> opt.evaluatePipeline(tr));
                } else {
                    if (hasQualityCalibrated(opt.getPipeline()) && opt.getTrackingObjective() instanceof AOGMObjective) {
                        QualityCalibration c = opt.calibrateQuality(((AOGMObjective) opt.getTrackingObjective()).getMatcher());
                        if (c != null) {
                            run.calibrationQ50 = c.q50;
                            run.calibrationSlope = c.slope;
                            bacmman.processing.tracking_evaluation.TrackGraphComparison.Weights w = ((AOGMObjective) opt.getTrackingObjective()).getWeights();
                            double fp = w.weights.get(bacmman.processing.tracking_evaluation.TrackGraphComparison.ERROR.FP);
                            if (fp > 0) run.missedObjectCostRatio = w.weights.get(bacmman.processing.tracking_evaluation.TrackGraphComparison.ERROR.FN) / fp;
                        }
                    }
                    configureStage(opt, OptimizationHint.STAGE.TRACKING);
                    runStage(opt, "tracking stage", track, trackTest, () -> opt.optimizeLinking(track), tr -> opt.evaluateTracking(tr));
                }
            }
            recordBest(optimized);
            run.status = cancelled ? OptimizationRun.STATUS.CANCELLED : OptimizationRun.STATUS.DONE;
            ProcessingChain optimizedChain = new ProcessingChain(chain.getName());
            optimizedChain.setContentFrom(chain);
            OptimizationRun.setValues(optimizedChain, run.optimizedValues);
            if (run.calibrationQ50 != null) ProcessingOptimizer.setQualityCalibration(optimizedChain, new QualityCalibration(run.calibrationQ50, run.calibrationSlope, 0, 0, Double.NaN), run.missedObjectCostRatio == null ? Double.NaN : run.missedObjectCostRatio);
            library.writeProcessingChain(run, OptimizationLibrary.PROCESSING_FILE, optimizedChain);
        } catch (Throwable t) {
            logger.error("Optimization failed", t);
            run.status = OptimizationRun.STATUS.FAILED;
            run.message = t.toString();
            log.accept("optimization failed: " + t);
        } finally {
            run.finished = System.currentTimeMillis();
            if (cache != null) cache.close();
            writeStatus(run.status.name().toLowerCase(), null, true);
            if (history != null) try {
                history.close();
            } catch (IOException e) { }
            try {
                library.writeRun(run);
            } catch (IOException e) {
                logger.error("Could not write run file", e);
            }
            if (library.publish(run)) log.accept("optimized processing chain added to the library of " + run.objectClass + " (" + run.name + ")");
            for (MasterDAO<?, ?> o : opened.values()) {
                try {
                    o.clearCache(true, true, true);
                } catch (Throwable t) {
                    logger.debug("error closing dataset", t);
                }
            }
            optimizer = null;
        }
    }

    /**
     * Sets a temporary cache directory (sub-folder of {@param dir}, deleted with the pre-filter cache) to the plugins of {@param p} that can cache intermediate results ({@link bacmman.plugins.OptimizationCacheUser}), so that they are computed once per parent track
     * @return number of plugins that use a cache directory of the run
     */
    static int configureOptimizationCache(Parameter p, Path dir, int[] count) {
        int n = 0;
        if (p instanceof PluginParameter && ((PluginParameter<?>) p).isOnePluginSet() && bacmman.plugins.OptimizationCacheUser.class.isAssignableFrom(((PluginParameter<?>) p).getSelectedPluginClass())) {
            PluginParameter pp = (PluginParameter) p;
            try {
                Path d = dir.resolve(String.valueOf(count[0]++));
                Files.createDirectories(d);
                Files.write(d.resolve(bacmman.plugins.OptimizationCacheUser.PER_DATASET_MARKER), new byte[0]); // curated data may come from several datasets
                bacmman.plugins.OptimizationCacheUser u = (bacmman.plugins.OptimizationCacheUser) pp.instantiatePlugin();
                if (u.setOptimizationCacheDirectory(d)) {
                    pp.setPlugin((bacmman.plugins.Plugin) u);
                    ++n;
                }
            } catch (IOException e) {
                logger.warn("no cache directory for {}", pp.getPluginName(), e);
            }
        }
        if (p instanceof ContainerParameter) for (Object c : ((ContainerParameter<?, ?>) p).getChildren()) n += configureOptimizationCache((Parameter) c, dir, count);
        return n;
    }

    /**
     * @return whether {@param stage} is optimized by this run (all stages if none is specified)
     */
    boolean isSelected(OptimizationHint.STAGE stage) {
        return run.stages.isEmpty() || run.stages.contains(stage) || stage == OptimizationHint.STAGE.ANY;
    }

    /**
     * Search algorithm and budget of {@param stage}
     */
    void configureStage(ProcessingOptimizer opt, OptimizationHint.STAGE stage) {
        ParameterSearch search = run.settings.getSearch(stage);
        opt.setParameterSearch(search);
        Integer max = run.settings.getMaxEvaluations(stage);
        opt.setMaxEvaluations(max == null ? 60 : max);
    }

    static String describe(List<CuratedTracks.Track> train, List<CuratedTracks.Track> test) {
        return String.format("%d curated tracks (%d objects) for optimization, %d for evaluation", train.size(), train.stream().mapToInt(CuratedTracks.Track::groundTruthObjects).sum(), test.size());
    }

    interface Evaluator {
        ObjectiveScore evaluate(List<CuratedTracks.Track> tracks);
    }

    void runStage(ProcessingOptimizer opt, String stage, List<ParameterSpec> specs, List<CuratedTracks.Track> test, java.util.function.Supplier<List<CompassSearch.Evaluation>> optimize, Evaluator evaluate) throws IOException {
        if (opt.isCancelled()) return;
        log.accept(stage + ": " + specs.stream().map(ParameterSpec::toString).collect(Collectors.joining(", ")));
        ObjectiveScore testInitial = test.isEmpty() || opt.isCancelled() ? null : evaluateOn(opt, test, evaluate);
        List<CompassSearch.Evaluation> h = optimize.get();
        if (!h.isEmpty()) {
            run.metrics.computeIfAbsent(stage + "/train", k -> new LinkedHashMap<>()).put("initial", h.get(0).score);
            run.metrics.get(stage + "/train").put("optimized", h.stream().mapToDouble(e -> e.score).min().orElse(Double.NaN));
        }
        recordBest(specs);
        if (!test.isEmpty()) {
            ObjectiveScore testOpt = evaluateOn(opt, test, evaluate);
            Map<String, Double> m = run.metrics.computeIfAbsent(stage + "/test", k -> new LinkedHashMap<>());
            if (testInitial != null) m.put("initial", testInitial.value);
            m.put("optimized", testOpt.value);
            testOpt.metrics.forEach((k, v) -> m.put("optimized/" + k, v));
            log.accept(stage + ": evaluation set: " + (testInitial == null ? "" : testInitial.value + " -> ") + testOpt);
        }
        library.writeRun(run);
    }

    /**
     * evaluates the current parameters of {@param opt} on other tracks (initial values of the stage are those of the pipeline of the optimizer before the search)
     */
    ObjectiveScore evaluateOn(ProcessingOptimizer opt, List<CuratedTracks.Track> tracks, Evaluator evaluate) {
        return evaluate.evaluate(tracks);
    }

    /**
     * Fits the selected models on the curated data (object model: curated data of the segmentation, link model: curated data of the tracking; the other if empty) and stores them in {@param pipeline}, before the stages: the fitted models are recorded as optimized values of the run
     */
    void fitModels(PluginParameter<ProcessingPipeline> pipeline, Set<ModelFitting.TASK> tasks, List<CuratedTracks.Track> segTrain, List<CuratedTracks.Track> trackTrain, OptimizationProblem segProblem, OptimizationProblem trackProblem) {
        bacmman.processing.tracking_evaluation.ObjectMatcher matcher = tasks.contains(ModelFitting.TASK.OBJECT) || tasks.contains(ModelFitting.TASK.LINK) ? ModelFitting.matcher(pipeline, trackProblem, segProblem) : null;
        for (ModelFitting.TASK t : ModelFitting.TASK.values()) {
            if (!tasks.contains(t) || cancelled) continue;
            List<CuratedTracks.Track> tracks = ModelFitting.TASK.OBJECT.equals(t) ? (segTrain.isEmpty() ? trackTrain : segTrain) : (trackTrain.isEmpty() ? segTrain : trackTrain);
            if (tracks.isEmpty()) throw new IllegalArgumentException("No curated track to fit the " + t.name().toLowerCase() + " model");
            List<String> path = ModelFitting.fittableModels(pipeline).get(t);
            Object before = path == null ? null : OptimizationRun.getValue(new ParameterSpec(path).get(pipeline));
            Map<List<String>, Object> fitted = ModelFitting.fit(pipeline, run.objectClassIdx, matcher, tracks, EnumSet.of(t), log);
            synchronized (run) {
                for (List<String> p : fitted.keySet()) {
                    if (before != null) run.initialValues.put(p, before);
                    run.optimizedValues.put(p, OptimizationRun.getValue(new ParameterSpec(p).get(pipeline)));
                }
            }
        }
    }

    void recordBest(List<ParameterSpec> specs) {
        PluginParameter<ProcessingPipeline> p = current;
        if (p == null) return;
        synchronized (run) {
            for (ParameterSpec s : specs) if (s.isOptimized() && s.isActive(p)) run.optimizedValues.put(s.getPath(), OptimizationRun.getValue(s.get(p)));
        }
    }

    static boolean hasQualityCalibrated(Parameter p) {
        if (p instanceof PluginParameter && ((PluginParameter<?>) p).isOnePluginSet() && QualityCalibrated.class.isAssignableFrom(((PluginParameter<?>) p).getSelectedPluginClass())) return true;
        if (p instanceof ContainerParameter) for (Object c : ((ContainerParameter<?, ?>) p).getChildren()) if (hasQualityCalibrated((Parameter) c)) return true;
        return false;
    }
}
