package bacmman.image;

import bacmman.data_structure.dao.DiskBackedImageManager;
import bacmman.data_structure.dao.DiskBackedImageManagerImageDAO;
import bacmman.data_structure.dao.DiskBackedImageManagerImpl;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * A TiledDiskBackedImage must be stored in ONE file (all tiles at fixed offsets) instead of one file per tile.
 */
public class TestTiledDiskBackedSingleFile {
    static final int TILE_SIZE = 64; // 8x8 tiles: several tiles for the test images

    static File tempDir(String prefix) throws IOException {
        return Files.createTempDirectory(prefix).toFile();
    }

    static File[] listFiles(File dir) {
        File[] files = dir.listFiles();
        return files == null ? new File[0] : files;
    }

    /** deterministic gradient of the given type (values stay in the valid range of every tested type) */
    static Image gradient(Image type, int sizeX, int sizeY, int sizeZ) {
        ImageFloat values = new ImageFloat("g", sizeX, sizeY, sizeZ);
        for (int z = 0; z < sizeZ; ++z)
            for (int y = 0; y < sizeY; ++y)
                for (int x = 0; x < sizeX; ++x)
                    values.setPixel(x, y, z, 2 + (x * 7 + y * 3 + z * 11) % 48);
        return TypeConverter.convertToClassOf(values, type);
    }

    static Image[] types() {
        return new Image[]{
                new ImageByte("", 0, 0, 0),
                new ImageShort("", 0, 0, 0),
                new ImageFloat("", 0, 0, 0),
                new ImageFloat16("", 0, 0, 0),
                new ImageFloat16Scale("", 0, 0, 0, 2),
                new ImageFloat8Scale("", 0, 0, 0, 2),
                new ImageFloatU8Scale("", 0, 0, 0, 2)
        };
    }

    static void assertSamePixels(String msg, Image expected, Image actual) {
        assertEquals(msg + " sizeZ", expected.sizeZ(), actual.sizeZ());
        for (int z = 0; z < expected.sizeZ(); ++z)
            for (int y = 0; y < expected.sizeY(); ++y)
                for (int x = 0; x < expected.sizeX(); ++x)
                    assertEquals(msg + " x=" + x + " y=" + y + " z=" + z, expected.getPixel(x, y, z), actual.getPixel(x, y, z), 0);
    }

    static TiledDiskBackedImage tiledImage(Image source, DiskBackedImageManager manager) throws IOException {
        TiledDiskBackedImage tiled = new TiledDiskBackedImage(source.duplicate("t"), manager, true);
        tiled.setModified(true);
        tiled.freeMemory(true); // tiles written to disk, image released
        return tiled;
    }

    @Test
    public void testSingleFileAllTypes() throws IOException {
        int oldTileSize = TiledDiskBackedImage.targetTileSize;
        TiledDiskBackedImage.targetTileSize = TILE_SIZE;
        try {
            for (Image type : types()) {
                String msg = type.getClass().getSimpleName();
                File dir = tempDir("tdbf_" + msg);
                DiskBackedImageManager manager = new DiskBackedImageManagerImpl(dir.toString());
                try {
                    Image source = gradient(type, 20, 20, 3);
                    TiledDiskBackedImage tiled = tiledImage(source, manager);
                    assertTrue(msg + " several tiles", tiled.streamTiles().count() > 1);
                    File[] files = listFiles(dir);
                    assertEquals(msg + ": exactly one file per tiled image", 1, files.length);
                    assertFalse(msg + ": tiles not stored", !files[0].exists() || files[0].length() == 0);
                    // reload: pixel-exact through the tiles
                    assertSamePixels(msg + " tiles", source, tiled);
                    // reload: stitched image pixel-exact
                    assertSamePixels(msg + " stitched", source, tiled.getImage());
                    assertEquals(msg + ": still one file after reloads", 1, listFiles(dir).length);
                } finally {
                    manager.close();
                }
                assertEquals(msg + ": temp directory empty after close", 0, listFiles(dir).length);
            }
        } finally {
            TiledDiskBackedImage.targetTileSize = oldTileSize;
        }
    }

