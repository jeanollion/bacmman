package bacmman.image;

import bacmman.data_structure.dao.DiskBackedImageMemoryGuard;
import bacmman.data_structure.dao.DiskBackedImageManager;
import bacmman.utils.StreamConcatenation;

import java.io.IOException;
import java.util.ArrayList;
import java.util.stream.DoubleStream;
import java.util.stream.IntStream;
import java.util.stream.Stream;

public class TiledDiskBackedImage<I extends Image<I>> extends DiskBackedImage<I> {
    static int targetTileSize = 512 * 512;
    int[] tileDimensions;
    volatile DiskBackedImage<I>[][][] tilesZYX;
    final Object tileLock = new Object();
    volatile boolean tilingImage = false;
    volatile I image;
    /** shared storage (ONE file) in which the tiles are stored; released when this tiled image is detached */
    volatile DiskBackedImageManager.SharedStorage sharedStorage;

    public TiledDiskBackedImage(I image, DiskBackedImageManager manager, boolean writable) {
        super(image.getName(), image, Image.copyType(image), manager, writable);
        this.image = image;
    }

    /**
     * @return the type of the loaded image (current encoding parameters) or, if not loaded, the type used to stitch the tiles
     */
    @Override
    public I getImageType() {
        I im = image;
        return im != null ? Image.copyType(im) : imageType;
    }

    public Stream<DiskBackedImage<I>> streamTiles() {
        if (tilingImage) synchronized (tileLock) { } // wait for tiling to finish
        DiskBackedImage<I>[][][] t = tilesZYX;
        if (t == null) return Stream.empty();
        else return Stream.of(t).flatMap(Stream::of).flatMap(Stream::of);
    }

    protected int[] getNTileAxis() {
        int[] size = image.dimensions();
        return IntStream.range(0, 3).map(i -> i > size.length - 1 ? 1 : (int) Math.ceil((double) size[i] / tileDimensions[i])).toArray();
    }

    protected DiskBackedImage<I>[][][] tileImage(boolean freeMemory) throws IOException {
        if (tileDimensions == null) tileDimensions = TileUtils.getOptimalTileSize(image.dimensions(), targetTileSize);
        if (tileDimensions.length == 2) tileDimensions = new int[]{tileDimensions[0], tileDimensions[1], 1};
        int[] nTilesAxis = getNTileAxis();
        DiskBackedImage<I>[][][] tiles = new DiskBackedImage[nTilesAxis[2]][nTilesAxis[1]][nTilesAxis[0]];
        BoundingBox imageBds = image.getBoundingBox().resetOffset();
        // ONE file for all tiles (null if the manager does not support shared storage: one file per tile)
        DiskBackedImageManager.SharedStorage storage = manager.createSharedStorage();
        boolean ok = false;
        try {
            int zCoord = 0;
            for (int z = 0; z < tiles.length; ++z) {
                int yCoord = 0;
                for (int y = 0; y < tiles[0].length; ++y) {
                    int xCoord = 0;
                    for (int x = 0; x < tiles[0][0].length; ++x) {
                        if (manager.isClearRequested()) throw new DiskBackedImageManager.ClearRequestedException();
                        MutableBoundingBox bds = new MutableBoundingBox(xCoord, xCoord + tileDimensions[0] - 1, yCoord, yCoord + tileDimensions[1] - 1, zCoord, nTilesAxis[2]>1 ? zCoord + tileDimensions[2] - 1 : 0)
                                .contract(imageBds);
                        tiles[z][y][x] = manager.createDiskBackedImage(image.crop(bds), writable, freeMemory, storage);
                        xCoord += tileDimensions[0];
                    }
                    yCoord += tileDimensions[1];
                }
                zCoord += tileDimensions[2];
            }
            ok = true;
            DiskBackedImageManager.SharedStorage previous = sharedStorage;
            sharedStorage = storage;
            if (previous != null && previous != storage) manager.releaseSharedStorage(previous); // re-tiling: the previous tiles were detached
            return tiles;
        } finally {
            if (!ok) { // any Throwable: release what was already created
                for (DiskBackedImage<I>[][] a : tiles) for (DiskBackedImage<I>[] b : a) for (DiskBackedImage<I> t : b) {
                    if (t != null) try { manager.detach(t, true); } catch (Throwable ignored) { }
                }
                if (storage != null) try { manager.releaseSharedStorage(storage); } catch (Throwable ignored) { }
            }
        }
    }

