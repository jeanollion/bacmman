/*
 * Copyright (C) 2026 Jean Ollion
 *
 * This File is part of BACMMAN
 *
 * BACMMAN is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * BACMMAN is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with BACMMAN.  If not, see <http://www.gnu.org/licenses/>.
 */
package bacmman.image;

import bacmman.data_structure.dao.DiskBackedImageManager;
import bacmman.data_structure.dao.DiskBackedImageManagerImpl;
import bacmman.image.wrappers.ImgLib2ImageWrapper;
import bacmman.processing.Resize;
import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.*;

/**
 * Images whose primitive array holds encoded values (ImageFloat16, ImageFloat16Scale, ImageFloat8Scale, ImageFloatU8Scale)
 * must never have their raw arrays copied into an image with a different encoding (other class, or same class with another
 * scale / offset): e.g. frames converted by the TypeConverter transformation each have their own scale and offset.
 */
public class TestEncodingSafety {

    /** frame with values {v0, v1}, converted with its own optimal scale and offset */
    private static ImageFloat16Scale frame(double v0, double v1) {
        ImageFloat f = new ImageFloat("f", 2, 1, 1);
        f.setPixel(0, 0, 0, v0);
        f.setPixel(1, 0, 0, v1);
        return TypeConverter.toFloat16(f, null);
    }
    private static final double TOL = 1000. / 65535; // one quantization step of a [0, 1000] encoding

    @Test
    public void testPasteImageDifferentScaleAndOffset() {
        ImageFloat16Scale f0 = frame(0, 100), f1 = frame(500, 1000);
        assertNotEquals(f0.getScale(), f1.getScale(), 0);
        double[] so = ImageFloat16Scale.getOptimalScaleAndOffset(0, 1000);
        ImageFloat16Scale dest = new ImageFloat16Scale("dest", 4, 1, 1, so[0], so[1]);
        Image.pasteImage(f0, dest, new SimpleOffset(0, 0, 0));
        Image.pasteImage(f1, dest, new SimpleOffset(2, 0, 0));
        assertEquals(0, dest.getPixel(0, 0, 0), TOL);
        assertEquals(100, dest.getPixel(1, 0, 0), TOL);
        assertEquals(500, dest.getPixel(2, 0, 0), TOL);
        assertEquals(1000, dest.getPixel(3, 0, 0), TOL);
    }

    @Test
    public void testPasteIntoAssemblyTypeOfOtherByteCount() { // kymograph: 16-bit scaled frames pasted into a float image
        ImageFloat16Scale f0 = frame(0, 100), f1 = frame(500, 1000);
        Image kymo = Image.createEmptyImage("kymo", TypeConverter.assemblyType(f0), new SimpleImageProperties(new SimpleBoundingBox(0, 3, 0, 0, 0, 0), 1, 1));
        Image.pasteImage(f0, kymo, new SimpleOffset(0, 0, 0));
        Image.pasteImage(f1, kymo, new SimpleOffset(2, 0, 0));
        assertEquals(f0.getPixel(1, 0, 0), kymo.getPixel(1, 0, 0), 1e-4);
        assertEquals(f1.getPixel(0, 0, 0), kymo.getPixel(2, 0, 0), 1e-4);
        assertEquals(f1.getPixel(1, 0, 0), kymo.getPixel(3, 0, 0), 1e-4);
        // view of a region only
        Image kymo2 = Image.createEmptyImage("kymo2", TypeConverter.assemblyType(f1), new SimpleImageProperties(new SimpleBoundingBox(0, 0, 0, 0, 0, 0), 1, 1));
        Image.pasteImageView(f1, kymo2, null, new SimpleBoundingBox(1, 1, 0, 0, 0, 0));
        assertEquals(f1.getPixel(1, 0, 0), kymo2.getPixel(0, 0, 0), 1e-4);
        // masked paste
        ImageFloat kymo3 = new ImageFloat("kymo3", 2, 1, 1);
        Image.pasteImage(f1, new BlankMask(2, 1, 1), kymo3, null);
        assertEquals(f1.getPixel(0, 0, 0), kymo3.getPixel(0, 0, 0), 1e-4);
    }

    @Test
    public void testPasteImageSameEncodingIsExact() {
        ImageFloat16Scale f0 = frame(0, 100);
        ImageFloat16Scale dest = f0.newImage("dest", new SimpleImageProperties(new SimpleBoundingBox(0, 3, 0, 0, 0, 0), 1, 1));
        Image.pasteImage(f0, dest, new SimpleOffset(2, 0, 0));
        assertEquals(f0.getPixel(0, 0, 0), dest.getPixel(2, 0, 0), 0);
        assertEquals(f0.getPixel(1, 0, 0), dest.getPixel(3, 0, 0), 0);
    }

