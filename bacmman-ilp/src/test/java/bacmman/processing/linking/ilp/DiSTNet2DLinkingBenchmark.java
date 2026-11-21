package bacmman.processing.linking.ilp;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.parameters.*;
import bacmman.core.Core;
import bacmman.data_structure.ProcessingSteps;
import bacmman.data_structure.Selection;
import bacmman.data_structure.MasterDAOFactory;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.plugins.Linker;
import bacmman.plugins.ProcessingPipeline;
import bacmman.plugins.plugins.linkers.ILPLinker;
import bacmman.processing.optimization.CuratedTracks;
import bacmman.processing.optimization.ObjectiveScore;
import bacmman.processing.optimization.ParameterSpec;
import bacmman.processing.optimization.ProcessingOptimizer;
import org.junit.Assume;
import org.junit.Test;

import java.nio.file.Paths;
import java.util.*;

/**
 * DiSTNet2D tracking on curated bacteria (mother machine, phase contrast): greedy matching (+ post-processing) vs global linking (ILPLinker) from the same predictions, on the same segmentation.
 * The DiSTNet2D pipeline is read from one dataset ({@code -Ddn.pipeline=DIR:CLASS}) and applied, in memory, to the processed class of each dataset (parent: extended microchannels, as used to train the network). Curated objects: class {@code dn.curatedClass} in the selection {@code dn.scope}; processed parents: selection {@code dn.parents}. Tracks of all datasets are pooled and split alternately into train / test halves.
 * Predictions are cached on disk ({@code -Ddn.cache=DIR}, DiSTNet2D Prediction Cache): the network runs once per parent track.
 * Run with -Ddn.datasets=DIR1,DIR2 -Ddn.pipeline=DIR:7 -Ddn.cache=DIR [-Ddn.processedClass=3 -Ddn.curatedClass=1 -Ddn.scope=ds_noError_eval -Ddn.parents=ds_noError_eval_ext -Ddn.maxEvaluations=40 -Ddn.variants=G,GPP,GT,ILP,ILPN,ILPT,ILPTPP (G: greedy, PP: + SOLVE_SPLIT_MERGE post-processing, T: tuned on the train half, N: no object selection) -Ddn.ilp.set=Name=value;... -Ddn.tuneLinkDistance=false -Ddn.timeLimit=30] -Dbacmman.tmpDir=DIR
 */
public class DiSTNet2DLinkingBenchmark {

    static void log(String s) {
        System.out.println("DNB " + s);
    }

    static Parameter findByName(Parameter root, String name) {
        return ProcessingOptimizationBenchmark.findByName(root, name);
    }

