package bacmman.plugins.plugins.trackers;

import bacmman.plugins.PluginFactory;
import bacmman.plugins.plugins.spot_models.LogisticSpotModel;
import bacmman.processing.linking.ObjectSelection;
import bacmman.processing.optimization.LogisticModel;
import org.junit.BeforeClass;
import org.junit.Test;

import bacmman.plugins.plugins.linkers.ILPLinker;
import static org.junit.Assert.*;

/**
 * The default spot and link probability models of {@link DistanceTracker} are stored in the configuration (logistic spot model, link models of the object selection), in units of the distance scale
 */
public class DistanceTrackerDefaultModelsTest {
    @BeforeClass
    public static void plugins() {
        PluginFactory.findPlugins("bacmman.plugins.plugins");
    }

    /** @return the tracker with an ILPLinker (chosen by name, as in the GUI) selecting spots with the logistic spot model, with link model {@param m} */
    static DistanceTracker tracker(ObjectSelection.LINK_MODEL m) {
        DistanceTracker t = new DistanceTracker();
        t.linker.setPlugin("ILPLinker"); // default link models set when the linker is chosen
        assertTrue(t.selection() != DistanceTracker.NO_SELECTION);
        return t;
    }

    @Test
    public void defaultLinkerIsILP() {
        assertEquals("ILPLinker", new DistanceTracker().linker.getPluginName());
    }

    @Test
    public void defaultModelsAreStored() {
        LogisticSpotModel lsm = new LogisticSpotModel();
        DistanceTracker t = new DistanceTracker();
        String[] names = bacmman.plugins.plugins.trackers.nested_spot_tracker.SpotFeatures.featureNames(lsm.getFeatureConfig());
        LogisticModel stored = lsm.getModel(t.featureNames());
        assertNotNull("default spot model stored in the logistic spot model", stored);
        assertEquals(names.length, stored.numFeatures()); // no temporal features by default
        // link models: set in the object selection when the linker is chosen
        t.linker.setPlugin("ILPLinker");
        bacmman.plugins.plugins.linkers.ILPLinker l = (bacmman.plugins.plugins.linkers.ILPLinker) t.linker.instantiatePlugin();
        ObjectSelection sel = l.getObjectSelection().setMode(ObjectSelection.MODE.PROBABILITY_MODEL);
        for (ObjectSelection.LINK_MODEL m : new ObjectSelection.LINK_MODEL[]{ObjectSelection.LINK_MODEL.DISTANCE, ObjectSelection.LINK_MODEL.DISTANCE_PROBABILITY}) {
            sel.setLinkModel(m);
            String[] lfn = DistanceTracker.linkFeatureNames(DistanceTracker.LINK_FEATURE_SET.valueOf(m.name()));
            LogisticModel lm = sel.getLinkLogisticModel(lfn);
            assertNotNull("default link model " + m, lm);
            assertEquals(lfn.length, lm.numFeatures());
        }
    }

    /** the stored default models expect distances in units of the distance scale: at the reference scale their predictions are those of the fitted models (distances in µm) */
    @Test
    public void defaultModelsInUnitsOfTheScale() {
        double s = DistanceTracker.DEFAULT_MODEL_DISTANCE_SCALE;
        for (DistanceTracker.LINK_FEATURE_SET set : new DistanceTracker.LINK_FEATURE_SET[]{DistanceTracker.LINK_FEATURE_SET.DISTANCE, DistanceTracker.LINK_FEATURE_SET.DISTANCE_PROBABILITY}) {
            LogisticModel fitted = LogisticModel.fromJSON(DistanceTracker.defaultModel("default_link_model_" + set.name().toLowerCase() + ".json")), scaled = DistanceTracker.defaultLinkModel(set);
            for (double dMicron : new double[]{0.05, 0.3, 0.9}) {
                double[] x = new double[fitted.numFeatures()], xs = new double[fitted.numFeatures()];
                x[0] = dMicron; x[1] = dMicron * dMicron; x[2] = 1; // gap
                xs[0] = dMicron / s; xs[1] = Math.pow(dMicron / s, 2); xs[2] = 1;
                for (int k = 3; k < x.length; ++k) x[k] = xs[k] = 0.5 * k;
                assertEquals(set + " d=" + dMicron, fitted.logit(x), scaled.logit(xs), 1e-9);
            }
        }
        LogisticModel fitted = LogisticModel.fromJSON(DistanceTracker.defaultModel("default_spot_model.json")), scaled = DistanceTracker.defaultLogisticModel("default_spot_model.json");
        java.util.List<String> names = java.util.Arrays.asList(fitted.names);
        double[] x = new double[fitted.numFeatures()], xs = new double[fitted.numFeatures()];
        for (int k = 0; k < x.length; ++k) x[k] = xs[k] = 0.1 * k;
        for (String n : new String[]{"previous distance", "next distance"}) { // temporal features: only if the default spot model has them
            int k = names.indexOf(n);
            if (k < 0) continue;
            x[k] = 0.4;
            xs[k] = 0.4 / s;
        }
        assertEquals(fitted.logit(x), scaled.logit(xs), 1e-9);
    }

