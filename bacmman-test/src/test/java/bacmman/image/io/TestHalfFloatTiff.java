/*
 * Copyright (C) 2018 Jean Ollion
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
package bacmman.image.io;

import bacmman.data_structure.dao.LocalTIFImageDAO;
import bacmman.image.BoundingBox;
import bacmman.image.Image;
import bacmman.image.ImageFloat16;
import bacmman.image.SimpleBoundingBox;
import ij.io.Opener;
import ij.ImagePlus;
import loci.common.RandomAccessInputStream;
import loci.formats.FormatTools;
import loci.formats.tiff.IFD;
import loci.formats.tiff.IFDList;
import loci.formats.tiff.TiffParser;
import loci.formats.tiff.TiffRational;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * ImageFloat16 images are stored as standard half-float TIFF (BitsPerSample 16, SampleFormat 3, Deflate)
 * with the raw IEEE-754 half bits (no cast to float) and an ImageJ description carrying the BACMMAN marker,
 * and read back as ImageFloat16 (ImageJ's TIF reader refuses 16-bit float TIFFs, so these files are read
 * with Bio-Formats' TiffParser).
 */
public class TestHalfFloatTiff {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private static final double PIXEL_SIZE = 0.065;
    private static final double Z_SIZE = 0.3;

    /** values covering negatives, fractions, subnormals, max finite, infinities and NaN */
    private static final float[] SPECIAL_VALUES = {
        0f, -0f, 1f, -1f, 0.5f, -0.25f, 1.5f, -3.25f,
        65504f, -65504f, // max finite half value
        Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY,
        Float.NaN,
        6.103515625e-5f, // smallest normal half (2^-14)
        3.0517578125e-5f, // 2^-15
        5.960464477539063e-8f, // smallest subnormal half (2^-24)
        1.1920928955078125e-7f, // 2^-23, subnormal
    };

    private ImageFloat16 makeImage(int sizeX, int sizeY, int sizeZ, String name) {
        ImageFloat16 im = new ImageFloat16(name, sizeX, sizeY, sizeZ);
        final int[] i = {0};
        BoundingBox.loop(im, (x, y, z) -> im.setPixel(x, y, z, SPECIAL_VALUES[i[0]++ % SPECIAL_VALUES.length]));
        im.setCalibration(PIXEL_SIZE, Z_SIZE);
        return im;
    }

    private void assertSameRaw(ImageFloat16 source, ImageFloat16 target, int zOffset, int nPlanes) {
        assertEquals(source.sizeX(), target.sizeX());
        assertEquals(source.sizeY(), target.sizeY());
        assertEquals(nPlanes, target.sizeZ());
        for (int z = 0; z < nPlanes; ++z) {
            assertArrayEquals("raw half bits of plane " + (z + zOffset), source.getPixelArray()[z + zOffset], target.getPixelArray()[z]);
        }
    }

    private static void assertSameValue(float expected, float actual) {
        if (Float.isNaN(expected)) assertTrue("expected NaN but got " + actual, Float.isNaN(actual));
        else assertEquals(expected, actual, 0f);
    }

    @Test
    public void testWriteRead2D() throws Exception {
        ImageFloat16 im = makeImage(37, 23, 1, "test2d");
        String path = new File(folder.getRoot(), "test2d.tif").getAbsolutePath();
        ImageWriter.writeToFile(im, path, ImageFormat.TIF);
        Image res = ImageReaderFile.openImage(path);
        assertTrue("expected ImageFloat16 but got " + res.getClass(), res instanceof ImageFloat16);
        assertSameRaw(im, (ImageFloat16) res, 0, 1);
        assertEquals(PIXEL_SIZE, res.getScaleXY(), 1e-6); // pixel size goes through the XResolution rational tag
    }

    @Test
    public void testWriteRead3D() throws Exception {
        ImageFloat16 im = makeImage(17, 13, 3, "test3d");
        String path = new File(folder.getRoot(), "test3d.tif").getAbsolutePath();
        ImageWriter.writeToFile(im, path, ImageFormat.TIF);
        Image res = ImageReaderFile.openImage(path);
        assertTrue("expected ImageFloat16 but got " + res.getClass(), res instanceof ImageFloat16);
        assertSameRaw(im, (ImageFloat16) res, 0, 3);
        assertEquals(PIXEL_SIZE, res.getScaleXY(), 1e-6);
        assertEquals(Z_SIZE, res.getScaleZ(), 1e-9); // z spacing goes through the description string: exact
        // decoded values are identical (bit exact round trip through the half bits)
        for (int z = 0; z < 3; ++z) {
            for (int y = 0; y < im.sizeY(); ++y) {
                for (int x = 0; x < im.sizeX(); ++x) {
                    assertSameValue((float) im.getPixel(x, y, z), (float) ((ImageFloat16) res).getPixel(x, y, z));
                }
            }
        }
        // ImageJ must NOT be able to open this file (16-bit float TIFFs are refused): BACMMAN must not use the ImageJ Opener
        Opener opener = new Opener();
        opener.setSilentMode(true);
        ImagePlus imp = opener.openImage(path);
        assertTrue("ImageJ unexpectedly opened the half-float file", imp == null);
    }

