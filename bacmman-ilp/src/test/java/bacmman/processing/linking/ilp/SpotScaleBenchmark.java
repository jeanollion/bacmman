package bacmman.processing.linking.ilp;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.parameters.*;
import bacmman.core.Core;
import bacmman.data_structure.MasterDAOFactory;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.plugins.OptimizationProblem;
import bacmman.plugins.ProcessingPipeline;
import bacmman.plugins.SegmentationProblem;
import bacmman.plugins.Segmenter;
import bacmman.plugins.plugins.segmenters.SpotSegmenter;
import bacmman.plugins.plugins.segmenters.SpotSegmenterRS;
import bacmman.processing.optimization.*;
import org.junit.Assume;
import org.junit.Test;

import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Spot detection of SpotSegmenter (Laplacian / Gaussian) and SpotSegmenterRS (radial symmetry / Gaussian) at single scales and in scale space, each tuned with the parameter optimization framework (segmentation stage, as an optimization run from the GUI: default settings of the optimization hints of the segmenter, default search and automatic budget, automatic score tolerance) on half of the curated tracks (stable split), evaluated on the other half.
 * The same scales are used for both maps of a segmenter (SpotSegmenter: Scale and Smooth Scale; SpotSegmenterRS: Radial Symmetry Radii and Smooth Scale). Each run starts from the default segmenter (intensity normalized by the background standard deviation), so that the comparison does not depend on the configuration of the dataset.
 * Run with -Dspot.datasets=DIR1,DIR2 [-Dspot.selection.DIRNAME=curated_bacteria (* or absent: whole dataset)] [-Dspot.excludeFrames.DIRNAME=0] [-Dspot.maxEvaluations=0 (automatic)] [-Dspot.segmenters=SpotSegmenter,SpotSegmenterRS] [-Dspot.scales=1;1.5;2;1-3;1-4 (min-max by 0.5)]
 * Output: lines starting with "SSB"
 */
public class SpotScaleBenchmark {

    static void log(String s) {
        System.out.println("SSB " + s);
    }

    /** @return min, max, step of a scale setting: "1.5" or "1-3" (step 0.5) */
    static double[] parseScale(String s) {
        if (s.contains("-")) {
            String[] mm = s.split("-");
            return new double[]{Double.parseDouble(mm[0]), Double.parseDouble(mm[1]), 0.5};
        }
        double v = Double.parseDouble(s);
        return new double[]{v, v, 0.5};
    }

    static void setRange(Parameter segmenter, String name, double[] scale) {
        Parameter p = ProcessingOptimizationBenchmark.findByName(segmenter, name);
        if (!(p instanceof ArrayNumberRangeParameter)) throw new IllegalArgumentException("Range parameter not found: " + name);
        ArrayNumberRangeParameter r = (ArrayNumberRangeParameter) p;
        r.getMax().setValue(scale[1]);
        r.getMin().setValue(scale[0]);
        r.getStep().setValue(scale[2]);
    }

    /** pipeline of the dataset with a default segmenter {@param segmenterName} at scales {@param scale}; post-filters removed (every segmented spot is evaluated) */
    static PluginParameter<ProcessingPipeline> pipeline(PluginParameter<ProcessingPipeline> configured, String segmenterName, double[] scale) {
        PluginParameter<ProcessingPipeline> pp = configured.duplicate();
        ProcessingOptimizationBenchmark.useDistanceTracker(pp); // segmentation algorithm of the pipeline (SegmentThenTrack)
        PostFilterSequence pfs = (PostFilterSequence) ProcessingOptimizationBenchmark.findByName(pp, "Post-Filters");
        if (pfs != null) pfs.removeAll();
        PluginParameter<Segmenter> seg = (PluginParameter<Segmenter>) ProcessingOptimizationBenchmark.findByName(pp, "Segmentation algorithm");
        if ("SpotSegmenter".equals(segmenterName)) {
            SpotSegmenter s = new SpotSegmenter();
            seg.setPlugin(s);
            ProcessingOptimizationBenchmark.findChoice(seg, "Intensity normalization").setSelectedItem(SpotSegmenter.NORMALIZATION_MODE.PER_CELL_CENTER_SCALE.name()); // background standard deviation units, as SpotSegmenterRS (GLOBAL)
            setRange(seg, "Scale", scale);
            setRange(seg, "Smooth Scale", scale);
        } else {
            seg.setPlugin(new SpotSegmenterRS()); // scale space (Radii Combination: SCALE_SPACE), constant thresholds
            setRange(seg, "Radial Symmetry Radii", scale);
            setRange(seg, "Smooth Scale", scale);
        }
        return pp;
    }