    @Test
    public void featureChoices() {
        LogisticSpotModel lsm = new LogisticSpotModel().setFeatures(new LogisticSpotModel.TRANSFORM[]{LogisticSpotModel.TRANSFORM.LAPLACIAN}, LogisticSpotModel.VALUES.CENTER_AND_MEDIAN, 1, 2);
        String[] names = bacmman.plugins.plugins.trackers.nested_spot_tracker.SpotFeatures.featureNames(lsm.getFeatureConfig());
        assertArrayEquals(new String[]{"L median 2", "log size", "blob scale 1,2", "L 1", "L median 1", "L 2"}, names); // reference value = median value at the same scale: not duplicated
        lsm.setFeatures(new LogisticSpotModel.TRANSFORM[]{LogisticSpotModel.TRANSFORM.LAPLACIAN, LogisticSpotModel.TRANSFORM.HESSIAN_SHAPE_INDEX}, LogisticSpotModel.VALUES.CENTER, 2);
        assertArrayEquals(new String[]{"L median 2", "log size", "blob scale 2", "L 2", "SI 2"}, bacmman.plugins.plugins.trackers.nested_spot_tracker.SpotFeatures.featureNames(lsm.getFeatureConfig()));
    }

    /** the default model is fitted for the default settings; when the settings ask for features it does not have, it is a fallback model (usable); when it has features that the settings do not compute, it is not fitted (invalid parameter, no model) */
    @Test
    public void modelNotFittedWhenFeaturesChange() {
        LogisticSpotModel lsm = new LogisticSpotModel();
        assertNull(lsm.getModelStatus());
        assertTrue(lsm.getModelParameter().getParameter().isValid());
        lsm.setFeatures(new LogisticSpotModel.TRANSFORM[]{LogisticSpotModel.TRANSFORM.GAUSSIAN, LogisticSpotModel.TRANSFORM.LAPLACIAN}, LogisticSpotModel.VALUES.CENTER, 1, 1.5, 2, 2.5, 3, 3.5); // additional scale: the blob scale is computed among other scales (other feature)
        assertNotNull(lsm.getModelStatus());
        assertTrue(lsm.getModelStatus(), lsm.getModelStatus().contains("blob scale 1,1.5,2,2.5,3"));
        lsm.setFeatures(new LogisticSpotModel.TRANSFORM[]{LogisticSpotModel.TRANSFORM.GAUSSIAN, LogisticSpotModel.TRANSFORM.LAPLACIAN, LogisticSpotModel.TRANSFORM.HESSIAN_SHAPE_INDEX}, LogisticSpotModel.VALUES.CENTER, 1, 1.5, 2, 2.5, 3); // additional transform
        assertNull("fallback model: usable", lsm.getModelStatus());
        String fs = lsm.getModelParameter().getFallbackStatus(lsm.featureNames());
        assertTrue(fs, fs.contains("SI 1") && fs.contains("SI 3"));
        assertTrue(lsm.getModelParameter().getParameter().isValid());
        assertNotNull(lsm.getModel(lsm.featureNames()));
        lsm.setFeatures(new LogisticSpotModel.TRANSFORM[]{LogisticSpotModel.TRANSFORM.GAUSSIAN, LogisticSpotModel.TRANSFORM.LAPLACIAN}, LogisticSpotModel.VALUES.CENTER, 1, 1.5, 2, 2.5, 3);
        lsm.setTemporalFeatures(true); // temporal features: not in the default model, fallback
        assertNull(lsm.getModelStatus());
        assertTrue(lsm.getModelParameter().getFallbackStatus(lsm.featureNames()).contains("previous distance"));
        lsm.setTemporalFeatures(false).setFeatures(new LogisticSpotModel.TRANSFORM[]{LogisticSpotModel.TRANSFORM.GAUSSIAN, LogisticSpotModel.TRANSFORM.LAPLACIAN}, LogisticSpotModel.VALUES.CENTER, 1, 1.5, 2, 2.5); // model features not computed
        assertNotNull(lsm.getModelStatus());
        assertTrue(lsm.getModelStatus(), lsm.getModelStatus().contains("G 3"));
        assertFalse(lsm.getModelParameter().getParameter().isValid());
    }

