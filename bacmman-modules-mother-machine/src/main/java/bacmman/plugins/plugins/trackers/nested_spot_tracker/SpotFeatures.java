package bacmman.plugins.plugins.trackers.nested_spot_tracker;

import bacmman.data_structure.Region;
import bacmman.data_structure.SegmentedObject;
import bacmman.image.Image;
import bacmman.image.ImageMask;
import bacmman.image.ImageMask2D;
import bacmman.measurement.BasicMeasurements;
import bacmman.plugins.plugins.segmenters.BackgroundEstimation;
import bacmman.plugins.plugins.segmenters.SpotSegmenter;
import bacmman.utils.geom.Point;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Intensity features of spots (order: see {@link #featureNames}), normalized by the background intensity distribution of the bacterium that contains each spot (MEAN and SD, see {@link BackgroundEstimation}, e.g. MODE_FIT). No position feature.
 * <ul>
 *     <li>for each scale s: gaussian and laplacian transforms of scale s at the center of the spot ("G s", "L s")</li>
 *     <li>at the reference scales: median of the gaussian and of the laplacian over the spot, maximal gaussian value over the spot</li>
 *     <li>logarithm of the size of the spot</li>
 *     <li>blob scale: scale s at which the scale-normalized laplacian s² × L(s) at the center is maximal</li>
 * </ul>
 * Gaussian values are centered and scaled: (G - MEAN) / SD; laplacian values are scaled: L / SD
 */
public class SpotFeatures {
    public static final String G_MEDIAN = "G median", L_MEDIAN = "L median", G_MAX = "G max", LOG_SIZE = "log size", BLOB_SCALE = "blob scale";
    /** features independent of the scales, first (fixed indices) */
    public static final String[] FIXED = {G_MEDIAN, L_MEDIAN, G_MAX, LOG_SIZE, BLOB_SCALE};

    static String fmt(double s) {
        return s == Math.rint(s) ? Integer.toString((int) s) : Double.toString(s);
    }

    public static String[] featureNames(double[] scales) {
        List<String> res = new ArrayList<>(java.util.Arrays.asList(FIXED));
        for (double s : scales) {
            res.add("G " + fmt(s));
            res.add("L " + fmt(s));
        }
        return res.toArray(new String[0]);
    }

    /**
     * @param source image of the parent of the spots (e.g. pre-filtered image of a microchannel), with its offset in the absolute landmark
     * @param regions spots, in the absolute landmark
     * @param bacterium bacterium containing each spot (null: {@param defaultObject})
     * @param scales scales (pixels) of the gaussian and laplacian values at the center
     * @param gaussianScale reference scale of the gaussian median and maximal values
     * @param laplacianScale reference scale of the laplacian median value
     * @return features of each region, see {@link #featureNames}
     */
    public static double[][] intensityFeatures(Image source, List<Region> regions, Function<Region, SegmentedObject> bacterium, SegmentedObject defaultObject, double[] scales, double gaussianScale, double laplacianScale, BackgroundEstimation background) {
        int n = 2 * scales.length + 5;
        double[][] res = new double[regions.size()][n];
        if (regions.isEmpty()) return res;
        Map<Double, Image> gauss = new HashMap<>(), lap = new HashMap<>();
        Function<Double, Image> G = s -> gauss.computeIfAbsent(s, ss -> {
            Image im = SpotSegmenter.computeGaussian(source, ss, SpotSegmenter.getScaleZ(ss, 0, source));
            im.resetOffset().translate(source);
            return im;
        });
        Function<Double, Image> L = s -> lap.computeIfAbsent(s, ss -> {
            Image im = SpotSegmenter.computeLaplacian(source, ss, SpotSegmenter.getScaleZ(ss, 0, source), true);
            im.resetOffset().translate(source);
            return im;
        });
        Map<SegmentedObject, double[]> meanSigma = new HashMap<>();
        for (int i = 0; i < regions.size(); ++i) {
            Region r = regions.get(i);
            SegmentedObject b = bacterium.apply(r);
            if (b == null) b = defaultObject;
            double[] ms = meanSigma.computeIfAbsent(b, bb -> {
                Image crop = source.getBoundingBox().sameBounds(bb.getBounds()) ? source : source.cropWithOffset(bb.getBounds());
                ImageMask mask = bb.getMask().sizeZ() != crop.sizeZ() ? new ImageMask2D(bb.getMask()) : bb.getMask();
                double[] m = background.getMeanAndSigma(crop, mask);
                if (!(m[1] > 0)) m[1] = 1;
                return m;
            });
            Point c = r.getCenterOrGeomCenter().duplicate();
            c.translateRev(source);
            c.ensureWithinBounds(source.getBoundingBox().resetOffset());
            double z = c.numDimensions() > 2 ? c.get(2) : 0;
            double bestNL = Double.NEGATIVE_INFINITY, blobScale = Double.NaN;
            for (int k = 0; k < scales.length; ++k) {
                double s = scales[k];
                double g = G.apply(s).getPixel(c.get(0), c.get(1), z), l = L.apply(s).getPixel(c.get(0), c.get(1), z);
                res[i][FIXED.length + 2 * k] = (g - ms[0]) / ms[1];
                res[i][FIXED.length + 2 * k + 1] = l / ms[1];
                if (s * s * l > bestNL) {
                    bestNL = s * s * l;
                    blobScale = s;
                }
            }
            int o = 0;
            double[] gq = BasicMeasurements.getQuantileValue(r, G.apply(gaussianScale), 0.5, 1);
            double lm = BasicMeasurements.getQuantileValue(r, L.apply(laplacianScale), 0.5)[0];
            res[i][o] = (gq[0] - ms[0]) / ms[1];
            res[i][o + 1] = lm / ms[1];
            res[i][o + 2] = (gq[1] - ms[0]) / ms[1];
            res[i][o + 3] = Math.log(Math.max(1, r.size()));
            res[i][o + 4] = blobScale;
        }
        return res;
    }
}
