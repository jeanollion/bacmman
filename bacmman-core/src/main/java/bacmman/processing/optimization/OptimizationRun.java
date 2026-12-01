package bacmman.processing.optimization;

import bacmman.configuration.parameters.AbstractChoiceParameter;
import bacmman.configuration.parameters.GroupParameter;
import bacmman.configuration.parameters.ParameterUtils;
import bacmman.configuration.parameters.NumberParameter;
import bacmman.configuration.parameters.Parameter;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Run file ({@code run.json}) of a parameter optimization: request (what to optimize, on which curated data) and result (optimized values, calibration, metrics).
 * A run file contains everything needed to execute the run headless ({@link OptimizationRunner}), e.g. on another computer: the processing chain itself is stored next to it ({@link OptimizationLibrary}).
 */
public class OptimizationRun {
    public enum STATUS {CREATED, RUNNING, DONE, CANCELLED, FAILED}
    public String name;
    /** dataset of the optimized processing chain */
    public String dataset;
    public String objectClass;
    public int objectClassIdx = -1;
    /** optimization settings used by the run (copy of the settings of the processing chain at start) */
    public OptimizationSettings settings = new OptimizationSettings();
    public final List<CuratedSetReference> curatedSets = new ArrayList<>();
    /** stages optimized by the run (segmentation and / or tracking; the joint stage uses the tracking settings). Empty: all stages of the pipeline */
    public final List<OptimizationHint.STAGE> stages = new ArrayList<>();
    /** whether segmentation and tracking are optimized together (one joint stage, scored on tracking, with the tracking settings) when the pipeline can also run them separately */
    public boolean joint;
    public STATUS status = STATUS.CREATED;
    public long created = System.currentTimeMillis(), started, finished;
    public String message;
    /** initial and optimized values of the optimized parameters: path → number or choice */
    public final Map<List<String>, Object> initialValues = new LinkedHashMap<>(), optimizedValues = new LinkedHashMap<>();
    /** quality calibration estimated by the run (null if none) */
    public Double calibrationQ50, calibrationSlope, missedObjectCostRatio;
    /** metrics of each stage on the optimization set (train) and on the evaluation set (test), initial and optimized: key e.g. "segmentation stage/train/optimized" */
    public final Map<String, Map<String, Double>> metrics = new LinkedHashMap<>();
    public int evaluations;
    /** remote execution (see {@link SshOptimizationExecutor}): name of the host, run directory on the host, pid of the runner. Null for a local run */
    public String remoteHost, remoteRunDir;
    public long remotePid;

    public static Object getValue(Parameter p) {
        if (LogisticModelParameter.isModelGroup(p)) return modelValue((LogisticModelGroup) p);
        if (p instanceof bacmman.processing.linking.TrackLengthParameter) { // fitted track length: {trackLength: JSON of the parameter}
            JSONObject o = new JSONObject();
            o.put("trackLength", p.toJSONEntry());
            return o;
        }
        if (p instanceof NumberParameter) return ((NumberParameter<?>) p).getDoubleValue();
        if (p instanceof AbstractChoiceParameter) return ((AbstractChoiceParameter<?, ?>) p).getSelectedItem();
        return null;
    }

    /**
     * Sets values to the parameters of {@param root} at their paths
     * @return paths that could not be resolved, or whose value could not be set
     */
    public static List<List<String>> setValues(Parameter root, Map<List<String>, Object> values) {
        List<List<String>> unresolved = new ArrayList<>();
        values.forEach((path, v) -> {
            Parameter p = new ParameterSpec(path).get(root);
            if (LogisticModelParameter.isModelGroup(p) && v instanceof JSONObject) setModelValue((LogisticModelGroup) p, (JSONObject) v);
            else if (p instanceof bacmman.processing.linking.TrackLengthParameter && v instanceof JSONObject && ((JSONObject) v).containsKey("trackLength")) p.initFromJSONEntry(((JSONObject) v).get("trackLength"));
            else if (p instanceof NumberParameter && v instanceof Number) ((NumberParameter<?>) p).setValue(((Number) v).doubleValue());
            else if (p instanceof AbstractChoiceParameter && v instanceof String && Arrays.asList(((AbstractChoiceParameter<?, ?>) p).getChoiceList()).contains(v)) ((AbstractChoiceParameter<?, ?>) p).setSelectedItem((String) v);
            else unresolved.add(path);
        });
        return unresolved;
    }