    /** features are matched by name: the stored order does not matter */
    @Test
    public void modelFeaturesMatchedByName() {
        LogisticModel m = LogisticModel.of(new String[]{"b", "a"}, new double[]{1, 2}, new double[]{1, 1}, new double[]{0.5, 1, -1});
        bacmman.processing.optimization.LogisticModelParameter p = new bacmman.processing.optimization.LogisticModelParameter("m", "").setModel(m);
        LogisticModel r = p.getModel(new String[]{"a", "b"});
        assertNotNull(r);
        assertEquals(m.logit(new double[]{3, 5}), r.logit(new double[]{5, 3}), 1e-12);
        assertNull(p.getModel(new String[]{"a", "c"}));
    }

    @Test
    public void float16() {
        for (float v : new float[]{0, -0f, 1, -2.5f, 0.1f, 3.14159f, 65504, 1e-5f, 6e-8f}) assertEquals("" + v, v, bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable.fromHalf(bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable.toHalf(v)), Math.max(Math.abs(v) * 5e-4, 6e-8));
        assertTrue(Float.isNaN(bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable.fromHalf(bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable.toHalf(Float.NaN))));
        assertEquals(Float.POSITIVE_INFINITY, bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable.fromHalf(bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable.toHalf(Float.POSITIVE_INFINITY)), 0);
        assertEquals(Float.POSITIVE_INFINITY, bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable.fromHalf(bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable.toHalf(1e6f)), 0);
    }

    /** training data table: binary round trip; temporal features recomputed from the links within the maximal distance */
    @Test
    public void trainingDataTable() throws Exception {
        bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable t = new bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable();
        t.names = new String[]{"G median 1", "L median 2"};
        t.featureSettings = "s";
        t.distance = "BACTERIA_SPINE";
        t.maxDistance = 1; t.maxGapDistance = 1.8; t.maxGap = 3;
        t.features = new float[][]{{1, 2}, {3, 4}, {5, 6}};
        t.curated = new boolean[]{true, false, true};
        t.previousDistance = new float[]{Float.POSITIVE_INFINITY, 0.3f, 0.2f};
        t.nextDistance = new float[]{0.3f, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY};
        t.source = new int[]{0, 0}; t.target = new int[]{1, 2};
        t.linkDistance = new float[]{0.3f, 0.2f}; t.gap = new byte[]{0, 0}; t.curatedLink = new boolean[]{false, true};
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        t.write(bos);
        bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable r = bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable.read(new java.io.ByteArrayInputStream(bos.toByteArray()));
        assertArrayEquals(t.names, r.names);
        assertEquals(3, r.features.length);
        assertEquals(5f, r.features[2][0], 0);
        assertTrue(r.curatedLink[1]);
        double[][] f = r.spotFeatures(new String[]{"L median 2", "G median 1"}, "G median 1", true, 0.25, 0.1, 10); // only the link of distance 0.2 is within the maximal distance
        assertEquals(2, f[0][0], 0); // L median first
        assertEquals(1, f[0][5], 0); // has next
        assertEquals(5, f[0][6], 0); // next G median (spot 2)
        assertEquals(3, f[0][7], 3e-3); // next distance 0.3 / 0.1 (float16)
        assertEquals(0, f[1][2], 0); // no previous within 0.25
        assertEquals(1, f[2][2], 0);
        assertEquals(10, f[1][7], 0); // no next: cap
    }

