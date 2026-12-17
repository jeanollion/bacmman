package bacmman.image;

import bacmman.image.wrappers.ImgLib2ImageWrapper;
import bacmman.processing.ImageTransformation;
import net.imglib2.img.Img;
import net.imglib2.type.numeric.RealType;
import net.imglib2.type.numeric.real.FloatType;
import org.junit.Test;

import java.util.Random;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Tests for the lower-precision floating point image types (ImageFloat16, ImageFloat16Scale,
 * ImageFloat8Scale, ImageFloatU8Scale), their conversion helpers and the code interpreting
 * their pixel arrays.
 */
public class TestLowPrecisionImageTypes {

    private static final short MAX_HALF = (short)0x7bff; // 65504 as a signed short

    // ---- 1. toHalfFloat decoding (lookup table, no smooth-transition branch) ----
    @Test
    public void testToHalfFloatDecoding() {
        double[] values = new double[]{0.5, 1, 2, 4, 1024, 3, 0.0001220703125 /*2^-13*/, -1, -4, -1024};
        for (double v : values) {
            assertEquals("round trip of " + v, v, ImageFloat16.toHalfFloat(ImageFloat16.toShort((float)v)), 0);
        }
        // decoding through the image (getPixel + streamPlane) uses the same table
        ImageFloat16 im = new ImageFloat16("t", 2, 2, 1);
        im.setPixel(0, 0, 0, 1);
        im.setPixel(1, 0, 0, 0.5);
        im.setPixel(0, 1, 0, 2);
        im.setPixel(1, 1, 0, 1024);
        assertEquals(1.0, im.getPixel(0, 0, 0), 0);
        assertEquals(0.5, im.getPixel(1, 0, 0), 0);
        assertEquals(2.0, im.getPixel(0, 1, 0), 0);
        assertEquals(1024.0, im.getPixel(1, 1, 0), 0);
        assertEquals(1024 + 2 + 0.5 + 1, im.streamPlane(0).sum(), 0);
    }

    // ---- 2. toShort saturates finite overflow to +/-65504, keeps NaN/Inf ----
    @Test
    public void testToShortSaturation() {
        assertEquals(MAX_HALF, ImageFloat16.toShort(65504f));
        assertEquals(MAX_HALF, ImageFloat16.toShort(65519f));
        assertEquals(MAX_HALF, ImageFloat16.toShort(65520f));
        assertEquals(MAX_HALF, ImageFloat16.toShort(70000f));
        assertEquals(MAX_HALF, ImageFloat16.toShort(1e30f));
        assertEquals((short)0xfbff, ImageFloat16.toShort(-70000f));
        assertEquals((short)0xfbff, ImageFloat16.toShort(-1e30f));
        assertEquals((short)0x7c00, ImageFloat16.toShort(Float.POSITIVE_INFINITY));
        assertEquals((short)0xfc00, ImageFloat16.toShort(Float.NEGATIVE_INFINITY));
        assertTrue("NaN must be preserved", Float.isNaN(ImageFloat16.toHalfFloat(ImageFloat16.toShort(Float.NaN))));
        // through the image: no Infinity may come out of setPixel
        ImageFloat16 im = new ImageFloat16("t", 1, 1, 1);
        im.setPixel(0, 0, 0, 70000);
        assertEquals(65504.0, im.getPixel(0, 0, 0), 0);
        assertTrue(Double.isFinite(im.getPixel(0, 0, 0)));
        im.setPixel(0, 0, 0, -70000);
        assertEquals(-65504.0, im.getPixel(0, 0, 0), 0);
    }

    // ---- 3. -0.0 (0x8000) is outside the mask ----
    @Test
    public void testNegativeZeroOutsideMask() {
        ImageFloat16 im = new ImageFloat16("t", 2, 2, 1);
        im.setPixel(0, 0, 0, -0.0);
        im.setPixel(1, 0, 0, 0.5);
        im.setPixel(0, 1, 0, -0.0);
        im.setPixel(1, 1, 0, -2.0);
        assertFalse("insideMask(x,y,z)", im.insideMask(0, 0, 0));
        assertFalse("insideMask(xy,z)", im.insideMask(0, 0));
        assertFalse("insideMaskWithOffset", im.insideMaskWithOffset(0, 0, 0));
        assertTrue(im.insideMask(1, 0, 0));
        assertTrue(im.insideMask(3, 0));
        assertTrue(im.insideMaskWithOffset(1, 1, 0));
        assertEquals(2, im.count());
    }

    // ---- 4a/4b. scaled classes: set/add clamp to the raw range, NaN -> 0 / no change ----
    // (ImageFloat16Scale: raw is read as UNSIGNED short with offset 0, so the representable range is [0, 655.35])
    @Test
    public void testFloat16ScaleSetAddClamp() {
        ImageFloat16Scale im = new ImageFloat16Scale("t", 2, 2, 1, 100);
        im.setPixel(0, 0, 0, 1e6);
        assertEquals(655.35, im.getPixel(0, 0, 0), 1e-9); // saturates at raw 65535
        im.setPixel(0, 0, 0, -1e6);
        assertEquals(0.0, im.getPixel(0, 0, 0), 0); // saturates at raw 0
        im.setPixel(0, 0, 0, Double.NaN);
        assertEquals(0.0, im.getPixel(0, 0, 0), 0);
        // offset variants
        im.translate(1, 1, 0);
        im.setPixelWithOffset(1, 1, 0, 1e6);
        assertEquals(655.35, im.getPixel(0, 0, 0), 1e-9);
        im.setPixelWithOffset(1, 1, 0, -1e6);
        assertEquals(0.0, im.getPixel(0, 0, 0), 0);
        // add: both signs, clamped
        im.setPixelWithOffset(1, 1, 0, 1e6); // raw = 65535
        im.addPixelWithOffset(1, 1, 0, 1e6);
        assertEquals(655.35, im.getPixel(0, 0, 0), 1e-9);
        im.addPixelWithOffset(1, 1, 0, -1e6);
        assertEquals(0.0, im.getPixel(0, 0, 0), 0);
        im.setPixelWithOffset(1, 1, 0, 1.5); // writes pixel (0,0,0): raw 150
        im.addPixelWithOffset(1, 1, 0, Double.NaN);
        assertEquals(1.5, im.getPixel(0, 0, 0), 0);
        im.addPixel(0, 0, 0, 100); // raw 150 + 10000 -> within range
        assertEquals(101.5, im.getPixel(0, 0, 0), 1e-9);
    }

