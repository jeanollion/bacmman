package bacmman.processing.optimization;

import bacmman.configuration.parameters.*;
import bacmman.data_structure.SegmentedObject;
import bacmman.plugins.AnnotationReviewProvider;
import bacmman.plugins.ProcessingPipeline;
import bacmman.processing.tracking_evaluation.ObjectMatcher;
import bacmman.processing.linking.TrackLengthParameter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.function.Consumer;

/**
 * Fitting of the models stored in the configuration of a plugin of the processing pipeline ({@link AnnotationReviewProvider}, e.g. the logistic spot and link models of a tracker) on all the curated data: candidates are segmented with the current pipeline (all candidates kept), matched to the curated objects, and a logistic model of their features is fitted, then stored in the pipeline ({@link LogisticModelParameter}).
 * Fitted models are not tuned parameters: in the processing optimization they are fitted first, before the other parameters are optimized. The object model is fitted before the link model (link features may depend on the object model, e.g. log-odds of the objects).
 * The expected track length of a linking algorithm ({@link TrackLengthParameter}) is also fitted: on the lengths of the curated tracks (no segmentation needed)
 */
public class ModelFitting {
    static final Logger logger = LoggerFactory.getLogger(ModelFitting.class);
    public enum TASK {OBJECT, LINK, TRACK_LENGTH}
    public static double L2 = 1;

    /**
     * @return path (from {@param root}) of the plugin parameter of the first plugin of {@param root} that implements {@link AnnotationReviewProvider}, null if none
     */
    static List<String> providerPath(Parameter root) {
        List<String> path = new ArrayList<>();
        return findProvider(root, path) ? path : null;
    }

    static boolean findProvider(Parameter p, List<String> path) {
        if (p instanceof PluginParameter && ((PluginParameter<?>) p).isOnePluginSet() && AnnotationReviewProvider.class.isAssignableFrom(((PluginParameter<?>) p).getSelectedPluginClass())) return true;
        if (p instanceof ContainerParameter) {
            List<?> children = ((ContainerParameter<?, ?>) p).getChildren();
            for (int i = 0; i < children.size(); ++i) {
                Parameter c = (Parameter) children.get(i);
                path.add(c.getName() != null ? c.getName() : ParameterSpec.INDEX_PREFIX + i);
                if (findProvider(c, path)) return true;
                path.remove(path.size() - 1);
            }
        }
        return false;
    }

    /** depth-first search of an active group storing a logistic model named {@param name} */
    static boolean findModelGroup(Parameter p, String name, List<String> path) {
        if (p != null && name.equals(p.getName()) && LogisticModelParameter.isModelGroup(p)) return true;
        if (p instanceof ContainerParameter && !LogisticModelParameter.isModelGroup(p)) {
            List<?> children = ((ContainerParameter<?, ?>) p).getChildren();
            for (int i = 0; i < children.size(); ++i) {
                Parameter c = (Parameter) children.get(i);
                path.add(c.getName() != null ? c.getName() : ParameterSpec.INDEX_PREFIX + i);
                if (findModelGroup(c, name, path)) return true;
                path.remove(path.size() - 1);
            }
        }
        return false;
    }

    /** depth-first search of an active expected track length (see {@link TrackLengthParameter}) whose distribution is set */
    static boolean findTrackLength(Parameter p, List<String> path) {
        if (p instanceof TrackLengthParameter) return !TrackLengthParameter.DISTRIBUTION.NONE.equals(((TrackLengthParameter) p).getDistribution());
        if (p instanceof ContainerParameter && !LogisticModelParameter.isModelGroup(p)) {
            List<?> children = ((ContainerParameter<?, ?>) p).getChildren();
            for (int i = 0; i < children.size(); ++i) {
                Parameter c = (Parameter) children.get(i);
                path.add(c.getName() != null ? c.getName() : ParameterSpec.INDEX_PREFIX + i);
                if (findTrackLength(c, path)) return true;
                path.remove(path.size() - 1);
            }
        }
        return false;
    }