    @Override
    public void detach() {
        DiskBackedImageManager.SharedStorage storage = this.sharedStorage;
        this.sharedStorage = null;
        if (storage != null && manager != null) manager.releaseSharedStorage(storage); // deletes the shared file (exactly once)
        super.detach();
    }

    protected void stitchImage() {
        if (tilingImage) synchronized (tileLock) { } // wait for tiling to finish
        I image = newImage(name, this);
        for (int z = 0; z< tilesZYX.length; ++z) {
            for (int y = 0; y< tilesZYX[0].length; ++y) {
                for (int x = 0; x< tilesZYX[0][0].length; ++x) {
                    Image.pasteImage(tilesZYX[z][y][x].getImage(), image, new SimpleOffset(tilesZYX[z][y][x].xMin - xMin, tilesZYX[z][y][x].yMin - yMin, tilesZYX[z][y][x].zMin - zMin));
                }
            }
        }
        this.image = image;
    }

    @Override
    public I getZPlane(int idxZ) {
        if (image != null) return image.getZPlane(idxZ);
        if (sizeZ == 0 && idxZ == 0) return getImage();
        I plane = newImage("plane"+idxZ, new SimpleImageProperties(sizeX, sizeY, 1, scaleXY, scaleZ));
        int z = idxZ/tileDimensions[2];
        for (int y = 0; y< tilesZYX[0].length; ++y) {
            for (int x = 0; x< tilesZYX[0][0].length; ++x) {
                Image.pasteImage(tilesZYX[z][y][x].getZPlane(idxZ%tileDimensions[2]), plane, new SimpleOffset(tilesZYX[z][y][x].xMin - xMin, tilesZYX[z][y][x].yMin - yMin, 0));
            }
        }
        plane.translate(xMin, yMin, zMin + idxZ);
        return plane;
    }

    @Override
    public I getImage() {
        if (image == null) DiskBackedImageMemoryGuard.beforeLoading(manager, heapMemory()); // before acquiring the lock of this image (avoids deadlocks with eviction). covers the loading of all tiles
        return getImageSync();
    }

    private synchronized I getImageSync() {
        if (image == null ) {
            DiskBackedImageMemoryGuard.enter(); // lock of this image is held: no guard for the loading of tiles
            try {
                stitchImage();
            } finally {
                DiskBackedImageMemoryGuard.exit();
            }
        } else { // case calibration / offset have been modified on this object
            if (!image.getOffset().sameOffset(this)) image.resetOffset().translate(this);
            image.setCalibration(scaleXY, scaleZ);
        }
        return image;
    }

    protected boolean hasOpenedTile() {
        if (tilesZYX == null) return false;
        return streamTiles().anyMatch(DiskBackedImage::isOpen);
    }

    @Override
    public void freeMemory(boolean storeIfModified) throws IOException {
        if (image != null) {
            synchronized (this) {
                if (image != null) {
                    if (modified && storeIfModified) {
                        if (tilesZYX == null) {
                            synchronized (tileLock) {
                                try {
                                    tilingImage = true;
                                    tilesZYX = tileImage(true);
                                } catch (Throwable e) {
                                    tilesZYX = null;
                                    if (e instanceof DiskBackedImageManager.ClearRequestedException) throw (IOException) e;
                                    if (e instanceof IOException) throw e;
                                    throw new IOException(e);
                                } finally {
                                    tilingImage = false;
                                }
                            }
                        }
                        if (tilesZYX != null) modified = false;
                    }
                    if (tilesZYX != null) updateImageType(image); // the tiles hold the raw values of the image: stitched with its current encoding parameters
                    if (tilesZYX != null || !storeIfModified) image = null;
                    if (tilesZYX != null) { // free tiles memory
                        IOException[] e = new IOException[1];
                        streamTiles().forEach(t -> {
                            try {
                                t.freeMemory(storeIfModified);
                            } catch (IOException ex) {
                                e[0] = ex;
                            }
                        });
                        if (e[0]!=null) throw e[0];
                    }
                }
            }
        }
    }

