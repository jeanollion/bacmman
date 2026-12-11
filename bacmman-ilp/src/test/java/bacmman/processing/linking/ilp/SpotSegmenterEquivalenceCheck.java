package bacmman.processing.linking.ilp;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.parameters.PluginParameter;
import bacmman.configuration.parameters.PostFilterSequence;
import bacmman.core.Core;
import bacmman.data_structure.MasterDAOFactory;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.plugins.PluginFactory;
import bacmman.plugins.ProcessingPipeline;
import bacmman.plugins.Segmenter;
import bacmman.processing.optimization.CuratedTracks;
import bacmman.processing.optimization.ObjectiveScore;
import bacmman.processing.optimization.ProcessingOptimizer;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.JSONValue;
import org.junit.Assume;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Saved configurations of the former SpotSegmenter / SpotSegmenterRS: segmentation of the curated tracks with the former implementation (fixtures in bacmman.legacy_segmenters) and with the unified SpotSegmenter (converted configuration), compared by the spot detection metrics.
 * Variants: the saved configuration; for SpotSegmenter: several scales (list); for SpotSegmenterRS: constant thresholds and per-cell normalization (exact conversion expected).
 * Run with -Dspot.datasets=DIR1,DIR2 [-Dspot.selection.DIRNAME=curated_bacteria]. Output: lines starting with "EQ"
 */
public class SpotSegmenterEquivalenceCheck {

    static void log(String s) {
        System.out.println("EQ " + s);
    }

    static JSONObject findSegmenter(Object o) {
        if (o instanceof JSONObject) {
            Object n = ((JSONObject) o).get("pluginName");
            if ("SpotSegmenter".equals(n) || "SpotSegmenterRS".equals(n)) return (JSONObject) o;
            for (Object v : ((JSONObject) o).values()) {
                JSONObject r = findSegmenter(v);
                if (r != null) return r;
            }
        } else if (o instanceof JSONArray) {
            for (Object v : (JSONArray) o) {
                JSONObject r = findSegmenter(v);
                if (r != null) return r;
            }
        }
        return null;
    }

    static JSONObject copy(JSONObject o) {
        return (JSONObject) JSONValue.parse(o.toJSONString());
    }

    /** sets the parameter {@param name} of a saved segmenter */
    static void set(JSONObject segmenter, String name, Object value) {
        JSONArray params = (JSONArray) segmenter.get("params");
        for (Object p : params) if (((JSONObject) p).containsKey(name)) {
            ((JSONObject) p).put(name, value);
            return;
        }
        JSONObject e = new JSONObject();
        e.put(name, value);
        params.add(e);
    }

    static PluginParameter<ProcessingPipeline> pipeline(PluginParameter<ProcessingPipeline> configured, JSONObject segmenter) {
        PluginParameter<ProcessingPipeline> pp = configured.duplicate();
        ProcessingOptimizationBenchmark.useDistanceTracker(pp);
        PostFilterSequence pfs = (PostFilterSequence) ProcessingOptimizationBenchmark.findByName(pp, "Post-Filters");
        if (pfs != null) pfs.removeAll();
        PluginParameter<Segmenter> seg = (PluginParameter<Segmenter>) ProcessingOptimizationBenchmark.findByName(pp, "Segmentation algorithm");
        seg.initFromJSONEntry(segmenter);
        return pp;
    }

    static String metrics(ObjectiveScore s) {
        return s.toString();
    }

    @Test
    public void run() throws Exception {
        String datasets = System.getProperty("spot.datasets");
        Assume.assumeTrue(datasets != null);
        Core.getCore();
        PluginFactory.findPlugins("bacmman.legacy_segmenters");
        for (String dir : datasets.split(",")) {
            MasterDAO<?, ?> db = MasterDAOFactory.getDAO(Paths.get(dir));
            db.setConfigurationReadOnly(true);
            try {
                Experiment xp = db.getExperiment();
                String name = Paths.get(dir).getFileName().toString();
                int oc = xp.getStructureIdx("Spots");
                Path config = Files.list(Paths.get(dir)).filter(p -> p.getFileName().toString().endsWith("_config.json")).findFirst().orElseThrow(() -> new IllegalArgumentException("no configuration file"));
                JSONObject saved = findSegmenter(JSONValue.parse(new String(Files.readAllBytes(config))));
                log(name + " saved segmenter: " + saved.toJSONString());
                PluginParameter<ProcessingPipeline> configured = xp.getStructure(oc).getProcessingPipelineParameter();
                String selName = System.getProperty("spot.selection." + name, "*");
                CuratedTracks curated = "*".equals(selName) ? CuratedTracks.fromPositions(db, oc, Arrays.asList(xp.getPositionsAsString()))
                        : CuratedTracks.fromSelection(db, oc, db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals(selName)).findAny().orElseThrow(() -> new IllegalArgumentException("selection not found: " + selName)));
                List<CuratedTracks.Track> tracks = curated.getTracks();
                boolean rs = "SpotSegmenterRS".equals(saved.get("pluginName"));
                Map<String, JSONObject> variants = new LinkedHashMap<>();
                variants.put("saved", saved);
                if (rs) {
                    JSONObject v = copy(saved);
                    JSONObject rsT = new JSONObject(), seedT = new JSONObject();
                    rsT.put("pluginName", "ConstantValue");
                    rsT.put("params", JSONValue.parse("[{\"Value\": 0.3}]"));
                    seedT.put("pluginName", "ConstantValue");
                    seedT.put("params", JSONValue.parse("[{\"Value\": 3}]"));
                    set(v, "Radial Symmetry Threshold", rsT);
                    set(v, "Seed Threshold", seedT);
                    JSONObject norm = (JSONObject) JSONValue.parse(((JSONObject) ((JSONObject) ((JSONArray) v.get("params")).stream().filter(p -> ((JSONObject) p).containsKey("Intensity normalization")).findFirst().get()).get("Intensity normalization")).toJSONString());
                    norm.put("action", "PER_CELL");
                    set(v, "Intensity normalization", norm);
                    variants.put("constant thresholds, PER_CELL", v);
                } else {
                    JSONObject v = copy(saved);
                    set(v, "Scale", JSONValue.parse("[2, 2.5, 3]"));
                    variants.put("scales 2, 2.5, 3", v);
                }
                for (Map.Entry<String, JSONObject> e : variants.entrySet()) {
                    JSONObject legacy = copy(e.getValue());
                    legacy.put("pluginName", rs ? "LegacySpotSegmenterRS" : "LegacySpotSegmenter");
                    long t0 = System.currentTimeMillis();
                    ObjectiveScore former = new ProcessingOptimizer(pipeline(configured, legacy), oc, tracks).evaluateSegmentation(tracks);
                    long t1 = System.currentTimeMillis();
                    PluginParameter<ProcessingPipeline> unifiedPP = pipeline(configured, e.getValue());
                    log(name + " [" + e.getKey() + "] unified configuration: " + ProcessingOptimizationBenchmark.findByName(unifiedPP, "Segmentation algorithm").toJSONEntry());
                    ObjectiveScore unified = new ProcessingOptimizer(unifiedPP, oc, tracks).evaluateSegmentation(tracks);
                    long t2 = System.currentTimeMillis();
                    boolean same = former.metrics.equals(unified.metrics);
                    log(String.format("%s [%s] %s former=%s (%ds) unified=%s (%ds)", name, e.getKey(), same ? "IDENTICAL" : "DIFFERENT", metrics(former), (t1 - t0) / 1000, metrics(unified), (t2 - t1) / 1000));
                }
            } finally {
                db.clearCache(true, true, true);
            }
        }
    }
}
