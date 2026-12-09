package bacmman.processing.optimization;

import bacmman.configuration.parameters.*;
import bacmman.data_structure.Region;
import bacmman.data_structure.Voxel;
import bacmman.plugins.SegmentationObjective;
import bacmman.plugins.TrackingObjective;
import bacmman.plugins.plugins.measurements.SegmentationAndTrackingMetrics;
import bacmman.plugins.plugins.optimization.*;
import bacmman.processing.tracking_evaluation.ObjectMatcher;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.junit.Test;

import java.util.*;
import java.util.function.Function;

import static org.junit.Assert.*;

/**
 * Matching rule shared by the optimization objectives ({@link ObjectMatcherParameter}), error count objectives (former SegmentationAndTrackingMetricsObjective) and configurations saved with former parameters
 */
public class ObjectMatchingTest {
    static {
        bacmman.plugins.PluginFactory.findPlugins("bacmman.plugins.plugins");
    }

    static Region rect(int x, int y, int w, int h) {
        Set<Voxel> vox = new HashSet<>();
        for (int j = y; j < y + h; ++j) for (int i = x; i < x + w; ++i) vox.add(new Voxel(i, j, 0));
        return new Region(vox, 1, true, 1, 1);
    }

    static int pairs(ObjectMatcher m, List<Region> gt, List<Region> res) {
        return m.matchAll(gt, res, Function.identity(), Function.identity()).size();
    }

    @Test
    public void overlapRules() {
        Region cell = rect(0, 0, 10, 10);
        List<Region> pieces = Arrays.asList(rect(0, 0, 10, 3), rect(0, 3, 10, 7)); // 30 and 70 pixels
        // proportion of the smaller object: both pieces are inside the cell (over-segmentation)
        assertEquals(2, pairs(ObjectMatcher.overlap(0.5, ObjectMatcher.OVERLAP_REFERENCE.SMALLER_OBJECT, ObjectMatcher.ABSOLUTE_CRITERION.NONE, 0, Double.NaN), Collections.singletonList(cell), pieces));
        // proportion of the curated object: only the large piece covers more than half of the cell
        assertEquals(1, pairs(ObjectMatcher.overlap(0.5, ObjectMatcher.OVERLAP_REFERENCE.CURATED_OBJECT, ObjectMatcher.ABSOLUTE_CRITERION.NONE, 0, Double.NaN), Collections.singletonList(cell), pieces));
        // absolute overlap required: 40 pixels: the small piece is not paired
        assertEquals(1, pairs(ObjectMatcher.overlap(0.5, ObjectMatcher.OVERLAP_REFERENCE.SMALLER_OBJECT, ObjectMatcher.ABSOLUTE_CRITERION.REQUIRED, 40, Double.NaN), Collections.singletonList(cell), pieces));
        // as a proportion of the median curated size (100): 0.4 → 40 pixels
        ObjectMatcher median = ObjectMatcher.overlap(0.5, ObjectMatcher.OVERLAP_REFERENCE.SMALLER_OBJECT, ObjectMatcher.ABSOLUTE_CRITERION.REQUIRED, 0, 0.4);
        assertTrue(median.dependsOnGroundTruthSize());
        assertEquals(1, pairs(median, Collections.singletonList(cell), pieces));
        assertEquals(1, pairs(median.resolve(Collections.singletonList(cell)), Collections.singletonList(cell), pieces));
        // absolute overlap sufficient: paired although the proportion 0.9 of the curated object is not reached
        Region partial = rect(0, 0, 10, 8); // 80% of the cell covered
        assertEquals(0, pairs(ObjectMatcher.overlap(0.9, ObjectMatcher.OVERLAP_REFERENCE.CURATED_OBJECT, ObjectMatcher.ABSOLUTE_CRITERION.NONE, 0, Double.NaN), Collections.singletonList(cell), Collections.singletonList(partial)));
        assertEquals(1, pairs(ObjectMatcher.overlap(0.9, ObjectMatcher.OVERLAP_REFERENCE.CURATED_OBJECT, ObjectMatcher.ABSOLUTE_CRITERION.SUFFICIENT, 50, Double.NaN), Collections.singletonList(cell), Collections.singletonList(partial)));
        // one-to-one matching: the most overlapping object only
        assertEquals(1, ObjectMatcher.overlap(0.5, ObjectMatcher.OVERLAP_REFERENCE.SMALLER_OBJECT, ObjectMatcher.ABSOLUTE_CRITERION.NONE, 0, Double.NaN).match(Collections.singletonList(cell), pieces, Function.identity(), Function.identity()).size());
    }

    @Test
    public void parameterBuildsMatcher() {
        ObjectMatcherParameter p = new ObjectMatcherParameter(ObjectMatcher.MODE.OVERLAP, 3).setOverlap(0.5, ObjectMatcher.OVERLAP_REFERENCE.CURATED_OBJECT).setAbsoluteOverlap(ObjectMatcher.ABSOLUTE_CRITERION.REQUIRED, 40, false);
        Region cell = rect(0, 0, 10, 10);
        assertEquals(0, pairs(p.getMatcher(), Collections.singletonList(cell), Collections.singletonList(rect(0, 0, 10, 3))));
        assertEquals(1, pairs(p.getMatcher(), Collections.singletonList(cell), Collections.singletonList(rect(0, 0, 10, 7))));
        // saved and loaded
        ObjectMatcherParameter copy = new ObjectMatcherParameter(ObjectMatcher.MODE.CENTER_TO_CENTER, 1);
        copy.getParameter().initFromJSONEntry(p.getParameter().toJSONEntry());
        assertEquals(ObjectMatcher.MODE.OVERLAP, copy.getMatcher().getMode());
        assertEquals(0, pairs(copy.getMatcher(), Collections.singletonList(cell), Collections.singletonList(rect(0, 0, 10, 4))));
    }

