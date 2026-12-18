package bacmman.image;

import bacmman.data_structure.dao.DiskBackedImageManager;
import bacmman.data_structure.dao.DiskBackedImageMemoryGuard;

import java.io.IOException;
import java.util.stream.DoubleStream;

/**
 * Disk-backed image whose content is loaded lazily, tile by tile, from a store that can read regions
 * efficiently (e.g. Zarr pre-processed images with chunks smaller than the frame): a region access (crop,
 * getPixel, getZPlane ...) loads only the tiles intersecting the region, with ONE bounded read of the
 * bounding box of the missing tiles, cut into tiles; a whole-image access (getImage, getPixelArray ...)
 * reads the whole frame once (or stitches the loaded tiles). The tiles are plain images (not DiskBackedImages,
 * not registered in the manager queue individually): the lazy image is ONE queue entry.
 * <p>Not writable: setPixel / addPixel / invert throw, as a non-writable {@link SimpleDiskBackedImage}.
 * freeMemory drops the loaded content (full image and tiles) and never writes anything: the data is re-read
 * from the store later.
 * <p>Locking: all loads and content reads happen while holding the lock of this image; the memory guard
 * ({@link DiskBackedImageMemoryGuard#beforeLoading}) is called BEFORE taking that lock (as in
 * {@link SimpleDiskBackedImage} and {@link TiledDiskBackedImage}) so that eviction (freeMemory, waiting on
 * the same lock) cannot deadlock with a loading thread. Tile arrays are replaced (copy-on-write) under the
 * lock, so a reader that captured the array never sees a half-filled one; a content read never touches a
 * tile that is being dropped because drops and reads are serialized on the image lock.
 * <p>Tile coordinates: tiles carry the absolute coordinates of the tile grid cell of the frame (offset 0),
 * like the tiles of a {@link TiledDiskBackedImage}; the frame is assumed to have offset (0,0,0) (the contract
 * of the pre-processed image readers). Offset / calibration overrides behave like in SimpleDiskBackedImage.
 */
public class LazyTiledImage<I extends Image<I>> extends DiskBackedImage<I> {

    /**
     * Bounded read: loads the region of the frame intersecting {@param bounds} (frame coordinates, offset (0,0,0)).
     * The returned image is the crop translated to the bounds in x/y, with z offset 0 and planes starting at the
     * first z of the bounds (as ZarrImageDAO.openPreProcessedImage(c, t, bounds) does); the z shift to the frame
     * coordinates is applied here before cutting the tiles.
     */
    public interface BoundedLoader {
        Image load(BoundingBox bounds) throws IOException;
    }
    /** full-frame read: loads the whole frame (offset (0,0,0)) */
    public interface FullLoader {
        Image load() throws IOException;
    }

    final int[] tileSize; // {cx, cy, 1}: tile dimensions, aligned with the storage chunks
    final int nX, nY, nZ; // number of tiles per axis
    final BoundedLoader boundedLoader;
    final FullLoader fullLoader;
    volatile I image; // full frame, once loaded
    volatile I[][][] tilesZYX; // tiles (plain images with absolute coordinates); replaced copy-on-write under the lock; null if no tile loaded

    public LazyTiledImage(String name, ImageProperties props, I imageType, int[] tileSize, BoundedLoader boundedLoader, FullLoader fullLoader, DiskBackedImageManager manager) {
        super(name, props, imageType, manager, false);
        if (tileSize==null || tileSize.length!=3 || tileSize[0]<1 || tileSize[1]<1 || tileSize[2]<1) throw new IllegalArgumentException("invalid tile size: "+java.util.Arrays.toString(tileSize));
        this.tileSize = tileSize.clone();
        this.boundedLoader = boundedLoader;
        this.fullLoader = fullLoader;
        this.nX = (sizeX + this.tileSize[0] - 1) / this.tileSize[0];
        this.nY = (sizeY + this.tileSize[1] - 1) / this.tileSize[1];
        this.nZ = (sizeZ + this.tileSize[2] - 1) / this.tileSize[2];
    }

    /**
     * @return the type of the loaded image (current encoding parameters) or, if not loaded, the type of the frame in the store
     */
    @Override
    public I getImageType() {
        I im = image;
        return im != null ? Image.copyType(im) : imageType;
    }

    /**
     * Drops the loaded content (full image and tiles) so that the next access re-reads the frame from the store.
     * Used by the manager when the frame is overwritten: nothing is ever written by this image.
     */
    public synchronized void invalidate() {
        image = null;
        tilesZYX = null;
    }