    @Test
    public void testFloat8ScaleSetAddClamp() {
        ImageFloat8Scale im = new ImageFloat8Scale("t", 2, 2, 1, 10);
        im.setPixel(0, 0, 0, 100);
        assertEquals(12.7, im.getPixel(0, 0, 0), 1e-9);
        im.setPixel(0, 0, 0, -100);
        assertEquals(-12.8, im.getPixel(0, 0, 0), 1e-9);
        im.setPixel(0, 0, 0, Double.NaN);
        assertEquals(0.0, im.getPixel(0, 0, 0), 0);
        im.translate(1, 1, 0);
        im.setPixelWithOffset(1, 1, 0, 100);
        assertEquals(12.7, im.getPixel(0, 0, 0), 1e-9);
        im.setPixelWithOffset(1, 1, 0, -100);
        assertEquals(-12.8, im.getPixel(0, 0, 0), 1e-9);
        // add: both signs, clamped
        im.setPixelWithOffset(1, 1, 0, 100); // raw 127
        im.addPixelWithOffset(1, 1, 0, 100);
        assertEquals(12.7, im.getPixel(0, 0, 0), 1e-9);
        im.addPixelWithOffset(1, 1, 0, -1000);
        assertEquals(-12.8, im.getPixel(0, 0, 0), 1e-9);
        im.setPixelWithOffset(1, 1, 0, 1); // writes pixel (0,0,0): raw 10
        im.addPixelWithOffset(1, 1, 0, Double.NaN);
        assertEquals(1.0, im.getPixel(0, 0, 0), 0);
        im.addPixel(0, 0, 0, -0.5); // raw 10 - 5 = 5
        assertEquals(0.5, im.getPixel(0, 0, 0), 1e-9);
    }

    @Test
    public void testFloatU8ScaleSetAddClamp() {
        ImageFloatU8Scale im = new ImageFloatU8Scale("t", 2, 2, 1, 10);
        im.setPixel(0, 0, 0, 100);
        assertEquals(25.5, im.getPixel(0, 0, 0), 1e-9);
        im.setPixel(0, 0, 0, -5);
        assertEquals(0.0, im.getPixel(0, 0, 0), 0);
        im.setPixel(0, 0, 0, Double.NaN);
        assertEquals(0.0, im.getPixel(0, 0, 0), 0);
        im.translate(1, 1, 0);
        im.setPixelWithOffset(1, 1, 0, 100);
        assertEquals(25.5, im.getPixel(0, 0, 0), 1e-9);
        im.setPixelWithOffset(1, 1, 0, -5);
        assertEquals(0.0, im.getPixel(0, 0, 0), 0);
        // add: negative adds are applied (clamped at 0), positive adds clamped at 255
        im.setPixelWithOffset(1, 1, 0, 25.5); // raw 255
        im.addPixelWithOffset(1, 1, 0, 10);
        assertEquals(25.5, im.getPixel(0, 0, 0), 1e-9);
        im.addPixelWithOffset(1, 1, 0, -1000);
        assertEquals(0.0, im.getPixel(0, 0, 0), 0);
        im.setPixelWithOffset(1, 1, 0, 24.5); // raw 245
        im.addPixelWithOffset(1, 1, 0, 10); // raw 245 + 100 -> 255
        assertEquals(25.5, im.getPixel(0, 0, 0), 1e-9);
        im.setPixelWithOffset(1, 1, 0, 1); // writes pixel (0,0,0): raw 10
        im.addPixelWithOffset(1, 1, 0, Double.NaN);
        assertEquals(1.0, im.getPixel(0, 0, 0), 0);
        im.addPixel(0, 0, 0, 100); // raw 10 + 1000 -> 255
        assertEquals(25.5, im.getPixel(0, 0, 0), 1e-9);
        im.addPixel(0, 0, 0, -1000);
        assertEquals(0.0, im.getPixel(0, 0, 0), 0);
    }

    // ---- 4c. invert: offRaw = round(max*scale), raw clamped, unsigned read for U8 ----
    // (ImageFloat16Scale: offset -1 makes -1 representable; invert now changes the affine parameters only)
    @Test
    public void testInvert() {
        ImageFloat16Scale im16 = new ImageFloat16Scale("t", 3, 1, 1, 10, -1);
        im16.setPixel(0, 0, 0, -1);
        im16.setPixel(1, 0, 0, 1);
        im16.setPixel(2, 0, 0, 0);
        im16.invert();
        assertEquals(2.0, im16.getPixel(0, 0, 0), 1e-9);
        assertEquals(0.0, im16.getPixel(1, 0, 0), 1e-9);
        assertEquals(1.0, im16.getPixel(2, 0, 0), 1e-9);

        ImageFloat8Scale im8 = new ImageFloat8Scale("t", 3, 1, 1, 10);
        im8.setPixel(0, 0, 0, -1);
        im8.setPixel(1, 0, 0, 1);
        im8.setPixel(2, 0, 0, 0);
        im8.invert();
        assertEquals(2.0, im8.getPixel(0, 0, 0), 1e-9);
        assertEquals(0.0, im8.getPixel(1, 0, 0), 1e-9);
        assertEquals(1.0, im8.getPixel(2, 0, 0), 1e-9);

        ImageFloatU8Scale imu = new ImageFloatU8Scale("t", 3, 1, 1, 10);
        imu.setPixel(0, 0, 0, 0);
        imu.setPixel(1, 0, 0, 1);
        imu.setPixel(2, 0, 0, 2.5);
        imu.invert();
        assertEquals(2.5, imu.getPixel(0, 0, 0), 1e-9);
        assertEquals(1.5, imu.getPixel(1, 0, 0), 1e-9);
        assertEquals(0.0, imu.getPixel(2, 0, 0), 1e-9);
    }

