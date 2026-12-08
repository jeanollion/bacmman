package bacmman.processing.optimization;

import bacmman.configuration.parameters.*;
import bacmman.plugins.OptimizationProblem;
import bacmman.plugins.ParameterSearch;
import bacmman.plugins.Plugin;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Settings of the parameter optimization of a processing chain (stored in the processing chain, see {@link bacmman.configuration.experiment.ProcessingChain}, so that they are copied together with the processing configuration, e.g. by the configuration library).
 * Only what differs from the defaults is stored, and nothing is written when the settings are empty:
 * <ul>
 *     <li>for each stage (segmentation, tracking; a joint segmentation and tracking stage uses the tracking settings): problem type ({@link OptimizationProblem}: objective of the stage), search algorithm ({@link ParameterSearch}) and number of evaluations. Unset problem types default to those given by the plugins of the pipeline ({@link #getProblem(Parameter, OptimizationHint.STAGE)})</li>
 *     <li>parameter entries, identified by their path in the processing chain: overrides of the hints of the plugins ({@link OptimizationHints}), or parameters without hint added by the user</li>
 *     <li>values of the optimization parameters of plugins ({@link bacmman.plugins.Optimizable#getOptimizationParameters()}), identified by the path of the plugin parameter</li>
 * </ul>
 * Entries refer to the processing chain by name paths: when the processing chain changes, entries that cannot be resolved anymore, or whose plugin changed, are reported by {@link #staleEntries} and removed by {@link #prune}.
 */
public class OptimizationSettings {
    public static final String JSON_KEY = "optimization";

    /**
     * Settings of one parameter: null fields keep the value of the hint
     */
    public static class Entry {
        public final List<String> path;
        /** name of the plugin that contains the parameter (closest enclosing plugin parameter), used to detect changes of the processing chain */
        public String pluginName;
        public Boolean selected, log;
        public Double min, max;
        public List<String> choices;
        public List<String> relativeTo;
        public Double ratio;
        public OptimizationHint.STAGE stage;

        public Entry(List<String> path) {
            this.path = new ArrayList<>(path);
        }

        public boolean isEmpty() {
            return selected == null && log == null && min == null && max == null && choices == null && relativeTo == null && stage == null;
        }

        public JSONObject toJSONEntry() {
            JSONObject res = new JSONObject();
            res.put("path", toJSONArray(path));
            if (pluginName != null) res.put("plugin", pluginName);
            if (selected != null) res.put("selected", selected);
            if (min != null) res.put("min", min);
            if (max != null) res.put("max", max);
            if (log != null) res.put("log", log);
            if (choices != null) res.put("choices", toJSONArray(choices));
            if (relativeTo != null) {
                res.put("relativeTo", toJSONArray(relativeTo));
                res.put("ratio", ratio == null ? 1 : ratio);
            }
            if (stage != null) res.put("stage", stage.name());
            return res;
        }

        public static Entry fromJSONEntry(JSONObject json) {
            Entry e = new Entry(toList((JSONArray) json.get("path")));
            e.pluginName = (String) json.get("plugin");
            e.selected = (Boolean) json.get("selected");
            if (json.containsKey("min")) e.min = ((Number) json.get("min")).doubleValue();
            if (json.containsKey("max")) e.max = ((Number) json.get("max")).doubleValue();
            e.log = (Boolean) json.get("log");
            if (json.containsKey("choices")) e.choices = toList((JSONArray) json.get("choices"));
            if (json.containsKey("relativeTo")) {
                e.relativeTo = toList((JSONArray) json.get("relativeTo"));
                e.ratio = ((Number) json.get("ratio")).doubleValue();
            }
            if (json.containsKey("stage")) e.stage = OptimizationHint.STAGE.valueOf((String) json.get("stage"));
            return e;
        }

        Entry duplicate() {
            return fromJSONEntry(toJSONEntry());
        }

        @Override
        public String toString() {
            return String.join("/", path) + toJSONEntry();
        }
    }

    /**
     * Settings of one stage: null fields are defaults
     */
    public static class StageSettings {
        JSONObject problem, search; // plugin parameter JSON
        Integer maxEvaluations;
        Double scoreTolerance;

        public boolean isEmpty() {
            return problem == null && search == null && maxEvaluations == null && scoreTolerance == null;
        }

        JSONObject toJSONEntry() {
            JSONObject res = new JSONObject();
            if (problem != null) res.put("problem", problem);
            if (search != null) res.put("search", search);
            if (maxEvaluations != null) res.put("maxEvaluations", maxEvaluations);
            if (scoreTolerance != null) res.put("scoreTolerance", scoreTolerance);
            return res;
        }

        static StageSettings fromJSONEntry(JSONObject o) {
            StageSettings s = new StageSettings();
            s.problem = (JSONObject) o.get("problem");
            s.search = (JSONObject) o.get("search");
            if (o.containsKey("maxEvaluations")) s.maxEvaluations = ((Number) o.get("maxEvaluations")).intValue();
            if (o.containsKey("scoreTolerance")) s.scoreTolerance = ((Number) o.get("scoreTolerance")).doubleValue();
            return s;
        }
    }

    final Map<OptimizationHint.STAGE, StageSettings> stages = new EnumMap<>(OptimizationHint.STAGE.class);
    final Map<List<String>, Entry> entries = new LinkedHashMap<>();
    /** key: path of the plugin parameter, value: JSON of the optimization parameters of the plugin */
    final Map<List<String>, JSONArray> optimizationParameters = new LinkedHashMap<>();

    /** models selected (true) or not (false) for fitting, by path of the group storing them (see {@link ModelFitting}). Absent: default (selected if the model is not fitted) */
    final Map<List<String>, Boolean> fits = new LinkedHashMap<>();

    public boolean isEmpty() {
        return stages.values().stream().allMatch(StageSettings::isEmpty) && entries.isEmpty() && optimizationParameters.isEmpty() && fits.isEmpty();
    }

    // ---------- fitted models: fitted first, before the parameters are optimized ----------

    /**
     * A model of the processing chain that can be fitted on the curated data (see {@link ModelFitting})
     */
    public static class Fit {
        public final List<String> path;
        public final ModelFitting.TASK task;
        public final boolean selected;
        /** null if the stored model is fitted for the current settings, otherwise the reason why it is not, or why it is only a fallback (see {@link #fallback}) */
        public final String status;
        public boolean fallback;
        /** values modified by hand since the last fit */
        public boolean modified;
        Fit(List<String> path, ModelFitting.TASK task, boolean selected, String status) {
            this.path = path;
            this.task = task;
            this.selected = selected;
            this.status = status;
        }
        @Override
        public String toString() {
            return String.join("/", path) + " (" + task + (selected ? ", selected" : "") + (status == null ? "" : ", " + status) + ")";
        }
    }

    /**
     * @return models of {@param root} that can be fitted, with their selection: by default a model is selected if it is not fitted for the current settings, or if it is a fallback model
     */
    public List<Fit> resolveFits(Parameter root) {
        List<Fit> res = new ArrayList<>();
        ModelFitting.fittableModels(root).forEach((task, path) -> {
            Parameter g = new ParameterSpec(path).get(root);
            boolean trackLength = ModelFitting.TASK.TRACK_LENGTH.equals(task);
            boolean valid = g != null && g.isValid();
            boolean modified = !trackLength && valid && g instanceof LogisticModelGroup && ((LogisticModelGroup) g).isModified(); // edited by hand since the last fit
            String status;
            if (trackLength) status = ((bacmman.processing.linking.TrackLengthParameter) g).getFitStatus();
            else if (!valid) status = task.name().toLowerCase() + " model not fitted for the current settings";
            else if (modified) status = ((LogisticModelGroup) g).describeModification();
            else status = g instanceof LogisticModelGroup ? LogisticModelParameter.getFallbackStatus((LogisticModelGroup) g) : null;
            Boolean sel = fits.get(path);
            Fit f = new Fit(path, task, sel != null ? sel : status != null && !trackLength && !modified, status); // values set or modified by hand are kept unless selected
            f.fallback = !trackLength && !modified && status != null && valid;
            f.modified = modified || (trackLength && status != null && ((bacmman.processing.linking.TrackLengthParameter) g).getFitStatus().startsWith("modified"));
            res.add(f);
        });
        return res;
    }

    /** @return tasks of the models selected for fitting in {@param root} */
    public Set<ModelFitting.TASK> fitTasks(Parameter root) {
        Set<ModelFitting.TASK> res = EnumSet.noneOf(ModelFitting.TASK.class);
        for (Fit f : resolveFits(root)) if (f.selected) res.add(f.task);
        return res;
    }

    public OptimizationSettings setFitSelected(List<String> path, boolean selected) {
        fits.put(new ArrayList<>(path), selected);
        return this;
    }

    /** deselects all the parameters and all the models of {@param root} except the model stored at {@param path}, which is selected for fitting */
    public OptimizationSettings selectOnlyFit(Parameter root, List<String> path) {
        for (Resolved r : resolve(root)) if (r.spec.isOptimized()) setSelected(root, r.spec.getPath(), false);
        for (Fit f : resolveFits(root)) setFitSelected(f.path, f.path.equals(path));
        setFitSelected(path, true);
        return this;
    }

    // ---------- stages: problem, search, budget ----------

    /** the joint stage uses the settings of the tracking stage */
    static OptimizationHint.STAGE key(OptimizationHint.STAGE stage) {
        return stage == OptimizationHint.STAGE.ANY ? OptimizationHint.STAGE.TRACKING : stage;
    }

    StageSettings stage(OptimizationHint.STAGE stage) {
        return stages.computeIfAbsent(key(stage), s -> new StageSettings());
    }

    /**
     * @param problem null: default (see {@link #getProblem(Parameter, OptimizationHint.STAGE)})
     */
    public OptimizationSettings setProblem(OptimizationHint.STAGE stage, OptimizationProblem problem) {
        stage(stage).problem = problem == null ? null : pluginJSON("Problem Type", OptimizationProblem.class, problem);
        return this;
    }

    /**
     * @return the problem type set for {@param stage}, or null
     */
    public OptimizationProblem getProblem(OptimizationHint.STAGE stage) {
        StageSettings s = stages.get(key(stage));
        return s == null ? null : instantiate("Problem Type", OptimizationProblem.class, s.problem);
    }

    /**
     * @param pipeline processing chain (to compute defaults)
     * @return the problem type of {@param stage}: set in these settings, otherwise the default given by the plugins of the pipeline ({@link bacmman.plugins.OptimizationProblemProvider}, then {@link bacmman.plugins.OptimizationObjectiveProvider}), otherwise cell segmentation / tracking
     */
    public OptimizationProblem getProblem(Parameter pipeline, OptimizationHint.STAGE stage) {
        OptimizationProblem p = getProblem(stage);
        if (p != null) return p;
        return defaultProblem(pipeline, stage);
    }

    public static OptimizationProblem defaultProblem(Parameter pipeline, OptimizationHint.STAGE stage) {
        boolean seg = key(stage) == OptimizationHint.STAGE.SEGMENTATION;
        List<Plugin> plugins = new ArrayList<>();
        collectPlugins(pipeline, plugins);
        bacmman.plugins.SegmentationProblem segProblem = null;
        for (Plugin pl : plugins) {
            if (!(pl instanceof bacmman.plugins.OptimizationProblemProvider)) continue;
            bacmman.plugins.OptimizationProblemProvider pp = (bacmman.plugins.OptimizationProblemProvider) pl;
            if (seg) {
                if (pp.getSegmentationProblem() != null) return pp.getSegmentationProblem();
            } else {
                if (pp.getTrackingProblem() != null) return pp.getTrackingProblem();
                if (segProblem == null) segProblem = pp.getSegmentationProblem();
            }
        }
        if (segProblem != null && segProblem.getDefaultTrackingProblem() != null) return segProblem.getDefaultTrackingProblem();
        return seg ? new bacmman.plugins.plugins.optimization.CellSegmentationProblem() : new bacmman.plugins.plugins.optimization.CellTrackingProblem();
    }

    /**
     * instances of the plugins of the tree, depth-first (enclosing plugins before nested ones)
     */
    static void collectPlugins(Parameter p, List<Plugin> res) {
        if (p instanceof PluginParameter && ((PluginParameter<?>) p).isOnePluginSet()) {
            try {
                Plugin pl = ((PluginParameter<?>) p).instantiatePlugin();
                if (pl != null) res.add(pl);
            } catch (RuntimeException e) { }
        }
        if (p instanceof ContainerParameter) for (Object c : ((ContainerParameter<?, ?>) p).getChildren()) collectPlugins((Parameter) c, res);
    }

    public OptimizationSettings setSearch(OptimizationHint.STAGE stage, ParameterSearch search) {
        stage(stage).search = search == null ? null : pluginJSON("Search", ParameterSearch.class, search);
        return this;
    }

    /**
     * @return the search algorithm of {@param stage}, or null if not set (default of the optimizer)
     */
    public ParameterSearch getSearch(OptimizationHint.STAGE stage) {
        StageSettings s = stages.get(key(stage));
        return s == null ? null : instantiate("Search", ParameterSearch.class, s.search);
    }

    /** default maximal number of evaluations of a search: 0 = automatic (see {@link #automaticEvaluations}) */
    public static final int DEFAULT_MAX_EVALUATIONS = 0;

    /**
     * Automatic budget of a search (maximal number of evaluations per combination of choices), enough for the default search to explore the ranges and then refine the best values until its steps reach their minimal size
     * @param parameters number of numerical parameters searched
     */
    public static int automaticEvaluations(int parameters) {
        return 20 + 30 * Math.max(1, parameters);
    }

    /** @return the default search algorithm: random search (exploration of the whole ranges, then refinement) */
    public static ParameterSearch defaultSearch() {
        return new bacmman.plugins.plugins.optimization.RandomParameterSearch();
    }

    /** @param tolerance score tolerance of {@param stage} (see {@link ProcessingOptimizer#setScoreTolerance}); null or 0: automatic (resolution of the objective, see {@link bacmman.plugins.SegmentationObjective#scoreResolution}) */
    public OptimizationSettings setScoreTolerance(OptimizationHint.STAGE stage, Double tolerance) {
        stage(stage).scoreTolerance = tolerance;
        return this;
    }

    public Double getScoreTolerance(OptimizationHint.STAGE stage) {
        StageSettings s = stages.get(key(stage));
        return s == null ? null : s.scoreTolerance;
    }

    public OptimizationSettings setMaxEvaluations(OptimizationHint.STAGE stage, Integer maxEvaluations) {
        stage(stage).maxEvaluations = maxEvaluations;
        return this;
    }

    public Integer getMaxEvaluations(OptimizationHint.STAGE stage) {
        StageSettings s = stages.get(key(stage));
        return s == null ? null : s.maxEvaluations;
    }

    static <T extends Plugin> JSONObject pluginJSON(String name, Class<T> type, T instance) {
        return new PluginParameter<>(name, type, instance, true).toJSONEntry();
    }

    static <T extends Plugin> T instantiate(String name, Class<T> type, JSONObject json) {
        if (json == null) return null;
        PluginParameter<T> pp = new PluginParameter<>(name, type, true);
        pp.initFromJSONEntry(json);
        return pp.isOnePluginSet() ? pp.instantiatePlugin() : null;
    }

    // ---------- parameter entries ----------

    public Collection<Entry> getEntries() {
        return Collections.unmodifiableCollection(entries.values());
    }

    public Entry getEntry(List<String> path) {
        return entries.get(path);
    }

    /**
     * @return the entry of {@param path}, created if needed. The plugin name is set from {@param root} if the path resolves
     */
    public Entry getOrCreateEntry(Parameter root, List<String> path) {
        return entries.computeIfAbsent(new ArrayList<>(path), p -> {
            Entry e = new Entry(p);
            e.pluginName = pluginName(root, p);
            return e;
        });
    }

    public OptimizationSettings removeEntry(List<String> path) {
        entries.remove(path);
        return this;
    }

    /**
     * Selects (or deselects) the parameter for optimization
     */
    public OptimizationSettings setSelected(Parameter root, List<String> path, boolean selected) {
        getOrCreateEntry(root, path).selected = selected;
        return this;
    }

    public OptimizationSettings setRange(Parameter root, List<String> path, double min, double max, Boolean log) {
        Entry e = getOrCreateEntry(root, path);
        e.min = min;
        e.max = max;
        e.log = log;
        return this;
    }

    /**
     * Removes entries that do not override anything
     */
    public OptimizationSettings removeEmptyEntries() {
        entries.values().removeIf(Entry::isEmpty);
        return this;
    }

    // ---------- optimization parameters of plugins ----------

    /**
     * @param pluginPath path of a plugin parameter that implements {@link bacmman.plugins.Optimizable}
     * @param parameters optimization parameters of the plugin (see {@link bacmman.plugins.Optimizable#getOptimizationParameters()}): their values are stored
     */
    public OptimizationSettings setOptimizationParameters(List<String> pluginPath, Parameter[] parameters) {
        if (parameters == null || parameters.length == 0) optimizationParameters.remove(pluginPath);
        else {
            JSONArray a = new JSONArray();
            for (Parameter p : parameters) {
                JSONObject o = new JSONObject();
                o.put(p.getName(), p.toJSONEntry());
                a.add(o);
            }
            optimizationParameters.put(new ArrayList<>(pluginPath), a);
        }
        return this;
    }

    /**
     * Sets the stored values to the optimization parameters of a plugin (matched by name)
     * @return whether values were stored for this plugin
     */
    public boolean initOptimizationParameters(List<String> pluginPath, Parameter[] parameters) {
        JSONArray a = optimizationParameters.get(pluginPath);
        if (a == null || parameters == null) return false;
        Map<String, Object> values = new HashMap<>();
        for (Object o : a) values.putAll((JSONObject) o);
        for (Parameter p : parameters) if (values.containsKey(p.getName())) p.initFromJSONEntry(values.get(p.getName()));
        return true;
    }

    // ---------- resolution ----------

    /**
     * A parameter to optimize, resolved against a processing chain
     */
    public static class Resolved {
        public final ParameterSpec spec;
        public final OptimizationHint.STAGE stage;
        /** null if the parameter has no hint (added by the user) */
        public final OptimizationHints.Entry hint;

        Resolved(ParameterSpec spec, OptimizationHint.STAGE stage, OptimizationHints.Entry hint) {
            this.spec = spec;
            this.stage = stage;
            this.hint = hint;
        }

        @Override
        public String toString() {
            return String.join("/", spec.getPath()) + " (" + stage + "): " + spec;
        }
    }

    /**
     * Merges the hints of the plugins of {@param root} and the entries of these settings: parameters to optimize (or derived), with their stage.
     * Specifications of deselected parameters are included with {@link ParameterSpec#isOptimized()} false. Entries that cannot be resolved are ignored (see {@link #staleEntries})
     */
    public List<Resolved> resolve(Parameter root) {
        List<Resolved> res = new ArrayList<>();
        Set<List<String>> done = new HashSet<>();
        for (OptimizationHints.Entry h : OptimizationHints.collect(root)) {
            if (!h.hint.isTunable()) { // never optimized: user settings ignored
                done.add(h.spec.getPath());
                continue;
            }
            Entry e = entries.get(h.spec.getPath());
            if (e != null && isStale(root, e)) e = null;
            ParameterSpec spec = h.spec;
            if (e != null) spec = override(ParameterSpec.fromJSONEntry(spec.toJSONEntry()), e);
            res.add(new Resolved(spec, e != null && e.stage != null ? e.stage : h.stage, h));
            done.add(h.spec.getPath());
        }
        for (Entry e : entries.values()) {
            if (done.contains(e.path) || isStale(root, e)) continue;
            ParameterSpec spec = new ParameterSpec(e.path);
            Parameter p = spec.get(root);
            if (!(p instanceof NumberParameter) && !(p instanceof AbstractChoiceParameter)) continue;
            if (p instanceof NumberParameter && (e.min == null || e.max == null)) { // default range: bounds of the parameter
                double[] b = OptimizationHints.bounds(p);
                if (b != null) spec.setRange(b[0], b[1]).setLogScale(false);
            }
            spec = override(spec, e);
            if (e.selected == null) spec.setOptimized(false); // parameters without hint are optimized only if selected
            res.add(new Resolved(spec, e.stage != null ? e.stage : OptimizationHints.stage(root, p), null));
        }
        return res;
    }

    static ParameterSpec override(ParameterSpec spec, Entry e) {
        if (e.min != null && e.max != null) spec.setRange(e.min, e.max);
        if (e.log != null) spec.setLogScale(e.log);
        if (e.choices != null) spec.setChoices(e.choices.toArray(new String[0]));
        if (e.relativeTo != null) spec.setRelativeTo(new ParameterSpec(e.relativeTo), e.ratio == null ? 1 : e.ratio);
        if (e.selected != null) spec.setOptimized(e.selected);
        return spec;
    }

    /**
     * @return specifications of {@param stage} (optimized and derived), see {@link #resolve}
     */
    public static List<ParameterSpec> specs(List<Resolved> resolved, OptimizationHint.STAGE stage) {
        return resolved.stream().filter(r -> r.stage == stage || stage == OptimizationHint.STAGE.ANY).map(r -> r.spec).filter(s -> s.isOptimized() || s.isDerived()).collect(Collectors.toList());
    }

    /**
     * @return entries whose path cannot be resolved in {@param root}, or whose plugin changed
     */
    public List<Entry> staleEntries(Parameter root) {
        return entries.values().stream().filter(e -> isStale(root, e)).collect(Collectors.toList());
    }

    /**
     * @return paths of plugin optimization parameters whose plugin parameter cannot be resolved in {@param root}
     */
    public List<List<String>> staleOptimizationParameters(Parameter root) {
        return optimizationParameters.keySet().stream().filter(p -> {
            Parameter pp = new ParameterSpec(p).get(root);
            return !(pp instanceof PluginParameter) || !((PluginParameter<?>) pp).isOnePluginSet() || !bacmman.plugins.Optimizable.class.isAssignableFrom(((PluginParameter<?>) pp).getSelectedPluginClass());
        }).collect(Collectors.toList());
    }

    /**
     * Removes stale entries (see {@link #staleEntries}, {@link #staleOptimizationParameters})
     * @return number of removed entries
     */
    public int prune(Parameter root) {
        List<Entry> stale = staleEntries(root);
        List<List<String>> staleOP = staleOptimizationParameters(root);
        stale.forEach(e -> entries.remove(e.path));
        staleOP.forEach(optimizationParameters::remove);
        return stale.size() + staleOP.size();
    }

    static boolean isStale(Parameter root, Entry e) {
        Parameter p = new ParameterSpec(e.path).get(root);
        if (!(p instanceof NumberParameter) && !(p instanceof AbstractChoiceParameter)) return true;
        return e.pluginName != null && !e.pluginName.equals(pluginName(root, e.path));
    }

    /**
     * @return name of the plugin of the closest plugin parameter that contains the parameter at {@param path}, or null
     */
    static String pluginName(Parameter root, List<String> path) {
        Parameter p = new ParameterSpec(path).get(root);
        if (p == null) return null;
        Object cur = p.getParent();
        while (cur instanceof Parameter) {
            if (cur instanceof PluginParameter && ((PluginParameter<?>) cur).isOnePluginSet()) return ((PluginParameter<?>) cur).getPluginName();
            if (cur == root) break;
            cur = ((Parameter) cur).getParent();
        }
        return null;
    }

    // ---------- JSON ----------

    public JSONObject toJSONEntry() {
        JSONObject res = new JSONObject();
        JSONObject st = new JSONObject();
        stages.forEach((k, v) -> {
            if (!v.isEmpty()) st.put(k.name(), v.toJSONEntry());
        });
        if (!st.isEmpty()) res.put("stages", st);
        if (!entries.isEmpty()) {
            JSONArray a = new JSONArray();
            entries.values().forEach(e -> a.add(e.toJSONEntry()));
            res.put("parameters", a);
        }
        if (!optimizationParameters.isEmpty()) {
            JSONArray a = new JSONArray();
            optimizationParameters.forEach((path, params) -> {
                JSONObject o = new JSONObject();
                o.put("path", toJSONArray(path));
                o.put("parameters", params);
                a.add(o);
            });
            res.put("optimizationParameters", a);
        }
        if (!fits.isEmpty()) {
            JSONArray a = new JSONArray();
            fits.forEach((path, sel) -> {
                JSONObject o = new JSONObject();
                o.put("path", toJSONArray(path));
                o.put("selected", sel);
                a.add(o);
            });
            res.put("fits", a);
        }
        return res;
    }

    public OptimizationSettings initFromJSONEntry(Object json) {
        clear();
        if (!(json instanceof JSONObject)) return this;
        JSONObject o = (JSONObject) json;
        if (o.containsKey("stages")) {
            JSONObject st = (JSONObject) o.get("stages");
            for (Object k : st.keySet()) {
                try {
                    stages.put(OptimizationHint.STAGE.valueOf((String) k), StageSettings.fromJSONEntry((JSONObject) st.get(k)));
                } catch (IllegalArgumentException e) { }
            }
        }
        if (o.containsKey("parameters")) for (Object e : (JSONArray) o.get("parameters")) {
            Entry en = Entry.fromJSONEntry((JSONObject) e);
            entries.put(en.path, en);
        }
        if (o.containsKey("optimizationParameters")) for (Object e : (JSONArray) o.get("optimizationParameters")) {
            JSONObject eo = (JSONObject) e;
            optimizationParameters.put(toList((JSONArray) eo.get("path")), (JSONArray) eo.get("parameters"));
        }
        if (o.containsKey("fits")) for (Object e : (JSONArray) o.get("fits")) {
            JSONObject eo = (JSONObject) e;
            fits.put(toList((JSONArray) eo.get("path")), Boolean.TRUE.equals(eo.get("selected")));
        }
        return this;
    }

    public void clear() {
        stages.clear();
        entries.clear();
        optimizationParameters.clear();
        fits.clear();
    }

    public void setContentFrom(OptimizationSettings other) {
        initFromJSONEntry(other.toJSONEntry());
    }

    public OptimizationSettings duplicate() {
        return new OptimizationSettings().initFromJSONEntry(toJSONEntry());
    }

    public boolean sameContent(OptimizationSettings other) {
        return toJSONEntry().toJSONString().equals(other.toJSONEntry().toJSONString());
    }

    static JSONArray toJSONArray(List<String> l) {
        JSONArray a = new JSONArray();
        a.addAll(l);
        return a;
    }

    static List<String> toList(JSONArray a) {
        List<String> res = new ArrayList<>(a.size());
        for (Object o : a) res.add((String) o);
        return res;
    }
}