    /**
     * Fits the expected track length stored at {@param path} on the curated tracks {@param tracks} (lengths of the tracks of curated objects)
     * @return description of the fit
     */
    public static String fitTrackLength(Parameter root, List<String> path, List<CuratedTracks.Track> tracks) {
        Parameter p = new ParameterSpec(path).get(root);
        if (!(p instanceof TrackLengthParameter)) throw new IllegalArgumentException("Not an expected track length: " + String.join("/", path));
        List<TrackLengthParameter.Sample> samples = new ArrayList<>();
        for (CuratedTracks.Track t : tracks) samples.addAll(TrackLengthParameter.samples(t.groundTruth));
        return ((TrackLengthParameter) p).fit(samples);
    }

    static AnnotationReviewProvider provider(Parameter root, List<String> providerPath) {
        Parameter p = providerPath.isEmpty() ? root : new ParameterSpec(providerPath).get(root);
        return p instanceof PluginParameter ? (AnnotationReviewProvider) ((PluginParameter<?>) p).instantiatePlugin() : null;
    }

    /**
     * @param root processing pipeline parameter (or processing chain)
     * @return path (from {@param root}) of the group storing the model of each task that can be fitted (the model of the current settings of the plugin)
     */
    public static Map<TASK, List<String>> fittableModels(Parameter root) {
        Map<TASK, List<String>> res = new EnumMap<>(TASK.class);
        List<String> tl = new ArrayList<>();
        if (findTrackLength(root, tl)) res.put(TASK.TRACK_LENGTH, tl);
        List<String> pp = providerPath(root);
        if (pp == null) return res;
        AnnotationReviewProvider provider;
        try {
            provider = provider(root, pp);
        } catch (RuntimeException e) {
            logger.debug("fittable models: plugin cannot be instantiated", e);
            return res;
        }
        if (provider == null) return res;
        Parameter pluginParameter = pp.isEmpty() ? root : new ParameterSpec(pp).get(root);
        for (TASK t : new TASK[]{TASK.OBJECT, TASK.LINK}) {
            String name = TASK.OBJECT.equals(t) ? provider.objectModelParameterName() : provider.linkModelParameterName();
            if (name == null) continue;
            List<String> path = new ArrayList<>(pp);
            if (findModelGroup(pluginParameter, name, path)) res.put(t, path);
        }
        return res;
    }

    /** @return the task of the model stored at {@param path} in {@param root}, null if it is not a fittable model */
    public static TASK getTask(Parameter root, List<String> path) {
        for (Map.Entry<TASK, List<String>> e : fittableModels(root).entrySet()) if (e.getValue().equals(path)) return e.getKey();
        return null;
    }

    /**
     * Fits the models of {@param tasks} on the curated tracks {@param tracks} and stores them in {@param pipeline}
     * @param matcher matching between curated and candidate objects
     * @return fitted models by path (from {@param pipeline}) of the group storing them
     */
    public static Map<List<String>, Object> fit(PluginParameter<ProcessingPipeline> pipeline, int objectClassIdx, ObjectMatcher matcher, List<CuratedTracks.Track> tracks, Set<TASK> tasks, Consumer<String> log) {
        Map<List<String>, Object> res = new LinkedHashMap<>();
        if (log == null) log = s -> {};
        for (TASK t : TASK.values()) { // object model first: link features may depend on it
            if (!tasks.contains(t)) continue;
            List<String> path = fittableModels(pipeline).get(t);
            if (path == null) {
                log.accept("model fitting: no " + t.name().toLowerCase() + " model to fit for the current settings");
                continue;
            }
            if (TASK.TRACK_LENGTH.equals(t)) {
                String d = fitTrackLength(pipeline, path, tracks);
                res.put(path, d);
                log.accept("model fitting: track length fitted on " + d);
                continue;
            }
            AnnotationReviewProvider provider = provider(pipeline, providerPath(pipeline));
            String[] names = TASK.OBJECT.equals(t) ? provider.objectModelFeatureNames() : provider.linkModelFeatureNames();
            String settings = TASK.OBJECT.equals(t) ? provider.objectFeatureSettings() : null;
            List<double[]> X = new ArrayList<>();
            List<Boolean> y = new ArrayList<>();
            collect(pipeline, objectClassIdx, matcher, tracks, t, X, y, log);
            long pos = y.stream().filter(b -> b).count();
            if (pos == 0 || pos == y.size()) throw new IllegalArgumentException("Model fitting (" + String.join("/", path) + "): " + y.size() + " candidates of which " + pos + " are curated: the model cannot be fitted");
            LogisticModel m = LogisticModel.fit(names, X, y, L2);
            LogisticModelParameter.setModel((LogisticModelGroup) new ParameterSpec(path).get(pipeline), m, settings);
            res.put(path, m);
            log.accept(String.format("model fitting: %s model fitted on %d candidates (%d curated), %d features: AUC %.4f, mean log-likelihood %.4f (in sample)", t.name().toLowerCase(), y.size(), pos, names.length, m.auc(X, y), m.meanLogLikelihood(X, y)));
        }
        return res;
    }

