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
import bacmman.image.ImageFloat;
import bacmman.image.ImageFloat16Scale;
import bacmman.image.ImageShort;
import bacmman.image.SimpleBoundingBox;
import ij.ImagePlus;
import ij.ImageStack;
import ij.io.FileInfo;
import ij.io.FileSaver;
import ij.io.Opener;
import ij.io.TiffDecoder;
import ij.measure.Calibration;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.lang.reflect.Method;
import java.util.Random;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * ImageFloat16Scale images are stored as uncompressed uint16 TIFF with an ImageJ calibration
 * description (cf=STRAIGHT_LINE, c0=offset, c1=1/scale) and a "bacmman_encoding=ImageFloat16Scale"
 * marker, and read back as ImageFloat16Scale.
 */
public class TestCalibratedTiff {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private static final double OFFSET = -12.5;
    private static final double MAX = 840.25;
    private static final double PIXEL_SIZE = 0.065;
    private static final double Z_SIZE = 0.3;

    private ImageFloat16Scale makeImage(int sizeX, int sizeY, int sizeZ, String name) {
        double[] so = ImageFloat16Scale.getOptimalScaleAndOffset(OFFSET, MAX);
        ImageFloat16Scale im = new ImageFloat16Scale(name, sizeX, sizeY, sizeZ, so[0], so[1]);
        Random r = new Random(42);
        BoundingBox.loop(im, (x, y, z) -> im.setPixel(x, y, z, OFFSET + r.nextDouble() * (MAX - OFFSET)));
        im.setCalibration(PIXEL_SIZE, Z_SIZE);
        return im;
    }

    private void assertSameImage(ImageFloat16Scale source, ImageFloat16Scale target, int zOffset, int nPlanes) {
        assertEquals(source.sizeX(), target.sizeX());
        assertEquals(source.sizeY(), target.sizeY());
        assertEquals(nPlanes, target.sizeZ());
        assertEquals(source.getScale(), target.getScale(), 0.0); // exact: c1 = 1/scale written with full double precision
        assertEquals(source.getValueOffset(), target.getValueOffset(), 0.0); // exact: c0 written with full double precision
        for (int z = 0; z < nPlanes; ++z) {
            assertArrayEquals("raw pixels of plane " + (z + zOffset), source.getPixelArray()[z + zOffset], target.getPixelArray()[z]);
        }
    }

    @Test
    public void testWriteRead2D() throws Exception {
        ImageFloat16Scale im = makeImage(37, 23, 1, "test2d");
        String path = new File(folder.getRoot(), "test2d.tif").getAbsolutePath();
        ImageWriter.writeToFile(im, path, ImageFormat.TIF);
        Image res = ImageReaderFile.openImage(path);
        assertTrue("expected ImageFloat16Scale but got " + res.getClass(), res instanceof ImageFloat16Scale);
        assertSameImage(im, (ImageFloat16Scale) res, 0, 1);
        assertEquals(PIXEL_SIZE, res.getScaleXY(), 1e-6); // pixel size goes through the XResolution rational tag
    }

    @Test
    public void testWriteRead3D() throws Exception {
        ImageFloat16Scale im = makeImage(17, 13, 3, "test3d");
        String path = new File(folder.getRoot(), "test3d.tif").getAbsolutePath();
        ImageWriter.writeToFile(im, path, ImageFormat.TIF);
        Image res = ImageReaderFile.openImage(path);
        assertTrue("expected ImageFloat16Scale but got " + res.getClass(), res instanceof ImageFloat16Scale);
        assertSameImage(im, (ImageFloat16Scale) res, 0, 3);
        assertEquals(PIXEL_SIZE, res.getScaleXY(), 1e-6);
        assertEquals(Z_SIZE, res.getScaleZ(), 1e-9); // z spacing goes through the description string: exact

        // ImageJ side: the file must be a calibrated 16-bit TIFF
        Opener opener = new Opener();
        opener.setSilentMode(true);
        ImagePlus imp = opener.openImage(path);
        assertTrue("ImageJ could not open " + path, imp != null);
        assertEquals(16, imp.getBitDepth());
        Calibration cal = imp.getCalibration();
        assertEquals(Calibration.STRAIGHT_LINE, cal.getFunction());
        assertEquals("\u00B5m", cal.getUnit()); // ImageJ sanitizes "um" to "\u00B5m" (also for files written by ImageJ itself)
        assertEquals(PIXEL_SIZE, cal.pixelWidth, 1e-6);
        assertEquals(Z_SIZE, cal.pixelDepth, 1e-9);
        // calibrated values must match the BACMMAN values
        for (int z = 0; z < im.sizeZ(); ++z) {
            short[] plane = im.getPixelArray()[z];
            for (int i = 0; i < plane.length; ++i) {
                int raw = plane[i] & 0xffff;
                double bacmmanValue = im.getPixel(i % im.sizeX(), i / im.sizeX(), z);
                assertEquals("calibrated value of raw " + raw + " in plane " + z, bacmmanValue, cal.getCValue(raw), 1e-9 * Math.max(1, Math.abs(bacmmanValue)));
            }
        }
        // uncompressed (fast reads; pixels directly addressable)
        TiffDecoder td = new TiffDecoder(new File(path).getParent(), new File(path).getName());
        FileInfo[] infos = td.getTiffInfo();
        assertEquals(FileInfo.COMPRESSION_NONE, infos[0].compression);
    }