    public JSONObject toJSONEntry() {
        JSONObject res = new JSONObject();
        if (name != null) res.put("name", name);
        if (dataset != null) res.put("dataset", dataset);
        if (objectClass != null) res.put("objectClass", objectClass);
        res.put("objectClassIdx", objectClassIdx);
        res.put("settings", settings.toJSONEntry());
        JSONArray sets = new JSONArray();
        curatedSets.forEach(c -> sets.add(c.toJSONEntry()));
        res.put("curatedSets", sets);
        if (!stages.isEmpty()) {
            JSONArray st = new JSONArray();
            stages.forEach(x -> st.add(x.name()));
            res.put("stages", st);
        }
        if (joint) res.put("joint", true);
        res.put("status", status.name());
        res.put("created", created);
        if (started > 0) res.put("started", started);
        if (finished > 0) res.put("finished", finished);
        if (message != null) res.put("message", message);
        if (!initialValues.isEmpty()) res.put("initialValues", valuesToJSON(initialValues));
        if (!optimizedValues.isEmpty()) res.put("optimizedValues", valuesToJSON(optimizedValues));
        if (calibrationQ50 != null) {
            JSONObject c = new JSONObject();
            c.put("q50", calibrationQ50);
            c.put("slope", calibrationSlope);
            if (missedObjectCostRatio != null) c.put("missedObjectCostRatio", missedObjectCostRatio);
            res.put("qualityCalibration", c);
        }
        if (!metrics.isEmpty()) {
            JSONObject m = new JSONObject();
            metrics.forEach((k, v) -> {
                JSONObject mm = new JSONObject();
                v.forEach((kk, vv) -> mm.put(kk, Double.isFinite(vv) ? vv : null));
                m.put(k, mm);
            });
            res.put("metrics", m);
        }
        res.put("evaluations", evaluations);
        if (remoteHost != null) {
            JSONObject r = new JSONObject();
            r.put("host", remoteHost);
            r.put("runDir", remoteRunDir);
            r.put("pid", remotePid);
            res.put("remote", r);
        }
        return res;
    }

    public static OptimizationRun fromJSONEntry(JSONObject json) {
        OptimizationRun r = new OptimizationRun();
        r.name = (String) json.get("name");
        r.dataset = (String) json.get("dataset");
        r.objectClass = (String) json.get("objectClass");
        if (json.containsKey("objectClassIdx")) r.objectClassIdx = ((Number) json.get("objectClassIdx")).intValue();
        r.settings.initFromJSONEntry(json.get("settings"));
        if (json.containsKey("curatedSets")) for (Object o : (JSONArray) json.get("curatedSets")) r.curatedSets.add(CuratedSetReference.fromJSONEntry((JSONObject) o));
        if (json.containsKey("stages")) for (Object o : (JSONArray) json.get("stages")) r.stages.add(OptimizationHint.STAGE.valueOf((String) o));
        r.joint = Boolean.TRUE.equals(json.get("joint"));
        if (json.containsKey("status")) r.status = STATUS.valueOf((String) json.get("status"));
        if (json.containsKey("created")) r.created = ((Number) json.get("created")).longValue();
        if (json.containsKey("started")) r.started = ((Number) json.get("started")).longValue();
        if (json.containsKey("finished")) r.finished = ((Number) json.get("finished")).longValue();
        r.message = (String) json.get("message");
        if (json.containsKey("initialValues")) r.initialValues.putAll(valuesFromJSON((JSONArray) json.get("initialValues")));
        if (json.containsKey("optimizedValues")) r.optimizedValues.putAll(valuesFromJSON((JSONArray) json.get("optimizedValues")));
        if (json.containsKey("qualityCalibration")) {
            JSONObject c = (JSONObject) json.get("qualityCalibration");
            r.calibrationQ50 = ((Number) c.get("q50")).doubleValue();
            r.calibrationSlope = ((Number) c.get("slope")).doubleValue();
            if (c.containsKey("missedObjectCostRatio")) r.missedObjectCostRatio = ((Number) c.get("missedObjectCostRatio")).doubleValue();
        }
        if (json.containsKey("metrics")) {
            JSONObject m = (JSONObject) json.get("metrics");
            for (Object k : m.keySet()) {
                Map<String, Double> mm = new LinkedHashMap<>();
                JSONObject v = (JSONObject) m.get(k);
                for (Object kk : v.keySet()) mm.put((String) kk, v.get(kk) == null ? Double.NaN : ((Number) v.get(kk)).doubleValue());
                r.metrics.put((String) k, mm);
            }
        }
        if (json.containsKey("evaluations")) r.evaluations = ((Number) json.get("evaluations")).intValue();
        if (json.containsKey("remote")) {
            JSONObject rem = (JSONObject) json.get("remote");
            r.remoteHost = (String) rem.get("host");
            r.remoteRunDir = (String) rem.get("runDir");
            if (rem.get("pid") != null) r.remotePid = ((Number) rem.get("pid")).longValue();
        }
        return r;
    }

