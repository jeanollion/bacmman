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
package bacmman.data_structure.dao;

import bacmman.image.*;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.Arrays;
import java.io.File;
import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;

import static org.junit.Assert.*;

/**
 * ZarrImageDAO: pre-processed images stored as a Zarr v3 sharded store (one array per channel).
 * Round trips for all image types and layouts, missing / deleted / re-written frames, size and type
 * changes, single-frame channels, isEmpty / eraseAll, concurrent writes and reads, configuration
 * parameters (default TIFF, legacy JSON) and TIFF &lt;-&gt; Zarr conversion.
 */
public class TestZarrImageDAO {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private static final double PIXEL_SIZE = 0.065;
    private static final double Z_SIZE = 0.3;
    private static final double OFFSET = -12.5;
    private static final double MAX = 840.25;

    private String dir() {
        return folder.getRoot().getAbsolutePath();
    }

    private ZarrImageDAO dao(ZarrImageDAO.Layout layout) {
        return new ZarrImageDAO("pos0", dir(), i -> false, () -> 4, layout);
    }
    private ZarrImageDAO dao(int nFrames, ZarrImageDAO.Layout layout) {
        return new ZarrImageDAO("pos0", dir(), i -> false, () -> nFrames, layout);
    }
    private ZarrImageDAO.Layout layout(int ct, int cy, int cx, int framesPerFile, ZarrImageDAO.Compression comp, int level) {
        return new ZarrImageDAO.Layout(ct, cy, cx, framesPerFile, comp, level);
    }

    // ------------------------------------------------------------------ image factories

    private ImageByte makeByte(int X, int Y, int Z, String name, long seed) {
        ImageByte im = new ImageByte(name, X, Y, Z);
        Random r = new Random(seed);
        for (int z = 0; z < Z; ++z) for (int y = 0; y < Y; ++y) for (int x = 0; x < X; ++x) im.setPixel(x, y, z, r.nextInt(251));
        im.setCalibration(PIXEL_SIZE, Z_SIZE);
        return im;
    }
    private ImageShort makeShort(int X, int Y, int Z, String name, long seed) {
        ImageShort im = new ImageShort(name, X, Y, Z);
        Random r = new Random(seed);
        for (int z = 0; z < Z; ++z) for (int y = 0; y < Y; ++y) for (int x = 0; x < X; ++x) im.setPixel(x, y, z, r.nextInt(30000));
        im.setCalibration(PIXEL_SIZE, Z_SIZE);
        return im;
    }
    private ImageInt makeInt(int X, int Y, int Z, String name, long seed) {
        ImageInt im = new ImageInt(name, X, Y, Z);
        Random r = new Random(seed);
        for (int z = 0; z < Z; ++z) for (int y = 0; y < Y; ++y) for (int x = 0; x < X; ++x) im.setPixel(x, y, z, r.nextInt(2000000) - 1000000);
        im.setCalibration(PIXEL_SIZE, Z_SIZE);
        return im;
    }
    private ImageFloat makeFloat(int X, int Y, int Z, String name, long seed) {
        ImageFloat im = new ImageFloat(name, X, Y, Z);
        Random r = new Random(seed);
        for (int z = 0; z < Z; ++z) for (int y = 0; y < Y; ++y) for (int x = 0; x < X; ++x) im.setPixel(x, y, z, r.nextFloat() * 1000);
        im.setCalibration(PIXEL_SIZE, Z_SIZE);
        return im;
    }
    private ImageDouble makeDouble(int X, int Y, int Z, String name, long seed) {
        ImageDouble im = new ImageDouble(name, X, Y, Z);
        Random r = new Random(seed);
        for (int z = 0; z < Z; ++z) for (int y = 0; y < Y; ++y) for (int x = 0; x < X; ++x) im.setPixel(x, y, z, r.nextDouble() * 1e6);
        im.setCalibration(PIXEL_SIZE, Z_SIZE);
        return im;
    }
    private ImageFloat16 makeHalf(int X, int Y, int Z, String name, long seed) {
        ImageFloat16 im = new ImageFloat16(name, X, Y, Z);
        Random r = new Random(seed);
        for (int z = 0; z < Z; ++z) for (int y = 0; y < Y; ++y) for (int x = 0; x < X; ++x) im.setPixel(x, y, z, r.nextFloat() * 10);
        im.setCalibration(PIXEL_SIZE, Z_SIZE);
        return im;
    }
    private ImageFloat16Scale makeHalfScale(int X, int Y, int Z, String name, long seed) {
        double[] so = ImageFloat16Scale.getOptimalScaleAndOffset(OFFSET, MAX);
        ImageFloat16Scale im = new ImageFloat16Scale(name, X, Y, Z, so[0], so[1]);
        Random r = new Random(seed);
        for (int z = 0; z < Z; ++z) for (int y = 0; y < Y; ++y) for (int x = 0; x < X; ++x) im.setPixel(x, y, z, OFFSET + r.nextDouble() * (MAX - OFFSET));
        im.setCalibration(PIXEL_SIZE, Z_SIZE);
        return im;
    }
    private ImageFloat8Scale make8Scale(int X, int Y, int Z, String name, long seed) {
        ImageFloat8Scale im = new ImageFloat8Scale(name, X, Y, Z, 255.0 / (MAX - OFFSET));
        Random r = new Random(seed);
        for (int z = 0; z < Z; ++z) for (int y = 0; y < Y; ++y) for (int x = 0; x < X; ++x) im.setPixel(x, y, z, OFFSET + r.nextDouble() * (MAX - OFFSET));
        im.setCalibration(PIXEL_SIZE, Z_SIZE);
        return im;
    }
    private ImageFloatU8Scale makeU8Scale(int X, int Y, int Z, String name, long seed) {
        ImageFloatU8Scale im = new ImageFloatU8Scale(name, X, Y, Z, 255.0 / (MAX - OFFSET));
        Random r = new Random(seed);
        for (int z = 0; z < Z; ++z) for (int y = 0; y < Y; ++y) for (int x = 0; x < X; ++x) im.setPixel(x, y, z, OFFSET + r.nextDouble() * (MAX - OFFSET));
        im.setCalibration(PIXEL_SIZE, Z_SIZE);
        return im;
    }

    private void assertSameImage(String msg, Image source, Image target) {
        assertEquals(msg+": sizeX", source.sizeX(), target.sizeX());
        assertEquals(msg+": sizeY", source.sizeY(), target.sizeY());
        assertEquals(msg+": sizeZ", source.sizeZ(), target.sizeZ());
        assertEquals(msg+": type", source.getImageType().getClass(), target.getImageType().getClass());
        assertEquals(msg+": scaleXY", source.getScaleXY(), target.getScaleXY(), 1e-6);
        assertEquals(msg+": scaleZ", source.getScaleZ(), target.getScaleZ(), 1e-9);
        Object[] sp = source.getPixelArray(), tp = target.getPixelArray();
        assertEquals(msg+": planes", sp.length, tp.length);
        for (int z = 0; z < sp.length; ++z) {
            if (sp[z] instanceof byte[]) assertArrayEquals(msg+": plane " + z, (byte[]) sp[z], (byte[]) tp[z]);
            else if (sp[z] instanceof short[]) assertArrayEquals(msg+": plane " + z, (short[]) sp[z], (short[]) tp[z]);
            else if (sp[z] instanceof int[]) assertArrayEquals(msg+": plane " + z, (int[]) sp[z], (int[]) tp[z]);
            else if (sp[z] instanceof float[]) assertArrayEquals(msg+": plane " + z, (float[]) sp[z], (float[]) tp[z], 0f);
            else if (sp[z] instanceof double[]) assertArrayEquals(msg+": plane " + z, (double[]) sp[z], (double[]) tp[z], 0.0);
            else fail("unexpected plane type " + sp[z].getClass());
        }
        if (source instanceof ImageFloat16Scale) assertSameEncoding((ImageFloat16Scale) source, (ImageFloat16Scale) target);
        else if (source instanceof ImageFloat8Scale) assertEquals(((ImageFloat8Scale) source).getScale(), ((ImageFloat8Scale) target).getScale(), 0.0);
        else if (source instanceof ImageFloatU8Scale) assertEquals(((ImageFloatU8Scale) source).getScale(), ((ImageFloatU8Scale) target).getScale(), 0.0);
    }

