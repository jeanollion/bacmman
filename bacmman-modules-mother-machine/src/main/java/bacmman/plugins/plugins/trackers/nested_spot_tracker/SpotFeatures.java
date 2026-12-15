package bacmman.plugins.plugins.trackers.nested_spot_tracker;

import bacmman.data_structure.Region;
import bacmman.data_structure.SegmentedObject;
import bacmman.image.Image;
import bacmman.image.ImageMask;
import bacmman.image.ImageMask2D;
import bacmman.image.ImageProperties;
import bacmman.image.SimpleImageProperties;
import bacmman.processing.CorrelatedNoiseModel;
import bacmman.processing.ImageOperations;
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
 * Intensity features of spots in scale space (order: see {@link #featureNames}), normalized by the background intensity distribution of the bacterium that contains each spot (MEAN and SD, see {@link BackgroundEstimation}, e.g. MODE_FIT). No position feature, no reference scale: every statistic is computed at every scale.
 * <ul>
 *     <li>logarithm of the size of the spot (number of pixels; the size is stored in training datasets)</li>
 *     <li>blob scale: scale s at which the laplacian L(s) at the center is maximal (laplacian transform), among the feature scales (part of the name, e.g. "blob scale 1,1.5,2"). L is already scale-normalized (s² factor, see {@link SpotSegmenter#computeLaplacian}), so that its values are comparable between scales</li>
 *     <li>scale-space features (if {@link Config#scaleSpace}): for each statistic, maximum over the scales of the scale-normalized laplacian and gaussian ("L scale-space max 1,1.5,2", "G median scale-space max 1,1.5,2"...), and gaussian and shape index at the blob scale ("G at blob scale 1,1.5,2", "SI median at blob scale 1,1.5,2"...): non-linear functions of the per-scale values that a linear (logistic) model cannot compute, which adapt to the size of each spot</li>
 *     <li>for each scale s and each transform: value at the center ("G s", "L s", "SI s"), median over the spot ("G median s", "L median s", "SI median s") and maximum over the spot ("G max s", "L max s"), according to the statistics of the configuration. SI: shape index of the hessian at scale s, 2/π atan((k2+k1)/(k2-k1)) with k1 &le; k2 its eigenvalues (-1: round spot, -0.5: ridge); no maximum (not an intensity)</li>
 * </ul>
 * Hs, Hw: strong and weak curvature: eigenvalues of the scale-normalized hessian (same normalization as the laplacian, computed on each z-plane), with the sign of the laplacian (positive for a bright spot): Hs = -k1 &ge; Hw = -k2, Hs + Hw = L. Hw is large only if the intensity decreases in all directions (spot), not along a ridge (e.g. the border of a cell). The extreme statistic of Hw is its minimum over the spot ("Hw min s": the intensity must decrease in all directions everywhere in the spot), that of Hs its maximum.
 * Hgeo: geometric mean √(max(Hs, 0) max(Hw, 0)) (square root of the scale-normalized determinant of the hessian, positive only for bright blobs); Hratio: Hw / Hs in [-1, 1] (1: round spot, 0: ridge, -1: saddle or dark; -1 if Hs &le; 0), a non-increasing function of the shape index (no extreme statistic).
 * Region statistics (median, maximum, minimum) are computed pixel-wise, on the map of each feature (they cannot be computed from the region statistics of the eigenvalues); values at the center of L, SI, Hgeo and Hratio can be computed from Hs and Hw, Hratio median from SI median (see {@link #perScaleSources}).
 * RS: radial symmetry transform at the radius that matches a spot of scale s (see {@link #radialSymmetryRadius}).
 * Noise normalization: all intensity values are signal-to-noise ratios, comparable between scales and transforms (same principle as the NOISE scale normalization of the spot segmenter): the intensity is expressed in units of the background noise of the bacterium (u = (I - MEAN) / SD), and each map at each scale is divided by its own noise, predicted from the spatial correlation of the background noise (estimated on the bacteria of the whole parent track, see {@link NoiseNormalization}): G(s) / SD<sub>G</sub>(s) (maximal at the scale of the spot: matched filter), L(s) / SD<sub>L</sub>(s), and Hs, Hw, Hgeo also divided by SD<sub>L</sub>(s) (so that Hs + Hw = L); radial symmetry: (∛RS(s) - level) / SD (cube root: its background is very right-skewed). With white noise, SD<sub>G</sub> ∝ s<sup>-D/2</sup> and SD<sub>L</sub> is constant, but the noise of the pre-filtered images is spatially correlated, which changes the noise of the maps by up to 2 x, differently at each scale.
 * Findings (2026-12, SpotNoiseDiagnostic of the spot segmenter, see {@link CorrelatedNoiseModel}): the noise of the reference datasets is far from white (fluo151127, fluo160428: fully correlated at τ ≈ 0.65 px; 63ME121R: 80% white), and the predicted noise of the maps matches the tails of their background within ~10–20%.
 * All the settings that change the value of a feature are in its name, except the background estimation (see LogisticSpotModel#featureSettings): a feature with the same name has the same value whatever the other settings
 */
public class SpotFeatures {
    /** number of pixels (voxels) of the spot; "log size" is computed from it */
    public static final String SIZE = "size", LOG_SIZE = "log size";

    /**
     * Which features are computed
     */
    public static class Config {
        public boolean gaussian = true, laplacian = true, hessian = false, radialSymmetry = false, eigenvalues = false, hessianProduct = false, hessianRatio = false, center = true, median = true, max = true, scaleSpace = true;
        /** with {@link #scaleSpace} and {@link #gaussian}: signed logarithm of the gaussian scale-space maximum of each statistic ("slog(G scale-space max 1,1.5,2)"...), next to the maximum itself: together they give a saturating function of the signal-to-noise ratio of the spot */
        public boolean logGaussianMax = true;
        /** square of the log size ("sq(log size)"), next to the log size: penalizes both very small and very large objects */
        public boolean sizeSquare = true;
        public double[] scales = {1, 1.5, 2, 2.5, 3};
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

    public static String lMax(double s) {
        return "L max " + fmt(s);
    }

    static String scaleList(double[] scales) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < scales.length; ++i) sb.append(i == 0 ? "" : ",").append(fmt(scales[i]));
        return sb.toString();
    }

    public static final String BLOB_SCALE = "blob scale ", SCALE_SPACE_MAX = " scale-space max ", AT_BLOB_SCALE = " at blob scale ", RS_SCALE = "RS scale ", AT_RS_SCALE = " at RS scale ", SCALE_SPACE_MIN = " scale-space min ", G_SCALE = "G scale ", AT_G_SCALE = " at G scale ";

    /** @return name of the minimum over {@param scales} of the (scale-normalized) per-scale feature {@param base} */
    public static String scaleSpaceMin(String base, double[] scales) {
        return base + SCALE_SPACE_MIN + scaleList(scales);
    }

    /** @return name of the matched-filter scale among {@param scales}: scale at which the scale-normalized gaussian at the center (signal-to-noise ratio) is maximal */
    public static String gScale(double[] scales) {
        return G_SCALE + scaleList(scales);
    }

    /** @return name of the per-scale feature {@param base} at the matched-filter scale among {@param scales} */
    public static String atGScale(String base, double[] scales) {
        return base + AT_G_SCALE + scaleList(scales);
    }

    /** @return name of the radial symmetry scale among the scales {@param scales}: scale s at which the radial symmetry at the center RS(s) is maximal (consistent with the SCALE_SPACE radii combination of the spot segmenter) */
    public static String rsScale(double[] scales) {
        return RS_SCALE + scaleList(scales);
    }

    /** @return name of the per-scale feature {@param base} at the radial symmetry scale among {@param scales} */
    public static String atRSScale(String base, double[] scales) {
        return base + AT_RS_SCALE + scaleList(scales);
    }

    /**
     * Transformed inputs: functions of other features, so that the logistic model can use non-linear terms. Name: op(arg1, arg2...), each argument a feature name or a number (all the settings are in the name).
     * <ul>
     *     <li>log(x): natural logarithm (NaN if x &le; 0)</li>
     *     <li>slog(x): signed logarithm sign(x) log(1 + |x|), for heavy-tailed values that may be negative</li>
     *     <li>sq(x): x²</li>
     *     <li>above(x, a): max(0, x - a); below(x, a): max(0, a - x) (hinges)</li>
     *     <li>diff(x, y) = x - y; diff(x, y, k) = x - k y</li>
     *     <li>prod(x, y) = x y</li>
     *     <li>abs(x) = |x|</li>
     * </ul>
     */
    public enum OP {log, slog, sq, above, below, diff, prod, abs}

    public static String op(OP op, Object... args) {
        StringBuilder sb = new StringBuilder(op.name()).append('(');
        for (int i = 0; i < args.length; ++i) {
            if (i > 0) sb.append(", ");
            sb.append(args[i] instanceof Number ? fmt(((Number) args[i]).doubleValue()) : args[i].toString());
        }
        return sb.append(')').toString();
    }

    /** feature computed by a function ({@link OP}) of other features and constants */
    public static class FeatureFunction {
        public final OP op;
        /** feature names, null for constants */
        public final String[] features;
        public final double[] constants;

        FeatureFunction(OP op, String[] features, double[] constants) {
            this.op = op;
            this.features = features;
            this.constants = constants;
        }

        double compute(java.util.function.ToDoubleFunction<String> value) {
            double[] a = new double[features.length];
            for (int i = 0; i < a.length; ++i) a[i] = features[i] == null ? constants[i] : value.applyAsDouble(features[i]);
            switch (op) {
                case log: return a[0] > 0 ? Math.log(a[0]) : Double.NaN;
                case slog: return Math.signum(a[0]) * Math.log1p(Math.abs(a[0]));
                case sq: return a[0] * a[0];
                case above: return Math.max(0, a[0] - a[1]);
                case below: return Math.max(0, a[1] - a[0]);
                case diff: return a[0] - (a.length > 2 ? a[2] : 1) * a[1];
                case prod: return a[0] * a[1];
                case abs:
                default: return Math.abs(a[0]);
            }
        }
    }

    static final Map<OP, int[]> OP_ARITY = new HashMap<>(); // min, max number of arguments
    static {
        for (OP o : OP.values()) OP_ARITY.put(o, new int[]{1, 1});
        OP_ARITY.put(OP.above, new int[]{2, 2});
        OP_ARITY.put(OP.below, new int[]{2, 2});
        OP_ARITY.put(OP.diff, new int[]{2, 3});
        OP_ARITY.put(OP.prod, new int[]{2, 2});
    }

    /** @return the function {@param name}, null if it is not a function of features */
    public static FeatureFunction function(String name) {
        int p = name.indexOf('(');
        if (p <= 0 || !name.endsWith(")")) return null;
        OP op;
        try {
            op = OP.valueOf(name.substring(0, p));
        } catch (IllegalArgumentException e) {
            return null;
        }
        List<String> args = new ArrayList<>();
        int depth = 0, start = p + 1;
        for (int i = p + 1; i < name.length() - 1; ++i) {
            char ch = name.charAt(i);
            if (ch == '(') ++depth;
            else if (ch == ')') {
                if (--depth < 0) return null;
            } else if (depth == 0 && ch == ',' && name.charAt(i + 1) == ' ') { // scale lists have no space after commas
                args.add(name.substring(start, i));
                start = i + 2;
            }
        }
        if (depth != 0) return null;
        args.add(name.substring(start, name.length() - 1));
        int[] ar = OP_ARITY.get(op);
        if (args.size() < ar[0] || args.size() > ar[1]) return null;
        String[] f = new String[args.size()];
        double[] c = new double[args.size()];
        for (int i = 0; i < f.length; ++i) {
            try {
                c[i] = Double.parseDouble(args.get(i));
            } catch (NumberFormatException e) {
                f[i] = args.get(i);
            }
        }
        if (f[0] == null) return null; // first argument is a feature
        if ((op == OP.diff || op == OP.prod) && f[1] == null) return null;
        if ((op == OP.above || op == OP.below || (op == OP.diff && f.length > 2)) && f[f.length - 1] != null) return null;
        return new FeatureFunction(op, f, c);
    }

    /** @return name of the blob scale among the scales {@param scales} */
    public static String blobScale(double[] scales) {
        return BLOB_SCALE + scaleList(scales);
    }

    /** @param base per-scale feature without its scale, e.g. "G", "L median" (the feature at scale s is base + " " + s)
     * @return name of the maximum over {@param scales} of the scale-normalized feature {@param base} */
    public static String scaleSpaceMax(String base, double[] scales) {
        return base + SCALE_SPACE_MAX + scaleList(scales);
    }

    /** @return name of the per-scale feature {@param base} at the blob scale among {@param scales} */
    public static String atBlobScale(String base, double[] scales) {
        return base + AT_BLOB_SCALE + scaleList(scales);
    }

    /** feature derived from per-scale features: selected scale (argmax over the scales of a per-scale feature at the center: blob scale (L), radial symmetry scale (RS), matched-filter scale (G)), value at a selected scale, scale-space maximum or minimum */
    public static class Derived {
        public enum KIND {BLOB_SCALE, SCALE_SPACE_MAX, AT_BLOB_SCALE, RS_SCALE, AT_RS_SCALE, SCALE_SPACE_MIN, G_SCALE, AT_G_SCALE}
        public final KIND kind;
        /** per-scale feature (null for the blob scale and radial symmetry scale) */
        public final String base;
        public final double[] scales;

        Derived(KIND kind, String base, double[] scales) {
            this.kind = kind;
            this.base = base;
            this.scales = scales;
        }

        /** @return per-scale feature whose argmax over the scales is the selected scale: L for the blob scale, RS for the radial symmetry scale (null for the scale-space max) */
        String selector() {
            switch (kind) {
                case BLOB_SCALE:
                case AT_BLOB_SCALE: return "L";
                case RS_SCALE:
                case AT_RS_SCALE: return "RS";
                case G_SCALE:
                case AT_G_SCALE: return "G";
                default: return null;
            }
        }

        boolean isScale() {
            return kind == KIND.BLOB_SCALE || kind == KIND.RS_SCALE || kind == KIND.G_SCALE;
        }

        /** @return name of the per-scale feature at scale {@param s} */
        public String perScale(double s) {
            return (isScale() ? selector() : base) + " " + fmt(s);
        }

        /** @return names of the per-scale features the derived feature is computed from */
        public List<String> dependencies() {
            List<String> res = new ArrayList<>();
            String sel = selector();
            for (double s : scales) {
                if (sel != null) res.add(sel + " " + fmt(s));
                if (!isScale()) res.add(perScale(s));
            }
            return res.stream().distinct().collect(java.util.stream.Collectors.toList());
        }

        /**
         * @param perScale value of a per-scale feature (normalized by the background, see {@link SpotFeatures})
         * @param dimensions number of dimensions of the image (2 or 3), for the scale normalization of the gaussian
         * (the laplacian and the radial symmetry are already scale-normalized)
     * @return value of the derived feature, NaN if a per-scale value is not available
         */
        public double compute(java.util.function.ToDoubleFunction<String> perScale, int dimensions) {
            double best = Double.NEGATIVE_INFINITY, bs = Double.NaN;
            String sel = selector();
            if (sel != null) for (double s : scales) {
                double l = perScale.applyAsDouble(sel + " " + fmt(s)); // already scale-normalized; ties: smallest scale
                if (l > best) {
                    best = l;
                    bs = s;
                }
            }
            switch (kind) {
                case BLOB_SCALE:
                case RS_SCALE:
                case G_SCALE:
                default:
                    return bs;
                case AT_BLOB_SCALE:
                case AT_RS_SCALE:
                case AT_G_SCALE:
                    return Double.isNaN(bs) ? Double.NaN : perScale.applyAsDouble(perScale(bs));
                case SCALE_SPACE_MAX:
                    double max = Double.NEGATIVE_INFINITY;
                    for (double s : scales) {
                        double v = perScale.applyAsDouble(perScale(s));
                        if (Double.isNaN(v)) return Double.NaN;
                        if (v > max) max = v;
                    }
                    return max;
                case SCALE_SPACE_MIN:
                    double min = Double.POSITIVE_INFINITY;
                    for (double s : scales) {
                        double v = perScale.applyAsDouble(perScale(s));
                        if (Double.isNaN(v)) return Double.NaN;
                        if (v < min) min = v;
                    }
                    return min;
            }
        }
    }

    /** @return the derived feature {@param name}, null if it is not a derived feature */
    public static Derived derived(String name) {
        if (name.endsWith(")")) return null; // function
        try {
            if (name.startsWith(BLOB_SCALE)) return new Derived(Derived.KIND.BLOB_SCALE, null, parseScales(name.substring(BLOB_SCALE.length())));
            if (name.startsWith(RS_SCALE)) return new Derived(Derived.KIND.RS_SCALE, null, parseScales(name.substring(RS_SCALE.length())));
            if (name.startsWith(G_SCALE)) return new Derived(Derived.KIND.G_SCALE, null, parseScales(name.substring(G_SCALE.length())));
            int i = name.indexOf(AT_G_SCALE);
            if (i > 0) return new Derived(Derived.KIND.AT_G_SCALE, name.substring(0, i), parseScales(name.substring(i + AT_G_SCALE.length())));
            i = name.indexOf(SCALE_SPACE_MIN);
            if (i > 0) return new Derived(Derived.KIND.SCALE_SPACE_MIN, name.substring(0, i), parseScales(name.substring(i + SCALE_SPACE_MIN.length())));
            i = name.indexOf(AT_RS_SCALE);
            if (i > 0) return new Derived(Derived.KIND.AT_RS_SCALE, name.substring(0, i), parseScales(name.substring(i + AT_RS_SCALE.length())));
            i = name.indexOf(SCALE_SPACE_MAX);
            if (i > 0) return new Derived(Derived.KIND.SCALE_SPACE_MAX, name.substring(0, i), parseScales(name.substring(i + SCALE_SPACE_MAX.length())));
            i = name.indexOf(AT_BLOB_SCALE);
            if (i > 0) return new Derived(Derived.KIND.AT_BLOB_SCALE, name.substring(0, i), parseScales(name.substring(i + AT_BLOB_SCALE.length())));
        } catch (NumberFormatException e) {
            return null;
        }
        return null;
    }

    static double[] parseScales(String s) {
        double[] res = java.util.Arrays.stream(s.split(",")).mapToDouble(Double::parseDouble).toArray();
        if (res.length == 0) throw new NumberFormatException("no scale");
        return res;
    }

    public static final String H_STRONG = "Hs", H_WEAK = "Hw", H_GEO = "Hgeo", H_RATIO = "Hratio";

    /**
     * Features computed from other (non-derived) features:
     * <ul>
     *     <li>log size: from the size</li>
     *     <li>at the center: L = Hs + Hw, SI, Hgeo and Hratio from Hs and Hw</li>
     *     <li>Hratio median: from SI median (Hratio is a non-increasing function of SI, and the median commutes with monotone functions)</li>
     * </ul>
     * Other region statistics (median, max, min) of the laplacian, shape index and Hgeo are computed pixel-wise from the images: they cannot be computed from the region statistics of the eigenvalues
     * @return names of the features that feature {@param name} is computed from; null if it is not computed from other features
     */
    public static String[] perScaleSources(String name) {
        if (name.equals(LOG_SIZE)) return new String[]{SIZE};
        String[] t = name.split(" ");
        if (t.length < 2 || t.length > 3) return null;
        String stat = t.length == 3 ? " " + t[1] : "", sc = " " + t[t.length - 1];
        switch (t[0]) {
            case H_RATIO:
                if (stat.equals(" median")) return new String[]{"SI median" + sc};
                return stat.isEmpty() ? new String[]{H_STRONG + sc, H_WEAK + sc} : null;
            case H_GEO:
            case "L":
            case "SI":
                return stat.isEmpty() ? new String[]{H_STRONG + sc, H_WEAK + sc} : null;
            default:
                return null;
        }
    }

    /** @return Hratio = Hw / Hs (clipped to [-1, 1], -1 if Hs &le; 0) from the shape index {@param si} = -2/π atan((1 + r) / (1 - r)), r = Hw / Hs (see {@link #perScaleValue}) */
    static double hessianRatioFromShapeIndex(double si) {
        if (Double.isNaN(si)) return Double.NaN;
        if (si >= 0) return -1; // Hw / Hs &le; -1, or Hs &le; 0
        double t = Math.tan(-Math.PI / 2 * si); // (1 + r) / (1 - r) &ge; 0
        return Double.isInfinite(t) ? 1 : Math.max(-1, Math.min(1, (t - 1) / (t + 1)));
    }

    /** @return value of feature {@param name} (see {@link #perScaleSources}) from the values of its sources {@param src} (strong and weak curvatures hs &ge; hw, with the sign of the laplacian) */
    static double perScaleValue(String name, double... src) {
        if (name.equals(LOG_SIZE)) return Math.log(Math.max(1, src[0]));
        String t = name.substring(0, name.indexOf(' '));
        if (src.length == 1) return hessianRatioFromShapeIndex(src[0]); // Hratio median from SI median
        double hs = src[0], hw = src[1];
        switch (t) {
            case "L":
                return hs + hw;
            case "SI": // eigenvalues k1 = -hs <= k2 = -hw, see ImageFeatures.getShapeIndex
                return hs == hw && hs == 0 ? 0 : 2 / Math.PI * Math.atan(-(hs + hw) / (hs - hw));
            case H_GEO:
                return hessianGeo(hs, hw);
            case H_RATIO:
            default:
                return hs > 0 ? Math.max(-1, Math.min(1, hw / hs)) : -1;
        }
    }

    static double hessianGeo(double hs, double hw) {
        return Math.sqrt(Math.max(0, hs) * Math.max(0, hw));
    }

    /**
     * @param isBase whether a feature is available as such (stored, or computed from the images)
     * @return names of the available features that feature {@param name} is computed from, null if it cannot be computed. Scale-space features (blob scale...) are always computed from per-scale features, even when they are available
     */
    public static List<String> baseDependencies(String name, java.util.function.Predicate<String> isBase) {
        java.util.Set<String> res = new java.util.LinkedHashSet<>();
        return addDependencies(name, isBase, res) ? new ArrayList<>(res) : null;
    }

    static boolean addDependencies(String name, java.util.function.Predicate<String> isBase, java.util.Set<String> res) {
        FeatureFunction fun = function(name);
        if (fun != null) {
            for (String n : fun.features) if (n != null && !addDependencies(n, isBase, res)) return false;
            return true;
        }
        Derived d = derived(name);
        if (d != null) {
            for (String n : d.dependencies()) if (!addDependencies(n, isBase, res)) return false;
            return true;
        }
        if (isBase.test(name)) {
            res.add(name);
            return true;
        }
        String[] src = perScaleSources(name);
        if (src == null) return false;
        for (String n : src) if (!addDependencies(n, isBase, res)) return false;
        return true;
    }

    /**
     * @param isBase whether a feature is available as such (see {@link #baseDependencies})
     * @param base value of an available feature
     * @param dimensions number of dimensions of the image (scale normalization of the gaussian)
     * @return value of feature {@param name}, NaN if it cannot be computed
     */
    public static double value(String name, java.util.function.Predicate<String> isBase, java.util.function.ToDoubleFunction<String> base, int dimensions) {
        FeatureFunction fun = function(name);
        if (fun != null) return fun.compute(n -> value(n, isBase, base, dimensions));
        Derived d = derived(name);
        if (d != null) return d.compute(n -> value(n, isBase, base, dimensions), dimensions);
        if (isBase.test(name)) return base.applyAsDouble(name);
        String[] src = perScaleSources(name);
        if (src == null) return Double.NaN;
        double[] v = new double[src.length];
        for (int i = 0; i < v.length; ++i) v[i] = value(src[i], isBase, base, dimensions);
        return perScaleValue(name, v);
    }

    /** @return whether feature {@param name} is computed from images (not from other features) by {@link #intensityFeatures} */
    static boolean isComputedFromImages(String name) {
        if (derived(name) != null || function(name) != null || name.equals(LOG_SIZE)) return false;
        if (name.startsWith(H_RATIO + " ")) return false;
        if (name.startsWith(H_GEO + " ")) return name.split(" ").length == 3; // region statistics: pixel-wise; center: from Hs and Hw
        return true;
    }

    /** @return whether feature {@param name} is stored in a training dataset, i.e. it cannot be computed from other features (see {@link TrainingDataTable}) */
    public static boolean isStoredInDataset(String name) {
        return derived(name) == null && function(name) == null && perScaleSources(name) == null;
    }

    /**
     * Eigenvalues of the scale-normalized hessian, computed on each z-plane, with the sign of the laplacian
     * @return strong (largest) and weak curvatures
     */
    public static Image[] hessianCurvatures(Image source, double scale) {
        Function<Integer, Image> eig = i -> ImageOperations.applyPlaneByPlane(source, im -> {
            Image e = bacmman.processing.ImageFeatures.getHessian(im, scale, false)[i];
            return ImageOperations.affineOpMulAdd(e, e, -1, 0);
        });
        return new Image[]{eig.apply(1), eig.apply(0)}; // getHessian: sorted by decreasing value: -k1 (strong) is the opposite of the smallest
    }

    /** @return names of the region statistics (median and maximum of the gaussian and laplacian transforms over the spot) at every scale, then the log size: hand-crafted vector of a spot, used to compare two spots */
    public static String[] regionStatistics(Config c) {
        List<String> res = new ArrayList<>();
        for (double s : c.scales) {
            if (c.gaussian) {
                res.add(gMedian(s));
                res.add(gMax(s));
            }
            if (c.laplacian) {
                res.add(lMedian(s));
                res.add(lMax(s));
            }
        }
        res.add(LOG_SIZE);
        return res.toArray(new String[0]);
    }

    /** @return names of the features */
    public static String[] featureNames(Config c) {
        List<String> res = new ArrayList<>();
        res.add(LOG_SIZE);
        if (c.sizeSquare) res.add(op(OP.sq, LOG_SIZE));
        if (c.laplacian || c.eigenvalues) res.add(blobScale(c.scales));
        if (c.scaleSpace) res.addAll(scaleSpaceFeatures(c));
        for (double s : c.scales) {
            if (c.center) {
                if (c.gaussian) res.add("G " + fmt(s));
                if (c.laplacian) res.add("L " + fmt(s));
                if (c.hessian) res.add("SI " + fmt(s));
                if (c.radialSymmetry) res.add("RS " + fmt(s));
                addHessian(c, "", s, res);
            }
            if (c.median) {
                if (c.gaussian) res.add(gMedian(s));
                if (c.laplacian) res.add(lMedian(s));
                if (c.hessian) res.add("SI median " + fmt(s));
                if (c.radialSymmetry) res.add("RS median " + fmt(s));
                addHessian(c, " median", s, res);
            }
            if (c.max) {
                if (c.gaussian) res.add(gMax(s));
                if (c.laplacian) res.add(lMax(s));
                if (c.radialSymmetry) res.add("RS max " + fmt(s));
                addHessian(c, " max", s, res);
            }
        }
        return res.toArray(new String[0]);
    }

    /** @param stat "" (center), " median" or " max": extreme value over the spot, i.e. minimum for the weak curvature (its smallest value over the spot: the intensity must decrease in all directions everywhere in the spot), maximum otherwise. Hratio: no extreme value */
    static void addHessian(Config c, String stat, double s, List<String> res) {
        if (c.eigenvalues) {
            res.add(H_STRONG + stat + " " + fmt(s));
            res.add(H_WEAK + (stat.equals(" max") ? " min" : stat) + " " + fmt(s));
        }
        if (c.hessianProduct) res.add(H_GEO + stat + " " + fmt(s));
        if (c.hessianRatio && !stat.equals(" max")) res.add(H_RATIO + stat + " " + fmt(s));
    }

    /** @return names of the scale-space features (see {@link Config#scaleSpace}): for each statistic, maximum over the scales of the gaussian and laplacian, gaussian and shape index at the blob scale (needs the laplacian) */
    public static List<String> scaleSpaceFeatures(Config c) {
        List<String> res = new ArrayList<>();
        if (c.scales.length < 2) return res;
        List<String> stats = new ArrayList<>();
        if (c.center) stats.add("");
        if (c.median) stats.add(" median");
        if (c.max) stats.add(" max");
        for (String st : stats) {
            if (c.gaussian) res.add(scaleSpaceMax("G" + st, c.scales));
            if (c.gaussian && c.logGaussianMax) res.add(op(OP.slog, scaleSpaceMax("G" + st, c.scales)));
            if (c.laplacian) {
                res.add(scaleSpaceMax("L" + st, c.scales));
                if (c.gaussian) res.add(atBlobScale("G" + st, c.scales));
                if (c.hessian && !st.equals(" max")) res.add(atBlobScale("SI" + st, c.scales));
            }
            if (c.radialSymmetry) res.add(scaleSpaceMax("RS" + st, c.scales)); // already scale-normalized
            if (c.eigenvalues) res.add(scaleSpaceMax(H_WEAK + (st.equals(" max") ? " min" : st), c.scales)); // already scale-normalized
            if (c.hessianProduct) res.add(scaleSpaceMax(H_GEO + st, c.scales));
            if (c.hessianRatio && (c.laplacian || c.eigenvalues) && !st.equals(" max")) res.add(atBlobScale(H_RATIO + st, c.scales)); // scale-invariant: at the scale of the spot
        }
        return res;
    }

    /**
     * @param names features to compute, among {@link #featureNames} and {@link #regionStatistics} of {@param c} (scales and transforms of {@param c})
     * @see #intensityFeatures(Image, List, Function, SegmentedObject, Config)
     */
    public static double[][] intensityFeatures(Image source, List<Region> regions, Function<Region, SegmentedObject> bacterium, SegmentedObject defaultObject, Config c, String[] names) {
        return compute(source, regions, bacterium, defaultObject, c, names, null);
    }

    /**
     * @param noise noise of the maps (estimated on the whole parent track, see {@link NoiseEstimation}); null: estimated on the bacteria of {@param regions}
     * @see #intensityFeatures(Image, List, Function, SegmentedObject, Config)
     */
    public static double[][] intensityFeatures(Image source, List<Region> regions, Function<Region, SegmentedObject> bacterium, SegmentedObject defaultObject, Config c, String[] names, NoiseNormalization noise) {
        return compute(source, regions, bacterium, defaultObject, c, names, noise);
    }

    /**
     * Noise of the maps of the features (gaussian, laplacian / hessian, radial symmetry) at each scale, in units of the background noise of the intensity: predicted from a model of the spatial correlation of the background noise ({@link CorrelatedNoiseModel}, empirical correlation, as the NOISE scale normalization of the spot segmenter), by computing the maps on simulated noise of unit SD.
     * The noise of the intensity is often spatially correlated (e.g. after the pre-filters): a white-noise prediction (theoretical scale factors σ<sup>D/2</sup>, σ²) of the noise of the maps is then wrong by up to 2 x, differently at each scale.
     */
    public static class NoiseNormalization {
        public final CorrelatedNoiseModel model;
        final ImageProperties calibration;
        final Map<String, double[]> cache = new HashMap<>();

        public NoiseNormalization(CorrelatedNoiseModel model, ImageProperties calibration) {
            this.model = model;
            this.calibration = new SimpleImageProperties(calibration);
        }

        /**
         * @param map "G", "L" (also used for the hessian eigenvalues: Hs + Hw = L) or "RS" (cube root)
         * @return background level and SD of map {@param map} at scale {@param scale}, computed on simulated noise of unit SD
         */
        public double[] get(String map, double scale) {
            String key = map + " " + fmt(scale);
            synchronized (cache) {
                double[] res = cache.get(key);
                if (res != null) return res;
            }
            double[] res = predict(map, scale);
            synchronized (cache) {
                cache.put(key, res);
            }
            return res;
        }

        double[] predict(String map, double scale) {
            double extent = "RS".equals(map) ? radialSymmetryRadius(scale) : scale;
            int margin = (int) Math.ceil(4 * extent) + 5, size = Math.max(128, 2 * margin + 96);
            Image sim = model.simulate(size, size, calibration.sizeZ(), calibration, new java.util.Random(0));
            Image m;
            switch (map) {
                case "G": m = SpotSegmenter.computeGaussian(sim, scale, SpotSegmenter.getScaleZ(scale, 0, sim)); break;
                case "L": m = SpotSegmenter.computeLaplacian(sim, scale, SpotSegmenter.getScaleZ(scale, 0, sim), true); break;
                case "RS": m = radialSymmetry(sim, scale); break;
                default: throw new IllegalArgumentException("Unknown map: " + map);
            }
            int n = size - 2 * margin, nz = sim.sizeZ();
            double[] v = new double[n * n * nz];
            int i = 0;
            for (int z = 0; z < nz; ++z) for (int y = margin; y < size - margin; ++y) for (int x = margin; x < size - margin; ++x) v[i++] = noiseTransform(map, m.getPixel(x, y, z));
            return noiseLevel(v, "RS".equals(map));
        }
    }

    /** cube root for the radial symmetry (its background distribution is very right-skewed, the cube root makes it close to a gaussian), identity otherwise */
    static double noiseTransform(String map, double u) {
        return "RS".equals(map) ? Math.cbrt(u) : u;
    }

    /**
     * @param values map computed on pure noise
     * @param upperSide (right-skewed values) background level: median; SD: root mean square of the values above the median
     * @return background level and SD
     */
    static double[] noiseLevel(double[] values, boolean upperSide) {
        if (upperSide) {
            double med = bacmman.utils.ArrayUtil.median(values.clone());
            double s2 = 0; int n = 0;
            for (double v : values) if (v > med) {s2 += (v - med) * (v - med); ++n;}
            return new double[]{med, n == 0 ? 1 : Math.sqrt(s2 / n)};
        }
        double m = 0, s2 = 0;
        for (double v : values) m += v;
        m /= values.length;
        for (double v : values) s2 += (v - m) * (v - m);
        return new double[]{0, Math.sqrt(s2 / values.length)};
    }

    /**
     * Estimation of the spatial correlation of the background noise of the intensity, pooled over bacteria (e.g. all the bacteria of a parent track): pixels within 3 SD of the background level of each bacterium (spots excluded)
     */
    public static class NoiseEstimation {
        final CorrelatedNoiseModel.Accumulator acc = new CorrelatedNoiseModel.Accumulator();
        final BackgroundEstimation background;
        ImageProperties calibration;

        public NoiseEstimation(BackgroundEstimation background) {
            this.background = background;
        }

        /** @param source image that contains the bacterium (absolute landmark) */
        public NoiseEstimation add(Image source, SegmentedObject bacterium) {
            if (source == null || bacterium == null) return this;
            synchronized (this) {
                if (calibration == null) calibration = new SimpleImageProperties(source);
            }
            Image crop = source.getBoundingBox().sameBounds(bacterium.getBounds()) ? source : source.cropWithOffset(bacterium.getBounds());
            ImageMask mask = bacterium.getMask().sizeZ() != crop.sizeZ() ? new ImageMask2D(bacterium.getMask()) : bacterium.getMask();
            double[] ms = background.getMeanAndSigma(crop, mask);
            acc.add(crop, mask, ms[0], ms[1], 3);
            return this;
        }

        /** @return noise normalization of the maps; white noise if no background pixel */
        public NoiseNormalization get() {
            CorrelatedNoiseModel m = acc.empirical();
            if (m == null) m = new CorrelatedNoiseModel(1, 0.5);
            return new NoiseNormalization(m, calibration == null ? new SimpleImageProperties(1, 1, 1, 1, 1) : calibration);
        }
    }

    /**
     * @param source image of the parent of the spots (e.g. pre-filtered image of a microchannel), with its offset in the absolute landmark
     * @param regions spots, in the absolute landmark
     * @param bacterium bacterium containing each spot (null: {@param defaultObject})
     * @return features of each region, see {@link #featureNames}
     */
    public static double[][] intensityFeatures(Image source, List<Region> regions, Function<Region, SegmentedObject> bacterium, SegmentedObject defaultObject, Config c) {
        return compute(source, regions, bacterium, defaultObject, c, featureNames(c), null);
    }

    /**
     * Radius of the radial symmetry transform that matches a gaussian spot of standard deviation {@param scale}: the gradient (at scale g = 0.5 r, see {@link bacmman.processing.RadialSymmetryScaleSpace#gradientScale}) of the spot is maximal at distance √(s² + g²) = r, thus r = s / √0.75 (at least 1); inverse of {@link bacmman.processing.RadialSymmetryScaleSpace#matchedSpotScale}
     */
    public static double radialSymmetryRadius(double scale) {
        return Math.max(1, scale / Math.sqrt(0.75));
    }

    /**
     * Radial symmetry transform of {@param source} at the radius that matches spots of scale {@param scale} (see {@link #radialSymmetryRadius}), scale-normalized (see {@link bacmman.processing.RadialSymmetryScaleSpace#transform}): values at different radii are comparable, a spot gets about its amplitude at the radius that fits it best
     */
    public static Image radialSymmetry(Image source, double scale) {
        return bacmman.processing.RadialSymmetryScaleSpace.transform(source, radialSymmetryRadius(scale), source.getScaleXY() / source.getScaleZ(), false);
    }

    static double[][] compute(Image source, List<Region> regions, Function<Region, SegmentedObject> bacterium, SegmentedObject defaultObject, Config c, String[] names, NoiseNormalization noise) {
        java.util.Set<String> needed = new java.util.HashSet<>();
        for (String n : names) {
            List<String> deps = baseDependencies(n, SpotFeatures::isComputedFromImages);
            if (deps != null) needed.addAll(deps);
        }
        java.util.Set<Double> scales = new java.util.TreeSet<>();
        for (double s : c.scales) scales.add(s);
        for (String n : needed) { // scales of the needed features (may differ from the scales of the configuration)
            String[] t = n.split(" ");
            if (t.length >= 2) try {
                scales.add(Double.parseDouble(t[t.length - 1]));
            } catch (NumberFormatException e) {}
        }
        int dimensions = source.sizeZ() > 1 ? 3 : 2;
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
        Map<Double, Image[]> curv = new HashMap<>();
        Function<Double, Image[]> H = s -> curv.computeIfAbsent(s, ss -> {
            Image[] im = hessianCurvatures(source, ss);
            for (Image i : im) i.resetOffset().translate(source);
            return im;
        });
        Map<Double, Image> hGeo = new HashMap<>();
        Function<Double, Image> HGeo = s -> hGeo.computeIfAbsent(s, ss -> {
            Image[] h = H.apply(ss);
            Image geo = h[0].duplicate();
            for (int zz = 0; zz < geo.sizeZ(); ++zz) for (int xy = 0; xy < geo.sizeXY(); ++xy) geo.setPixel(xy, zz, hessianGeo(h[0].getPixel(xy, zz), h[1].getPixel(xy, zz)));
            return geo;
        });
        Map<Double, Image> rs = new HashMap<>();
        Function<Double, Image> RS = s -> rs.computeIfAbsent(s, ss -> {
            Image im = radialSymmetry(source, ss);
            im.resetOffset().translate(source);
            return im;
        });
        if (noise == null) { // estimated on the bacteria of the spots
            NoiseEstimation ne = new NoiseEstimation(c.background);
            java.util.Set<SegmentedObject> bact = new java.util.LinkedHashSet<>();
            for (Region r : regions) {
                SegmentedObject b = bacterium.apply(r);
                bact.add(b == null ? defaultObject : b);
            }
            for (SegmentedObject b : bact) ne.add(source, b);
            noise = ne.get();
        }
        final NoiseNormalization nn = noise;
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
            // signal-to-noise ratios: intensity in units of its background noise, divided by the noise of the map at the scale (comparable between scales and maps)
            java.util.function.BiFunction<Double, Double, Double> nL = (l, s) -> l / ms[1] / nn.get("L", s)[1];
            java.util.function.BiFunction<Double, Double, Double> nG = (g, s) -> (g - ms[0]) / ms[1] / nn.get("G", s)[1];
            java.util.function.BiFunction<Double, Double, Double> nRS = (x, s) -> {double[] n = nn.get("RS", s); return (noiseTransform("RS", x / ms[1]) - n[0]) / n[1];};
            Point p = r.getCenterOrGeomCenter().duplicate();
            p.translateRev(source);
            p.ensureWithinBounds(source.getBoundingBox().resetOffset());
            double z = p.numDimensions() > 2 ? p.get(2) : 0;
            Map<String, Double> v = new HashMap<>();
            v.put(SIZE, (double) r.size());
            for (double s : scales) {
                String fs = fmt(s);
                {
                    if (needed.contains("G " + fs)) v.put("G " + fs, nG.apply((double) G.apply(s).getPixel(p.get(0), p.get(1), z), s));
                    if (needed.contains(gMedian(s)) || needed.contains(gMax(s))) {
                        double[] q = BasicMeasurements.getQuantileValue(r, G.apply(s), 0.5, 1);
                        v.put(gMedian(s), nG.apply(q[0], s));
                        v.put(gMax(s), nG.apply(q[1], s));
                    }
                }
                {
                    if (needed.contains("L " + fs)) v.put("L " + fs, nL.apply((double) L.apply(s).getPixel(p.get(0), p.get(1), z), s));
                    if (needed.contains(lMedian(s)) || needed.contains(lMax(s))) {
                        double[] q = BasicMeasurements.getQuantileValue(r, L.apply(s), 0.5, 1);
                        v.put(lMedian(s), nL.apply(q[0], s));
                        v.put(lMax(s), nL.apply(q[1], s));
                    }
                }
                {
                    if (needed.contains("SI " + fs)) v.put("SI " + fs, (double) SI.apply(s).getPixel(p.get(0), p.get(1), z));
                    if (needed.contains("SI median " + fs)) v.put("SI median " + fs, BasicMeasurements.getQuantileValue(r, SI.apply(s), 0.5)[0]);
                }
                for (int h = 0; h < 3; ++h) { // strong, weak curvature, geometric mean (pixel-wise)
                    String hn = h == 0 ? H_STRONG : (h == 1 ? H_WEAK : H_GEO), ext = h == 1 ? " min " : " max ";
                    final int hh = h;
                    if (h < 2 && needed.contains(hn + " " + fs)) v.put(hn + " " + fs, nL.apply((double) H.apply(s)[hh].getPixel(p.get(0), p.get(1), z), s));
                    if (needed.contains(hn + " median " + fs) || needed.contains(hn + ext + fs)) {
                        Image map = h < 2 ? H.apply(s)[hh] : HGeo.apply(s);
                        double[] q = BasicMeasurements.getQuantileValue(r, map, 0.5, h == 1 ? 0 : 1);
                        v.put(hn + " median " + fs, nL.apply(q[0], s));
                        v.put(hn + ext + fs, nL.apply(q[1], s));
                    }
                }
                {
                    if (needed.contains("RS " + fs)) v.put("RS " + fs, nRS.apply((double) RS.apply(s).getPixel(p.get(0), p.get(1), z), s));
                    if (needed.contains("RS median " + fs) || needed.contains("RS max " + fs)) {
                        double[] q = BasicMeasurements.getQuantileValue(r, RS.apply(s), 0.5, 1);
                        v.put("RS median " + fs, nRS.apply(q[0], s));
                        v.put("RS max " + fs, nRS.apply(q[1], s));
                    }
                }
            }
            for (int k = 0; k < names.length; ++k) res[i][k] = value(names[k], SpotFeatures::isComputedFromImages, n -> v.getOrDefault(n, Double.NaN), dimensions);
        }
        return res;
    }
}