    @Override
    public boolean isOpen() {
        return image != null || hasOpenedTile();
    }

    @Override
    public long usedHeapMemory() {
        long sum = image != null ? heapMemory() : 0;
        if (tilesZYX != null) sum += streamTiles().mapToLong(DiskBackedImage::usedHeapMemory).sum();
        return sum;
    }

    @Override
    public double getPixel(int x, int y, int z) {
        if (image != null) return image.getPixel(x, y, z);
        return tilesZYX[z/tileDimensions[2]][y/tileDimensions[1]][x/tileDimensions[0]].getPixel(x%tileDimensions[0], y%tileDimensions[1], z%tileDimensions[2]);
    }

    @Override
    public double getPixelWithOffset(int x, int y, int z) {
        if (image != null) return image.getPixelWithOffset(x, y, z);
        return getPixel(x - xMin, y - yMin, z - zMin);
    }

    @Override
    public double getPixelLinInterX(int x, int y, int z, float dx) {
        if (image != null) return image.getPixelLinInterX(x, y, z, dx);
        return tilesZYX[z/tileDimensions[2]][y/tileDimensions[1]][x/tileDimensions[0]].getPixelLinInterX(x%tileDimensions[0], y%tileDimensions[1], z%tileDimensions[2], dx);
    }

    @Override
    public double getPixel(int xy, int z) {
        if (image != null) return image.getPixel(xy, z);
        int x = xy % sizeX;
        int y = xy / sizeX;
        return tilesZYX[z/tileDimensions[2]][y/tileDimensions[1]][x/tileDimensions[0]].getPixel(x%tileDimensions[0], y%tileDimensions[1], z%tileDimensions[2]);
    }

    @Override
    public void setPixel(int x, int y, int z, double value) {
        if (writable) {
            if (!modified) {
                modified = true;
            }
        } else throw new RuntimeException("Image not writable");
        if (tilingImage) synchronized (tileLock) { } // wait for tiling to finish
        if (tilesZYX != null) {
            tilesZYX[z/tileDimensions[2]][y/tileDimensions[1]][x/tileDimensions[0]].setPixel(x%tileDimensions[0], y%tileDimensions[1], z%tileDimensions[2], value);
        }
        if (image != null) image.setPixel(x, y, z, value);
    }

    @Override
    public void setPixelWithOffset(int x, int y, int z, double value) {
        setPixel(x - xMin, y - yMin, z - zMin, value);
    }

    @Override
    public void addPixel(int x, int y, int z, double value) {
        if (writable) {
            if (!modified) {
                modified = true;
            }
        } else throw new RuntimeException("Image not writable");
        if (tilingImage) synchronized (tileLock) { } // wait for tiling to finish
        if (tilesZYX != null) {
            tilesZYX[z/tileDimensions[2]][y/tileDimensions[1]][x/tileDimensions[0]].addPixel(x%tileDimensions[0], y%tileDimensions[1], z%tileDimensions[2], value);
        }
        if (image != null) image.addPixel(x, y, z, value);
    }

    @Override
    public void addPixelWithOffset(int x, int y, int z, double value) {
        addPixel(x - xMin, y - yMin, z - zMin, value);
    }

    @Override
    public void setPixel(int xy, int z, double value) {
        if (writable) {
            if (!modified) {
                modified = true;
            }
        } else throw new RuntimeException("Image not writable");
        if (tilingImage) synchronized (tileLock) { } // wait for tiling to finish
        if (tilesZYX != null) {
            int x = xy % sizeX;
            int y = xy / sizeX;
            tilesZYX[z/tileDimensions[2]][y/tileDimensions[1]][x/tileDimensions[0]].setPixel(x%tileDimensions[0], y%tileDimensions[1], z%tileDimensions[2], value);
        }
        if (image != null) image.setPixel(xy, z, value);
    }

