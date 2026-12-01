package bacmman.plugins.plugins.trackers;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.parameters.*;
import bacmman.core.Core;
import bacmman.data_structure.ProcessingSteps;
import bacmman.data_structure.Selection;
import bacmman.data_structure.MasterDAOFactory;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.plugins.Linker;
import bacmman.plugins.ProcessingPipeline;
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
 * Run with -Ddn.datasets=DIR1,DIR2 -Ddn.pipeline=DIR:CLASS -Ddn.cache=DIR [-Ddn.processedClass=3 -Ddn.curatedClass=1 -Ddn.scope=... -Ddn.parents=... | -Ddn.positions=1,2 (whole positions curated, processed class = curated class)] [-Ddn.split=tracks|frames] -Ddn.variants=G,G0,GT,ILP,ILPA,ILPAM,... -Dbacmman.tmpDir=DIR
 * Variants: G greedy (DiSTNet2D Linking Method GREEDY, post-processing as configured), G0 greedy without post-processing, ILP global linking (Linking Method GREEDY then GLOBAL), flags A segmentation alternatives, M merges allowed, S single-link probability not used, E edge rule (Edge Object Size = -Ddn.edgeSize, default 150), L calibrated link evidence (fitted on the train half), D calibrated link evidence (default coefficients), T tuned on the train half (Link Distance Tolerance, alternative costs). Diagnostics: ORACLE, MISSED, DIV, CALIB, DIFF:A:B, STMDIFF:A:B.
 * Options: -Ddn.fillBlackBorder=true (test pre-filter FillBlackBorder: black border lines of the images filled, dedicated dn.cache), -Ddn.inspect=position:frame:index[:n],... (predictions and links of curated objects, see inspectCuratedObjects), -Ddn.set=Name=value;... (overrides of the DiSTNet2D pipeline, e.g. Gap Closing=3), -Ddn.alt.set=..., -Ddn.consistency=P, -Ddn.maxIntensity=I (objects at least this bright not evaluated by STM, e.g. dead nuclei), -Ddn.edgeContact=0.25, -Ddn.divOverlap=0.5, -Ddn.occlusion=F [-Ddn.occlusionImage=true] (synthetic occlusions), -Ddn.nullLinks=true
 */
public class DiSTNet2DLinkingBenchmark {

    static Parameter findParameterByName(Parameter root, String name) {
        if (name.equals(root.getName())) return root; // some list children have no name
        if (root instanceof ContainerParameter) {
            for (Object c : ((ContainerParameter<?, ?>) root).getChildren()) {
                Parameter r = findParameterByName((Parameter) c, name);
                if (r != null) return r;
            }
        }
        return null;
    }

    /** first choice parameter named {@param name} (depth-first), also the choice of a conditional parameter */
    static AbstractChoiceParameter<?, ?> findChoice(Parameter root, String name) {
        if (root instanceof AbstractChoiceParameter && name.equals(root.getName())) return (AbstractChoiceParameter<?, ?>) root;
        if (root instanceof ConditionalParameterAbstract && ((ConditionalParameterAbstract<?, ?>) root).getActionableParameter() instanceof AbstractChoiceParameter && name.equals(root.getName())) return (AbstractChoiceParameter<?, ?>) ((ConditionalParameterAbstract<?, ?>) root).getActionableParameter();
        if (root instanceof ContainerParameter) {
            for (Object c : ((ContainerParameter<?, ?>) root).getChildren()) {
                AbstractChoiceParameter<?, ?> r = findChoice((Parameter) c, name);
                if (r != null) return r;
            }
        }
        return null;
    }

    static void log(String s) {
        System.out.println("DNB " + s);
    }

    static Parameter findByName(Parameter root, String name) {
        return findParameterByName(root, name);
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
        AbstractChoiceParameter<?, ?> c = findChoice(root, name);
        if (c == null) throw new IllegalArgumentException("Choice not found: " + name);
        c.setSelectedItem(value);
    }

    static void setBool(PluginParameter<ProcessingPipeline> root, String name, boolean value) {
        Parameter p = findByName(root, name);
        if (p instanceof ConditionalParameter) p = ((ConditionalParameter<?>) p).getActionableParameter();
        ((BooleanParameter) p).setSelected(value);
    }

    /**
     * Sets the post-processing of DiSTNet2D: none, or the configured one ({@param configured}: JSON of the configured list), or the default SOLVE_SPLIT_MERGE if none is configured
     */
    static void setPostProcessing(PluginParameter<ProcessingPipeline> root, boolean on, Object configured) {
        SimpleListParameter pp = (SimpleListParameter) findByName(root, "Post-processing");
        pp.removeAllElements();
        if (!on) return;
        if (configured != null) pp.initFromJSONEntry(configured);
        if (pp.getChildCount() == 0) pp.insert(pp.createChildInstance());
    }

    /**
     * @return copy of {@param base} with the GLOBAL linking method of DiSTNet2D (ILPLinker configured by DiSTNet2D), without segmentation alternatives nor merges (flags A and M of the variants)
     */
    static PluginParameter<ProcessingPipeline> withILP(PluginParameter<ProcessingPipeline> base) {
        PluginParameter<ProcessingPipeline> pp = base.duplicate();
        setChoice(pp, "Linking Method", "GLOBAL");
        setBool(pp, "Segmentation Alternatives", false);
        setBool(pp, "Allow Merges", false);
        setBool(pp, "Use Single-Link Probability", true);
        setBool(pp, "Calibrated Link Evidence", false);
        return pp;
    }

