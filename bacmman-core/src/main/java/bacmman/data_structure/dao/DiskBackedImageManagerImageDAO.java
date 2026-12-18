package bacmman.data_structure.dao;

import bacmman.image.*;
import bacmman.utils.UnaryPair;
import bacmman.utils.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

public class DiskBackedImageManagerImageDAO implements ImageDAO, DiskBackedImageManager {
    static Logger logger = LoggerFactory.getLogger(DiskBackedImageManagerImageDAO.class);
    final ImageDAO imageDAO;
    final String position;
    Thread daemon;
    double memoryFraction = DiskBackedImageManager.memoryFraction;
    long daemonTimeInterval;
    volatile boolean stopDaemon = false;
    volatile boolean clearRequested = false;
    final AtomicBoolean freeing = new AtomicBoolean(false);
    final Queue<DiskBackedImage> queue = new LinkedList<>();
    Map<UnaryPair<Integer>, DiskBackedImage> openImages = new HashMap<>();
    Map<DiskBackedImage, UnaryPair<Integer>> openImagesRev = new HashMap<>();
    final DiskBackedImageFileStore fileStore;
    final String directory;
    final Thread shutdownHook;

    public DiskBackedImageManagerImageDAO(String position, ImageDAO imageDAO, String directory) {
        this.position = position;
        this.imageDAO=imageDAO;
        this.directory=directory;
        fileStore = new DiskBackedImageFileStore(directory);
        shutdownHook = new Thread(this::close, "DiskBackedImageManagerImageDAOCleanup@" + directory);
        Runtime.getRuntime().addShutdownHook(shutdownHook); // best-effort: only reached on normal JVM exit, not on kill -9 / power loss
        DiskBackedImageMemoryGuard.register(this);
    }

    public ImageDAO getSourceImageDAO() {
        return this.imageDAO;
    }

    @Override
    public synchronized boolean startDaemon(double memoryFraction, long timeInterval) {
        if (daemon != null ) return false;
        this.memoryFraction=memoryFraction;
        Runnable run = () -> {
            while(!stopDaemon) {
                try {
                    freeMemory(memoryFraction, true);
                } catch (Throwable e) {
                    if (stopDaemon) logger.debug("Freeing memory interrupted: daemon is stopping", e); // e.g. write interrupted by stopDaemon (ClosedByInterruptException)
                    else logger.error("Error freeing memory from daemon", e);
                }
                try {
                    Thread.sleep(timeInterval);
                } catch (InterruptedException e) {
                    return;
                }
            }
        };
        daemonTimeInterval = timeInterval;
        stopDaemon = false;
        daemon = new Thread(run);
        daemon.setName("DiskBackedImageManagerImageDAODaemon@"+position);
        long used = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
        long maxUsed = (long)(Runtime.getRuntime().maxMemory() * memoryFraction);
        logger.debug("start {} memory currently used: {}Gb memory threshold: {}Gb", "DiskBackedImageManagerImageDAODaemon@"+position, Utils.format(used/(1024*1024*1024), 5), Utils.format(maxUsed/(1024*1024*1024), 5));
        daemon.setDaemon(true);
        daemon.start();
        return true;
    };

