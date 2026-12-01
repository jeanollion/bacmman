package bacmman.plugins.plugins.trackers;

import bacmman.configuration.parameters.GroupParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.plugins.PluginFactory;
import org.json.simple.JSONArray;
import org.json.simple.parser.JSONParser;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.*;

/**
 * Tracking parameters of DiSTNet2D: Linking Method (GREEDY: post-processing, GLOBAL: ILP), and configurations saved before this parameter (post-processing and linking algorithm directly in the Tracking group)
 */
public class DiSTNet2DParametersTest {
    @BeforeClass
    public static void plugins() {
        PluginFactory.findPlugins("bacmman.plugins.plugins");
    }

    static GroupParameter tracking(DiSTNet2D d) {
        return (GroupParameter) Arrays.stream(d.getParameters()).filter(p -> p.getName().equals("Tracking")).findAny().get();
    }

    static JSONArray parse(String json) throws Exception {
        return (JSONArray) new JSONParser().parse(json);
    }

    // Tracking group of a configuration saved before the Linking Method parameter (dataset CuratedNuclei_ILP)
    static final String LEGACY_GREEDY = "[{\"Link Distance Tolerance\": 10}, {\"Gap Closing\": 0}, {\"Contact Criterion\": {\"action\": \"CONTOUR_DISTANCE\", \"params\": [{\"Distance Threshold\": 1.0}]}}, {\"Post-processing\": [{\"action\": \"SOLVE_SPLIT_MERGE\", \"params\": [{\"Solve Merge events\": \"true\"}, {\"Solve Split events\": \"true\"}, {\"Max Track Length\": 10}, {\"Merge tracks in contact\": \"false\"}, {\"Split Parameters\": [{\"Split Mode\": \"FRAGMENT\"}]}]}]}, {\"Post-processing Range\": \"PER_SEGMENT\"}, {\"Growth Rate range\": [0.8, 1.5]}, {\"Linking Algorithm\": {\"pluginName\": \"NO SELECTION\"}}, {\"Link Distance\": \"MIN\"}, {\"Segmentation Alternatives\": {\"action\": \"false\"}}, {\"Calibrated Link Evidence\": {\"action\": \"false\"}}, {\"Greedy Consistent Links\": {\"action\": \"false\"}}]";
    // older: no linking algorithm at all (master)
    static final String LEGACY_MASTER = "[{\"Link Distance Tolerance\": 5}, {\"Gap Closing\": 1}, {\"Contact Criterion\": {\"action\": \"CONTOUR_DISTANCE\", \"params\": [{\"Distance Threshold\": 1.0}]}}, {\"Post-processing\": [{\"action\": \"SOLVE_SPLIT_MERGE\", \"params\": [{\"Solve Merge events\": \"true\"}, {\"Solve Split events\": \"false\"}, {\"Max Track Length\": 20}, {\"Merge tracks in contact\": \"false\"}, {\"Split Parameters\": [{\"Split Mode\": \"FRAGMENT\"}]}]}]}, {\"Post-processing Range\": \"PER_SEGMENT\"}, {\"Growth Rate range\": [0.8, 1.5]}]";
    static final String LEGACY_ILP = "[{\"Link Distance Tolerance\": 10}, {\"Gap Closing\": 0}, {\"Post-processing\": []}, {\"Post-processing Range\": \"WHOLE\"}, {\"Linking Algorithm\": {\"pluginName\": \"ILPLinker\"}}, {\"Segmentation Alternatives\": {\"action\": \"true\"}}]";

    @Test
    public void defaults() {
        DiSTNet2D d = new DiSTNet2D();
        assertEquals(DiSTNet2D.LINKING_METHOD.GREEDY, d.linkingMethod.getSelectedEnum());
        assertEquals(0, d.trackPostProcessingList.getChildCount());
        assertEquals(0, d.edgeObjectSize.getIntValue()); // edge rule off
        assertFalse(d.useSingleLinkProbability.getSelected());
        assertTrue(d.allowMerge.getSelected());
        assertTrue(d.segAlternatives.getSelected());
    }

