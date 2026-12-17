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

import bacmman.image.BoundingBox;
import bacmman.image.Image;
import bacmman.image.ImageFloat;
import bacmman.image.ImageFloat16;
import bacmman.image.ImageFloat16Scale;
import bacmman.image.ImageFloat8Scale;
import bacmman.image.ImageFloatU8Scale;
import bacmman.image.ImageShort;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Paths;
import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Series writers (OME-TIF / Bio-Formats via {@link ImageWriter#writeToFile(String, String, ImageFormat, Image[][]...)}
 * and the IJ TIF hyperstack path) must write lower-precision floating point images
 * (ImageFloat16, ImageFloat16Scale, ImageFloat8Scale, ImageFloatU8Scale) as float32 with their decoded values:
 * their primitive arrays hold raw bits or raw values with a scale/offset, and a single float32 hyperstack
 * cannot hold a different scale/offset per image.
 */
public class TestSeriesWriterLowPrecision {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    static final int T = 2, C = 2, Z = 2, X = 20, Y = 15;
    static final double OFFSET = -12.5, MAX = 840.25;

    private ImageFloat16 makeFloat16(String name) {
        ImageFloat16 im = new ImageFloat16(name, X, Y, Z);
        Random r = new Random(1);
        BoundingBox.loop(im, (x, y, z) -> im.setPixel(x, y, z, (r.nextDouble() * 2 - 1) * 500));
        return im;
    }
    private ImageFloat16Scale makeFloat16Scale(String name) {
        double[] so = ImageFloat16Scale.getOptimalScaleAndOffset(OFFSET, MAX);
        ImageFloat16Scale im = new ImageFloat16Scale(name, X, Y, Z, so[0], so[1]);
        Random r = new Random(2);
        BoundingBox.loop(im, (x, y, z) -> im.setPixel(x, y, z, OFFSET + r.nextDouble() * (MAX - OFFSET)));
        return im;
    }
    private ImageFloatU8Scale makeFloatU8Scale(String name) {
        double scale = ImageFloatU8Scale.getOptimalScale(0, 1000);
        ImageFloatU8Scale im = new ImageFloatU8Scale(name, X, Y, Z, scale);
        Random r = new Random(3);
        BoundingBox.loop(im, (x, y, z) -> im.setPixel(x, y, z, r.nextDouble() * 1000));
        return im;
    }
    private ImageFloat8Scale makeFloat8Scale(String name) {
        double scale = ImageFloat8Scale.getOptimalScale(-250, 250);
        ImageFloat8Scale im = new ImageFloat8Scale(name, X, Y, Z, scale);
        Random r = new Random(4);
        BoundingBox.loop(im, (x, y, z) -> im.setPixel(x, y, z, (r.nextDouble() * 2 - 1) * 250));
        return im;
    }

    /** Builds a 1-series x T x C matrix of images made by {@param maker} and returns it (expected images are not kept: the comparison uses the decoded values of the written images) */
    private Image[][][] makeSeries(String namePrefix, java.util.function.Function<String, Image> maker) {
        Image[][][] tc = new Image[1][T][C];
        for (int t = 0; t < T; ++t) {
            for (int c = 0; c < C; ++c) {
                tc[0][t][c] = maker.apply(namePrefix + "_t" + t + "_c" + c);
            }
        }
        return tc;
    }

    private void assertSeriesWrittenAsFloat32(Image[][][] expectedTC, String path) throws Exception {
        for (int t = 0; t < T; ++t) {
            for (int c = 0; c < C; ++c) {
                Image expected = expectedTC[0][t][c];
                ImageReaderFile reader = new ImageReaderFile(path);
                Image res;
                try {
                    res = reader.openImage(new ImageIOCoordinates(0, c, t));
                } finally {
                    reader.closeReader();
                }
                assertTrue("t="+t+" c="+c+": expected a float image but got "+res.getClass(), res instanceof ImageFloat);
                assertEquals("t="+t+" c="+c+" sizeZ", Z, res.sizeZ());
                for (int z = 0; z < Z; ++z) {
                    for (int x = 0; x < X; ++x) {
                        for (int y = 0; y < Y; ++y) {
                            double ev = expected.getPixel(x, y, z);
                            double av = res.getPixel(x, y, z);
                            assertEquals("t="+t+" c="+c+" z="+z+" x="+x+" y="+y, ev, av, 1e-6 * Math.max(1, Math.abs(ev)));
                        }
                    }
                }
            }
        }
    }

    private void checkSeries(java.util.function.Function<String, Image> maker, String name) throws Exception {
        Image[][][] tc = makeSeries(name, maker);
        // OME-TIF series
        ImageWriter.writeToFile(folder.getRoot().getAbsolutePath(), name + "_ome", ImageFormat.OMETIF, tc);
        String omePath = Paths.get(folder.getRoot().getAbsolutePath(), name + "_ome" + ImageFormat.OMETIF).toString();
        assertSeriesWrittenAsFloat32(tc, omePath);
        // IJ TIF hyperstack series (single series only)
        ImageWriter.writeToFile(folder.getRoot().getAbsolutePath(), name + "_tif", ImageFormat.TIF, tc);
        String tifPath = Paths.get(folder.getRoot().getAbsolutePath(), name + "_tif.tif").toString();
        assertSeriesWrittenAsFloat32(tc, tifPath);
    }

    @Test
    public void testFloat16ScaleSeries() throws Exception {
        checkSeries(this::makeFloat16Scale, "f16scale");
    }
    @Test
    public void testFloat16Series() throws Exception {
        checkSeries(this::makeFloat16, "f16");
    }
    @Test
    public void testFloatU8ScaleSeries() throws Exception {
        checkSeries(this::makeFloatU8Scale, "fu8scale");
    }
    @Test
    public void testFloat8ScaleSeries() throws Exception {
        checkSeries(this::makeFloat8Scale, "f8scale");
    }

    /**
     * Single-image Bio-Formats path (writeToFile(image, path, extension)): ImageFloat16Scale with an offset
     * must be written as float32 with decoded values (castToIJ1ImageType), not as raw values.
     */
    @Test
    public void testSingleImageBioFormatFloat16Scale() throws Exception {
        ImageFloat16Scale im = makeFloat16Scale("single_f16scale");
        String path = new File(folder.getRoot(), "single_f16scale" + ImageFormat.OMETIF).getAbsolutePath();
        ImageWriter.writeToFile(im, path, ImageFormat.OMETIF);
        Image res = ImageReaderFile.openImage(path);
        assertTrue("expected ImageFloat but got " + res.getClass(), res instanceof ImageFloat);
        assertEquals(Z, res.sizeZ());
        for (int z = 0; z < Z; ++z) {
            for (int x = 0; x < X; ++x) {
                for (int y = 0; y < Y; ++y) {
                    double ev = im.getPixel(x, y, z);
                    assertEquals("z="+z+" x="+x+" y="+y, ev, res.getPixel(x, y, z), 1e-6 * Math.max(1, Math.abs(ev)));
                }
            }
        }
    }

    /**
     * Regression: ImageShort and ImageFloat series must keep the same output as before (type and values).
     */
    @Test
    public void testImageShortSeriesUnchanged() throws Exception {
        Image[][][] tc = new Image[1][T][C];
        Random r = new Random(7);
        for (int t = 0; t < T; ++t) {
            for (int c = 0; c < C; ++c) {
                ImageShort im = new ImageShort("s_t" + t + "_c" + c, X, Y, Z);
                for (int i = 0; i < Z; ++i) {
                    for (int j = 0; j < X * Y; ++j) {
                        im.getPixelArray()[i][j] = (short) r.nextInt(65536);
                    }
                }
                tc[0][t][c] = im;
            }
        }
        ImageWriter.writeToFile(folder.getRoot().getAbsolutePath(), "short_ome", ImageFormat.OMETIF, tc);
        String path = Paths.get(folder.getRoot().getAbsolutePath(), "short_ome" + ImageFormat.OMETIF).toString();
        for (int t = 0; t < T; ++t) {
            for (int c = 0; c < C; ++c) {
                ImageReaderFile reader = new ImageReaderFile(path);
                Image res;
                try {
                    res = reader.openImage(new ImageIOCoordinates(0, c, t));
                } finally {
                    reader.closeReader();
                }
                assertTrue("expected ImageShort but got " + res.getClass(), res instanceof ImageShort);
                ImageShort expected = (ImageShort) tc[0][t][c];
                for (int z = 0; z < Z; ++z) {
                    for (int i = 0; i < X * Y; ++i) {
                        assertEquals("t="+t+" c="+c+" z="+z+" i="+i, (double) (expected.getPixelArray()[z][i] & 0xffff), res.getPixel(i % X, i / X, z), 0); // ImageShort is unsigned
                    }
                }
            }
        }
    }

    @Test
    public void testImageFloatSeriesUnchanged() throws Exception {
        Image[][][] tc = new Image[1][T][C];
        Random r = new Random(8);
        for (int t = 0; t < T; ++t) {
            for (int c = 0; c < C; ++c) {
                ImageFloat im = new ImageFloat("f_t" + t + "_c" + c, X, Y, Z);
                for (int z = 0; z < Z; ++z) {
                    for (int i = 0; i < X * Y; ++i) {
                        im.getPixelArray()[z][i] = r.nextFloat();
                    }
                }
                tc[0][t][c] = im;
            }
        }
        ImageWriter.writeToFile(folder.getRoot().getAbsolutePath(), "float_ome", ImageFormat.OMETIF, tc);
        String path = Paths.get(folder.getRoot().getAbsolutePath(), "float_ome" + ImageFormat.OMETIF).toString();
        for (int t = 0; t < T; ++t) {
            for (int c = 0; c < C; ++c) {
                ImageReaderFile reader = new ImageReaderFile(path);
                Image res;
                try {
                    res = reader.openImage(new ImageIOCoordinates(0, c, t));
                } finally {
                    reader.closeReader();
                }
                assertTrue("expected ImageFloat but got " + res.getClass(), res instanceof ImageFloat);
                ImageFloat expected = (ImageFloat) tc[0][t][c];
                for (int z = 0; z < Z; ++z) {
                    for (int i = 0; i < X * Y; ++i) {
                        assertEquals("t="+t+" c="+c+" z="+z+" i="+i, expected.getPixelArray()[z][i], res.getPixel(i % X, i / X, z), 0);
                    }
                }
            }
        }
    }

    @Test
    public void testTifSeriesWriterLeavesCallerArrayUnchanged() {
        // a float image forces the whole hyperstack to float32: the caller's array must still hold its own images
        ImageShort s0 = new ImageShort("s0", 4, 3, 1), s1 = new ImageShort("s1", 4, 3, 1);
        ImageFloat f = new ImageFloat("f", 4, 3, 1);
        s0.setPixel(1, 1, 0, 1000); s1.setPixel(2, 1, 0, 2000); f.setPixel(0, 0, 0, 1.5);
        Image[][] imageTC = new Image[][]{{s0, f}, {s1, f}};
        ImageWriter.writeToFile(folder.getRoot().getAbsolutePath(), "series_caller", ImageFormat.TIF, imageTC);
        assertSame(s0, imageTC[0][0]);
        assertSame(f, imageTC[0][1]);
        assertSame(s1, imageTC[1][0]);
        assertSame(f, imageTC[1][1]);
        assertTrue("file written", new File(folder.getRoot(), "series_caller.tif").exists());
    }
}