    /**
     * Features of the candidates of the task on the curated tracks, and whether they are curated (same candidates and matching as {@link AnnotationReview})
     */
    static void collect(PluginParameter<ProcessingPipeline> pipeline, int objectClassIdx, ObjectMatcher matcher, List<CuratedTracks.Track> tracks, TASK task, List<double[]> X, List<Boolean> y, Consumer<String> log) {
        AnnotationReview review = new AnnotationReview(pipeline, objectClassIdx, matcher); // copy of the pipeline configured for the review: all candidates kept
        ProcessingOptimizer opt = new ProcessingOptimizer(review.pipeline, objectClassIdx, tracks);
        opt.setLogger(log);
        AnnotationReviewProvider provider = review.provider();
        int skipped = 0;
        for (CuratedTracks.Track t : tracks) {
            synchronized (t) {
                CuratedSample s;
                try {
                    s = opt.candidateSamples(Collections.singletonList(t)).get(0);
                } catch (RuntimeException e) { // e.g. missing images
                    log.accept("model fitting: " + t + " is skipped: the segmentation failed (" + e.getMessage() + ")");
                    logger.warn("model fitting: segmentation of " + t, e);
                    ++skipped;
                    continue;
                }
                Map<SegmentedObject, SegmentedObject> toGt = new HashMap<>();
                s.groundTruth.forEach((fr, gt) -> {
                    List<SegmentedObject> r = s.result.get(fr);
                    if (r != null && !r.isEmpty()) for (ObjectMatcher.Match<SegmentedObject, SegmentedObject> m : matcher.match(gt, r, SegmentedObject::getRegion, SegmentedObject::getRegion)) toGt.put(m.result, m.groundTruth);
                });
                Set<SegmentedObject> inScope = new HashSet<>();
                s.result.values().forEach(inScope::addAll);
                if (TASK.OBJECT.equals(task)) {
                    Map<SegmentedObject, double[]> f = provider.objectFeatures(objectClassIdx, t.parentTrack);
                    if (f == null) throw new IllegalArgumentException("Model fitting: the plugin gives no object features");
                    for (SegmentedObject c : inScope) {
                        double[] x = f.get(c);
                        if (x == null) continue;
                        X.add(x);
                        y.add(toGt.containsKey(c));
                    }
                } else {
                    List<Object[]> lf = provider.linkFeatures(objectClassIdx, t.parentTrack);
                    if (lf == null) throw new IllegalArgumentException("Model fitting: the plugin gives no link features");
                    Set<SegmentedObject> gtAll = new HashSet<>();
                    s.groundTruth.values().forEach(gtAll::addAll);
                    Set<SegmentedObject> detected = new HashSet<>(toGt.values());
                    for (Object[] l : lf) {
                        SegmentedObject a = (SegmentedObject) l[0], b = (SegmentedObject) l[1];
                        if (!inScope.contains(a) || !inScope.contains(b)) continue;
                        X.add((double[]) l[2]);
                        y.add(AnnotationReview.curatedPath(toGt.get(a), toGt.get(b), gtAll, detected));
                    }
                }
            }
        }
        if (skipped > 0) log.accept(String.format("model fitting: %d of %d curated tracks skipped (segmentation failed)", skipped, tracks.size()));
    }