    public synchronized boolean stopDaemon() {
        if (daemon != null && !stopDaemon) {
            stopDaemon = true;
            daemon.interrupt();
            try {
                daemon.join(daemonTimeInterval * 2);  // wait for clean exit
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            daemon = null;
            return true;
        } else return false;
    }

    @Override
    public double getMemoryFraction() {
        return memoryFraction;
    }

    @Override
    public long freeLeastRecentlyUsedImage() throws IOException {
        if (clearRequested) return 0;
        int n;
        synchronized (queue) { n = queue.size(); }
        DiskBackedImageMemoryGuard.enter(); // no guard for loadings that occur during eviction
        try {
            for (int i = 0; i < n; ++i) {
                DiskBackedImage im;
                synchronized (queue) { im = queue.poll(); if (im != null) queue.add(im); } // rotate: concurrent callers free different images
                if (im == null) return 0;
                if (!im.isOpen()) continue;
                long before = im.usedHeapMemory();
                try {
                    im.freeMemory(true);
                } catch (DiskBackedImageManager.ClearRequestedException e) {
                    return 0;
                }
                long freed = before - im.usedHeapMemory();
                if (freed > 0) return freed;
            }
            return 0;
        } finally {
            DiskBackedImageMemoryGuard.exit();
        }
    }

    @Override
    public boolean isFreeingMemory() {
        return freeing.get();
    }

    protected boolean useTmpStorage(Image image) {
        return image instanceof TiledDiskBackedImage; // imageDAO instanceof BypassImageDAO ||
    }

    @Override
    public <I extends Image<I>> I openImageContent(DiskBackedImage<I> fmi) throws IOException {
        if (fmi instanceof LazyTiledImage) throw new IOException("LazyTiledImage content is loaded tile by tile from the source DAO, not through the manager");
        I res;
        UnaryPair<Integer> key = openImagesRev.get(fmi);
        if (useTmpStorage(fmi) || key == null) {
            if (!fileStore.exists(fmi)) {
                logger.error("Image {} was erased", fmi.getName());
                throw new IOException("Image was erased");
            }
            res = fmi.getImageType().newImage(fmi.getName(), fmi);
            fileStore.read(fmi, res);
        } else res = (I)imageDAO.openPreProcessedImage(key.key, key.value);
        synchronized (queue) { // put at end of queue
            queue.remove(fmi);
            queue.add(fmi);
        }
        return res;
    }

    @Override
    public <I extends Image<I>> void storeDiskBackedImage(DiskBackedImage<I> fmi) throws IOException {
        if (fmi instanceof LazyTiledImage) throw new IOException("LazyTiledImage is never stored: its content comes from the source DAO");
        UnaryPair<Integer> key = openImagesRev.get(fmi);
        if (key == null) writeToTmpStorage(fmi);
        else if (fmi.isOpen()) writePreProcessedImage(fmi, key.key, key.value);
    }

    @Override
    public <I extends Image<I>> DiskBackedImage<I> createDiskBackedImage(I image, boolean writable, boolean freeMemory) throws IOException {
        return createDiskBackedImage(image, writable, freeMemory, null);
    }

    @Override
    public DiskBackedImageManager.SharedStorage createSharedStorage() {
        return fileStore.createStorage();
    }

    @Override
    public <I extends Image<I>> DiskBackedImage<I> createDiskBackedImage(I image, boolean writable, boolean freeMemory, DiskBackedImageManager.SharedStorage storage) throws IOException {
        if (image instanceof DiskBackedImage ) {
            if (((DiskBackedImage)image).getManager().equals(this)) {
                if (freeMemory) ((DiskBackedImage)image).freeMemory(true);
                return (DiskBackedImage<I>)image;
            } else throw new IllegalArgumentException("Image is already disk-backed");
        } else if (image==null) throw new IllegalArgumentException("Null image");
        DiskBackedImage<I> res = DiskBackedImage.createDiskBackedImage(image, writable, this);
        if (storage != null) fileStore.bind(res, storage); // tiles share ONE file: each gets a slot at a fixed offset
        res.setModified(true); // so that when free memory is called, image is stored (event if no modification has been performed)
        synchronized (queue) {
            if (clearRequested) throw new IllegalStateException("Manager is being cleared");
            queue.add(res);
        }
        if (freeMemory) {
            try {
                res.freeMemory(true);
            } catch (Throwable t) {
                detach(res, false);
                throw t;
            }
        }
        return res;
    }

    @Override
    public void releaseSharedStorage(DiskBackedImageManager.SharedStorage storage) {
        fileStore.releaseStorage(storage);
    }

    @Override
    public boolean detach(DiskBackedImage image, boolean freeMemory) {
        boolean rem;
        List<DiskBackedImage<?>> tiles = image instanceof TiledDiskBackedImage ? ((TiledDiskBackedImage<?>) image).streamTiles().collect(Collectors.toList()) : null; // outside queue sync, avoids deadlock
        synchronized (queue) {
            rem = queue.remove(image);
            fileStore.releaseSlot(image); // non-tiled image: its file is deleted when its last slot is released
            UnaryPair<Integer> key = openImagesRev.remove(image);
            if (key != null) openImages.remove(key);
            if (tiles != null) {
                for (DiskBackedImage<?> t : tiles) {
                    t.detach();
                    queue.remove(t);
                    fileStore.releaseSlot(t); // shared file of the tiles: deleted when its last slot is released
                }
            }
        }
        image.detach(); // tiled image: releases the shared storage (deletes the shared file, exactly once)
        if (freeMemory) try {image.freeMemory(false);} catch (IOException ignored) { } // image not stored so no IOException should be thrown here
        return rem;
    }

    @Override
    public boolean isClearRequested() {
        return clearRequested;
    }

    @Override
    public void clear(boolean freeMemory) {
        boolean daemonWasOn = stopDaemon(); // no new daemon-originated sweep can start
        clearRequested = true;             // any in-flight tiling/writing (daemon or otherwise) aborts on its next check
        try {
            List<DiskBackedImage> copy;
            synchronized (queue) {
                copy = new ArrayList<>(queue);
                queue.clear();
            }

            if (freeMemory) {
                for (DiskBackedImage im : copy) {
                    try {
                        im.freeMemory(false);
                    } catch (IOException ignored) {
                    } // image is not stored so no IOException should be thrown here
                }
            }
            for (DiskBackedImage im : copy) {
                fileStore.releaseSlot(im);
                im.detach(); // remove reference to manager; tiled image: releases the shared storage of its tiles
            }
            fileStore.releaseAll(); // safety net: close and delete any file left (e.g. storage of a tiled image not in the queue)
            openImages.clear();
            openImagesRev.clear();

        } finally {
            clearRequested = false;
            if (daemonWasOn) startDaemon(memoryFraction, daemonTimeInterval);
        }
    }

    @Override
    public void close() {
        DiskBackedImageMemoryGuard.unregister(this);
        stopDaemon();
        clear(true);
        if (imageDAO!=null) {
            try {
                imageDAO.flush(); // best-effort: write the frames held in a write buffer of the source DAO (e.g. ZarrImageDAO)
            } catch (IOException e) {
                logger.warn("could not flush the source DAO of position {} on close: {}", position, e.getMessage());
            }
        }
        try { Runtime.getRuntime().removeShutdownHook(shutdownHook); } catch (IllegalStateException ignored) { } // already shutting down

    }

    /** write the frames held in a write buffer of the source DAO (e.g. the compressed multi-frame chunks of ZarrImageDAO) */
    @Override
    public void flush() throws IOException {
        if (imageDAO!=null) imageDAO.flush(); // the manager may be used without a source DAO (temp-storage path)
    }

    @Override
    public void freeMemory(double memoryFraction) throws IOException {
        freeMemory(memoryFraction, false);
    }
    protected void freeMemory(double memoryFraction, boolean fromDaemon) throws IOException {
        long used = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
        long maxUsed = (long)(Runtime.getRuntime().maxMemory() * memoryFraction);
        if (used <= maxUsed || !freeing.compareAndSet(false, true)) return;
        DiskBackedImageMemoryGuard.enter(); // no guard for loadings that occur during eviction
        maxUsed = (long)(Runtime.getRuntime().maxMemory() * memoryFraction * 0.9); // hysteresis
        long freed = 0;
        int loopCount = 0;
        try {
            while (used > maxUsed && !queue.isEmpty() && !(fromDaemon && stopDaemon) && !Thread.currentThread().isInterrupted() && !clearRequested && loopCount <= queue.size()) {
                DiskBackedImage im;
                synchronized (queue) { im = queue.poll(); if (im != null) queue.add(im); }
                if (im == null) break;
                if (im.isOpen()) {
                    if (Thread.currentThread().isInterrupted()) break;
                    try {
                        long before = im.usedHeapMemory();
                        im.freeMemory(true);
                        long usedHM = before - im.usedHeapMemory(); // memory freed (usedHeapMemory is 0 once the image is freed)
                        used -= usedHM;
                        freed += usedHM;
                    } catch (DiskBackedImageManager.ClearRequestedException e) {
                        break; // expected: clear() is running, stop writing and let it take over
                    }
                }
                ++loopCount; // if memory fraction is too low : avoid infinite loop
            }
        } finally {
            freeing.set(false);
            DiskBackedImageMemoryGuard.exit();
        }
        if (freed > 1024 * 1024 * 1024) {
            double total;
            synchronized (queue) {
                total = queue.stream().mapToDouble(im -> (double)im.heapMemory()/(1024 * 1024 * 1024)).sum();
            }
            logger.debug("freed : {}Gb/{}Gb used: {}% (total: {})", Utils.format((double)freed / (1024 * 1024 * 1024), 5), Utils.format(total, 5), Utils.format(Utils.getMemoryUsageProportion()*100, 5), Utils.format((double)Runtime.getRuntime().maxMemory() / (1024*1024*1024), 5));
        }
        if (!(fromDaemon && stopDaemon)) System.gc();
    }


    // image DAO
    @Override
    public void eraseAll() {
        imageDAO.eraseAll();
        clear(true);
    }

    @Override
    public void freeMemory() {
        imageDAO.freeMemory();
        clear(true);
    }


    @Override
    public String getImageExtension() {
        return imageDAO.getImageExtension();
    }

    @Override
    public boolean isEmpty() {
        return imageDAO.isEmpty();
    }

    @Override
    public Image openPreProcessedImage(int channelImageIdx, int timePoint) throws IOException {
        UnaryPair<Integer> key = getKey(channelImageIdx, timePoint);
        DiskBackedImage im = openImages.get(key);
        if (im == null) {
            DiskBackedImageMemoryGuard.beforeLoading(this, -1); // before acquiring the lock. size of the image is unknown: at least one image is freed if memory usage is above threshold
            synchronized (openImages) {
                im = openImages.get(key);
                if (im == null) {
                    int[] tileSize = imageDAO.getPartialReadTileSize(channelImageIdx);
                    if (tileSize != null) {
                        Image type = imageDAO.getPreProcessedImageType(channelImageIdx, timePoint); // null: frame not written -> fall through to the regular path (FileNotFoundException)
                        if (type != null) {
                            im = createLazyTiledImage(channelImageIdx, timePoint, tileSize, type);
                            openImages.put(key, im);
                            openImagesRev.put(im, key);
                            synchronized (queue) { // same registration as the SimpleDiskBackedImage created below
                                queue.add(im);
                            }
                            return im;
                        }
                    }
                    Image source = imageDAO.openPreProcessedImage(channelImageIdx, timePoint);
                    im = createDiskBackedImage(source, false, false);
                    im.setModified( useTmpStorage(im) ); // if !useTmpStorage -> already stored in source imageDAO
                    openImages.put(key, im);
                    openImagesRev.put(im, key);
                }
            }
        }
        return im;
    }

    /**
     * Lazy image of a pre-processed frame that the source DAO can read region by region (tile size != null):
     * the content is loaded tile by tile from bounded reads of the source DAO, never written.
     */
    protected DiskBackedImage createLazyTiledImage(int channelImageIdx, int timePoint, int[] tileSize, Image type) throws IOException {
        BlankMask props = imageDAO.getPreProcessedImageProperties(channelImageIdx);
        final int c = channelImageIdx;
        final int t = timePoint;
        String name = "preProcessed_" + position + "_c" + channelImageIdx + "_t" + timePoint;
        DiskBackedImage[] self = new DiskBackedImage[1];
        LazyTiledImage.BoundedLoader boundedLoader = bounds -> { touch(self[0]); return imageDAO.openPreProcessedImage(c, t, bounds); };
        LazyTiledImage.FullLoader fullLoader = () -> { touch(self[0]); return imageDAO.openPreProcessedImage(c, t); };
        self[0] = new LazyTiledImage(name, props, type, tileSize, boundedLoader, fullLoader, this);
        return self[0];
    }

    /** puts {@param image} at the end of the eviction queue (most recently used), if it is queued */
    protected void touch(DiskBackedImage image) {
        if (image == null) return;
        synchronized (queue) {
            if (queue.remove(image)) queue.add(image);
        }
    }

    @Override
    public Image openPreProcessedImage(int channelImageIdx, int timePoint, BoundingBox bounds) throws IOException {
        return imageDAO.openPreProcessedImage(channelImageIdx, timePoint, bounds); // subsets are not handled by manager
    }

    @Override
    public Image openPreProcessedImagePlane(int z, int channelImageIdx, int timePoint) throws IOException {
        return imageDAO.openPreProcessedImagePlane(z, channelImageIdx, timePoint); // subsets are not handled by manager
    }

    @Override
    public BlankMask getPreProcessedImageProperties(int channelImageIdx) throws IOException {
        return imageDAO.getPreProcessedImageProperties(channelImageIdx);
    }

    protected void writeToTmpStorage(DiskBackedImage fmi) throws IOException {
        if (!fmi.isOpen()) throw new RuntimeException("Cannot store a DiskBackedImage whose image is not open");
        if (fmi instanceof TiledDiskBackedImage) {
            throw new IOException("Cannot write tiled disk backed image");
        }
        fileStore.store(fmi, fmi.getImage());
    }

    @Override
    public void writePreProcessedImage(Image image, int channelImageIdx, int timePoint) throws IOException {
        if (image == null) return;
        if (useTmpStorage(image)) writeToTmpStorage((DiskBackedImage)image); // cannot be written using source imageDAO
        else imageDAO.writePreProcessedImage(image, channelImageIdx, timePoint);
        DiskBackedImage im = openImages.get(getKey(channelImageIdx, timePoint));
        if (im != null) {
            if (im instanceof LazyTiledImage) ((LazyTiledImage) im).invalidate(); // the next access re-reads the new data from the store
            im.setModified(false);
            synchronized (queue) { // put at end of queue
                queue.remove(im);
                queue.add(im);
            }
        }
    }

    @Override
    public void deletePreProcessedImage(int channelImageIdx, int timePoint) throws IOException {
        imageDAO.deletePreProcessedImage(channelImageIdx, timePoint);
        DiskBackedImage im = null;
        synchronized (openImages) {
            im = openImages.remove(getKey(channelImageIdx, timePoint));
            if (im != null) openImagesRev.remove(im);
        }
        detach(im, true);
    }

    // helper methods
    protected static UnaryPair<Integer> getKey(int channelImageIdx, int timePoint) {
        return new UnaryPair<>(channelImageIdx, timePoint);
    }

}