    private void assertSameImage(Image source, Image target) {
        assertEquals(source.sizeX(), target.sizeX());
        assertEquals(source.sizeY(), target.sizeY());
        assertEquals(source.sizeZ(), target.sizeZ());
        assertEquals(source.getImageType().getClass(), target.getImageType().getClass());
        assertEquals(source.getScaleXY(), target.getScaleXY(), 1e-6); // the TIFF path goes through the XResolution rational tag (float precision)
        assertEquals(source.getScaleZ(), target.getScaleZ(), 1e-9);
        Object[] sp = source.getPixelArray(), tp = target.getPixelArray();
        assertEquals(sp.length, tp.length);
        for (int z = 0; z < sp.length; ++z) {
            if (sp[z] instanceof byte[]) assertArrayEquals("plane " + z, (byte[]) sp[z], (byte[]) tp[z]);
            else if (sp[z] instanceof short[]) assertArrayEquals("plane " + z, (short[]) sp[z], (short[]) tp[z]);
            else if (sp[z] instanceof int[]) assertArrayEquals("plane " + z, (int[]) sp[z], (int[]) tp[z]);
            else if (sp[z] instanceof float[]) assertArrayEquals("plane " + z, (float[]) sp[z], (float[]) tp[z], 0f);
            else if (sp[z] instanceof double[]) assertArrayEquals("plane " + z, (double[]) sp[z], (double[]) tp[z], 0.0);
            else fail("unexpected plane type " + sp[z].getClass());
        }
        if (source instanceof ImageFloat16Scale) assertSameEncoding((ImageFloat16Scale) source, (ImageFloat16Scale) target);
        else if (source instanceof ImageFloat8Scale) assertEquals(((ImageFloat8Scale) source).getScale(), ((ImageFloat8Scale) target).getScale(), 0.0);
        else if (source instanceof ImageFloatU8Scale) assertEquals(((ImageFloatU8Scale) source).getScale(), ((ImageFloatU8Scale) target).getScale(), 0.0);
    }
    private static void assertSameEncoding(ImageFloat16Scale source, ImageFloat16Scale target) {
        assertEquals(source.getScale(), target.getScale(), 0.0);
        assertEquals(source.getValueOffset(), target.getValueOffset(), 0.0);
    }

    // ------------------------------------------------------------------ tests

    /** every supported image type round trips (raw pixels exact, type and calibration preserved) */
    @Test
    public void testRoundTripAllTypes() throws Exception {
        ZarrImageDAO d = dao(layout(1, 0, 0, 0, ZarrImageDAO.Compression.NONE, 1));
        List<Image> images = new ArrayList<>();
        images.add(makeByte(11, 7, 2, "byte", 1));
        images.add(makeShort(11, 7, 2, "short", 2));
        images.add(makeInt(11, 7, 2, "int", 3));
        images.add(makeFloat(11, 7, 2, "float", 4));
        images.add(makeDouble(11, 7, 2, "double", 5));
        images.add(makeHalf(11, 7, 2, "half", 6));
        images.add(makeHalfScale(11, 7, 2, "halfscale", 7));
        images.add(make8Scale(11, 7, 2, "8scale", 8));
        images.add(makeU8Scale(11, 7, 2, "u8scale", 9));
        for (int c = 0; c < images.size(); ++c) {
            for (int t = 0; t < 4; ++t) d.writePreProcessedImage(images.get(c), c, t);
        }
        for (int c = 0; c < images.size(); ++c) {
            for (int t = 0; t < 4; ++t) {
                Image res = d.openPreProcessedImage(c, t);
                assertSameImage(images.get(c), res);
            }
        }
        d.freeMemory();
    }

    /** 2D (single plane) and 3D images, sizes that are not multiples of the chunk size */
    @Test
    public void testRoundTripNonMultipleSizes2D3D() throws Exception {
        ZarrImageDAO d = dao(layout(2, 7, 13, 3, ZarrImageDAO.Compression.NONE, 1));
        Image im2d = makeFloat(37, 23, 1, "f2d", 11);
        Image im3d = makeFloat(37, 23, 3, "f3d", 12);
        d.writePreProcessedImage(im2d, 0, 0); // 2D image on channel 0
        d.writePreProcessedImage(im3d, 1, 1); // 3D image on channel 1 (a different Z would recreate the array of channel 0)
        assertSameImage(im2d, d.openPreProcessedImage(0, 0));
        assertSameImage(im3d, d.openPreProcessedImage(1, 1));
        // with compression too
        ZarrImageDAO dz = dao(layout(1, 5, 9, 0, ZarrImageDAO.Compression.ZSTD, 5));
        dz.writePreProcessedImage(im2d, 0, 0);
        dz.writePreProcessedImage(im3d, 1, 1);
        assertSameImage(im2d, dz.openPreProcessedImage(0, 0));
        assertSameImage(im3d, dz.openPreProcessedImage(1, 1));
        d.freeMemory(); dz.freeMemory();
    }

    /** every chunk layout preset round trips, with and without compression */
    @Test
    public void testAllPresets() throws Exception {
        ZarrImageDAO.Layout[] layouts = {
            layout(1, 0, 16, 0, ZarrImageDAO.Compression.NONE, 1),     // KYMOGRAPH
            layout(8, 0, 16, 0, ZarrImageDAO.Compression.NONE, 1),     // KYMOGRAPH_SLOW_DISK (uncompressed: several frames per chunk)
            layout(1, 128, 128, 0, ZarrImageDAO.Compression.NONE, 1),  // TILES
            layout(1, 0, 0, 0, ZarrImageDAO.Compression.NONE, 1),      // FRAME
            layout(1, 0, 16, 0, ZarrImageDAO.Compression.GZIP, 1),     // compressed kymograph
            layout(1, 128, 128, 0, ZarrImageDAO.Compression.ZSTD, 3),  // compressed tiles
        };
        for (int li = 0; li < layouts.length; ++li) {
            ZarrImageDAO d = dao(10, layouts[li]);
            Image[] ims = new Image[10];
            for (int t = 0; t < 10; ++t) {
                ims[t] = makeHalfScale(23, 17, 2, "preset" + li + "t" + t, 100 * li + t);
                d.writePreProcessedImage(ims[t], 0, t);
            }
            for (int t = 0; t < 10; ++t) assertSameImage(ims[t], d.openPreProcessedImage(0, t));
            d.freeMemory();
        }
    }

    /** all compressions round trip; the array metadata declares the codec actually used */
    @Test
    public void testAllCompressions() throws Exception {
        ZarrImageDAO.Compression[] comps = {ZarrImageDAO.Compression.NONE, ZarrImageDAO.Compression.GZIP, ZarrImageDAO.Compression.ZSTD};
        for (ZarrImageDAO.Compression comp : comps) {
            int level = comp == ZarrImageDAO.Compression.GZIP ? 9 : 19;
            ZarrImageDAO d = dao(layout(1, 0, 16, 0, comp, level));
            Image im = makeHalfScale(40, 30, 2, "comp", 42);
            d.writePreProcessedImage(im, 0, 0);
            assertSameImage(im, d.openPreProcessedImage(0, 0));
            String meta = new String(java.nio.file.Files.readAllBytes(new File(d.storeDir(), "c00/zarr.json").toPath()), "UTF-8");
            if (comp == ZarrImageDAO.Compression.GZIP) assertTrue("gzip codec expected in " + meta, meta.contains("\"name\":\"gzip\""));
            else if (comp == ZarrImageDAO.Compression.ZSTD) assertTrue("zstd codec expected in " + meta, meta.contains("\"name\":\"zstd\""));
            else assertFalse("no codec expected in " + meta, meta.contains("\"name\":\"gzip\"") || meta.contains("\"name\":\"zstd\""));
            d.freeMemory();
            // a fresh instance must parse the metadata and read the frame back
            ZarrImageDAO d2 = new ZarrImageDAO("pos0", dir(), i -> false, () -> 4, layout(1, 0, 16, 0, comp, level));
            assertSameImage(im, d2.openPreProcessedImage(0, 0));
            d2.freeMemory();
        }
    }

    /** compressed chunks are actually smaller than the raw data for compressible images */
    @Test
    public void testCompressionReducesSize() throws Exception {
        Image smooth = new ImageFloat16Scale("smooth", 256, 256, 1, 100, 0);
        for (int y = 0; y < 256; ++y) for (int x = 0; x < 256; ++x) smooth.setPixel(x, y, 0, (x + y) * 0.5);
        smooth.setCalibration(PIXEL_SIZE, Z_SIZE);
        ZarrImageDAO raw = new ZarrImageDAO("posRaw", dir(), i -> false, () -> 4, layout(1, 0, 0, 0, ZarrImageDAO.Compression.NONE, 1));
        ZarrImageDAO gz = new ZarrImageDAO("posGz", dir(), i -> false, () -> 4, layout(1, 0, 0, 0, ZarrImageDAO.Compression.GZIP, 6));
        raw.writePreProcessedImage(smooth, 0, 0);
        gz.writePreProcessedImage(smooth, 0, 0);
        long rawSize = raw.shardFile(0, 0).length();
        long gzSize = gz.shardFile(0, 0).length();
        assertTrue("gzip shard (" + gzSize + ") should be smaller than raw shard (" + rawSize + ")", gzSize < rawSize / 2);
        raw.freeMemory(); gz.freeMemory();
    }

