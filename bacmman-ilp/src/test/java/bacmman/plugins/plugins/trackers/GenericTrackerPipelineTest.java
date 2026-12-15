package bacmman.plugins.plugins.trackers;

import bacmman.configuration.parameters.*;
import bacmman.plugins.PluginFactory;
import bacmman.plugins.ProcessingPipeline;
import bacmman.plugins.plugins.linkers.ILPLinker;
import bacmman.plugins.plugins.linkers.LAPLinker;
import bacmman.plugins.plugins.trackers.NestedSpotTracker;
import bacmman.plugins.plugins.processing_pipeline.SegmentAndTrack;
import bacmman.plugins.plugins.processing_pipeline.SegmentThenTrack;
import bacmman.plugins.plugins.segmenters.SpotSegmenter;
import bacmman.processing.linking.ObjectSelection;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.*;

/**
 * GenericTracker has no segmenter (SegmentThenTrack); NestedSpotTracker has one only with SegmentAndTrack, transferred when the pipeline is switched; object selection parameters belong to the linking algorithm
 */
public class GenericTrackerPipelineTest {
    @BeforeClass
    public static void plugins() {
        PluginFactory.findPlugins("bacmman.plugins.plugins");
    }

    static PluginParameter<?> child(PluginParameter<?> p, String name) {
        return (PluginParameter<?>) p.getChildren().stream().filter(c -> name.equals(((Parameter) c).getName())).findAny().orElse(null);
    }

    static PluginParameter<ProcessingPipeline> pluginParameter(ProcessingPipeline p) {
        return new PluginParameter<>("Processing Pipeline", ProcessingPipeline.class, p, false);
    }

    @Test
    public void noSegmenterInGenericTracker() {
        assertTrue(Arrays.stream(new GenericTracker().getParameters()).noneMatch(p -> p instanceof PluginParameter && "Segmentation algorithm".equals(p.getName())));
        assertTrue("GenericTracker is used with SegmentThenTrack", bacmman.plugins.ObjectSelectingTracker.class.isAssignableFrom(GenericTracker.class));
        assertFalse(bacmman.plugins.TrackerSegmenter.class.isAssignableFrom(GenericTracker.class));
    }

    @Test
    public void nestedSpotTrackerSegmenterOnlyInSegmentAndTrack() {
        SegmentThenTrack stt = new SegmentThenTrack(new SpotSegmenter(), new NestedSpotTracker());
        assertNull("no segmenter in the tracker with SegmentThenTrack", child(child(pluginParameter(stt), "Tracker"), "Segmentation algorithm"));
        SegmentAndTrack sat = new SegmentAndTrack(new NestedSpotTracker());
        assertNotNull(child(child(pluginParameter(sat), "Tracker"), "Segmentation algorithm"));
    }

    static NumberParameter<?> numberChild(PluginParameter<?> p, String name) {
        return (NumberParameter<?>) p.getChildren().stream().filter(c -> ((Parameter) c).getName().equals(name)).findAny().get();
    }

    @Test
    public void segmenterTransferredWhenSwitchingPipelines() {
        SpotSegmenter seg = new SpotSegmenter();
        String thld = Arrays.stream(seg.getParameters()).filter(p -> p instanceof NumberParameter).findFirst().get().getName();
        PluginParameter<ProcessingPipeline> pp = pluginParameter(new SegmentAndTrack(new NestedSpotTracker()));
        numberChild(child(child(pp, "Tracker"), "Segmentation algorithm"), thld).setValue(7.25);
        pp.setPlugin("SegmentThenTrack");
        PluginParameter<?> pipelineSeg = child(pp, "Segmentation algorithm");
        assertEquals("SpotSegmenter", pipelineSeg.getPluginName());
        assertEquals(7.25, numberChild(pipelineSeg, thld).getDoubleValue(), 1e-9);
        assertEquals("tracker kept", "NestedSpotTracker", child(pp, "Tracker").getPluginName());
        assertNull("segmenter hidden in the tracker", child(child(pp, "Tracker"), "Segmentation algorithm"));
        numberChild(pipelineSeg, thld).setValue(3.5);
        pp.setPlugin("SegmentAndTrack");
        assertEquals(3.5, numberChild(child(child(pp, "Tracker"), "Segmentation algorithm"), thld).getDoubleValue(), 1e-9);
    }

