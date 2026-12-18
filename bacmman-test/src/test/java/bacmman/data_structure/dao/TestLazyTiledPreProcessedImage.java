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

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.Position;
import bacmman.configuration.experiment.Structure;
import bacmman.image.BoundingBox;
import bacmman.image.BlankMask;
import bacmman.image.DiskBackedImage;
import bacmman.image.Image;
import bacmman.image.ImageByte;
import bacmman.image.ImageFloat;
import bacmman.image.ImageFloat16Scale;
import bacmman.image.ImageShort;
import bacmman.image.LazyTiledImage;
import bacmman.image.MutableBoundingBox;
import bacmman.image.SimpleDiskBackedImage;
import bacmman.image.SimpleBoundingBox;
import bacmman.image.SimpleOffset;
import bacmman.data_structure.SegmentedObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.IntPredicate;
import java.util.function.IntSupplier;

import static org.junit.Assert.*;

/**
 * Lazy tiled pre-processed images: when the source ImageDAO can read regions efficiently (Zarr with chunks
 * smaller than the frame), DiskBackedImageManagerImageDAO.openPreProcessedImage returns a LazyTiledImage
 * that loads only the tiles intersecting an accessed region (one bounded read of their bounding box).
 * Equality of all access paths with the fully loaded frame, read accounting, eviction, persistence across
 * DAO instances, write-after-open, concurrency and the SegmentedObject level.
 */
public class TestLazyTiledPreProcessedImage {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private static final double PIXEL_SIZE = 0.065;
    private static final double Z_SIZE = 0.3;

    private String dir() {
        return folder.getRoot().getAbsolutePath();
    }
    private File tmpDir(String name) throws IOException {
        return folder.newFolder(name);
    }
    private ZarrImageDAO.Layout layout(int ct, int cy, int cx, int framesPerFile, ZarrImageDAO.Compression comp, int level) {
        return new ZarrImageDAO.Layout(ct, cy, cx, framesPerFile, comp, level);
    }

    // ------------------------------------------------------------------ image factories

    private ImageShort makeShort(int X, int Y, int Z, String name, long seed) {
        ImageShort im = new ImageShort(name, X, Y, Z);
        Random r = new Random(seed);
        for (int z = 0; z < Z; ++z) for (int y = 0; y < Y; ++y) for (int x = 0; x < X; ++x) im.setPixel(x, y, z, r.nextInt(30000));
        im.setCalibration(PIXEL_SIZE, Z_SIZE);
        return im;
    }
    private ImageByte makeByte(int X, int Y, int Z, String name, long seed) {
        ImageByte im = new ImageByte(name, X, Y, Z);
        Random r = new Random(seed);
        for (int z = 0; z < Z; ++z) for (int y = 0; y < Y; ++y) for (int x = 0; x < X; ++x) im.setPixel(x, y, z, r.nextInt(251));
        im.setCalibration(PIXEL_SIZE, Z_SIZE);
        return im;
    }
    private ImageFloat makeFloat(int X, int Y, int Z, String name, long seed) {
        ImageFloat im = new ImageFloat(name, X, Y, Z);
        Random r = new Random(seed);
        for (int z = 0; z < Z; ++z) for (int y = 0; y < Y; ++y) for (int x = 0; x < X; ++x) im.setPixel(x, y, z, r.nextFloat() * 100 - 50);
        im.setCalibration(PIXEL_SIZE, Z_SIZE);
        return im;
    }
    /** ImageFloat16Scale with different encoding parameters per frame (scale = 1 + 0.5 * frame, offset = 2 * frame) */
    private ImageFloat16Scale makeFloat16Scale(int X, int Y, int Z, int frame, String name, long seed) {
        ImageFloat16Scale im = new ImageFloat16Scale(name, X, Y, Z, 1 + 0.5 * frame, 2 * frame);
        Random r = new Random(seed);
        for (int z = 0; z < Z; ++z) for (int y = 0; y < Y; ++y) for (int x = 0; x < X; ++x) im.setPixel(x, y, z, r.nextFloat() * 200 - 100);
        im.setCalibration(PIXEL_SIZE, Z_SIZE);
        return im;
    }

    // ------------------------------------------------------------------ comparison helpers

    private static void assertSameBoundingBox(String msg, BoundingBox expected, BoundingBox actual) {
        assertEquals(msg + ": xMin", expected.xMin(), actual.xMin());
        assertEquals(msg + ": xMax", expected.xMax(), actual.xMax());
        assertEquals(msg + ": yMin", expected.yMin(), actual.yMin());
        assertEquals(msg + ": yMax", expected.yMax(), actual.yMax());
        assertEquals(msg + ": zMin", expected.zMin(), actual.zMin());
        assertEquals(msg + ": zMax", expected.zMax(), actual.zMax());
    }

