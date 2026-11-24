package bacmman.processing.spot_dnn;

import bacmman.image.ImageFloat;
import bacmman.utils.geom.Point;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class SpotCropExtractorTest {

    static ImageFloat gaussian(int size, double cx, double cy, double sigma, double bck, double amp) {
        ImageFloat im = new ImageFloat("g", size, size, 1);
        for (int y = 0; y < size; ++y) for (int x = 0; x < size; ++x) {
            double d2 = (x - cx) * (x - cx) + (y - cy) * (y - cy);
            im.setPixel(x, y, 0, bck + amp * Math.exp(-d2 / (2 * sigma * sigma)));
        }
        return im;
    }

    @Test
    public void testSubPixelCentering() {
        // sub-pixel center: the crop must be symmetric around its center (even crop size: center between the 2 middle pixels)
        double cx = 20.3, cy = 17.6;
        ImageFloat source = gaussian(40, cx, cy, 2, 10, 100);
        source.translate(5, 7, 0); // offset in the absolute landmark
        ImageFloat crop = new ImageFloat("crop", 16, 16, 1);
        SpotCropExtractor.sample(source, new Point(cx + 5, cy + 7), 10, 2, crop);
        // symmetry: crop(i, j) == crop(15 - i, j) (up to interpolation error)
        double maxAsym = 0, max = Double.NEGATIVE_INFINITY;
        for (int j = 0; j < 16; ++j) for (int i = 0; i < 16; ++i) {
            maxAsym = Math.max(maxAsym, Math.abs(crop.getPixel(i, j, 0) - crop.getPixel(15 - i, j, 0)));
            maxAsym = Math.max(maxAsym, Math.abs(crop.getPixel(i, j, 0) - crop.getPixel(i, 15 - j, 0)));
            max = Math.max(max, crop.getPixel(i, j, 0));
        }
        assertTrue("asymmetry: " + maxAsym + " / max " + max, maxAsym < 0.05 * max);
        // normalization: far from the spot, (bck - mean) / sd = 0
        assertEquals(0, crop.getPixel(0, 0, 0), 0.05);
        // max at the 4 central pixels
        assertTrue(crop.getPixel(7, 7, 0) > crop.getPixel(5, 7, 0));
    }

    @Test
    public void testOddCropCentered() {
        ImageFloat source = gaussian(30, 12, 9, 1.5, 0, 1);
        ImageFloat crop = new ImageFloat("crop", 15, 15, 1);
        SpotCropExtractor.sample(source, new Point(12, 9), 0, 1, crop);
        assertEquals(1, crop.getPixel(7, 7, 0), 1e-6); // integer center: exact value at the central pixel
    }

    @Test
    public void testMirror() {
        assertEquals(1, SpotCropExtractor.mirror(-1, 5));
        assertEquals(0, SpotCropExtractor.mirror(0, 5));
        assertEquals(3, SpotCropExtractor.mirror(5, 5));
        assertEquals(4, SpotCropExtractor.mirror(4, 5));
        assertEquals(0, SpotCropExtractor.mirror(8, 5));
        // crop near the border: no exception, mirrored values
        ImageFloat source = gaussian(10, 1, 1, 1, 0, 1);
        ImageFloat crop = new ImageFloat("crop", 16, 16, 1);
        SpotCropExtractor.sample(source, new Point(1, 1), 0, 1, crop);
        assertTrue(crop.getPixel(7, 7, 0) > 0);
    }

    @Test
    public void testTrainerInstantiation() {
        bacmman.plugins.plugins.docker_dl_trainers.SpotClassTraining t = new bacmman.plugins.plugins.docker_dl_trainers.SpotClassTraining().setCrop(16, 4);
        org.json.simple.JSONObject conf = (org.json.simple.JSONObject) t.getConfiguration().getPythonConfiguration();
        assertTrue(conf.containsKey("spot_parameters") && conf.containsKey("model_architecture"));
        // extraction parameters JSON round trip (export task)
        bacmman.plugins.plugins.docker_dl_trainers.SpotClassTraining t2 = new bacmman.plugins.plugins.docker_dl_trainers.SpotClassTraining();
        t2.getExtractionParameterGroup().initFromJSONEntry(t.getExtractionParameterGroup().toJSONEntry());
        assertEquals(16, t2.getCropSize());
        assertEquals(4, t2.getMargin());
    }
}
