package bacmman.plugins.plugins.segmenters;

import bacmman.configuration.parameters.ArrayNumberParameter;
import bacmman.configuration.parameters.ArrayNumberRangeParameter;
import bacmman.configuration.parameters.BoundedNumberParameter;
import bacmman.utils.JSONUtils;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.*;

/**
 * Radii of SpotSegmenterRS: a range of values (Min, Max, Step, {@link ArrayNumberRangeParameter}); configurations saved with an explicit list of radii ({@link ArrayNumberParameter}) are converted
 */
public class SpotSegmenterRSRadiiTest {
    static {
        bacmman.plugins.PluginFactory.findPlugins("bacmman.plugins.plugins");
    }

    static ArrayNumberParameter legacy(double... radii) {
        return new ArrayNumberParameter("Radial Symmetry Radii", 0, new BoundedNumberParameter("Radius", 1, 5, 1, null)).setValue(radii);
    }

    /** parameters of a configuration saved before: explicit list of radii */
    static JSONArray legacyConfiguration(double... radii) {
        JSONArray json = JSONUtils.toJSONArrayMap(Arrays.asList(new SpotSegmenterRS().getParameters()));
        for (Object o : json) {
            JSONObject e = (JSONObject) o;
            if (e.containsKey("Radial Symmetry Radii")) e.put("Radial Symmetry Radii", legacy(radii).toJSONEntry());
        }
        return json;
    }

    static double[] load(double... legacyRadii) {
        SpotSegmenterRS s = new SpotSegmenterRS();
        assertTrue(JSONUtils.fromJSONArrayMap(Arrays.asList(s.getParameters()), legacyConfiguration(legacyRadii)));
        return s.getRadii();
    }

    @Test
    public void defaultRadii() {
        assertArrayEquals(new double[]{1, 1.5, 2}, new SpotSegmenterRS().getRadii(), 1e-9);
    }

    @Test
    public void legacyJSON() {
        assertArrayEquals("evenly spaced: same radii", new double[]{1, 2, 3, 4}, load(1, 2, 3, 4), 1e-9);
        assertArrayEquals(new double[]{2, 4, 6}, load(2, 4, 6), 1e-9);
        assertArrayEquals("uneven: all the old radii are kept", new double[]{1, 2, 3, 4}, load(1, 2, 4), 1e-9);
        assertArrayEquals("single radius", new double[]{3}, load(3), 1e-9);
    }

    @Test
    public void fromArrayNumberParameter() {
        ArrayNumberRangeParameter r = new ArrayNumberRangeParameter("Radii", 1, 1, 2, 0.5, 0.5, null);
        r.setContentFrom(legacy(2, 3, 5));
        assertArrayEquals(new double[]{2, 3, 4, 5}, r.getArrayDouble(), 1e-9);
        assertTrue(r.sameContent(legacy(2, 3, 4, 5)));
        assertFalse(r.sameContent(legacy(2, 3, 5)));
    }

    @Test
    public void savedReloadedAndDuplicated() {
        SpotSegmenterRS s = new SpotSegmenterRS();
        s.radii.getMin().setValue(1.5);
        s.radii.getMax().setValue(3);
        SpotSegmenterRS r = new SpotSegmenterRS();
        assertTrue(JSONUtils.fromJSONArrayMap(Arrays.asList(r.getParameters()), JSONUtils.toJSONArrayMap(Arrays.asList(s.getParameters()))));
        assertArrayEquals(new double[]{1.5, 2, 2.5, 3}, r.getRadii(), 1e-9);
        assertArrayEquals(new double[]{1.5, 2, 2.5, 3}, s.radii.duplicate().getArrayDouble(), 1e-9);
    }

    @Test
    public void validity() {
        ArrayNumberRangeParameter r = new ArrayNumberRangeParameter("Radii", 1, 1, 2, 0.5, 0.5, null);
        assertTrue(r.isValid());
        r.getMax().setValue(2.5);
        r.getMin().setValue(2.5);
        assertTrue("one value", r.isValid());
        r.getMin().setValue(3);
        assertFalse("Min > Max: no value", r.isValid());
        assertEquals(0, r.getArrayDouble().length);
        assertFalse(r.duplicate().isValid());
    }

    /** an ArrayNumberParameter takes the values of a range: JSON, setContentFrom, sameContent */
    @Test
    public void arrayFromRange() {
        ArrayNumberRangeParameter range = new ArrayNumberRangeParameter("Radii", 1, 2, 5, 1, 0.5, null);
        ArrayNumberParameter fromJSON = legacy(1);
        fromJSON.initFromJSONEntry(range.toJSONEntry());
        assertArrayEquals(new double[]{2, 3, 4, 5}, fromJSON.getArrayDouble(), 1e-9);
        ArrayNumberParameter copy = legacy(1);
        copy.setContentFrom(range);
        assertArrayEquals(new double[]{2, 3, 4, 5}, copy.getArrayDouble(), 1e-9);
        assertTrue(copy.sameContent(range));
        assertFalse(legacy(2, 3).sameContent(range));
        // plain JSON of an array still works
        ArrayNumberParameter plain = legacy(1);
        plain.initFromJSONEntry(legacy(4, 6).toJSONEntry());
        assertArrayEquals(new double[]{4, 6}, plain.getArrayDouble(), 1e-9);
        // decimal values: kept if the array has decimal places
        ArrayNumberParameter decimal = new ArrayNumberParameter("Radii", 0, new BoundedNumberParameter("Radius", 1, 5, 0.5, null));
        decimal.setContentFrom(new ArrayNumberRangeParameter("Radii", 1, 1, 2, 0.5, 0.5, null));
        assertArrayEquals(new double[]{1, 1.5, 2}, decimal.getArrayDouble(), 1e-9);
    }
}
