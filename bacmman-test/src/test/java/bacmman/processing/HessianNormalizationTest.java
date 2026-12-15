package bacmman.processing;

import bacmman.image.ImageFloat;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Scale normalization of the hessian (ImageFeatures.getHessian): each component is normalized with the smoothing scale of its axes, also for anisotropic smoothing
 */
public class HessianNormalizationTest {

    /** gaussian spot of standard deviation a in XY and c in Z (slices) */
    static ImageFloat spot(int size, int sizeZ, double a, double c) {
        ImageFloat im = new ImageFloat("", size, size, sizeZ);
        double cx = size / 2, cz = sizeZ / 2;
        for (int z = 0; z < sizeZ; ++z) for (int y = 0; y < size; ++y) for (int x = 0; x < size; ++x) {
            im.setPixel(x, y, z, (float) Math.exp(-((x - cx) * (x - cx) + (y - cx) * (y - cx)) / (2 * a * a) - (z - cz) * (z - cz) / (2 * c * c)));
        }
        return im;
    }

    /** a spot that is round in physical units, on an image whose slices are twice as large as pixels, smoothed at the same physical scale: the three normalized eigenvalues are equal at its center */
    @Test
    public void anisotropic3D() {
        ImageFloat im = spot(41, 21, 2, 1);
        ImageFloat[] e = ImageFeatures.getHessian(im, 2, 1, false);
        double[] v = new double[3];
        for (int i = 0; i < 3; ++i) v[i] = e[i].getPixel(20, 20, 10);
        for (int i = 0; i < 3; ++i) assertTrue("eigenvalue " + i + ": " + v[i], v[i] < 0);
        assertEquals(1, v[0] / v[2], 0.05); // before the fix: z eigenvalue 4 x the XY ones (normalized with σ_xy²)
    }

    /** isotropic case unchanged: normalized eigenvalues at the center of a spot do not depend on its size when smoothed at its own scale */
    @Test
    public void scaleInvariance2D() {
        double v1 = ImageFeatures.getHessian(spot(41, 1, 1.5, 1), 1.5, 1.5, false)[0].getPixel(20, 20, 0);
        double v2 = ImageFeatures.getHessian(spot(61, 1, 3, 1), 3, 3, false)[0].getPixel(30, 30, 0);
        assertEquals(1, v1 / v2, 0.03);
    }
}
