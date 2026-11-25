package bacmman.processing.optimization;

import bacmman.configuration.experiment.ProcessingChain;
import bacmman.data_structure.ProcessingSteps;
import bacmman.plugins.PluginFactory;
import bacmman.plugins.ProcessingPipeline;
import bacmman.plugins.plugins.optimization.CellSegmentationProblem;
import bacmman.plugins.plugins.optimization.RandomParameterSearch;
import bacmman.plugins.plugins.processing_pipeline.SegmentOnly;
import bacmman.plugins.plugins.processing_pipeline.SegmentThenTrack;
import bacmman.plugins.plugins.segmenters.SpotSegmenter;
import bacmman.plugins.plugins.segmenters.WatershedSegmenter;
import bacmman.plugins.plugins.trackers.LAPTracker;
import bacmman.plugins.plugins.trackers.DistanceTracker;
import bacmman.plugins.plugins.processing_pipeline.SegmentAndTrack;
import org.json.simple.JSONObject;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

public class OptimizationSettingsTest {
    static final List<String> SEG = Arrays.asList("Segmentation algorithm");

    @BeforeClass
    public static void init() {
        PluginFactory.findPlugins("bacmman.plugins.plugins");
    }

    static ProcessingChain watershedChain() {
        ProcessingChain pc = new ProcessingChain("Processing Pipeline");
        pc.setPlugin(new SegmentOnly(new WatershedSegmenter()));
        return pc;
    }

    static OptimizationHints.Entry find(List<OptimizationHints.Entry> entries, String... pathEnd) {
        List<String> end = Arrays.asList(pathEnd);
        return entries.stream().filter(e -> {
            List<String> p = e.spec.getPath();
            return p.size() >= end.size() && p.subList(p.size() - end.size(), p.size()).equals(end);
        }).findFirst().orElse(null);
    }

    @Test
    public void hintsOfNestedPlugins() {
        ProcessingChain pc = watershedChain();
        List<OptimizationHints.Entry> hints = OptimizationHints.collect(pc);
        OptimizationHints.Entry radius = find(hints, "Local Extrema Radius", "ScaleXY (pix)");
        assertNotNull("hint of the segmenter: " + hints, radius);
        assertEquals(Arrays.asList("Segmentation algorithm", "Local Extrema Radius", "ScaleXY (pix)"), radius.spec.getPath());
        assertEquals(OptimizationHint.STAGE.SEGMENTATION, radius.stage);
        assertEquals("WatershedSegmenter", radius.pluginName);
        TunableParameter t = radius.spec.tunable(pc);
        assertEquals(1, t.min, 1e-9);
        assertEquals(5, t.max, 1e-9);
        // nested thresholder (default foreground method: region intensity, Otsu): proposed, not selected by default
        OptimizationHints.Entry method = find(hints, "Threshold for foreground selection", "Method");
        assertNotNull("hint of the thresholder: " + hints, method);
        assertEquals(Arrays.asList("Segmentation algorithm", "Foreground Selection Method", "Threshold for foreground selection", "Method"), method.spec.getPath());
        // element of a filter sequence (no name): identified by its index
        OptimizationHints.Entry scale = find(hints, "Watershed Map", "#0", "Feature", "Scale", "ScaleXY (pix)");
        assertNotNull("hint of a pre-filter of a sequence: " + hints, scale);
        assertTrue(scale.spec.isActive(pc));
        assertEquals(2, scale.spec.resolve(pc).getDoubleValue(), 1e-9);
        assertFalse(method.spec.isOptimized());
        // merge threshold is inactive (merge disabled): not resolved
        assertNull(find(hints, "Merge Threshold"));
        assertTrue(radius.spec.isActive(pc));
    }

    @Test
    public void derivedHint() {
        ProcessingChain pc = new ProcessingChain("Processing Pipeline");
        pc.setPlugin(new SegmentOnly(new SpotSegmenter()));
        List<OptimizationHints.Entry> hints = OptimizationHints.collect(pc);
        OptimizationHints.Entry prop = find(hints, "Propagation Threshold");
        assertNotNull(prop);
        assertTrue(prop.spec.isDerived());
        assertFalse(prop.spec.isOptimized());
        OptimizationHints.Entry lap = find(hints, "Seed Laplacian Threshold");
        assertTrue(lap.spec.isOptimized());
        assertNull("unbounded parameter without hint range: automatic range", lap.spec.min);
    }