    @Override
    public Object[] getPixelArray() {
        if (writable) modified = true;
        Object[] res = getImage().getPixelArray();
        if (tilesZYX != null) { // as image can be modified through pixel array : erase all tiles to ensure consistency
            synchronized (this) {
                if (tilesZYX != null) {
                    for (int z = 0; z < tilesZYX.length; ++z) {
                        for (int y = 0; y < tilesZYX[0].length; ++y) {
                            for (int x = 0; x < tilesZYX[0][0].length; ++x) {
                                manager.detach(tilesZYX[z][y][x], true);
                            }
                        }
                    }
                    tilesZYX = null;
                }
            }
        }
        return res;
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
        return getImage().duplicate();
    }

    @Override
    public I newImage(String name, ImageProperties properties) {
        return getImageType().newImage(name, properties);
    }

    @Override
    public DoubleStream streamPlane(int z) {
        if (image != null) return image.streamPlane(z);
        int zTile = z / tileDimensions[2];
        int localZ = z % tileDimensions[2];
        java.util.List<DoubleStream> allStreams = new ArrayList<>();
        for (int y = 0; y< tilesZYX[0].length; ++y) {
            for (int x = 0; x< tilesZYX[0][0].length; ++x) {
                allStreams.add(tilesZYX[zTile][y][x].streamPlane(localZ));
            }
        }
        return StreamConcatenation.concatDouble(allStreams);
    }

    @Override
    public DoubleStream streamPlane(int z, ImageMask mask, boolean maskHasAbsoluteOffset) {
        if (image != null) return image.streamPlane(z, mask, maskHasAbsoluteOffset);
        if (maskHasAbsoluteOffset) {
            if (!(mask instanceof ImageMask2D) && (z<0 || z>=sizeZ || z+zMin-mask.zMin()<0 || z+zMin-mask.zMin()>=mask.sizeZ())) return DoubleStream.empty();
            SimpleBoundingBox inter = BoundingBox.getIntersection2D(this, mask);
            if (inter.isEmpty()) return DoubleStream.empty();
            if (inter.sameBounds(this) && (inter.sameBounds(mask) || (mask instanceof ImageMask2D && inter.sameBounds2D(mask)))) {
                if (mask instanceof BlankMask) return this.streamPlane(z);
                else return IntStream.range(0,sizeXY).mapToDouble(i->mask.insideMask(i, z)?getPixel(i, z):Double.NaN).filter(v->!Double.isNaN(v));
            }
            else { // loop within intersection
                int sX = inter.sizeX();
                int offX = inter.xMin();
                int offY = inter.yMin();
                return IntStream.range(0,inter.getSizeXY()).mapToDouble(i->{
                    int x = i%sX+offX;
                    int y = i/sX+offY;
                    return mask.insideMaskWithOffset(x, y, z+zMin)?getPixelWithOffset(x, y, z+zMin):Double.NaN;}
                ).filter(v->!Double.isNaN(v));
            }
        }
        else { // masks is relative to image
            if (!(mask instanceof ImageMask2D) && (z<0 || z>=sizeZ || z+zMin-mask.zMin()<0 || z+zMin-mask.zMin()>=mask.sizeZ())) return DoubleStream.empty();
            SimpleBoundingBox inter = BoundingBox.getIntersection2D(new SimpleBoundingBox(this).resetOffset(), mask);
            if (inter.isEmpty()) return DoubleStream.empty();
            if (inter.sameBounds(this) && (inter.sameBounds(mask) || (mask instanceof ImageMask2D && inter.sameBounds2D(mask)))) {
                if (mask instanceof BlankMask) return this.streamPlane(z);
                else return IntStream.range(0, sizeXY).mapToDouble(i->mask.insideMask(i, z)?getPixel(i, z):Double.NaN).filter(v->!Double.isNaN(v));
            }
            else {
                int sX = inter.sizeX();
                int offX = inter.xMin();
                int offY = inter.yMin();
                return IntStream.range(0,inter.getSizeXY()).mapToDouble(i->{
                    int x = i%sX+offX;
                    int y = i/sX+offY;
                    return mask.insideMaskWithOffset(x, y, z)?getPixelWithOffset(x, y, z):Double.NaN;}
                ).filter(v->!Double.isNaN(v));
            }
        }
    }