    /**
     * The file must be a standard half-float TIFF readable by Bio-Formats (and thus by Fiji's Bio-Formats importer):
     * BitsPerSample 16, SampleFormat 3 (IEEE floating point), Deflate compression, and the pixel data decoded as
     * float32 by Bio-Formats must equal the ImageFloat16 values.
     */
    @Test
    public void testStandardHalfFloatTiff() throws Exception {
        ImageFloat16 im = makeImage(12, 9, 2, "standard");
        String path = new File(folder.getRoot(), "standard.tif").getAbsolutePath();
        ImageWriter.writeToFile(im, path, ImageFormat.TIF);

        // TIF tags of the first IFD
        RandomAccessInputStream in = new RandomAccessInputStream(path);
        try {
            TiffParser parser = new TiffParser(in);
            IFDList ifds = parser.getMainIFDs();
            assertEquals("one IFD per z plane", 2, ifds.size());
            IFD ifd = ifds.get(0);
            assertArrayEquals(new int[]{16}, ifd.getBitsPerSample());
            assertEquals("SampleFormat must be 3 (IEEE floating point)", 3, ifd.getIFDIntValue(IFD.SAMPLE_FORMAT, 1));
            assertEquals("Compression must be Deflate (8)", 8, ifd.getIFDIntValue(IFD.COMPRESSION, 1));
            assertEquals(12, ifd.getImageWidth());
            assertEquals(9, ifd.getImageLength());
            // BACMMAN marker in the description
            String desc = ifd.getComment();
            assertNotNull("description missing", desc);
            assertTrue("missing BACMMAN marker in description: " + desc, desc.contains(ImageWriter.FLOAT16_ENCODING_MARKER));
        } finally {
            in.close();
        }

        // Bio-Formats sees a float image whose values are the half values converted to float32
        loci.formats.ImageReader bfReader = new loci.formats.ImageReader();
        try {
            bfReader.setId(path);
            assertEquals("Bio-Formats must see a float image", FormatTools.FLOAT, bfReader.getPixelType());
            assertEquals(2, bfReader.getImageCount());
            for (int z = 0; z < 2; ++z) {
                byte[] buf = bfReader.openBytes(z);
                assertEquals(im.sizeX() * im.sizeY() * 4, buf.length);
                for (int i = 0; i < im.sizeX() * im.sizeY(); ++i) {
                    int bits = (buf[4 * i] & 0xff) | (buf[4 * i + 1] & 0xff) << 8 | (buf[4 * i + 2] & 0xff) << 16 | (buf[4 * i + 3] & 0xff) << 24;
                    float bfValue = Float.intBitsToFloat(bits);
                    float expected = ImageFloat16.toHalfFloat(im.getPixelArray()[z][i]);
                    assertSameValue(expected, bfValue);
                }
            }
        } finally {
            bfReader.close();
        }
    }

    @Test
    public void testCropAndZRangeRead() throws Exception {
        ImageFloat16 im = makeImage(20, 18, 4, "testcrop");
        String path = new File(folder.getRoot(), "testcrop.tif").getAbsolutePath();
        ImageWriter.writeToFile(im, path, ImageFormat.TIF);
        // cropped read: x 2..10, y 3..15, z 0..1
        Image res = ImageReaderFile.openImage(path, new ImageIOCoordinates(new SimpleBoundingBox(2, 10, 3, 15, 0, 1)));
        assertTrue("expected ImageFloat16 but got " + res.getClass(), res instanceof ImageFloat16);
        ImageFloat16 resF16 = (ImageFloat16) res;
        assertEquals(9, resF16.sizeX());
        assertEquals(13, resF16.sizeY());
        assertEquals(2, resF16.sizeZ());
        for (int z = 0; z < 2; ++z) {
            for (int y = 3; y <= 15; ++y) {
                for (int x = 2; x <= 10; ++x) {
                    assertArrayEquals("raw bits of pixel " + x + "," + y + "," + z,
                        new short[]{im.getPixelArray()[z][x + y * im.sizeX()]}, new short[]{resF16.getPixelArray()[z][(x - 2) + (y - 3) * resF16.sizeX()]});
                }
            }
        }
        assertEquals(PIXEL_SIZE, resF16.getScaleXY(), 1e-6);
        // per-slice read: z 1..2 (full width)
        Image res2 = ImageReaderFile.openImage(path, new ImageIOCoordinates(new SimpleBoundingBox(0, -1, 0, -1, 1, 2)));
        assertTrue("expected ImageFloat16 but got " + res2.getClass(), res2 instanceof ImageFloat16);
        assertSameRaw(im, (ImageFloat16) res2, 1, 2);
        assertEquals(Z_SIZE, ((ImageFloat16) res2).getScaleZ(), 1e-9);
    }

    @Test
    public void testLocalTIFImageDAORoundTrip() throws Exception {
        ImageFloat16 im = makeImage(15, 12, 3, "dao");
        LocalTIFImageDAO dao = new LocalTIFImageDAO("pos0", folder.getRoot().getAbsolutePath(), i -> true);
        dao.writePreProcessedImage(im, 0, 0);
        Image res = dao.openPreProcessedImage(0, 0);
        assertTrue("expected ImageFloat16 but got " + res.getClass(), res instanceof ImageFloat16);
        assertSameRaw(im, (ImageFloat16) res, 0, 3);
        assertEquals(PIXEL_SIZE, res.getScaleXY(), 1e-6);
        assertEquals(Z_SIZE, res.getScaleZ(), 1e-9);
    }

    @Test
    public void testGetImageInfoWorks() throws Exception {
        ImageFloat16 im = makeImage(10, 8, 2, "info");
        String path = new File(folder.getRoot(), "info.tif").getAbsolutePath();
        ImageWriter.writeToFile(im, path, ImageFormat.TIF);
        bacmman.utils.Pair<int[][], double[]> info = ImageReaderFile.getImageInfo(path);
        assertNotNull("getImageInfo returned null", info);
        assertEquals(1, info.key.length);
        assertEquals(10, info.key[0][2]);
        assertEquals(8, info.key[0][3]);
        assertEquals(2, info.key[0][4]);
        assertEquals(PIXEL_SIZE, info.value[0], 1e-6);
    }
}