    @Test
    public void legacyGreedy() throws Exception {
        for (String json : new String[]{LEGACY_GREEDY, LEGACY_MASTER}) {
            DiSTNet2D d = new DiSTNet2D();
            tracking(d).initFromJSONEntry(parse(json));
            assertEquals(DiSTNet2D.LINKING_METHOD.GREEDY, d.linkingMethod.getSelectedEnum());
            assertEquals(1, d.trackPostProcessingList.getChildCount());
            assertEquals(DiSTNet2D.TRACK_POST_PROCESSING_WINDOW_MODE.PER_SEGMENT, d.trackPPRange.getSelectedEnum());
            assertEquals(json == LEGACY_GREEDY ? 10 : 5, d.linkDistanceTolerance.getIntValue());
            assertEquals(json == LEGACY_GREEDY ? 0 : 1, d.nGaps.getIntValue());
            DiSTNet2D.TrackPostProcessing pp = d.trackPostProcessingList.getChildAt(0); // the fields of the element are used by the post-processing
            assertEquals(json == LEGACY_GREEDY, pp.solveSplit.getSelected());
            assertEquals(json == LEGACY_GREEDY ? 10 : 20, pp.maxTrackLength.getIntValue());
        }
    }

    @Test
    public void legacyGlobal() throws Exception {
        DiSTNet2D d = new DiSTNet2D();
        tracking(d).initFromJSONEntry(parse(LEGACY_ILP));
        assertEquals(DiSTNet2D.LINKING_METHOD.GLOBAL, d.linkingMethod.getSelectedEnum());
        assertTrue(d.segAlternatives.getSelected());
    }

    @Test
    public void roundTrip() throws Exception {
        DiSTNet2D d = new DiSTNet2D();
        d.linkingMethod.setSelectedEnum(DiSTNet2D.LINKING_METHOD.GLOBAL);
        d.allowMerge.setSelected(false);
        d.segAlternatives.setSelected(false);
        d.consistencyProbability.setValue(0.8);
        d.linkDistanceTolerance.setValue(7);
        Object json = tracking(d).toJSONEntry();
        DiSTNet2D d2 = new DiSTNet2D();
        tracking(d2).initFromJSONEntry(parse(((JSONArray) json).toJSONString()));
        assertEquals(DiSTNet2D.LINKING_METHOD.GLOBAL, d2.linkingMethod.getSelectedEnum());
        assertFalse(d2.allowMerge.getSelected());
        assertFalse(d2.segAlternatives.getSelected());
        assertEquals(0.8, d2.consistencyProbability.getDoubleValue(), 1e-9);
        assertEquals(7, d2.linkDistanceTolerance.getIntValue());
        // greedy with post-processing
        DiSTNet2D g = new DiSTNet2D();
        g.trackPostProcessingList.insert(g.trackPostProcessingList.createChildInstance());
        Object gj = tracking(g).toJSONEntry();
        DiSTNet2D g2 = new DiSTNet2D();
        tracking(g2).initFromJSONEntry(parse(((JSONArray) gj).toJSONString()));
        assertEquals(DiSTNet2D.LINKING_METHOD.GREEDY, g2.linkingMethod.getSelectedEnum());
        assertEquals(1, g2.trackPostProcessingList.getChildCount());
    }

