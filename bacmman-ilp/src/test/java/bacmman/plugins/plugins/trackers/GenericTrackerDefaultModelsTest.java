package bacmman.plugins.plugins.trackers;

import bacmman.plugins.PluginFactory;
import bacmman.plugins.plugins.trackers.nested_spot_tracker.SpotFeatures;
import bacmman.plugins.plugins.spot_models.LogisticSpotModel;
import bacmman.processing.linking.ObjectSelection;
import bacmman.processing.optimization.LogisticModel;
import org.junit.BeforeClass;
import org.junit.Test;

import bacmman.plugins.plugins.linkers.ILPLinker;
import static org.junit.Assert.*;

/**
 * The default spot and link probability models of {@link GenericTracker} are stored in the configuration (logistic spot model, link models of the object selection), in units of the distance scale
 */
public class GenericTrackerDefaultModelsTest {
    @BeforeClass
    public static void plugins() {
        PluginFactory.findPlugins("bacmman.plugins.plugins");
    }

    /** @return the tracker with an ILPLinker (chosen by name, as in the GUI) selecting spots with the logistic spot model, with link model {@param m} */
    static GenericTracker tracker(ObjectSelection.LINK_MODEL m) {
        GenericTracker t = new GenericTracker();
        t.linker.setPlugin("ILPLinker"); // default link models set when the linker is chosen
        assertTrue(t.selection() != GenericTracker.NO_SELECTION);
        return t;
    }

    @Test
    public void defaultLinkerIsILP() {
        assertEquals("ILPLinker", new GenericTracker().linker.getPluginName());
    }

    @Test
    public void defaultModelsAreStored() {
        LogisticSpotModel lsm = new LogisticSpotModel();
        GenericTracker t = new GenericTracker();
        String[] names = bacmman.plugins.plugins.trackers.nested_spot_tracker.SpotFeatures.featureNames(lsm.getFeatureConfig());
        LogisticModel stored = lsm.getModel(t.featureNames());
        assertNotNull("default spot model stored in the logistic spot model", stored);
        assertEquals(names.length, stored.numFeatures()); // fallback model: coefficient 0 for the features of the settings it does not have
        // link models: set in the object selection when the linker is chosen
        t.linker.setPlugin("ILPLinker");
        bacmman.plugins.plugins.linkers.ILPLinker l = (bacmman.plugins.plugins.linkers.ILPLinker) t.linker.instantiatePlugin();
        ObjectSelection sel = l.getObjectSelection().setScore(ObjectSelection.SCORE.PROBABILITY_MODEL);
        for (ObjectSelection.LINK_MODEL m : new ObjectSelection.LINK_MODEL[]{ObjectSelection.LINK_MODEL.DISTANCE, ObjectSelection.LINK_MODEL.DISTANCE_PROBABILITY}) {
            sel.setLinkModel(m);
            String[] lfn = GenericTracker.linkFeatureNames(GenericTracker.LINK_FEATURE_SET.valueOf(m.name()));
            LogisticModel lm = sel.getLinkLogisticModel(lfn);
            assertNotNull("default link model " + m, lm);
            assertEquals(lfn.length, lm.numFeatures());
        }
    }

    /** the stored default models expect distances in units of the distance scale: at the reference scale their predictions are those of the fitted models (distances in µm) */
    @Test
    public void defaultModelsInUnitsOfTheScale() {
        double s = GenericTracker.DEFAULT_MODEL_DISTANCE_SCALE;
        for (GenericTracker.LINK_FEATURE_SET set : new GenericTracker.LINK_FEATURE_SET[]{GenericTracker.LINK_FEATURE_SET.DISTANCE, GenericTracker.LINK_FEATURE_SET.DISTANCE_PROBABILITY}) {
            LogisticModel fitted = LogisticModel.fromJSON(GenericTracker.defaultModel("default_link_model_" + set.name().toLowerCase() + ".json")), scaled = GenericTracker.defaultLinkModel(set);
            for (double dMicron : new double[]{0.05, 0.3, 0.9}) {
                double[] x = new double[fitted.numFeatures()], xs = new double[fitted.numFeatures()];
                x[0] = dMicron; x[1] = dMicron * dMicron; x[2] = 1; // gap
                xs[0] = dMicron / s; xs[1] = Math.pow(dMicron / s, 2); xs[2] = 1;
                for (int k = 3; k < x.length; ++k) x[k] = xs[k] = 0.5 * k;
                assertEquals(set + " d=" + dMicron, fitted.logit(x), scaled.logit(xs), 1e-9);
            }
        }
        LogisticModel fitted = LogisticModel.fromJSON(GenericTracker.defaultModel("default_spot_model.json")), scaled = GenericTracker.defaultLogisticModel("default_spot_model.json");
        double[] x = new double[fitted.numFeatures()], xs = new double[fitted.numFeatures()];
        for (int k = 0; k < x.length; ++k) x[k] = xs[k] = 0.1 * k;
        assertEquals(fitted.logit(x), scaled.logit(xs), 1e-9);
    }