    @Override
    public void invert() {
        if (writable) {
            if (!modified) {
                modified = true;
            }
        } else throw new RuntimeException("Image not writable");
        if (tilingImage) synchronized (tileLock) { } // wait for tiling to finish
        // the maximum of the whole image: inverting each tile with its own maximum would give a different result in each tile
        I im = image;
        double max = im != null ? im.getMinAndMax(null)[1] : streamTiles().mapToDouble(t -> t.getMinAndMax(null)[1]).max().orElse(0);
        if (im != null) invert(im, max);
        if (tilesZYX != null) {
            streamTiles().forEach(t -> {
                invert(t.getImage(), max);
                t.setModified(true);
            });
        }
        // encoding parameters may have changed (ImageFloat16Scale): the type used to stitch the tiles follows them
        if (im != null) updateImageType(im);
        else if (tilesZYX != null) updateImageType(tilesZYX[0][0][0].getImage());
    }

    private static void invert(Image image, double max) {
        if (image instanceof ImageFloat16Scale) ((ImageFloat16Scale)image).invert(max); // parameters only, no loss
        else {
            for (int z = 0; z < image.sizeZ(); ++z) {
                for (int xy = 0; xy < image.sizeXY(); ++xy) image.setPixel(xy, z, max - image.getPixel(xy, z));
            }
        }
    }

    @Override
    public boolean insideMask(int x, int y, int z) {
        if (image != null) return image.insideMask(x, y, z);
        return tilesZYX[z/tileDimensions[2]][y/tileDimensions[1]][x/tileDimensions[0]].insideMask(x%tileDimensions[0], y%tileDimensions[1], z%tileDimensions[2]);
    }

    @Override
    public boolean insideMask(int xy, int z) {
        if (image != null) return image.insideMask(xy, z);
        int x = xy % sizeX;
        int y = xy / sizeX;
        return tilesZYX[z/tileDimensions[2]][y/tileDimensions[1]][x/tileDimensions[0]].insideMask(x%tileDimensions[0], y%tileDimensions[1], z%tileDimensions[2]);
    }

    @Override
    public boolean insideMaskWithOffset(int x, int y, int z) {
        return insideMask(x - xMin, y - yMin, z - zMin);
    }

    @Override
    public int count() {
        if (image != null) return image.count();
        int count = 0;
        for (int z = 0; z< tilesZYX.length; ++z) {
            for (int y = 0; y< tilesZYX[0].length; ++y) {
                for (int x = 0; x< tilesZYX[0][0].length; ++x) {
                    count += tilesZYX[z][y][x].count();
                }
            }
        }
        return count;
    }

    @Override
    public ImageMask duplicateMask() {
        return getImage().duplicateMask();
    }

    @Override
    public I crop(BoundingBox bounds) {
        if (image != null) return image.crop(bounds);
        //bounds.trimToImage(this);
        I res = newImage(name, new SimpleImageProperties(bounds, scaleXY, scaleZ));
        res.setCalibration(this);
        res.translate(this); // bounds are relative to this image
        if (!BoundingBox.intersect(getBoundingBox().resetOffset(), bounds)) return res; // no data is copied
        pasteView(res, null, bounds);
        return res;
    }

    public void pasteView(I dest, Offset destOffset, BoundingBox view) {
        if (image != null) Image.pasteImageView(image, dest, destOffset, view);
        else {
            int minZIdx = view.zMin() / tileDimensions[2];
            int maxZIdx = view.zMax() / tileDimensions[2];
            int minYIdx = view.yMin() / tileDimensions[1];
            int maxYIdx = view.yMax() / tileDimensions[1];
            int minXIdx = view.xMin() / tileDimensions[0];
            int maxXIdx = view.xMax() / tileDimensions[0];
            for (int z = minZIdx; z <= maxZIdx; ++z) {
                for (int y = minYIdx; y <= maxYIdx; ++y) {
                    for (int x = minXIdx; x <= maxXIdx; ++x) {
                        BoundingBox inter = BoundingBox.getIntersection(tilesZYX[z][y][x], view);
                        Offset dOff = new SimpleOffset(inter).translateReverse(view);
                        if (destOffset != null) dOff.translate(destOffset);
                        Image.pasteImageView(tilesZYX[z][y][x], dest, dOff, (BoundingBox) inter.duplicate().translateReverse(tilesZYX[z][y][x]));
                    }
                }
            }
        }
    }
}
