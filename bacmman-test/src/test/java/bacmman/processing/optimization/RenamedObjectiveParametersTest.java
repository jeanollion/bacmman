package bacmman.processing.optimization;

import bacmman.configuration.parameters.NumberParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.PluginParameter;
import bacmman.plugins.SegmentationObjective;
import bacmman.plugins.plugins.optimization.SegmentationAccuracyObjective;
import bacmman.plugins.plugins.optimization.SpotDetectionObjective;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Parameters of the segmentation objectives renamed with terms familiar to biologists (sensitivity, specificity): configurations saved with the former names keep their values
 */
public class RenamedObjectiveParametersTest {
    static {
        bacmman.plugins.PluginFactory.findPlugins("bacmman.plugins.plugins");
    }

    static double value(PluginParameter<SegmentationObjective> pp, String name) {
        for (Parameter p : pp.getParameters()) if (p.getName().equals(name)) return ((NumberParameter<?>) p).getDoubleValue();
        throw new IllegalArgumentException(name);
    }

    @Test
    public void formerNamesAreLoaded() throws Exception {
        for (Class<?> c : new Class<?>[]{SpotDetectionObjective.class, SegmentationAccuracyObjective.class}) {
            String json = "{\"pluginName\":\"" + c.getSimpleName() + "\",\"params\":[{\"Miss Weight\":3.0},{\"False Positive Weight\":0.5},{\"Discrimination Weight\":2.0},{\"Retained Proportion\":0.8}]}";
            PluginParameter<SegmentationObjective> pp = new PluginParameter<>("Objective", SegmentationObjective.class, false);
            pp.initFromJSONEntry(new JSONParser().parse(json));
            assertEquals(c.getSimpleName(), 3, value(pp, "Sensitivity Weight"), 0);
            assertEquals(0.5, value(pp, "Specificity Weight"), 0);
            if (c == SegmentationAccuracyObjective.class) { // spot detection: replaced by Specificity Relaxation
                assertEquals(2, value(pp, "Quality Separation Weight"), 0);
                assertEquals(0.8, value(pp, "Quality Threshold Sensitivity"), 0);
            }
            // saved again: new names, loaded as is
            PluginParameter<SegmentationObjective> copy = new PluginParameter<>("Objective", SegmentationObjective.class, false);
            copy.initFromJSONEntry(new JSONParser().parse(((JSONObject) pp.toJSONEntry()).toJSONString()));
            assertEquals(3, value(copy, "Sensitivity Weight"), 0);
            assertEquals(0.5, value(copy, "Specificity Weight"), 0);
        }
    }
}