    @Test
    public void objectSelectionOfTheLinker() {
        GenericTracker t = new GenericTracker();
        assertFalse("default LAP linker: no selection", t.selection().selectsObjects());
        LAPLinker lap = new LAPLinker();
        lap.getObjectSelection().setScore(ObjectSelection.SCORE.SEGMENTER_QUALITY).setMinScore(1).setScoreThreshold(3);
        t.setLinker(lap);
        assertTrue(t.selection().selectsObjects());
        assertEquals(1, t.selection().getMinScore(), 1e-9);
        assertEquals(1, t.effectiveMinSpotQuality(), 1e-9);
        assertFalse(t.linkModelOn());
        // ILP linker with the logistic spot model and a link model of the spot probabilities
        ILPLinker ilp = new ILPLinker();
        ObjectSelection sel = ilp.getObjectSelection().setScore(ObjectSelection.SCORE.PROBABILITY_MODEL);
        sel.getModelParameter().setPlugin(new bacmman.plugins.plugins.spot_models.LogisticSpotModel());
        sel.setLinkModel(ObjectSelection.LINK_MODEL.DISTANCE_PROBABILITY);
        t.setLinker(ilp);
        assertTrue(t.probabilityModelOn());
        assertFalse(t.dnnModelOn());
        assertEquals(GenericTracker.LINK_FEATURE_SET.DISTANCE_PROBABILITY, t.linkFeatureSet());
        assertEquals(Double.NEGATIVE_INFINITY, t.effectiveMinSpotQuality(), 0); // the model gives the score after segmentation
        // the spot probability is not offered as link feature without probability model
        ILPLinker q = new ILPLinker();
        q.getObjectSelection().setScore(ObjectSelection.SCORE.SEGMENTER_QUALITY);
        try {
            q.getObjectSelection().setLinkModel(ObjectSelection.LINK_MODEL.DISTANCE_PROBABILITY);
            assertNotEquals(ObjectSelection.LINK_MODEL.DISTANCE_PROBABILITY, q.getObjectSelection().getLinkModel());
        } catch (RuntimeException e) {
            // not a choice of this mode
        }
    }

    /** pipeline with the logistic spot model and a link model: both stored models can be fitted; selecting one for fitting deselects the others and the tuned parameters */
    @Test
    public void fittableModels() {
        GenericTracker t = new GenericTracker();
        ILPLinker l = new ILPLinker();
        t.setLinker(l);
        PluginParameter<ProcessingPipeline> pp = pluginParameter(new SegmentThenTrack(new SpotSegmenter(), t));
        // object selection with the logistic spot model and the DISTANCE link model, set in the configuration tree
        Parameter sel = find(pp, "Object Selection");
        ((BooleanParameter) ((ConditionalParameterAbstract<?, ?>) sel).getActionableParameter()).setSelected(true);
        setChoice(pp, "Object Score", "PROBABILITY_MODEL");
        PluginParameter<?> model = (PluginParameter<?>) find(pp, "Model");
        model.setPlugin("LogisticSpotModel");
        setChoice(pp, "Link Model", "DISTANCE");
        java.util.Map<bacmman.processing.optimization.ModelFitting.TASK, java.util.List<String>> fit = bacmman.processing.optimization.ModelFitting.fittableModels(pp);
        assertEquals(fit.toString(), 2, fit.size());
        assertEquals("Logistic Model", fit.get(bacmman.processing.optimization.ModelFitting.TASK.OBJECT).get(fit.get(bacmman.processing.optimization.ModelFitting.TASK.OBJECT).size() - 1));
        assertEquals("Link Logistic Model", fit.get(bacmman.processing.optimization.ModelFitting.TASK.LINK).get(fit.get(bacmman.processing.optimization.ModelFitting.TASK.LINK).size() - 1));
        for (java.util.List<String> path : fit.values()) assertTrue(bacmman.processing.optimization.LogisticModelParameter.isModelGroup(new bacmman.processing.optimization.ParameterSpec(path).get(pp)));
        // default models: fitted for the default settings, not selected by default
        bacmman.processing.optimization.OptimizationSettings settings = new bacmman.processing.optimization.OptimizationSettings();
        assertTrue(settings.fitTasks(pp).isEmpty());
        settings.selectOnlyFit(pp, fit.get(bacmman.processing.optimization.ModelFitting.TASK.LINK));
        assertEquals(java.util.EnumSet.of(bacmman.processing.optimization.ModelFitting.TASK.LINK), settings.fitTasks(pp));
        assertTrue("tuned parameters deselected", settings.resolve(pp).stream().noneMatch(r -> r.spec.isOptimized()));
        // fitted model: value of a run (JSON), applied to another copy
        Parameter g = new bacmman.processing.optimization.ParameterSpec(fit.get(bacmman.processing.optimization.ModelFitting.TASK.OBJECT)).get(pp);
        Object v = bacmman.processing.optimization.OptimizationRun.getValue(g);
        assertTrue(v instanceof org.json.simple.JSONObject);
        PluginParameter<ProcessingPipeline> copy = pp.duplicate();
        bacmman.processing.optimization.LogisticModelParameter.setModel((bacmman.processing.optimization.LogisticModelGroup) new bacmman.processing.optimization.ParameterSpec(fit.get(bacmman.processing.optimization.ModelFitting.TASK.OBJECT)).get(copy), null);
        assertFalse(new bacmman.processing.optimization.ParameterSpec(fit.get(bacmman.processing.optimization.ModelFitting.TASK.OBJECT)).get(copy).isValid());
        java.util.Map<java.util.List<String>, Object> values = new java.util.HashMap<>();
        values.put(fit.get(bacmman.processing.optimization.ModelFitting.TASK.OBJECT), v);
        assertTrue(bacmman.processing.optimization.OptimizationRun.setValues(copy, values).isEmpty());
        assertTrue(new bacmman.processing.optimization.ParameterSpec(fit.get(bacmman.processing.optimization.ModelFitting.TASK.OBJECT)).get(copy).isValid());
        // not fitted: selected by default
        assertEquals(java.util.EnumSet.of(bacmman.processing.optimization.ModelFitting.TASK.OBJECT), new bacmman.processing.optimization.OptimizationSettings().fitTasks(emptyObjectModel(pp, fit.get(bacmman.processing.optimization.ModelFitting.TASK.OBJECT))));
    }

