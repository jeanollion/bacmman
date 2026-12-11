package bacmman.plugins.plugins.segmenters;

import bacmman.data_structure.Region;
import bacmman.data_structure.RegionPopulation;
import bacmman.image.*;
import bacmman.processing.watershed.MultiScaleWatershedTransform;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Propagation relative to the peak (PEAK_FRACTION): the size of a spot does not depend on its brightness; fixed threshold: brighter spots are larger
 */
public class PeakFractionPropagationTest {

    static Image spots(double sigma, double... amplitudes) {
        ImageFloat im = new ImageFloat("", 30 * amplitudes.length, 30, 1);
        BoundingBox.loop(new SimpleBoundingBox(im), (x, y, z) -> {
            double v = 0;
            for (int i = 0; i < amplitudes.length; ++i) v += amplitudes[i] * Math.exp(-((x - 15 - 30 * i) * (x - 15 - 30 * i) + (y - 15) * (y - 15)) / (2 * sigma * sigma));
            im.setPixel(x, y, z, v);
        });
        return im;
    }

    static double[] sizes(Image map, int n, MultiScaleWatershedTransform.PropagationCriterion criterion) {
        ImageByte seeds = new ImageByte("", map);
        for (int i = 0; i < n; ++i) seeds.setPixel(15 + 30 * i, 15, 0, 1);
        RegionPopulation[] pops = MultiScaleWatershedTransform.watershed(new Image[]{map}, null, new ImageMask[]{seeds}, true, criterion, null);
        assertEquals(n, pops[0].getRegions().size());
        return pops[0].getRegions().stream().sorted((a, b) -> Double.compare(a.getBounds().xMin(), b.getBounds().xMin())).mapToDouble(Region::size).toArray();
    }

    @Test
    public void sizeIndependentOfBrightness() {
        double sigma = 2;
        Image L = SpotSegmenter.computeLaplacian(spots(sigma, 5, 50), sigma, sigma, true);
        double[] rel = sizes(L, 2, new MultiScaleWatershedTransform.RelativePropagation(0.5, 0, new double[]{SpotSegmenter.MAX_RADIUS_SCALE_FACTOR * sigma}));
        assertEquals("same size whatever the brightness", rel[0], rel[1], 0);
        // contour at half maximum of the Laplacian of a gaussian spot: (1 - u) exp(-u) = 0.5 with u = r² / (2 (σs² + σ²)), u ≈ 0.315: pixels with r² < 5.04
        int expected = 0;
        for (int dx = -5; dx <= 5; ++dx) for (int dy = -5; dy <= 5; ++dy) if (dx * dx + dy * dy < 2 * 0.315 * 2 * sigma * sigma) ++expected;
        assertEquals(expected, rel[0], 0);
        double t = 0.5 * L.getPixel(15, 15, 0); // half maximum of the dim spot
        double[] abs = sizes(L, 2, new MultiScaleWatershedTransform.ThresholdPropagationOnWatershedMap(t));
        assertTrue("fixed threshold: the bright spot is larger", abs[1] > 1.5 * abs[0]);
    }

    @Test
    public void radiusSafeguard() {
        double sigma = 2;
        Image G = spots(4, 50); // large spot, propagation on the intensity: limited by the radius
        double[] s = sizes(G, 1, new MultiScaleWatershedTransform.RelativePropagation(0.05, 0, new double[]{SpotSegmenter.MAX_RADIUS_SCALE_FACTOR * sigma}));
        double r = SpotSegmenter.MAX_RADIUS_SCALE_FACTOR * sigma;
        assertTrue("radius at most " + r, s[0] <= Math.PI * (r + 0.5) * (r + 0.5));
    }

    @Test
    public void peakFractionRequiresCenteredSeedMap() {
        SpotSegmenter s = new SpotSegmenter().setPropagationFraction(0.5);
        assertTrue("Laplacian seed map: centered", s.propagationLimit.isValid());
        s.setSeedMap(SpotSegmenter.SEED_MAP.GAUSSIAN);
        assertTrue("Gaussian of the centered intensity", s.propagationLimit.isValid());
        s.setNormalization(SpotSegmenter.NORMALIZATION.NONE);
        assertFalse("Gaussian of the raw intensity: not centered", s.propagationLimit.isValid());
        s.setScaleNormalization(SpotSegmenter.SCALE_NORMALIZATION.NOISE);
        assertFalse("NOISE with raw intensity: relative factors only, background level of the smallest scale kept", s.propagationLimit.isValid());
        s.setScaleNormalization(SpotSegmenter.SCALE_NORMALIZATION.AMPLITUDE);
        s.setThresholdPropagation(1);
        assertTrue("fixed threshold: always valid", s.propagationLimit.isValid());
    }
}
