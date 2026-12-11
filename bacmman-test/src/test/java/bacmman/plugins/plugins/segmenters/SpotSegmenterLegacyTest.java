package bacmman.plugins.plugins.segmenters;

import bacmman.configuration.parameters.PluginParameter;
import bacmman.plugins.Segmenter;
import bacmman.utils.JSONUtils;
import org.json.simple.JSONObject;
import org.json.simple.JSONValue;
import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.*;

/**
 * Configurations of the former SpotSegmenter and SpotSegmenterRS (saved JSON of curated datasets) loaded into the unified {@link SpotSegmenter}
 */
public class SpotSegmenterLegacyTest {
    static {
        bacmman.plugins.PluginFactory.findPlugins("bacmman.plugins.plugins");
    }

    static final String SPOT_SEGMENTER = "{\"pluginName\": \"SpotSegmenter\", \"params\": [{\"Scale\": [2.5]}, {\"Smooth Scale\": [1]}, {\"Scale Z ratio\": 0.0}, {\"Laplacian Plane By Plane\": \"true\"}, {\"Min. Spot Size\": 5}, {\"Seed Laplacian Threshold\": 2.75}, {\"Propagation Threshold\": 2.0}, {\"Seed Threshold\": 1.6}, {\"Intensity normalization\": {\"action\": \"PER_CELL_CENTER_SCALE\", \"params\": [{\"Foreground Removal Thld\": {\"pluginName\": \"BackgroundThresholder\", \"params\": [{\"Sigma factor\": 6.5}, {\"Final Sigma factor\": 6.0}, {\"Iteration number\": 2}, {\"Starting value\": {\"pluginName\": \"NO SELECTION\"}}, {\"Symmetrical\": \"false\"}]}}]}}, {\"Quality Formula\": \"GL\"}, {\"Watershed Map\": \"LAPLACIAN\"}]}";
    static final String SPOT_SEGMENTER_RS = "{\"pluginName\": \"SpotSegmenterRS\", \"params\": [{\"Radial Symmetry Threshold\": {\"pluginName\": \"BackgroundThresholder\", \"params\": [{\"Sigma factor\": 3.0}, {\"Final Sigma factor\": 3.0}, {\"Iteration number\": 2}, {\"Starting value\": {\"pluginName\": \"NO SELECTION\"}}, {\"Symmetrical\": \"false\"}]}}, {\"Seed Threshold\": {\"pluginName\": \"BackgroundThresholder\", \"params\": [{\"Sigma factor\": 3.0}, {\"Final Sigma factor\": 3.0}, {\"Iteration number\": 2}, {\"Starting value\": {\"pluginName\": \"NO SELECTION\"}}, {\"Symmetrical\": \"false\"}]}}, {\"Intensity normalization\": {\"action\": \"GLOBAL\", \"params\": [{\"Foreground Removal Thld\": {\"pluginName\": \"BackgroundThresholder\", \"params\": [{\"Sigma factor\": 6.0}, {\"Final Sigma factor\": 6.0}, {\"Iteration number\": 2}, {\"Starting value\": {\"pluginName\": \"NO SELECTION\"}}, {\"Symmetrical\": \"false\"}]}}]}}, {\"Radial Symmetry Radii\": [1.0, 2.0, 3.0, 4.0]}, {\"Smooth globalScale\": 1.5}, {\"Local Max Image\": \"Gaussian\"}, {\"Max local radius\": {\"scaleXY\": 1.5, \"scaleZ\": 1.5, \"useImageCalibration\": \"false\"}}, {\"Typical sigma\": 2}, {\"Sigma Filter\": [1.0, 4.0]}, {\"Min Overlap %\": 20}, {\"Quality Formula\": \"sqGR\"}]}";

    static SpotSegmenter load(String json) {
        PluginParameter<Segmenter> pp = new PluginParameter<>("Segmentation algorithm", Segmenter.class, false);
        pp.initFromJSONEntry(JSONValue.parse(json));
        assertEquals("plugin name redirected", "SpotSegmenter", pp.getPluginName());
        return (SpotSegmenter) pp.instantiatePlugin();
    }