    @Override
    public void freeMemory(boolean storeIfModified) {
        invalidate(); // never writes: the content is re-read from the store
    }

    @Override
    public boolean isOpen() {
        return image != null || hasOpenedTile();
    }

    private boolean hasOpenedTile() {
        I[][][] t = tilesZYX;
        if (t == null) return false;
        for (I[][] a : t) for (I[] b : a) for (I tile : b) if (tile != null) return true;
        return false;
    }

    @Override
    public long usedHeapMemory() {
        long sum = image != null ? heapMemory() : 0;
        I[][][] t = tilesZYX;
        if (t != null) {
            for (I[][] a : t) for (I[] b : a) for (I tile : b) {
                if (tile != null) sum += (long) tile.sizeXYZ() * imageType.byteCount();
            }
        }
        return sum;
    }

    /** memory guard before loading {@param bytes} (called without holding the lock of this image); nothing is done when nothing is to be loaded or once detached */
    private void beforeLoading(long bytes) {
        DiskBackedImageManager m = manager;
        if (bytes > 0 && m != null) DiskBackedImageMemoryGuard.beforeLoading(m, bytes);
    }

    /** true if the tile containing (x, y, z) is not loaded (estimate without the lock) */
    private boolean tileMissing(int x, int y, int z) {
        if (image != null) return false;
        I[][][] t = tilesZYX;
        if (t == null) return true;
        int ix = x / tileSize[0], iy = y / tileSize[1], iz = z / tileSize[2];
        if (ix < 0 || iy < 0 || iz < 0 || ix >= nX || iy >= nY || iz >= nZ) return false;
        return t[iz][iy][ix] == null;
    }

    private long tileBytes() {
        return (long) tileSize[0] * tileSize[1] * tileSize[2] * imageType.byteCount();
    }

    // ------------------------------------------------------------------ whole image access

    @Override
    public I getImage() {
        if (image == null) beforeLoading(heapMemory()); // before acquiring the lock of this image (avoids deadlocks with eviction)
        synchronized (this) {
            if (image == null) {
                if (tilesZYX == null) image = loadFullFrame();
                else {
                    ensureTilesLocked(frameBounds());
                    stitchImage();
                }
            } else { // case calibration / offset have been modified on this object
                if (!image.getOffset().sameOffset(this)) image.resetOffset().translate(this);
                image.setCalibration(scaleXY, scaleZ);
            }
            return image;
        }
    }