    @Test
    public void testCropAndZRangeRead() throws Exception {
        ImageFloat16Scale im = makeImage(20, 18, 4, "testcrop");
        String path = new File(folder.getRoot(), "testcrop.tif").getAbsolutePath();
        ImageWriter.writeToFile(im, path, ImageFormat.TIF);
        // cropped read: x 2..10, y 3..15, z 0..1
        Image res = ImageReaderFile.openImage(path, new ImageIOCoordinates(new SimpleBoundingBox(2, 10, 3, 15, 0, 1)));
        assertTrue("expected ImageFloat16Scale but got " + res.getClass(), res instanceof ImageFloat16Scale);
        ImageFloat16Scale resF16 = (ImageFloat16Scale) res;
        assertEquals(9, resF16.sizeX());
        assertEquals(13, resF16.sizeY());
        assertEquals(2, resF16.sizeZ());
        assertEquals(im.getScale(), resF16.getScale(), 0.0);
        assertEquals(im.getValueOffset(), resF16.getValueOffset(), 0.0);
        for (int z = 0; z < 2; ++z) {
            for (int y = 3; y <= 15; ++y) {
                for (int x = 2; x <= 10; ++x) {
                    assertEquals("pixel " + x + "," + y + "," + z, im.getPixel(x, y, z), resF16.getPixel(x - 2, y - 3, z), 0.0);
                }
            }
        }
        // per-slice read: z 1..2 (full width)
        Image res2 = ImageReaderFile.openImage(path, new ImageIOCoordinates(new SimpleBoundingBox(0, -1, 0, -1, 1, 2)));
        assertTrue("expected ImageFloat16Scale but got " + res2.getClass(), res2 instanceof ImageFloat16Scale);
        assertSameImage(im, (ImageFloat16Scale) res2, 1, 2);
    }