    static Parameter child(Parameter p, String name) {
        for (Object c : ((ContainerParameter<?, ?>) p).getChildren()) if (name.equals(((Parameter) c).getName())) return (Parameter) c;
        throw new IllegalArgumentException(name);
    }

    @Test
    public void formerErrorCountObjectiveIsLoaded() throws Exception {
        // matching of the former SegmentationAndTrackingMetricsObjective: proportion 0.6 OR absolute 30 pixels
        SegmentationAndTrackingMetrics stm = new SegmentationAndTrackingMetrics();
        ConditionalParameter<?> mode = (ConditionalParameter<?>) stm.getMatchingParameters()[0];
        ((AbstractChoiceParameter<?, ?>) mode.getActionableParameter()).setSelectedItem("OVERLAP_PROPORTION_OR_ABSOLUTE");
        ((NumberParameter<?>) child(mode, "Min Overlap Proportion")).setValue(0.6);
        ConditionalParameter<?> unit = (ConditionalParameter<?>) child(mode, "Value");
        ((BooleanParameter) unit.getActionableParameter()).setSelected(false);
        ((NumberParameter<?>) child(unit, "Min Absolute Overlap")).setValue(30);
        JSONArray params = new JSONArray();
        JSONObject m = new JSONObject();
        m.put("Matching mode", mode.toJSONEntry());
        params.add(m);
        JSONObject json = new JSONObject();
        json.put("pluginName", "SegmentationAndTrackingMetricsObjective");
        json.put("params", params);
        PluginParameter<TrackingObjective> pp = new PluginParameter<>("Objective", TrackingObjective.class, false);
        pp.initFromJSONEntry(new JSONParser().parse(json.toJSONString()));
        assertEquals("renamed", SegmentationAndLinkErrorCountObjective.class, pp.getSelectedPluginClass());
        ObjectMatcher matcher = pp.instantiatePlugin().getMatcher();
        Region cell = rect(0, 0, 10, 10);
        assertEquals("proportion 0.6 of the smaller object", 1, pairs(matcher, Collections.singletonList(cell), Collections.singletonList(rect(0, 0, 10, 6))));
        assertEquals("absolute overlap of 30 pixels is sufficient", 1, pairs(matcher, Collections.singletonList(rect(0, 0, 10, 100)), Collections.singletonList(rect(0, 0, 100, 3))));
        assertEquals("neither", 0, pairs(matcher, Collections.singletonList(rect(0, 0, 10, 100)), Collections.singletonList(rect(0, 0, 100, 2))));
        // tracking only / both: only the error count objectives that count links are tracking objectives
        assertTrue(TrackingObjective.class.isAssignableFrom(LinkErrorCountObjective.class));
        assertTrue(SegmentationObjective.class.isAssignableFrom(SegmentationErrorCountObjective.class));
        assertEquals("no division tolerance without links", 2, new SegmentationErrorCountObjective().getParameters().length);
    }

    @Test
    public void formerInclusionProportionIsLoaded() throws Exception {
        PluginParameter<SegmentationObjective> pp = new PluginParameter<>("Objective", SegmentationObjective.class, false);
        pp.initFromJSONEntry(new JSONParser().parse("{\"pluginName\":\"SegmentationAccuracyObjective\",\"params\":[{\"Inclusion Proportion\":0.8}]}"));
        ObjectMatcher matcher = pp.instantiatePlugin().getMatcher();
        Region cell = rect(0, 0, 10, 10);
        // 0.8 of the smaller object (former rule: object inside the curated object, or covering it)
        assertEquals(0, pairs(matcher, Collections.singletonList(cell), Collections.singletonList(rect(0, 3, 10, 10))));
        assertEquals(1, pairs(matcher, Collections.singletonList(cell), Collections.singletonList(rect(0, 2, 10, 10))));
    }

    @Test
    public void formerMitosisFrameToleranceIsLoaded() throws Exception {
        String json = "{\"pluginName\":\"SegmentationAndTrackingMetrics\",\"params\":[{\"Tracking Metrics\":{\"action\":true,\"params\":[{\"Mitosis Frame Tolerance\":[2,3]}]}}]}";
        PluginParameter<bacmman.plugins.Measurement> pp = new PluginParameter<>("Measurement", bacmman.plugins.Measurement.class, false);
        pp.initFromJSONEntry(new JSONParser().parse(json));
        ConditionalParameter<?> tracking = (ConditionalParameter<?>) pp.getParameters().stream().filter(p -> p.getName().equals("Tracking Metrics")).findFirst().get();
        assertArrayEquals(new int[]{2, 3}, ((ArrayNumberParameter) child(tracking, "Division Frame Tolerance")).getArrayInt());
    }
}
