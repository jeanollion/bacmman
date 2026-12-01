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
 *     <li>reference values: median of the gaussian over the spot ("G median s") and maximal gaussian value ("G max s") at the smoothing scale s (gaussian transform), median of the laplacian at the laplacian scale s ("L median s", laplacian transform). The scale is part of the name: a reference value is the same feature as the median value at the same scale</li>
 *     <li>logarithm of the size of the spot</li>
 *     <li>blob scale: scale s at which the scale-normalized laplacian s² × L(s) at the center is maximal (laplacian transform), among the feature scales (part of the name, e.g. "blob scale 1,1.5,2")</li>
 *     <li>for each scale s: value of the transforms at the center ("G s", "L s", "SI s") and / or median over the spot ("G median s", "L median s", "SI median s"). SI: shape index of the hessian at scale s, 2/π atan((k2+k1)/(k2-k1)) with k1 &le; k2 its eigenvalues: -1 for a round bright spot, -0.5 for a bright ridge (elongated structure, e.g. border of a cell); independent of the intensity (not normalized)</li>
 * </ul>
 * Gaussian values are centered and scaled: (G - MEAN) / SD; laplacian values are scaled: L / SD. The default configuration (both transforms, center values) gives the features of the default spot model.
 * All the settings that change the value of a feature are in its name, except the background estimation (see LogisticSpotModel#featureSettings): a feature with the same name has the same value whatever the other settings
 */
public class SpotFeatures {
    public static final String LOG_SIZE = "log size";

    /**
     * Which features are computed
     */
    public static class Config {
        public boolean gaussian = true, laplacian = true, hessian = false, center = true, median = false;
        public double[] scales = {1, 1.5, 2, 2.5, 3};
        public double gaussianScale = 1, laplacianScale = 2;
        public BackgroundEstimation background = new BackgroundEstimation().setMethod(BackgroundEstimation.METHOD.MODE_FIT);
    }

    public static String fmt(double s) {
        return s == Math.rint(s) ? Integer.toString((int) s) : Double.toString(s);
    }

    /** @return name of the median of the gaussian transform over the spot at scale {@param s} */
    public static String gMedian(double s) {
        return "G median " + fmt(s);
    }

    public static String lMedian(double s) {
        return "L median " + fmt(s);
    }

    /** @return name of the maximal value of the gaussian transform over the spot at scale {@param s} */
    public static String gMax(double s) {
        return "G max " + fmt(s);
    }

    /** @return name of the blob scale among the scales {@param scales} */
    public static String blobScale(double[] scales) {
        StringBuilder sb = new StringBuilder("blob scale ");
        for (int i = 0; i < scales.length; ++i) sb.append(i == 0 ? "" : ",").append(fmt(scales[i]));
        return sb.toString();
    }

    /** @return scales of a blob scale feature {@param name} (see {@link #blobScale}), null if it is not a blob scale feature */
    public static double[] blobScales(String name) {
        if (!name.startsWith("blob scale ")) return null;
        try {
            return java.util.Arrays.stream(name.substring("blob scale ".length()).split(",")).mapToDouble(Double::parseDouble).toArray();
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** @return name of the brightness reference of the spots: median gaussian value (or median laplacian value without gaussian transform) */
    public static String brightness(Config c) {
        return c.gaussian ? gMedian(c.gaussianScale) : lMedian(c.laplacianScale);
    }

    /** @return names of the features, without duplicates (e.g. a reference value and the median value at the same scale) */
    public static String[] featureNames(Config c) {
        java.util.LinkedHashSet<String> res = new java.util.LinkedHashSet<>();
        if (c.gaussian) res.add(gMedian(c.gaussianScale));
        if (c.laplacian) res.add(lMedian(c.laplacianScale));
        if (c.gaussian) res.add(gMax(c.gaussianScale));
        res.add(LOG_SIZE);
        if (c.laplacian) res.add(blobScale(c.scales));
        for (double s : c.scales) {
            if (c.center) {
                if (c.gaussian) res.add("G " + fmt(s));
                if (c.laplacian) res.add("L " + fmt(s));
                if (c.hessian) res.add("SI " + fmt(s));
            }
            if (c.median) {
                if (c.gaussian) res.add(gMedian(s));
                if (c.laplacian) res.add(lMedian(s));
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
        String[] names = featureNames(c);
        double[][] res = new double[regions.size()][names.length];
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
            Map<String, Double> v = new HashMap<>();
            if (c.gaussian) {
                double[] gq = BasicMeasurements.getQuantileValue(r, G.apply(c.gaussianScale), 0.5, 1);
                v.put(gMedian(c.gaussianScale), nG.applyAsDouble(gq[0]));
                v.put(gMax(c.gaussianScale), nG.applyAsDouble(gq[1]));
            }
            if (c.laplacian) v.put(lMedian(c.laplacianScale), nL.applyAsDouble(BasicMeasurements.getQuantileValue(r, L.apply(c.laplacianScale), 0.5)[0]));
            v.put(LOG_SIZE, Math.log(Math.max(1, r.size())));
            double bestNL = Double.NEGATIVE_INFINITY, blobScale = Double.NaN;
            for (double s : c.scales) {
                double l = c.laplacian ? L.apply(s).getPixel(p.get(0), p.get(1), z) : Double.NaN;
                if (c.center) {
                    if (c.gaussian) v.put("G " + fmt(s), nG.applyAsDouble(G.apply(s).getPixel(p.get(0), p.get(1), z)));
                    if (c.laplacian) v.put("L " + fmt(s), nL.applyAsDouble(l));
                    if (c.hessian) v.put("SI " + fmt(s), (double) SI.apply(s).getPixel(p.get(0), p.get(1), z));
                }
                if (c.median) {
                    if (c.gaussian) v.computeIfAbsent(gMedian(s), k -> nG.applyAsDouble(BasicMeasurements.getQuantileValue(r, G.apply(s), 0.5)[0]));
                    if (c.laplacian) v.computeIfAbsent(lMedian(s), k -> nL.applyAsDouble(BasicMeasurements.getQuantileValue(r, L.apply(s), 0.5)[0]));
                    if (c.hessian) v.put("SI median " + fmt(s), BasicMeasurements.getQuantileValue(r, SI.apply(s), 0.5)[0]);
                }
                if (c.laplacian && s * s * l > bestNL) {
                    bestNL = s * s * l;
                    blobScale = s;
                }
            }
            if (c.laplacian) v.put(blobScale(c.scales), blobScale);
            for (int k = 0; k < names.length; ++k) res[i][k] = v.get(names[k]);
        }
        return res;
    }
}