    @Test
    public void testPasteHalfFloatIntoScaledImage() { // same byte count and both floating point, but different encodings
        ImageFloat16 half = new ImageFloat16("h", 2, 1, 1);
        half.setPixel(0, 0, 0, 250);
        half.setPixel(1, 0, 0, 750);
        double[] so = ImageFloat16Scale.getOptimalScaleAndOffset(0, 1000);
        ImageFloat16Scale dest = new ImageFloat16Scale("dest", 2, 1, 1, so[0], so[1]);
        Image.pasteImage(half, dest, null);
        assertEquals(250, dest.getPixel(0, 0, 0), TOL);
        assertEquals(750, dest.getPixel(1, 0, 0), TOL);
    }

    @Test
    public void testPasteImageViewDifferentScaleAndOffset() {
        ImageFloat16Scale f1 = frame(500, 1000);
        double[] so = ImageFloat16Scale.getOptimalScaleAndOffset(0, 1000);
        ImageFloat16Scale dest = new ImageFloat16Scale("dest", 3, 1, 1, so[0], so[1]);
        Image.pasteImageView(f1, dest, new SimpleOffset(1, 0, 0), new SimpleBoundingBox(0, 1, 0, 0, 0, 0));
        assertEquals(0, dest.getPixel(0, 0, 0), TOL);
        assertEquals(500, dest.getPixel(1, 0, 0), TOL);
        assertEquals(1000, dest.getPixel(2, 0, 0), TOL);
    }

    @Test
    public void testPasteFloatU8ScaleDifferentScale() {
        ImageFloatU8Scale s = new ImageFloatU8Scale("s", 1, 1, 1, 2); // precision 0.5
        s.setPixel(0, 0, 0, 10);
        ImageFloatU8Scale dest = new ImageFloatU8Scale("d", 1, 1, 1, 10); // precision 0.1
        Image.pasteImage(s, dest, null);
        assertEquals(10, dest.getPixel(0, 0, 0), 0.1);
    }

    @Test
    public void testCastKeepsSourceOnlyWithSameEncoding() {
        ImageFloat16Scale f0 = frame(0, 100), f0bis = frame(0, 100), f1 = frame(500, 1000);
        assertSame(f0bis, TypeConverter.cast(f0bis, Image.copyType(f0)));
        double[] so = ImageFloat16Scale.getOptimalScaleAndOffset(0, 1000);
        ImageFloat16Scale wide = new ImageFloat16Scale("type", 0, 0, 0, so[0], so[1]);
        Image res = TypeConverter.cast(f1, wide);
        assertNotSame(f1, res);
        assertEquals(500, res.getPixel(0, 0, 0), TOL);
        assertEquals(1000, res.getPixel(1, 0, 0), TOL);
    }

    @Test
    public void testNewImageWithFloatArrayAndLowPrecisionType() {
        ImageFloat16Scale type = frame(0, 100);
        float[][] values = new float[][]{{-3, 2000}};
        Image res = Image.newImage(values, 2, type);
        assertTrue(res instanceof ImageFloat16Scale);
        assertEquals(-3, res.getPixel(0, 0, 0), 2003. / 65535);
        assertEquals(2000, res.getPixel(1, 0, 0), 2003. / 65535);
        Image half = Image.newImage(new double[]{1.5, -2.25}, 2, new ImageFloat16("", 0, 0, 0));
        assertTrue(half instanceof ImageFloat16);
        assertEquals(1.5, half.getPixel(0, 0, 0), 0);
        assertEquals(-2.25, half.getPixel(1, 0, 0), 0);
    }

    @Test
    public void testResampleLowPrecisionImages() {
        ImageFloat source = new ImageFloat("s", 4, 4, 1);
        for (int xy = 0; xy < 16; ++xy) source.setPixel(xy, 0, 100 + 10 * xy);
        Image[] inputs = new Image[]{TypeConverter.toFloat16(source, null), TypeConverter.toHalfFloat(source, null), TypeConverter.toFloatU8(source, null)};
        for (Image in : inputs) {
            Image res = Resize.resample(in, ImgLib2ImageWrapper.INTERPOLATION.NEAREST, 8, 8);
            assertEquals(in.getClass(), res.getClass());
            assertEquals(8, res.sizeX());
            double[] mm = res.getMinAndMax(null);
            assertEquals(in.getClass().getSimpleName(), 100, mm[0], 1.5);
            assertEquals(in.getClass().getSimpleName(), 250, mm[1], 1.5);
        }
    }