    static SpotSegmenter reload(SpotSegmenter s) {
        PluginParameter<Segmenter> pp = new PluginParameter<>("Segmentation algorithm", Segmenter.class, s, false);
        return load(((JSONObject) pp.toJSONEntry()).toJSONString());
    }

    @Test
    public void formerSpotSegmenter() {
        SpotSegmenter s = load(SPOT_SEGMENTER);
        assertEquals(SpotSegmenter.SECOND_MAP.LAPLACIAN, s.getSecondMap());
        assertEquals(SpotSegmenter.CONTOUR.PROPAGATION, s.getContour());
        assertEquals(SpotSegmenter.SEED_MAP.SECOND_MAP, s.getSeedMap());
        assertArrayEquals(new double[]{2.5}, s.getScale(), 1e-9);
        assertArrayEquals(new double[]{1}, s.getGaussianScale(), 1e-9);
        assertTrue(s.planeByPlane.getSelected());
        assertEquals(5, s.minSpotSize.getIntValue());
        assertEquals(2.75, s.laplacianThld.getDoubleValue(), 1e-9);
        assertEquals(2.0, s.propagationThld.getDoubleValue(), 1e-9);
        assertEquals(1.6, s.gaussianThld.getDoubleValue(), 1e-9);
        assertEquals(SpotSegmenter.NORMALIZATION.CENTER_SCALE, s.getNormalization());
        assertTrue("background estimation kept", s.normCond.toJSONEntry().toString().contains("6.5"));
        assertEquals(SpotSegmenter.QUALITY.sqGM, s.getQuality());
        assertTrue(isValid(s));
        // saved in the new format and reloaded: unchanged
        SpotSegmenter r = reload(s);
        assertTrue(Arrays.equals(s.getScale(), r.getScale()) && r.laplacianThld.getDoubleValue() == 2.75 && r.getQuality() == SpotSegmenter.QUALITY.sqGM && r.getNormalization() == SpotSegmenter.NORMALIZATION.CENTER_SCALE);
        assertTrue(r.normCond.toJSONEntry().toString().contains("6.5"));
    }

    /** the parameter already holds a SpotSegmenter (default plugin, e.g. segmenter of NestedSpotTracker) when the saved configuration is loaded: converted as well */
    @Test
    public void formerSpotSegmenterIntoExistingPlugin() {
        PluginParameter<Segmenter> pp = new PluginParameter<>("Segmentation algorithm", Segmenter.class, new SpotSegmenter(), false);
        pp.initFromJSONEntry(JSONValue.parse(SPOT_SEGMENTER));
        SpotSegmenter s = (SpotSegmenter) pp.instantiatePlugin();
        assertArrayEquals(new double[]{2.5}, s.getScale(), 1e-9);
        assertEquals(2.75, s.laplacianThld.getDoubleValue(), 1e-9);
        assertEquals(SpotSegmenter.NORMALIZATION.CENTER_SCALE, s.getNormalization());
        assertEquals(SpotSegmenter.QUALITY.sqGM, s.getQuality());
    }

    @Test
    public void formerSpotSegmenterVariants() {
        // saved before the quality and normalization parameters existed: GL and PER_CELL_CENTER_SCALE; gaussian watershed map; dropped per-frame normalization
        SpotSegmenter s = load("{\"pluginName\": \"SpotSegmenter\", \"params\": [{\"Scale\": [1.5, 2, 3]}, {\"Smooth Scale\": [1]}, {\"Seed Laplacian Threshold\": 2}, {\"Propagation Threshold\": 1.5}, {\"Seed Threshold\": 1.0}, {\"Watershed Map\": \"GAUSSIAN\"}]}");
        assertEquals(SpotSegmenter.QUALITY.sqGM, s.getQuality());
        assertEquals(SpotSegmenter.NORMALIZATION.CENTER_SCALE, s.getNormalization());
        assertEquals(SpotSegmenter.SEED_MAP.GAUSSIAN, s.getSeedMap());
        assertArrayEquals("range that contains the former scales", new double[]{1.5, 2, 2.5, 3}, s.getScale(), 1e-9);
        s = load("{\"pluginName\": \"SpotSegmenter\", \"params\": [{\"Scale\": [2]}, {\"Intensity normalization\": {\"action\": \"PER_FRAME_CENTER\"}}, {\"Quality Formula\": \"L\"}]}");
        assertEquals(SpotSegmenter.NORMALIZATION.CENTER, s.getNormalization());
        assertEquals(SpotSegmenter.QUALITY.M, s.getQuality());
    }