    /** default dataset: available for the default settings and for other scales of the superset; the models fitted on it with the default settings are as good as the default models (in sample) */
    @Test
    public void fitOnDefaultDataset() {
        bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable table = DistanceTracker.defaultDataset();
        assertNotNull("default dataset resource", table);
        DistanceTracker t = new DistanceTracker();
        ILPLinker l = new ILPLinker();
        ObjectSelection sel = l.getObjectSelection().setMode(ObjectSelection.MODE.PROBABILITY_MODEL);
        LogisticSpotModel lsm = new LogisticSpotModel();
        sel.getModelParameter().setPlugin(lsm);
        t.setLinker(l);
        assertNull(t.defaultDatasetStatus(bacmman.processing.optimization.ModelFitting.TASK.OBJECT));
        LogisticModel fitted = t.fitOnDefaultDataset(bacmman.processing.optimization.ModelFitting.TASK.OBJECT);
        LogisticModel def = DistanceTracker.defaultLogisticModel("default_spot_model.json");
        double[][] X = t.defaultDatasetSpotFeatures(table, t.linkingSettings(), t.featureNames());
        java.util.List<double[]> Xl = java.util.Arrays.asList(X);
        java.util.List<Boolean> y = new java.util.ArrayList<>();
        for (boolean b : table.curated) y.add(b);
        LogisticModel defOrdered = new bacmman.processing.optimization.LogisticModelParameter("m", "").setModel(def).getModel(t.featureNames());
        double aucFit = fitted.auc(Xl, y), aucDef = defOrdered.auc(Xl, y);
        System.out.println(String.format("default dataset: fitted AUC %.4f, default model AUC %.4f, log-likelihood %.4f vs %.4f", aucFit, aucDef, fitted.meanLogLikelihood(Xl, y), defOrdered.meanLogLikelihood(Xl, y)));
        assertEquals(aucDef, aucFit, 0.01);
        // other settings within the superset: available; outside: not available
        lsm.setFeatures(new LogisticSpotModel.TRANSFORM[]{LogisticSpotModel.TRANSFORM.GAUSSIAN, LogisticSpotModel.TRANSFORM.HESSIAN_SHAPE_INDEX}, LogisticSpotModel.VALUES.MEDIAN, 1.5, 3.5);
        sel.getModelParameter().setPlugin(lsm);
        t.setLinker(l);
        assertNull(t.defaultDatasetStatus(bacmman.processing.optimization.ModelFitting.TASK.OBJECT));
        assertEquals(t.featureNames().length, t.fitOnDefaultDataset(bacmman.processing.optimization.ModelFitting.TASK.OBJECT).numFeatures());
        // feature missing from the default dataset: fallback model, fitted without it, usable
        lsm.setFeatures(new LogisticSpotModel.TRANSFORM[]{LogisticSpotModel.TRANSFORM.GAUSSIAN}, LogisticSpotModel.VALUES.CENTER, 1.25, 2);
        sel.getModelParameter().setPlugin(lsm);
        t.setLinker(l);
        assertNull(t.defaultDatasetStatus(bacmman.processing.optimization.ModelFitting.TASK.OBJECT));
        LogisticModel fb = t.fitOnDefaultDataset(bacmman.processing.optimization.ModelFitting.TASK.OBJECT);
        assertEquals(t.featureNames().length - 1, fb.numFeatures());
        bacmman.processing.optimization.LogisticModelParameter mp = lsm.getModelParameter();
        mp.setModel(fb).setSettings(lsm.featureSettings());
        assertNull("fallback model: usable", lsm.getModelStatus());
        assertTrue(mp.getParameter().isValid());
        String fs = mp.getFallbackStatus(lsm.featureNames());
        assertNotNull(fs);
        assertTrue(fs, fs.contains("G 1.25"));
        LogisticModel used = lsm.getModel(lsm.featureNames());
        assertEquals(lsm.featureNames().length, used.numFeatures()); // coefficient 0 for the missing feature
        // a model with features that the settings do not compute: not fitted
        lsm.setFeatures(new LogisticSpotModel.TRANSFORM[]{LogisticSpotModel.TRANSFORM.GAUSSIAN}, LogisticSpotModel.VALUES.CENTER, 1.25); // the model uses G 2
        assertNotNull(lsm.getModelStatus());
        assertFalse(mp.getParameter().isValid());
        // link model DISTANCE: fitted on the candidate links within the distances of the linker
        sel.setLinkModel(ObjectSelection.LINK_MODEL.DISTANCE);
        t.setLinker(l);
        assertNull(t.defaultDatasetStatus(bacmman.processing.optimization.ModelFitting.TASK.LINK));
        assertEquals(3, t.fitOnDefaultDataset(bacmman.processing.optimization.ModelFitting.TASK.LINK).numFeatures());
    }

