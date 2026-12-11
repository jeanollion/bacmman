package bacmman.plugins.plugins.segmenters;

import bacmman.configuration.parameters.ArrayNumberParameter;
import bacmman.configuration.parameters.BoundedNumberParameter;
import bacmman.image.*;
import bacmman.processing.Filters;
import bacmman.utils.JSONUtils;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.DoubleStream;

import static org.junit.Assert.*;

/**
 * Scale-space spot detection of {@link SpotSegmenter} (Laplacian) and radial symmetry ({@link bacmman.processing.RadialSymmetryScaleSpace}): spots of different sizes are detected at different scales; scale normalizations
 */
public class SpotScaleSpaceTest {
    static {
        bacmman.plugins.PluginFactory.findPlugins("bacmman.plugins.plugins");
    }

    /** gaussian spots (x, y, σ, amplitude) on a zero background */
    static ImageFloat spots(int sizeX, int sizeY, double[]... spots) {
        ImageFloat im = new ImageFloat("", sizeX, sizeY, 1);
        BoundingBox.loop(new SimpleBoundingBox(im), (x, y, z) -> {
            double v = 0;
            for (double[] s : spots) v += s[3] * Math.exp(-((x - s[0]) * (x - s[0]) + (y - s[1]) * (y - s[1])) / (2 * s[2] * s[2]));
            im.setPixel(x, y, z, v);
        });
        return im;
    }

    static double[] range(double min, double max, double step) {
        int n = (int) Math.round((max - min) / step) + 1;
        return DoubleStream.iterate(min, d -> d + step).limit(n).toArray();
    }

    /** @return seeds as (x, y, scale) */
    static List<double[]> laplacianSeeds(Image image, double[] scales, double threshold) {
        List<ImageFloat> lap = Arrays.stream(scales).mapToObj(s -> (ImageFloat) SpotSegmenter.computeLaplacian(image, s, s, false)).collect(Collectors.toList());
        Image[] primarySPZ = Image.mergeImagesInZ(lap).toArray(new Image[0]);
        ImageByte[] seeds = SpotSegmenter.detectScaleSpaceSeeds(primarySPZ, new Image[0], scales, threshold, 0, new BlankMask(image));
        List<double[]> res = new ArrayList<>();
        BoundingBox.loop(new SimpleBoundingBox(seeds[0]), (x, y, sp) -> {
            if (seeds[0].getPixel(x, y, sp) != 0) res.add(new double[]{x, y, scales[sp], primarySPZ[0].getPixel(x, y, sp)});
        });
        return res;
    }

    static double[] closest(List<double[]> seeds, double x, double y) {
        return seeds.stream().min((a, b) -> Double.compare(Math.hypot(a[0] - x, a[1] - y), Math.hypot(b[0] - x, b[1] - y))).get();
    }

    @Test
    public void laplacianScaleSpace() {
        ImageFloat im = spots(90, 40, new double[]{20, 20, 1, 10}, new double[]{60, 20, 3, 10});
        List<double[]> seeds = laplacianSeeds(im, range(1, 4, 0.5), 1);
        assertEquals("one seed per spot: " + seeds.stream().map(Arrays::toString).collect(Collectors.toList()), 2, seeds.size());
        double[] small = closest(seeds, 20, 20), large = closest(seeds, 60, 20);
        assertEquals(20, small[0], 0.5);
        assertEquals(60, large[0], 0.5);
        // 2D scale-normalized laplacian: selected scale = σ of the spot, value √(2π) / 2 x amplitude at all sizes
        assertEquals(1, small[2], 1e-9);
        assertEquals(3, large[2], 1e-9);
        assertEquals(10 * Math.sqrt(2 * Math.PI) / 2, small[3], 0.3);
        assertEquals(10 * Math.sqrt(2 * Math.PI) / 2, large[3], 0.3);
    }

