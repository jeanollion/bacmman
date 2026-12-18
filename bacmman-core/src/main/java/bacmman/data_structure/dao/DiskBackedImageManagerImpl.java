package bacmman.data_structure.dao;

import bacmman.image.DiskBackedImage;
import bacmman.image.Image;
import bacmman.image.PrimitiveType;
import bacmman.image.TiledDiskBackedImage;
import bacmman.utils.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

public class DiskBackedImageManagerImpl implements DiskBackedImageManager {
    static Logger logger = LoggerFactory.getLogger(DiskBackedImageManagerImpl.class);
    final Queue<DiskBackedImage> queue = new LinkedList<>();
    final DiskBackedImageFileStore fileStore;
    Thread daemon;
    long daemonTimeInterval;
    double memoryFraction = DiskBackedImageManager.memoryFraction;
    volatile boolean stopDaemon = false;
    volatile boolean clearRequested = false;
    final AtomicBoolean freeing = new AtomicBoolean(false);
    final String directory;
    final Thread shutdownHook;

    public DiskBackedImageManagerImpl(String directory) {
        this.directory = directory;
        fileStore = new DiskBackedImageFileStore(directory);
        shutdownHook = new Thread(this::close, "DiskBackedImageManagerImplCleanup@" + directory);
        Runtime.getRuntime().addShutdownHook(shutdownHook); // best-effort: only reached on normal JVM exit, not on kill -9 / power loss
        DiskBackedImageMemoryGuard.register(this);
    }

    @Override
    public synchronized boolean startDaemon(double memoryFraction, long timeInterval) {
        if (daemon != null ) return false;
        this.memoryFraction=memoryFraction;
        Runnable run = () -> {
            while(!stopDaemon) {
                try {
                    freeMemory(memoryFraction, true);
                } catch (Throwable t) {
                    if (stopDaemon) logger.debug("Freeing memory interrupted: daemon is stopping", t); // e.g. write interrupted by stopDaemon (ClosedByInterruptException) before images are cleared
                    else logger.error("Error freeing memory", t);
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
        daemon.setName("DiskBackedImageManagerDaemon@"+directory);
        logger.debug("start {}", "DiskBackedImageManagerDaemon@"+directory);
        daemon.setDaemon(true);
        daemon.start();
        return true;
    };
    @Override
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
    public boolean isFreeingMemory() { return freeing.get(); }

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
                total = queue.stream().mapToDouble(im -> (double) im.heapMemory() / (1024 * 1024 * 1024)).sum();
            }
            logger.debug("freed : {}Gb/{}Gb used: {}% (total: {})", Utils.format((double)freed / (1024*1024*1024), 5), Utils.format(total, 5), Utils.format(Utils.getMemoryUsageProportion()*100, 5), Utils.format((double)Runtime.getRuntime().maxMemory() / (1024*1024*1024), 5));
        }
        if (!(fromDaemon && stopDaemon)) System.gc();
    }

    @Override
    public <I extends Image<I>> I openImageContent(DiskBackedImage<I> fmi) throws IOException {
        if (!fileStore.exists(fmi)) {
            logger.error("Image {} was erased", fmi.getName());
            throw new IOException("Image was erased");
        }
        I res = fmi.getImageType().newImage(fmi.getName(), fmi);
        fileStore.read(fmi, res);
        // put at end of queue
        synchronized (queue) {
            queue.remove(fmi);
            queue.add(fmi);
        }
        return res;
    }

    @Override
    public <I extends Image<I>> void storeDiskBackedImage(DiskBackedImage<I> fmi) throws IOException {
        if (!fmi.isOpen()) throw new IOException("Cannot store a DiskBackedImage whose image is not open");
        fileStore.store(fmi, fmi.getImage());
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
        res.setModified(true); // so that when free memory is called, image is stored (even if no modification has been performed)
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
    public <I extends Image<I>> DiskBackedImage<I> createDiskBackedImage(I image, boolean writable, boolean freeMemory) throws IOException {
        return createDiskBackedImage(image, writable, freeMemory, null);
    }

    public static File getDefaultTempDir() throws IOException {
        File dummyFile = File.createTempFile("tmp", ".bmimage");
        File tempDir = dummyFile.getParentFile();
        dummyFile.delete();
        return tempDir;
    }

    @Override
    public boolean detach(DiskBackedImage image, boolean freeMemory) {
        boolean rem;
        List<DiskBackedImage<?>> tiles = image instanceof TiledDiskBackedImage ? ((TiledDiskBackedImage<?>) image).streamTiles().collect(Collectors.toList()) : null; // outside queue sync block to avoid deadlock. stream is non empty only if images had already been tiled
        synchronized (queue) {
            rem = queue.remove(image);
            fileStore.releaseSlot(image); // non-tiled image: its file is deleted when its last slot is released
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
        boolean wasRunning = stopDaemon(); // no new daemon-originated sweep can start
        clearRequested = true;             // any in-flight tiling/writing (daemon or otherwise) aborts on its next check
        try {
            List<DiskBackedImage> copy;
            synchronized (queue) {
                copy = new ArrayList<>(queue);
                queue.clear();
            }
            if (freeMemory) {
                for (DiskBackedImage im : copy) {
                    try { im.freeMemory(false); } catch (IOException ignored) { }
                }
            }
            for (DiskBackedImage im : copy) {
                fileStore.releaseSlot(im);
                im.detach(); // tiled image: releases the shared storage of its tiles
            }
            fileStore.releaseAll(); // safety net: close and delete any file left (e.g. storage of a tiled image not in the queue)
        } finally {
            clearRequested = false;
            if (wasRunning) startDaemon(memoryFraction, daemonTimeInterval);
        }
    }

    @Override
    public void close() {
        DiskBackedImageMemoryGuard.unregister(this);
        stopDaemon();
        clear(true);
        try { Runtime.getRuntime().removeShutdownHook(shutdownHook); } catch (IllegalStateException ignored) { } // already shutting down
    }

}