    @Test
    public void run() throws Exception {
        String datasets = System.getProperty("spot.datasets");
        Assume.assumeTrue(datasets != null);
        Core.getCore();
        List<String> segmenters = Arrays.asList(System.getProperty("spot.segmenters", "SpotSegmenter,SpotSegmenterRS").split(","));
        List<String> scales = Arrays.asList(System.getProperty("spot.scales", "1;1.5;2;1-3;1-4").split(";"));
        for (String dir : datasets.split(",")) {
            MasterDAO<?, ?> db = MasterDAOFactory.getDAO(Paths.get(dir));
            db.setConfigurationReadOnly(true);
            try {
                Experiment xp = db.getExperiment();
                String name = Paths.get(dir).getFileName().toString(); // dataset directory name: key of the per-dataset options
                int oc = xp.getStructureIdx("Spots");
                PluginParameter<ProcessingPipeline> configured = xp.getStructure(oc).getProcessingPipelineParameter();
                String selName = System.getProperty("spot.selection." + name, "*");
                ProcessingPipeline.PARENT_TRACK_MODE trackMode = ProcessingPipeline.parentTrackMode(pipeline(configured, segmenters.get(0), parseScale(scales.get(0))).instantiatePlugin());
                CuratedTracks curated = "*".equals(selName) ? CuratedTracks.fromPositions(db, oc, Arrays.asList(xp.getPositionsAsString()))
                        : CuratedTracks.fromSelection(db, oc, db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals(selName)).findAny().orElseThrow(() -> new IllegalArgumentException("selection not found: " + selName)), trackMode);
                String excl = System.getProperty("spot.excludeFrames." + name, "");
                if (!excl.isEmpty()) {
                    Set<Integer> excluded = Arrays.stream(excl.split(",")).map(f -> Integer.parseInt(f.trim())).collect(Collectors.toSet());
                    curated.excludeFrames(excluded::contains);
                }
                List<List<CuratedTracks.Track>> split = curated.stableSplit();
                List<CuratedTracks.Track> train = split.get(0), test = split.get(1);
                int trainObjects = train.stream().mapToInt(CuratedTracks.Track::groundTruthObjects).sum(), testObjects = test.stream().mapToInt(CuratedTracks.Track::groundTruthObjects).sum();
                log(String.format("%s curated (%s, excluded frames: %s): train %d tracks / %d spots, test %d tracks / %d spots", name, selName, excl, train.size(), trainObjects, test.size(), testObjects));
                for (String segmenterName : segmenters) {
                    for (String scaleS : scales) {
                        long t0 = System.currentTimeMillis();
                        String id = name + " " + segmenterName + " s=" + scaleS;
                        try {
                            PluginParameter<ProcessingPipeline> pp = pipeline(configured, segmenterName, parseScale(scaleS));
                            ProcessingOptimizer opt = new ProcessingOptimizer(pp, oc, train);
                            PluginParameter<ProcessingPipeline> optPP = opt.getPipeline();
                            // as OptimizationJob: default settings (optimization hints of the segmenter), default problem, search, budget and score tolerance
                            OptimizationSettings settings = new OptimizationSettings();
                            List<ParameterSpec> specs = OptimizationSettings.specs(settings.resolve(optPP), OptimizationHint.STAGE.SEGMENTATION);
                            OptimizationProblem problem = settings.getProblem(optPP, OptimizationHint.STAGE.SEGMENTATION);
                            if (problem instanceof SegmentationProblem) opt.setSegmentationObjective(((SegmentationProblem) problem).getObjective());
                            opt.setParameterSearch(OptimizationSettings.defaultSearch());
                            opt.setMaxEvaluations(Integer.getInteger("spot.maxEvaluations", OptimizationSettings.DEFAULT_MAX_EVALUATIONS)); // 0: automatic budget
                            opt.setScoreTolerance(opt.getSegmentationObjective().scoreResolution(trainObjects));
                            List<ParameterSpec> tuned = specs.stream().filter(ParameterSpec::isOptimized).collect(Collectors.toList());
                            log(id + " tuned: " + tuned.stream().map(sp -> String.join(">", sp.getPath())).collect(Collectors.joining(", ")));
                            ObjectiveScore testInitial = opt.evaluateSegmentation(test);
                            List<CompassSearch.Evaluation> h = opt.optimizeSegmentation(specs);
                            double trainBest = h.stream().mapToDouble(e -> e.score).min().orElse(Double.NaN);
                            ObjectiveScore testOpt = opt.evaluateSegmentation(test);
                            String values = tuned.stream().map(sp -> sp.getPath().get(sp.getPath().size() - 1) + "=" + OptimizationRun.describeValue(OptimizationRun.getValue(sp.get(opt.getPipeline())))).collect(Collectors.joining("; "));
                            log(String.format("%s RESULT evaluations=%d trainBest=%.4f testInitial=%s testOptimized=%s values={%s} time=%ds", id, h.size(), trainBest, testInitial, testOpt, values, (System.currentTimeMillis() - t0) / 1000));
                        } catch (Throwable t) {
                            log(id + " FAILED " + t);
                            t.printStackTrace(System.out);
                        }
                    }
                }
            } finally {
                db.clearCache(true, true, true);
            }
        }
    }
}