    // ---- 4d. getPixelLinInterX: (r0*(1-dx) + dx*r1) * invScale ----
    @Test
    public void testLinInterX() {
        ImageFloat16Scale im16 = new ImageFloat16Scale("t", 2, 1, 1, 2);
        im16.setPixel(0, 0, 0, 50); // raw 100 -> value 50
        im16.setPixel(1, 0, 0, 100); // raw 200 -> value 100
        assertEquals(75.0, im16.getPixelLinInterX(0, 0, 0, 0.5f), 1e-9);
        assertEquals(50.0, im16.getPixelLinInterX(0, 0, 0, 0f), 1e-9);
        assertEquals(100.0, im16.getPixelLinInterX(0, 0, 0, 1f), 1e-9);

        ImageFloat8Scale im8 = new ImageFloat8Scale("t", 2, 1, 1, 2);
        im8.setPixel(0, 0, 0, 10); // raw 20
        im8.setPixel(1, 0, 0, 20); // raw 40
        assertEquals(15.0, im8.getPixelLinInterX(0, 0, 0, 0.5f), 1e-9);
        assertEquals(10.0, im8.getPixelLinInterX(0, 0, 0, 0f), 1e-9);
        assertEquals(20.0, im8.getPixelLinInterX(0, 0, 0, 1f), 1e-9);

        ImageFloatU8Scale imu = new ImageFloatU8Scale("t", 2, 1, 1, 2);
        imu.setPixel(0, 0, 0, 50); // raw 100 -> value 50
        imu.setPixel(1, 0, 0, 100); // raw 200 -> value 100
        assertEquals(75.0, imu.getPixelLinInterX(0, 0, 0, 0.5f), 1e-9);
        assertEquals(50.0, imu.getPixelLinInterX(0, 0, 0, 0f), 1e-9);
        assertEquals(100.0, imu.getPixelLinInterX(0, 0, 0, 1f), 1e-9);
    }

    // ---- 4f. getOptimalScaleAndOffset (ImageFloat16Scale) and getOptimalScale (8/U8) ----
    @Test
    public void testGetOptimalScale() {
        // ImageFloat16Scale: offset = min, scale = 65535 / (max - min) (no margin: the encoding clamps)
        double[] so = ImageFloat16Scale.getOptimalScaleAndOffset(100, 5000);
        assertEquals(65535. / 4900, so[0], 1e-9);
        assertEquals(100.0, so[1], 0);
        so = ImageFloat16Scale.getOptimalScaleAndOffset(-300, -10);
        assertEquals(65535. / 290, so[0], 1e-9);
        assertEquals(-300.0, so[1], 0);
        // degenerate cases: constant image, both zero, NaN, infinite
        so = ImageFloat16Scale.getOptimalScaleAndOffset(5, 5);
        assertEquals(1.0, so[0], 0);
        assertEquals(5.0, so[1], 0);
        so = ImageFloat16Scale.getOptimalScaleAndOffset(0, 0);
        assertEquals(1.0, so[0], 0);
        assertEquals(0.0, so[1], 0);
        so = ImageFloat16Scale.getOptimalScaleAndOffset(Double.NaN, 1);
        assertEquals(1.0, so[0], 0);
        assertEquals(0.0, so[1], 0);
        so = ImageFloat16Scale.getOptimalScaleAndOffset(1, Double.POSITIVE_INFINITY);
        assertEquals(1.0, so[0], 0);
        assertEquals(0.0, so[1], 0);
        so = ImageFloat16Scale.getOptimalScaleAndOffset(Double.NEGATIVE_INFINITY, 1);
        assertEquals(1.0, so[0], 0);
        assertEquals(0.0, so[1], 0);
        // 8 and U8 keep their own getOptimalScale (margins kept)
        assertEquals(1.0, ImageFloat8Scale.getOptimalScale(0, 0), 0);
        assertEquals(1.0, ImageFloat8Scale.getOptimalScale(0), 0);
        assertEquals(127.0 / 1000 * 0.99, ImageFloat8Scale.getOptimalScale(0, 1000), 1e-9);
        assertEquals(255.0 / 100, ImageFloatU8Scale.getOptimalScale(0, 100), 1e-9);
        // U8 keeps its IllegalArgumentException for min<0
        try {
            ImageFloatU8Scale.getOptimalScale(-1, 5);
            fail("expected IllegalArgumentException for min<0");
        } catch (IllegalArgumentException e) { /* expected */ }
    }

    // ---- 4g/4h. constructors take double scale; U8 getPixel has no (float) cast ----
    @Test
    public void testScaledConstructorsAndPrecision() {
        ImageFloat8Scale im8 = new ImageFloat8Scale("t", 2, 2, 1, 0.1);
        assertEquals(0.1, im8.getScale(), 0);
        ImageFloatU8Scale imu = new ImageFloatU8Scale("t", 2, 2, 1, 0.1);
        assertEquals(0.1, imu.getScale(), 0);
        // getPixel(int xy, int z) must not go through float
        ImageFloatU8Scale im = new ImageFloatU8Scale("t", 1, new byte[]{1}, 49.0);
        assertEquals(1.0 / 49.0, im.getPixel(0, 0), 1e-12);
        assertEquals(1.0 / 49.0, im.getPixel(0, 0, 0), 1e-12);
    }