    static final LogisticSpotModel.STATISTIC[] ALL = LogisticSpotModel.STATISTIC.values(), CENTER = {LogisticSpotModel.STATISTIC.CENTER};

    /** every statistic at every scale, no reference scale */
    @Test
    public void featureChoices() {
        LogisticSpotModel lsm = new LogisticSpotModel().setFeatures(new LogisticSpotModel.TRANSFORM[]{LogisticSpotModel.TRANSFORM.LAPLACIAN}, new LogisticSpotModel.STATISTIC[]{LogisticSpotModel.STATISTIC.CENTER, LogisticSpotModel.STATISTIC.MEDIAN}, 1, 2);
        String[] names = bacmman.plugins.plugins.trackers.nested_spot_tracker.SpotFeatures.featureNames(lsm.getFeatureConfig());
        assertArrayEquals(new String[]{"log size", "sq(log size)", "blob scale 1,2", "L scale-space max 1,2", "L median scale-space max 1,2", "L 1", "L median 1", "L 2", "L median 2"}, names);
        lsm.setFeatures(new LogisticSpotModel.TRANSFORM[]{LogisticSpotModel.TRANSFORM.LAPLACIAN, LogisticSpotModel.TRANSFORM.HESSIAN_SHAPE_INDEX}, new LogisticSpotModel.STATISTIC[]{LogisticSpotModel.STATISTIC.CENTER, LogisticSpotModel.STATISTIC.MAX}, 2);
        assertArrayEquals(new String[]{"log size", "sq(log size)", "blob scale 2", "L 2", "SI 2", "L max 2"}, bacmman.plugins.plugins.trackers.nested_spot_tracker.SpotFeatures.featureNames(lsm.getFeatureConfig())); // no maximum of the shape index
        lsm.setFeatures(new LogisticSpotModel.TRANSFORM[]{LogisticSpotModel.TRANSFORM.GAUSSIAN}, new LogisticSpotModel.STATISTIC[]{LogisticSpotModel.STATISTIC.MAX}, 1, 1.5);
        assertArrayEquals(new String[]{"log size", "sq(log size)", "G max scale-space max 1,1.5", "slog(G max scale-space max 1,1.5)", "G max 1", "G max 1.5"}, bacmman.plugins.plugins.trackers.nested_spot_tracker.SpotFeatures.featureNames(lsm.getFeatureConfig())); // no blob scale without laplacian
        assertEquals(91, new LogisticSpotModel().featureNames().length); // default: G, hessian eigenvalues and their ratio at 7 scales (1 to 4), log size and its square, 11 scale-space features
        assertEquals(80, new LogisticSpotModel().setScaleSpaceFeatures(false).featureNames().length);
    }

