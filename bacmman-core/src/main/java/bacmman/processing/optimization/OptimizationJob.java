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
            Path runDir = library.getRunDirectory(run.objectClass, run.name);
            control = new JobControl(runDir).ignoreExistingCommands();
            writeStatus("running", null, true);
            history = Files.newBufferedWriter(runDir.resolve(OptimizationLibrary.HISTORY_FILE), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            history.write("evaluation;stage;stageEvaluation;score;bestScore;values;metrics\n");
            // curated data
            List<CuratedTracks.Track> train = new ArrayList<>(), test = new ArrayList<>();
            for (CuratedSetReference ref : run.curatedSets) {
                CuratedTracks ct = ref.load(db, opened, run.objectClassIdx);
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
            }
            if (train.isEmpty()) throw new IllegalArgumentException("No curated track to optimize parameters");
            log.accept(String.format("optimization of %s: %d curated tracks (%d objects) for optimization, %d for evaluation", run.objectClass, train.size(), train.stream().mapToInt(CuratedTracks.Track::groundTruthObjects).sum(), test.size()));
            // optimizer
            OptimizationSettings settings = run.settings;
            ProcessingOptimizer opt = new ProcessingOptimizer(pipeline, run.objectClassIdx, train);
            optimizer = opt;
            if (cancelled) opt.cancel();
            current = opt.getPipeline();
            OptimizationProblem segProblem = settings.getProblem(opt.getPipeline(), OptimizationHint.STAGE.SEGMENTATION), trackProblem = settings.getProblem(opt.getPipeline(), OptimizationHint.STAGE.TRACKING);
            if (segProblem instanceof SegmentationProblem) opt.setSegmentationObjective(((SegmentationProblem) segProblem).getObjective());
            if (trackProblem instanceof TrackingProblem) opt.setTrackingObjective(((TrackingProblem) trackProblem).getObjective());
            opt.setLogger(log);
            BufferedWriter h = history;
            opt.setProgressListener(p -> {
                try {
                    synchronized (h) {
                        h.write(p.evaluation + ";" + p.stage + ";" + p.stageEvaluation + ";" + p.score.value + ";" + p.bestScore + ";" + new org.json.simple.JSONObject(p.values).toJSONString() + ";" + new org.json.simple.JSONObject(p.score.metrics).toJSONString() + "\n");
                        h.flush();
                    }
                } catch (IOException e) {
                    logger.error("Could not write history", e);
                }
                synchronized (run) {
                    run.evaluations = p.evaluation;
                }
                if (progressListener != null) progressListener.accept(p);
                writeStatus("running", p, false);
                checkControl(p);
            });
            if (cachePreFilteredImages) {
                try {
                    cache = new PreFilterCache(library.getDirectory());
                    opt.setPreFilterCache(cache);
                } catch (IOException e) {
                    log.accept("pre-filtered images will not be cached: " + e.getMessage());
                }
            }
            // parameters
            List<OptimizationSettings.Resolved> resolved = settings.resolve(opt.getPipeline());
            List<ParameterSpec> all = OptimizationSettings.specs(resolved, OptimizationHint.STAGE.ANY);
            if (all.stream().noneMatch(ParameterSpec::isOptimized)) throw new IllegalArgumentException("No parameter selected for optimization");
            if (!run.stages.isEmpty()) {
                Set<List<String>> inStages = resolved.stream().filter(r -> isSelected(r.stage) || opt.getMode() == ProcessingSteps.MODE.JOINT).map(r -> r.spec.getPath()).collect(Collectors.toSet());
                all.removeIf(sp -> !inStages.contains(sp.getPath()));
            }
            for (ParameterSpec s : all) if (s.isOptimized() && s.isActive(opt.getPipeline())) run.initialValues.put(s.getPath(), OptimizationRun.getValue(s.get(opt.getPipeline())));
            ProcessingSteps.MODE mode = opt.getMode();
            if (mode == ProcessingSteps.MODE.JOINT) {
                if (isSelected(OptimizationHint.STAGE.TRACKING)) {
                    configureStage(opt, OptimizationHint.STAGE.TRACKING);
                    runStage(opt, "joint stage", all, test, () -> opt.optimizeJoint(all), tr -> opt.evaluatePipeline(tr));
                }
            } else {
                List<ParameterSpec> seg = OptimizationSettings.specs(resolved, OptimizationHint.STAGE.SEGMENTATION);
                List<ParameterSpec> track = OptimizationSettings.specs(resolved, OptimizationHint.STAGE.TRACKING);
                if (isSelected(OptimizationHint.STAGE.SEGMENTATION) && seg.stream().anyMatch(ParameterSpec::isOptimized)) {
                    configureStage(opt, OptimizationHint.STAGE.SEGMENTATION);
                    runStage(opt, "segmentation stage", seg, test, () -> opt.optimizeSegmentation(seg), tr -> opt.evaluateSegmentation(tr));
                }
                boolean tracking = isSelected(OptimizationHint.STAGE.TRACKING) && mode == ProcessingSteps.MODE.SEGMENT_THEN_TRACK;
                if (!tracking && isSelected(OptimizationHint.STAGE.TRACKING) && track.stream().anyMatch(ParameterSpec::isOptimized)) log.accept("tracking parameters are not optimized: the pipeline has no tracker");
                if (tracking && !opt.isCancelled()) {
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
                    if (track.stream().anyMatch(ParameterSpec::isOptimized)) runStage(opt, "tracking stage", track, test, () -> opt.optimizeLinking(track), tr -> opt.evaluateTracking(tr));
                }
            }
            recordBest(all);
            run.status = opt.isCancelled() ? OptimizationRun.STATUS.CANCELLED : OptimizationRun.STATUS.DONE;
            ProcessingChain optimized = new ProcessingChain(chain.getName());
            optimized.setContentFrom(chain);
            OptimizationRun.setValues(optimized, run.optimizedValues);
            if (run.calibrationQ50 != null) ProcessingOptimizer.setQualityCalibration(optimized, new QualityCalibration(run.calibrationQ50, run.calibrationSlope, 0, 0, Double.NaN), run.missedObjectCostRatio == null ? Double.NaN : run.missedObjectCostRatio);
            library.writeProcessingChain(run, OptimizationLibrary.PROCESSING_FILE, optimized);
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