    // ---- 4i. streamPlane relative-mask z guard ----
    @Test
    public void testStreamPlaneRelativeMaskGuards() {
        // ImageFloat16: guard must not add zMin (mask is relative to the image)
        ImageFloat16 im = new ImageFloat16("t", 2, 2, 10);
        im.setPixel(0, 0, 6, 1);
        im.translate(0, 0, 5);
        BlankMask mask = new BlankMask(2, 2, 3);
        mask.translate(0, 0, 6);
        assertEquals(4, im.streamPlane(6, mask, false).count());
        assertEquals(0, im.streamPlane(9, mask, false).count()); // outside mask z range
        // ImageMask2D masks bypass the z guard (all scaled classes + ImageFloat16)
        ImageFloatU8Scale u8 = new ImageFloatU8Scale("t", 2, 2, 10, 1);
        u8.setPixel(0, 0, 5, 1);
        u8.setPixel(1, 0, 5, 1);
        u8.setPixel(0, 1, 5, 1);
        u8.setPixel(1, 1, 5, 1);
        ImageMask2D mask2D = new ImageMask2D(new BlankMask(2, 2, 1));
        assertEquals(4, u8.streamPlane(5, mask2D, false).count());
        ImageFloat16Scale im16s = new ImageFloat16Scale("t", 2, 2, 10, 1);
        im16s.setPixel(0, 0, 5, 1);
        ImageMask2D mask2Dbis = new ImageMask2D(new BlankMask(2, 2, 1));
        assertEquals(4, im16s.streamPlane(5, mask2Dbis, false).count());
    }

    // ---- 5. TypeConverter same-type conversion keeps values ----
    @Test
    public void testTypeConverterSameType() {
        ImageFloat16 src16 = new ImageFloat16("src", 2, 2, 1);
        src16.setPixel(0, 0, 0, 0.5);
        src16.setPixel(1, 0, 0, 1);
        src16.setPixel(0, 1, 0, 2);
        src16.setPixel(1, 1, 0, -4);
        ImageFloat16 dst16 = TypeConverter.toHalfFloat(src16, null);
        assertSame(dst16.getClass(), ImageFloat16.class);
        assertEquals(0.5, dst16.getPixel(0, 0, 0), 0);
        assertEquals(1.0, dst16.getPixel(1, 0, 0), 0);
        assertEquals(2.0, dst16.getPixel(0, 1, 0), 0);
        assertEquals(-4.0, dst16.getPixel(1, 1, 0), 0);
        assertSame(src16, TypeConverter.toHalfFloat(src16, null, false));

        // ImageFloat16Scale: offset -5 makes the negative value representable
        ImageFloat16Scale src = new ImageFloat16Scale("src", 2, 2, 1, 100, -5);
        src.setPixel(0, 0, 0, 1.5);
        src.setPixel(1, 0, 0, -2.25);
        src.setPixel(0, 1, 0, 0);
        src.setPixel(1, 1, 0, 100);
        ImageFloat16Scale out = new ImageFloat16Scale("out", src, 100, -5);
        ImageFloat16Scale res = TypeConverter.toFloat16(src, out);
        assertSame(out, res);
        assertEquals(1.5, res.getPixel(0, 0, 0), 0);
        assertEquals(-2.25, res.getPixel(1, 0, 0), 0);
        assertEquals(0.0, res.getPixel(0, 1, 0), 0);
        assertEquals(100.0, res.getPixel(1, 1, 0), 0);
        // conversion to a new image: duplicate-like copy with the same scale and offset (no requantization)
        ImageFloat16Scale res2 = TypeConverter.toFloat16(src, null);
        assertEquals(100.0, res2.getScale(), 0);
        assertEquals(-5.0, res2.getValueOffset(), 0);
        for (int z = 0; z < src.sizeZ(); ++z) {
            for (int xy = 0; xy < src.sizeXY(); ++xy) {
                assertEquals(src.getPixel(xy, z), res2.getPixel(xy, z), 0); // exact copy
            }
        }
        // different scale/offset: values are re-encoded, not pasted raw
        ImageFloat16Scale other = new ImageFloat16Scale("other", src, 10);
        ImageFloat16Scale res3 = TypeConverter.toFloat16(src, other);
        assertEquals(1.5, res3.getPixel(0, 0, 0), 0.05);
        assertEquals(100.0, res3.getPixel(1, 1, 0), 0.05);

        ImageFloat8Scale src8 = new ImageFloat8Scale("src8", 2, 2, 1, 100);
        src8.setPixel(0, 0, 0, 0.5);
        src8.setPixel(1, 0, 0, -0.25);
        ImageFloat8Scale res8 = TypeConverter.toFloat8(src8, null);
        assertEquals(0.5, res8.getPixel(0, 0, 0), 0.01);
        assertEquals(-0.25, res8.getPixel(1, 0, 0), 0.01);
        ImageFloatU8Scale srcU = new ImageFloatU8Scale("srcU", 2, 2, 1, 10);
        srcU.setPixel(0, 0, 0, 5);
        srcU.setPixel(1, 0, 0, 25);
        ImageFloatU8Scale resU = TypeConverter.toFloatU8(srcU, null);
        assertEquals(5.0, resU.getPixel(0, 0, 0), 0.1);
        assertEquals(25.0, resU.getPixel(1, 0, 0), 0.1);
    }

    // ---- 6. toByteMaskZ fills every plane of a BlankMask ----
    @Test
    public void testToByteMaskZFillsAllPlanes() {
        BlankMask mask = new BlankMask(2, 2, 3);
        ImageByte out = TypeConverter.toByteMaskZ(mask, null, 1, 0, 2);
        int count = 0;
        for (byte[] plane : out.getPixelArray()) {
            for (byte b : plane) {
                if (b == 1) ++count;
            }
        }
        assertEquals(12, count);
        assertEquals(3, out.sizeZ());
    }

