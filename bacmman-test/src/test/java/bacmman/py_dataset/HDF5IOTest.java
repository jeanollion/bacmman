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
package bacmman.py_dataset;

import bacmman.image.BoundingBox;
import bacmman.image.Image;
import bacmman.image.ImageFloat;
import bacmman.image.ImageFloat16;
import bacmman.image.ImageFloat16Scale;
import bacmman.image.ImageFloat8Scale;
import bacmman.image.ImageFloatU8Scale;
import bacmman.image.ImageShort;
import bacmman.image.LazyImage5DPlane;
import ch.systemsx.cisd.hdf5.HDF5DataSetInformation;
import ch.systemsx.cisd.hdf5.IHDF5Reader;
import ch.systemsx.cisd.hdf5.IHDF5Writer;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.Random;
import java.util.function.Function;

import static org.junit.Assert.assertEquals;

/**
 * {@link HDF5IO#saveImage} must write lower-precision floating point images (ImageFloat16: raw IEEE half bits
 * in short[][]; ImageFloat16Scale / ImageFloat8Scale / ImageFloatU8Scale: raw values with scale/offset)
 * as FLOAT32 datasets carrying the decoded values, never by copying their primitive arrays as if they were
 * float data. ImageFloat and ImageShort must keep their previous output (FLOAT32 / uint16 with raw values).
 */
