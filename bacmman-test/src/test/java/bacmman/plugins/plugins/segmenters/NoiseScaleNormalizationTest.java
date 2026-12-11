package bacmman.plugins.plugins.segmenters;

import bacmman.image.*;
import org.junit.Test;

import java.util.Random;

import static org.junit.Assert.*;

/**
 * NOISE scale normalization: in noise units when the intensity is divided by its noise (CENTER_SCALE); otherwise relative to the smallest scale, so that thresholds keep the units of the intensity normalization
 */
public class NoiseScaleNormalizationTest {
    static final double[] SCALES = {1, 2, 3};

    static Image[] laplacians(double noiseSD) {
        Random r = new Random(1);
        ImageFloat im = new ImageFloat("", 200, 200, 1);
        BoundingBox.loop(new SimpleBoundingBox(im), (x, y, z) -> im.setPixel(x, y, z, noiseSD * r.nextGaussian()));
        Image[] maps = new Image[SCALES.length];
        for (int i = 0; i<SCALES.length; ++i) maps[i] = SpotSegmenter.computeLaplacian(im, SCALES[i], SCALES[i], true);
        return maps;
    }

    static double sd(Image im) {
        return Math.sqrt(im.stream().map(v -> v * v).average().getAsDouble() - Math.pow(im.stream().average().getAsDouble(), 2));
    }

    static Image[] normalize(SpotSegmenter.NORMALIZATION n, double noiseSD) {
        SpotSegmenter s = new SpotSegmenter().setNormalization(n).setScaleNormalization(SpotSegmenter.SCALE_NORMALIZATION.NOISE).setScale(SCALES);
        Image[] maps = laplacians(noiseSD);
        BlankMask mask = new BlankMask(maps[0]);
        s.noiseNormalize(maps, false, mask, mask);
        return maps;
    }

    @Test
    public void relativeToSmallestScale() {
        Image[] raw = laplacians(5);
        double sd0 = sd(raw[0]);
        assertTrue("scale-normalized Laplacian: noise differs between scales", sd(raw[2]) < 0.6 * sd0);
        Image[] maps = normalize(SpotSegmenter.NORMALIZATION.CENTER, 5);
        for (int i = 0; i<maps.length; ++i) assertEquals("scale "+SCALES[i]+": noise of the smallest scale", 1, sd(maps[i]) / sd0, 0.1);
    }

    @Test
    public void noiseUnits() {
        Image[] maps = normalize(SpotSegmenter.NORMALIZATION.CENTER_SCALE, 1); // intensity already in noise units
        for (int i = 0; i<maps.length; ++i) assertEquals("scale "+SCALES[i], 1, sd(maps[i]), 0.1);
    }
}