    // ---- 7. ImgLib2ImageWrapper.toImg decodes floatingPoint() images ----
    @Test
    public void testToImgFloat16() {
        ImageFloat16 im = new ImageFloat16("t", 2, 2, 1);
        im.setPixel(0, 0, 0, 0.5);
        im.setPixel(1, 0, 0, 1);
        im.setPixel(0, 1, 0, 2);
        im.setPixel(1, 1, 0, -4);
        Img<FloatType> img = ImgLib2ImageWrapper.toImg(im);
        float[] values = new float[4];
        int i = 0;
        for (RealType t : img) {
            assertTrue("expected FloatType but got " + t.getClass(), t instanceof FloatType);
            values[i++] = t.getRealFloat();
        }
        assertArrayEquals(new float[]{0.5f, 1f, 2f, -4f}, values, 0);
        // 3D scaled image (PlanarImg path)
        ImageFloatU8Scale u8 = new ImageFloatU8Scale("u8", 2, 2, 2, 10);
        u8.setPixel(0, 0, 0, 0.5);
        u8.setPixel(1, 0, 1, 2.5);
        Img<FloatType> img3d = ImgLib2ImageWrapper.toImg(u8);
        float[] values3d = new float[8];
        i = 0;
        for (RealType t : img3d) {
            assertTrue("expected FloatType but got " + t.getClass(), t instanceof FloatType);
            values3d[i++] = t.getRealFloat();
        }
        assertEquals(0.5, values3d[0], 1e-6); // (0,0,0)
        assertEquals(2.5, values3d[1 + 4], 1e-6); // (1,0,1)
    }

    // ---- 7. ImageTransformation.setPixel: no clamping for floatingPoint() types ----
    @Test
    public void testImageTransformationKeepsNegativeValues() {
        ImageFloat16 im = new ImageFloat16("t", 4, 4, 1);
        BoundingBox.loop(im, (x, y, z) -> im.setPixel(x, y, z, 1.0));
        im.setPixel(0, 0, 0, -5);
        Image res = ImageTransformation.translate(im, 1, 0, 0, ImageTransformation.InterpolationScheme.LINEAR);
        assertTrue(res instanceof ImageFloat16);
        assertEquals(-5.0, res.getPixel(1, 0, 0), 1e-6); // output x=0 is outside the valid range (source x=-1)
        assertEquals(1.0, res.getPixel(3, 3, 0), 1e-6);
        // values saturate in the ImageFloat16 setPixel (no Infinity may appear)
        im.setPixel(0, 0, 0, 70000);
        Image res2 = ImageTransformation.translate(im, 1, 0, 0, ImageTransformation.InterpolationScheme.LINEAR);
        assertTrue(Double.isFinite(res2.getPixel(1, 0, 0)));
        assertEquals(65504.0, res2.getPixel(1, 0, 0), 1e-3);
    }

    // ---- 8. ImageFloat16.toShort: any NaN must encode to a NaN half (never Infinity) ----
    // Note: Float.floatToIntBits canonicalizes every NaN to the quiet pattern 0x7fc00000 on the JVM, so the
    // low-payload cases below are exercised defensively; the invariant must hold for any NaN bit pattern.
    @Test
    public void testToShortNaNPayloadKept() {
        int[] nanPatterns = new int[]{0x7f800001, 0x7fc00001, 0x7fc01000, 0x7fffffff, 0xff800001, 0xffc00001, 0x7fc00000};
        for (int pattern : nanPatterns) {
            float nan = Float.intBitsToFloat(pattern);
            assertTrue("sanity: 0x" + Integer.toHexString(pattern) + " is NaN", Float.isNaN(nan));
            short half = ImageFloat16.toShort(nan);
            float decoded = ImageFloat16.toHalfFloat(half);
            assertTrue("NaN 0x" + Integer.toHexString(pattern) + " must encode to a NaN half (got " + decoded + ")",
                    Float.isNaN(decoded));
        }
        // same through the image
        ImageFloat16 im = new ImageFloat16("t", 1, 1, 1);
        im.setPixel(0, 0, 0, Float.intBitsToFloat(0x7f800001)); // NaN with payload only in the low 13 bits
        assertTrue("NaN through setPixel/getPixel", Double.isNaN(im.getPixel(0, 0, 0)));
        // Infinity must stay Infinity (no quiet bit forced)
        assertEquals((short)0x7c00, ImageFloat16.toShort(Float.POSITIVE_INFINITY));
        assertEquals((short)0xfc00, ImageFloat16.toShort(Float.NEGATIVE_INFINITY));
    }

    // ---- 9. ImageFloat8Scale/ ImageFloatU8Scale: huge add values must saturate, not overflow the long math ----
    @Test
    public void testFloat8ScaleHugeAdd() {
        ImageFloat8Scale im = new ImageFloat8Scale("t", 2, 1, 1, 10);
        im.setPixel(0, 0, 0, 5); // raw 50
        im.addPixel(0, 0, 0, 1e30);
        assertEquals("huge positive add must saturate at 127", 12.7, im.getPixel(0, 0, 0), 1e-9);
        im.setPixel(0, 0, 0, 5); // raw 50
        im.addPixel(0, 0, 0, -1e30);
        assertEquals("huge negative add must saturate at -128", -12.8, im.getPixel(0, 0, 0), 1e-9);
        im.setPixel(0, 0, 0, 0); // raw 0 (guard: this case already worked)
        im.addPixel(0, 0, 0, 1e30);
        assertEquals(12.7, im.getPixel(0, 0, 0), 1e-9);
        im.translate(1, 0, 0);
        im.setPixelWithOffset(1, 0, 0, 5); // raw 50
        im.addPixelWithOffset(1, 0, 0, 1e30);
        assertEquals("WithOffset variant must saturate too", 12.7, im.getPixel(0, 0, 0), 1e-9);
        im.setPixelWithOffset(1, 0, 0, 5);
        im.addPixelWithOffset(1, 0, 0, -1e30);
        assertEquals(-12.8, im.getPixel(0, 0, 0), 1e-9);
    }

    @Test
    public void testFloatU8ScaleHugeAdd() {
        ImageFloatU8Scale im = new ImageFloatU8Scale("t", 2, 1, 1, 10);
        im.setPixel(0, 0, 0, 25.5); // raw 255
        im.addPixel(0, 0, 0, 1e30);
        assertEquals("huge positive add must saturate at 255", 25.5, im.getPixel(0, 0, 0), 1e-9);
        im.setPixel(0, 0, 0, 25.5); // raw 255
        im.addPixel(0, 0, 0, -1e30);
        assertEquals("huge negative add must saturate at 0", 0.0, im.getPixel(0, 0, 0), 0);
        im.translate(1, 0, 0);
        im.setPixelWithOffset(1, 0, 0, 25.5); // raw 255
        im.addPixelWithOffset(1, 0, 0, 1e30);
        assertEquals("WithOffset variant must saturate too", 25.5, im.getPixel(0, 0, 0), 1e-9);
        im.addPixelWithOffset(1, 0, 0, -1e30);
        assertEquals(0.0, im.getPixel(0, 0, 0), 0);
    }