public class HDF5IOTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    static final int X = 10, Y = 8, Z = 2;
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

    private File newFile(String name) {
        return new File(folder.getRoot(), name);
    }

    private Object writeAndRead(Image image, boolean channelLast, int compression, String fileName, HDF5IO.DTYPE expectedType) {
        File f = newFile(fileName);
        IHDF5Writer writer = HDF5IO.getWriter(f, false);
        HDF5IO.saveImage(image, writer, "ds", channelLast, compression);
        writer.close();
        IHDF5Reader reader = HDF5IO.getReader(f);
        try {
            HDF5DataSetInformation info = reader.object().getDataSetInformation("ds");
            assertEquals(fileName + ": dataset type", expectedType, HDF5IO.getType(info));
            switch (expectedType) {
                case FLOAT32:
                    return reader.float32().readMDArray("ds").getAsFlatArray();
                case SHORT:
                    return reader.uint16().readMDArray("ds").getAsFlatArray();
                default:
                    throw new IllegalArgumentException("unexpected type " + expectedType);
            }
        } finally {
            reader.close();
        }
    }

    /** expected flat value of a plain Image (T=1, C=1, Z planes) stored with dims {T,C,Z,Y,X} or {T,Z,Y,X,C} or {T,C,Y,X} ... */
    private void assertPlaneValues(String message, Image image, Object flat, boolean channelLast) {
        float[] data = (float[]) flat;
        assertEquals(message + ": size", image.sizeXYZ(), data.length);
        int xy = 0;
        for (int t = 0; t < 1; ++t) {
            for (int c = 0; c < 1; ++c) {
                for (int z = 0; z < image.sizeZ(); ++z) {
                    for (int y = 0; y < image.sizeY(); ++y) {
                        for (int x = 0; x < image.sizeX(); ++x) {
                            double ev = image.getPixel(x, y, z);
                            assertEquals(message + " at x=" + x + " y=" + y + " z=" + z, ev, data[xy++], 1e-6 * Math.max(1, Math.abs(ev)));
                        }
                    }
                }
            }
        }
    }

    @Test
    public void testSaveImageLowPrecisionTypes() {
        Image[] images = {
                makeFloat16("f16"),
                makeFloat16Scale("f16scale"),
                makeFloatU8Scale("fu8scale"),
                makeFloat8Scale("f8scale"),
                makeFloat16Scale("f16scale2"),
        };
        for (int i = 0; i < images.length; ++i) {
            for (boolean channelLast : new boolean[]{false, true}) {
                for (int compression : new int[]{0, 4}) {
                    String message = images[i].getName() + " channelLast=" + channelLast + " compression=" + compression;
                    Object flat = writeAndRead(images[i], channelLast, compression, "ds_" + i + "_" + channelLast + "_" + compression + ".h5", HDF5IO.DTYPE.FLOAT32);
                    assertPlaneValues(message, images[i], flat, channelLast);
                }
            }
        }
    }

    @Test
    public void testSaveImageFloatAndShortUnchanged() {
        // ImageFloat: FLOAT32 dataset with the same values
        ImageFloat imf = new ImageFloat("float", X, Y, Z);
        Random r = new Random(5);
        for (int z = 0; z < Z; ++z) for (int i = 0; i < X * Y; ++i) imf.getPixelArray()[z][i] = r.nextFloat() * 100;
        for (boolean channelLast : new boolean[]{false, true}) {
            for (int compression : new int[]{0, 4}) {
                String message = "ImageFloat channelLast=" + channelLast + " compression=" + compression;
                Object flat = writeAndRead(imf, channelLast, compression, "float_" + channelLast + "_" + compression + ".h5", HDF5IO.DTYPE.FLOAT32);
                float[] data = (float[]) flat;
                assertEquals(message + ": size", imf.sizeXYZ(), data.length);
                int idx = 0;
                for (int z = 0; z < Z; ++z) {
                    for (int i = 0; i < X * Y; ++i) {
                        assertEquals(message + " z=" + z + " i=" + i, imf.getPixelArray()[z][i], data[idx++], 0);
                    }
                }
            }
        }
        // ImageShort: uint16 dataset with the raw values
        ImageShort ims = new ImageShort("short", X, Y, Z);
        for (int z = 0; z < Z; ++z) for (int i = 0; i < X * Y; ++i) ims.getPixelArray()[z][i] = (short) r.nextInt(65536);
        for (boolean channelLast : new boolean[]{false, true}) {
            for (int compression : new int[]{0, 4}) {
                String message = "ImageShort channelLast=" + channelLast + " compression=" + compression;
                Object flat = writeAndRead(ims, channelLast, compression, "short_" + channelLast + "_" + compression + ".h5", HDF5IO.DTYPE.SHORT);
                short[] data = (short[]) flat;
                assertEquals(message + ": size", ims.sizeXYZ(), data.length);
                int idx = 0;
                for (int z = 0; z < Z; ++z) {
                    for (int i = 0; i < X * Y; ++i) {
                        assertEquals(message + " z=" + z + " i=" + i, ims.getPixelArray()[z][i], data[idx++]);
                    }
                }
            }
        }
    }

    /**
     * LazyImage5D changes position per (t, c): the conversion to float must happen inside the write loop,
     * not once up front. 2 time points x 2 channels x 2 z planes.
     */
    @Test
    public void testSaveImageLazy5D() {
        final int T = 2, C = 2;
        final ImageFloat16Scale[][] src = new ImageFloat16Scale[T][C]; // [t][c] -> image with Z planes
        for (int t = 0; t < T; ++t) {
            for (int c = 0; c < C; ++c) {
                src[t][c] = makeFloat16Scale("src_t" + t + "_c" + c);
            }
        }
        Function<int[], Image> generator = fcz -> src[fcz[0]][fcz[1]].getZPlane(fcz[2]);
        LazyImage5DPlane<ImageFloat16Scale> lazy = new LazyImage5DPlane<>("lazy", new ImageFloat16Scale("", 0, 0, 0, 1), generator, new int[]{T, C, Z});
        for (boolean channelLast : new boolean[]{false, true}) {
            for (int compression : new int[]{0, 4}) {
                String message = "lazy channelLast=" + channelLast + " compression=" + compression;
                Object flat = writeAndRead(lazy, channelLast, compression, "lazy_" + channelLast + "_" + compression + ".h5", HDF5IO.DTYPE.FLOAT32);
                float[] data = (float[]) flat;
                assertEquals(message + ": size", (long) T * C * Z * X * Y, (long) data.length);
                int idx = 0;
                if (channelLast) { // dims {T, Z, Y, X, C}: C varies fastest
                    for (int t = 0; t < T; ++t) {
                        for (int z = 0; z < Z; ++z) {
                            for (int y = 0; y < Y; ++y) {
                                for (int x = 0; x < X; ++x) {
                                    for (int c = 0; c < C; ++c) {
                                        double ev = src[t][c].getPixel(x, y, z);
                                        assertEquals(message + " t=" + t + " z=" + z + " x=" + x + " y=" + y + " c=" + c, ev, data[idx++], 1e-6 * Math.max(1, Math.abs(ev)));
                                    }
                                }
                            }
                        }
                    }
                } else { // dims {T, C, Z, Y, X}: X varies fastest
                    for (int t = 0; t < T; ++t) {
                        for (int c = 0; c < C; ++c) {
                            for (int z = 0; z < Z; ++z) {
                                for (int y = 0; y < Y; ++y) {
                                    for (int x = 0; x < X; ++x) {
                                        double ev = src[t][c].getPixel(x, y, z);
                                        assertEquals(message + " t=" + t + " c=" + c + " z=" + z + " x=" + x + " y=" + y, ev, data[idx++], 1e-6 * Math.max(1, Math.abs(ev)));
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Images larger than 512x512 are written line by line: the by-line path must decode values too.
     */
    @Test
    public void testSaveImageLargeByLine() {
        int sizeX = 600, sizeY = 550;
        ImageFloat16Scale im = makeLargeFloat16Scale(sizeX, sizeY);
        for (boolean channelLast : new boolean[]{false, true}) {
            String message = "large channelLast=" + channelLast;
            Object flat = writeAndRead(im, channelLast, 0, "large_" + channelLast + ".h5", HDF5IO.DTYPE.FLOAT32);
            float[] data = (float[]) flat;
            assertEquals(im.sizeXYZ(), data.length);
            int idx = 0;
            for (int z = 0; z < im.sizeZ(); ++z) {
                for (int y = 0; y < sizeY; ++y) {
                    for (int x = 0; x < sizeX; ++x) {
                        double ev = im.getPixel(x, y, z);
                        assertEquals(message + " x=" + x + " y=" + y, ev, data[idx++], 1e-6 * Math.max(1, Math.abs(ev)));
                    }
                }
            }
        }
    }
    private ImageFloat16Scale makeLargeFloat16Scale(int sizeX, int sizeY) {
        double[] so = ImageFloat16Scale.getOptimalScaleAndOffset(OFFSET, MAX);
        ImageFloat16Scale im = new ImageFloat16Scale("large", sizeX, sizeY, 1, so[0], so[1]);
        Random r = new Random(6);
        BoundingBox.loop(im, (x, y, z) -> im.setPixel(x, y, z, OFFSET + r.nextDouble() * (MAX - OFFSET)));
        return im;
    }
}