    @Test
    public void settingsOverrideAndResolve() {
        ProcessingChain pc = watershedChain();
        OptimizationSettings s = pc.getOptimizationSettings();
        List<String> radius = Arrays.asList("Segmentation algorithm", "Local Extrema Radius", "ScaleXY (pix)");
        List<String> method = Arrays.asList("Segmentation algorithm", "Foreground Selection Method", "Threshold for foreground selection", "Method"); // conditional parameters have the name of their action
        List<String> noHint = Arrays.asList("Segmentation algorithm", "Hessian Scale", "ScaleXY (pix)"); // inactive (hessian disabled)
        s.setRange(pc, radius, 1.5, 3, true);
        s.setSelected(pc, method, true);
        s.getOrCreateEntry(pc, noHint).selected = true;
        assertEquals("WatershedSegmenter", s.getEntry(radius).pluginName);
        List<OptimizationSettings.Resolved> res = s.resolve(pc);
        ParameterSpec r = res.stream().filter(x -> x.spec.getPath().equals(radius)).findFirst().get().spec;
        assertEquals(1.5, r.min, 1e-9);
        assertEquals(3, r.max, 1e-9);
        assertTrue(r.log);
        assertTrue(res.stream().filter(x -> x.spec.getPath().equals(method)).findFirst().get().spec.isOptimized());
        List<ParameterSpec> seg = OptimizationSettings.specs(res, OptimizationHint.STAGE.SEGMENTATION);
        assertTrue(seg.stream().anyMatch(x -> x.getPath().equals(method)));
        assertTrue(OptimizationSettings.specs(res, OptimizationHint.STAGE.TRACKING).isEmpty());
        // inactive entry is stale, and pruned
        assertEquals(1, s.staleEntries(pc).size());
        assertEquals(1, s.prune(pc));
        // plugin change: entries of the previous segmenter are stale
        ProcessingChain spot = new ProcessingChain("Processing Pipeline");
        spot.setPlugin(new SegmentOnly(new SpotSegmenter()));
        assertEquals("entries of the watershed segmenter are stale for another segmenter", 2, s.staleEntries(spot).size());
        assertEquals(0, s.staleEntries(pc).size());
    }

    @Test
    public void jsonOnlyWhenNotEmpty() {
        ProcessingChain pc = watershedChain();
        assertFalse(((JSONObject) pc.toJSONEntry()).containsKey(OptimizationSettings.JSON_KEY));
        OptimizationSettings s = pc.getOptimizationSettings();
        s.setProblem(OptimizationHint.STAGE.SEGMENTATION, new CellSegmentationProblem()).setSearch(OptimizationHint.STAGE.SEGMENTATION, new RandomParameterSearch()).setMaxEvaluations(OptimizationHint.STAGE.TRACKING, 30);
        s.setRange(pc, Arrays.asList("Segmentation algorithm", "Local Extrema Radius", "ScaleXY (pix)"), 1.5, 3, null);
        s.setOptimizationParameters(Arrays.asList("Segmentation algorithm"), new bacmman.configuration.parameters.Parameter[]{new bacmman.configuration.parameters.BoundedNumberParameter("Test", 2, 0.5, 0, 1)});
        JSONObject json = (JSONObject) pc.toJSONEntry();
        assertTrue(json.containsKey(OptimizationSettings.JSON_KEY));
        ProcessingChain pc2 = new ProcessingChain("Processing Pipeline");
        pc2.initFromJSONEntry(json);
        assertTrue(pc2.getOptimizationSettings().sameContent(s));
        assertTrue(pc2.getOptimizationSettings().getProblem(OptimizationHint.STAGE.SEGMENTATION) instanceof CellSegmentationProblem);
        assertNull("stages have separate settings", pc2.getOptimizationSettings().getProblem(OptimizationHint.STAGE.TRACKING));
        assertTrue(pc2.getOptimizationSettings().getSearch(OptimizationHint.STAGE.SEGMENTATION) instanceof RandomParameterSearch);
        assertNull(pc2.getOptimizationSettings().getSearch(OptimizationHint.STAGE.TRACKING));
        assertEquals(Integer.valueOf(30), pc2.getOptimizationSettings().getMaxEvaluations(OptimizationHint.STAGE.TRACKING));
        assertNull(pc2.getOptimizationSettings().getMaxEvaluations(OptimizationHint.STAGE.SEGMENTATION));
        bacmman.configuration.parameters.BoundedNumberParameter target = new bacmman.configuration.parameters.BoundedNumberParameter("Test", 2, 0.1, 0, 1);
        assertTrue(pc2.getOptimizationSettings().initOptimizationParameters(Arrays.asList("Segmentation algorithm"), new bacmman.configuration.parameters.Parameter[]{target}));
        assertEquals(0.5, target.getDoubleValue(), 1e-9);
        // copied with the processing chain (e.g. configuration library), cleared when the source has no settings
        ProcessingChain pc3 = watershedChain();
        pc3.setContentFrom(pc2);
        assertTrue(pc3.getOptimizationSettings().sameContent(s));
        assertTrue(pc3.sameContent(pc2));
        pc3.setContentFrom(watershedChain());
        assertTrue(pc3.getOptimizationSettings().isEmpty());
        // JSON without key clears settings
        pc2.initFromJSONEntry(watershedChain().toJSONEntry());
        assertTrue(pc2.getOptimizationSettings().isEmpty());
    }