    private I loadFullFrame() {
        Image full;
        try {
            full = fullLoader.load();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        if (!full.getOffset().sameOffset(this)) full.resetOffset().translate(this);
        full.setCalibration(scaleXY, scaleZ);
        return (I) full;
    }

    /** full image from the tiles (raw copy, same encoding); the tiles are dropped once the full image is kept */
    private void stitchImage() {
        I full = newImage(name, new SimpleImageProperties(sizeX, sizeY, sizeZ, scaleXY, scaleZ));
        I[][][] t = tilesZYX;
        for (int iz = 0; iz < nZ; ++iz) {
            for (int iy = 0; iy < nY; ++iy) {
                for (int ix = 0; ix < nX; ++ix) {
                    I tile = t[iz][iy][ix];
                    if (tile != null) Image.pasteImage(tile, full, new SimpleOffset(tile.xMin(), tile.yMin(), tile.zMin()));
                }
            }
        }
        if (!full.getOffset().sameOffset(this)) full.resetOffset().translate(this);
        full.setCalibration(scaleXY, scaleZ);
        image = full;
        tilesZYX = null; // the full image is kept: the tiles are not needed anymore
    }

    @Override
    public Object[] getPixelArray() {
        return getImage().getPixelArray();
    }

    // ------------------------------------------------------------------ region access

    /**
     * Copies the region of this image (tiles, or the full image if loaded) into {@param dest} at
     * {@param destOffset} (coordinates relative to the content of {@param dest}), as
     * {@link TiledDiskBackedImage#pasteView} does for its tiles. The tiles intersecting {@param view} are
     * loaded if missing (ONE bounded read of the bounding box of the missing tiles).
     */
    public void pasteView(Image dest, Offset destOffset, BoundingBox view) {
        beforeLoading(missingTilesBytes(view)); // before acquiring the lock of this image
        synchronized (this) {
            ensureTilesLocked(view);
            I im = image;
            if (im != null) {
                Image.pasteImageView(im, dest, destOffset, view);
                return;
            }
            I[][][] t = tilesZYX;
            if (t == null) return; // nothing to copy
            int minZ = view.zMin() / tileSize[2], maxZ = view.zMax() / tileSize[2];
            int minY = view.yMin() / tileSize[1], maxY = view.yMax() / tileSize[1];
            int minX = view.xMin() / tileSize[0], maxX = view.xMax() / tileSize[0];
            for (int z = Math.max(minZ, 0); z <= Math.min(maxZ, nZ - 1); ++z) {
                for (int y = Math.max(minY, 0); y <= Math.min(maxY, nY - 1); ++y) {
                    for (int x = Math.max(minX, 0); x <= Math.min(maxX, nX - 1); ++x) {
                        I tile = t[z][y][x];
                        if (tile == null) continue;
                        SimpleBoundingBox inter = BoundingBox.getIntersection(tile, view);
                        if (!inter.isValid()) continue;
                        Offset dOff = new SimpleOffset(inter).translateReverse(view);
                        if (destOffset != null) dOff.translate(destOffset);
                        Image.pasteImageView(tile, dest, dOff, (BoundingBox) inter.duplicate().translateReverse(tile));
                    }
                }
            }
        }
    }

    @Override
    public I crop(BoundingBox bounds) {
        I res = newImage(name, new SimpleImageProperties(bounds, scaleXY, scaleZ));
        res.setCalibration(this);
        res.translate(this); // bounds are relative to this image
        if (!BoundingBox.intersect(getBoundingBox().resetOffset(), bounds)) return res; // no data is copied
        pasteView(res, null, bounds);
        return res;
    }

    @Override
    public I getZPlane(int idxZ) {
        I im = image;
        if (im != null) return im.getZPlane(idxZ);
        if (sizeZ == 0 && idxZ == 0) return getImage();
        I plane = newImage("plane" + idxZ, new SimpleImageProperties(sizeX, sizeY, 1, scaleXY, scaleZ));
        beforeLoading(missingTilesBytes(new SimpleBoundingBox(0, sizeX - 1, 0, sizeY - 1, idxZ, idxZ))); // one z layer of tiles
        synchronized (this) {
            im = image;
            if (im != null) return im.getZPlane(idxZ);
            ensureTilesLocked(new SimpleBoundingBox(0, sizeX - 1, 0, sizeY - 1, idxZ, idxZ));
            I[][][] t = tilesZYX;
            if (t != null) {
                for (int y = 0; y < nY; ++y) {
                    for (int x = 0; x < nX; ++x) {
                        I tile = t[idxZ / tileSize[2]][y][x];
                        if (tile == null) continue;
                        Image.pasteImage(tile.getZPlane(0), plane, new SimpleOffset(tile.xMin(), tile.yMin(), 0));
                    }
                }
            }
        }
        plane.translate(xMin, yMin, zMin + idxZ);
        return plane;
    }

    @Override
    public double getPixel(int x, int y, int z) {
        I im = image;
        if (tileMissing(x, y, z)) beforeLoading(tileBytes()); // only when a tile is to be loaded: not for every pixel
        synchronized (this) {
            im = image;
            if (im != null) return im.getPixel(x, y, z);
            I tile = tileForLocked(x, y, z);
            return tile.getPixel(x % tileSize[0], y % tileSize[1], z % tileSize[2]);
        }
    }

    @Override
    public double getPixelWithOffset(int x, int y, int z) {
        return getPixel(x - xMin, y - yMin, z - zMin);
    }

    @Override
    public double getPixelLinInterX(int x, int y, int z, float dx) {
        I im = image;
        if (tileMissing(x, y, z)) beforeLoading(tileBytes()); // only when a tile is to be loaded: not for every pixel
        synchronized (this) {
            im = image;
            if (im != null) return im.getPixelLinInterX(x, y, z, dx);
            I tile = tileForLocked(x, y, z);
            int lx = x % tileSize[0], ly = y % tileSize[1], lz = z % tileSize[2];
            if (lx + 1 < tile.sizeX()) return tile.getPixelLinInterX(lx, ly, lz, dx); // interpolation within the tile
            if (x + 1 >= sizeX) return tile.getPixel(lx, ly, lz); // at the image border: a full frame read would be out of bounds
            // interpolation across a tile border: the same float arithmetic as the pixel types, to give the same result as a full frame read
            float p0 = (float) getPixel(x, y, z);
            float p1 = (float) getPixel(x + 1, y, z);
            return p0 * (1 - dx) + dx * p1;
        }
    }

    @Override
    public double getPixel(int xy, int z) {
        return getPixel(xy % sizeX, xy / sizeX, z);
    }

    // the following methods are not region paths: they load the whole frame (see getImage)

    @Override
    public void setPixel(int x, int y, int z, double value) {
        if (writable) {
            if (!modified) modified = true;
        } else throw new RuntimeException("Image not writable");
    }

    @Override
    public void setPixelWithOffset(int x, int y, int z, double value) {
        if (writable) {
            if (!modified) modified = true;
        } else throw new RuntimeException("Image not writable");
    }

    @Override
    public void addPixel(int x, int y, int z, double value) {
        if (writable) {
            if (!modified) modified = true;
        } else throw new RuntimeException("Image not writable");
    }

    @Override
    public void addPixelWithOffset(int x, int y, int z, double value) {
        if (writable) {
            if (!modified) modified = true;
        } else throw new RuntimeException("Image not writable");
    }

    @Override
    public void setPixel(int xy, int z, double value) {
        if (writable) {
            if (!modified) modified = true;
        } else throw new RuntimeException("Image not writable");
    }

    @Override
    public void invert() {
        if (writable) {
            if (!modified) modified = true;
        } else throw new RuntimeException("Image not writable");
    }

    @Override
    public int byteCount() {
        return imageType.byteCount();
    }

    @Override
    public boolean floatingPoint() {
        return imageType.floatingPoint();
    }

    @Override
    public I duplicate(String name) {
        return getImage().duplicate(name);
    }

    @Override
    public I newImage(String name, ImageProperties properties) {
        return getImageType().newImage(name, properties);
    }

    @Override
    public DoubleStream streamPlane(int z) {
        I im = image;
        return im != null ? im.streamPlane(z) : getZPlane(z).stream();
    }

    @Override
    public DoubleStream streamPlane(int z, ImageMask mask, boolean maskHasAbsoluteOffset) {
        return getImage().streamPlane(z, mask, maskHasAbsoluteOffset);
    }

    @Override
    public boolean insideMask(int x, int y, int z) {
        I im = image;
        if (tileMissing(x, y, z)) beforeLoading(tileBytes()); // only when a tile is to be loaded: not for every pixel
        synchronized (this) {
            im = image;
            if (im != null) return im.insideMask(x, y, z);
            I tile = tileForLocked(x, y, z);
            return tile.insideMask(x % tileSize[0], y % tileSize[1], z % tileSize[2]);
        }
    }

    @Override
    public boolean insideMask(int xy, int z) {
        return insideMask(xy % sizeX, xy / sizeX, z);
    }

    @Override
    public boolean insideMaskWithOffset(int x, int y, int z) {
        return insideMask(x - xMin, y - yMin, z - zMin);
    }

    @Override
    public int count() {
        return getImage().count();
    }

    @Override
    public ImageMask duplicateMask() {
        return getImage().duplicateMask();
    }

    @Override
    public I setCalibration(double scaleXY, double scaleZ) {
        super.setCalibration(scaleXY, scaleZ);
        I im = image;
        if (im != null) im.setCalibration(scaleXY, scaleZ);
        return (I) this;
    }

    @Override
    public I resetOffset() {
        super.resetOffset();
        I im = image;
        if (im != null) im.resetOffset();
        return (I) this;
    }

    @Override
    public I reverseOffset() {
        super.reverseOffset();
        I im = image;
        if (im != null) im.reverseOffset();
        return (I) this;
    }

    @Override
    public I translate(Offset offset) {
        super.translate(offset);
        I im = image;
        if (im != null) im.translate(offset);
        return (I) this;
    }

    @Override
    public I translate(int dx, int dy, int dz) {
        super.translate(dx, dy, dz);
        I im = image;
        if (im != null) im.translate(dx, dy, dz);
        return (I) this;
    }

    // ------------------------------------------------------------------ tile management (called while holding the lock, except the byte estimate)

    private BoundingBox frameBounds() {
        return new SimpleBoundingBox(0, sizeX - 1, 0, sizeY - 1, 0, sizeZ - 1);
    }

    private BoundingBox tileBounds(int iz, int iy, int ix) {
        int x0 = ix * tileSize[0], y0 = iy * tileSize[1], z0 = iz * tileSize[2];
        return new SimpleBoundingBox(x0, Math.min(x0 + tileSize[0] - 1, sizeX - 1), y0, Math.min(y0 + tileSize[1] - 1, sizeY - 1), z0, Math.min(z0 + tileSize[2] - 1, sizeZ - 1));
    }

    /** bounding box of the tiles intersecting {@param region} that are not loaded; null if all are loaded (or nothing intersects the frame) */
    private BoundingBox missingTilesBds(I[][][] t, BoundingBox region) {
        SimpleBoundingBox inter = BoundingBox.getIntersection(frameBounds(), region);
        if (!inter.isValid()) return null;
        int ix0 = Math.max(0, inter.xMin() / tileSize[0]), ix1 = Math.min(nX - 1, inter.xMax() / tileSize[0]);
        int iy0 = Math.max(0, inter.yMin() / tileSize[1]), iy1 = Math.min(nY - 1, inter.yMax() / tileSize[1]);
        int iz0 = Math.max(0, inter.zMin() / tileSize[2]), iz1 = Math.min(nZ - 1, inter.zMax() / tileSize[2]);
        MutableBoundingBox missing = null;
        for (int iz = iz0; iz <= iz1; ++iz) {
            for (int iy = iy0; iy <= iy1; ++iy) {
                for (int ix = ix0; ix <= ix1; ++ix) {
                    if (t == null || t[iz][iy][ix] == null) {
                        BoundingBox tb = tileBounds(iz, iy, ix);
                        if (missing == null) missing = new MutableBoundingBox(tb);
                        else {
                            missing.unionX(tb.xMax());
                            missing.unionY(tb.yMax());
                            missing.unionZ(tb.zMax());
                            missing.unionX(tb.xMin());
                            missing.unionY(tb.yMin());
                            missing.unionZ(tb.zMin());
                        }
                    }
                }
            }
        }
        return missing;
    }

    /** estimate (without the lock) of the heap bytes of the tiles intersecting {@param region} that are not loaded; 0 if none */
    private long missingTilesBytes(BoundingBox region) {
        I[][][] t = tilesZYX;
        if (image != null) return 0;
        BoundingBox missing = missingTilesBds(t, region);
        return missing != null ? (long) missing.sizeX() * missing.sizeY() * missing.sizeZ() * imageType.byteCount() : 0;
    }

    /** loads the tiles intersecting {@param region} that are missing, with ONE bounded read of their bounding box; must be called while holding the lock */
    private void ensureTilesLocked(BoundingBox region) {
        if (image != null) return;
        I[][][] old = tilesZYX;
        BoundingBox missing = missingTilesBds(old, region);
        if (missing == null) return;
        Image loaded;
        try {
            loaded = boundedLoader.load(missing);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        // the bounded read returns the crop translated to the bounds in x/y and z offset 0: shift it so that
        // the tile coordinates (absolute) match the plane / row indices of the loaded content
        loaded.translate(0, 0, missing.zMin());
        @SuppressWarnings("unchecked")
        I[][][] nt = (I[][][]) new Image[nZ][nY][nX];
        if (old != null) {
            for (int iz = 0; iz < nZ; ++iz) {
                System.arraycopy(old[iz], 0, nt[iz], 0, nY);
            }
        }
        SimpleBoundingBox inter = BoundingBox.getIntersection(frameBounds(), missing);
        int ix0 = Math.max(0, inter.xMin() / tileSize[0]), ix1 = Math.min(nX - 1, inter.xMax() / tileSize[0]);
        int iy0 = Math.max(0, inter.yMin() / tileSize[1]), iy1 = Math.min(nY - 1, inter.yMax() / tileSize[1]);
        int iz0 = Math.max(0, inter.zMin() / tileSize[2]), iz1 = Math.min(nZ - 1, inter.zMax() / tileSize[2]);
        for (int iz = iz0; iz <= iz1; ++iz) {
            for (int iy = iy0; iy <= iy1; ++iy) {
                for (int ix = ix0; ix <= ix1; ++ix) {
                    if (nt[iz][iy][ix] == null) {
                        BoundingBox tb = tileBounds(iz, iy, ix);
                        BoundingBox tbInLoaded = new SimpleBoundingBox(tb).translate(loaded.getOffset().reverseOffset());
                        nt[iz][iy][ix] = (I) loaded.crop(tbInLoaded);
                    }
                }
            }
        }
        tilesZYX = nt; // copy-on-write: a reader that captured the previous array is unaffected
    }

    /** the tile containing the pixel (x, y, z), loaded if missing; must be called while holding the lock */
    private I tileForLocked(int x, int y, int z) {
        ensureTilesLocked(new SimpleBoundingBox(x, x, y, y, z, z));
        I tile = tilesZYX[z / tileSize[2]][y / tileSize[1]][x / tileSize[0]];
        if (tile == null) throw new IllegalStateException("tile not loaded: (" + x + "," + y + "," + z + ")");
        return tile;
    }
}