    // ---- 10. ImageFloat16Scale: raw is read as UNSIGNED short (raw > 32767 decodes correctly) ----
    @Test
    public void testUnsignedRawEncoding() {
        ImageFloat16Scale im = new ImageFloat16Scale("t", 2, 1, 1, 100);
        im.setPixel(0, 0, 0, 400); // raw 40000 (> 32767)
        assertEquals("raw 40000 must decode as 400 (unsigned read)", 400.0, im.getPixel(0, 0, 0), 1e-9);
        assertEquals("raw bits stored as-is (40000, i.e. -25536 as signed short)", (short)40000, im.getPixelArray()[0][0]);
        im.setPixel(1, 0, 0, 655.35); // raw 65535
        assertEquals(655.35, im.getPixel(1, 0, 0), 1e-9);
        // streamPlane must use the unsigned read too
        assertEquals(400 + 655.35, im.streamPlane(0).sum(), 1e-9);
        // saturation at both ends of the unsigned raw range
        im.setPixel(0, 0, 0, 1e6);
        assertEquals("above max must saturate at raw 65535", 655.35, im.getPixel(0, 0, 0), 1e-9);
        im.setPixel(0, 0, 0, -1e6);
        assertEquals("below zero must saturate at raw 0", 0.0, im.getPixel(0, 0, 0), 0);
        // add across the signed/unsigned boundary
        im.setPixel(0, 0, 0, 300); // raw 30000
        im.addPixel(0, 0, 0, 100); // raw 40000
        assertEquals(400.0, im.getPixel(0, 0, 0), 1e-9);
        // interpolation across the boundary
        im.setPixel(0, 0, 0, 300); // raw 30000
        im.setPixel(1, 0, 0, 400); // raw 40000
        assertEquals(350.0, im.getPixelLinInterX(0, 0, 0, 0.5f), 1e-9);
    }

    // ---- 11. ImageFloat16Scale: affine encoding value = offset + raw*invScale (raw unsigned) ----

    @Test
    public void testFloat16ScaleOffsetRoundTrip() {
        Random r = new Random(42);
        // positive-only data [100, 5000]: the offset lets the encoding use the full unsigned raw range
        double min = 100, max = 5000;
        double[] so = ImageFloat16Scale.getOptimalScaleAndOffset(min, max);
        assertEquals(min, so[1], 0);
        assertEquals(65535. / (max - min), so[0], 1e-9);
        ImageFloat16Scale im = new ImageFloat16Scale("t", 10, 10, 1, so[0], so[1]);
        double tol = (max - min) / 65535 / 2 + 1e-9;
        for (int i = 0; i < 100; ++i) {
            double v = min + r.nextDouble() * (max - min);
            im.setPixel(i % 10, i / 10, 0, v);
            assertEquals("round trip of " + v, v, im.getPixel(i % 10, i / 10, 0), tol);
        }
        im.setPixel(0, 0, 0, min);
        assertEquals(min, im.getPixel(0, 0, 0), 1e-9); // raw 0 -> value = offset
        im.setPixel(1, 0, 0, max);
        assertEquals(max, im.getPixel(1, 0, 0), tol); // raw 65535 -> value = offset + 65535*invScale
        // negative data [-300, -10]
        min = -300; max = -10;
        so = ImageFloat16Scale.getOptimalScaleAndOffset(min, max);
        assertEquals(-300.0, so[1], 0);
        ImageFloat16Scale im2 = new ImageFloat16Scale("t", 10, 10, 1, so[0], so[1]);
        tol = (max - min) / 65535 / 2 + 1e-9;
        for (int i = 0; i < 100; ++i) {
            double v = min + r.nextDouble() * (max - min);
            im2.setPixel(i % 10, i / 10, 0, v);
            assertEquals("round trip of " + v, v, im2.getPixel(i % 10, i / 10, 0), tol);
        }
    }

    @Test
    public void testFloat16ScaleConstantImage() {
        double[] so = ImageFloat16Scale.getOptimalScaleAndOffset(7, 7); // constant image
        assertEquals(1.0, so[0], 0);
        assertEquals(7.0, so[1], 0);
        ImageFloat16Scale im = new ImageFloat16Scale("t", 2, 2, 1, so[0], so[1]);
        im.setPixel(0, 0, 0, 7);
        im.setPixel(1, 1, 0, 7);
        assertEquals(7.0, im.getPixel(0, 0, 0), 1e-9);
        assertEquals(7.0, im.getPixel(1, 1, 0), 1e-9);
        // constant 0: {1, 0}
        so = ImageFloat16Scale.getOptimalScaleAndOffset(0, 0);
        assertEquals(1.0, so[0], 0);
        assertEquals(0.0, so[1], 0);
        ImageFloat16Scale im0 = new ImageFloat16Scale("t0", 2, 1, 1, so[0], so[1]);
        im0.setPixel(0, 0, 0, 0);
        assertEquals(0.0, im0.getPixel(0, 0, 0), 0);
        assertFalse(im0.insideMask(0, 0, 0)); // value 0 -> outside the mask
    }