    @Test
    public void testOtherTypesUnchanged() throws Exception {
        // ImageShort
        ImageShort shortIm = new ImageShort("short", 11, 7, 2);
        Random r = new Random(7);
        BoundingBox.loop(shortIm, (x, y, z) -> shortIm.setPixel(x, y, z, r.nextInt(2001) - 1000));
        shortIm.setCalibration(0.065, 0.3);
        String shortPath = new File(folder.getRoot(), "short.tif").getAbsolutePath();
        ImageWriter.writeToFile(shortIm, shortPath, ImageFormat.TIF);
        Image resShort = ImageReaderFile.openImage(shortPath);
        assertTrue("expected ImageShort but got " + resShort.getClass(), resShort instanceof ImageShort);
        assertArrayEquals(shortIm.getPixelArray()[0], ((ImageShort) resShort).getPixelArray()[0]);
        assertArrayEquals(shortIm.getPixelArray()[1], ((ImageShort) resShort).getPixelArray()[1]);

        // ImageFloat
        ImageFloat floatIm = new ImageFloat("float", 11, 7, 2);
        BoundingBox.loop(floatIm, (x, y, z) -> floatIm.setPixel(x, y, z, r.nextFloat() * 100 - 50));
        floatIm.setCalibration(0.065, 0.3);
        String floatPath = new File(folder.getRoot(), "float.tif").getAbsolutePath();
        ImageWriter.writeToFile(floatIm, floatPath, ImageFormat.TIF);
        Image resFloat = ImageReaderFile.openImage(floatPath);
        assertTrue("expected ImageFloat but got " + resFloat.getClass(), resFloat instanceof ImageFloat);
        assertArrayEquals(floatIm.getPixelArray()[0], ((ImageFloat) resFloat).getPixelArray()[0], 0f);
        assertArrayEquals(floatIm.getPixelArray()[1], ((ImageFloat) resFloat).getPixelArray()[1], 0f);

        // uncompressed 16-bit TIFF with an ImageJ STRAIGHT_LINE calibration but no BACMMAN marker: still ImageShort
        short[] pix = new short[100];
        for (int i = 0; i < pix.length; ++i) pix[i] = (short) (i * 100);
        ImageStack stack = new ImageStack(10, 10, 1);
        stack.setPixels(pix, 1);
        ImagePlus ijImp = new ImagePlus("ijcalibrated", stack);
        Calibration ijCal = new Calibration();
        ijCal.setFunction(Calibration.STRAIGHT_LINE, new double[]{-32768.0, 1.0}, "Gray Value");
        ijCal.pixelWidth = 0.065;
        ijCal.pixelHeight = 0.065;
        ijCal.setUnit("um");
        ijImp.setCalibration(ijCal);
        String ijPath = new File(folder.getRoot(), "ijcalibrated.tif").getAbsolutePath();
        new FileSaver(ijImp).saveAsTiff(ijPath);
        Image resIJ = ImageReaderFile.openImage(ijPath);
        assertTrue("expected ImageShort for non-marker file but got " + resIJ.getClass(), resIJ instanceof ImageShort);
        assertArrayEquals(pix, ((ImageShort) resIJ).getPixelArray()[0]);
    }

    @Test
    public void testLocalTIFImageDAORoundTrip() throws Exception {
        ImageFloat16Scale im = makeImage(15, 12, 3, "dao");
        LocalTIFImageDAO dao = new LocalTIFImageDAO("pos0", folder.getRoot().getAbsolutePath(), i -> true);
        dao.writePreProcessedImage(im, 0, 0);
        Image res = dao.openPreProcessedImage(0, 0);
        assertTrue("expected ImageFloat16Scale but got " + res.getClass(), res instanceof ImageFloat16Scale);
        assertSameImage(im, (ImageFloat16Scale) res, 0, 3);
        assertEquals(PIXEL_SIZE, res.getScaleXY(), 1e-6);
        assertEquals(Z_SIZE, res.getScaleZ(), 1e-9);
    }

    /** files written before uncompressed storage (Deflate, one IFD per plane, written by Bio-Formats) must still be read */
    @Test
    public void testReadLegacyDeflate() throws Exception {
        ImageFloat16Scale im = makeImage(15, 12, 3, "legacy");
        Calibration cal = new Calibration();
        cal.pixelWidth = im.getScaleXY(); cal.pixelHeight = im.getScaleXY(); cal.setUnit("um");
        cal.pixelDepth = im.getScaleZ();
        cal.setFunction(Calibration.STRAIGHT_LINE, new double[]{im.getValueOffset(), 1.0/im.getScale()}, "Gray Value");
        Method desc = ImageWriter.class.getDeclaredMethod("imageJDescription", Image.class, Calibration.class);
        desc.setAccessible(true);
        Method write = ImageWriter.class.getDeclaredMethod("writePlanesTiff", String.class, int.class, int.class, short[][].class, String.class, double.class, int.class);
        write.setAccessible(true);
        String path = new File(folder.getRoot(), "legacy.tif").getAbsolutePath();
        write.invoke(null, path, im.sizeX(), im.sizeY(), im.getPixelArray(), desc.invoke(null, im, cal) + ImageWriter.FLOAT16_SCALE_ENCODING_MARKER + "\n", im.getScaleXY(), 1);
        assertTrue(new TiffDecoder(folder.getRoot().getAbsolutePath() + File.separator, "legacy.tif").getTiffInfo()[0].compression != FileInfo.COMPRESSION_NONE); // Deflate
        Image res = ImageReaderFile.openImage(path);
        assertTrue("expected ImageFloat16Scale but got " + res.getClass(), res instanceof ImageFloat16Scale);
        assertSameImage(im, (ImageFloat16Scale) res, 0, 3);
    }
}