    @Test
    public void testMergeZPlanesDifferentEncodings() {
        ImageFloat16Scale f0 = frame(0, 100), f1 = frame(500, 1000);
        Image merged = Image.mergeZPlanes(Arrays.asList(f0, f1));
        assertEquals(2, merged.sizeZ());
        assertTrue("class kept (re-encoded over the range of all planes)", merged instanceof ImageFloat16Scale);
        assertEquals(0, merged.getPixel(0, 0, 0), TOL);
        assertEquals(100, merged.getPixel(1, 0, 0), TOL);
        assertEquals(500, merged.getPixel(0, 0, 1), TOL);
        assertEquals(1000, merged.getPixel(1, 0, 1), TOL);
        // same encoding: raw arrays are shared, the class is kept
        ImageFloat16Scale f0bis = f0.duplicate("bis");
        Image merged2 = Image.mergeZPlanes(Arrays.asList(f0, f0bis));
        assertTrue(merged2 instanceof ImageFloat16Scale);
        assertEquals(100, merged2.getPixel(1, 0, 1), 1e-3);
    }

    @Test
    public void testDiskBackedImageRejectsDifferentEncoding() throws Exception {
        DiskBackedImageManager manager = new DiskBackedImageManagerImpl(DiskBackedImageManagerImpl.getDefaultTempDir().toString());
        try {
            ImageFloat16Scale f0 = frame(0, 100), f1 = frame(500, 1000);
            SimpleDiskBackedImage<ImageFloat16Scale> dbi = (SimpleDiskBackedImage<ImageFloat16Scale>) manager.createDiskBackedImage(f0, true, false);
            assertFalse("different scale/offset", dbi.setImage(f1));
            assertTrue("same encoding", dbi.setImage(f0.duplicate("dup")));
            SimpleDiskBackedImage dbiRaw = dbi;
            assertFalse("other class with the same byte count", dbiRaw.setImage(new ImageFloat16("h", 2, 1, 1)));
        } finally {
            manager.clear(true);
        }
    }

    @Test
    public void testAssemblyType() {
        assertTrue(TypeConverter.assemblyType(frame(0, 100)) instanceof ImageFloat);
        assertTrue(TypeConverter.assemblyType(new ImageFloatU8Scale("", 0, 0, 0, 2)) instanceof ImageFloat);
        assertTrue(TypeConverter.assemblyType(new ImageFloat8Scale("", 0, 0, 0, 2)) instanceof ImageFloat);
        assertTrue(TypeConverter.assemblyType(new ImageFloat16("", 0, 0, 0)) instanceof ImageFloat16);
        assertTrue(TypeConverter.assemblyType(new ImageShort("", 0, 0, 0)) instanceof ImageShort);
        ImageFloat16Scale calibrated = frame(0, 100);
        calibrated.setCalibration(0.065, 0.3);
        assertEquals(0.065, TypeConverter.assemblyType(calibrated).getScaleXY(), 0);
        assertEquals(0.3, TypeConverter.assemblyType(calibrated).getScaleZ(), 0);
    }

    @Test
    public void testSameEncoding() {
        ImageFloat16Scale f0 = frame(0, 100);
        assertTrue(Image.sameEncoding(f0, f0.duplicate("d")));
        assertFalse(Image.sameEncoding(f0, frame(500, 1000)));
        assertFalse(Image.sameEncoding(f0, new ImageFloat16("h", 1, 1, 1)));
        assertFalse(Image.sameEncoding(new ImageShort("s", 1, 1, 1), new ImageFloat16("h", 1, 1, 1)));
        assertTrue(Image.sameEncoding(new ImageShort("s", 1, 1, 1), new ImageShort("s2", 2, 1, 1)));
        assertFalse(Image.sameEncoding(new ImageFloatU8Scale("a", 1, 1, 1, 2), new ImageFloatU8Scale("b", 1, 1, 1, 3)));
        assertFalse(Image.sameEncoding(new ImageFloat8Scale("a", 1, 1, 1, 2), new ImageFloat8Scale("b", 1, 1, 1, 3)));
    }

    // ---- encoding parameters changed after a disk-backed image copied its type ----

    @Test
    public void testDiskBackedInvertSurvivesSwapToDisk() throws Exception {
        DiskBackedImageManager manager = new DiskBackedImageManagerImpl(DiskBackedImageManagerImpl.getDefaultTempDir().toString());
        try {
            ImageFloat16Scale f = frame(10, 100);
            DiskBackedImage<ImageFloat16Scale> d = manager.createDiskBackedImage(f, true, false);
            assertTrue(d instanceof SimpleDiskBackedImage);
            d.invert(); // as the Invert pre-filter does in place
            assertTrue("type reports the current encoding", Image.sameEncoding(d, d.getImage()));
            assertEquals(90, d.getPixel(0, 0, 0), 1e-9);
            assertEquals(0, d.getPixel(1, 0, 0), 1e-9);
            d.freeMemory(true); // swapped to disk, then reloaded
            assertFalse(d.isOpen());
            assertEquals(90, d.getPixel(0, 0, 0), 1e-9);
            assertEquals(0, d.getPixel(1, 0, 0), 1e-9);
        } finally {
            manager.clear(true);
        }
    }