    /** the default model is a fallback model for the default settings (it has a part of their features); when the settings ask for features it does not have, it is still a fallback model (usable); when it has features that the settings do not compute, it is not fitted (invalid parameter, no model) */
    @Test
    public void modelNotFittedWhenFeaturesChange() {
        LogisticSpotModel lsm = new LogisticSpotModel();
        assertNull(lsm.getModelStatus());
        assertTrue(lsm.getModelParameter().getParameter().isValid());
        lsm.setFeatures(new LogisticSpotModel.TRANSFORM[]{LogisticSpotModel.TRANSFORM.GAUSSIAN, LogisticSpotModel.TRANSFORM.HESSIAN_EIGENVALUES, LogisticSpotModel.TRANSFORM.HESSIAN_RATIO}, ALL, 1, 1.5, 2, 2.5, 3, 3.5, 4, 4.5); // additional scale: the scale-space features are computed among other scales (other features)
        assertNotNull(lsm.getModelStatus());
        assertTrue(lsm.getModelStatus(), lsm.getModelStatus().contains("scale-space max 1,1.5,2,2.5,3,3.5,4"));
        lsm.setFeatures(new LogisticSpotModel.TRANSFORM[]{LogisticSpotModel.TRANSFORM.GAUSSIAN, LogisticSpotModel.TRANSFORM.HESSIAN_EIGENVALUES, LogisticSpotModel.TRANSFORM.HESSIAN_RATIO, LogisticSpotModel.TRANSFORM.HESSIAN_SHAPE_INDEX}, ALL, 1, 1.5, 2, 2.5, 3, 3.5, 4); // additional transform
        assertNull("fallback model: usable", lsm.getModelStatus());
        String fs = lsm.getModelParameter().getFallbackStatus(lsm.featureNames());
        assertTrue(fs, fs.contains("SI 1") && fs.contains("SI 4"));
        assertTrue(lsm.getModelParameter().getParameter().isValid());
        assertNotNull(lsm.getModel(lsm.featureNames()));
        lsm.setFeatures(new LogisticSpotModel.TRANSFORM[]{LogisticSpotModel.TRANSFORM.GAUSSIAN, LogisticSpotModel.TRANSFORM.HESSIAN_EIGENVALUES, LogisticSpotModel.TRANSFORM.HESSIAN_RATIO}, ALL, 1, 1.5, 2, 2.5, 3, 3.5); // model features not computed
        assertNotNull(lsm.getModelStatus());
        assertTrue(lsm.getModelStatus(), lsm.getModelStatus().contains("G 4"));
        assertFalse(lsm.getModelParameter().getParameter().isValid());
    }