    /** @return short description of a value of a run: number, choice, or fitted model */
    public static String describeValue(Object v) {
        if (v instanceof JSONObject && ((JSONObject) v).containsKey("trackLength")) {
            bacmman.processing.linking.TrackLengthParameter t = new bacmman.processing.linking.TrackLengthParameter();
            t.initFromJSONEntry(((JSONObject) v).get("trackLength"));
            return String.format(Locale.US, "track length %s (mean %.1f, relative sd %.3f)", t.getDistribution(), t.getMean(), t.getRelativeSD());
        }
        if (v instanceof JSONObject) {
            Object m = ((JSONObject) v).get("model");
            if (!(m instanceof JSONObject)) return "no model";
            Object f = ((JSONObject) m).get("features");
            return "fitted model (" + (f instanceof List ? ((List<?>) f).size() : "?") + " features)";
        }
        if (v instanceof Double) return String.format(Locale.US, "%.4g", (Double) v);
        return String.valueOf(v);
    }

    /** @return value of a fitted model (see {@link ModelFitting}): {model: JSON of the logistic model (null if empty), settings: settings of the features} */
    static JSONObject modelValue(LogisticModelGroup group) {
        LogisticModel m = LogisticModelParameter.getStoredModel(group);
        JSONObject o = new JSONObject();
        o.put("model", m == null ? null : m.toJSON());
        o.put("settings", group.getSettings());
        return o;
    }

    static void setModelValue(LogisticModelGroup group, JSONObject v) {
        Object m = v.get("model");
        LogisticModelParameter.setModel(group, m == null ? null : LogisticModel.fromJSON(((JSONObject) m).toJSONString()), (String) v.get("settings"));
    }

    static JSONArray valuesToJSON(Map<List<String>, Object> values) {
        JSONArray a = new JSONArray();
        values.forEach((path, v) -> {
            JSONObject o = new JSONObject();
            o.put("path", OptimizationSettings.toJSONArray(path));
            if (v instanceof JSONObject) o.put("model", v);
            else if (v instanceof String) o.put("choice", v);
            else o.put("value", v);
            a.add(o);
        });
        return a;
    }

    static Map<List<String>, Object> valuesFromJSON(JSONArray a) {
        Map<List<String>, Object> res = new LinkedHashMap<>();
        for (Object e : a) {
            JSONObject o = (JSONObject) e;
            List<String> path = OptimizationSettings.toList((JSONArray) o.get("path"));
            res.put(path, o.containsKey("model") ? o.get("model") : o.containsKey("choice") ? o.get("choice") : ((Number) o.get("value")).doubleValue());
        }
        return res;
    }

    public void write(Path file) throws IOException {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, toJSONEntry().toJSONString().getBytes(StandardCharsets.UTF_8));
        Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    public static OptimizationRun read(Path file) throws IOException {
        try {
            return fromJSONEntry((JSONObject) new JSONParser().parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)));
        } catch (org.json.simple.parser.ParseException e) {
            throw new IOException("Invalid run file: " + file, e);
        }
    }

    @Override
    public String toString() {
        return name + " (" + objectClass + ", " + status + ")";
    }
}