    private static Image gradient(Image type, int sizeX, int sizeY, double offset) {
        ImageFloat values = new ImageFloat("g", sizeX, sizeY, 1);
        for (int y = 0; y < sizeY; ++y) for (int x = 0; x < sizeX; ++x) values.setPixel(x, y, 0, offset + x + 3 * y);
        return TypeConverter.convertToClassOf(values, type);
    }

    @Test
    public void testTiledInvertUsesGlobalMaximum() throws Exception {
        int targetTileSize = TiledDiskBackedImage.targetTileSize;
        TiledDiskBackedImage.targetTileSize = 64; // several tiles with different maxima
        DiskBackedImageManager manager = new DiskBackedImageManagerImpl(DiskBackedImageManagerImpl.getDefaultTempDir().toString());
        try {
            for (Image type : new Image[]{new ImageFloat16Scale("", 0, 0, 0, 1), new ImageShort("", 0, 0, 0), new ImageFloat("", 0, 0, 0)}) {
                for (boolean tiledBeforeInvert : new boolean[]{true, false}) {
                    Image source = gradient(type, 20, 20, 50);
                    double max = source.getMinAndMax(null)[1];
                    double tol = source instanceof ImageFloat16Scale ? 2 * (max - 50) / 65535 : 1e-6;
                    TiledDiskBackedImage tiled = new TiledDiskBackedImage(source.duplicate("t"), manager, true);
                    tiled.setModified(true);
                    if (tiledBeforeInvert) {
                        tiled.freeMemory(true); // tiles written to disk, image released
                        assertFalse(tiled.isOpen());
                        assertTrue(tiled.streamTiles().count() > 1);
                    }
                    tiled.invert();
                    tiled.freeMemory(true); // to disk
                    String msg = type.getClass().getSimpleName() + (tiledBeforeInvert ? " tiled before invert" : " tiled after invert");
                    for (int y = 0; y < 20; ++y) for (int x = 0; x < 20; ++x) {
                        assertEquals(msg + " x=" + x + " y=" + y, max - source.getPixel(x, y, 0), tiled.getPixel(x, y, 0), tol);
                    }
                }
            }
        } finally {
            TiledDiskBackedImage.targetTileSize = targetTileSize;
            manager.clear(true);
        }
    }

    /**
     * Tiled disk-backed images of every lower-precision type (and byte / short): tiles written to disk and read back give the same values, and the assembled image has the class and encoding of the source
     */
    @Test
    public void testTiledRoundTripAllTypes() throws Exception {
        int targetTileSize = TiledDiskBackedImage.targetTileSize;
        TiledDiskBackedImage.targetTileSize = 64; // several tiles
        DiskBackedImageManager manager = new DiskBackedImageManagerImpl(DiskBackedImageManagerImpl.getDefaultTempDir().toString());
        try {
            Image[] types = new Image[]{new ImageFloat16("", 0, 0, 0), new ImageFloat16Scale("", 0, 0, 0, 1), new ImageFloat8Scale("", 0, 0, 0, 1), new ImageFloatU8Scale("", 0, 0, 0, 1), new ImageByte("", 0, 0, 0), new ImageShort("", 0, 0, 0)};
            for (Image type : types) {
                Image source = gradient(type, 20, 20, 50);
                String msg = source.getClass().getSimpleName();
                TiledDiskBackedImage tiled = new TiledDiskBackedImage(source.duplicate("t"), manager, true);
                tiled.setModified(true);
                tiled.freeMemory(true); // tiles written to disk, image released
                assertFalse(msg + " released", tiled.isOpen());
                assertTrue(msg + " several tiles", tiled.streamTiles().count() > 1);
                for (int y = 0; y < 20; ++y) for (int x = 0; x < 20; ++x) assertEquals(msg + " x=" + x + " y=" + y, source.getPixel(x, y, 0), tiled.getPixel(x, y, 0), 0);
                Image assembled = tiled.getImage();
                assertEquals(msg + " class", source.getClass(), assembled.getClass());
                assertTrue(msg + " encoding", Image.sameEncoding(source, assembled));
                for (int y = 0; y < 20; ++y) for (int x = 0; x < 20; ++x) assertEquals(msg + " assembled x=" + x + " y=" + y, source.getPixel(x, y, 0), assembled.getPixel(x, y, 0), 0);
            }
        } finally {
            TiledDiskBackedImage.targetTileSize = targetTileSize;
            manager.clear(true);
        }
    }
}
