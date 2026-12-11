package bacmman.processing;

import bacmman.image.BoundingBox;
import bacmman.image.Image;
import bacmman.image.ImageFloat;
import bacmman.image.SimpleBoundingBox;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Radial symmetry transform (see {@link FastRadialSymmetryTransformUtil}) at a single radius, normalized so that transforms at different radii are comparable (scale space): a gaussian spot of amplitude A gives ≈ A at the radius that fits it best.
 * The transform at radius r uses gradients at scale {@link #gradientScale(double)} = 0.5 r and smooths the votes at {@link #voteSmoothing(double)} = 0.5 r (at least 1 pixel), so that it has the same shape at all radii; votes are split between neighboring pixels (sub-pixel).
 * The best radius of a spot of standard deviation σ is ≈ 1.15 σ (σ ≥ 1.5 pixel); radii below 1.5 hardly distinguish spots smaller than ~1.5 pixel, and the value of a spot varies by up to ~1.4 x with its position within the pixel
 */
public class RadialSymmetryScaleSpace {

    /** gradient scale of the transform at radius r: proportional to r so that the transform has the same shape at all radii */
    public static double gradientScale(double radius) {
        return Math.max(0.5, 0.5 * radius);
    }

    /** smoothing of the votes at radius r: max(0.5 r, 1) pixel: proportional to r (same shape at all radii), at least 1 pixel so that the peak of the transform is not narrower than a pixel (its sampled value would depend on the sub-pixel position of the spot) */
    public static double voteSmoothing(double radius) {
        return Math.max(1, 0.5 * radius);
    }

    /**
     * Size of the gaussian spot that matches a radius: the gradient magnitude (at scale g) of a gaussian spot of standard deviation σ is maximal at distance √(σ² + g²) from its center, whose pixels vote for the center at radius r = √(σ² + g²)
     * @return σ = √(r² - g²) (0.87 r for r ≥ 1), at least 0.5
     */
    public static double matchedSpotScale(double radius) {
        double g = gradientScale(radius);
        return Math.max(0.5, Math.sqrt(Math.max(0, radius * radius - g * g)));
    }

    /**
     * Radial symmetry transform at a single radius, normalized for scale space (see {@link #scaleNormalization(double, boolean, double)}): a gaussian spot of amplitude A whose size matches the radius gives ≈ A
     * @param zRatio anisotropy: scale in Z = scale in XY x zRatio
     */
    public static Image transform(Image image, double radius, double zRatio, boolean parallel) {
        double g = gradientScale(radius);
        Image res = FastRadialSymmetryTransformUtil.runTransform(image, new double[]{radius}, FastRadialSymmetryTransformUtil.fluoSpotKappa, false, FastRadialSymmetryTransformUtil.GRADIENT_SIGN.POSITIVE_ONLY, voteSmoothing(radius) / radius, 1, 0, true, parallel, g, g * zRatio);
        double c = scaleNormalization(radius, image.sizeZ()>1, zRatio);
        return ImageOperations.affineOpMulAdd(res, res, c, 0).setName("radial symmetry: "+radius);
    }

    private static final Map<String, Double> NORMALIZATION = new ConcurrentHashMap<>();

    /**
     * Scale normalization of the transform at a radius: inverse of the largest value of the transform over gaussian spots of amplitude 1 and any size, so that values at different radii are comparable and correspond to the amplitude of the spot (a spot gets ≈ its amplitude at the radius that fits it best).
     * In the continuum, the largest value is reached for the spot whose gradient is steepest at distance r (see {@link #matchedSpotScale(double)}). The transform is linear in the amplitude, but no analytic normalization exists: it depends on kappa(r) and on the sampling (spots smaller than ~1 pixel are under-sampled, which shifts the best spot size at small radii). It is thus computed numerically, with the same settings (2D / 3D, anisotropy), for spot sizes from 0.5 x to 1.5 x the matched size, averaged over 2 sub-pixel positions of the spot (largest value around the center), and cached
     * @param is3D 3D transform
     * @param zRatio anisotropy (3D only)
     */
    public static double scaleNormalization(double radius, boolean is3D, double zRatio) {
        String key = radius + (is3D ? ";" + zRatio : ";2D");
        return NORMALIZATION.computeIfAbsent(key, k -> {
            double sm = matchedSpotScale(radius);
            double max = 0;
            for (int i = 0; i<9; ++i) max = Math.max(max, spotValue(radius, Math.max(0.4, sm * (0.5 + i * 0.125)), is3D, zRatio));
            return max > 0 ? 1 / max : 1;
        });
    }

    /** value of the (non-normalized) transform at radius {@param radius} at the center of a gaussian spot of amplitude 1 and standard deviation {@param s} (s x zRatio in Z) */
    static double spotValue(double radius, double s, boolean is3D, double zRatio) {
        double sz = s * zRatio;
        double g = gradientScale(radius);
        int half = (int)Math.ceil(Math.max(5 * radius, 4 * s) + 4 * g + 4);
        int halfZ = is3D ? Math.max(2, (int)Math.ceil(half * zRatio)) : 0;
        int size = 2 * half + 1, sizeZ = 2 * halfZ + 1;
        double[][] offsets = new double[][]{{0, 0}, {0.5, 0.5}};
        double sum = 0;
        for (double[] o : offsets) {
            ImageFloat im = new ImageFloat("", size, size, sizeZ);
            BoundingBox.loop(new SimpleBoundingBox(im), (x, y, z) -> {
                double dx = x - half - o[0], dy = y - half - o[1], dz = z - halfZ;
                double v = (dx * dx + dy * dy) / (2 * s * s) + (is3D ? dz * dz / (2 * sz * sz) : 0);
                im.setPixel(x, y, z, Math.exp(-v));
            });
            Image rs = FastRadialSymmetryTransformUtil.runTransform(im, new double[]{radius}, FastRadialSymmetryTransformUtil.fluoSpotKappa, false, FastRadialSymmetryTransformUtil.GRADIENT_SIGN.POSITIVE_ONLY, voteSmoothing(radius) / radius, 1, 0, true, false, g, g * zRatio);
            double max = Double.NEGATIVE_INFINITY;
            for (int z = Math.max(0, halfZ - 1); z <= Math.min(sizeZ - 1, halfZ + 1); ++z) {
                for (int y = half - 1; y <= half + 1; ++y) {
                    for (int x = half - 1; x <= half + 1; ++x) max = Math.max(max, rs.getPixel(x, y, z));
                }
            }
            sum += max;
        }
        return sum / offsets.length;
    }

    /**
     * Legacy transform: sum over the radii of the transforms of Loy & Zelinsky (2003), gradients at scale 1.5, votes smoothed at 0.5 r (configurations of SpotSegmenterRS saved before 2026-12-09)
     */
    public static Image legacySum(Image image, double[] radii, double zRatio, boolean parallel) {
        return FastRadialSymmetryTransformUtil.runTransform(image, radii, FastRadialSymmetryTransformUtil.fluoSpotKappa, false, FastRadialSymmetryTransformUtil.GRADIENT_SIGN.POSITIVE_ONLY, 0.5, 1, 0, parallel, 1.5, 1.5 * zRatio);
    }
}