    @Test
    public void defaultProblems() {
        ProcessingChain spots = new ProcessingChain("Processing Pipeline");
        spots.setPlugin(new SegmentThenTrack(new bacmman.plugins.plugins.segmenters.SpotSegmenter(), new DistanceTracker()));
        OptimizationSettings s = spots.getOptimizationSettings();
        // the nested spot segmenter of the tracker gives the defaults
        String seg = s.getProblem(spots, OptimizationHint.STAGE.SEGMENTATION).getClass().getSimpleName();
        String track = s.getProblem(spots, OptimizationHint.STAGE.TRACKING).getClass().getSimpleName();
        assertTrue(seg, seg.equals("SpotDetectionProblem"));
        assertEquals("SpotTrackingProblem", track);
        ProcessingChain cells = watershedChain();
        assertTrue(cells.getOptimizationSettings().getProblem(cells, OptimizationHint.STAGE.SEGMENTATION) instanceof CellSegmentationProblem);
        assertEquals("CellTrackingProblem", cells.getOptimizationSettings().getProblem(cells, OptimizationHint.STAGE.TRACKING).getClass().getSimpleName());
        // a problem set by the user overrides the default
        s.setProblem(OptimizationHint.STAGE.SEGMENTATION, new CellSegmentationProblem());
        assertTrue(s.getProblem(spots, OptimizationHint.STAGE.SEGMENTATION) instanceof CellSegmentationProblem);
        assertEquals("SpotTrackingProblem", s.getProblem(spots, OptimizationHint.STAGE.TRACKING).getClass().getSimpleName());
    }

    @Test
    public void stepModes() {
        assertEquals(ProcessingSteps.MODE.SEGMENT_ONLY, ProcessingSteps.getMode(new SegmentOnly(new WatershedSegmenter())));
        assertEquals(ProcessingSteps.MODE.SEGMENT_THEN_TRACK, ProcessingSteps.getMode(new SegmentThenTrack(new WatershedSegmenter(), new LAPTracker())));
        assertEquals(ProcessingSteps.MODE.SEGMENT_THEN_TRACK, ProcessingSteps.getMode(new SegmentThenTrack(new bacmman.plugins.plugins.segmenters.SpotSegmenter(), new DistanceTracker())));
    }

    @Test
    public void runFileRoundTrip() {
        OptimizationRun r = new OptimizationRun();
        r.name = "test";
        r.objectClass = "Cells";
        r.curatedSets.add(CuratedSetReference.ofSelection("curated", CuratedSetReference.ROLE.SPLIT).setExcludedFrames("0-2,5"));
        r.optimizedValues.put(Arrays.asList("a", "b"), 1.5);
        r.optimizedValues.put(Arrays.asList("a", "c"), "Otsu");
        r.metrics.computeIfAbsent("segmentation stage/train", k -> new java.util.LinkedHashMap<>()).put("optimized", 0.25);
        r.calibrationQ50 = 2.;
        r.calibrationSlope = 3.;
        OptimizationRun r2 = OptimizationRun.fromJSONEntry(r.toJSONEntry());
        assertEquals(r.toJSONEntry().toJSONString(), r2.toJSONEntry().toJSONString());
        java.util.function.IntPredicate excl = CuratedSetReference.parseFrames("0-2,5");
        assertEquals(Arrays.asList(0, 1, 2, 5), java.util.stream.IntStream.range(0, 8).filter(excl).boxed().collect(Collectors.toList()));
    }
}