    @Test
    public void testFloat16ScaleNaNAndSaturation() {
        ImageFloat16Scale im = new ImageFloat16Scale("t", 2, 1, 1, 10, 100); // offset 100: range [100, 100 + 6553.5]
        im.setPixel(0, 0, 0, Double.NaN);
        assertEquals("NaN must encode to raw 0, i.e. the offset value", 100.0, im.getPixel(0, 0, 0), 0);
        assertEquals("NaN raw must be 0", (short)0, im.getPixelArray()[0][0]);
        // saturation below min and above max
        im.setPixel(0, 0, 0, 0); // below min (100)
        assertEquals(100.0, im.getPixel(0, 0, 0), 1e-9);
        assertEquals("raw clamped to 0", (short)0, im.getPixelArray()[0][0]);
        im.setPixel(0, 0, 0, 1e6); // above max
        assertEquals(100.0 + 65535. / 10, im.getPixel(0, 0, 0), 1e-9);
        assertEquals("raw clamped to 65535", (short)65535, im.getPixelArray()[0][0]);
        // values inside the range round-trip
        im.setPixel(0, 0, 0, 150.5);
        assertEquals(150.5, im.getPixel(0, 0, 0), 1e-9);
    }

    @Test
    public void testFloat16ScaleAddPixel() {
        ImageFloat16Scale im = new ImageFloat16Scale("t", 2, 1, 1, 10, 100);
        im.setPixel(0, 0, 0, 150); // raw 500
        im.addPixel(0, 0, 0, 100); // value-correct: encode(decode(raw) + value)
        assertEquals(250.0, im.getPixel(0, 0, 0), 1e-9);
        im.addPixel(0, 0, 0, -1000); // saturates below min
        assertEquals(100.0, im.getPixel(0, 0, 0), 1e-9);
        im.addPixel(0, 0, 0, Double.NaN); // NaN: pixel unchanged
        assertEquals(100.0, im.getPixel(0, 0, 0), 0);
        im.setPixel(0, 0, 0, 6000); // raw 59000
        im.addPixel(0, 0, 0, 1e30); // saturates above max, no long overflow
        assertEquals(100.0 + 65535. / 10, im.getPixel(0, 0, 0), 1e-9);
        im.addPixel(0, 0, 0, 100); // already saturated: unchanged
        assertEquals(100.0 + 65535. / 10, im.getPixel(0, 0, 0), 1e-9);
        // addPixelWithOffset
        im.translate(1, 0, 0);
        im.setPixelWithOffset(1, 0, 0, 150); // writes pixel (0,0,0): raw 500
        im.addPixelWithOffset(1, 0, 0, 50); // writes pixel (0,0,0): 200
        assertEquals(200.0, im.getPixel(0, 0, 0), 1e-9);
        im.setPixelWithOffset(1, 0, 0, 150);
        im.addPixelWithOffset(1, 0, 0, Double.NaN);
        assertEquals(150.0, im.getPixel(0, 0, 0), 0);
    }

    @Test
    public void testFloat16ScaleMultiply() {
        ImageFloat16Scale im = new ImageFloat16Scale("t", 2, 1, 1, 10, -5);
        im.setPixel(0, 0, 0, 0); // raw 50
        im.setPixel(1, 0, 0, 100); // raw 1050
        short raw0 = im.getPixelArray()[0][0];
        short raw1 = im.getPixelArray()[0][1];
        im.multiply(2); // value*factor for every pixel without touching raw
        assertEquals("raw must be untouched by multiply", raw0, im.getPixelArray()[0][0]);
        assertEquals("raw must be untouched by multiply", raw1, im.getPixelArray()[0][1]);
        assertEquals(0.0, im.getPixel(0, 0, 0), 1e-9);
        assertEquals(200.0, im.getPixel(1, 0, 0), 1e-9);
        // multiply by 0.5: back to the original values
        im.multiply(0.5);
        assertEquals(0.0, im.getPixel(0, 0, 0), 1e-9);
        assertEquals(100.0, im.getPixel(1, 0, 0), 1e-9);
        // stream uses the updated affine parameters
        assertEquals(100.0, im.streamPlane(0).sum(), 1e-9);
    }

    @Test
    public void testFloat16ScaleInvertKeepsRaw() {
        ImageFloat16Scale im = new ImageFloat16Scale("t", 3, 1, 1, 10, -1);
        im.setPixel(0, 0, 0, -1);
        im.setPixel(1, 0, 0, 1);
        im.setPixel(2, 0, 0, 0);
        short[] rawBefore = new short[]{im.getPixelArray()[0][0], im.getPixelArray()[0][1], im.getPixelArray()[0][2]};
        im.invert(); // new value = max - value, by changing the affine parameters only
        assertArrayEquals("invert must not touch the raw array", rawBefore, new short[]{im.getPixelArray()[0][0], im.getPixelArray()[0][1], im.getPixelArray()[0][2]});
        assertEquals(2.0, im.getPixel(0, 0, 0), 1e-9);
        assertEquals(0.0, im.getPixel(1, 0, 0), 1e-9);
        assertEquals(1.0, im.getPixel(2, 0, 0), 1e-9);
        // a negative scale must work in encode/decode: setPixel/addPixel after invert
        im.setPixel(0, 0, 0, 1.5);
        assertEquals(1.5, im.getPixel(0, 0, 0), 1e-9);
        im.addPixel(0, 0, 0, -0.5); // 1.5 - 0.5 = 1
        assertEquals(1.0, im.getPixel(0, 0, 0), 1e-9);
        // stream after invert
        assertEquals(2.0, im.streamPlane(0).sum(), 1e-9); // 1 + 0 + 1
    }