    static PluginParameter<ProcessingPipeline> emptyObjectModel(PluginParameter<ProcessingPipeline> pp, java.util.List<String> path) {
        PluginParameter<ProcessingPipeline> res = pp.duplicate();
        bacmman.processing.optimization.LogisticModelParameter.setModel((bacmman.processing.optimization.LogisticModelGroup) new bacmman.processing.optimization.ParameterSpec(path).get(res), null);
        return res;
    }

    /** object selection: off by default; thresholds of a probability model are probabilities, converted to log-odds; a quality is converted to log-odds around the reliable quality with the quality slope, the log-odds of a model are used as they are (the reliability threshold only defines the reliable objects) */
    @Test
    public void objectScoreCalibration() {
        ILPLinker l = new ILPLinker();
        ObjectSelection sel = l.getObjectSelection();
        assertFalse(sel.selectsObjects());
        assertFalse(l.getCosts().selectObjects);
        assertEquals(Double.NEGATIVE_INFINITY, sel.getMinScore(), 0);
        sel.setScore(ObjectSelection.SCORE.SEGMENTER_QUALITY).setQualityCalibration(2, 3);
        bacmman.processing.linking.ilp.ILPCosts c = l.getCosts();
        assertTrue(c.selectObjects);
        assertEquals(3, c.qualitySlope, 0);
        assertEquals(9, c.logOdds(5, sel.getScoreThreshold()), 1e-9);
        assertNull(sel.getQualityComputation());
        assertNull(sel.getModel());
        sel.setScore(ObjectSelection.SCORE.PROBABILITY_MODEL).setScoreThreshold(2);
        c = l.getCosts();
        assertEquals(1, c.qualitySlope, 0);
        assertEquals(1.5, c.logOdds(1.5, sel.getScoreThreshold()), 1e-9);
        assertEquals(2, sel.getScoreThreshold(), 0.01); // stored as the probability 0.881
        assertEquals(-5, sel.getMinScore(), 0.05); // default min. probability 0.007
        assertEquals(0.881, ((NumberParameter<?>) find(sel.getParameter(), "Reliable Probability")).getDoubleValue(), 0.001);
        sel.setScore(ObjectSelection.SCORE.SEGMENTER_QUALITY); // the quality settings are kept
        assertEquals(3, sel.getLogOddsSlope(), 0);
    }

    static Parameter find(Parameter root, String name) {
        if (name.equals(root.getName())) return root;
        if (root instanceof ContainerParameter) for (Object c : ((ContainerParameter<?, ?>) root).getChildren()) {
            Parameter r = find((Parameter) c, name);
            if (r != null) return r;
        }
        return null;
    }

    static void setChoice(Parameter root, String name, String value) {
        Parameter p = find(root, name);
        if (p instanceof ConditionalParameterAbstract) p = (Parameter) ((ConditionalParameterAbstract<?, ?>) p).getActionableParameter();
        ((AbstractChoiceParameter<?, ?>) p).setSelectedItem(value);
    }
}