    @Test
    public void laplacianSmallScales() { // sampled derivative kernels are corrected: no response to a constant at small scale, scale selection down to 0.5
        ImageFloat flat = new ImageFloat("", 20, 20, 1);
        BoundingBox.loop(new SimpleBoundingBox(flat), (x, y, z) -> flat.setPixel(x, y, z, 5));
        Image lap = SpotSegmenter.computeLaplacian(flat, 0.5, 0.5, false);
        assertEquals(0, lap.getPixel(10, 10, 0), 1e-4);
        ImageFloat im = spots(40, 40, new double[]{20, 20, 0.75, 10});
        List<double[]> seeds = laplacianSeeds(im, new double[]{0.5, 0.75, 1, 1.5}, 1);
        assertEquals(1, seeds.size());
        assertEquals(0.75, seeds.get(0)[2], 1e-9);
    }

    @Test
    public void tieAcrossScalesGivesOneSeed() {
        // same value at all scales: a single seed (smallest scale)
        ImageFloat[] maps = new ImageFloat[3];
        for (int i = 0; i < maps.length; ++i) {
            maps[i] = new ImageFloat("", 9, 9, 1);
            maps[i].setPixel(4, 4, 0, 5);
        }
        Image[] spz = Image.mergeImagesInZ(Arrays.asList(maps)).toArray(new Image[0]);
        ImageByte[] seeds = SpotSegmenter.detectScaleSpaceSeeds(spz, new Image[0], new double[]{1, 2, 3}, 1, 0, new BlankMask(maps[0]));
        assertEquals(1, seeds[0].getPixel(4, 4, 0), 0);
        assertEquals(0, seeds[0].getPixel(4, 4, 1), 0);
        assertEquals(0, seeds[0].getPixel(4, 4, 2), 0);
    }

    @Test
    public void gaussianScaleNormalization() {
        // the normalized gaussian of a spot is maximal at σ = spot σ (2D: factor σ)
        ImageFloat im = spots(60, 60, new double[]{30, 30, 2, 1});
        double[] scales = range(1, 4, 0.5);
        double[] values = Arrays.stream(scales).map(s -> SpotSegmenter.computeGaussian(im, s, s).getPixel(30, 30, 0) * SpotSegmenter.gaussianScaleNormalization(s, 2)).toArray();
        int best = 0;
        for (int i = 1; i < values.length; ++i) if (values[i] > values[best]) best = i;
        assertEquals(2, scales[best], 1e-9);
        assertEquals(1, SpotSegmenter.gaussianScaleNormalization(1, 3), 1e-9); // unchanged at σ = 1
        assertEquals(Math.pow(2, 1.5), SpotSegmenter.gaussianScaleNormalization(2, 3), 1e-9);
    }

    @Test
    public void radialSymmetryScaleSpace() {
        ImageFloat im = spots(110, 50, new double[]{25, 25, 1.5, 10}, new double[]{75, 25, 3.5, 10});
        double[] radii = range(1, 5, 0.5);
        Image[] maps = Arrays.stream(radii).mapToObj(r -> bacmman.processing.RadialSymmetryScaleSpace.transform(im, r, 1, false)).toArray(Image[]::new);
        Image max = SpotSegmenter.maxOverScales(maps);
        Image[] spz = ((List<Image>) Image.mergeImagesInZ((List) Arrays.asList(maps))).toArray(new Image[0]);
        ImageByte[] seedsSPZ = SpotSegmenter.detectScaleSpaceSeeds(spz, new Image[0], radii, 3, 0, new BlankMask(im));
        List<double[]> seeds = new ArrayList<>();
        BoundingBox.loop(new SimpleBoundingBox(seedsSPZ[0]), (x, y, sp) -> {
            if (seedsSPZ[0].getPixel(x, y, sp) != 0) seeds.add(new double[]{x, y, radii[sp], maps[sp].getPixel(x, y, 0)});
        });
        assertEquals("one seed per spot: " + seeds.stream().map(Arrays::toString).collect(Collectors.toList()), 2, seeds.size());
        double[] small = closest(seeds, 25, 25), large = closest(seeds, 75, 25);
        assertEquals(25, small[0], 1);
        assertEquals(75, large[0], 1);
        assertTrue("small spot at a small radius: " + small[2], small[2] <= 2.5);
        assertTrue("large spot at a large radius: " + large[2], large[2] >= 3.5);
        // normalized: value ≈ amplitude whatever the size
        assertEquals(10, small[3], 3);
        assertEquals(10, large[3], 3);
    }
    // loading of former configurations: see SpotSegmenterLegacyTest and SpotSegmenterRSRadiiTest
}