    /** IRLS with step halving: on nearly separable data with correlated features (as the link features source / target / min log-odds), the fit is the optimum of the penalized log-likelihood (undamped Newton steps diverged on the default dataset) */
    @Test
    public void logisticFitConverges() {
        java.util.Random r = new java.util.Random(1);
        java.util.List<double[]> X = new java.util.ArrayList<>();
        java.util.List<Boolean> y = new java.util.ArrayList<>();
        for (int i = 0; i < 20000; ++i) {
            boolean pos = r.nextDouble() < 0.01;
            double la = (pos ? 8 : -6) + 3 * r.nextGaussian(), lb = la + r.nextGaussian(), d = Math.abs(r.nextGaussian()) * (pos ? 0.2 : 1);
            X.add(new double[]{d, d * d, la, lb, Math.min(la, lb)});
            y.add(pos);
        }
        String[] names = {"d", "d2", "la", "lb", "min"};
        LogisticModel m = LogisticModel.fit(names, X, y, 1);
        double ll = m.meanLogLikelihood(X, y);
        assertTrue("log-likelihood " + ll, ll > -0.05);
        for (Object c : (java.util.List<?>) m.toJSON().get("coef")) assertTrue("standardized coefficient " + c, Math.abs(((Number) c).doubleValue()) < 100);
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

    /** scale-space features derived from the per-scale features: blob scale = argmax of the (already scale-normalized) laplacian, no second s² factor; maximum of the (stored scale-normalized) gaussian; values at the blob scale */
    @Test
    public void scaleSpaceFeatures() {
        bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable t = new bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable();
        t.names = new String[]{"L 1", "L 2", "G 1", "G 2", "blob scale 1,2"};
        // spot 0: L maximal at scale 1 (scale 2 would win with a second s² factor: 4 x 0.6 > 1); spot 1: L maximal at scale 2
        t.features = new float[][]{{1, 0.6f, 3, 1, 2}, {0.5f, 1, 2, 1.5f, 2}}; // stored blob scale (older version) is ignored
        assertArrayEquals(new double[]{1, 2}, t.column("blob scale 1,2"), 0);
        assertArrayEquals(new double[]{1, 1}, t.column("L scale-space max 1,2"), 1e-6);
        assertArrayEquals(new double[]{3, 2}, t.column("G scale-space max 1,2"), 1e-6); // stored values already scale-normalized
        assertArrayEquals(new double[]{3, 1.5}, t.column("G at blob scale 1,2"), 1e-6);
        assertTrue(t.has("G scale-space max 1,2"));
        assertFalse(t.has("G median scale-space max 1,2"));
        assertFalse(t.has("G scale-space max 1,3"));
    }

    /** hessian features: L, SI, Hgeo and Hratio at the center computed from the stored eigenvalues, Hratio median from SI median, region statistics not computed from those of the eigenvalues, scale-space maximum of the weak curvature, minimum of the weak curvature over the spot; log size from the size */
    @Test
    public void hessianFeatures() {
        bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable t = new bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable();
        t.names = new String[]{"Hs 1", "Hw 1", "Hs 2", "Hw 2", "Hs median 1", "Hw median 1", "SI median 1", "size"};
        // spot 0: round spot (Hs = Hw); spot 1: ridge at scale 1 (Hw = 0), round at scale 2; spot 2: dark round (Hs = Hw < 0)
        t.features = new float[][]{{2, 2, 1, 1, 1, 0.5f, -1, 10}, {3, 0, 2, 2, 1, 0, -0.5f, 1}, {-1, -1, -1, -1, 0, 0, 0.7f, 0}};
        assertArrayEquals(new double[]{4, 3, -2}, t.column("L 1"), 1e-6);
        assertArrayEquals(new double[]{-1, -0.5, 1}, t.column("SI 1"), 1e-6); // same convention as ImageFeatures.getShapeIndex
        assertArrayEquals(new double[]{2, 0, 0}, t.column("Hgeo 1"), 1e-6);
        assertArrayEquals(new double[]{1, 0, -1}, t.column("Hratio 1"), 1e-6);
        assertFalse(t.has("Hgeo median 1")); // pixel-wise: not computable from the medians of the eigenvalues
        assertArrayEquals(new double[]{1, 0, -1}, t.column("Hratio median 1"), 1e-6); // from SI median
        assertArrayEquals(new double[]{Math.log(10), 0, 0}, t.column(SpotFeatures.LOG_SIZE), 1e-6);
        assertFalse(SpotFeatures.isStoredInDataset(SpotFeatures.LOG_SIZE));
        assertArrayEquals(new double[]{1, 2, 1}, t.column("blob scale 1,2"), 0); // from L = Hs + Hw
        assertArrayEquals(new double[]{2, 2, -1}, t.column("Hw scale-space max 1,2"), 1e-6);
        assertArrayEquals(new double[]{1, 1, -1}, t.column("Hratio at blob scale 1,2"), 1e-6);
        assertFalse(t.has("L median 1")); // not computable from the medians of the eigenvalues
        assertFalse(t.has("Hgeo max 1"));
        // Hratio from the shape index: same as from the eigenvalues
        java.util.Random rd = new java.util.Random(1);
        int n = 200;
        t.names = new String[]{"Hs 1", "Hw 1"};
        t.features = new float[n][];
        for (int i = 0; i < n; ++i) {
            float a = (float) rd.nextGaussian(), b = (float) rd.nextGaussian();
            t.features[i] = new float[]{Math.max(a, b), Math.min(a, b)};
        }
        double[] si = t.column("SI 1"), hr = t.column("Hratio 1");
        t.names = new String[]{"SI median 1"};
        for (int i = 0; i < n; ++i) t.features[i] = new float[]{(float) si[i]};
        assertArrayEquals(hr, t.column("Hratio median 1"), 1e-3);
        // extreme statistics: minimum of the weak curvature, maximum of the strong curvature and Hgeo, no extreme Hratio
        SpotFeatures.Config c = new SpotFeatures.Config();
        c.eigenvalues = c.hessianProduct = c.hessianRatio = true;
        c.scales = new double[]{1, 2};
        java.util.List<String> names = java.util.Arrays.asList(SpotFeatures.featureNames(c));
        assertTrue(names.containsAll(java.util.Arrays.asList("Hw min 1", "Hs max 1", "Hgeo max 1", "Hratio median 1", "Hw min scale-space max 1,2")));
        assertFalse(names.contains("Hw max 1"));
        assertFalse(names.contains("Hratio max 1"));
        assertFalse(names.contains("Hratio max at blob scale 1,2"));
        assertTrue(SpotFeatures.isStoredInDataset("Hgeo median 1"));
        assertFalse(SpotFeatures.isStoredInDataset("Hgeo 1"));
        assertTrue(SpotFeatures.isStoredInDataset(SpotFeatures.SIZE));
    }

    /** transformed inputs (functions of features) and radial symmetry scale selection, computed from the stored per-scale features */
    @Test
    public void transformedInputs() {
        bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable t = new bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable();
        t.names = new String[]{"log size", "L 1", "L 2", "G 1", "G 2", "G max 1", "G max 2", "RS 1", "RS 2"};
        // spot 0: blob scale 1, RS scale 2; spot 1: blob scale 2, RS scale 2
        t.features = new float[][]{{2, 1, 0.6f, -3, 1, 4, 2, 0.5f, 1}, {3, 0.5f, 1, 2, 1.5f, 3, 2.5f, 0.2f, 0.8f}};
        assertArrayEquals(new double[]{0, Math.log(2)}, t.column("log(blob scale 1,2)"), 1e-6);
        assertArrayEquals(new double[]{-Math.log(4), Math.log(3)}, t.column("slog(G 1)"), 1e-6);
        assertArrayEquals(new double[]{9, 4}, t.column("sq(G 1)"), 1e-6);
        assertArrayEquals(new double[]{0, 0.5}, t.column("above(log size, 2.5)"), 1e-6);
        assertArrayEquals(new double[]{0.5, 0}, t.column("below(log size, 2.5)"), 1e-6);
        assertArrayEquals(new double[]{2, 3 - 2 * Math.log(2)}, t.column("diff(log size, log(blob scale 1,2), 2)"), 1e-6); // nested functions
        assertArrayEquals(new double[]{7, 1}, t.column("diff(G max 1, G 1)"), 1e-6);
        assertArrayEquals(new double[]{-3, 2}, t.column("prod(G 1, L scale-space max 1,2)"), 1e-6);
        assertArrayEquals(new double[]{2, 2}, t.column("RS scale 1,2"), 0);
        assertArrayEquals(new double[]{1, 1.5}, t.column("G at RS scale 1,2"), 1e-6);
        assertArrayEquals(new double[]{2, 2.5}, t.column("G max at RS scale 1,2"), 1e-6);
        assertArrayEquals(new double[]{Math.log(2), 0}, t.column("abs(diff(log(RS scale 1,2), log(blob scale 1,2)))"), 1e-6);
        assertArrayEquals(new double[]{0.6, 0.5}, t.column("L scale-space min 1,2"), 1e-6);
        assertArrayEquals(new double[]{2, 1}, t.column("G scale 1,2"), 0); // argmax of the (stored scale-normalized) gaussian at the center
        assertArrayEquals(new double[]{2, 3}, t.column("G max at G scale 1,2"), 1e-6);
        assertArrayEquals(new double[]{0.6, 0.5}, t.column("L at G scale 1,2"), 1e-6);
        assertTrue(t.has("diff(log size, log(blob scale 1,2), 2)"));
        assertFalse(t.has("log(blob scale 1,3)")); // L 3 not stored
        assertFalse(t.has("SI at RS scale 1,2"));
        // not functions: unknown operator, wrong number of arguments, constant first
        assertNull(SpotFeatures.function("exp(G 1)"));
        assertNull(SpotFeatures.function("above(G 1)"));
        assertNull(SpotFeatures.function("above(2, G 1)"));
        assertFalse(SpotFeatures.isStoredInDataset("log(blob scale 1,2)"));
        assertFalse(SpotFeatures.isStoredInDataset("RS scale 1,2"));
        assertEquals("above(log size, 2.5)", SpotFeatures.op(SpotFeatures.OP.above, SpotFeatures.LOG_SIZE, 2.5));
    }

    /** the curvatures sum to the laplacian of the spot segmenter (same normalization), so that L can be computed from them */
    /** noise of the maps predicted from a model of the correlation of the noise: white noise follows the theoretical scale factors (G and scale-normalized L: SD ∝ 1/s in 2D); correlated noise has a larger noise at small scales; deterministic */
    @Test
    public void noiseNormalization() {
        bacmman.image.SimpleImageProperties cal = new bacmman.image.SimpleImageProperties(1, 1, 1, 1, 1);
        SpotFeatures.NoiseNormalization white = new SpotFeatures.NoiseNormalization(new bacmman.processing.CorrelatedNoiseModel(1, 0.5), cal);
        SpotFeatures.NoiseNormalization corr = new SpotFeatures.NoiseNormalization(new bacmman.processing.CorrelatedNoiseModel(0, 1), cal);
        for (String m : new String[]{"G", "L"}) {
            assertEquals(m, 2, white.get(m, 2)[1] / white.get(m, 4)[1], 0.2);
            assertEquals(m, 0, white.get(m, 2)[0], 0);
            assertTrue(m, corr.get(m, 1)[1] > 1.2 * white.get(m, 1)[1]); // correlated noise: more noise in the maps than predicted for white noise
            assertEquals(m, white.get(m, 2)[1], new SpotFeatures.NoiseNormalization(new bacmman.processing.CorrelatedNoiseModel(1, 0.5), cal).get(m, 2)[1], 0); // deterministic
        }
        double[] rs = white.get("RS", 2);
        assertTrue(rs[0] > 0 && rs[1] > 0); // cube root of the radial symmetry: positive background level
    }

    @Test
    public void curvaturesSumToLaplacian() {
        bacmman.image.ImageFloat im = new bacmman.image.ImageFloat("", 31, 31, 1);
        for (int y = 0; y < 31; ++y) for (int x = 0; x < 31; ++x) im.setPixel(x, y, 0, (float) (Math.exp(-((x - 15) * (x - 15) + (y - 13.5) * (y - 13.5)) / 8.) + 0.3 * Math.exp(-((x - 5) * (x - 5)) / 2.)));
        for (double s : new double[]{1, 2.5}) {
            bacmman.image.Image[] h = bacmman.plugins.plugins.trackers.nested_spot_tracker.SpotFeatures.hessianCurvatures(im, s);
            bacmman.image.Image l = bacmman.plugins.plugins.segmenters.SpotSegmenter.computeLaplacian(im, s, s, true);
            for (int y = 2; y < 29; ++y) for (int x = 2; x < 29; ++x) {
                assertTrue(h[0].getPixel(x, y, 0) >= h[1].getPixel(x, y, 0) - 1e-6);
                assertEquals("scale " + s + " at " + x + "," + y, l.getPixel(x, y, 0), h[0].getPixel(x, y, 0) + h[1].getPixel(x, y, 0), 1e-4 + 1e-3 * Math.abs(l.getPixel(x, y, 0)));
            }
        }
    }

    /** training data table: binary round trip, features selected by name */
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
        double[][] f = r.spotFeatures(new String[]{"L median 2", "G median 1"});
        assertEquals(2, f[0].length);
        assertEquals(2, f[0][0], 0); // L median first
        assertEquals(5, f[2][1], 0);
        assertNull(r.group); // optional groups
        t.group = new int[]{0, 0, 7};
        t.dataset = new byte[]{0, 0, 1};
        t.datasetNames = new String[]{"a", "b"};
        t.write(bos = new java.io.ByteArrayOutputStream());
        r = bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable.read(new java.io.ByteArrayInputStream(bos.toByteArray()));
        assertArrayEquals(t.group, r.group);
        assertArrayEquals(t.dataset, r.dataset);
        assertArrayEquals(t.datasetNames, r.datasetNames);
        assertTrue(r.curatedLink[1]);
    }