    static void forEach(Parameter root, java.util.function.Consumer<Parameter> c) {
        c.accept(root);
        if (root instanceof ContainerParameter) for (Object ch : ((ContainerParameter<?, ?>) root).getChildren()) forEach((Parameter) ch, c);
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

    static void setChoice(PluginParameter<ProcessingPipeline> root, String name, String value) {
        AbstractChoiceParameter<?, ?> c = ProcessingOptimizationBenchmark.findChoice(root, name);
        if (c == null) throw new IllegalArgumentException("Choice not found: " + name);
        c.setSelectedItem(value);
    }

    static void setBool(PluginParameter<ProcessingPipeline> root, String name, boolean value) {
        Parameter p = findByName(root, name);
        if (p instanceof ConditionalParameter) p = ((ConditionalParameter<?>) p).getActionableParameter();
        ((BooleanParameter) p).setSelected(value);
    }

    /** adds the default SOLVE_SPLIT_MERGE post-processing */
    static void addPostProcessing(PluginParameter<ProcessingPipeline> root) {
        SimpleListParameter pp = (SimpleListParameter) findByName(root, "Post-processing");
        pp.insert(pp.createChildInstance());
    }

    static PluginParameter<ProcessingPipeline> withILP(PluginParameter<ProcessingPipeline> base) {
        PluginParameter<ProcessingPipeline> pp = base.duplicate();
        ((PluginParameter<Linker>) findByName(pp, "Linking Algorithm")).setPlugin(new ILPLinker());
        double tol = ParameterSpec.find(pp, "Link Distance Tolerance").getDoubleValue();
        set(pp, "Maximum Linking Distance (FTF)", tol); // greedy equivalent: tolerance of the pointing distance
        set(pp, "Maximum Frame Gap", 0);
        set(pp, "Maximum Linking Distance", tol);
        setBool(pp, "Allow splitting", true);
        set(pp, "Time Limit", Double.parseDouble(System.getProperty("dn.timeLimit", "30"))); // per component: a parent track is one large component, its fractional parts can make branch-and-bound very long
        applyOverrides(pp, System.getProperty("dn.ilp.set", ""));
        return pp;
    }

    /**
     * @param overrides name=value;... (numbers or choices)
     */
    static void applyOverrides(PluginParameter<ProcessingPipeline> pp, String overrides) {
        for (String kv : overrides.split(";")) {
            if (kv.trim().isEmpty()) continue;
            String[] e = kv.split("=");
            AbstractChoiceParameter<?, ?> c = ProcessingOptimizationBenchmark.findChoice(pp, e[0].trim());
            if (c != null) c.setSelectedItem(e[1].trim());
            else set(pp, e[0].trim(), Double.parseDouble(e[1].trim()));
            log("override: " + e[0].trim() + "=" + e[1].trim());
        }
    }

    /**
     * @return number of objects with at least 2 next objects: curated, result (test tracks, current state)
     */
    static int[] divisions(List<CuratedTracks.Track> tracks, int oc) {
        int[] res = new int[2];
        for (CuratedTracks.Track t : tracks) {
            bacmman.processing.optimization.CuratedSample s = t.sample(oc);
            for (List<bacmman.data_structure.SegmentedObject> l : s.groundTruth.values()) for (bacmman.data_structure.SegmentedObject o : l) if (bacmman.data_structure.SegmentedObjectEditor.getNext(o).count() >= 2) ++res[0];
            for (List<bacmman.data_structure.SegmentedObject> l : s.result.values()) for (bacmman.data_structure.SegmentedObject o : l) if (bacmman.data_structure.SegmentedObjectEditor.getNext(o).count() >= 2) ++res[1];
        }
        return res;
    }

    @Test
    public void run() throws Exception {
        String datasets = System.getProperty("dn.datasets");
        Assume.assumeTrue(datasets != null);
        Core.getCore();
        int maxEval = Integer.getInteger("dn.maxEvaluations", 40);
        int processedOC = Integer.getInteger("dn.processedClass", 3), curatedOC = Integer.getInteger("dn.curatedClass", 1);
        List<String> variants = Arrays.asList(System.getProperty("dn.variants", "G,GPP,GT,ILP,ILPN,ILPT,ILPTPP").split(","));
        String[] pipelineRef = System.getProperty("dn.pipeline").split(":");
        String cache = System.getProperty("dn.cache");

        // DiSTNet2D pipeline
        PluginParameter<ProcessingPipeline> pipeline;
        {
            MasterDAO<?, ?> db = MasterDAOFactory.getDAO(Paths.get(pipelineRef[0]));
            db.setConfigurationReadOnly(true);
            PluginParameter<ProcessingPipeline> attached = db.getExperiment().getStructure(Integer.parseInt(pipelineRef[1])).getProcessingPipelineParameter();
            Map<FileChooser, String> absolute = new LinkedHashMap<>();
            forEach(attached, p -> {
                if (p instanceof FileChooser && ((FileChooser) p).getFirstSelectedFilePath() != null) absolute.put((FileChooser) p, ((FileChooser) p).getFirstSelectedFilePath());
            });
            pipeline = attached.duplicate();
            List<String> abs = new ArrayList<>(absolute.values());
            List<FileChooser> dup = new ArrayList<>();
            forEach(pipeline, p -> {
                if (p instanceof FileChooser && ((FileChooser) p).getFirstSelectedFilePath() != null) dup.add((FileChooser) p);
            });
            for (int i = 0; i < dup.size(); ++i) dup.get(i).setSelectedFilePath(abs.get(i));
            log("pipeline files: " + abs);
            db.unlockConfiguration();
        }
        ((FileChooser) findByName(pipeline, "Prediction Cache")).setSelectedFilePath(cache);
        log("pipeline: " + pipeline.toJSONEntry());

        // curated tracks of all datasets
        List<CuratedTracks.Track> all = new ArrayList<>();
        List<MasterDAO<?, ?>> dbs = new ArrayList<>();
        for (String dir : datasets.split(",")) {
            MasterDAO<?, ?> db = MasterDAOFactory.getDAO(Paths.get(dir));
            db.setConfigurationReadOnly(true);
            dbs.add(db);
            Experiment xp = db.getExperiment();
            Selection scope = db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals(System.getProperty("dn.scope", "ds_noError_eval"))).findAny().orElse(null);
            Selection parents = db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals(System.getProperty("dn.parents", "ds_noError_eval_ext"))).findAny().orElse(null);
            if (scope == null || parents == null) {
                log(db.getDBName() + ": selections not found, skipped");
                continue;
            }
            CuratedTracks ct = CuratedTracks.fromSelections(db, curatedOC, scope, processedOC, parents);
            log(String.format("%s: %d tracks, %d curated objects (curated class %s, processed class %s, split allowed: %s)", db.getDBName(), ct.getTracks().size(), ct.getTracks().stream().mapToInt(CuratedTracks.Track::groundTruthObjects).sum(), xp.getStructure(curatedOC).getName(), xp.getStructure(processedOC).getName(), xp.getStructure(curatedOC).allowSplit()));
            all.addAll(ct.getTracks());
        }
        List<CuratedTracks.Track> train = new ArrayList<>(), test = new ArrayList<>();
        for (int i = 0; i < all.size(); ++i) (i % 2 == 0 ? train : test).add(all.get(i));
        log("tracks: " + all.size() + " train: " + train + " test: " + test);

