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
import bacmman.processing.optimization.*;
import org.junit.Assume;
import org.junit.Test;

import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Spot detection of SpotSegmenter presets (LAP: Laplacian / Gaussian, propagation; RS: radial symmetry / Gaussian, gaussian fit) at single scales and in scale space, each tuned with the parameter optimization framework (segmentation stage, as an optimization run from the GUI: default settings of the optimization hints of the segmenter, default search and automatic budget, automatic score tolerance) on half of the curated tracks (stable split), evaluated on the other half.
 * The same scales are used for both maps (second map and Smooth Scale). Each run starts from the default segmenter (intensity normalized by the background standard deviation), so that the comparison does not depend on the configuration of the dataset.
 * Run with -Dspot.datasets=DIR1,DIR2 [-Dspot.selection.DIRNAME=curated_bacteria (* or absent: whole dataset)] [-Dspot.excludeFrames.DIRNAME=0] [-Dspot.maxEvaluations=0 (automatic)] [-Dspot.scaleNorm=NOISE [-Dspot.noiseEstimate=MEASURED|PARAMETRIC]] [-Dspot.normalization=CENTER_SCALE_WINDOW [-Dspot.slidingWindow=N (0: whole lineage)]] [-Dspot.matching=overlap (default: center distance of the objective)] [-Dspot.segmenters=LAP,RS] [-Dspot.scales=1;1.5;2;1-3;1-4 (min-max by 0.5)]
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

    /** values of a scale setting: min to max by step */
    static double[] values(double[] scale) {
        int n = (int) Math.round((scale[1] - scale[0]) / scale[2]) + 1;
        double[] res = new double[n];
        for (int i = 0; i < n; ++i) res[i] = scale[0] + i * scale[2];
        return res;
    }

    /**
     * pipeline of the dataset with a default unified SpotSegmenter at scales {@param scale} (same scales for both maps), intensity normalized per cell (center and scale); post-filters removed (every segmented spot is evaluated)
     * @param preset LAP: Laplacian, propagation contours (former SpotSegmenter); RS: radial symmetry in scale space, gaussian fit, seeds on the Gaussian, quality I x M (defaults of the former SpotSegmenterRS); MAP-CONTOUR (LAP-PROP, LAP-FIT, RS-PROP, RS-FIT, LAP-PEAK: propagation until half of the peak; suffix -G: seeds and propagation on the Gaussian): seeds on the second map, quality sqrt(G x M)
     * @param localMax label of the local maxima (only CONE since the fixed radius option was removed)
     */
    static PluginParameter<ProcessingPipeline> pipeline(PluginParameter<ProcessingPipeline> configured, String preset, double[] scale, String localMax) {
        return pipeline(configured, preset, scale, scale, localMax);
    }

    /** scale setting: "S" (same scales for both maps) or "M@G": scales of the second map @ scales of the Gaussian (e.g. 2.5@1.5, 1-3@2) */
    static double[][] parseScales(String s) {
        if (s.contains("@")) {
            String[] mg = s.split("@");
            return new double[][]{parseScale(mg[0]), parseScale(mg[1])};
        }
        double[] sc = parseScale(s);
        return new double[][]{sc, sc};
    }

    static PluginParameter<ProcessingPipeline> pipeline(PluginParameter<ProcessingPipeline> configured, String preset, double[] scale, double[] gaussScale, String localMax) {
        PluginParameter<ProcessingPipeline> pp = configured.duplicate();
        ProcessingOptimizationBenchmark.useDistanceTracker(pp); // segmentation algorithm of the pipeline (SegmentThenTrack)
        PostFilterSequence pfs = (PostFilterSequence) ProcessingOptimizationBenchmark.findByName(pp, "Post-Filters");
        if (pfs != null) pfs.removeAll();
        PluginParameter<Segmenter> seg = (PluginParameter<Segmenter>) ProcessingOptimizationBenchmark.findByName(pp, "Segmentation algorithm");
        SpotSegmenter s = new SpotSegmenter().setNormalization(SpotSegmenter.NORMALIZATION.valueOf(System.getProperty("spot.normalization", "CENTER_SCALE")));
        if (System.getProperty("spot.slidingWindow") != null) s.setSlidingWindow(Integer.parseInt(System.getProperty("spot.slidingWindow"))); // CENTER_SCALE_WINDOW: N previous and next cells of the lineage (0: whole lineage)
        if ("RS".equals(preset) || "SpotSegmenterRS".equals(preset)) s.setSecondMap(SpotSegmenter.SECOND_MAP.RADIAL_SYMMETRY).setContour(SpotSegmenter.CONTOUR.GAUSSIAN_FIT).setSeedMap(SpotSegmenter.SEED_MAP.GAUSSIAN).setQuality(SpotSegmenter.QUALITY.IM);
        else if (preset.contains("-")) { // MAP-CONTOUR (LAP or RS, PROP or FIT): seeds on the second map, quality sqrt(G x M): only the second map and the contours differ
            String[] mc = preset.split("-");
            s.setSecondMap("RS".equals(mc[0]) ? SpotSegmenter.SECOND_MAP.RADIAL_SYMMETRY : SpotSegmenter.SECOND_MAP.LAPLACIAN).setContour("FIT".equals(mc[1]) ? SpotSegmenter.CONTOUR.GAUSSIAN_FIT : SpotSegmenter.CONTOUR.PROPAGATION).setSeedMap(SpotSegmenter.SEED_MAP.SECOND_MAP).setQuality(SpotSegmenter.QUALITY.sqGM);
            if ("PEAK".equals(mc[1])) s.setPropagationFraction(0.5); // propagation until a fraction of the peak
            if (mc.length > 2) s.setSeedMap(SpotSegmenter.SEED_MAP.GAUSSIAN); // e.g. LAP-PEAK-G: seeds and propagation on the Gaussian
        }
        s.setScale(values(scale)).setGaussianScale(values(gaussScale));
        if ("NOISE".equals(System.getProperty("spot.scaleNorm"))) { // thresholds are signal-to-noise ratios: initial values (center of the automatic range [v/4, 4v])
            s.setScaleNormalization(SpotSegmenter.SCALE_NORMALIZATION.NOISE).setThresholdSeeds(4).setGaussianThld(4).setRadialSymmetryThld(4);
            if (!preset.contains("PEAK")) s.setThresholdPropagation(4 * 1.63 / 2.15); // also selects the THRESHOLD propagation limit
            if ("MEASURED".equals(System.getProperty("spot.noiseEstimate"))) s.setPredictNoise(false); // noise of the maps measured and pooled over the cells instead of predicted from the correlation of the noise
            if ("PARAMETRIC".equals(System.getProperty("spot.noiseEstimate"))) s.setEmpiricalNoiseCorrelation(false); // predicted with the 2-parameter noise model instead of the measured correlation
        }
        seg.setPlugin(s);
        return pp;
    }

    @Test
    public void run() throws Exception {
        String datasets = System.getProperty("spot.datasets");
        Assume.assumeTrue(datasets != null);
        Core.getCore();
        List<String> segmenters = Arrays.asList(System.getProperty("spot.segmenters", "LAP,RS").split(","));
        List<String> localMaxima = Arrays.asList(System.getProperty("spot.localMax", "CONE").split(","));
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
                ProcessingPipeline.PARENT_TRACK_MODE trackMode = ProcessingPipeline.parentTrackMode(pipeline(configured, segmenters.get(0), parseScales(scales.get(0))[0], parseScales(scales.get(0))[1], localMaxima.get(0)).instantiatePlugin());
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
                    for (String lmName : localMaxima) {
                    for (String scaleS : scales) {
                        long t0 = System.currentTimeMillis();
                        String id = name + " " + segmenterName + " " + lmName + " s=" + scaleS;
                        try {
                            PluginParameter<ProcessingPipeline> pp = pipeline(configured, segmenterName, parseScales(scaleS)[0], parseScales(scaleS)[1], lmName);
                            ProcessingOptimizer opt = new ProcessingOptimizer(pp, oc, train);
                            PluginParameter<ProcessingPipeline> optPP = opt.getPipeline();
                            // as OptimizationJob: default settings (optimization hints of the segmenter), default problem, search, budget and score tolerance
                            OptimizationSettings settings = new OptimizationSettings();
                            List<ParameterSpec> specs = OptimizationSettings.specs(settings.resolve(optPP), OptimizationHint.STAGE.SEGMENTATION);
                            OptimizationProblem problem = settings.getProblem(optPP, OptimizationHint.STAGE.SEGMENTATION);
                            if (problem instanceof SegmentationProblem) opt.setSegmentationObjective(((SegmentationProblem) problem).getObjective());
                            if ("overlap".equals(System.getProperty("spot.matching")) && opt.getSegmentationObjective() instanceof bacmman.plugins.plugins.optimization.SpotDetectionObjective) ((bacmman.plugins.plugins.optimization.SpotDetectionObjective) opt.getSegmentationObjective()).setOverlapMatching(0.5); // pairs: overlap of at least half of the smaller spot
                            opt.setParameterSearch(OptimizationSettings.defaultSearch());
                            opt.setMaxEvaluations(Integer.getInteger("spot.maxEvaluations", OptimizationSettings.DEFAULT_MAX_EVALUATIONS)); // 0: automatic budget
                            opt.setScoreTolerance(opt.getSegmentationObjective().scoreResolution(trainObjects));
                            List<ParameterSpec> tuned = specs.stream().filter(ParameterSpec::isOptimized).collect(Collectors.toList());
                            log(id + " tuned: " + tuned.stream().map(sp -> String.join(">", sp.getPath())).collect(Collectors.joining(", ")));
                            long ti = System.currentTimeMillis();
                            ObjectiveScore testInitial = opt.evaluateSegmentation(test);
                            log(String.format("%s default parameters: test evaluation in %.1fs", id, (System.currentTimeMillis() - ti) / 1000.));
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
                }
            } finally {
                db.clearCache(true, true, true);
            }
        }
    }
}