    /** default dataset: available for the default settings and for other scales of the superset; the models fitted on it with the default settings are as good as the default models (in sample) */
    @Test
    public void fitOnDefaultDataset() {
        bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable table = GenericTracker.defaultDataset();
        assertNotNull("default dataset resource", table);
        GenericTracker t = new GenericTracker();
        ILPLinker l = new ILPLinker();
        ObjectSelection sel = l.getObjectSelection().setScore(ObjectSelection.SCORE.PROBABILITY_MODEL);
        LogisticSpotModel lsm = new LogisticSpotModel();
        sel.getModelParameter().setPlugin(lsm);
        t.setLinker(l);
        assertNull(t.defaultDatasetStatus(bacmman.processing.optimization.ModelFitting.TASK.OBJECT));
        LogisticModel fitted = t.fitOnDefaultDataset(bacmman.processing.optimization.ModelFitting.TASK.OBJECT);
        LogisticModel def = GenericTracker.defaultLogisticModel("default_spot_model.json");
        double[][] X = table.spotFeatures(fitted.names);
        java.util.List<double[]> Xl = java.util.Arrays.asList(X);
        java.util.List<Boolean> y = new java.util.ArrayList<>();
        for (boolean b : table.curated) y.add(b);
        LogisticModel defOrdered = new bacmman.processing.optimization.LogisticModelParameter("m", "").setModel(def).getModel(fitted.names);
        double aucFit = fitted.auc(Xl, y), aucDef = defOrdered.auc(Xl, y);
        System.out.println(String.format("default dataset: fitted AUC %.4f, default model AUC %.4f, log-likelihood %.4f vs %.4f", aucFit, aucDef, fitted.meanLogLikelihood(Xl, y), defOrdered.meanLogLikelihood(Xl, y)));
        assertEquals(aucDef, aucFit, 0.01);
        // other settings within the superset: available; outside: not available
        lsm.setFeatures(new LogisticSpotModel.TRANSFORM[]{LogisticSpotModel.TRANSFORM.GAUSSIAN, LogisticSpotModel.TRANSFORM.HESSIAN_SHAPE_INDEX}, new LogisticSpotModel.STATISTIC[]{LogisticSpotModel.STATISTIC.MEDIAN}, 1.5, 3.5);
        sel.getModelParameter().setPlugin(lsm);
        t.setLinker(l);
        assertNull(t.defaultDatasetStatus(bacmman.processing.optimization.ModelFitting.TASK.OBJECT));
        assertEquals(t.featureNames().length, t.fitOnDefaultDataset(bacmman.processing.optimization.ModelFitting.TASK.OBJECT).numFeatures());
        // feature missing from the default dataset: fallback model, fitted without it, usable
        lsm.setFeatures(new LogisticSpotModel.TRANSFORM[]{LogisticSpotModel.TRANSFORM.GAUSSIAN}, CENTER, 1.25, 2);
        sel.getModelParameter().setPlugin(lsm);
        t.setLinker(l);
        assertNull(t.defaultDatasetStatus(bacmman.processing.optimization.ModelFitting.TASK.OBJECT));
        LogisticModel fb = t.fitOnDefaultDataset(bacmman.processing.optimization.ModelFitting.TASK.OBJECT);
        assertEquals(t.featureNames().length - 3, fb.numFeatures()); // G 1.25, the scale-space maximum that depends on it and its signed log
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
        lsm.setFeatures(new LogisticSpotModel.TRANSFORM[]{LogisticSpotModel.TRANSFORM.GAUSSIAN}, CENTER, 1.25); // the model uses G 2
        assertNotNull(lsm.getModelStatus());
        assertFalse(mp.getParameter().isValid());
        // link model DISTANCE: fitted on the candidate links within the distances of the linker
        sel.setLinkModel(ObjectSelection.LINK_MODEL.DISTANCE);
        t.setLinker(l);
        assertNull(t.defaultDatasetStatus(bacmman.processing.optimization.ModelFitting.TASK.LINK));
        assertEquals(3, t.fitOnDefaultDataset(bacmman.processing.optimization.ModelFitting.TASK.LINK).numFeatures());
    }