    /**
     * @param overrides name=value;... (numbers or choices)
     */
    static void applyOverrides(PluginParameter<ProcessingPipeline> pp, String overrides) {
        for (String kv : overrides.split(";")) {
            if (kv.trim().isEmpty()) continue;
            String[] e = kv.split("=");
            AbstractChoiceParameter<?, ?> c = findChoice(pp, e[0].trim());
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
        List<String> variants = Arrays.asList(System.getProperty("dn.variants", "G,GNP,GT,ILPN,ILP,ILPT,ILPTPP").split(","));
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
            // DefaultEngine needs the experiment and the user properties: replaced by TF2engine with the same parameters
            PluginParameter<bacmman.plugins.DLEngine> dl = (PluginParameter<bacmman.plugins.DLEngine>) findByName(pipeline, "DLEngine");
            if ("DefaultEngine".equals(dl.getPluginName())) {
                bacmman.plugins.DLEngine tf = new bacmman.plugins.plugins.dl_engines.TF2engine();
                ParameterUtils.setContent(Arrays.asList(tf.getParameters()), dl.getParameters());
                dl.setPlugin(tf);
                log("DefaultEngine replaced by TF2engine: " + dl.toJSONEntry());
            }
            db.unlockConfiguration();
        }
        ((FileChooser) findByName(pipeline, "Prediction Cache")).setSelectedFilePath(cache);
        applyOverrides(pipeline, System.getProperty("dn.set", "")); // e.g. Batch Size=4 (GPU memory)
        log("pipeline: " + pipeline.toJSONEntry());

        Object configuredPP = findByName(pipeline, "Post-processing").toJSONEntry();
        log("configured post-processing: " + configuredPP);
        // curated tracks of all datasets
        List<CuratedTracks.Track> all = new ArrayList<>();
        List<MasterDAO<?, ?>> dbs = new ArrayList<>();
        String positions = System.getProperty("dn.positions");
        for (String dir : datasets.split(",")) {
            MasterDAO<?, ?> db = MasterDAOFactory.getDAO(Paths.get(dir));
            db.setConfigurationReadOnly(true);
            dbs.add(db);
            Experiment xp = db.getExperiment();
            if (positions != null) { // whole positions curated (indices), processed class = curated class
                List<String> names = new ArrayList<>();
                for (String i : positions.split(",")) names.add(xp.getPositionsAsString()[Integer.parseInt(i.trim())]);
                CuratedTracks ct = CuratedTracks.fromPositions(db, processedOC, names);
                log(String.format("%s: positions %s, %d tracks, %d curated objects (class %s)", db.getDBName(), names, ct.getTracks().size(), ct.getTracks().stream().mapToInt(CuratedTracks.Track::groundTruthObjects).sum(), xp.getStructure(processedOC).getName()));
                all.addAll(ct.getTracks());
                continue;
            }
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
        String splitMode = System.getProperty("dn.split", "tracks");
        if (splitMode.equals("frames")) { // first frames of every track to optimize, last frames to evaluate
            CuratedTracks pooled = CuratedTracks.of(all);
            List<List<CuratedTracks.Track>> sp = pooled.splitFrames(Double.parseDouble(System.getProperty("dn.trainFraction", "0.5")));
            train.addAll(sp.get(0));
            test.addAll(sp.get(1));
        } else for (int i = 0; i < all.size(); ++i) (i % 2 == 0 ? train : test).add(all.get(i));
        if (Boolean.getBoolean("dn.swap")) { // train on the test half and conversely
            List<CuratedTracks.Track> tmp = new ArrayList<>(train);
            train.clear();
            train.addAll(test);
            test.clear();
            test.addAll(tmp);
        }
        log("tracks: " + all.size() + ", split: " + splitMode + ", train: " + train.size() + " (" + train.stream().mapToInt(CuratedTracks.Track::groundTruthObjects).sum() + " curated objects) test: " + test.size() + " (" + test.stream().mapToInt(CuratedTracks.Track::groundTruthObjects).sum() + " curated objects)");

        // synthetic occlusions in the images (dn.occlusionImage): curated objects erased from the input images before prediction (use a dedicated dn.cache: track pre-filters are not part of the prediction cache key)
        if (occlusionFraction() > 0 && Boolean.getBoolean("dn.occlusionImage")) {
            bacmman.plugins.plugins.track_pre_filters.SyntheticOcclusion.clear();
            IMAGE_OCCLUSIONS.clear();
            int n = 0;
            for (CuratedTracks.Track t : all) {
                List<Occlusion> occ = selectOcclusions(t.position, t.sample(processedOC).groundTruth, occlusionFraction());
                IMAGE_OCCLUSIONS.addAll(occ);
                for (Occlusion o : occ) {
                    Set<Long> px = new HashSet<>();
                    List<int[]> xy = new ArrayList<>();
                    for (bacmman.data_structure.Voxel v : absoluteVoxels(o.g, false)) for (int dx = -2; dx <= 2; ++dx) for (int dy = -2; dy <= 2; ++dy) if (dx * dx + dy * dy <= 4 && px.add(key(v.x + dx, v.y + dy))) xy.add(new int[]{v.x + dx, v.y + dy});
                    bacmman.plugins.plugins.track_pre_filters.SyntheticOcclusion.register(t.parentTrack.get(0).getPositionName(), o.g.getFrame(), xy); // position name of the processed (copied) parent track
                }
                n += occ.size();
            }
            ((bacmman.configuration.parameters.TrackPreFilterSequence) findByName(pipeline, "Track Pre-Filters")).add(new bacmman.plugins.plugins.track_pre_filters.SyntheticOcclusion());
            log("image occlusions: " + n + " curated objects erased from the input images");
        }
        // test only: black border lines of some curated images (acquisition artefact absent from future data) filled with the nearest column / row (dn.fillBlackBorder; use a dedicated dn.cache)
        if (Boolean.getBoolean("dn.fillBlackBorder")) {
            ((bacmman.configuration.parameters.TrackPreFilterSequence) findByName(pipeline, "Track Pre-Filters")).add(new bacmman.plugins.plugins.track_pre_filters.FillBlackBorder());
            log("black borders filled (test pre-filter FillBlackBorder)");
        }
        // predictions computed once per track (sequentially), then cached
        long t0 = System.currentTimeMillis();
        for (CuratedTracks.Track t : all) {
            long t1 = System.currentTimeMillis();
            ProcessingSteps.segment(pipeline.instantiatePlugin(), processedOC, t.parentTrack, true);
            log(String.format("segmented %s (%d frames) in %ds", t, t.parentTrack.size(), (System.currentTimeMillis() - t1) / 1000));
        }
        log(String.format("predictions + segmentation of all tracks: %ds", (System.currentTimeMillis() - t0) / 1000));
        if (Boolean.getBoolean("dn.fillBlackBorder")) log("black borders: frames modified by the pre-filter: " + bacmman.plugins.plugins.track_pre_filters.FillBlackBorder.APPLIED.get());
        if (occlusionFraction() > 0 && Boolean.getBoolean("dn.occlusionImage")) log("image occlusions: frames modified by the pre-filter: " + bacmman.plugins.plugins.track_pre_filters.SyntheticOcclusion.APPLIED.get());

        // curated links whose predicted link multiplicity says "no link" (forward or backward) while both objects are segmented (dn.nullLinks)
        if (Boolean.getBoolean("dn.nullLinks")) {
            NULL_LINKS.clear();
            ProcessingOptimizer o = new ProcessingOptimizer(pipeline, processedOC, all);
            List<bacmman.processing.optimization.CuratedSample> samples = o.candidateSamples(all);
            bacmman.plugins.plugins.trackers.DiSTNet2D dn = (bacmman.plugins.plugins.trackers.DiSTNet2D) ((bacmman.plugins.ProcessingPipelineWithTracking<?, ?>) pipeline.instantiatePlugin()).getTracker();
            for (int i = 0; i < all.size(); ++i) NULL_LINKS.addAll(dn.nullPredictedCuratedLinks(processedOC, all.get(i).parentTrack, samples.get(i).groundTruth));
            log("curated links predicted as no link (both objects segmented): " + NULL_LINKS.size());
            for (Object[] r : NULL_LINKS) log(String.format("NULLLINK f=%d a=%s b=%s nullFW=%s nullBW=%s dFW=%.1f dBW=%.1f border=%d sizeA=%.0f sizeB=%.0f touchA=%s touchB=%s", ((bacmman.data_structure.SegmentedObject) r[0]).getFrame(), ((bacmman.data_structure.SegmentedObject) r[0]).getRegion().getGeomCenter(false), ((bacmman.data_structure.SegmentedObject) r[1]).getRegion().getGeomCenter(false), r[2], r[3], (Double) r[4], (Double) r[5], (Integer) r[6], ((Number) r[7]).doubleValue(), ((Number) r[8]).doubleValue(), r[9], r[10]));
        }
        // inspection of curated objects (dn.inspect=position substring:frame:index:number of frames to follow the curated track,...): predictions of the objects, then the links of each variant
        if (System.getProperty("dn.inspect") != null) {
            ProcessingOptimizer o = new ProcessingOptimizer(pipeline, processedOC, all);
            List<bacmman.processing.optimization.CuratedSample> samples = o.candidateSamples(all);
            bacmman.plugins.plugins.trackers.DiSTNet2D dn = (bacmman.plugins.plugins.trackers.DiSTNet2D) ((bacmman.plugins.ProcessingPipelineWithTracking<?, ?>) pipeline.instantiatePlugin()).getTracker();
            for (CuratedTracks.Track t : all) { // intensity profile near the image edges (first frame): mean of the first / last columns and rows
                bacmman.image.Image im = t.parentTrack.get(0).getRawImage(processedOC);
                StringBuilder sb = new StringBuilder("INSPECT " + t.position + " frame " + t.parentTrack.get(0).getFrame() + " size " + im.sizeX() + "x" + im.sizeY() + " column means (left / right), row means (top / bottom):");
                for (int side = 0; side < 4; ++side) {
                    sb.append(side == 0 ? " L" : side == 1 ? " R" : side == 2 ? " T" : " B");
                    for (int k = 0; k < 8; ++k) {
                        double sum = 0; int n = 0;
                        if (side < 2) { int x = side == 0 ? k : im.sizeX() - 1 - k; for (int y = 0; y < im.sizeY(); ++y) { sum += im.getPixel(x, y, 0); ++n; } }
                        else { int y = side == 2 ? k : im.sizeY() - 1 - k; for (int x = 0; x < im.sizeX(); ++x) { sum += im.getPixel(x, y, 0); ++n; } }
                        sb.append(String.format(" %.0f", sum / n));
                    }
                }
                log(sb.toString());
            }
            for (int i = 0; i < all.size(); ++i) {
                List<bacmman.data_structure.SegmentedObject> ins = inspected(all.get(i).position, samples.get(i).groundTruth);
                if (ins.isEmpty()) continue;
                for (String r : dn.inspectCuratedObjects(processedOC, all.get(i).parentTrack, samples.get(i).groundTruth, ins)) log("INSPECT " + all.get(i).position + " " + r);
            }
        }
        Map<String, String> summary = new LinkedHashMap<>();
        for (String v : variants) {
            long t1 = System.currentTimeMillis();
            if (v.equals("ORACLE")) { // bound given the segmentation: curated objects matched by a candidate, with their curated links (perfect selection and linking; over-segmentation ignored)
                ProcessingOptimizer opt = new ProcessingOptimizer(pipeline, processedOC, test);
                bacmman.processing.tracking_evaluation.ObjectMatcher m = ((bacmman.plugins.plugins.optimization.AOGMObjective) opt.getTrackingObjective()).getMatcher();
                List<bacmman.processing.optimization.CuratedSample> oracle = new ArrayList<>();
                for (bacmman.processing.optimization.CuratedSample cs : opt.candidateSamples(test)) {
                    Map<Integer, List<bacmman.data_structure.SegmentedObject>> kept = new HashMap<>();
                    for (Map.Entry<Integer, List<bacmman.data_structure.SegmentedObject>> e : cs.groundTruth.entrySet()) {
                        List<bacmman.data_structure.SegmentedObject> res = cs.result.get(e.getKey()), k = new ArrayList<>();
                        if (res != null) for (bacmman.processing.tracking_evaluation.ObjectMatcher.Match<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject> match : m.match(e.getValue(), res, bacmman.data_structure.SegmentedObject::getRegion, bacmman.data_structure.SegmentedObject::getRegion)) k.add(match.groundTruth);
                        kept.put(e.getKey(), k);
                    }
                    oracle.add(new bacmman.processing.optimization.CuratedSample(cs.groundTruth, kept));
                }
                ObjectiveScore sc = opt.getTrackingObjective().evaluate(oracle);
                summary.put(v, "AOGM: " + sc);
                log(String.format("%s test: %s (%ds)", v, sc, (System.currentTimeMillis() - t1) / 1000));
                continue;
            }
            if (v.equals("CALIB")) { // calibration of the predicted link multiplicity on the curated objects (all tracks): reliability, ECE, log-loss, temperature
                ProcessingOptimizer o = new ProcessingOptimizer(pipeline, processedOC, all);
                List<bacmman.processing.optimization.CuratedSample> samples = o.candidateSamples(all); // restores the segmentation
                bacmman.plugins.plugins.trackers.DiSTNet2D dn = (bacmman.plugins.plugins.trackers.DiSTNet2D) ((bacmman.plugins.ProcessingPipelineWithTracking<?, ?>) pipeline.instantiatePlugin()).getTracker();
                List<double[]> rows = new ArrayList<>();
                for (int i = 0; i < all.size(); ++i) rows.addAll(dn.linkMultiplicityCalibrationData(processedOC, all.get(i).parentTrack, samples.get(i).groundTruth));
                int edge = Integer.parseInt(System.getProperty("dn.edge", "2"));
                for (int dir = 0; dir <= 1; ++dir) {
                    final int d = dir;
                    List<double[]> all_ = rows.stream().filter(r -> r[0] == d && (maxIntensity() <= 0 || r[5] < maxIntensity())).collect(java.util.stream.Collectors.toList());
                    List<double[]> inner = all_.stream().filter(r -> r[6] > edge).collect(java.util.stream.Collectors.toList());
                    lmCalibration((dir == 1 ? "FW" : "BW") + " all", all_);
                    lmCalibration((dir == 1 ? "FW" : "BW") + " not at the border", inner);
                }
                continue;
            }
            if (v.equals("DIV")) { // curated divisions: segmentation of the mother and daughters, predicted link multiplicity, pointing distances (all tracks)
                ProcessingOptimizer o = new ProcessingOptimizer(pipeline, processedOC, all);
                List<bacmman.processing.optimization.CuratedSample> samples = o.candidateSamples(all); // restores the segmentation
                bacmman.plugins.plugins.trackers.DiSTNet2D dn = (bacmman.plugins.plugins.trackers.DiSTNet2D) ((bacmman.plugins.ProcessingPipelineWithTracking<?, ?>) pipeline.instantiatePlugin()).getTracker();
                for (int i = 0; i < all.size(); ++i) dn.divisionDiagnostic(processedOC, all.get(i).parentTrack, samples.get(i).groundTruth).forEach(DiSTNet2DLinkingBenchmark::log);
                continue;
            }
            if (v.equals("MISSED")) { // curated objects matched by no candidate (all frames): distance to the parent border, curated neighbors in contact, cluster of touching curated objects, overlap with candidates; compared with the matched curated objects
                missed(pipeline, processedOC, all);
                continue;
            }
            if (v.startsWith("STMDIFF")) { // STMDIFF:A:B frames where B has more STM false negative links than A; links (object centers) of A absent from B there, and conversely
                String[] ab = v.split(":");
                Map<String, Map<Integer, Double>> fnByFrame = new HashMap<>();
                Map<String, Map<Integer, Set<String>>> linksByFrame = new HashMap<>();
                for (String name : new String[]{ab[1], ab[2]}) {
                    PluginParameter<ProcessingPipeline> pv = variantPipeline(name, pipeline, configuredPP);
                    ProcessingOptimizer o = new ProcessingOptimizer(pv, processedOC, train);
                    if (name.contains("A")) calibrateAlternatives(name, o, o.getPipeline(), processedOC, train);
                    ProcessingOptimizer ot = new ProcessingOptimizer(o.getPipeline(), processedOC, test);
                    log(v + " " + name + " test: " + ot.evaluateTracking(test));
                    Map<Integer, Double> fn = new TreeMap<>();
                    Map<Integer, Set<String>> lk = new HashMap<>();
                    bacmman.plugins.plugins.measurements.SegmentationAndTrackingMetrics stm = new bacmman.plugins.plugins.measurements.SegmentationAndTrackingMetrics().setMitosisFrameTolerance(0);
                    for (CuratedTracks.Track t : test) {
                        bacmman.processing.optimization.CuratedSample cs = t.sample(processedOC);
                        for (int f : cs.groundTruth.keySet()) {
                            if (!cs.groundTruth.containsKey(f - 1) || !cs.result.containsKey(f) || !cs.result.containsKey(f - 1)) continue;
                            Map<Integer, List<bacmman.data_structure.SegmentedObject>> g2 = new HashMap<>(), r2 = new HashMap<>();
                            g2.put(f - 1, cs.groundTruth.get(f - 1)); g2.put(f, cs.groundTruth.get(f));
                            r2.put(f - 1, cs.result.get(f - 1)); r2.put(f, cs.result.get(f));
                            Map<String, Double> m = stm.compute(g2, r2, processedOC, f - 1);
                            fn.merge(t.position.hashCode() * 10000 + f, m.getOrDefault("FalseNegativeLink", 0.) + 0, Double::sum);
                            Set<String> links = new HashSet<>();
                            for (bacmman.data_structure.SegmentedObject n : cs.result.get(f)) bacmman.data_structure.SegmentedObjectEditor.getPrevious(n).forEach(pr -> links.add(pr.getRegion().getCenterOrGeomCenter() + "->" + n.getRegion().getCenterOrGeomCenter()));
                            lk.put(t.position.hashCode() * 10000 + f, links);
                        }
                    }
                    fnByFrame.put(name, fn);
                    linksByFrame.put(name, lk);
                }
                Map<Integer, Double> fa = fnByFrame.get(ab[1]), fb = fnByFrame.get(ab[2]);
                log(String.format("%s: STM false negative links %s: %.0f, %s: %.0f", v, ab[1], fa.values().stream().mapToDouble(d -> d).sum(), ab[2], fb.values().stream().mapToDouble(d -> d).sum()));
                for (int k : fb.keySet()) {
                    double d = fb.get(k) - fa.getOrDefault(k, 0.);
                    if (d == 0) continue;
                    Set<String> la = linksByFrame.get(ab[1]).getOrDefault(k, Collections.emptySet()), lb = linksByFrame.get(ab[2]).getOrDefault(k, Collections.emptySet());
                    Set<String> onlyA = new TreeSet<>(la), onlyB = new TreeSet<>(lb);
                    onlyA.removeAll(lb);
                    onlyB.removeAll(la);
                    log(String.format("%s frame %d (pos %d): FN links %s %.0f %s %.0f | only %s: %s | only %s: %s", v, k % 10000, k / 10000, ab[1], fa.getOrDefault(k, 0.), ab[2], fb.get(k), ab[1], onlyA, ab[2], onlyB));
                }
                continue;
            }
            if (v.startsWith("DIFF")) { // DIFF:A:B curated links realized by variant A and not by variant B (test), with the state of B at these objects
                String[] ab = v.split(":");
                Map<String, Set<List<Object>>> realized = new HashMap<>();
                Map<String, Map<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject>> g2pAll = new HashMap<>();
                for (String name : new String[]{ab[1], ab[2]}) {
                    PluginParameter<ProcessingPipeline> pv = variantPipeline(name, pipeline, configuredPP);
                    ProcessingOptimizer o = new ProcessingOptimizer(pv, processedOC, test);
                    log(v + " " + name + " test: " + o.evaluateTracking(test));
                    bacmman.processing.tracking_evaluation.ObjectMatcher m = ((bacmman.plugins.plugins.optimization.AOGMObjective) o.getTrackingObjective()).getMatcher();
                    Set<List<Object>> links = new HashSet<>();
                    Map<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject> g2p = new HashMap<>();
                    for (CuratedTracks.Track t : test) {
                        bacmman.processing.optimization.CuratedSample cs = t.sample(processedOC);
                        Map<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject> p2g = new HashMap<>();
                        for (Map.Entry<Integer, List<bacmman.data_structure.SegmentedObject>> e : cs.groundTruth.entrySet()) {
                            List<bacmman.data_structure.SegmentedObject> res = cs.result.get(e.getKey());
                            if (res == null) continue;
                            for (bacmman.processing.tracking_evaluation.ObjectMatcher.Match<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject> mt : m.match(e.getValue(), res, bacmman.data_structure.SegmentedObject::getRegion, bacmman.data_structure.SegmentedObject::getRegion)) {
                                p2g.put(mt.result, mt.groundTruth);
                                g2p.put(mt.groundTruth, mt.result);
                            }
                        }
                        for (List<bacmman.data_structure.SegmentedObject> l : cs.result.values()) for (bacmman.data_structure.SegmentedObject p2 : l) {
                            bacmman.data_structure.SegmentedObjectEditor.getPrevious(p2).forEach(p1 -> {
                                bacmman.data_structure.SegmentedObject g1 = p2g.get(p1), g2 = p2g.get(p2);
                                if (g1 != null && g2 != null && bacmman.data_structure.SegmentedObjectEditor.getPrevious(g2).anyMatch(g1::equals)) links.add(Arrays.asList(g1, g2));
                            });
                        }
                    }
                    realized.put(name, links);
                    g2pAll.put(name, g2p);
                    // describe the state of B at the links of A it misses (B is evaluated second: its objects are the current ones)
                    if (name.equals(ab[2])) {
                        Set<List<Object>> missed = new HashSet<>(realized.get(ab[1]));
                        missed.removeAll(links);
                        Set<List<Object>> extra = new HashSet<>(links);
                        extra.removeAll(realized.get(ab[1]));
                        log(String.format("%s: curated links realized by %s: %d, by %s: %d, by %s only: %d, by %s only: %d", v, ab[1], realized.get(ab[1]).size(), ab[2], links.size(), ab[1], missed.size(), ab[2], extra.size()));
                        int n = 0;
                        for (List<Object> l : missed) {
                            if (++n > 60) break;
                            bacmman.data_structure.SegmentedObject g1 = (bacmman.data_structure.SegmentedObject) l.get(0), g2 = (bacmman.data_structure.SegmentedObject) l.get(1);
                            bacmman.data_structure.SegmentedObject p1 = g2p.get(g1), p2 = g2p.get(g2);
                            String d1 = p1 == null ? "unmatched" : "next=" + bacmman.data_structure.SegmentedObjectEditor.getNext(p1).map(x -> x.getRegion().getCenterOrGeomCenter().toString() + (p2 != null && x.equals(p2) ? "*" : "")).collect(java.util.stream.Collectors.toList());
                            String d2 = p2 == null ? "unmatched" : "prev=" + bacmman.data_structure.SegmentedObjectEditor.getPrevious(p2).map(x -> x.getRegion().getCenterOrGeomCenter().toString()).collect(java.util.stream.Collectors.toList());
                            log(String.format("%s missed by %s: F%d %s (size %.0f, GT next %d) -> F%d %s | %s: source %s %s ; target %s %s", v, ab[2], g1.getFrame(), g1.getRegion().getCenterOrGeomCenter(), g1.getRegion().size(), bacmman.data_structure.SegmentedObjectEditor.getNext(g1).count(), g2.getFrame(), g2.getRegion().getCenterOrGeomCenter(), ab[2], p1 == null ? "-" : p1.getRegion().getCenterOrGeomCenter(), d1, p2 == null ? "-" : p2.getRegion().getCenterOrGeomCenter(), d2));
                        }
                    }
                }
                continue;
            }
            // variant name: G (greedy, DiSTNet2D Linking Method GREEDY) or ILP (Linking Method GLOBAL), then flags: 0 no post-processing (greedy), A segmentation alternatives (ILP), M merges allowed (ILP), S single-link probability not used (ILP), E edge rule (ILP), L calibrated link evidence fitted on the train half (ILP), D calibrated link evidence with the default coefficients (ILP), T tuned on the train half
            boolean ilp = v.startsWith("ILP");
            String flags = ilp ? v.substring(3) : v.substring(1);
            boolean tuned = flags.contains("T"), alternatives = ilp && flags.contains("A");
            PluginParameter<ProcessingPipeline> pp = variantPipeline(v, pipeline, configuredPP);
            ProcessingOptimizer opt = new ProcessingOptimizer(pp, processedOC, train).setMaxEvaluations(maxEval).setMinRelativeImprovement(Double.parseDouble(System.getProperty("dn.minImprovement", "0.003"))).setLogger(m -> log(v + " " + m));
            if (System.getProperty("dn.objective", "AOGM").equals("STM")) opt.setTrackingObjective(stmObjective(true));
            PluginParameter<ProcessingPipeline> p = opt.getPipeline();
            if (alternatives && Boolean.parseBoolean(System.getProperty("dn.calibrateAlternatives", "true"))) calibrateAlternatives(v, opt, p, processedOC, train);
            if (ilp && flags.contains("L")) calibrateLinks(v, opt, p, processedOC, train);
            if (tuned) {
                List<ParameterSpec> specs = new ArrayList<>();
                specs.add(spec(p, "Link Distance Tolerance", 0, 40, false));
                if (alternatives) {
                    specs.add(spec(p, "Alternative Cost", -5, 5, false));
                    specs.add(spec(p, "Segmenter Cost Weight", 0.01, 20, true));
                }
                long ts = System.currentTimeMillis();
                opt.optimizeLinking(specs);
                log(v + " optimized in " + (System.currentTimeMillis() - ts) / 1000 + "s: " + specs.stream().map(sp -> sp.getName() + "=" + sp.get(p)).reduce((x, y) -> x + ", " + y).orElse(""));
            }
            INSPECT_VARIANT = v;
            String train_ = evaluate(p, processedOC, train);
            String test_ = evaluate(p, processedOC, test);
            summary.put(v, test_);
            log(String.format("%s test: %s", v, test_));
            log(String.format("%s train: %s (variant total %ds)", v, train_, (System.currentTimeMillis() - t1) / 1000));
        }
        log("SUMMARY (test)");
        summary.forEach((k, s) -> log(k + ": " + s));
        for (MasterDAO<?, ?> db : dbs) {
            db.unlockConfiguration();
            db.clearCache(false, false, true);
        }
    }

    /**
     * Calibration of the link evidence on the training tracks (current segmentation): logistic regression of curated links on candidate links, see {@link bacmman.plugins.plugins.trackers.DiSTNet2D#linkCalibrationData}
     */
    static long key(int x, int y) {
        return ((long) x << 32) ^ (y & 0xffffffffL);
    }

    static Set<bacmman.data_structure.Voxel> absoluteVoxels(bacmman.data_structure.SegmentedObject o, boolean contour) {
        bacmman.data_structure.Region r = o.getRegion();
        Set<bacmman.data_structure.Voxel> vox = contour ? r.getContour() : r.getVoxels();
        if (r.isAbsoluteLandMark() || o.getParent() == null) return vox;
        bacmman.image.BoundingBox pb = o.getParent().getBounds();
        Set<bacmman.data_structure.Voxel> res = new HashSet<>();
        for (bacmman.data_structure.Voxel v : vox) res.add(new bacmman.data_structure.Voxel(v.x + pb.xMin(), v.y + pb.yMin(), v.z));
        return res;
    }

    /** curated objects matched by no candidate: are they at the border, in aggregates of touching nuclei, absorbed by a candidate (under-segmentation)? */
    static void missed(PluginParameter<ProcessingPipeline> pipeline, int oc, List<CuratedTracks.Track> tracks) {
        ProcessingOptimizer opt = new ProcessingOptimizer(pipeline, oc, tracks);
        bacmman.processing.tracking_evaluation.ObjectMatcher m = ((bacmman.plugins.plugins.optimization.AOGMObjective) opt.getTrackingObjective()).getMatcher();
        int contactDist = Integer.parseInt(System.getProperty("dn.contact", "2")), edgeDist = Integer.parseInt(System.getProperty("dn.edge", "2"));
        // per group (matched / missed): count, at the border, contacts 0 / 1 / 2 / 3+, cluster size 1 / 2 / 3-4 / 5+, overlap with candidates: none (<10%) / partial / absorbed (>=50% inside a candidate matched by another curated object)
        String[] groups = {"matched", "missed"};
        Map<String, double[]> stats = new LinkedHashMap<>();
        for (String g : groups) stats.put(g, new double[13]);
        List<Double> sizeMatched = new ArrayList<>(), sizeMissed = new ArrayList<>();
        List<Double> partialRatio = new ArrayList<>(), partialInside = new ArrayList<>(), partialOffset = new ArrayList<>(); // missed with an overlapping candidate: candidate size / curated size, fraction of the candidate inside, center distance
        int[] partialMultiGT = new int[1], partialMatchedOther = new int[1];
        Map<String, List<Double>> intensities = new TreeMap<>(); // mean intensity of the curated objects (channel of the object class) per group
        List<String> details = new ArrayList<>();
        for (bacmman.processing.optimization.CuratedSample cs : opt.candidateSamples(tracks)) {
            for (Map.Entry<Integer, List<bacmman.data_structure.SegmentedObject>> e : cs.groundTruth.entrySet()) {
                List<bacmman.data_structure.SegmentedObject> gt = e.getValue(), res = cs.result.getOrDefault(e.getKey(), Collections.emptyList());
                Map<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject> g2r = new HashMap<>();
                Map<bacmman.data_structure.SegmentedObject, Integer> rMatches = new HashMap<>();
                for (bacmman.processing.tracking_evaluation.ObjectMatcher.Match<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject> match : m.match(gt, res, bacmman.data_structure.SegmentedObject::getRegion, bacmman.data_structure.SegmentedObject::getRegion)) {
                    g2r.put(match.groundTruth, match.result);
                    rMatches.merge(match.result, 1, Integer::sum);
                }
                // label maps
                Map<Long, Integer> gtLabel = new HashMap<>(), resLabel = new HashMap<>();
                List<Set<bacmman.data_structure.Voxel>> gtVox = new ArrayList<>();
                for (int i = 0; i < gt.size(); ++i) {
                    Set<bacmman.data_structure.Voxel> vs = absoluteVoxels(gt.get(i), false);
                    gtVox.add(vs);
                    for (bacmman.data_structure.Voxel v : vs) gtLabel.put(key(v.x, v.y), i);
                }
                List<Set<bacmman.data_structure.Voxel>> resVox = new ArrayList<>();
                for (int i = 0; i < res.size(); ++i) {
                    Set<bacmman.data_structure.Voxel> vs = absoluteVoxels(res.get(i), false);
                    resVox.add(vs);
                    for (bacmman.data_structure.Voxel v : vs) resLabel.put(key(v.x, v.y), i);
                }
                // contacts between curated objects, clusters (union-find)
                int[] uf = new int[gt.size()];
                for (int i = 0; i < uf.length; ++i) uf[i] = i;
                java.util.function.IntUnaryOperator find = new java.util.function.IntUnaryOperator() {
                    public int applyAsInt(int i) { while (uf[i] != i) { uf[i] = uf[uf[i]]; i = uf[i]; } return i; }
                };
                List<Set<Integer>> contacts = new ArrayList<>();
                for (int i = 0; i < gt.size(); ++i) {
                    Set<Integer> c = new HashSet<>();
                    for (bacmman.data_structure.Voxel v : absoluteVoxels(gt.get(i), true)) for (int dx = -contactDist; dx <= contactDist; ++dx) for (int dy = -contactDist; dy <= contactDist; ++dy) {
                        Integer j = gtLabel.get(key(v.x + dx, v.y + dy));
                        if (j != null && j != i) c.add(j);
                    }
                    contacts.add(c);
                    for (int j : c) uf[find.applyAsInt(i)] = find.applyAsInt(j);
                }
                Map<Integer, Integer> clusterSize = new HashMap<>();
                for (int i = 0; i < gt.size(); ++i) clusterSize.merge(find.applyAsInt(i), 1, Integer::sum);
                for (int i = 0; i < gt.size(); ++i) {
                    bacmman.data_structure.SegmentedObject g = gt.get(i);
                    boolean miss = !g2r.containsKey(g);
                    double[] s = stats.get(miss ? "missed" : "matched");
                    s[0]++;
                    bacmman.image.BoundingBox b = g.getBounds(), pb = g.getParent().getBounds();
                    if (!g.getRegion().isAbsoluteLandMark()) b = new bacmman.image.SimpleBoundingBox(b).translate(pb);
                    int border = Math.min(Math.min(b.xMin() - pb.xMin(), pb.xMax() - b.xMax()), Math.min(b.yMin() - pb.yMin(), pb.yMax() - b.yMax()));
                    if (border <= edgeDist) s[1]++;
                    int nc = contacts.get(i).size();
                    s[2 + Math.min(nc, 3)]++;
                    int cl = clusterSize.get(find.applyAsInt(i));
                    s[6 + (cl == 1 ? 0 : cl == 2 ? 1 : cl <= 4 ? 2 : 3)]++;
                    (miss ? sizeMissed : sizeMatched).add((double) gtVox.get(i).size());
                    double intensity = bacmman.measurement.BasicMeasurements.getMeanValue(g.getRegion(), g.getParent().getRawImage(g.getStructureIdx()));
                    intensities.computeIfAbsent(miss ? "missed" : "matched", k -> new ArrayList<>()).add(intensity);
                    if (!miss) continue;
                    Map<Integer, Integer> ov = new HashMap<>();
                    for (bacmman.data_structure.Voxel v : gtVox.get(i)) {
                        Integer r = resLabel.get(key(v.x, v.y));
                        if (r != null) ov.merge(r, 1, Integer::sum);
                    }
                    int best = -1, bestOv = 0;
                    for (Map.Entry<Integer, Integer> o : ov.entrySet()) if (o.getValue() > bestOv) { best = o.getKey(); bestOv = o.getValue(); }
                    double frac = bestOv / (double) gtVox.get(i).size();
                    String state;
                    if (frac < 0.1) { s[10]++; state = "none"; }
                    else if (frac >= 0.5 && rMatches.getOrDefault(res.get(best), 0) > 0) { s[12]++; state = "absorbed"; }
                    else { s[11]++; state = "partial"; }
                    intensities.computeIfAbsent("missed " + state, k -> new ArrayList<>()).add(intensity);
                    String cand = "";
                    if (best >= 0) { // best overlapping candidate: size, fraction inside the curated object, number of curated objects it overlaps (>=10% of its pixels), center offset (candidate - curated)
                        Set<bacmman.data_structure.Voxel> rv = resVox.get(best);
                        Map<Integer, Integer> rov = new HashMap<>();
                        for (bacmman.data_structure.Voxel v : rv) { Integer j = gtLabel.get(key(v.x, v.y)); if (j != null) rov.merge(j, 1, Integer::sum); }
                        long nOv = rov.values().stream().filter(c -> c >= 0.1 * rv.size()).count();
                        double[] cg = centroid(gtVox.get(i)), cr = centroid(rv);
                        partialRatio.add(rv.size() / (double) gtVox.get(i).size());
                        partialInside.add(bestOv / (double) rv.size());
                        partialOffset.add(Math.hypot(cr[0] - cg[0], cr[1] - cg[1]));
                        if (nOv > 1) partialMultiGT[0]++;
                        if (rMatches.getOrDefault(res.get(best), 0) > 0) partialMatchedOther[0]++;
                        cand = String.format(" cand: size=%d inside=%.2f curatedOverlapped=%d offset=(%.1f,%.1f) matchedOther=%b", rv.size(), bestOv / (double) rv.size(), nOv, cr[0] - cg[0], cr[1] - cg[1], rMatches.getOrDefault(res.get(best), 0) > 0);
                    }
                    details.add(String.format("MISSED %s f=%d center=%s size=%d border=%d contacts=%d cluster=%d overlap=%.2f %s%s", g.getPositionName(), g.getFrame(), g.getRegion().getGeomCenter(false), gtVox.get(i).size(), border, nc, cl, frac, state, cand));
                }
            }
        }
        if (Boolean.parseBoolean(System.getProperty("dn.missed.details", "true"))) details.forEach(DiSTNet2DLinkingBenchmark::log);
        log(String.format("MISSED with an overlapping candidate: n=%d candidate size / curated size: median=%.2f q25=%.2f q75=%.2f; fraction of the candidate inside: median=%.2f; center distance: median=%.1f px; candidates overlapping several curated objects: %d; candidates matched by another curated object: %d",
                partialRatio.size(), median(partialRatio), quantile(partialRatio, 0.25), quantile(partialRatio, 0.75), median(partialInside), median(partialOffset), partialMultiGT[0], partialMatchedOther[0]));
        List<Double> allInt = new ArrayList<>(intensities.getOrDefault("matched", Collections.emptyList())); allInt.addAll(intensities.getOrDefault("missed", Collections.emptyList()));
        StringBuilder hist = new StringBuilder("MISSED intensity histogram of the curated objects (bins of 500):");
        Map<Integer, Integer> h = new TreeMap<>();
        for (double v : allInt) h.merge((int) (v / 500), 1, Integer::sum);
        h.forEach((b, c) -> hist.append(' ').append(b * 500).append(':').append(c));
        log(hist.toString());
        intensities.forEach((g, l) -> log(String.format("MISSED intensity %s: n=%d mean intensity of the curated objects: q10=%.1f q25=%.1f median=%.1f q75=%.1f", g, l.size(), quantile(l, 0.1), quantile(l, 0.25), median(l), quantile(l, 0.75))));
        for (String g : groups) {
            double[] s = stats.get(g);
            double n = Math.max(1, s[0]);
            log(String.format("MISSED %s: n=%.0f border(<=%dpx)=%.1f%% contacts 0/1/2/3+=%.1f/%.1f/%.1f/%.1f%% cluster 1/2/3-4/5+=%.1f/%.1f/%.1f/%.1f%%%s median size=%.0f",
                    g, s[0], edgeDist, 100 * s[1] / n, 100 * s[2] / n, 100 * s[3] / n, 100 * s[4] / n, 100 * s[5] / n, 100 * s[6] / n, 100 * s[7] / n, 100 * s[8] / n, 100 * s[9] / n,
                    g.equals("missed") ? String.format(" overlap none/partial/absorbed=%.0f/%.0f/%.0f", s[10], s[11], s[12]) : "",
                    median(g.equals("missed") ? sizeMissed : sizeMatched)));
        }
    }

    static double median(List<Double> l) {
        if (l.isEmpty()) return Double.NaN;
        List<Double> c = new ArrayList<>(l);
        Collections.sort(c);
        return c.get(c.size() / 2);
    }

    /**
     * Logs calibration statistics of link multiplicity predictions: rows (direction, p single, p multiple, p null, curated class 0/1/2): class counts, confusion of the most probable class, per class reliability (bins of predicted probability: mean prediction, observed frequency, count) and expected calibration error, log-loss, and the temperature T minimizing the log-loss of softmax(log p / T) with the log-loss after scaling
     */
    static void lmCalibration(String name, List<double[]> rows) {
        String[] cls = {"single", "multiple", "null"};
        int n = rows.size();
        if (n == 0) { log("CALIB " + name + ": no data"); return; }
        int[] count = new int[3];
        int[][] conf = new int[3][3];
        for (double[] r : rows) {
            int t = (int) r[4];
            count[t]++;
            int a = r[1] >= r[2] && r[1] >= r[3] ? 0 : (r[2] >= r[3] ? 1 : 2);
            conf[t][a]++;
        }
        log(String.format("CALIB %s: n=%d curated single/multiple/null=%d/%d/%d; most probable class (rows: curated, columns: predicted single/multiple/null): single %s multiple %s null %s",
                name, n, count[0], count[1], count[2], Arrays.toString(conf[0]), Arrays.toString(conf[1]), Arrays.toString(conf[2])));
        double[] edges = {0, 0.01, 0.05, 0.1, 0.2, 0.3, 0.4, 0.5, 0.6, 0.7, 0.8, 0.9, 0.95, 0.99, 1.0000001};
        for (int k = 0; k < 3; ++k) {
            double[] sumP = new double[edges.length - 1], sumY = new double[edges.length - 1];
            int[] cnt = new int[edges.length - 1];
            for (double[] r : rows) {
                double p = r[1 + k];
                int b = 0;
                while (b < edges.length - 2 && p >= edges[b + 1]) ++b;
                sumP[b] += p; sumY[b] += r[4] == k ? 1 : 0; cnt[b]++;
            }
            StringBuilder sb = new StringBuilder();
            double ece = 0;
            for (int b = 0; b < cnt.length; ++b) {
                if (cnt[b] == 0) continue;
                ece += Math.abs(sumP[b] - sumY[b]) / n;
                sb.append(String.format(" [%.2f-%.2f): pred=%.3f obs=%.3f n=%d", edges[b], Math.min(1, edges[b + 1]), sumP[b] / cnt[b], sumY[b] / cnt[b], cnt[b]));
            }
            log(String.format("CALIB %s %s: ECE=%.4f reliability:%s", name, cls[k], ece, sb));
        }
        java.util.function.DoubleUnaryOperator nll = T -> {
            double s = 0;
            for (double[] r : rows) {
                double[] l = new double[3];
                double max = Double.NEGATIVE_INFINITY;
                for (int k = 0; k < 3; ++k) { l[k] = Math.log(Math.max(1e-7, r[1 + k])) / T; max = Math.max(max, l[k]); }
                double z = 0;
                for (int k = 0; k < 3; ++k) z += Math.exp(l[k] - max);
                s -= l[(int) r[4]] - max - Math.log(z);
            }
            return s / rows.size();
        };
        double bestT = 1, best = nll.applyAsDouble(1);
        for (double T = 0.2; T <= 5.0001; T += 0.05) {
            double v = nll.applyAsDouble(T);
            if (v < best) { best = v; bestT = T; }
        }
        log(String.format("CALIB %s: log-loss=%.4f; temperature T=%.2f (softmax(log p / T)): log-loss=%.4f", name, nll.applyAsDouble(1), bestT, best));
        // curated single links predicted as no link: do the displacements agree with the curated link? (pointing distances, min of forward / backward)
        List<Double> dMin = new ArrayList<>(), dFw = new ArrayList<>(), dBw = new ArrayList<>();
        int notSeg = 0, tot = 0;
        for (double[] r : rows) {
            if (r[4] != 0 || !(r[3] > r[1] && r[3] > r[2])) continue;
            ++tot;
            if (r.length < 9 || Double.isNaN(r[7])) { ++notSeg; continue; }
            dFw.add(r[7]); dBw.add(r[8]); dMin.add(Math.min(r[7], r[8]));
        }
        if (tot > 0) {
            double tol = Double.parseDouble(System.getProperty("dn.lmTol", "10"));
            log(String.format("CALIB %s: curated single links predicted null: %d (partner not segmented: %d); pointing distance of the curated link min(FW,BW): median=%.1f, <=%.0f px: %d, =0: %d; FW median=%.1f BW median=%.1f", name, tot, notSeg, median(dMin), tol, dMin.stream().filter(d -> d <= tol).count(), dMin.stream().filter(d -> d == 0).count(), median(dFw), median(dBw)));
        }
    }

    static double quantile(List<Double> l, double q) {
        if (l.isEmpty()) return Double.NaN;
        List<Double> c = new ArrayList<>(l);
        Collections.sort(c);
        return c.get(Math.min(c.size() - 1, (int) (q * c.size())));
    }

    static double[] centroid(Collection<bacmman.data_structure.Voxel> vox) {
        double x = 0, y = 0;
        for (bacmman.data_structure.Voxel v : vox) { x += v.x; y += v.y; }
        return new double[]{x / Math.max(1, vox.size()), y / Math.max(1, vox.size())};
    }

    /**
     * Calibration of the link evidence on the training tracks (current segmentation, predictions from the cache): logistic regression of curated links on (pointing distance, logit single forward, logit single backward); sets the coefficients of the Calibrated Link Evidence of {@param p}
     */
    static void calibrateLinks(String v,ProcessingOptimizer opt, PluginParameter<ProcessingPipeline> p, int oc, List<CuratedTracks.Track> train) throws java.io.IOException {
        List<bacmman.processing.optimization.CuratedSample> samples = opt.candidateSamples(train);
        DiSTNet2D dn = (DiSTNet2D) ((bacmman.plugins.ProcessingPipelineWithTracking<?, ?>) p.instantiatePlugin()).getTracker();
        double maxDist = ParameterSpec.find(p, "Link Distance Tolerance").getDoubleValue(); // maximal distance of the global linking
        List<double[]> x = new ArrayList<>();
        List<Integer> y = new ArrayList<>();
        for (int i = 0; i < train.size(); ++i) for (double[] r : dn.linkCalibrationData(oc, train.get(i).parentTrack, samples.get(i).groundTruth, maxDist)) {
            x.add(Arrays.copyOf(r, r.length - 1));
            y.add((int) r[r.length - 1]);
        }
        bacmman.processing.optimization.LogisticRegression lr = bacmman.processing.optimization.LogisticRegression.fit(x, y, 1e-3);
        log(v + " link calibration (features: pointing distance, logit single FW, logit single BW): " + lr);
        if (lr == null) return;
        set(p, "Pointing Distance Coefficient", lr.weights[0]);
        set(p, "Forward Single-Link Coefficient", lr.weights[1]);
        set(p, "Backward Single-Link Coefficient", lr.weights[2]);
        set(p, "Link Intercept", lr.weights[3]);
    }

    /**
     * Pipeline of a variant (see run), without calibration / tuning
     */
    static PluginParameter<ProcessingPipeline> variantPipeline(String v, PluginParameter<ProcessingPipeline> pipeline, Object configuredPP) {
        boolean ilp = v.startsWith("ILP");
        String flags = ilp ? v.substring(3) : v.substring(1);
        PluginParameter<ProcessingPipeline> pp = ilp ? withILP(pipeline) : pipeline.duplicate();
        if (ilp) {
            if (flags.contains("A")) {
                setBool(pp, "Segmentation Alternatives", true);
                applyOverrides(pp, System.getProperty("dn.alt.set", ""));
            }
            if (flags.contains("M")) setBool(pp, "Allow Merges", true);
            if (flags.contains("S")) setBool(pp, "Use Single-Link Probability", false); // links between successive frames cost only their pointing distance
            if (flags.contains("E")) set(pp, "Edge Object Size", Integer.parseInt(System.getProperty("dn.edgeSize", "150"))); // edge rule
            if (flags.contains("L") || flags.contains("D")) setBool(pp, "Calibrated Link Evidence", true); // L: coefficients fitted on the train half (see calibrateLinks), D: default coefficients
            if (System.getProperty("dn.consistency") != null) set(pp, "Consistency Probability", Double.parseDouble(System.getProperty("dn.consistency")));
        } else if (flags.contains("0")) setPostProcessing(pp, false, null);
        return pp;
    }

    /**
     * Calibration of the split / merge hypotheses of the segmenter on the training tracks (current segmentation), see {@link bacmman.plugins.plugins.trackers.DiSTNet2D#alternativeCalibrationData}; sets the calibration parameters of {@param p}
     */
    static void calibrateAlternatives(String v, ProcessingOptimizer opt, PluginParameter<ProcessingPipeline> p, int oc, List<CuratedTracks.Track> train) throws java.io.IOException {
        List<bacmman.processing.optimization.CuratedSample> samples = opt.candidateSamples(train); // restores the segmentation
        bacmman.plugins.plugins.trackers.DiSTNet2D dn = (bacmman.plugins.plugins.trackers.DiSTNet2D) ((bacmman.plugins.ProcessingPipelineWithTracking<?, ?>) p.instantiatePlugin()).getTracker();
        List<double[]> merge = new ArrayList<>(), split = new ArrayList<>(), dsplit = new ArrayList<>();
        for (int i = 0; i < train.size(); ++i) {
            List<List<double[]>> d = dn.alternativeCalibrationData(oc, train.get(i).parentTrack, samples.get(i).groundTruth);
            merge.addAll(d.get(0));
            split.addAll(d.get(1));
            dsplit.addAll(d.get(2));
        }
        bacmman.processing.optimization.QualityCalibration cd = bacmman.processing.optimization.QualityCalibration.fit(dsplit);
        log(v + " displacement split hypotheses calibration: " + cd);
        if (cd != null && Double.isFinite(cd.q50)) {
            set(p, "Displacement Split Fraction at P=0.5", cd.q50);
            set(p, "Displacement Split Slope", cd.slope);
        }
        bacmman.processing.optimization.QualityCalibration cm = bacmman.processing.optimization.QualityCalibration.fit(merge), cs = bacmman.processing.optimization.QualityCalibration.fit(split);
        log(v + " merge hypotheses calibration: " + cm);
        log(v + " split hypotheses calibration: " + cs);
        if (cm != null && Double.isFinite(cm.q50)) {
            set(p, "Merge Interface Value at P=0.5", cm.q50);
            set(p, "Merge Slope", cm.slope);
        }
        if (cs != null && Double.isFinite(cs.q50)) {
            set(p, "Split Interface Value at P=0.5", cs.q50);
            set(p, "Split Slope", cs.slope);
        }
    }

    /**
     * Tracks with the current parameters of {@param p} (segmentation restored), then: tracking time, AOGM (CTC weights, unweighted counts), STM (SegmentationAndTrackingMetrics, unweighted), divisions (curated, result, matched with tolerance 0 and 1 frame)
     */
    /** dn.edgeContact: objects whose contact with the image edges, normalized by their Feret diameter, is at least this value are not evaluated by STM (negative: no filter) */
    static double maxIntensity() {
        return Double.parseDouble(System.getProperty("dn.maxIntensity", "-1"));
    }

    /** dn.maxIntensity (>0): with the edge filter, objects whose mean intensity (channel dn.intensityChannel, default 1) is at least this value are not evaluated by STM either (e.g. dead, hyper-fluorescent nuclei) */
    static double edgeContactThreshold() {
        return Double.parseDouble(System.getProperty("dn.edgeContact", "0.25"));
    }

    /** STM objective; with {@param edgeFilter}: objects touching the image edges over {@link #edgeContactThreshold()} of their Feret diameter excluded (ground truth and result) */
    static bacmman.plugins.plugins.optimization.SegmentationAndTrackingMetricsObjective stmObjective(boolean edgeFilter) {
        bacmman.plugins.plugins.optimization.SegmentationAndTrackingMetricsObjective o = new bacmman.plugins.plugins.optimization.SegmentationAndTrackingMetricsObjective();
        List<bacmman.plugins.plugins.post_filters.FeatureFilter> filters = new ArrayList<>();
        if (edgeFilter && edgeContactThreshold() >= 0) {
            bacmman.plugins.plugins.measurements.objectFeatures.object_feature.EdgeContact ec = new bacmman.plugins.plugins.measurements.objectFeatures.object_feature.EdgeContact().setNormalization(bacmman.plugins.plugins.measurements.objectFeatures.object_feature.EdgeContact.NORMALIZATION.FERET_DIAMETER);
            filters.add(new bacmman.plugins.plugins.post_filters.FeatureFilter(ec, edgeContactThreshold(), false, true)); // keep contact / feret < threshold
        }
        if (maxIntensity() > 0) { // e.g. dead (hyper-fluorescent) nuclei: not evaluated
            bacmman.plugins.plugins.measurements.objectFeatures.object_feature.Mean mean = new bacmman.plugins.plugins.measurements.objectFeatures.object_feature.Mean();
            mean.setIntensityChannel(Integer.parseInt(System.getProperty("dn.intensityChannel", "1"))); // channel index (the parameter tree of the objective has no experiment to resolve an object class)
            filters.add(new bacmman.plugins.plugins.post_filters.FeatureFilter(mean, maxIntensity(), false, true)); // keep mean intensity < threshold
        }
        if (!filters.isEmpty()) o.setObjectFilters(filters.toArray(new bacmman.plugins.plugins.post_filters.FeatureFilter[0]));
        return o;
    }

    /** curated object with the largest overlap with {@param r}, if it covers at least half of {@param r} */
    static bacmman.data_structure.Region mainOverlap(bacmman.data_structure.Region r, List<bacmman.data_structure.Region> others) {
        bacmman.data_structure.Region best = null;
        double bestO = 0;
        for (bacmman.data_structure.Region o : others) {
            double ov = r.getOverlapArea(o);
            if (ov > bestO) { bestO = ov; best = o; }
        }
        return bestO >= 0.5 * r.size() ? best : null;
    }

    /**
     * Merges and splits made by tracking, relative to the segmentation (before tracking): a result object containing (more than half of) several segmented objects is a merge, correct if they all belong to the same curated object (largest overlap, more than half of the object) as the result object;
     * a segmented object containing several result objects is a split, correct if the parts belong to distinct curated objects. Also counted: curated objects segmented in several pieces (over-segmentation), segmented objects containing several curated objects (under-segmentation)
     * @return correct merges, merges, over-segmented curated objects, correct splits, splits, under-segmented objects
     */
    static int[] splitMergeCorrections(List<Map<Integer, List<bacmman.data_structure.Region>>> segmented, List<bacmman.processing.optimization.CuratedSample> samples) {
        int[] res = new int[6];
        for (int i = 0; i < samples.size(); ++i) {
            bacmman.processing.optimization.CuratedSample cs = samples.get(i);
            for (Map.Entry<Integer, List<bacmman.data_structure.SegmentedObject>> e : cs.groundTruth.entrySet()) {
                List<bacmman.data_structure.Region> G = new ArrayList<>(), S = segmented.get(i).getOrDefault(e.getKey(), Collections.emptyList()), R = new ArrayList<>();
                e.getValue().forEach(o -> G.add(o.getRegion()));
                cs.result.getOrDefault(e.getKey(), Collections.emptyList()).forEach(o -> R.add(o.getRegion()));
                Map<bacmman.data_structure.Region, bacmman.data_structure.Region> sMain = new HashMap<>();
                for (bacmman.data_structure.Region s : S) sMain.put(s, mainOverlap(s, G));
                Map<bacmman.data_structure.Region, Integer> pieces = new HashMap<>();
                sMain.values().stream().filter(Objects::nonNull).forEach(g -> pieces.merge(g, 1, Integer::sum));
                res[2] += (int) pieces.values().stream().filter(n -> n > 1).count();
                for (bacmman.data_structure.Region s : S) if (G.stream().filter(g -> s.getOverlapArea(g) >= 0.5 * g.size()).count() > 1) res[5]++;
                for (bacmman.data_structure.Region r : R) { // merges
                    List<bacmman.data_structure.Region> inside = new ArrayList<>();
                    for (bacmman.data_structure.Region s : S) if (r.getOverlapArea(s) >= 0.5 * s.size()) inside.add(s);
                    if (inside.size() < 2) continue;
                    res[1]++;
                    bacmman.data_structure.Region g = mainOverlap(r, G);
                    if (g != null && inside.stream().allMatch(s -> sMain.get(s) == g)) res[0]++;
                }
                for (bacmman.data_structure.Region s : S) { // splits
                    List<bacmman.data_structure.Region> parts = new ArrayList<>();
                    for (bacmman.data_structure.Region r : R) if (s.getOverlapArea(r) >= 0.5 * r.size()) parts.add(r);
                    if (parts.size() < 2) continue;
                    res[4]++;
                    List<bacmman.data_structure.Region> mains = new ArrayList<>();
                    for (bacmman.data_structure.Region r : parts) mains.add(mainOverlap(r, G));
                    if (mains.stream().allMatch(Objects::nonNull) && new HashSet<>(mains).size() == mains.size()) res[3]++;
                }
            }
        }
        return res;
    }

    /** synthetic occlusion: a removed candidate and the curated objects before / at / after it */
    static final class Occlusion {
        final bacmman.data_structure.SegmentedObject gPrev, g, gNext;
        String position;
        Occlusion(bacmman.data_structure.SegmentedObject gPrev, bacmman.data_structure.SegmentedObject g, bacmman.data_structure.SegmentedObject gNext) { this.gPrev = gPrev; this.g = g; this.gNext = gNext; }
    }

    static final List<Occlusion> IMAGE_OCCLUSIONS = Collections.synchronizedList(new ArrayList<>());
    static String INSPECT_VARIANT = "";

    /**
     * @return curated objects selected by dn.inspect (position substring:frame:index[:n], n: number of frames along the curated track, following the first next object) present in {@param groundTruth}
     */
    static List<bacmman.data_structure.SegmentedObject> inspected(String position, Map<Integer, List<bacmman.data_structure.SegmentedObject>> groundTruth) {
        List<bacmman.data_structure.SegmentedObject> res = new ArrayList<>();
        for (String spec : System.getProperty("dn.inspect", "").split(",")) {
            String[] sp = spec.trim().split(":");
            if (sp.length < 3 || !position.contains(sp[0])) continue;
            int f = Integer.parseInt(sp[1]), idx = Integer.parseInt(sp[2]), n = sp.length > 3 ? Integer.parseInt(sp[3]) : 1;
            bacmman.data_structure.SegmentedObject g = groundTruth.getOrDefault(f, Collections.emptyList()).stream().filter(x -> x.getIdx() == idx).findAny().orElse(null);
            if (g == null) { // frame of the other half
                continue;
            }
            for (int k = 0; k < n && g != null; ++k) {
                if (!res.contains(g)) res.add(g);
                g = bacmman.data_structure.SegmentedObjectEditor.getNext(g).findFirst().orElse(null);
            }
        }
        return res;
    }

    static bacmman.data_structure.SegmentedObject mainObject(bacmman.data_structure.SegmentedObject g, List<bacmman.data_structure.SegmentedObject> objects) {
        if (objects == null) return null;
        bacmman.data_structure.SegmentedObject b = null;
        double bs = 0;
        for (bacmman.data_structure.SegmentedObject o : objects) {
            double ov = o.getRegion().getOverlapArea(g.getRegion(), null, null);
            if (ov > 0.5 * o.getRegion().size() && o.getRegion().size() > bs) { bs = o.getRegion().size(); b = o; }
        }
        return b;
    }

    /** links of the result objects of the inspected curated objects (curated identity frame-index of the linked objects when matched) */
    static void inspectResult(String v, String position, bacmman.processing.optimization.CuratedSample s) {
        List<bacmman.data_structure.SegmentedObject> ins = inspected(position, s.groundTruth);
        if (ins.isEmpty()) return;
        java.util.function.Function<bacmman.data_structure.SegmentedObject, String> id = o -> {
            for (bacmman.data_structure.SegmentedObject g : s.groundTruth.getOrDefault(o.getFrame(), Collections.emptyList())) {
                double ov = o.getRegion().getOverlapArea(g.getRegion(), null, null);
                if (ov > 0.5 * o.getRegion().size()) return g.getFrame() + "-" + g.getIdx();
            }
            return "s" + o.getFrame() + "-" + o.getIdx();
        };
        for (bacmman.data_structure.SegmentedObject g : ins) {
            bacmman.data_structure.SegmentedObject o = mainObject(g, s.result.get(g.getFrame()));
            log(String.format("INSPECT %s %s curated %d-%d (curated prev %s next %s): %s", v, position, g.getFrame(), g.getIdx(),
                    bacmman.data_structure.SegmentedObjectEditor.getPrevious(g).map(x -> x.getFrame() + "-" + x.getIdx()).collect(java.util.stream.Collectors.toList()),
                    bacmman.data_structure.SegmentedObjectEditor.getNext(g).map(x -> x.getFrame() + "-" + x.getIdx()).collect(java.util.stream.Collectors.toList()),
                    o == null ? "no result object" : "result prev " + bacmman.data_structure.SegmentedObjectEditor.getPrevious(o).map(id).collect(java.util.stream.Collectors.toList()) + " next " + bacmman.data_structure.SegmentedObjectEditor.getNext(o).map(id).collect(java.util.stream.Collectors.toList())));
        }
    }

    static final List<Object[]> NULL_LINKS = Collections.synchronizedList(new ArrayList<>()); // see DiSTNet2D#nullPredictedCuratedLinks

    /**
     * @return curated links predicted as no link (see {@link #NULL_LINKS}) of {@param tracks} whose objects are in the result: [all, linked], [displacements consistent (both pointing distances within dn.lmTol, default 10), linked], [near the edge (<= 20 px), linked], [away from the edge, linked]
     */
    static int[][] nullLinkStats(List<CuratedTracks.Track> tracks, int oc) {
        double tol = Double.parseDouble(System.getProperty("dn.lmTol", "10"));
        int[][] res = new int[4][2];
        for (CuratedTracks.Track t : tracks) {
            Map<Integer, List<bacmman.data_structure.SegmentedObject>> gt = t.sample(oc).groundTruth, result = t.result(oc);
            synchronized (NULL_LINKS) {
                for (Object[] r : NULL_LINKS) {
                    bacmman.data_structure.SegmentedObject a = (bacmman.data_structure.SegmentedObject) r[0], b = (bacmman.data_structure.SegmentedObject) r[1];
                    if (gt.get(a.getFrame()) == null || !gt.get(a.getFrame()).contains(a) || gt.get(b.getFrame()) == null || !gt.get(b.getFrame()).contains(b)) continue;
                    bacmman.data_structure.SegmentedObject ra = resultOf(a, result), rb = resultOf(b, result);
                    if (ra == null || rb == null) continue;
                    boolean linked = bacmman.data_structure.SegmentedObjectEditor.getNext(ra).anyMatch(rb::equals) || bacmman.data_structure.SegmentedObjectEditor.getPrevious(rb).anyMatch(ra::equals);
                    double dFW = (Double) r[4], dBW = (Double) r[5];
                    boolean consistent = !Double.isNaN(dFW) && !Double.isNaN(dBW) && dFW <= tol && dBW <= tol;
                    boolean edge = (Integer) r[6] <= 20;
                    int l = linked ? 1 : 0;
                    res[0][0]++; res[0][1] += l;
                    if (consistent) { res[1][0]++; res[1][1] += l; }
                    if (edge) { res[2][0]++; res[2][1] += l; } else { res[3][0]++; res[3][1] += l; }
                }
            }
        }
        return res;
    }

    /** curated objects with a single curated previous and next object at adjacent frames (whose previous / next have no other link), at more than dn.occlusionBorder pixels from the parent border, selected with a deterministic pseudo-random hash (fraction {@param fraction}, seed dn.occlusionSeed), not adjacent to another selected object */
    static List<Occlusion> selectOcclusions(String position, Map<Integer, List<bacmman.data_structure.SegmentedObject>> groundTruth, double fraction) {
        long seed = Long.parseLong(System.getProperty("dn.occlusionSeed", "1"));
        int borderMin = Integer.parseInt(System.getProperty("dn.occlusionBorder", "20"));
        List<Occlusion> occ = new ArrayList<>();
        Set<bacmman.data_structure.SegmentedObject> selected = new HashSet<>();
        List<Integer> frames = new ArrayList<>(groundTruth.keySet());
        Collections.sort(frames);
        for (int f : frames) for (bacmman.data_structure.SegmentedObject g : groundTruth.get(f)) {
            List<bacmman.data_structure.SegmentedObject> prev = bacmman.data_structure.SegmentedObjectEditor.getPrevious(g).collect(java.util.stream.Collectors.toList());
            List<bacmman.data_structure.SegmentedObject> next = bacmman.data_structure.SegmentedObjectEditor.getNext(g).collect(java.util.stream.Collectors.toList());
            if (prev.size() != 1 || next.size() != 1 || prev.get(0).getFrame() != f - 1 || next.get(0).getFrame() != f + 1 || selected.contains(prev.get(0))) continue;
            if (bacmman.data_structure.SegmentedObjectEditor.getNext(prev.get(0)).count() != 1 || bacmman.data_structure.SegmentedObjectEditor.getPrevious(next.get(0)).count() != 1) continue;
            bacmman.image.BoundingBox b = g.getBounds(), pb = g.getParent().getBounds();
            if (!g.getRegion().isAbsoluteLandMark()) b = new bacmman.image.SimpleBoundingBox(b).translate(pb);
            int border = Math.min(Math.min(b.xMin() - pb.xMin(), pb.xMax() - b.xMax()), Math.min(b.yMin() - pb.yMin(), pb.yMax() - b.yMax()));
            if (border <= borderMin) continue;
            bacmman.utils.geom.Point gc = g.getRegion().getGeomCenter(false);
            long h = mix(seed * 1000003L + position.hashCode() * 7919L + f * 104729L + (long) Math.round(gc.get(0)) * 31L + Math.round(gc.get(1)));
            if ((h >>> 11) / (double) (1L << 53) >= fraction) continue;
            selected.add(g);
            Occlusion o = new Occlusion(prev.get(0), g, next.get(0));
            o.position = position;
            occ.add(o);
        }
        return occ;
    }

    /** dn.occlusion: fraction of the eligible candidates removed before tracking (synthetic one-frame occlusions, see {@link #occluder}); 0: none */
    static double occlusionFraction() {
        return Double.parseDouble(System.getProperty("dn.occlusion", "0"));
    }

    static long mix(long h) { h ^= h >>> 33; h *= 0xff51afd7ed558ccdL; h ^= h >>> 33; h *= 0xc4ceb9fe1a85ec53L; h ^= h >>> 33; return h; }

    /**
     * Candidate transform removing a deterministic pseudo-random subset of candidates (fraction {@link #occlusionFraction}, seed dn.occlusionSeed): eligible candidates mostly cover a curated object (more than half of the curated object or of the candidate) that has a single curated previous and a single curated next object, at more than dn.occlusionBorder (20) pixels from the parent border, not at the first or last frame, and whose curated previous / next objects are not removed: one-frame gaps that the linking must bridge. The removed objects are recorded in {@param record}
     */
    static java.util.function.Consumer<CuratedTracks.Track> occluder(int oc, double fraction, Map<CuratedTracks.Track, List<Occlusion>> record) {
        long seed = Long.parseLong(System.getProperty("dn.occlusionSeed", "1"));
        int borderMin = Integer.parseInt(System.getProperty("dn.occlusionBorder", "20"));
        return t -> {
            bacmman.processing.optimization.CuratedSample cs = t.sample(oc);
            List<Occlusion> occ = new ArrayList<>();
            Set<bacmman.data_structure.SegmentedObject> removedGT = new HashSet<>(), removedCand = Collections.newSetFromMap(new IdentityHashMap<>());
            List<Integer> frames = new ArrayList<>(cs.groundTruth.keySet());
            Collections.sort(frames);
            for (int f : frames) {
                List<bacmman.data_structure.SegmentedObject> cand = cs.result.getOrDefault(f, Collections.emptyList());
                for (bacmman.data_structure.SegmentedObject g : cs.groundTruth.get(f)) {
                    List<bacmman.data_structure.SegmentedObject> prev = bacmman.data_structure.SegmentedObjectEditor.getPrevious(g).collect(java.util.stream.Collectors.toList());
                    List<bacmman.data_structure.SegmentedObject> next = bacmman.data_structure.SegmentedObjectEditor.getNext(g).collect(java.util.stream.Collectors.toList());
                    if (prev.size() != 1 || next.size() != 1) continue;
                    if (prev.get(0).getFrame() != f - 1 || next.get(0).getFrame() != f + 1) continue;
                    if (removedGT.contains(prev.get(0))) continue;
                    if (bacmman.data_structure.SegmentedObjectEditor.getNext(prev.get(0)).count() != 1 || bacmman.data_structure.SegmentedObjectEditor.getPrevious(next.get(0)).count() != 1) continue;
                    bacmman.image.BoundingBox b = g.getBounds(), pb = g.getParent().getBounds();
                    if (!g.getRegion().isAbsoluteLandMark()) b = new bacmman.image.SimpleBoundingBox(b).translate(pb);
                    int border = Math.min(Math.min(b.xMin() - pb.xMin(), pb.xMax() - b.xMax()), Math.min(b.yMin() - pb.yMin(), pb.yMax() - b.yMax()));
                    if (border <= borderMin) continue;
                    bacmman.utils.geom.Point gc = g.getRegion().getGeomCenter(false);
                    long h = mix(seed * 1000003L + t.position.hashCode() * 7919L + f * 104729L + (long) Math.round(gc.get(0)) * 31L + Math.round(gc.get(1)));
                    if ((h >>> 11) / (double) (1L << 53) >= fraction) continue;
                    bacmman.data_structure.SegmentedObject best = null;
                    double bo = 0;
                    for (bacmman.data_structure.SegmentedObject o : cand) {
                        double ov = o.getRegion().getOverlapArea(g.getRegion(), null, null);
                        if (ov > bo) { bo = ov; best = o; }
                    }
                    if (best == null || (bo < 0.5 * g.getRegion().size() && bo < 0.5 * best.getRegion().size()) || removedCand.contains(best)) continue;
                    removedCand.add(best);
                    removedGT.add(g);
                    occ.add(new Occlusion(prev.get(0), g, next.get(0)));
                }
            }
            Map<bacmman.data_structure.SegmentedObject, List<bacmman.data_structure.Region>> snap = new HashMap<>();
            for (bacmman.data_structure.SegmentedObject parent : t.parentTrack) snap.put(parent, parent.getChildren(oc).filter(o -> !removedCand.contains(o)).map(bacmman.data_structure.SegmentedObject::getRegion).collect(java.util.stream.Collectors.toList()));
            bacmman.data_structure.ProcessingSteps.restore(snap, oc);
            synchronized (record) { record.put(t, occ); }
        };
    }

    /** result object mostly overlapping (more than half of it or of the curated object) the curated object {@param g}, null if none */
    static bacmman.data_structure.SegmentedObject resultOf(bacmman.data_structure.SegmentedObject g, Map<Integer, List<bacmman.data_structure.SegmentedObject>> result) {
        bacmman.data_structure.SegmentedObject best = null;
        double bo = 0;
        for (bacmman.data_structure.SegmentedObject o : result.getOrDefault(g.getFrame(), Collections.emptyList())) {
            double ov = o.getRegion().getOverlapArea(g.getRegion(), null, null);
            if (ov > bo) { bo = ov; best = o; }
        }
        if (best == null || (bo < 0.5 * g.getRegion().size() && bo < 0.5 * best.getRegion().size())) return null;
        return best;
    }

    /** @return occlusions: total, both neighbors segmented, bridged (link from the object of the curated previous to the object of the curated next), previous object linked to another object instead, next object linked from another object instead */
    static int[] occlusionStats(Map<CuratedTracks.Track, List<Occlusion>> record, int oc) {
        int[] res = new int[6];
        record.forEach((t, occ) -> {
            Map<Integer, List<bacmman.data_structure.SegmentedObject>> result = t.result(oc);
            for (Occlusion o : occ) {
                res[0]++;
                if (resultOf(o.g, result) != null) res[5]++; // occluded object still segmented
                bacmman.data_structure.SegmentedObject rp = resultOf(o.gPrev, result), rn = resultOf(o.gNext, result);
                if (rp == null || rn == null) continue;
                res[1]++;
                List<bacmman.data_structure.SegmentedObject> nexts = bacmman.data_structure.SegmentedObjectEditor.getNext(rp).collect(java.util.stream.Collectors.toList());
                List<bacmman.data_structure.SegmentedObject> prevs = bacmman.data_structure.SegmentedObjectEditor.getPrevious(rn).collect(java.util.stream.Collectors.toList());
                if (nexts.contains(rn) || prevs.contains(rp)) res[2]++;
                else {
                    if (!nexts.isEmpty()) res[3]++;
                    if (!prevs.isEmpty()) res[4]++;
                }
            }
        });
        return res;
    }

    static String evaluate(PluginParameter<ProcessingPipeline> p, int oc, List<CuratedTracks.Track> tracks) {
        ProcessingOptimizer opt = new ProcessingOptimizer(p, oc, tracks);
        Map<CuratedTracks.Track, List<Occlusion>> occlusions = new HashMap<>();
        boolean imageOcclusion = occlusionFraction() > 0 && Boolean.getBoolean("dn.occlusionImage");
        if (occlusionFraction() > 0 && !imageOcclusion) opt.setCandidateTransform(occluder(oc, occlusionFraction(), occlusions));
        if (imageOcclusion) for (CuratedTracks.Track t : tracks) {
            Map<Integer, List<bacmman.data_structure.SegmentedObject>> gt = t.sample(oc).groundTruth;
            List<Occlusion> occ = new ArrayList<>();
            synchronized (IMAGE_OCCLUSIONS) {
                for (Occlusion o : IMAGE_OCCLUSIONS) if (t.position.equals(o.position) && gt.containsKey(o.gPrev.getFrame()) && gt.containsKey(o.gNext.getFrame()) && gt.get(o.g.getFrame()) != null && gt.get(o.g.getFrame()).contains(o.g)) occ.add(o);
            }
            occlusions.put(t, occ);
        }
        // segmentation before tracking (regions copied: tracking may modify the objects)
        List<Map<Integer, List<bacmman.data_structure.Region>>> segmented = new ArrayList<>();
        for (bacmman.processing.optimization.CuratedSample cs : opt.candidateSamples(tracks)) {
            Map<Integer, List<bacmman.data_structure.Region>> byFrame = new HashMap<>();
            cs.result.forEach((f, l) -> byFrame.put(f, l.stream().map(o -> o.getRegion().duplicate()).collect(java.util.stream.Collectors.toList())));
            segmented.add(byFrame);
        }
        opt.evaluateTracking(tracks); // segmentation (from the cache) + tracking, not timed
        long t0 = System.currentTimeMillis();
        ObjectiveScore aogm = opt.evaluateTracking(tracks);
        long time = System.currentTimeMillis() - t0;
        List<bacmman.processing.optimization.CuratedSample> samples = new ArrayList<>();
        for (CuratedTracks.Track t : tracks) samples.add(t.sample(oc));
        ObjectiveScore stm = stmObjective(false).evaluate(samples);
        ObjectiveScore stmEdge = edgeContactThreshold() >= 0 ? stmObjective(true).evaluate(samples) : null;
        bacmman.processing.tracking_evaluation.ObjectMatcher m = ((bacmman.plugins.plugins.optimization.AOGMObjective) opt.getTrackingObjective()).getMatcher();
        int[] div = new int[5];
        // divisions: a curated object also matches a result object mostly inside it (dn.divOverlap, fraction of the result object; ≤0: AOGM rule only): mothers and daughters around a division are small and tighter contours than the curated ones fail the 0.5 rule
        double divOverlap = Double.parseDouble(System.getProperty("dn.divOverlap", "0.5"));
        bacmman.processing.tracking_evaluation.ObjectMatcher mDiv = divOverlap > 0 && bacmman.processing.tracking_evaluation.ObjectMatcher.MODE.OVERLAP.equals(m.getMode()) ? m.withMinResultOverlapProportion(divOverlap) : m;
        for (int tol = 0; tol <= 1; ++tol) {
            bacmman.processing.tracking_evaluation.TrackGraphComparison comp = new bacmman.processing.tracking_evaluation.TrackGraphComparison(mDiv).setDivisionTolerance(tol);
            for (bacmman.processing.optimization.CuratedSample s : samples) {
                bacmman.processing.tracking_evaluation.TrackGraphComparison.Result<bacmman.data_structure.SegmentedObject, bacmman.data_structure.SegmentedObject> r = comp.compare(s.groundTruthView(true), s.resultView(true));
                if (tol == 0) {
                    div[0] += r.getGroundTruthDivisions();
                    div[1] += r.getResultDivisions();
                }
                div[2 + tol] += r.getMatchedDivisions();
            }
        }
        int[] sm = splitMergeCorrections(segmented, samples);
        if (System.getProperty("dn.inspect") != null) for (int i = 0; i < tracks.size(); ++i) inspectResult(INSPECT_VARIANT, tracks.get(i).position, samples.get(i));
        String occ = "";
        if (!NULL_LINKS.isEmpty()) {
            int[][] ns = nullLinkStats(tracks, oc);
            occ += String.format(" | curated links predicted as no link: linked %d/%d (displacements consistent: %d/%d, near the edge: %d/%d, away from the edge: %d/%d)", ns[0][1], ns[0][0], ns[1][1], ns[1][0], ns[2][1], ns[2][0], ns[3][1], ns[3][0]);
        }
        if (occlusionFraction() > 0) {
            int[] os = occlusionStats(occlusions, oc);
            occ += String.format(" | occlusions: %d (still segmented: %d), neighbors segmented: %d, bridged: %d, previous linked elsewhere: %d, next linked from elsewhere: %d", os[0], os[5], os[1], os[2], os[3], os[4]);
        }
        return occ.isEmpty() ? String.format("tracking time %.1fs | AOGM: %s | STM: %s |%s merges by tracking: %d correct / %d (over-segmented curated nuclei: %d) splits by tracking: %d correct / %d (under-segmented objects: %d) | divisions: curated %d, result %d, matched %d (±1 frame: %d)",time / 1000., aogm, stm, stmEdge == null ? "" : String.format(" STM edge contact < %s feret%s: %s |", edgeContactThreshold(), maxIntensity() > 0 ? ", mean intensity < " + maxIntensity() : "", stmEdge), sm[0], sm[1], sm[2], sm[3], sm[4], sm[5], div[0], div[1], div[2], div[3])
            : String.format("tracking time %.1fs | AOGM: %s | STM: %s |%s merges by tracking: %d correct / %d (over-segmented curated nuclei: %d) splits by tracking: %d correct / %d (under-segmented objects: %d) | divisions: curated %d, result %d, matched %d (±1 frame: %d)%s",time / 1000., aogm, stm, stmEdge == null ? "" : String.format(" STM edge contact < %s feret%s: %s |", edgeContactThreshold(), maxIntensity() > 0 ? ", mean intensity < " + maxIntensity() : "", stmEdge), sm[0], sm[1], sm[2], sm[3], sm[4], sm[5], div[0], div[1], div[2], div[3], occ);
    }
}