    private static void assertSamePixels(String msg, Image expected, Image actual) {
        assertEquals(msg + ": class", expected.getClass(), actual.getClass());
        assertTrue(msg + ": encoding", Image.sameEncoding(expected, actual));
        assertSameBoundingBox(msg + ": offset", expected.getBoundingBox(), actual.getBoundingBox());
        assertEquals(msg + ": scaleXY", expected.getScaleXY(), actual.getScaleXY(), 0);
        assertEquals(msg + ": scaleZ", expected.getScaleZ(), actual.getScaleZ(), 0);
        Object[] pe = expected.getPixelArray();
        Object[] pa = actual.getPixelArray();
        assertEquals(msg + ": number of planes", pe.length, pa.length);
        for (int z = 0; z < pe.length; ++z) {
            if (pe[z] instanceof byte[]) assertTrue(msg + ": plane " + z, Arrays.equals((byte[]) pe[z], (byte[]) pa[z]));
            else if (pe[z] instanceof short[]) assertTrue(msg + ": plane " + z, Arrays.equals((short[]) pe[z], (short[]) pa[z]));
            else if (pe[z] instanceof int[]) assertTrue(msg + ": plane " + z, Arrays.equals((int[]) pe[z], (int[]) pa[z]));
            else if (pe[z] instanceof float[]) assertTrue(msg + ": plane " + z, Arrays.equals((float[]) pe[z], (float[]) pa[z]));
            else if (pe[z] instanceof double[]) assertTrue(msg + ": plane " + z, Arrays.equals((double[]) pe[z], (double[]) pa[z]));
            else fail(msg + ": unsupported plane type " + pa[z].getClass());
        }
    }

    private static void assertPixelArraysEqual(String msg, Object[] expected, Object[] actual) {
        assertEquals(msg + ": number of planes", expected.length, actual.length);
        for (int z = 0; z < expected.length; ++z) {
            if (expected[z] instanceof byte[]) assertTrue(msg + ": plane " + z, Arrays.equals((byte[]) expected[z], (byte[]) actual[z]));
            else if (expected[z] instanceof short[]) assertTrue(msg + ": plane " + z, Arrays.equals((short[]) expected[z], (short[]) actual[z]));
            else if (expected[z] instanceof int[]) assertTrue(msg + ": plane " + z, Arrays.equals((int[]) expected[z], (int[]) actual[z]));
            else if (expected[z] instanceof float[]) assertTrue(msg + ": plane " + z, Arrays.equals((float[]) expected[z], (float[]) actual[z]));
            else if (expected[z] instanceof double[]) assertTrue(msg + ": plane " + z, Arrays.equals((double[]) expected[z], (double[]) actual[z]));
            else fail(msg + ": unsupported plane type " + actual[z].getClass());
        }
    }

    // ------------------------------------------------------------------ layouts / sizes

    // frame sizes per layout (chosen so that the frame is not a multiple of the tiles, except L1 in y)
    private static int[] frameSize(ZarrImageDAO.Layout layout) {
        if (layout.chunkWidth == 0) return new int[]{100, 40}; // full width layouts: any size
        if (layout.chunkWidth >= 100) return new int[]{300, 260}; // 128x128 tiles: several tiles, not a multiple
        return new int[]{37, 23}; // small tiles (7x5): not a multiple
    }

    private Image makeImage(Class<? extends Image> type, int X, int Y, int Z, int frame, String name, long seed) {
        if (type == ImageShort.class) return makeShort(X, Y, Z, name, seed);
        if (type == ImageByte.class) return makeByte(X, Y, Z, name, seed);
        if (type == ImageFloat.class) return makeFloat(X, Y, Z, name, seed);
        if (type == ImageFloat16Scale.class) return makeFloat16Scale(X, Y, Z, frame, name, seed);
        throw new IllegalArgumentException("unsupported type " + type);
    }

    private List<ZarrImageDAO.Layout> tileLayouts() {
        return Arrays.asList(
            layout(1, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3),  // kymograph: full height, 16 columns
            layout(1, 128, 128, 0, ZarrImageDAO.Compression.NONE, 1), // tiles
            layout(1, 7, 5, 0, ZarrImageDAO.Compression.GZIP, 1),   // sizes not multiples of the tiles
            layout(8, 0, 16, 0, ZarrImageDAO.Compression.NONE, 1),  // 8 frames per chunk
            layout(8, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3)   // 8 frames per chunk, compressed (buffered writes)
        );
    }