    @Test
    public void testFloat16ScaleInsideMaskCountWithOffset() {
        // offset -128 and scale 128: value 0 lies inside the raw range (raw 16384) but must be outside the mask
        ImageFloat16Scale im = new ImageFloat16Scale("t", 2, 1, 1, 128, -128);
        im.setPixel(0, 0, 0, 0); // raw 16384 -> value 0
        im.setPixel(1, 0, 0, 1); // raw 16512 -> value 1
        assertEquals("sanity: value 0 stored at raw 16384", (short)16384, im.getPixelArray()[0][0]);
        assertFalse("value 0 must be outside the mask", im.insideMask(0, 0, 0));
        assertFalse(im.insideMask(0, 0));
        assertTrue(im.insideMask(1, 0, 0));
        assertTrue(im.insideMask(1, 0));
        assertEquals("count must skip value 0", 1, im.count());
        // raw 0 with offset != 0 -> value = offset != 0 -> inside the mask
        im.setPixel(0, 0, 0, -128); // raw 0 -> value -128
        assertTrue("raw 0 but value -128 != 0 must be inside", im.insideMask(0, 0, 0));
        assertEquals(2, im.count());
        // insideMaskWithOffset
        im.setPixel(0, 0, 0, 0); // back to value 0
        im.translate(1, 0, 0);
        assertFalse(im.insideMaskWithOffset(1, 0, 0)); // pixel (0,0,0): value 0
        assertTrue(im.insideMaskWithOffset(2, 0, 0)); // pixel (1,0,0): value 1
    }

    @Test
    public void testFloat16ScaleZeroNotExactlyRepresentableIsOutsideMask() {
        // offset -0.3, scale 10: 0 encodes to raw 3, which decodes to -0.3 + 3*0.1 = 5.55e-17 (not exactly 0)
        ImageFloat16Scale im = new ImageFloat16Scale("t", 3, 1, 1, 10, -0.3);
        im.setPixel(0, 0, 0, 0);
        im.setPixel(1, 0, 0, 0.5);
        im.setPixel(2, 0, 0, -0.3); // raw 0
        assertFalse("a voxel set to 0 must be outside the mask", im.insideMask(0, 0, 0));
        assertTrue(im.insideMask(1, 0, 0));
        assertTrue(im.insideMask(2, 0, 0));
        assertEquals(2, im.count());
        // 0 outside the encoded range: every voxel is inside (no raw value encodes 0)
        ImageFloat16Scale pos = new ImageFloat16Scale("t", 2, 1, 1, 10, 5);
        pos.setPixel(0, 0, 0, 0); // saturates to the minimum value 5
        assertTrue(pos.insideMask(0, 0, 0));
        assertEquals(2, pos.count());
    }

    @Test
    public void testFloat16ScaleKeepsOffsetInDerivedImages() {
        ImageFloat16Scale im = new ImageFloat16Scale("t", 2, 2, 2, 10, -5);
        im.setPixel(0, 0, 0, 100);
        im.setPixel(1, 1, 1, 200);
        ImageFloat16Scale dup = im.duplicate("dup");
        assertEquals(10.0, dup.getScale(), 0);
        assertEquals(-5.0, dup.getValueOffset(), 0);
        assertEquals(100.0, dup.getPixel(0, 0, 0), 0);
        assertEquals(200.0, dup.getPixel(1, 1, 1), 0);
        ImageFloat16Scale z = im.getZPlane(1);
        assertEquals(10.0, z.getScale(), 0);
        assertEquals(-5.0, z.getValueOffset(), 0);
        assertEquals(200.0, z.getPixel(1, 1, 0), 0); // pixel (1,1,1) -> plane 1, coords (1,1)
        ImageFloat16Scale ni = im.newImage("ni", new SimpleImageProperties(im));
        assertEquals(10.0, ni.getScale(), 0);
        assertEquals(-5.0, ni.getValueOffset(), 0);
        // Image.newImage from the primitive arrays keeps scale and offset
        ImageFloat16Scale from2d = Image.newImage((Object[]) im.getPixelArray(), im.sizeX(), im);
        assertEquals(10.0, from2d.getScale(), 0);
        assertEquals(-5.0, from2d.getValueOffset(), 0);
        assertEquals(100.0, from2d.getPixel(0, 0, 0), 0);
        ImageFloat16Scale from1d = Image.newImage((Object) im.getPixelArray()[0], im.sizeX(), im);
        assertEquals(10.0, from1d.getScale(), 0);
        assertEquals(-5.0, from1d.getValueOffset(), 0);
        assertEquals(100.0, from1d.getPixel(0, 0, 0), 0);
    }

    @Test
    public void testTypeConverterFloat16ScaleOffset() {
        // round trip through an optimal affine encoding of positive-only data
        ImageFloat source = new ImageFloat("src", 4, 4, 1);
        Random r = new Random(7);
        BoundingBox.loop(source, (x, y, z) -> source.setPixel(x, y, z, 100 + r.nextDouble() * 4900));
        double[] minMax = source.getMinAndMax(null);
        ImageFloat16Scale t = TypeConverter.toFloat16(source, null);
        assertEquals(minMax[0], t.getValueOffset(), 1e-9);
        assertEquals(65535. / (minMax[1] - minMax[0]), t.getScale(), 1e-6);
        double tol = (minMax[1] - minMax[0]) / 65535 / 2 + 1e-6;
        BoundingBox.loop(source, (x, y, z) -> assertEquals(source.getPixel(x, y, z), t.getPixel(x, y, z), tol));
        // same-type conversion with null output: duplicate-like copy with the same scale and offset (no requantization)
        ImageFloat16Scale t2 = TypeConverter.toFloat16(t, null);
        assertEquals(t.getScale(), t2.getScale(), 0);
        assertEquals(t.getValueOffset(), t2.getValueOffset(), 0);
        BoundingBox.loop(t, (x, y, z) -> assertEquals(t.getPixel(x, y, z), t2.getPixel(x, y, z), 0));
        // same class with the same scale and offset: paste into the given output
        ImageFloat16Scale out = new ImageFloat16Scale("out", t, t.getScale(), t.getValueOffset());
        assertSame(out, TypeConverter.toFloat16(t, out));
        // different offset: values are re-encoded, not pasted raw (scale covering [0, max] so nothing saturates)
        ImageFloat16Scale out2 = new ImageFloat16Scale("out2", t, 65535. / minMax[1], 0);
        ImageFloat16Scale res = TypeConverter.toFloat16(t, out2);
        assertSame(out2, res);
        double tol2 = minMax[1] / 65535 / 2 + 1e-6;
        BoundingBox.loop(t, (x, y, z) -> assertEquals(t.getPixel(x, y, z), res.getPixel(x, y, z), tol2));
    }
}