        // predictions computed once per track (sequentially), then cached
        long t0 = System.currentTimeMillis();
        for (CuratedTracks.Track t : all) {
            long t1 = System.currentTimeMillis();
            ProcessingSteps.segment(pipeline.instantiatePlugin(), processedOC, t.parentTrack, true);
            log(String.format("segmented %s (%d frames) in %ds", t, t.parentTrack.size(), (System.currentTimeMillis() - t1) / 1000));
        }
        log(String.format("predictions + segmentation of all tracks: %ds", (System.currentTimeMillis() - t0) / 1000));

        Map<String, ObjectiveScore> results = new LinkedHashMap<>();
        for (String v : variants) {
            long t1 = System.currentTimeMillis();
            PluginParameter<ProcessingPipeline> pp = pipeline.duplicate();
            boolean ilp = v.startsWith("ILP"), tuned = v.endsWith("T") || v.endsWith("TPP"), withPP = v.endsWith("PP");
            if (ilp) pp = withILP(pp);
            boolean noSelection = ilp && v.contains("N"); // all objects kept
            if (noSelection) setBool(pp, "Select Objects", false);
            if (withPP || v.equals("GT")) addPostProcessing(pp);
            ProcessingOptimizer opt = new ProcessingOptimizer(pp, processedOC, train).setMaxEvaluations(maxEval).setLogger(m -> log(v + " " + m));
            PluginParameter<ProcessingPipeline> p = opt.getPipeline();
            if (ilp && !noSelection && Boolean.parseBoolean(System.getProperty("dn.calibrate", "true"))) {
                setChoice(p, "Object Reward", "PROBABILITY");
                log(v + " " + opt.calibrateQuality(((bacmman.plugins.plugins.optimization.AOGMObjective) opt.getTrackingObjective()).getMatcher()));
            }
            if (tuned) {
                List<ParameterSpec> specs = new ArrayList<>();
                if (ilp) {
                    if (Boolean.getBoolean("dn.tuneLinkDistance")) specs.add(ParameterSpec.of(p, ProcessingOptimizationBenchmark.findChoice(p, "Link Distance")));
                    specs.add(spec(p, "Maximum Linking Distance (FTF)", 1, 40, true));
                    specs.add(spec(p, "Track Start Cost", 0.02, 20, true));
                    specs.add(spec(p, "Track End Cost", 0.02, 20, true));
                    specs.add(spec(p, "Split Cost", 0.02, 20, true));
                    specs.add(spec(p, "Event Probability Weight", 0.01, 20, true));
                    if (ParameterSpec.find(p, "Object Reward Weight") != null) specs.add(spec(p, "Object Reward Weight", 0.01, 20, true));
                } else {
                    specs.add(spec(p, "Link Distance Tolerance", 0, 40, false));
                }
                opt.optimizeLinking(specs);
                log(v + " optimized: " + specs.stream().map(s -> s.getName() + "=" + s.get(p)).reduce((a, b) -> a + ", " + b).orElse(""));
            }
            ProcessingOptimizer evalTest = new ProcessingOptimizer(p, processedOC, test);
            ObjectiveScore sc = evalTest.evaluateTracking(test);
            ObjectiveScore scTrain = new ProcessingOptimizer(p, processedOC, train).evaluateTracking(train);
            results.put(v, sc);
            int[] div = divisions(test, processedOC);
            log(String.format("%s test divisions: curated %d, result %d", v, div[0], div[1]));
            log(String.format("%s test: %s | train: %s (%ds)", v, sc, scTrain, (System.currentTimeMillis() - t1) / 1000));
        }
        log("SUMMARY (test half)");
        results.forEach((k, s) -> log(k + ": " + s));
        for (MasterDAO<?, ?> db : dbs) {
            db.unlockConfiguration();
            db.clearCache(false, false, true);
        }
    }
}