    // ------------------------------------------------------------------ equality of all access paths with the full frame

    @Test
    public void testAllAccessPathsEqualFullFrame() throws IOException {
        List<Class<? extends Image>> types = Arrays.asList(ImageShort.class, ImageByte.class, ImageFloat.class, ImageFloat16Scale.class);
        for (ZarrImageDAO.Layout lay : tileLayouts()) {
            int[] size = frameSize(lay);
            int X = size[0], Y = size[1];
            for (Class<? extends Image> type : types) {
                for (int Z : new int[]{1, 3}) {
                    String msg = lay + " " + type.getSimpleName() + " Z=" + Z;
                    File tmp = tmpDir("lazy_eq_" + msg.replaceAll("[^A-Za-z0-9]", "_"));
                    ZarrImageDAO zarrDAO = new ZarrImageDAO("pos0", dir(), i -> false, () -> 4, lay);
                    DiskBackedImageManagerImageDAO manager = new DiskBackedImageManagerImageDAO("pos0", zarrDAO, tmp.toString());
                    try {
                        Image[] full = new Image[4];
                        for (int t = 0; t < 4; ++t) {
                            full[t] = makeImage(type, X, Y, Z, t, "img" + t, 1000 + t);
                            zarrDAO.writePreProcessedImage(full[t], 0, t);
                        }
                        // the frame must be lazy for these layouts
                        for (int t = 0; t < 4; ++t) {
                            DiskBackedImage lazy = (DiskBackedImage) manager.openPreProcessedImage(0, t);
                            assertTrue(msg + ": not a lazy image", lazy instanceof LazyTiledImage);
                            Image expected = zarrDAO.openPreProcessedImage(0, t);
                            DiskBackedImage lazyImg = lazy;
                            // crops: inside one tile, across tile edges, touching image edges, z sub-ranges, single pixel
                            int tileX = lay.chunkWidth == 0 ? X : lay.chunkWidth;
                            int tileY = lay.chunkHeight == 0 ? Y : lay.chunkHeight;
                            List<BoundingBox> boxes = new ArrayList<>();
                            boxes.add(new SimpleBoundingBox(tileX / 2, tileX / 2 + 4, tileY / 2, tileY / 2 + 3, 0, Z - 1)); // inside one tile
                            if (tileX + 1 < X) boxes.add(new SimpleBoundingBox(tileX - 2, tileX + 3, tileY - 2, tileY + 2, 0, Z - 1)); // across a tile edge
                            if (tileY + 1 < Y) boxes.add(new SimpleBoundingBox(10, 14, tileY - 2, tileY + 2, 0, Z - 1));
                            boxes.add(new SimpleBoundingBox(0, 3, 0, 3, 0, Z - 1)); // image corner
                            boxes.add(new SimpleBoundingBox(X - 4, X - 1, Y - 4, Y - 1, 0, Z - 1)); // opposite corner
                            boxes.add(new SimpleBoundingBox(0, X - 1, 0, Y - 1, 0, Z - 1)); // whole frame
                            boxes.add(new SimpleBoundingBox(5, 5, 5, 5, 0, 0)); // single pixel
                            if (Z > 1) boxes.add(new SimpleBoundingBox(8, 12, 8, 12, 0, 0)); // z sub-range
                            if (Z > 2) boxes.add(new SimpleBoundingBox(8, 12, 8, 12, 1, Z - 2));
                            for (BoundingBox bb : boxes) {
                                Image crop = lazyImg.crop(bb);
                                assertSamePixels(msg + " crop " + bb, expected.crop(bb), crop);
                            }
                            // getPixel / getPixelLinInterX: grid of points + points at tile borders (interpolation across tiles)
                            for (int z = 0; z < Z; ++z) {
                                for (int y = 0; y < Y; y += 7) {
                                    for (int x = 0; x < X; x += 7) {
                                        assertEquals(msg + " getPixel(" + x + "," + y + "," + z + ")", expected.getPixel(x, y, z), lazyImg.getPixel(x, y, z), 0);
                                        assertEquals(msg + " getPixel xy", expected.getPixel(x + y * X, z), lazyImg.getPixel(x + y * X, z), 0);
                                    }
                                }
                                // x+2 < X-1: a true right neighbour exists (at x = X-1 the per-type formula reads the wrapped
                                // first pixel of the next row, which is not reproduced)
                                for (int x = tileX - 1; x + 2 < X - 1; x += tileX) { // tile border columns
                                    // interpolation across a tile border: the two pixels come from two tiles; the float rounding of the
                                    // per-type interpolation formula may differ from a full frame read (the reference TiledDiskBackedImage
                                    // does not support this case at all: it reads out of the tile)
                                    assertEquals(msg + " getPixelLinInterX border", expected.getPixelLinInterX(x, 3, z, 0.5f), lazyImg.getPixelLinInterX(x, 3, z, 0.5f), 1e-3);
                                    assertEquals(msg + " getPixelLinInterX", expected.getPixelLinInterX(x + 2, 9, z, 0.25f), lazyImg.getPixelLinInterX(x + 2, 9, z, 0.25f), 1e-9);
                                }
                                assertEquals(msg + " getPixelWithOffset", expected.getPixelWithOffset(6, 6, z), lazyImg.getPixelWithOffset(6, 6, z), 0);
                            }
                            // getZPlane
                            for (int z = 0; z < Z; ++z) {
                                assertSamePixels(msg + " getZPlane(" + z + ")", expected.getZPlane(z), lazyImg.getZPlane(z));
                            }
                            // whole image access
                            assertSamePixels(msg + " getImage", expected, lazyImg.getImage());
                            Image fromArray = Image.newImage(lazyImg.getPixelArray(), X, expected.getImageType());
                            fromArray.setCalibration(expected);
                            assertSamePixels(msg + " getPixelArray", expected, fromArray);
                            // not writable
                            try {
                                lazyImg.setPixel(0, 0, 0, 0);
                                fail(msg + ": setPixel must throw on a non writable lazy image");
                            } catch (RuntimeException expectedEx) { }
                        }
                    } finally {
                        manager.close();
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ FRAME layout and TIFF are not lazy

    @Test
    public void testFrameLayoutAndTiffAreNotLazy() throws IOException {
        File tmp = tmpDir("lazy_notlazy");
        ZarrImageDAO zarrDAO = new ZarrImageDAO("pos0", dir(), i -> false, () -> 2, layout(1, 0, 0, 0, ZarrImageDAO.Compression.ZSTD, 3));
        ImageShort im = makeShort(100, 40, 2, "frame", 42);
        zarrDAO.writePreProcessedImage(im, 0, 0);
        DiskBackedImageManagerImageDAO manager = new DiskBackedImageManagerImageDAO("pos0", zarrDAO, tmp.toString());
        try {
            assertNull("FRAME layout: no partial read tile size", zarrDAO.getPartialReadTileSize(0));
            Image lazy = manager.openPreProcessedImage(0, 0);
            assertFalse("FRAME layout must not produce a lazy image", lazy instanceof LazyTiledImage);
            assertTrue("FRAME layout: simple disk backed image", lazy instanceof SimpleDiskBackedImage);
            assertSamePixels("FRAME layout", im, ((SimpleDiskBackedImage) lazy).getImage());
        } finally {
            manager.close();
        }
        // TIFF: no partial reads
        File tifDir = folder.newFolder("lazy_tif");
        LocalTIFImageDAO tifDAO = new LocalTIFImageDAO("pos0", tifDir.getAbsolutePath(), i -> false);
        try {
            tifDAO.writePreProcessedImage(makeShort(100, 40, 2, "tif", 43), 0, 0);
            assertNull("TIFF: no partial read tile size", tifDAO.getPartialReadTileSize(0));
            DiskBackedImageManagerImageDAO manager2 = new DiskBackedImageManagerImageDAO("pos0", tifDAO, tmpDir("lazy_tif_tmp").toString());
            try {
                Image lazy = manager2.openPreProcessedImage(0, 0);
                assertFalse("TIFF must not produce a lazy image", lazy instanceof LazyTiledImage);
            } finally {
                manager2.close();
            }
        } finally {
            tifDAO.freeMemory();
        }
    }

    // ------------------------------------------------------------------ read accounting (counting wrapper)

    /** ImageDAO delegating to another one, counting the reads */
    static class CountingImageDAO implements ImageDAO {
        final ImageDAO delegate;
        int fullReads = 0;
        int boundedReads = 0;
        BoundingBox lastBounds;
        CountingImageDAO(ImageDAO delegate) { this.delegate = delegate; }
        public void freeMemory() { delegate.freeMemory(); }
        public void eraseAll() { delegate.eraseAll(); }
        public String getImageExtension() { return delegate.getImageExtension(); }
        public Image openPreProcessedImage(int c, int t) throws IOException { ++fullReads; return delegate.openPreProcessedImage(c, t); }
        public Image openPreProcessedImage(int c, int t, BoundingBox bounds) throws IOException { ++boundedReads; lastBounds = bounds; return delegate.openPreProcessedImage(c, t, bounds); }
        public Image openPreProcessedImagePlane(int z, int c, int t) throws IOException { return delegate.openPreProcessedImagePlane(z, c, t); }
        public BlankMask getPreProcessedImageProperties(int c) throws IOException { return delegate.getPreProcessedImageProperties(c); }
        public void writePreProcessedImage(Image image, int c, int t) throws IOException { delegate.writePreProcessedImage(image, c, t); }
        public void deletePreProcessedImage(int c, int t) throws IOException { delegate.deletePreProcessedImage(c, t); }
        public boolean isEmpty() { return delegate.isEmpty(); }
        public int[] getPartialReadTileSize(int c) { return delegate.getPartialReadTileSize(c); }
        public Image getPreProcessedImageType(int c, int t) throws IOException { return delegate.getPreProcessedImageType(c, t); }
    }

    @Test
    public void testReadAccounting() throws IOException {
        ZarrImageDAO.Layout lay = layout(1, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3);
        int X = 100, Y = 40, Z = 2, T = 4;
        ZarrImageDAO zarrDAO = new ZarrImageDAO("pos0", dir(), i -> false, () -> T, lay);
        CountingImageDAO counter = new CountingImageDAO(zarrDAO);
        File tmp = tmpDir("lazy_accounting");
        DiskBackedImageManagerImageDAO manager = new DiskBackedImageManagerImageDAO("pos0", counter, tmp.toString());
        try {
            ImageShort expected0 = makeShort(X, Y, Z, "img0", 7);
            ImageShort expected1 = makeShort(X, Y, Z, "img1", 8);
            zarrDAO.writePreProcessedImage(expected0, 0, 0);
            zarrDAO.writePreProcessedImage(expected1, 0, 1);
            assertEquals("tile size from the store", 16, counter.getPartialReadTileSize(0)[0]);
            assertEquals("tile size from the store", Y, counter.getPartialReadTileSize(0)[1]);

            LazyTiledImage lazy0 = (LazyTiledImage) manager.openPreProcessedImage(0, 0);
            // crop of one 32 px strip: only the intersecting tiles are read, in ONE bounded read
            BoundingBox strip = new SimpleBoundingBox(48, 79, 0, Y - 1, 0, Z - 1);
            Image crop = lazy0.crop(strip);
            assertEquals("one bounded read for the strip", 1, counter.boundedReads);
            assertSameBoundingBox("bounded read covers the tiles of the strip", strip, counter.lastBounds);
            assertSamePixels("strip", expected0.crop(strip), crop);
            // a repeated crop reads nothing
            counter.boundedReads = 0;
            counter.fullReads = 0;
            assertSamePixels("strip again", expected0.crop(strip), lazy0.crop(strip));
            assertEquals("repeated crop reads nothing", 0, counter.boundedReads);
            assertEquals("repeated crop reads nothing", 0, counter.fullReads);
            // a crop of another strip reads only its tiles
            BoundingBox strip2 = new SimpleBoundingBox(0, 15, 0, Y - 1, 0, Z - 1);
            assertSamePixels("strip2", expected0.crop(strip2), lazy0.crop(strip2));
            assertEquals("one bounded read for the second strip", 1, counter.boundedReads);
            assertSameBoundingBox("second strip bounds", strip2, counter.lastBounds);
            // whole access on a frame with nothing loaded: ONE full read
            counter.boundedReads = 0;
            counter.fullReads = 0;
            LazyTiledImage lazy1 = (LazyTiledImage) manager.openPreProcessedImage(0, 1);
            assertSamePixels("full frame", expected1, lazy1.getImage());
            assertEquals("one full read, no bounded read", 1, counter.fullReads);
            assertEquals("no bounded read for the full access", 0, counter.boundedReads);
        } finally {
            manager.close();
        }
    }

    /** an access to a lazy image makes it the most recently used one: eviction frees the other images first */
    @Test
    public void testEvictionOrderFollowsAccesses() throws IOException {
        ZarrImageDAO.Layout lay = layout(1, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3);
        int X = 100, Y = 40, Z = 1, T = 2;
        ZarrImageDAO zarrDAO = new ZarrImageDAO("pos0", dir(), i -> false, () -> T, lay);
        zarrDAO.writePreProcessedImage(makeShort(X, Y, Z, "img0", 1), 0, 0);
        zarrDAO.writePreProcessedImage(makeShort(X, Y, Z, "img1", 2), 0, 1);
        DiskBackedImageManagerImageDAO manager = new DiskBackedImageManagerImageDAO("pos0", zarrDAO, tmpDir("lazy_lru").toString());
        try {
            LazyTiledImage lazy0 = (LazyTiledImage) manager.openPreProcessedImage(0, 0);
            LazyTiledImage lazy1 = (LazyTiledImage) manager.openPreProcessedImage(0, 1);
            BoundingBox strip = new SimpleBoundingBox(16, 31, 0, Y - 1, 0, 0);
            lazy1.crop(strip);
            lazy0.crop(strip); // frame 0 is the most recently used
            assertTrue(manager.freeLeastRecentlyUsedImage() > 0);
            assertFalse("the least recently used frame is freed", lazy1.isOpen());
            assertTrue("the most recently used frame is kept", lazy0.isOpen());
        } finally {
            manager.close();
        }
    }

    /** Image.pasteImageView with a lazy source reads only the tiles of the view (no full read through getPixelArray) */
    @Test
    public void testPasteFromLazySourceReadsOnlyTheView() throws IOException {
        ZarrImageDAO.Layout lay = layout(1, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3);
        int X = 100, Y = 40, Z = 2, T = 1;
        ZarrImageDAO zarrDAO = new ZarrImageDAO("pos0", dir(), i -> false, () -> T, lay);
        ImageShort expected = makeShort(X, Y, Z, "img0", 3);
        zarrDAO.writePreProcessedImage(expected, 0, 0);
        CountingImageDAO counter = new CountingImageDAO(zarrDAO);
        DiskBackedImageManagerImageDAO manager = new DiskBackedImageManagerImageDAO("pos0", counter, tmpDir("lazy_paste").toString());
        try {
            LazyTiledImage lazy = (LazyTiledImage) manager.openPreProcessedImage(0, 0);
            BoundingBox view = new SimpleBoundingBox(20, 51, 0, Y - 1, 0, Z - 1);
            ImageShort dest = new ImageShort("dest", 40, Y, Z);
            Image.pasteImageView(lazy, dest, new SimpleOffset(3, 0, 0), view);
            assertEquals("no full read", 0, counter.fullReads);
            assertEquals("one bounded read", 1, counter.boundedReads);
            ImageShort ref = new ImageShort("ref", 40, Y, Z);
            Image.pasteImageView(expected, ref, new SimpleOffset(3, 0, 0), view);
            assertSamePixels("pasted view", ref, dest);
        } finally {
            manager.close();
        }
    }

    /** a detached lazy image (manager released) can still be read: no memory guard without a manager */
    @Test
    public void testDetachedLazyImageCanBeRead() throws IOException {
        ZarrImageDAO.Layout lay = layout(1, 0, 16, 0, ZarrImageDAO.Compression.NONE, 1);
        int X = 60, Y = 30, Z = 1, T = 1;
        ZarrImageDAO zarrDAO = new ZarrImageDAO("pos0", dir(), i -> false, () -> T, lay);
        ImageShort expected = makeShort(X, Y, Z, "img0", 4);
        zarrDAO.writePreProcessedImage(expected, 0, 0);
        DiskBackedImageManagerImageDAO manager = new DiskBackedImageManagerImageDAO("pos0", zarrDAO, tmpDir("lazy_detached").toString());
        try {
            LazyTiledImage lazy = (LazyTiledImage) manager.openPreProcessedImage(0, 0);
            manager.detach(lazy, true);
            assertTrue(lazy.detached());
            BoundingBox strip = new SimpleBoundingBox(10, 40, 0, Y - 1, 0, 0);
            assertSamePixels("crop of a detached image", expected.crop(strip), lazy.crop(strip));
            assertEquals(expected.getPixel(5, 7, 0), lazy.getPixel(5, 7, 0), 0);
        } finally {
            manager.close();
        }
    }

    // ------------------------------------------------------------------ eviction

    @Test
    public void testEvictionWritesNothingAndRereads() throws IOException {
        ZarrImageDAO.Layout lay = layout(1, 128, 128, 0, ZarrImageDAO.Compression.ZSTD, 3);
        int X = 300, Y = 260, Z = 3;
        ZarrImageDAO zarrDAO = new ZarrImageDAO("pos0", dir(), i -> false, () -> 4, lay);
        ImageFloat im = makeFloat(X, Y, Z, "img0", 11);
        zarrDAO.writePreProcessedImage(im, 0, 0);
        File tmp = tmpDir("lazy_eviction");
        DiskBackedImageManagerImageDAO manager = new DiskBackedImageManagerImageDAO("pos0", zarrDAO, tmp.toString());
        try {
            LazyTiledImage lazy = (LazyTiledImage) manager.openPreProcessedImage(0, 0);
            assertFalse("nothing loaded yet", lazy.isOpen());
            assertEquals("nothing loaded yet", 0, lazy.usedHeapMemory());
            Image crop = lazy.crop(new SimpleBoundingBox(100, 200, 50, 150, 0, Z - 1));
            assertSamePixels("crop", im.crop(new SimpleBoundingBox(100, 200, 50, 150, 0, Z - 1)), crop);
            assertTrue("tiles loaded", lazy.isOpen());
            assertTrue("some memory used", lazy.usedHeapMemory() > 0);
            assertTrue("less than the full frame", lazy.usedHeapMemory() < (long) X * Y * Z * 4);
            // freeLeastRecentlyUsedImage frees the lazy image
            long freed = manager.freeLeastRecentlyUsedImage();
            assertTrue("memory freed by eviction", freed > 0);
            assertEquals("no memory used after eviction", 0, lazy.usedHeapMemory());
            assertFalse("not open after eviction", lazy.isOpen());
            assertEquals("no file written in the temp directory", 0, tmp.listFiles().length);
            // the next crop re-reads and gives the same result
            assertSamePixels("crop after eviction", im.crop(new SimpleBoundingBox(100, 200, 50, 150, 0, Z - 1)), lazy.crop(new SimpleBoundingBox(100, 200, 50, 150, 0, Z - 1)));
            assertEquals("still no file written", 0, tmp.listFiles().length);
            // freeMemory(0.0) frees the lazy image as well
            lazy.crop(new SimpleBoundingBox(0, 10, 0, 10, 0, 0));
            assertTrue(lazy.isOpen());
            manager.freeMemory(0.0);
            assertFalse("freed by freeMemory(0.0)", lazy.isOpen());
            assertEquals("no memory used", 0, lazy.usedHeapMemory());
            assertEquals("no file written", 0, tmp.listFiles().length);
        } finally {
            manager.close();
        }
    }

    // ------------------------------------------------------------------ persistence across DAO instances

    @Test
    public void testReadThroughNewDaoInstance() throws IOException {
        ZarrImageDAO.Layout lay = layout(1, 128, 128, 0, ZarrImageDAO.Compression.NONE, 1);
        int X = 300, Y = 260, Z = 2;
        ZarrImageDAO writer = new ZarrImageDAO("pos0", dir(), i -> false, () -> 4, lay);
        Image[] frames = new Image[4];
        for (int t = 0; t < 4; ++t) {
            frames[t] = makeFloat(X, Y, Z, "img" + t, 20 + t);
            writer.writePreProcessedImage(frames[t], 0, t);
        }
        writer.freeMemory(); // close the writer: the frames must be readable through a new instance
        ZarrImageDAO reader = new ZarrImageDAO("pos0", dir(), i -> false, () -> 4, lay);
        File tmp = tmpDir("lazy_persistence");
        DiskBackedImageManagerImageDAO manager = new DiskBackedImageManagerImageDAO("pos0", reader, tmp.toString());
        try {
            for (int t = 0; t < 4; ++t) {
                Image expected = reader.openPreProcessedImage(0, t);
                LazyTiledImage lazy = (LazyTiledImage) manager.openPreProcessedImage(0, t);
                assertSamePixels("frame " + t + " through the new instance", expected, lazy.getImage());
                assertSamePixels("crop of frame " + t, expected.crop(new SimpleBoundingBox(10, 140, 200, 210, 0, Z - 1)), lazy.crop(new SimpleBoundingBox(10, 140, 200, 210, 0, Z - 1)));
            }
        } finally {
            manager.close();
        }
    }

    // ------------------------------------------------------------------ write / delete while a lazy image is open

    @Test
    public void testWriteAfterOpenAndDelete() throws IOException {
        ZarrImageDAO.Layout lay = layout(1, 0, 16, 0, ZarrImageDAO.Compression.NONE, 1);
        int X = 100, Y = 40, Z = 2;
        ZarrImageDAO zarrDAO = new ZarrImageDAO("pos0", dir(), i -> false, () -> 2, lay);
        ImageShort im0 = makeShort(X, Y, Z, "img0", 31);
        zarrDAO.writePreProcessedImage(im0, 0, 0);
        File tmp = tmpDir("lazy_write");
        DiskBackedImageManagerImageDAO manager = new DiskBackedImageManagerImageDAO("pos0", zarrDAO, tmp.toString());
        try {
            LazyTiledImage lazy = (LazyTiledImage) manager.openPreProcessedImage(0, 0);
            BoundingBox bb = new SimpleBoundingBox(20, 50, 5, 30, 0, Z - 1);
            assertSamePixels("before the write", im0.crop(bb), lazy.crop(bb));
            assertTrue(lazy.isOpen());
            // overwrite the frame through the manager: the next access must see the new data
            ImageShort im1 = makeShort(X, Y, Z, "img1", 32);
            manager.writePreProcessedImage(im1, 0, 0);
            assertSamePixels("after the write", im1.crop(bb), lazy.crop(bb));
            assertSamePixels("full frame after the write", im1, lazy.getImage());
            // delete the frame: the open lazy image is dropped, the frame reads as missing (as a deleted TIFF does)
            manager.deletePreProcessedImage(0, 0);
            try {
                manager.openPreProcessedImage(0, 0);
                fail("the deleted frame must read as missing");
            } catch (FileNotFoundException expected) { }
        } finally {
            manager.close();
        }
    }

    // ------------------------------------------------------------------ concurrency

    @Test(timeout = 120000)
    public void testConcurrentCropsAndEviction() throws IOException, InterruptedException {
        ZarrImageDAO.Layout lay = layout(1, 128, 128, 0, ZarrImageDAO.Compression.ZSTD, 3);
        int X = 260, Y = 260, Z = 2, T = 4;
        ZarrImageDAO zarrDAO = new ZarrImageDAO("pos0", dir(), i -> false, () -> T, lay);
        Image[] frames = new Image[T];
        Image[][] expectedCrops = new Image[T][];
        for (int t = 0; t < T; ++t) {
            frames[t] = makeShort(X, Y, Z, "img" + t, 50 + t);
            zarrDAO.writePreProcessedImage(frames[t], 0, t);
        }
        File tmp = tmpDir("lazy_concurrency");
        DiskBackedImageManagerImageDAO manager = new DiskBackedImageManagerImageDAO("pos0", zarrDAO, tmp.toString());
        try {
            // expected crops, computed on the fully loaded frames
            Random r = new Random(1234);
            List<BoundingBox> boxes = new ArrayList<>();
            for (int i = 0; i < 40; ++i) {
                int x0 = r.nextInt(X - 20), y0 = r.nextInt(Y - 20);
                boxes.add(new SimpleBoundingBox(x0, x0 + 5 + r.nextInt(150), y0, y0 + 5 + r.nextInt(150), r.nextInt(Z), r.nextInt(Z)));
            }
            for (int t = 0; t < T; ++t) {
                expectedCrops[t] = new Image[boxes.size()];
                for (int i = 0; i < boxes.size(); ++i) expectedCrops[t][i] = frames[t].crop(boxes.get(i));
            }
            int nThreads = 8;
            List<Thread> threads = new ArrayList<>();
            List<List<String>> errors = new ArrayList<>();
            java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean(false);
            for (int threadIdx = 0; threadIdx < nThreads; ++threadIdx) {
                final int th = threadIdx;
                List<String> errs = new ArrayList<>();
                errors.add(errs);
                Thread thread = new Thread(() -> {
                    Random rr = new Random(th);
                    for (int i = 0; i < 300; ++i) {
                        int t = rr.nextInt(T);
                        int b = rr.nextInt(boxes.size());
                        try {
                            Image lazy = manager.openPreProcessedImage(0, t);
                            Image crop = lazy.crop(boxes.get(b));
                            assertSamePixels("t" + t + " box" + b, expectedCrops[t][b], crop);
                        } catch (Throwable e) {
                            synchronized (errs) { errs.add("t" + t + " box" + b + ": " + e); }
                            return;
                        }
                    }
                }, "lazy-concurrent-" + th);
                threads.add(thread);
            }
            Thread evictor = new Thread(() -> {
                while (!stop.get()) {
                    try {
                        manager.freeLeastRecentlyUsedImage();
                        Thread.sleep(1);
                    } catch (Throwable e) {
                        return;
                    }
                }
            }, "lazy-evictor");
            for (Thread th : threads) th.start();
            evictor.start();
            for (Thread th : threads) th.join(100000);
            stop.set(true);
            evictor.join(10000);
            List<String> all = new ArrayList<>();
            for (List<String> errs : errors) synchronized (errs) { all.addAll(errs); }
            assertTrue("no error in concurrent crops: " + all, all.isEmpty());
            for (Thread th : threads) assertFalse("thread finished", th.isAlive());
            assertFalse("evictor finished", evictor.isAlive());
        } finally {
            manager.close();
        }
    }

    // SegmentedObject level: see TestLazyTiledSegmentedObject (bacmman.data_structure package: package-private SegmentedObject constructors)
}