    @Test
    public void testInPlaceRewrite() throws IOException {
        int oldTileSize = TiledDiskBackedImage.targetTileSize;
        TiledDiskBackedImage.targetTileSize = TILE_SIZE;
        try {
            File dir = tempDir("tdbf_rewrite");
            DiskBackedImageManager manager = new DiskBackedImageManagerImpl(dir.toString());
            try {
                Image source = gradient(new ImageShort("", 0, 0, 0), 20, 20, 3);
                TiledDiskBackedImage tiled = tiledImage(source, manager);
                assertEquals("exactly one file", 1, listFiles(dir).length);
                File file = listFiles(dir)[0];
                long length = file.length();
                assertTrue("file not empty", length > 0);
                for (int cycle = 0; cycle < 3; ++cycle) { // 3 swap cycles in a row
                    // modify pixels belonging to several different tiles (tiles are 8x8x1 here)
                    tiled.setPixel(2, 2, 0, 24);
                    tiled.setPixel(9, 9, 1, 26);
                    tiled.setPixel(15, 3, 2, 28);
                    tiled.freeMemory(true);
                    assertEquals("file length unchanged (in-place rewrite), cycle " + cycle, length, file.length());
                    assertEquals("one file, cycle " + cycle, 1, listFiles(dir).length);
                    assertEquals("change 1 persisted, cycle " + cycle, 24, tiled.getPixel(2, 2, 0), 0);
                    assertEquals("change 2 persisted, cycle " + cycle, 26, tiled.getPixel(9, 9, 1), 0);
                    assertEquals("change 3 persisted, cycle " + cycle, 28, tiled.getPixel(15, 3, 2), 0);
                    assertSamePixels("full reload, cycle " + cycle, tiled, tiled.getImage());
                }
            } finally {
                manager.close();
            }
            assertEquals("temp directory empty after close", 0, listFiles(dir).length);
        } finally {
            TiledDiskBackedImage.targetTileSize = oldTileSize;
        }
    }

    @Test
    public void testFileDeletedOnce() throws IOException {
        int oldTileSize = TiledDiskBackedImage.targetTileSize;
        TiledDiskBackedImage.targetTileSize = TILE_SIZE;
        try {
            // detaching only some tiles does not delete the file while other tiles still live
            File dir = tempDir("tdbf_detach");
            DiskBackedImageManager manager = new DiskBackedImageManagerImpl(dir.toString());
            try {
                Image source = gradient(new ImageFloat("", 0, 0, 0), 20, 20, 3);
                TiledDiskBackedImage tiled = tiledImage(source, manager);
                List<DiskBackedImage<?>> tiles = new ArrayList<>();
                tiled.streamTiles().forEach(t -> tiles.add((DiskBackedImage<?>) t));
                assertTrue("several tiles", tiles.size() > 1);
                File file = listFiles(dir)[0];
                DiskBackedImage<?> doomed = tiles.get(0);
                manager.detach(doomed, true);
                assertTrue("file deleted while other tiles still live", file.exists());
                assertEquals("one file", 1, listFiles(dir).length);
                // surviving tiles still readable
                for (int i = 1; i < tiles.size(); ++i) {
                    DiskBackedImage<?> t = tiles.get(i);
                    assertTrue("tile " + i + " readable", t.getImage() != null);
                }
                // detach the remaining tiles: the file is deleted when the last slot is released
                for (int i = 1; i < tiles.size(); ++i) manager.detach(tiles.get(i), true);
                assertFalse("file not deleted after last tile detached", file.exists());
                assertEquals("temp directory empty", 0, listFiles(dir).length);
            } finally {
                manager.close();
            }

            // detaching the tiled image deletes the file
            File dir2 = tempDir("tdbf_detach_tiled");
            DiskBackedImageManager manager2 = new DiskBackedImageManagerImpl(dir2.toString());
            try {
                Image source = gradient(new ImageShort("", 0, 0, 0), 20, 20, 3);
                TiledDiskBackedImage tiled = tiledImage(source, manager2);
                File file = listFiles(dir2)[0];
                manager2.detach(tiled, true);
                assertFalse("file not deleted after tiled image detached", file.exists());
                assertEquals("temp directory empty", 0, listFiles(dir2).length);
            } finally {
                manager2.close();
            }

            // clear() empties the temp directory
            File dir3 = tempDir("tdbf_clear");
            DiskBackedImageManager manager3 = new DiskBackedImageManagerImpl(dir3.toString());
            try {
                Image source = gradient(new ImageByte("", 0, 0, 0), 20, 20, 3);
                tiledImage(source, manager3);
                tiledImage(gradient(new ImageFloat16("", 0, 0, 0), 12, 12, 2), manager3);
                assertEquals("two files (one per tiled image)", 2, listFiles(dir3).length);
                manager3.clear(true);
                assertEquals("temp directory empty after clear", 0, listFiles(dir3).length);
            } finally {
                manager3.close();
            }
            assertEquals("temp directory empty after close", 0, listFiles(dir3).length);
        } finally {
            TiledDiskBackedImage.targetTileSize = oldTileSize;
        }
    }

