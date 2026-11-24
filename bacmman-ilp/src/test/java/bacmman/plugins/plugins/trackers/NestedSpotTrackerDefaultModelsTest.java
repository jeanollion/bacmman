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
}