    /** practical case: the reference laplacian scale is changed to 1: the default model is not fitted (its feature "L median 2" is not computed), and it can be fitted on the default dataset ("L median 1" is in it) */
    @Test
    public void referenceScaleChange() {
        DistanceTracker t = new DistanceTracker();
        ILPLinker l = new ILPLinker();
        ObjectSelection sel = l.getObjectSelection().setMode(ObjectSelection.MODE.PROBABILITY_MODEL);
        LogisticSpotModel lsm = new LogisticSpotModel();
        lsm.setReferenceScales(1, 1);
        sel.getModelParameter().setPlugin(lsm);
        t.setLinker(l);
        assertNotNull(lsm.getModelStatus());
        assertTrue(lsm.getModelStatus(), lsm.getModelStatus().contains("L median 2"));
        assertNull(t.defaultDatasetStatus(bacmman.processing.optimization.ModelFitting.TASK.OBJECT));
        LogisticModel m = t.fitOnDefaultDataset(bacmman.processing.optimization.ModelFitting.TASK.OBJECT);
        assertEquals(t.featureNames().length, m.numFeatures()); // all the features are in the default dataset
        assertTrue(java.util.Arrays.asList(m.names).contains("L median 1"));
        lsm.getModelParameter().setModel(m).setSettings(lsm.featureSettings());
        assertNull(lsm.getModelStatus());
        assertTrue(lsm.getModelParameter().getParameter().isValid());
    }

    /** logistic model parameter: a list of variables, the feature settings are internal (JSON round trip, copy) */
    @Test
    public void logisticModelGroup() {
        LogisticModel m = LogisticModel.of(new String[]{"a", "b"}, new double[]{1, 2}, new double[]{0.5, 3}, new double[]{0.2, 1, -1});
        bacmman.processing.optimization.LogisticModelParameter p = new bacmman.processing.optimization.LogisticModelParameter("m", "h").setModel(m).setSettings("Background=X");
        bacmman.processing.optimization.LogisticModelGroup g = p.getParameter();
        assertEquals(2, g.getChildCount()); // intercept, variables
        bacmman.processing.optimization.LogisticModelGroup g2 = new bacmman.processing.optimization.LogisticModelGroup("m");
        g2.initFromJSONEntry(g.toJSONEntry());
        assertArrayEquals(new String[]{"a", "b"}, g2.getNames());
        assertArrayEquals(new double[]{1, -1}, g2.getCoefficients(), 1e-12);
        assertArrayEquals(new double[]{0.5, 3}, g2.getSds(), 1e-12);
        assertEquals("Background=X", g2.getSettings());
        bacmman.processing.optimization.LogisticModelGroup g3 = g.duplicate();
        assertEquals("Background=X", g3.getSettings());
        assertTrue(g3.sameContent(g));
        assertEquals(m.logit(new double[]{2, 3}), bacmman.processing.optimization.LogisticModelParameter.getStoredModel(g3).logit(new double[]{2, 3}), 1e-12);
        // fitted model kept hidden: a coefficient edited by hand is a modification (stored in the JSON as the fitted value only)
        assertFalse(g.isModified());
        assertFalse(((org.json.simple.JSONObject) g.toJSONEntry()).containsKey("fitted"));
        bacmman.configuration.parameters.ContainerParameter<?, ?> vars = (bacmman.configuration.parameters.ContainerParameter<?, ?>) g.getChildAt(1);
        bacmman.configuration.parameters.ContainerParameter<?, ?> vb = (bacmman.configuration.parameters.ContainerParameter<?, ?>) vars.getChildAt(1);
        bacmman.configuration.parameters.NumberParameter<?> coefB = (bacmman.configuration.parameters.NumberParameter<?>) vb.getChildAt(1);
        coefB.setValue(0);
        assertTrue(g.isModified());
        assertTrue(g.describeModification(), g.describeModification().contains("b"));
        assertTrue(bacmman.processing.optimization.LogisticModelGroup.isModifiedFromFitted(coefB));
        assertFalse(bacmman.processing.optimization.LogisticModelGroup.isModifiedFromFitted((bacmman.configuration.parameters.Parameter) vb.getChildAt(2))); // mean of b unchanged
        assertTrue(p.getParameter().isValid()); // still usable
        org.json.simple.JSONObject json = (org.json.simple.JSONObject) g.toJSONEntry();
        org.json.simple.JSONObject fittedJSON = (org.json.simple.JSONObject) json.get("fitted");
        assertEquals(1, ((java.util.List<?>) fittedJSON.get("changed")).size());
        assertEquals(-1, ((Number) ((org.json.simple.JSONObject) ((java.util.List<?>) fittedJSON.get("changed")).get(0)).get("coefficient")).doubleValue(), 1e-12);
        bacmman.processing.optimization.LogisticModelGroup g4 = new bacmman.processing.optimization.LogisticModelGroup("m");
        g4.initFromJSONEntry(json);
        assertTrue(g4.isModified());
        g4.resetToFitted();
        assertFalse(g4.isModified());
        assertEquals(-1, g4.getCoefficients()[1], 1e-12);
        g4.clear();
        assertEquals(Boolean.FALSE, ((org.json.simple.JSONObject) g4.toJSONEntry()).get("fitted"));
    }
}