    @Test
    public void testConcurrentAccess() throws Exception {
        int oldTileSize = TiledDiskBackedImage.targetTileSize;
        TiledDiskBackedImage.targetTileSize = TILE_SIZE;
        try {
            File dir = tempDir("tdbf_conc");
            DiskBackedImageManager manager = new DiskBackedImageManagerImpl(dir.toString());
            try {
                ImageFloat source = (ImageFloat) gradient(new ImageFloat("", 0, 0, 0), 32, 32, 2);
                TiledDiskBackedImage tiled = tiledImage(source, manager);
                assertEquals("exactly one file", 1, listFiles(dir).length);
                int nThreads = 8;
                // 32x32 with 8x8 tiles -> 16 tiles; each thread owns 2 disjoint tiles of the first z-plane
                final List<DiskBackedImage<?>> tiles = new ArrayList<>();
                tiled.streamTiles().forEach(t -> tiles.add((DiskBackedImage<?>) t));
                assertTrue("enough tiles", tiles.size() >= 16); // tiles 0..15 are the z=0 plane tiles (stream order is z,y,x)
                CountDownLatch start = new CountDownLatch(1);
                CountDownLatch done = new CountDownLatch(nThreads);
                AtomicInteger errors = new AtomicInteger(0);
                for (int t = 0; t < nThreads; ++t) {
                    final int threadId = t;
                    final List<DiskBackedImage<?>> myTiles = new ArrayList<>();
                    myTiles.add(tiles.get(threadId));
                    myTiles.add(tiles.get(threadId + nThreads));
                    Thread th = new Thread(() -> {
                        try {
                            start.await();
                            for (int iter = 0; iter < 20; ++iter) {
                                for (DiskBackedImage<?> tile : myTiles) {
                                    int px = tile.xMin() + (iter % tile.sizeX());
                                    int py = tile.yMin();
                                    double value = 2 + threadId * 2 + (iter % 2) * 2;
                                    tiled.setPixel(px, py, 0, value); // routes to this thread's tile
                                    if (tiled.getPixel(px, py, 0) != value) errors.incrementAndGet();
                                    tile.freeMemory(true); // concurrent store of a distinct region of the shared file
                                    if (tiled.getPixel(px, py, 0) != value) errors.incrementAndGet();
                                }
                            }
                        } catch (Throwable e) {
                            e.printStackTrace();
                            errors.incrementAndGet();
                        } finally {
                            done.countDown();
                        }
                    }, "tdbf-thread-" + t);
                    th.start();
                }
                start.countDown();
                done.await();
                assertEquals("no errors during concurrent access", 0, errors.get());
                // values intact: each thread's last write per pixel is present, all other pixels unchanged
                ImageFloat expected = (ImageFloat) source.duplicate("expected");
                for (int t = 0; t < nThreads; ++t) {
                    for (DiskBackedImage<?> tile : new DiskBackedImage[]{tiles.get(t), tiles.get(t + nThreads)}) {
                        for (int p = 0; p < tile.sizeX(); ++p) expected.setPixel(tile.xMin() + p, tile.yMin(), 0, 2 + t * 2 + (p % 2) * 2);
                    }
                }
                assertSamePixels("full reload after concurrent access", expected, tiled);
                assertEquals("still one file", 1, listFiles(dir).length);
            } finally {
                manager.close();
            }
            assertEquals("temp directory empty after close", 0, listFiles(dir).length);
        } finally {
            TiledDiskBackedImage.targetTileSize = oldTileSize;
        }
    }

