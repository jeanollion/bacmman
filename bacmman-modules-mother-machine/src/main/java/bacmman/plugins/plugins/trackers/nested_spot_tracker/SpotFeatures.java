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
 * Intensity features of spots (order: see {@link #featureNames}), normalized by the background intensity distribution of the bacterium that contains each spot (MEAN and SD, see {@link BackgroundEstimation}, e.g. MODE_FIT). No position feature. The transforms (gaussian, laplacian, hessian shape index) and the values (center and / or median over the spot) are set by a {@link Config}:
 * <ul>
 *     <li>reference values: median of the gaussian over the spot and maximal gaussian value at the smoothing scale (gaussian transform), median of the laplacian at the laplacian scale (laplacian transform)</li>
 *     <li>logarithm of the size of the spot</li>
 *     <li>blob scale: scale s at which the scale-normalized laplacian s² × L(s) at the center is maximal (laplacian transform)</li>
 *     <li>for each scale s: value of the transforms at the center ("G s", "L s", "SI s") and / or median over the spot ("G median s", "L median s", "SI median s"). SI: shape index of the hessian at scale s, 2/π atan((k2+k1)/(k2-k1)) with k1 &le; k2 its eigenvalues: -1 for a round bright spot, -0.5 for a bright ridge (elongated structure, e.g. border of a cell); independent of the intensity (not normalized)</li>
 * </ul>
 * Gaussian values are centered and scaled: (G - MEAN) / SD; laplacian values are scaled: L / SD. The default configuration (both transforms, center values) gives the features of the default spot model
 */
public class SpotFeatures {
    public static final String G_MEDIAN = "G median", L_MEDIAN = "L median", G_MAX = "G max", LOG_SIZE = "log size", BLOB_SCALE = "blob scale";

    /**
     * Which features are computed
     */
    public static class Config {
        public boolean gaussian = true, laplacian = true, hessian = false, center = true, median = false;
        public double[] scales = {1, 1.5, 2, 2.5, 3};
        public double gaussianScale = 1, laplacianScale = 2;
        public BackgroundEstimation background = new BackgroundEstimation().setMethod(BackgroundEstimation.METHOD.MODE_FIT);
    }

    static String fmt(double s) {
        return s == Math.rint(s) ? Integer.toString((int) s) : Double.toString(s);
    }

    public static String[] featureNames(Config c) {
        List<String> res = new ArrayList<>();
        if (c.gaussian) res.add(G_MEDIAN);
        if (c.laplacian) res.add(L_MEDIAN);
        if (c.gaussian) res.add(G_MAX);
        res.add(LOG_SIZE);
        if (c.laplacian) res.add(BLOB_SCALE);
        for (double s : c.scales) {
            if (c.center) {
                if (c.gaussian) res.add("G " + fmt(s));
                if (c.laplacian) res.add("L " + fmt(s));
                if (c.hessian) res.add("SI " + fmt(s));
            }
            if (c.median) {
                if (c.gaussian) res.add("G median " + fmt(s));
                if (c.laplacian) res.add("L median " + fmt(s));
                if (c.hessian) res.add("SI median " + fmt(s));
            }
        }
        return res.toArray(new String[0]);
    }

    /**
     * @param source image of the parent of the spots (e.g. pre-filtered image of a microchannel), with its offset in the absolute landmark
     * @param regions spots, in the absolute landmark
     * @param bacterium bacterium containing each spot (null: {@param defaultObject})
     * @return features of each region, see {@link #featureNames}
     */
    public static double[][] intensityFeatures(Image source, List<Region> regions, Function<Region, SegmentedObject> bacterium, SegmentedObject defaultObject, Config c) {
        int n = featureNames(c).length;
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
        Map<Double, Image> shapeIndex = new HashMap<>();
        Function<Double, Image> SI = s -> shapeIndex.computeIfAbsent(s, ss -> {
            Image im = bacmman.processing.ImageFeatures.getShapeIndex(source, ss, false);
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
                double[] m = c.background.getMeanAndSigma(crop, mask);
                if (!(m[1] > 0)) m[1] = 1;
                return m;
            });
            java.util.function.DoubleUnaryOperator nG = g -> (g - ms[0]) / ms[1], nL = l -> l / ms[1];
            Point p = r.getCenterOrGeomCenter().duplicate();
            p.translateRev(source);
            p.ensureWithinBounds(source.getBoundingBox().resetOffset());
            double z = p.numDimensions() > 2 ? p.get(2) : 0;
            int o = 0;
            if (c.gaussian) {
                double[] gq = BasicMeasurements.getQuantileValue(r, G.apply(c.gaussianScale), 0.5, 1);
                res[i][o++] = nG.applyAsDouble(gq[0]);
                if (c.laplacian) res[i][o++] = nL.applyAsDouble(BasicMeasurements.getQuantileValue(r, L.apply(c.laplacianScale), 0.5)[0]);
                res[i][o++] = nG.applyAsDouble(gq[1]);
            } else if (c.laplacian) res[i][o++] = nL.applyAsDouble(BasicMeasurements.getQuantileValue(r, L.apply(c.laplacianScale), 0.5)[0]);
            res[i][o++] = Math.log(Math.max(1, r.size()));
            int blobIdx = c.laplacian ? o++ : -1;
            double bestNL = Double.NEGATIVE_INFINITY, blobScale = Double.NaN;
            for (double s : c.scales) {
                double l = c.laplacian ? L.apply(s).getPixel(p.get(0), p.get(1), z) : Double.NaN;
                if (c.center) {
                    if (c.gaussian) res[i][o++] = nG.applyAsDouble(G.apply(s).getPixel(p.get(0), p.get(1), z));
                    if (c.laplacian) res[i][o++] = nL.applyAsDouble(l);
                    if (c.hessian) res[i][o++] = SI.apply(s).getPixel(p.get(0), p.get(1), z);
                }
                if (c.median) {
                    if (c.gaussian) res[i][o++] = nG.applyAsDouble(BasicMeasurements.getQuantileValue(r, G.apply(s), 0.5)[0]);
                    if (c.laplacian) res[i][o++] = nL.applyAsDouble(BasicMeasurements.getQuantileValue(r, L.apply(s), 0.5)[0]);
                    if (c.hessian) res[i][o++] = BasicMeasurements.getQuantileValue(r, SI.apply(s), 0.5)[0];
                }
                if (c.laplacian && s * s * l > bestNL) {
                    bestNL = s * s * l;
                    blobScale = s;
                }
            }
            if (blobIdx >= 0) res[i][blobIdx] = blobScale;
        }
        return res;
    }
}