    /** a frame that was never written reads as missing; deletePreProcessedImage makes a written frame missing */
    @Test
    public void testMissingAndDeletedFrames() throws Exception {
        for (ZarrImageDAO.Compression comp : ZarrImageDAO.Compression.values()) {
            ZarrImageDAO d = dao(layout(1, 0, 16, 0, comp, 1));
            Image im0 = makeHalfScale(20, 12, 1, "m0", 1), im1 = makeHalfScale(20, 12, 1, "m1", 2), im2 = makeHalfScale(20, 12, 1, "m2", 3);
            d.writePreProcessedImage(im0, 0, 0);
            d.writePreProcessedImage(im1, 0, 1);
            d.writePreProcessedImage(im2, 0, 2);
            // frame 3 is addressable (T=4) but was never written
            try {
                d.openPreProcessedImage(0, 3);
                fail("expected FileNotFoundException for unwritten frame (" + comp + ")");
            } catch (FileNotFoundException e) { /* expected */ }
            d.deletePreProcessedImage(0, 1);
            try {
                d.openPreProcessedImage(0, 1);
                fail("expected FileNotFoundException for deleted frame (" + comp + ")");
            } catch (FileNotFoundException e) { /* expected */ }
            assertSameImage(im0, d.openPreProcessedImage(0, 0));
            assertSameImage(im2, d.openPreProcessedImage(0, 2));
            d.freeMemory();
        }
    }

    /** re-writing a frame returns the new data (compressed: old chunk bytes become an unused gap) */
    @Test
    public void testRewriteFrame() throws Exception {
        for (ZarrImageDAO.Compression comp : ZarrImageDAO.Compression.values()) {
            ZarrImageDAO d = dao(layout(1, 0, 16, 0, comp, 1));
            Image im1 = makeHalfScale(20, 12, 1, "r1", 1), im2 = makeHalfScale(20, 12, 1, "r2", 2);
            d.writePreProcessedImage(im1, 0, 0);
            d.writePreProcessedImage(im1, 0, 0); // rewrite with the same data
            d.writePreProcessedImage(im2, 0, 0); // rewrite with different data
            assertSameImage(im2, d.openPreProcessedImage(0, 0));
            d.freeMemory();
        }
    }

    /** an image whose size or type does not match the stored array recreates the array (with a warning) */
    @Test
    public void testSizeTypeChangeRecreatesArray() throws Exception {
        ZarrImageDAO d = dao(4, layout(1, 0, 0, 0, ZarrImageDAO.Compression.NONE, 1));
        ImageByte imB = makeByte(10, 10, 1, "b", 1);
        d.writePreProcessedImage(imB, 0, 0);
        assertSameImage(imB, d.openPreProcessedImage(0, 0));
        ImageFloat imF = makeFloat(20, 15, 1, "f", 2);
        d.writePreProcessedImage(imF, 0, 1); // different type and size -> array recreated
        assertSameImage(imF, d.openPreProcessedImage(0, 1));
        try {
            d.openPreProcessedImage(0, 0); // old data is gone: the array was recreated
            fail("expected FileNotFoundException after array recreation");
        } catch (FileNotFoundException e) { /* expected */ }
        d.freeMemory();
    }

    /**
     * re-processing with more frames than the stored array (e.g. trimming changed): the array must be recreated
     * before the first frame of the run is written, not at the first frame beyond the stored frame number (which would
     * erase the frames already written by this run)
     */
    @Test
    public void testFrameNumberChangeKeepsFramesOfTheRun() throws Exception {
        ZarrImageDAO d4 = dao(4, layout(1, 0, 16, 0, ZarrImageDAO.Compression.NONE, 1));
        for (int t = 0; t < 4; ++t) d4.writePreProcessedImage(makeShort(20, 12, 1, "old" + t, t), 0, t);
        d4.freeMemory();
        ZarrImageDAO d6 = dao(6, layout(1, 0, 16, 0, ZarrImageDAO.Compression.NONE, 1)); // new DAO instance, as after a configuration change
        Image[] images = new Image[6];
        for (int t = 0; t < 6; ++t) {
            images[t] = makeShort(20, 12, 1, "new" + t, 100 + t);
            d6.writePreProcessedImage(images[t], 0, t);
        }
        for (int t = 0; t < 6; ++t) assertSameImage(images[t], d6.openPreProcessedImage(0, t));
        d6.freeMemory();
    }

    /**
     * a new DAO instance (dataset re-opened, configuration reloaded) writing ONE frame (e.g. a modified frame saved back)
     * must keep the other frames and their per-frame encoding parameters
     */
    @Test
    public void testNewInstanceWriteKeepsOtherFrames() throws Exception {
        for (ZarrImageDAO.Compression comp : ZarrImageDAO.Compression.values()) {
            folder.delete(); folder.create();
            ZarrImageDAO.Layout l = layout(1, 0, 16, 0, comp, 1);
            ZarrImageDAO d1 = dao(4, l);
            Image[] images = new Image[4];
            for (int t = 0; t < 4; ++t) {
                images[t] = makeHalfScale(20, 12, 1, "f" + t, t + 1);
                d1.writePreProcessedImage(images[t], 0, t);
            }
            d1.freeMemory();
            ZarrImageDAO d2 = dao(4, l);
            images[2] = makeHalfScale(20, 12, 1, "f2bis", 99);
            d2.writePreProcessedImage(images[2], 0, 2);
            d2.freeMemory();
            ZarrImageDAO d3 = dao(4, l);
            for (int t = 0; t < 4; ++t) assertSameImage(images[t], d3.openPreProcessedImage(0, t));
            d3.freeMemory();
        }
    }

    /** a frame read then written back by the same DAO instance (shard first opened read-only) */
    @Test
    public void testReadThenWrite() throws Exception {
        for (ZarrImageDAO.Compression comp : ZarrImageDAO.Compression.values()) {
            folder.delete(); folder.create();
            ZarrImageDAO.Layout l = layout(1, 0, 16, 0, comp, 1);
            ZarrImageDAO d1 = dao(4, l);
            Image[] images = new Image[4];
            for (int t = 0; t < 4; ++t) {
                images[t] = makeShort(20, 12, 1, "f" + t, t + 1);
                d1.writePreProcessedImage(images[t], 0, t);
            }
            d1.freeMemory();
            ZarrImageDAO d2 = dao(4, l);
            assertSameImage(images[1], d2.openPreProcessedImage(0, 1)); // opens the shard read-only
            images[1] = makeShort(20, 12, 1, "f1bis", 77);
            d2.writePreProcessedImage(images[1], 0, 1);
            for (int t = 0; t < 4; ++t) assertSameImage(images[t], d2.openPreProcessedImage(0, t));
            d2.freeMemory();
        }
    }