    @Test
    public void formerSpotSegmenterRS() {
        SpotSegmenter s = load(SPOT_SEGMENTER_RS);
        assertEquals(SpotSegmenter.SECOND_MAP.RADIAL_SYMMETRY, s.getSecondMap());
        assertEquals("former transform: sum of radii", SpotSegmenter.RADII_COMBINATION.SUM, s.getRadiiCombination());
        assertArrayEquals(new double[]{1, 2, 3, 4}, s.getRadii(), 1e-9);
        assertArrayEquals(new double[]{1.5}, s.getGaussianScale(), 1e-9);
        assertEquals("anisotropy of the former local max radius", 1, s.scaleZRatio.getDoubleValue(), 1e-9);
        assertEquals(SpotSegmenter.SEED_MAP.GAUSSIAN, s.getSeedMap());
        assertEquals(SpotSegmenter.CONTOUR.GAUSSIAN_FIT, s.getContour());
        assertFalse(s.planeByPlane.getSelected());
        assertEquals(2, s.typicalSigma.getDoubleValue(), 1e-9);
        assertArrayEquals(new double[]{1, 4}, s.sigmaRange.getValuesAsDouble(), 1e-9);
        assertEquals(20, s.minOverlap.getDoubleValue(), 1e-9);
        assertEquals("fixed by name: sqGR = sqrt(G x M)", SpotSegmenter.QUALITY.sqGM, s.getQuality());
        assertEquals(SpotSegmenter.NORMALIZATION.CENTER_SCALE_WINDOW, s.getNormalization());
        assertEquals("whole lineage", 0, s.slidingWindow.getIntValue());
        assertEquals("BackgroundThresholder: default value", 1, s.rsThld.getDoubleValue(), 1e-9);
        assertEquals(1.2, s.gaussianThld.getDoubleValue(), 1e-9);
        assertTrue(isValid(s));
        SpotSegmenter r = reload(s);
        assertEquals(SpotSegmenter.RADII_COMBINATION.SUM, r.getRadiiCombination());
        assertEquals(SpotSegmenter.CONTOUR.GAUSSIAN_FIT, r.getContour());
        assertEquals(SpotSegmenter.NORMALIZATION.CENTER_SCALE_WINDOW, r.getNormalization());
    }