    /** practical case: fewer scales and other transforms: the default model is not fitted (it uses features that are not computed), and it can be fitted on the default dataset (all the features are in it) */
    @Test
    public void scaleChange() {
        GenericTracker t = new GenericTracker();
        ILPLinker l = new ILPLinker();
        ObjectSelection sel = l.getObjectSelection().setScore(ObjectSelection.SCORE.PROBABILITY_MODEL);
        LogisticSpotModel lsm = new LogisticSpotModel().setFeatures(new LogisticSpotModel.TRANSFORM[]{LogisticSpotModel.TRANSFORM.GAUSSIAN, LogisticSpotModel.TRANSFORM.LAPLACIAN}, new LogisticSpotModel.STATISTIC[]{LogisticSpotModel.STATISTIC.CENTER, LogisticSpotModel.STATISTIC.MEDIAN}, 1, 1.5, 2);
        sel.getModelParameter().setPlugin(lsm);
        t.setLinker(l);
        assertNotNull(lsm.getModelStatus());
        assertTrue(lsm.getModelStatus(), lsm.getModelStatus().contains("G 4"));
        assertNull(t.defaultDatasetStatus(bacmman.processing.optimization.ModelFitting.TASK.OBJECT));
        LogisticModel m = t.fitOnDefaultDataset(bacmman.processing.optimization.ModelFitting.TASK.OBJECT);
        assertEquals(t.featureNames().length, m.numFeatures()); // all the features are in the default dataset
        assertTrue(java.util.Arrays.asList(m.names).contains("blob scale 1,1.5,2"));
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
