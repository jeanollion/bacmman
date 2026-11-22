package bacmman.processing.spot_dnn;

import bacmman.image.Image;
import bacmman.image.ImageFloat;
import bacmman.plugins.plugins.dl_engines.TF2engine;
import bacmman.utils.geom.Point;
import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Inference of a spot classifier exported by the python module spot_class (training_spotclass.py) with the TF2 engine: outputs logit (N,1,1,1) and vector (N,1,1,D) are read as 1x1 images.
 * Run with -Dspot.model=DIR (SavedModel trained on the synthetic dataset of spot_class/test_spot_class.py: gaussian spot = true, noise = false)
 */
public class DLSpotModelEngineTest {
    @Test
    public void testSyntheticModel() {
        String dir = System.getProperty("spot.model");
        Assume.assumeTrue("set -Dspot.model", dir != null && new File(dir, "saved_model.pb").exists());
        TF2engine engine = new TF2engine().setModelPath(dir);
        engine.setInputNumber(1).setOutputNumber(2);
        engine.init();
        Random r = new Random(0);
        int n = 20, S = 16;
        Image[][] input = new Image[n][];
        for (int i = 0; i < n; ++i) {
            boolean spot = i % 2 == 0;
            ImageFloat src = new ImageFloat("src", 40, 40, 1);
            for (int y = 0; y < 40; ++y) for (int x = 0; x < 40; ++x) {
                double v = r.nextGaussian();
                if (spot) v += 4 * Math.exp(-((x - 20.) * (x - 20.) + (y - 20.) * (y - 20.)) / (2 * 1.5 * 1.5));
                src.setPixel(x, y, 0, v);
            }
            ImageFloat crop = new ImageFloat("crop", S, S, 1);
            SpotCropExtractor.sample(src, new Point(20, 20), 0, 1, crop);
            input[i] = new Image[]{crop};
        }
        Image[][][] out = engine.process(input);
        assertEquals(2, out.length);
        assertEquals(n, out[0].length);
        assertEquals(1, out[0][0].length); // logit: 1 channel
        assertEquals(1, out[0][0][0].sizeX());
        int D = out[1][0].length;
        assertTrue("vector dimension: " + D, D > 0);
        double minSpot = Double.POSITIVE_INFINITY, maxNoise = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < n; ++i) {
            double l = out[0][i][0].getPixel(0, 0, 0);
            if (i % 2 == 0) minSpot = Math.min(minSpot, l); else maxNoise = Math.max(maxNoise, l);
        }
        System.out.println("vector dimension: " + D + ", min logit of spots: " + minSpot + ", max logit of noise: " + maxNoise);
        assertTrue("spots should have higher logits than noise: " + minSpot + " vs " + maxNoise, minSpot > maxNoise);
    }
}
