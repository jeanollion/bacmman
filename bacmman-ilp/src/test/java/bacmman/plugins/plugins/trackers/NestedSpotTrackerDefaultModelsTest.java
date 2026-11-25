package bacmman.plugins.plugins.trackers;

import bacmman.processing.optimization.LogisticModel;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * The default spot and link probability models (resources of {@link NestedSpotTracker}) are found and match the default features
 */
public class NestedSpotTrackerDefaultModelsTest {
    @Test
    public void defaultModels() {
        NestedSpotTracker t = new NestedSpotTracker();
        String spot = t.spotModelJSON();
        assertNotNull("default spot model", spot);
        assertEquals(t.featureNames().length, LogisticModel.fromJSON(spot).numFeatures());
        for (NestedSpotTracker.LINK_FEATURE_SET set : new NestedSpotTracker.LINK_FEATURE_SET[]{NestedSpotTracker.LINK_FEATURE_SET.DISTANCE, NestedSpotTracker.LINK_FEATURE_SET.DISTANCE_PROBABILITY}) {
            t.linkFeatureSet.setSelectedEnum(set);
            String link = t.linkModelJSONValue();
            assertNotNull("default link model " + set, link);
            assertEquals(NestedSpotTracker.linkFeatureNames(set).length, LogisticModel.fromJSON(link).numFeatures());
        }
    }

    /** with a distance scale, the default models expect distances in units of the scale: at the reference scale their predictions are those of the stored models (distances in µm, maximal frame-to-frame distance 1 µm) */
    @Test
    public void defaultModelsFollowTheDistanceScale() {
        NestedSpotTracker t = new NestedSpotTracker();
        t.linker.setPlugin(new bacmman.plugins.plugins.linkers.ILPLinker());
        assertTrue(t.distanceScaled());
        double s = NestedSpotTracker.DEFAULT_MODEL_DISTANCE_SCALE;
        for (NestedSpotTracker.LINK_FEATURE_SET set : new NestedSpotTracker.LINK_FEATURE_SET[]{NestedSpotTracker.LINK_FEATURE_SET.DISTANCE, NestedSpotTracker.LINK_FEATURE_SET.DISTANCE_PROBABILITY}) {
            t.linkFeatureSet.setSelectedEnum(set);
            LogisticModel stored = LogisticModel.fromJSON(t.linkModelJSONValue()), scaled = t.parseModel(t.linkModelJSONValue(), true);
            for (double dMicron : new double[]{0.05, 0.3, 0.9}) {
                double[] x = new double[stored.numFeatures()], xs = new double[stored.numFeatures()];
                x[0] = dMicron; x[1] = dMicron * dMicron; x[2] = 1; // gap
                xs[0] = dMicron / s; xs[1] = Math.pow(dMicron / s, 2); xs[2] = 1;
                for (int k = 3; k < x.length; ++k) x[k] = xs[k] = 0.5 * k;
                assertEquals(set + " d=" + dMicron, stored.logit(x), scaled.logit(xs), 1e-9);
            }
        }
        LogisticModel stored = LogisticModel.fromJSON(t.spotModelJSON()), scaled = t.parseModel(t.spotModelJSON(), true);
        java.util.List<String> names = java.util.Arrays.asList(stored.names);
        double[] x = new double[stored.numFeatures()], xs = new double[stored.numFeatures()];
        for (int k = 0; k < x.length; ++k) x[k] = xs[k] = 0.1 * k;
        for (String n : new String[]{"previous distance", "next distance"}) {
            int k = names.indexOf(n);
            assertTrue(n, k >= 0);
            x[k] = 0.4;
            xs[k] = 0.4 / s;
        }
        assertEquals(stored.logit(x), scaled.logit(xs), 1e-9);
        // without distance scale (legacy configuration): the stored models are used as they are
        bacmman.plugins.plugins.linkers.ILPLinker legacy = new bacmman.plugins.plugins.linkers.ILPLinker();
        bacmman.configuration.parameters.GroupParameter linking = (bacmman.configuration.parameters.GroupParameter) java.util.Arrays.stream(legacy.getParameters()).filter(p -> p.getName().equals("Linking")).findAny().get();
        linking.getChildren().stream().filter(p -> p.getName().equals("Distance Scale")).forEach(p -> ((bacmman.configuration.parameters.NumberParameter<?>) p).setValue(0));
        t.linker.setPlugin(legacy);
        assertFalse(t.distanceScaled());
    }
}