    /**
     * Outcomes compatible with a detach racing with tile IO: after detach the image is unusable, so a detached-image
     * NullPointerException (manager == null) or an "erased" / "deleted" IO error are expected. Anything else (e.g. a
     * closed channel or a truncated file pulled out from under an in-flight IO) means the close did not wait for IO.
     */
    static boolean isBenignDetachRace(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof NullPointerException) return true; // detached image / tile: manager == null
            if (t instanceof IOException) {
                String m = t.getMessage();
                if (m != null && (m.contains("erased") || m.contains("deleted"))) return true;
            }
        }
        return false;
    }

    /**
     * Closing / deleting the shared file (last slot released by detach, manager clear) must wait for tile IO in
     * flight (per-file read / write lock in {@link bacmman.data_structure.dao.DiskBackedImageFileStore}): readers
     * either succeed or fail with a benign detach-race outcome, never with a closed-channel or truncated-file error.
     */
    @Test
    public void testDetachWaitsForInFlightTileIo() throws Exception {
        int oldTileSize = TiledDiskBackedImage.targetTileSize;
        TiledDiskBackedImage.targetTileSize = TILE_SIZE;
        try {
            for (int round = 0; round < 20; ++round) {
                File dir = tempDir("tdbf_race");
                DiskBackedImageManagerImpl manager = new DiskBackedImageManagerImpl(dir.toString());
                try {
                    ImageFloat source = (ImageFloat) gradient(new ImageFloat("", 0, 0, 0), 128, 128, 4);
                    TiledDiskBackedImage tiled = tiledImage(source, manager); // tiles stored in one shared file
                    assertTrue("several tiles", tiled.streamTiles().count() > 1);
                    AtomicBoolean stop = new AtomicBoolean(false);
                    CountDownLatch started = new CountDownLatch(4);
                    List<Throwable> errors = Collections.synchronizedList(new ArrayList<Throwable>());
                    List<Thread> readers = new ArrayList<>();
                    for (int r = 0; r < 4; ++r) {
                        Thread th = new Thread(() -> {
                            started.countDown();
                            try {
                                while (!stop.get()) {
                                    tiled.freeMemory(false); // release the stitched image: next getImage() re-reads every tile
                                    Image im = tiled.getImage(); // stitch: reads all tiles of the shared file
                                    im.getPixel(3, 3, 1);
                                }
                            } catch (Throwable e) {
                                if (!isBenignDetachRace(e)) errors.add(e);
                            }
                        }, "tdbf-race-reader-" + r);
                        readers.add(th);
                        th.start();
                    }
                    started.await();
                    Thread.sleep(2); // let the readers get into tile IO
                    manager.detach(tiled, true); // releases all slots: closes and deletes the shared file
                    stop.set(true);
                    for (Thread th : readers) th.join(30000);
                    assertTrue("no unexpected errors in round " + round + ": " + errors, errors.isEmpty());
                    assertEquals("temp directory empty after detach in round " + round, 0, listFiles(dir).length);
                } finally {
                    manager.close();
                }
            }
        } finally {
            TiledDiskBackedImage.targetTileSize = oldTileSize;
        }
    }

    @Test
    public void testDaoManagerRoundTrip() throws IOException {
        int oldTileSize = TiledDiskBackedImage.targetTileSize;
        TiledDiskBackedImage.targetTileSize = TILE_SIZE;
        try {
            File dir = tempDir("tdbf_dao");
            // the ImageDAO is not used on the temp-storage path exercised here
            DiskBackedImageManagerImageDAO manager = new DiskBackedImageManagerImageDAO("pos", null, dir.toString());
            try {
                Image source = gradient(new ImageShort("", 0, 0, 0), 20, 20, 3);
                TiledDiskBackedImage tiled = tiledImage(source, manager);
                assertTrue("several tiles", tiled.streamTiles().count() > 1);
                assertEquals("exactly one file per tiled image", 1, listFiles(dir).length);
                assertSamePixels("tiles", source, tiled);
                assertSamePixels("stitched", source, tiled.getImage());
                manager.detach(tiled, true);
                assertEquals("temp directory empty after detach", 0, listFiles(dir).length);
            } finally {
                manager.close();
            }
            assertEquals("temp directory empty after close", 0, listFiles(dir).length);
        } finally {
            TiledDiskBackedImage.targetTileSize = oldTileSize;
        }
    }
}