    /**
     * @param pipeline processing pipeline
     * @param problems optimization problems of the stages (their objectives define the matching), may be null
     * @return matching between curated and candidate objects: given by the objective of the tracking problem, then of the segmentation problem, then by the default objectives of the plugins of the pipeline
     */
    public static ObjectMatcher matcher(PluginParameter<ProcessingPipeline> pipeline, bacmman.plugins.OptimizationProblem... problems) {
        List<Object> objectives = new ArrayList<>();
        for (bacmman.plugins.OptimizationProblem p : problems) {
            if (p instanceof bacmman.plugins.TrackingProblem) objectives.add(((bacmman.plugins.TrackingProblem) p).getObjective());
            if (p instanceof bacmman.plugins.SegmentationProblem) objectives.add(((bacmman.plugins.SegmentationProblem) p).getObjective());
        }
        ProcessingPipeline p = pipeline.instantiatePlugin();
        List<Object> plugins = new ArrayList<>();
        if (p instanceof bacmman.plugins.ProcessingPipelineWithTracking) plugins.add(((bacmman.plugins.ProcessingPipelineWithTracking<?, ?>) p).getTracker());
        plugins.add(p);
        for (Object o : plugins) if (o instanceof bacmman.plugins.OptimizationObjectiveProvider) {
            objectives.add(((bacmman.plugins.OptimizationObjectiveProvider) o).getTrackingObjective());
            objectives.add(((bacmman.plugins.OptimizationObjectiveProvider) o).getSegmentationObjective());
        }
        for (Object o : objectives) {
            if (o instanceof bacmman.plugins.plugins.optimization.AOGMObjective) return ((bacmman.plugins.plugins.optimization.AOGMObjective) o).getMatcher();
            if (o instanceof bacmman.plugins.plugins.optimization.SpotDetectionObjective) return ((bacmman.plugins.plugins.optimization.SpotDetectionObjective) o).getMatcher();
        }
        throw new IllegalArgumentException("No matching between curated and candidate objects: set a spot detection or AOGM objective in the optimization settings");
    }

    /**
     * @param root processing pipeline parameter (or processing chain)
     * @return the plugin of {@param root} that holds the fittable models, null if none
     */
    public static AnnotationReviewProvider getProvider(Parameter root) {
        List<String> pp = providerPath(root);
        return pp == null ? null : provider(root, pp);
    }

    /**
     * Fits the model stored at {@param path} (see {@link #fittableModels}) on the default dataset of the plugin (see {@link bacmman.plugins.DefaultDataset}) and stores it
     * @return the fitted model
     * @throws IllegalArgumentException if the plugin has no default dataset, or if it does not contain the features of the current settings
     */
    public static LogisticModel fitOnDefaultDataset(Parameter root, List<String> path) {
        TASK task = getTask(root, path);
        if (task == null) throw new IllegalArgumentException("Not a fittable model of the current settings: " + String.join("/", path));
        if (TASK.TRACK_LENGTH.equals(task)) throw new IllegalArgumentException("No default dataset for the track length");
        AnnotationReviewProvider provider = getProvider(root);
        if (!(provider instanceof bacmman.plugins.DefaultDataset)) throw new IllegalArgumentException("The plugin has no default dataset");
        bacmman.plugins.DefaultDataset d = (bacmman.plugins.DefaultDataset) provider;
        String status = d.defaultDatasetStatus(task);
        if (status != null) throw new IllegalArgumentException(status);
        LogisticModel m = d.fitOnDefaultDataset(task);
        LogisticModelParameter.setModel((LogisticModelGroup) new ParameterSpec(path).get(root), m, TASK.OBJECT.equals(task) ? provider.objectFeatureSettings() : null);
        return m;
    }

    /** @return null if the model stored at {@param path} can be fitted on the default dataset of the plugin, otherwise the reason why it cannot */
    public static String defaultDatasetStatus(Parameter root, List<String> path) {
        TASK task = getTask(root, path);
        if (task == null) return "not a fittable model of the current settings";
        if (TASK.TRACK_LENGTH.equals(task)) return "no default dataset for the track length: fit it on curated tracks";
        AnnotationReviewProvider provider = getProvider(root);
        if (!(provider instanceof bacmman.plugins.DefaultDataset)) return "the plugin has no default dataset";
        return ((bacmman.plugins.DefaultDataset) provider).defaultDatasetStatus(task);
    }
}