    /** a new layout / compression in the configuration is applied when a position is re-processed */
    @Test
    public void testLayoutChangeAppliedOnRewrite() throws Exception {
        ZarrImageDAO d1 = dao(4, layout(1, 0, 16, 0, ZarrImageDAO.Compression.NONE, 1));
        for (int t = 0; t < 4; ++t) d1.writePreProcessedImage(makeShort(20, 12, 1, "a" + t, t), 0, t);
        d1.freeMemory();
        ZarrImageDAO d2 = dao(4, layout(1, 0, 0, 0, ZarrImageDAO.Compression.ZSTD, 3));
        Image im = makeShort(20, 12, 1, "b", 50);
        d2.writePreProcessedImage(im, 0, 0);
        assertSameImage(im, d2.openPreProcessedImage(0, 0));
        String meta = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(dir(), "pos0", "pre_processed.zarr", "c00", "zarr.json")), "UTF-8");
        assertTrue("new compression applied: " + meta, meta.contains("zstd"));
        try {
            d2.openPreProcessedImage(0, 1); // frames of the previous layout are gone
            fail("expected FileNotFoundException after array recreation");
        } catch (FileNotFoundException e) { /* expected */ }
        d2.freeMemory();
    }

    /** single-frame channels: every frame writes to t=0, the array has T=1 */
    @Test
    public void testSingleFrameChannel() throws Exception {
        ZarrImageDAO d = new ZarrImageDAO("pos0", dir(), i -> true, () -> 4, layout(1, 0, 0, 0, ZarrImageDAO.Compression.NONE, 1));
        Image im1 = makeHalfScale(10, 8, 1, "s1", 1), im2 = makeHalfScale(10, 8, 1, "s2", 2);
        d.writePreProcessedImage(im1, 0, 3); // frame 3 of a single-frame channel -> t=0
        d.writePreProcessedImage(im2, 0, 7); // frame 7 -> t=0, overwrites
        assertSameImage(im2, d.openPreProcessedImage(0, 3));
        assertSameImage(im2, d.openPreProcessedImage(0, 7));
        assertFalse(d.isEmpty());
        d.freeMemory();
    }

    /** isEmpty / eraseAll, and a fresh DAO instance reads an existing store from the metadata */
    @Test
    public void testIsEmptyEraseAllAndReopen() throws Exception {
        ZarrImageDAO d = dao(layout(1, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3));
        assertTrue(d.isEmpty());
        Image im = makeHalfScale(20, 12, 2, "e", 1);
        d.writePreProcessedImage(im, 0, 0);
        assertFalse(d.isEmpty());
        d.deletePreProcessedImage(0, 0);
        assertTrue("all index entries empty after deleting the only written frame", d.isEmpty());
        d.writePreProcessedImage(im, 0, 0);
        assertFalse(d.isEmpty());
        d.freeMemory();
        // a fresh instance (as after an experiment reload) reads the store from zarr.json
        ZarrImageDAO d2 = dao(layout(1, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3));
        assertSameImage(im, d2.openPreProcessedImage(0, 0));
        d2.eraseAll();
        assertTrue(d2.isEmpty());
        assertFalse(new File(d2.storeDir(), "c00").exists());
        d2.freeMemory();
    }

    /** concurrent writes from several threads (compressed: append allocator) and concurrent reads */
    @Test
    public void testConcurrentWritesAndReads() throws Exception {
        final int nThreads = 8, framesPerThread = 16;
        final int T = nThreads * framesPerThread;
        ZarrImageDAO d = new ZarrImageDAO("pos0", dir(), i -> false, () -> T, layout(1, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3));
        final Image[] images = new Image[T];
        for (int t = 0; t < T; ++t) images[t] = makeHalfScale(32, 24, 2, "c" + t, t);
        // readers that tolerate missing frames (they read while the writers write)
        final CountDownLatch start = new CountDownLatch(1);
        final List<Throwable> errors = new ArrayList<>();
        Thread reader = new Thread(() -> {
            try {
                start.await();
                for (int round = 0; round < 20; ++round) {
                    for (int t = 0; t < T; ++t) {
                        try {
                            Image res = d.openPreProcessedImage(0, t);
                            assertSameImage(images[t], res);
                        } catch (FileNotFoundException e) { /* not written yet */ }
                    }
                }
            } catch (Throwable e) { synchronized (errors) { errors.add(e); } }
        });
        reader.start();
        Thread[] writers = new Thread[nThreads];
        for (int th = 0; th < nThreads; ++th) {
            final int base = th * framesPerThread;
            writers[th] = new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < framesPerThread; ++i) d.writePreProcessedImage(images[base + i], 0, base + i);
                } catch (Throwable e) { synchronized (errors) { errors.add(e); } }
            });
            writers[th].start();
        }
        start.countDown();
        for (Thread w : writers) w.join();
        reader.join();
        synchronized (errors) {
            for (Throwable e : errors) fail("concurrent test error: " + e);
        }
        for (int t = 0; t < T; ++t) assertSameImage(images[t], d.openPreProcessedImage(0, t));
        d.freeMemory();
    }

    /** frames per file: several shard files, all frames readable */
    @Test
    public void testFramesPerFile() throws Exception {
        ZarrImageDAO d = new ZarrImageDAO("pos0", dir(), i -> false, () -> 10, layout(1, 0, 16, 3, ZarrImageDAO.Compression.NONE, 1));
        Image[] ims = new Image[10];
        for (int t = 0; t < 10; ++t) {
            ims[t] = makeHalfScale(20, 12, 1, "fpf" + t, t);
            d.writePreProcessedImage(ims[t], 0, t);
        }
        for (int s = 0; s < 4; ++s) assertTrue("shard " + s + " should exist", d.shardFile(0, s).isFile());
        assertFalse("shard 4 should not exist", d.shardFile(0, 4).exists());
        for (int t = 0; t < 10; ++t) assertSameImage(ims[t], d.openPreProcessedImage(0, t));
        d.freeMemory();
    }

    /** reading with bounds or a single plane (mirrors the TIFF reader contract) */
    @Test
    public void testBoundedReadsAtOffsetAllLayouts() throws Exception {
        int[][] chunkShapes = {{1, 0, 16}, {1, 8, 8}, {1, 5, 7}, {4, 0, 16}, {8, 0, 16}}; // (frames per chunk, height, width)
        for (int[] cs : chunkShapes) {
            for (ZarrImageDAO.Compression comp : ZarrImageDAO.Compression.values()) {
                folder.delete(); folder.create();
                ZarrImageDAO d = dao(6, layout(cs[0], cs[1], cs[2], 0, comp, 1));
                ImageFloat[] images = new ImageFloat[6];
                for (int t = 0; t < 6; ++t) {
                    images[t] = makeFloat(45, 23, 3, "bo" + t, 10 + t);
                    d.writePreProcessedImage(images[t], 0, t);
                }
                int[][] boxes = {{20, 31, 0, 22, 0, 2}, {17, 44, 9, 20, 1, 2}, {33, 33, 22, 22, 2, 2}, {0, 44, 0, 22, 0, 2}};
                for (int t : new int[]{0, 3, 5}) {
                    float[][] fp = images[t].getPixelArray();
                    for (int[] b : boxes) {
                        String msg = "chunks " + Arrays.toString(cs) + " " + comp + " t=" + t + " box " + Arrays.toString(b);
                        Image cropped = d.openPreProcessedImage(0, t, new SimpleBoundingBox(b[0], b[1], b[2], b[3], b[4], b[5]));
                        int sx = b[1] - b[0] + 1, sy = b[3] - b[2] + 1, sz = b[5] - b[4] + 1;
                        assertEquals(msg, sx, cropped.sizeX());
                        assertEquals(msg, sy, cropped.sizeY());
                        assertEquals(msg, sz, cropped.sizeZ());
                        float[][] cp = ((ImageFloat) cropped).getPixelArray();
                        for (int z = 0; z < sz; ++z)
                            for (int y = 0; y < sy; ++y)
                                for (int x = 0; x < sx; ++x)
                                    assertEquals(msg + " x=" + x + " y=" + y + " z=" + z, fp[z + b[4]][(y + b[2]) * 45 + (x + b[0])], cp[z][y * sx + x], 0f);
                    }
                }
                d.freeMemory();
            }
        }
    }

    @Test
    public void testBoundsAndPlaneReads() throws Exception {
        ZarrImageDAO d = dao(layout(1, 0, 0, 0, ZarrImageDAO.Compression.NONE, 1));
        Image im = makeFloat(20, 16, 3, "bb", 1);
        d.writePreProcessedImage(im, 0, 0);
        // cropped read: x 2..11, y 3..14, z 1..2
        Image cropped = d.openPreProcessedImage(0, 0, new SimpleBoundingBox(2, 11, 3, 14, 1, 2));
        assertEquals(10, cropped.sizeX());
        assertEquals(12, cropped.sizeY());
        assertEquals(2, cropped.sizeZ());
        assertEquals(2, cropped.getOffset().xMin());
        assertEquals(3, cropped.getOffset().yMin());
        float[][] fp = ((ImageFloat) im).getPixelArray();
        float[][] cp = ((ImageFloat) cropped).getPixelArray();
        for (int z = 0; z < 2; ++z)
            for (int y = 0; y < 12; ++y)
                for (int x = 0; x < 10; ++x)
                    assertEquals(fp[z + 1][(y + 3) * 20 + (x + 2)], cp[z][y * 10 + x], 0f);
        // single plane read
        Image plane = d.openPreProcessedImagePlane(2, 0, 0);
        assertEquals(1, plane.sizeZ());
        assertArrayEquals(fp[2], ((ImageFloat) plane).getPixelArray()[0], 0f);
        // out of range plane -> full stack (as ImageReaderFile)
        Image planeOOR = d.openPreProcessedImagePlane(9, 0, 0);
        assertEquals(3, planeOOR.sizeZ());
        d.freeMemory();
    }

    /** compression with more than one frame per chunk is allowed (the frames of a chunk block are buffered and
     * compressed once when complete): the Layout and the DAO constructors accept it */
    @Test
    public void testCompressionWithMultipleFramesPerChunkAllowed() {
        ZarrImageDAO.Layout l1 = new ZarrImageDAO.Layout(2, 0, 0, 0, ZarrImageDAO.Compression.GZIP, 1);
        assertEquals(2, l1.framesPerChunk);
        assertEquals(ZarrImageDAO.Compression.GZIP, l1.compression);
        ZarrImageDAO.Layout l2 = new ZarrImageDAO.Layout(8, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3);
        assertEquals(8, l2.framesPerChunk);
        assertEquals(ZarrImageDAO.Compression.ZSTD, l2.compression);
        new ZarrImageDAO.Layout(8, 0, 16, 0, ZarrImageDAO.Compression.NONE, 1); // uncompressed: allowed
        // frames per file < frames per chunk: allowed (the shard shape is rounded up to a multiple of the chunk), as before
        ZarrImageDAO.Layout l3 = new ZarrImageDAO.Layout(4, 0, 16, 2, ZarrImageDAO.Compression.ZSTD, 3);
        assertEquals(4, l3.framesPerChunk);
        assertEquals(2, l3.framesPerFile);
        ZarrImageDAO d = new ZarrImageDAO("pos0", dir(), i -> false, () -> 4, l3);
        assertNotNull(d);
        d.freeMemory();
    }

    /** getPreProcessedImageProperties reports the array size and calibration */
    @Test
    public void testProperties() throws Exception {
        ZarrImageDAO d = dao(layout(1, 0, 0, 0, ZarrImageDAO.Compression.NONE, 1));
        d.writePreProcessedImage(makeHalfScale(20, 12, 3, "p", 1), 0, 0);
        BlankMask props = d.getPreProcessedImageProperties(0);
        assertEquals(20, props.sizeX());
        assertEquals(12, props.sizeY());
        assertEquals(3, props.sizeZ());
        assertEquals(PIXEL_SIZE, props.getScaleXY(), 1e-9);
        assertEquals(Z_SIZE, props.getScaleZ(), 1e-9);
        try {
            d.getPreProcessedImageProperties(1);
            fail("expected FileNotFoundException for a channel without array");
        } catch (FileNotFoundException e) { /* expected */ }
        d.freeMemory();
    }

    /** the written store has the Zarr v3 sharded structure (group, array metadata, shard paths) */
    @Test
    public void testZarrStructure() throws Exception {
        ZarrImageDAO d = dao(4, layout(1, 0, 16, 0, ZarrImageDAO.Compression.GZIP, 1));
        d.writePreProcessedImage(makeHalfScale(20, 12, 1, "z", 1), 0, 0);
        File store = d.storeDir();
        String group = new String(java.nio.file.Files.readAllBytes(new File(store, "zarr.json").toPath()), "UTF-8");
        assertTrue(group.contains("\"zarr_format\":3"));
        assertTrue(group.contains("\"node_type\":\"group\""));
        String meta = new String(java.nio.file.Files.readAllBytes(new File(store, "c00/zarr.json").toPath()), "UTF-8");
        assertTrue(meta.contains("\"zarr_format\":3"));
        assertTrue(meta.contains("\"node_type\":\"array\""));
        assertTrue(meta.contains("\"dimension_names\":[\"t\",\"z\",\"y\",\"x\"]"));
        assertTrue(meta.contains("\"chunk_grid\":{\"name\":\"regular\""));
        assertTrue(meta.contains("\"name\":\"sharding_indexed\""));
        assertTrue(meta.contains("\"chunk_shape\":[1,1,12,16]")); // (ct, 1, cy, cx)
        assertTrue(meta.contains("\"index_location\":\"start\""));
        assertTrue(meta.contains("\"index_codecs\":[{\"name\":\"bytes\""));
        assertTrue(meta.contains("\"name\":\"gzip\""));
        ZarrImageDAO.MiniJson.parse(meta); // must be valid JSON
        assertTrue(d.shardFile(0, 0).isFile());
        assertTrue(new File(store, "c00/c/0/0/0/0").isFile()); // shard path: <channel>/c/<it>/<iz>/<iy>/<ix> (default chunk key encoding prefixes keys with "c")
        d.freeMemory();
    }

    /** TIFF -&gt; Zarr -&gt; TIFF conversion through ImageDAO.copyPreProcessedImages, missing frames skipped */
    @Test
    public void testConvertTIFFtoZarrAndBack() throws Exception {
        LocalTIFImageDAO tif = new LocalTIFImageDAO("pos0", dir(), i -> false);
        ZarrImageDAO zarr = dao(layout(1, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3));
        Image[] ims = new Image[6]; // 2 channels x 3 frames
        for (int c = 0; c < 2; ++c) {
            for (int t = 0; t < 3; ++t) {
                ims[c * 3 + t] = makeHalfScale(20, 12, 2, "c" + c + "t" + t, c * 10 + t);
                tif.writePreProcessedImage(ims[c * 3 + t], c, t);
            }
        }
        tif.deletePreProcessedImage(1, 1); // a missing frame in the source is skipped
        ImageDAO.copyPreProcessedImages(tif, zarr, 2, 3, t -> t);
        for (int c = 0; c < 2; ++c) {
            for (int t = 0; t < 3; ++t) {
                if (c == 1 && t == 1) {
                    try {
                        zarr.openPreProcessedImage(1, 1);
                        fail("expected FileNotFoundException for the frame skipped in the conversion");
                    } catch (FileNotFoundException e) { /* expected */ }
                } else {
                    assertSameImage(ims[c * 3 + t], zarr.openPreProcessedImage(c, t));
                }
            }
        }
        // and back to TIFF
        LocalTIFImageDAO tif2 = new LocalTIFImageDAO("pos1", dir(), i -> false);
        ImageDAO.copyPreProcessedImages(zarr, tif2, 2, 3, t -> t);
        for (int c = 0; c < 2; ++c) {
            for (int t = 0; t < 3; ++t) {
                if (c == 1 && t == 1) {
                    try {
                        tif2.openPreProcessedImage(1, 1);
                        fail("expected FileNotFoundException for the frame skipped in the conversion");
                    } catch (FileNotFoundException e) { /* expected */ }
                } else {
                    assertSameImage(ims[c * 3 + t], tif2.openPreProcessedImage(c, t));
                }
            }
        }
        tif.freeMemory(); zarr.freeMemory(); tif2.freeMemory();
    }

    // ------------------------------------------------------------------ compression with more than one frame per chunk

    private Image makeImage(Class<? extends Image> type, int X, int Y, int Z, int t, long seed) {
        String name = type.getSimpleName()+"_"+X+"x"+Y+"x"+Z+"_t"+t;
        if (type==ImageShort.class) return makeShort(X, Y, Z, name, seed+t);
        if (type==ImageFloat16Scale.class) return makeHalfScale(X, Y, Z, name, seed+t);
        throw new IllegalArgumentException("unsupported type "+type);
    }

    /** compressed multi-frame chunks: all frames written in random order from 8 threads, flush, a new DAO reads them
     * back exactly (full and bounded reads), the shard holds each chunk exactly once (no garbage), for several
     * layouts / types / sizes and a frame number that is not a multiple of the chunk size (last block partial) */
    @Test
    public void testCompressedMultiFrameChunkRoundTrip() throws Exception {
        ZarrImageDAO.Layout[] layouts = {
            layout(8, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3), // Kymograph (slow disk)
            layout(3, 7, 5, 0, ZarrImageDAO.Compression.GZIP, 1),
            layout(4, 0, 16, 2, ZarrImageDAO.Compression.ZSTD, 3)  // frames per file < frames per chunk
        };
        Class<? extends Image>[] types = new Class[]{ImageShort.class, ImageFloat16Scale.class};
        int[][] sizes = {{45, 23, 1}, {45, 23, 2}}; // 2D and 3D
        int T = 10; // not a multiple of any of the chunk sizes above
        for (ZarrImageDAO.Layout lay : layouts) {
            for (Class<? extends Image> type : types) {
                for (int[] size : sizes) {
                    folder.delete(); folder.create();
                    final int X = size[0], Y = size[1], Z = size[2];
                    ZarrImageDAO d = new ZarrImageDAO("pos0", dir(), i -> false, () -> T, lay);
                    final Image[] images = new Image[T];
                    for (int t = 0; t < T; ++t) images[t] = makeImage(type, X, Y, Z, t, 100+T);
                    // all frames in random order from 8 threads
                    List<Integer> order = new ArrayList<>();
                    for (int t = 0; t < T; ++t) order.add(t);
                    Collections.shuffle(order);
                    final int nThreads = 8;
                    Thread[] writers = new Thread[nThreads];
                    final List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
                    for (int th = 0; th < nThreads; ++th) {
                        final List<Integer> subset = order.subList(th*T/nThreads, (th+1)*T/nThreads);
                        writers[th] = new Thread(() -> {
                            try {
                                for (int t : subset) d.writePreProcessedImage(images[t], 0, t);
                            } catch (Throwable e) { errors.add(e); }
                        });
                        writers[th].start();
                    }
                    for (Thread w : writers) w.join();
                    synchronized (errors) { for (Throwable e : errors) fail("concurrent write error ("+lay.framesPerChunk+"): "+e); }
                    d.flush();
                    // a new DAO instance reads everything back
                    ZarrImageDAO d2 = new ZarrImageDAO("pos0", dir(), i -> false, () -> T, lay);
                    for (int t = 0; t < T; ++t) {
                        String msg = "layout "+lay.framesPerChunk+"x"+lay.chunkHeight+"x"+lay.chunkWidth+" "+lay.compression+" "+type.getSimpleName()+" "+Z+"D t="+t;
                        assertSameImage(msg, images[t], d2.openPreProcessedImage(0, t));
                    }
                    // bounded reads equal the crop
                    int[][] boxes = {{20, 31, 5, 16, 0, Z-1}, {0, 15, 0, 6, 0, 0}};
                    for (int t : new int[]{0, 3, T-1}) {
                        String msg = "layout "+lay.framesPerChunk+"x"+lay.chunkHeight+"x"+lay.chunkWidth+" "+lay.compression+" "+type.getSimpleName()+" "+Z+"D t="+t;
                        for (int[] b : boxes) {
                            Image cropped = d2.openPreProcessedImage(0, t, new SimpleBoundingBox(b[0], b[1], b[2], b[3], b[4], b[5]));
                            int sx = b[1]-b[0]+1, sy = b[3]-b[2]+1, sz = b[5]-b[4]+1;
                            assertEquals(sx, cropped.sizeX()); assertEquals(sy, cropped.sizeY()); assertEquals(sz, cropped.sizeZ());
                            short[][] fp = (short[][]) images[t].getPixelArray(), cp = (short[][]) cropped.getPixelArray(); // ImageShort / ImageFloat16Scale: short planes
                            for (int z = 0; z < sz; ++z)
                                for (int y = 0; y < sy; ++y)
                                    for (int x = 0; x < sx; ++x)
                                        assertEquals(msg+" crop", (int) fp[z+b[4]][(y+b[2])*X + (x+b[0])], (int) cp[z][y*sx + x]);
                        }
                    }
                    // the shard holds each chunk exactly once: index + sum of the index lengths == file size
                    ZarrImageDAO.ArrayInfo info = d2.loadInfo(d2.channel(0), 0);
                    for (int s = 0; s < info.nShards; ++s) {
                        File sf = d2.shardFile(0, s);
                        long sum = 0;
                        try (FileChannel fch = FileChannel.open(sf.toPath(), StandardOpenOption.READ)) {
                            byte[] idx = new byte[(int) info.indexBytes];
                            ZarrImageDAO.readFully(fch, idx, 0, idx.length, 0);
                            ByteBuffer ib = ByteBuffer.wrap(idx);
                            ib.order(ByteOrder.LITTLE_ENDIAN);
                            for (int k = 0; k < info.chunksPerShard; ++k) {
                                long off = ib.getLong(k*16), len = ib.getLong(k*16+8);
                                if (off==-1L && len==-1L) continue;
                                assertNotEquals("chunk " + k + " of shard " + s + " not written", -1L, off);
                                sum += len;
                            }
                        }
                        assertEquals("shard "+s+": index + chunks == file size (no garbage)", info.indexBytes + sum, sf.length());
                    }
                    d.freeMemory(); d2.freeMemory();
                }
            }
        }
    }

    /** partial block: frames written out of a chunk block, flush: the written frames read back (new DAO), the
     * unwritten ones read as missing; writing one of them later (read-modify-write of the stored block) makes it
     * readable without changing the others */
    @Test
    public void testPartialBlockCompressedFlush() throws Exception {
        ZarrImageDAO.Layout lay = layout(4, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3); // T=8: two blocks of 4
        ZarrImageDAO d = dao(8, lay);
        Image[] images = new Image[8];
        for (int t = 0; t < 8; ++t) images[t] = makeHalfScale(20, 12, 1, "pb"+t, t);
        d.writePreProcessedImage(images[0], 0, 0);
        d.writePreProcessedImage(images[2], 0, 2); // frames 1 and 3 of the block are missing
        d.flush();
        ZarrImageDAO d2 = dao(8, lay);
        assertSameImage(images[0], d2.openPreProcessedImage(0, 0));
        assertSameImage(images[2], d2.openPreProcessedImage(0, 2));
        for (int t : new int[]{1, 3}) {
            try {
                d2.openPreProcessedImage(0, t);
                fail("expected FileNotFoundException for the unwritten frame "+t);
            } catch (FileNotFoundException e) { /* expected */ }
            assertNull("getPreProcessedImageType of the unwritten frame "+t, d2.getPreProcessedImageType(0, t));
        }
        // write frame 1 later (its block is stored: read-modify-write)
        d2.writePreProcessedImage(images[1], 0, 1);
        ZarrImageDAO d3 = dao(8, lay);
        assertSameImage(images[0], d3.openPreProcessedImage(0, 0));
        assertSameImage(images[1], d3.openPreProcessedImage(0, 1));
        assertSameImage(images[2], d3.openPreProcessedImage(0, 2));
        try {
            d3.openPreProcessedImage(0, 3);
            fail("expected FileNotFoundException for the still unwritten frame 3");
        } catch (FileNotFoundException e) { /* expected */ }
        d.freeMemory(); d2.freeMemory(); d3.freeMemory();
    }

    /** re-writing a frame after a flush (block already stored): read-modify-write returns the new data, the other
     * frames of the block are unchanged (the old chunk bytes become an unused gap, as for single-frame chunks) */
    @Test
    public void testRewriteFrameAfterFlushMultiFrameChunk() throws Exception {
        ZarrImageDAO.Layout lay = layout(4, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3);
        ZarrImageDAO d = dao(8, lay);
        Image[] images = new Image[8];
        for (int t = 0; t < 8; ++t) images[t] = makeHalfScale(20, 12, 1, "rw"+t, t);
        for (int t = 0; t < 8; ++t) d.writePreProcessedImage(images[t], 0, t);
        d.flush();
        Image rewritten = makeHalfScale(20, 12, 1, "rw5new", 555);
        ZarrImageDAO d2 = dao(8, lay); // a new DAO instance: the block is stored, the rewrite is a read-modify-write
        d2.writePreProcessedImage(rewritten, 0, 5);
        ZarrImageDAO d3 = dao(8, lay);
        assertSameImage(rewritten, d3.openPreProcessedImage(0, 5));
        for (int t : new int[]{0, 1, 2, 3, 4, 6, 7}) assertSameImage(images[t], d3.openPreProcessedImage(0, t));
        d.freeMemory(); d2.freeMemory(); d3.freeMemory();
    }

    /** reads before a flush see the buffered frames (the read flushes the block of the frame first); an unwritten
     * frame of the same block still reads as missing */
    @Test
    public void testReadsBeforeFlushSeeBufferedFrames() throws Exception {
        ZarrImageDAO.Layout lay = layout(4, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3);
        ZarrImageDAO d = dao(8, lay);
        Image[] images = new Image[8];
        for (int t = 0; t < 8; ++t) images[t] = makeHalfScale(20, 12, 1, "rb"+t, t);
        d.writePreProcessedImage(images[0], 0, 0);
        d.writePreProcessedImage(images[1], 0, 1);
        d.writePreProcessedImage(images[2], 0, 2); // block incomplete: buffered
        assertSameImage(images[0], d.openPreProcessedImage(0, 0)); // same DAO, no flush yet
        assertSameImage(images[1], d.openPreProcessedImage(0, 1));
        assertSameImage(images[2], d.openPreProcessedImage(0, 2));
        try {
            d.openPreProcessedImage(0, 3);
            fail("expected FileNotFoundException for the unwritten frame 3");
        } catch (FileNotFoundException e) { /* expected */ }
        assertNotNull(d.getPreProcessedImageType(0, 0));
        assertNull(d.getPreProcessedImageType(0, 3));
        d.flush();
        ZarrImageDAO d2 = dao(8, lay);
        for (int t : new int[]{0, 1, 2}) assertSameImage(images[t], d2.openPreProcessedImage(0, t));
        try {
            d2.openPreProcessedImage(0, 3);
            fail("expected FileNotFoundException for the unwritten frame 3");
        } catch (FileNotFoundException e) { /* expected */ }
        d.freeMemory(); d2.freeMemory();
    }

    /** memory bound of the write buffers (tiny limit): the oldest incomplete blocks are flushed (completed later by
     * read-modify-write); the frames written from several threads still read back exactly */
    @Test
    public void testWriteBufferMemoryBound() throws Exception {
        ZarrImageDAO.Layout lay = layout(4, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3);
        ZarrImageDAO d = dao(16, lay);
        d.setWriteBufferLimit(1); // flush after every buffered frame
        Image[] images = new Image[16];
        for (int t = 0; t < 16; ++t) images[t] = makeShort(20, 12, 1, "mb"+t, t);
        List<Integer> order = new ArrayList<>();
        for (int t = 0; t < 16; ++t) order.add(t);
        Collections.shuffle(order);
        final int nThreads = 8;
        Thread[] writers = new Thread[nThreads];
        final List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
        for (int th = 0; th < nThreads; ++th) {
            final List<Integer> subset = order.subList(th*16/nThreads, (th+1)*16/nThreads);
            writers[th] = new Thread(() -> {
                try {
                    for (int t : subset) d.writePreProcessedImage(images[t], 0, t);
                } catch (Throwable e) { errors.add(e); }
            });
            writers[th].start();
        }
        for (Thread w : writers) w.join();
        synchronized (errors) { for (Throwable e : errors) fail("memory bound write error: "+e); }
        d.flush();
        ZarrImageDAO d2 = dao(16, lay);
        for (int t = 0; t < 16; ++t) assertSameImage("t="+t, images[t], d2.openPreProcessedImage(0, t));
        d.freeMemory(); d2.freeMemory();
    }

    /** freeMemory() flushes the buffered frames before closing the shard files: a new DAO reads them all */
    @Test
    public void testFreeMemoryFlushesBufferedFrames() throws Exception {
        ZarrImageDAO.Layout lay = layout(4, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3);
        ZarrImageDAO d = dao(8, lay);
        Image[] images = new Image[8];
        for (int t = 0; t < 8; ++t) images[t] = makeShort(20, 12, 1, "fm"+t, t);
        d.writePreProcessedImage(images[0], 0, 0);
        d.writePreProcessedImage(images[1], 0, 1); // block incomplete: buffered
        d.freeMemory(); // no explicit flush
        ZarrImageDAO d2 = dao(8, lay);
        assertSameImage(images[0], d2.openPreProcessedImage(0, 0));
        assertSameImage(images[1], d2.openPreProcessedImage(0, 1));
        d2.freeMemory();
    }

    /** uncompressed multi-frame chunks: a frame never written reads as missing even when other frames of its chunk
     * block are written (the frames of a block share their index entries; the written state is per frame, in the
     * written_frames attribute). Before the written-frames attribute, frame 1 read as zeros here. */
    @Test
    public void testUncompressedMultiFrameChunkWrittenState() throws Exception {
        ZarrImageDAO.Layout lay = layout(8, 0, 16, 0, ZarrImageDAO.Compression.NONE, 1);
        ZarrImageDAO d = dao(8, lay);
        Image[] images = new Image[8];
        for (int t = 0; t < 8; ++t) images[t] = makeShort(20, 12, 1, "uw"+t, t);
        d.writePreProcessedImage(images[0], 0, 0);
        assertSameImage(images[0], d.openPreProcessedImage(0, 0));
        for (int t : new int[]{1, 2, 7}) {
            try {
                d.openPreProcessedImage(0, t);
                fail("expected FileNotFoundException for the unwritten frame "+t);
            } catch (FileNotFoundException e) { /* expected */ }
            assertNull(d.getPreProcessedImageType(0, t));
        }
        d.writePreProcessedImage(images[1], 0, 1);
        assertSameImage(images[1], d.openPreProcessedImage(0, 1));
        ZarrImageDAO d2 = dao(8, lay); // written state persists
        assertSameImage(images[0], d2.openPreProcessedImage(0, 0));
        assertSameImage(images[1], d2.openPreProcessedImage(0, 1));
        try {
            d2.openPreProcessedImage(0, 2);
            fail("expected FileNotFoundException for the unwritten frame 2");
        } catch (FileNotFoundException e) { /* expected */ }
        // delete frame 0: it reads as missing, frame 1 is unchanged
        d2.deletePreProcessedImage(0, 0);
        try {
            d2.openPreProcessedImage(0, 0);
            fail("expected FileNotFoundException for the deleted frame 0");
        } catch (FileNotFoundException e) { /* expected */ }
        assertSameImage(images[1], d2.openPreProcessedImage(0, 1));
        d.freeMemory(); d2.freeMemory();
    }

    /** read cache: a chunk decoded from index entries read before an invalidation (concurrent re-write of the chunk)
     * is not cached: the old bytes must not stay in the cache after the re-write */
    @Test
    public void testReadCacheIgnoresChunksDecodedBeforeInvalidation() throws Exception {
        ZarrImageDAO d = new ZarrImageDAO("pos0", dir(), i -> false, () -> 8, layout(8, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3));
        String key = ZarrImageDAO.chunkCacheKey(0, 0, 3);
        long epoch = d.cacheEpoch(); // reader: epoch taken before reading the index entries
        d.cacheInvalidate(0, 0, 3); // writer: the chunk is re-written meanwhile
        d.cachePut(key, new byte[]{1, 2, 3}, epoch); // reader: caches the chunk decoded from the old index entries
        assertNull("stale chunk must not be cached", d.cacheGet(key));
        long epoch2 = d.cacheEpoch();
        d.cachePut(key, new byte[]{4}, epoch2);
        assertArrayEquals(new byte[]{4}, d.cacheGet(key));
        d.freeMemory();
    }

    /** read cache: a kymograph pass (bounded reads of a 16 px strip for all t) reads each compressed chunk from
     * disk once: the chunks of the other frames of a multi-frame chunk are served by the decoded chunk cache */
    @Test
    public void testReadCacheServesKymographReads() throws Exception {
        ZarrImageDAO.Layout lay = layout(8, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3);
        final int T = 16, X = 32, Y = 20, Z = 2;
        ZarrImageDAO d = new ZarrImageDAO("pos0", dir(), i -> false, () -> T, lay);
        Image[] images = new Image[T];
        for (int t = 0; t < T; ++t) images[t] = makeShort(X, Y, Z, "kc"+t, t);
        for (int t = 0; t < T; ++t) d.writePreProcessedImage(images[t], 0, t);
        d.flush();
        SimpleBoundingBox strip = new SimpleBoundingBox(0, 15, 0, Y-1, 0, Z-1);
        d.resetChunkDiskReadCount();
        long[] counts = new long[2];
        for (int pass = 0; pass < 2; ++pass) {
            for (int t = 0; t < T; ++t) {
                Image cropped = d.openPreProcessedImage(0, t, strip);
                assertEquals(16, cropped.sizeX()); assertEquals(Y, cropped.sizeY()); assertEquals(Z, cropped.sizeZ());
                short[][] fp = (short[][]) images[t].getPixelArray(), cp = (short[][]) cropped.getPixelArray();
                for (int z = 0; z < Z; ++z)
                    for (int y = 0; y < Y; ++y)
                        for (int x = 0; x < 16; ++x)
                            assertEquals("t="+t+" pass="+pass, (int) fp[z][y*X+x], (int) cp[z][y*16+x]);
            }
            counts[pass] = d.getChunkDiskReadCount();
        }
        // 2 chunk blocks x Z planes x 1 chunk column = 4 chunks read from disk in the first pass, none in the second
        assertEquals("chunks read from disk in the first pass", 4, counts[0]);
        assertEquals("no chunk read from disk in the second pass (cache)", counts[0], counts[1]);
        d.freeMemory();
    }

    // ------------------------------------------------------------------ shard compaction

    /** live bytes of a shard (computed in the test from the index): index + the sum of the lengths of the index
     * entries that are not empty (offset and nbytes both -1L = empty) */
    private long liveBytes(ZarrImageDAO d, int c, int s) throws Exception {
        ZarrImageDAO.ArrayInfo info = d.loadInfo(d.channel(c), c);
        File sf = d.shardFile(c, s);
        long sum = 0;
        try (FileChannel fch = FileChannel.open(sf.toPath(), StandardOpenOption.READ)) {
            byte[] idx = new byte[(int) info.indexBytes];
            ZarrImageDAO.readFully(fch, idx, 0, idx.length, 0);
            ByteBuffer ib = ByteBuffer.wrap(idx);
            ib.order(ByteOrder.LITTLE_ENDIAN);
            for (int k = 0; k < info.chunksPerShard; ++k) {
                long off = ib.getLong(k*16), len = ib.getLong(k*16+8);
                if (off==-1L && len==-1L) continue;
                sum += len;
            }
        }
        return info.indexBytes + sum;
    }

    /** compaction of a multi-frame chunk shard: frames written in an order that forces flushed incomplete blocks and
     * read-modify-write (tiny write buffer), one frame left unwritten; before the flush the shard holds dead space
     * (the overwritten block appends), the flush compacts it (file size == live bytes), every written frame reads
     * back (same DAO and a new one) and the unwritten frame still reads as missing */
    @Test
    public void testCompactionMultiFrameChunk() throws Exception {
        ZarrImageDAO.Layout lay = layout(8, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3);
        ZarrImageDAO d = dao(8, lay);
        d.setWriteBufferLimit(1); // flush after every buffered frame: the incomplete block is stored, the later frames are read-modify-write
        Image[] images = new Image[8];
        for (int t = 0; t < 8; ++t) images[t] = makeHalfScale(20, 12, 1, "cmp"+t, t);
        // all frames but 7: frame 0 is stored as an incomplete block, each later frame is a read-modify-write (dead space)
        for (int t : new int[]{0, 2, 1, 3, 4, 5, 6}) d.writePreProcessedImage(images[t], 0, t);
        long live = liveBytes(d, 0, 0);
        assertTrue("the shard holds dead space before the flush (file size " + d.shardFile(0, 0).length() + " > live " + live + ")",
            d.shardFile(0, 0).length() > live);
        d.flush();
        assertEquals("the flush compacted the shard: file size == live bytes", live, d.shardFile(0, 0).length());
        for (int t : new int[]{0, 1, 2, 3, 4, 5, 6}) assertSameImage("t="+t, images[t], d.openPreProcessedImage(0, t));
        try {
            d.openPreProcessedImage(0, 7);
            fail("expected FileNotFoundException for the unwritten frame 7");
        } catch (FileNotFoundException e) { /* expected */ }
        ZarrImageDAO d2 = dao(8, lay); // a new DAO instance reads the same
        for (int t : new int[]{0, 1, 2, 3, 4, 5, 6}) assertSameImage("t="+t, images[t], d2.openPreProcessedImage(0, t));
        try {
            d2.openPreProcessedImage(0, 7);
            fail("expected FileNotFoundException for the unwritten frame 7 (new DAO)");
        } catch (FileNotFoundException e) { /* expected */ }
        d.freeMemory(); d2.freeMemory();
    }

    /** compaction of a single-frame chunk shard: a frame written twice (the first chunk bytes become dead space),
     * the flush compacts the shard and the frame reads back with its second content */
    @Test
    public void testCompactionSingleFrameChunkRewrite() throws Exception {
        ZarrImageDAO.Layout lay = layout(1, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3);
        ZarrImageDAO d = dao(2, lay);
        Image im1 = makeHalfScale(20, 12, 1, "sc1", 1);
        Image im2 = makeHalfScale(20, 12, 1, "sc2", 2);
        d.writePreProcessedImage(im1, 0, 0);
        d.writePreProcessedImage(im2, 0, 0); // re-write: the first chunk bytes become dead space
        long live = liveBytes(d, 0, 0);
        assertTrue("the re-write left dead space (file size " + d.shardFile(0, 0).length() + " > live " + live + ")",
            d.shardFile(0, 0).length() > live);
        d.flush();
        assertEquals("the flush compacted the shard: file size == live bytes", live, d.shardFile(0, 0).length());
        assertSameImage(im2, d.openPreProcessedImage(0, 0)); // the frame has its second content
        ZarrImageDAO d2 = dao(2, lay);
        assertSameImage(im2, d2.openPreProcessedImage(0, 0));
        d.freeMemory(); d2.freeMemory();
    }

    /** dead space below the threshold: no compaction on flush, the file size is unchanged and the re-written frame
     * still reads back */
    @Test
    public void testCompactionBelowThreshold() throws Exception {
        ZarrImageDAO.Layout lay = layout(1, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3);
        ZarrImageDAO d = dao(4, lay);
        Image[] images = new Image[4];
        for (int t = 0; t < 4; ++t) images[t] = makeHalfScale(20, 12, 1, "bt"+t, t);
        for (int t = 0; t < 4; ++t) d.writePreProcessedImage(images[t], 0, t);
        Image rewritten = makeHalfScale(20, 12, 1, "bt0new", 777);
        d.writePreProcessedImage(rewritten, 0, 0); // one chunk of dead space (~19% of the shard, below 0.99)
        long sizeBefore = d.shardFile(0, 0).length();
        d.compactionMinDeadFraction = 0.99;
        d.flush();
        assertEquals("no compaction below the threshold: the file size is unchanged", sizeBefore, d.shardFile(0, 0).length());
        assertSameImage(rewritten, d.openPreProcessedImage(0, 0)); // the re-write is still readable
        for (int t : new int[]{1, 2, 3}) assertSameImage("t="+t, images[t], d.openPreProcessedImage(0, t));
        d.freeMemory();
    }

    /** reads continue across a compaction: a full frame and a crop read before the flush, the flush compacts the
     * shard, the same reads through the same DAO return identical images */
    @Test
    public void testReadsAcrossCompaction() throws Exception {
        ZarrImageDAO.Layout lay = layout(8, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3);
        ZarrImageDAO d = dao(8, lay);
        Image[] images = new Image[8];
        for (int t = 0; t < 8; ++t) images[t] = makeHalfScale(20, 12, 1, "rc"+t, t);
        for (int t = 0; t < 8; ++t) d.writePreProcessedImage(images[t], 0, t);
        // a full frame and a crop read before the compaction (the decoded chunk cache is populated)
        assertSameImage(images[3], d.openPreProcessedImage(0, 3));
        SimpleBoundingBox box = new SimpleBoundingBox(2, 17, 0, 11, 0, 0);
        Image cropBefore = d.openPreProcessedImage(0, 3, box);
        // re-write a frame of the block (read-modify-write: dead space), then the flush compacts the shard
        Image rewritten = makeHalfScale(20, 12, 1, "rc5new", 555);
        d.writePreProcessedImage(rewritten, 0, 5);
        long live = liveBytes(d, 0, 0);
        assertTrue("the re-write left dead space", d.shardFile(0, 0).length() > live);
        d.flush();
        assertEquals("the flush compacted the shard: file size == live bytes", live, d.shardFile(0, 0).length());
        // the same reads through the same DAO after the compaction: identical
        assertSameImage(images[3], d.openPreProcessedImage(0, 3));
        assertSameImage(rewritten, d.openPreProcessedImage(0, 5));
        Image cropAfter = d.openPreProcessedImage(0, 3, box);
        assertEquals(cropBefore.sizeX(), cropAfter.sizeX());
        assertEquals(cropBefore.sizeY(), cropAfter.sizeY());
        assertEquals(cropBefore.sizeZ(), cropAfter.sizeZ());
        short[][] cb = (short[][]) cropBefore.getPixelArray(), ca = (short[][]) cropAfter.getPixelArray();
        assertArrayEquals("the crop read after the compaction is identical", cb[0], ca[0]);
        d.freeMemory();
    }

    /** concurrent writes and a flushing/compacting thread: 4 threads write all frames of a single-frame chunk zstd
     * array twice in random order (the second pass re-writes: dead space) while another thread calls flush() in a
     * loop; after the last flush every frame reads back with its (identical) written content and the shard holds
     * index + live chunks only. Run several times to have a chance to hit races */
    @Test
    public void testConcurrentWritesWithCompactingFlush() throws Exception {
        final int T = 16;
        ZarrImageDAO.Layout lay = layout(1, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3);
        for (int iter = 0; iter < 5; ++iter) {
            folder.delete(); folder.create();
            ZarrImageDAO d = new ZarrImageDAO("pos0", dir(), i -> false, () -> T, lay);
            d.compactionMinDeadFraction = 0; // compact any dead space: the last flush must reclaim it all (the assertion is file size == live bytes)
            Image[] images = new Image[T];
            for (int t = 0; t < T; ++t) images[t] = makeHalfScale(24, 16, 1, "cc"+t, t);
            final AtomicBoolean running = new AtomicBoolean(true);
            final List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
            Thread flusher = new Thread(() -> {
                while (running.get()) {
                    try { d.flush(); }
                    catch (Throwable e) { synchronized (errors) { errors.add(e); } }
                }
            });
            flusher.start();
            // a reader during the writes and compactions: a frame reads as missing until its first write, then always
            // with its content (through a retired channel or the new file)
            final boolean[] firstWritten = new boolean[T];
            Thread reader = new Thread(() -> {
                java.util.Random r = new java.util.Random(iterSeed(T));
                while (running.get()) {
                    int t = r.nextInt(T);
                    boolean was;
                    synchronized (firstWritten) { was = firstWritten[t]; }
                    try { assertSameImage("concurrent read t="+t, images[t], d.openPreProcessedImage(0, t)); }
                    catch (FileNotFoundException e) { if (was) synchronized (errors) { errors.add(e); } }
                    catch (Throwable e) { synchronized (errors) { errors.add(e); } }
                }
            });
            reader.start();
            Thread[] writers = new Thread[4];
            for (int th = 0; th < 4; ++th) {
                writers[th] = new Thread(() -> {
                    try {
                        for (int pass = 0; pass < 2; ++pass) { // each frame written twice (the second pass re-writes)
                            List<Integer> order = new ArrayList<>();
                            for (int t = 0; t < T; ++t) order.add(t);
                            Collections.shuffle(order);
                            for (int t : order) {
                                d.writePreProcessedImage(images[t], 0, t);
                                synchronized (firstWritten) { firstWritten[t] = true; }
                            }
                        }
                    } catch (Throwable e) { synchronized (errors) { errors.add(e); } }
                });
                writers[th].start();
            }
            for (Thread w : writers) w.join();
            running.set(false);
            flusher.join();
            reader.join();
            d.flush(); // the last flush compacts the shard
            synchronized (errors) { for (Throwable e : errors) fail("concurrent compaction test error (iteration " + iter + "): " + e); }
            for (int t = 0; t < T; ++t) assertSameImage("iteration " + iter + ", t=" + t, images[t], d.openPreProcessedImage(0, t));
            ZarrImageDAO.ArrayInfo info = d.loadInfo(d.channel(0), 0);
            for (int s = 0; s < info.nShards; ++s)
                assertEquals("iteration " + iter + ", shard " + s + ": file size == live bytes", liveBytes(d, 0, s), d.shardFile(0, s).length());
            d.freeMemory();
        }
    }

    private static long iterSeed(int T) { return 31L * T + System.nanoTime(); }

    /** a deleted single-frame chunk: its bytes become dead space, the flush compacts them away and the frame still
     * reads as missing (the deletion is not resurrected by the rewrite), the other frames read back */
    @Test
    public void testCompactionAfterDelete() throws Exception {
        ZarrImageDAO.Layout lay = layout(1, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3);
        ZarrImageDAO d = dao(3, lay);
        Image[] images = new Image[3];
        for (int t = 0; t < 3; ++t) { images[t] = makeHalfScale(20, 12, 1, "del"+t, t); d.writePreProcessedImage(images[t], 0, t); }
        d.deletePreProcessedImage(0, 1);
        long live = liveBytes(d, 0, 0);
        assertTrue("the deleted frame left dead space", d.shardFile(0, 0).length() > live);
        d.flush();
        assertEquals("the flush compacted the shard: file size == live bytes", live, d.shardFile(0, 0).length());
        try { d.openPreProcessedImage(0, 1); fail("expected FileNotFoundException for the deleted frame"); } catch (FileNotFoundException e) { /* expected */ }
        assertSameImage(images[0], d.openPreProcessedImage(0, 0));
        assertSameImage(images[2], d.openPreProcessedImage(0, 2));
        d.freeMemory();
    }
}