    @Test
    public void globalLinker() {
        DiSTNet2D d = new DiSTNet2D();
        d.linkingMethod.setSelectedEnum(DiSTNet2D.LINKING_METHOD.GLOBAL);
        d.linkDistanceTolerance.setValue(10);
        d.nGaps.setValue(2);
        d.allowMerge.setSelected(false);
        bacmman.plugins.Linker l = d.createGlobalLinker();
        assertTrue(l instanceof bacmman.plugins.plugins.linkers.ILPLinker);
        Parameter[] p = ((bacmman.plugins.plugins.linkers.ILPLinker) l).getParameters();
        bacmman.configuration.parameters.GroupParameter root = new bacmman.configuration.parameters.GroupParameter("root", p);
        assertEquals(10, ((bacmman.configuration.parameters.NumberParameter<?>) DiSTNet2D.findParameter(root, "Distance Scale")).getDoubleValue(), 1e-9);
        assertEquals(2, ((bacmman.configuration.parameters.NumberParameter<?>) DiSTNet2D.findParameter(root, "Maximum Frame Gap")).getIntValue());
        assertFalse(((bacmman.configuration.parameters.BooleanParameter) ((bacmman.configuration.parameters.ConditionalParameterAbstract<?, ?>) DiSTNet2D.findParameter(root, "Allow Merges")).getActionableParameter()).getSelected());
        assertTrue(((bacmman.configuration.parameters.BooleanParameter) ((bacmman.configuration.parameters.ConditionalParameterAbstract<?, ?>) DiSTNet2D.findParameter(root, "Allow Splits")).getActionableParameter()).getSelected());
        // merges allowed: the linking problem configured by the linker allows merges
        d.allowMerge.setSelected(true);
        bacmman.plugins.Linker lm = d.createGlobalLinker();
        bacmman.configuration.parameters.GroupParameter rootM = new bacmman.configuration.parameters.GroupParameter("root", ((bacmman.plugins.plugins.linkers.ILPLinker) lm).getParameters());
        Parameter am = DiSTNet2D.findParameter(rootM, "Allow Merges");
        System.out.println("DBG allow merging: " + am.getClass().getSimpleName() + " " + am.toJSONEntry());
        bacmman.processing.linking.LinkingProblem<bacmman.data_structure.SegmentedObject> problem = new bacmman.processing.linking.LinkingProblem<>(new bacmman.processing.matching.GraphObjectMapper.SegmentedObjectMapper(), (a, b) -> 0d);
        lm.configure(problem);
        assertTrue("merges allowed in the linking problem", problem.allowMerge());
        assertTrue(problem.allowSplit());
        // calibrated link evidence: the pointing distance is in the evidence, no distance cost
        assertEquals(1, ((bacmman.configuration.parameters.NumberParameter<?>) DiSTNet2D.findParameter(rootM, "Distance Cost")).getDoubleValue(), 1e-9);
        d.linkCalibration.setSelected(true);
        bacmman.configuration.parameters.GroupParameter rootC = new bacmman.configuration.parameters.GroupParameter("root", ((bacmman.plugins.plugins.linkers.ILPLinker) d.createGlobalLinker()).getParameters());
        assertEquals(0, ((bacmman.configuration.parameters.NumberParameter<?>) DiSTNet2D.findParameter(rootC, "Distance Cost")).getDoubleValue(), 1e-9);
    }

    @Test
    public void legacyCalibratedLinks() throws Exception {
        DiSTNet2D d = new DiSTNet2D();
        tracking(d).initFromJSONEntry(parse("[{\"Link Distance Tolerance\": 10}, {\"Linking Algorithm\": {\"pluginName\": \"ILPLinker\"}}, {\"Calibrated Link Evidence\": {\"action\": \"true\", \"params\": [{\"Link Evidence Weight\": 2.0}, {\"Pointing Distance Coefficient\": -2.1}, {\"Forward Single-Link Coefficient\": 0.0}, {\"Backward Single-Link Coefficient\": -0.2}, {\"Link Intercept\": 7.4}]}}]"));
        assertEquals(DiSTNet2D.LINKING_METHOD.GLOBAL, d.linkingMethod.getSelectedEnum());
        assertTrue(d.linkCalibration.getSelected());
        assertEquals(-2.1, d.linkCoefDistance.getDoubleValue(), 1e-9);
        assertEquals(7.4, d.linkIntercept.getDoubleValue(), 1e-9);
        assertFalse(d.useSingleLinkProbability.getSelected()); // default (no retro-compatibility of this setting)
    }
}