    @Test
    public void formerSpotSegmenterRSVariants() {
        // constant thresholds, per-cell normalization, former max sigma, quality saved before the parameter (sqGR), former plugin name
        SpotSegmenter s = load("{\"pluginName\": \"SpotDetector\", \"params\": [{\"Radial Symmetry Threshold\": {\"pluginName\": \"ConstantValue\", \"params\": [{\"Value\": 0.3}]}}, {\"Seed Threshold\": {\"pluginName\": \"ConstantValue\", \"params\": [{\"Value\": 3}]}}, {\"Intensity normalization\": {\"action\": \"PER_CELL\"}}, {\"Radial Symmetry Radii\": [1, 2]}, {\"Smooth globalScale\": 1.5}, {\"Local Max Image\": \"RadialSymetry\"}, {\"Sigma Filter\": 3.5}]}");
        assertEquals(0.3, s.rsThld.getDoubleValue(), 1e-9);
        assertEquals(3, s.gaussianThld.getDoubleValue(), 1e-9);
        assertEquals(SpotSegmenter.NORMALIZATION.CENTER_SCALE, s.getNormalization());
        assertEquals(SpotSegmenter.SEED_MAP.SECOND_MAP, s.getSeedMap());
        assertEquals(3.5, s.sigmaRange.getValuesAsDouble()[1], 1e-9);
        assertEquals(SpotSegmenter.QUALITY.sqGM, s.getQuality());
        s = load("{\"pluginName\": \"SpotSegmenterRS\", \"params\": [{\"Intensity normalization\": {\"action\": \"PER_CELL_CENTER\"}}, {\"Radial Symmetry Radii\": [{\"Min\": 1}, {\"Max\": 2}, {\"Step\": 0.5}]}, {\"Radii Combination\": \"SCALE_SPACE\"}, {\"Smooth Scale\": [{\"Min\": 1}, {\"Max\": 2}, {\"Step\": 0.5}]}, {\"Quality Formula\": \"IR\"}]}");
        assertEquals(SpotSegmenter.NORMALIZATION.CENTER, s.getNormalization());
        assertEquals(SpotSegmenter.RADII_COMBINATION.SCALE_SPACE, s.getRadiiCombination());
        assertArrayEquals(new double[]{1, 1.5, 2}, s.getGaussianScale(), 1e-9);
        assertEquals(SpotSegmenter.QUALITY.IM, s.getQuality());
        assertTrue(isValid(s));
    }

    @Test
    public void defaultsAndValidity() {
        SpotSegmenter s = new SpotSegmenter();
        assertEquals(SpotSegmenter.SECOND_MAP.LAPLACIAN, s.getSecondMap());
        assertArrayEquals(new double[]{2}, s.getScale(), 1e-9);
        assertArrayEquals(new double[]{1}, s.getGaussianScale(), 1e-9);
        assertTrue(isValid(s));
        s.setQuality(SpotSegmenter.QUALITY.IM);
        assertFalse("fitted intensity requires gaussian fit", s.quality.isValid());
        s.setContour(SpotSegmenter.CONTOUR.GAUSSIAN_FIT);
        assertTrue(s.quality.isValid());
        // saved and reloaded
        s.setSecondMap(SpotSegmenter.SECOND_MAP.RADIAL_SYMMETRY).setScale(1, 3);
        SpotSegmenter r = reload(s);
        assertEquals(SpotSegmenter.SECOND_MAP.RADIAL_SYMMETRY, r.getSecondMap());
        assertArrayEquals("range that contains 1 and 3", new double[]{1, 3}, r.getRadii(), 1e-9);
        assertEquals(SpotSegmenter.QUALITY.IM, r.getQuality());
    }

    /** parameter optimization: the maps are cached with a key that ignores the optimized parameters (thresholds, contours, quality, normalization) and contains the map parameters */
    @Test
    public void mapCacheKey() {
        SpotSegmenter s = new SpotSegmenter();
        java.util.List<Object> k = s.mapParametersKey();
        s.setThresholdSeeds(5).setGaussianThld(3).setThresholdPropagation(1).setQuality(SpotSegmenter.QUALITY.sqGM).setNormalization(SpotSegmenter.NORMALIZATION.NONE).setContour(SpotSegmenter.CONTOUR.GAUSSIAN_FIT).setSeedMap(SpotSegmenter.SEED_MAP.GAUSSIAN);
        assertEquals("thresholds, quality, normalization, contours, seed map: same maps", k, s.mapParametersKey());
        assertNotEquals("scales", k, new SpotSegmenter().setScale(1, 2).mapParametersKey());
        assertNotEquals("smoothing scales", k, new SpotSegmenter().setGaussianScale(1.5).mapParametersKey());
        assertNotEquals("second map", k, new SpotSegmenter().setSecondMap(SpotSegmenter.SECOND_MAP.RADIAL_SYMMETRY).mapParametersKey());
    }

    static boolean isValid(SpotSegmenter s) {
        return Arrays.stream(s.getParameters()).allMatch(p -> p.isValid());
    }
}
