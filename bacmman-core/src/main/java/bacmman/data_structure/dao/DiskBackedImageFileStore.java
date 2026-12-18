package bacmman.data_structure.dao;

import bacmman.image.DiskBackedImage;
import bacmman.image.Image;
import bacmman.image.PrimitiveType;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.MappedByteBuffer;
import java.nio.ShortBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Storage of {@link DiskBackedImage}s in temp files, shared by the two {@link DiskBackedImageManager} implementations.
 * <p>
 * Each image is mapped to a slot (a {@link SharedFile} + a fixed byte offset). The tiles of a
 * {@link bacmman.image.TiledDiskBackedImage} share ONE file: the tiled image creates a single {@link SharedStorage}
 * (see {@link DiskBackedImageManager#createSharedStorage()}) and passes it to the creation of every tile
 * ({@link DiskBackedImageManager#createDiskBackedImage(Image, boolean, boolean, DiskBackedImageManager.SharedStorage)}).
 * Any other image implicitly gets its own file (slot at offset 0, same code path), but with a channel opened and
 * closed per IO so that the number of open file handles stays equal to the number of tiled images stored.
 * <p>
 * A slot offset is allocated on the first store of an image (append allocator) and reused for every later store
 * (modified images are rewritten in place). Reads / writes memory-map exactly the slot region
 * ({@link FileChannel#map}) with a typed view and bulk get/put per row, then unmap the buffer immediately
 * ({@link #unmapBuffer}: best effort, mappings are released by the GC if no explicit unmap is available) so that
 * the mapping never outlives the IO (a mapped file cannot be deleted on Windows until it is unmapped).
 * <p>
 * Each file also has a read/write lock: tile IO takes the read lock for the whole IO, close/delete takes the
 * write lock, so closing the channel and deleting the file (detach of the last slot, manager clear) waits for
 * in-flight IO instead of pulling the file out from under it. Distinct slots are disjoint regions, so concurrent
 * IO on different tiles of the same file is safe.
 */
public class DiskBackedImageFileStore {
    /**
     * One temp file: the {@link File}, a lazily opened {@link FileChannel} (tiled images only: kept open until the
     * file is released; other images open and close the channel per IO), an append allocator and the set of live slots.
     */
    class SharedFile implements DiskBackedImageManager.SharedStorage {
        final File file;
        final boolean persistentChannel; // true for the storage of a tiled image: channel kept open between IOs
        long nextOffset; // append allocator: next free offset (guarded by this)
        int liveSlots;   // number of images currently holding a slot in this file (guarded by this)
        boolean deleted; // file closed and deleted (guarded by this)
        FileChannel channel; // lazily opened, persistentChannel only (guarded by this)
        final List<DiskBackedImage> slotImages = new ArrayList<>(); // images holding a slot in this file (guarded by this)
        /** IO takes the read lock for the whole read/write; closeAndDelete takes the write lock: close/delete waits for in-flight IO */
        final ReentrantReadWriteLock ioLock = new ReentrantReadWriteLock();

        SharedFile(File file, boolean persistentChannel) {
            this.file = file;
            this.persistentChannel = persistentChannel;
        }

        synchronized long allocate(long size) {
            if (deleted) throw new IllegalStateException("Shared file already deleted: " + file);
            long offset = nextOffset;
            nextOffset += size;
            return offset;
        }

        synchronized FileChannel openChannel() throws IOException {
            if (deleted) throw new IOException("Shared file deleted: " + file);
            if (channel == null) channel = FileChannel.open(file.toPath(), java.nio.file.StandardOpenOption.READ, java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.CREATE);
            return channel;
        }

        /**
         * Ensures the file is large enough to map {@code needed} bytes at the slot offset before a READ_WRITE mapping
         * (never called with a smaller value than the current length: concurrent first stores of different tiles only
         * grow the file, they cannot shrink or corrupt each other; guarded by this)
         */
        synchronized void ensureLength(long needed) throws IOException {
            if (deleted) throw new IOException("Shared file deleted: " + file);
            if (file.length() >= needed) return;
            try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
                raf.setLength(needed); // grow only (never called with a smaller value): extends the file before the READ_WRITE mapping
            }
            if (file.length() < needed) throw new IOException("Cannot grow shared file " + file + " to " + needed + " bytes");
        }

        synchronized void addSlot(DiskBackedImage image) {
            ++liveSlots;
            slotImages.add(image);
        }

        /** releases the slot of an image: when no live slot is left, the file is closed and deleted (exactly once) */
        void releaseSlot(DiskBackedImage image) {
            boolean close;
            synchronized (this) {
                if (!slotImages.remove(image)) return;
                close = --liveSlots == 0;
            }
            if (close) closeAndDelete();
        }

        /** releases every slot of this file and deletes it (exactly once): owner detached / manager cleared or closed */
        void releaseAll() {
            synchronized (this) {
                slotImages.clear();
                liveSlots = 0;
            }
            closeAndDelete();
        }

        /** waits for in-flight IO (read lock), then closes the channel and deletes the file (exactly once) */
        private void closeAndDelete() {
            ioLock.writeLock().lock();
            try {
                synchronized (this) {
                    if (deleted) return;
                    deleted = true;
                    try {
                        if (channel != null) channel.close();
                    } catch (IOException ignored) { }
                    channel = null;
                }
                allFiles.remove(this);
                file.delete();
            } finally {
                ioLock.writeLock().unlock();
            }
        }

        void read(long offset, Image image) throws IOException {
            ioLock.readLock().lock();
            try {
                if (persistentChannel) DiskBackedImageFileStore.read(openChannel(), offset, image, this);
                else try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
                    DiskBackedImageFileStore.read(raf.getChannel(), offset, image, this);
                }
            } finally {
                ioLock.readLock().unlock();
            }
        }

        void write(long offset, Image image) throws IOException {
            ioLock.readLock().lock();
            try {
                ensureLength(offset + DiskBackedImageFileStore.byteSize(image)); // the file must be large enough before mapping READ_WRITE
                if (persistentChannel) DiskBackedImageFileStore.write(openChannel(), offset, image, this);
                else try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
                    DiskBackedImageFileStore.write(raf.getChannel(), offset, image, this);
                }
            } finally {
                ioLock.readLock().unlock();
            }
        }
    }

    static class Slot {
        final SharedFile file;
        final long offset;
        final long size;

        Slot(SharedFile file, long offset, long size) {
            this.file = file;
            this.offset = offset;
            this.size = size;
        }
    }

    final String directory;
    final Map<DiskBackedImage, Slot> slots = new ConcurrentHashMap<>();
    final Map<DiskBackedImage, SharedFile> boundStorages = new ConcurrentHashMap<>(); // tiled image -> the shared file created for its tiles
    final Set<SharedFile> allFiles = Collections.newSetFromMap(new ConcurrentHashMap<>()); // every file ever created, until deleted (for releaseAll)

    public DiskBackedImageFileStore(String directory) {
        this.directory = directory;
    }

    /** creates the shared storage of a group of images (one file): to be passed to the creation of every image of the group */
    public DiskBackedImageManager.SharedStorage createStorage() {
        SharedFile sf = newFile(true);
        allFiles.add(sf);
        return sf;
    }

    /** binds an image (tile) to the shared storage it must be stored in */
    public void bind(DiskBackedImage image, DiskBackedImageManager.SharedStorage storage) {
        if (storage instanceof SharedFile) boundStorages.put(image, (SharedFile) storage);
    }

    public boolean exists(DiskBackedImage image) {
        return slots.containsKey(image);
    }

    /** stores the content of an image at its slot offset (allocated on first store, reused afterwards: in-place rewrite) */
    public void store(DiskBackedImage image, Image content) throws IOException {
        long size = byteSize(content);
        if (size > Integer.MAX_VALUE)
            throw new IOException("Image " + image.getName() + " is too large to be stored in a single mapped region: "
                    + size + " bytes (max " + Integer.MAX_VALUE + ")");
        Slot slot = slots.get(image);
        if (slot == null) {
            SharedFile sf = boundStorages.get(image);
            if (sf == null) sf = newFile(false); // implicit file: one per non-tiled image, channel opened per IO
            Slot newSlot = new Slot(sf, sf.allocate(size), size);
            slot = slots.putIfAbsent(image, newSlot);
            if (slot == null) { // first store of this image: the offset is allocated and reused by later stores
                slot = newSlot;
                sf.addSlot(image);
            }
        } else if (slot.size != size) {
            throw new IOException("Size of image " + image.getName() + " changed between stores: " + slot.size + " -> " + size);
        }
        slot.file.write(slot.offset, content);
    }

    /** reads the content of an image from its slot offset */
    public void read(DiskBackedImage image, Image res) throws IOException {
        Slot slot = slots.get(image);
        if (slot == null) throw new IOException("Image was erased");
        slot.file.read(slot.offset, res);
    }

    /** releases the slot of an image (e.g. when it is detached): the file is deleted when its last slot is released */
    public void releaseSlot(DiskBackedImage image) {
        boundStorages.remove(image); // also for an image bound to a storage but never stored (no slot yet)
        Slot slot = slots.remove(image);
        if (slot != null) slot.file.releaseSlot(image);
    }

    /** releases a shared storage: releases the slots bound to it and deletes its file (exactly once) */
    public void releaseStorage(DiskBackedImageManager.SharedStorage storage) {
        if (!(storage instanceof SharedFile)) return;
        SharedFile sf = (SharedFile) storage;
        boundStorages.entrySet().removeIf(e -> e.getValue() == sf);
        List<DiskBackedImage> toRelease = new ArrayList<>();
        for (Map.Entry<DiskBackedImage, Slot> e : slots.entrySet()) {
            if (e.getValue().file == sf) toRelease.add(e.getKey());
        }
        for (DiskBackedImage image : toRelease) releaseSlot(image);
        sf.releaseAll();
    }

    /** closes and deletes every file of this store (manager cleared or closed): exactly once per file */
    public void releaseAll() {
        for (SharedFile sf : allFiles) sf.releaseAll();
        allFiles.clear();
        slots.clear();
        boundStorages.clear();
    }

    private SharedFile newFile(boolean persistentChannel) {
        return new SharedFile(new File(directory, java.util.UUID.randomUUID() + ".bmimage"), persistentChannel);
    }

    // ---- memory-mapped read / write of the raw primitive arrays (same byte order on both sides: native order) ----

    static void read(FileChannel fc, long offset, Image image, SharedFile sf) throws IOException {
        try {
            if (image instanceof PrimitiveType.ByteType) {
                read(fc, offset, ((PrimitiveType.ByteType) image).getPixelArray());
            } else if (image instanceof PrimitiveType.ShortType) {
                read(fc, offset, ((PrimitiveType.ShortType) image).getPixelArray());
            } else if (image instanceof PrimitiveType.FloatType) {
                read(fc, offset, ((PrimitiveType.FloatType) image).getPixelArray());
            } else if (image instanceof PrimitiveType.IntType) {
                read(fc, offset, ((PrimitiveType.IntType) image).getPixelArray());
            } else if (image instanceof PrimitiveType.DoubleType) {
                read(fc, offset, ((PrimitiveType.DoubleType) image).getPixelArray());
            } else {
                throw new IllegalArgumentException("Type not supported: " + image.getClass());
            }
        } catch (Throwable e) {
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException("Error reading image from disk: " + sf.file + " at offset " + offset, e);
        }
    }

    static void write(FileChannel fc, long offset, Image image, SharedFile sf) throws IOException {
        try {
            if (image instanceof PrimitiveType.ByteType) {
                write(fc, offset, ((PrimitiveType.ByteType) image).getPixelArray());
            } else if (image instanceof PrimitiveType.ShortType) {
                write(fc, offset, ((PrimitiveType.ShortType) image).getPixelArray());
            } else if (image instanceof PrimitiveType.FloatType) {
                write(fc, offset, ((PrimitiveType.FloatType) image).getPixelArray());
            } else if (image instanceof PrimitiveType.IntType) {
                write(fc, offset, ((PrimitiveType.IntType) image).getPixelArray());
            } else if (image instanceof PrimitiveType.DoubleType) {
                write(fc, offset, ((PrimitiveType.DoubleType) image).getPixelArray());
            } else {
                throw new IllegalArgumentException("Type not supported: " + image.getClass());
            }
        } catch (Throwable e) {
            if (e instanceof IOException) throw e;
            String msg = "Error writing image to disk: " + sf.file + " at offset " + offset;
            try {
                long need = (long) image.byteCount() * image.sizeXYZ();
                long usable = Files.getFileStore(sf.file.getAbsoluteFile().getParentFile().toPath()).getUsableSpace();
                if (usable < need + (64L << 20))
                    msg += " (likely disk full: need ~" + (need >> 20) + "MB, usable ~" + (usable >> 20) + "MB)";
            } catch (IOException ignored) { }
            throw new IOException(msg, e);
        }
    }

    /** number of bytes the raw values of an image occupy on disk (fixed for a given tile: dimensions and class do not change) */
    static long byteSize(Image image) {
        if (image instanceof PrimitiveType.ByteType) return size(((PrimitiveType.ByteType) image).getPixelArray());
        else if (image instanceof PrimitiveType.ShortType) return 2L * size(((PrimitiveType.ShortType) image).getPixelArray());
        else if (image instanceof PrimitiveType.IntType) return 4L * size(((PrimitiveType.IntType) image).getPixelArray());
        else if (image instanceof PrimitiveType.FloatType) return 4L * size(((PrimitiveType.FloatType) image).getPixelArray());
        else if (image instanceof PrimitiveType.DoubleType) return 8L * size(((PrimitiveType.DoubleType) image).getPixelArray());
        else throw new IllegalArgumentException("Type not supported: " + image.getClass());
    }

    private static long size(Object[] array) {
        return array.length == 0 ? 0 : (long) array.length * java.lang.reflect.Array.getLength(array[0]);
    }

    private static MappedByteBuffer map(FileChannel fc, FileChannel.MapMode mode, long offset, long size) throws IOException {
        if (size > Integer.MAX_VALUE) // a MappedByteBuffer cannot be larger than an int capacity (~2 GB)
            throw new IOException("Mapped region too large: " + size + " bytes (max " + Integer.MAX_VALUE + ")");
        return fc.map(mode, offset, size);
    }

    private static void read(FileChannel fc, long offset, byte[][] array) throws IOException {
        if (array.length == 0 || array[0].length == 0) return;
        long totalSize = (long) array.length * array[0].length;
        MappedByteBuffer buf = map(fc, FileChannel.MapMode.READ_ONLY, offset, totalSize);
        buf.order(ByteOrder.nativeOrder());
        for (byte[] row : array) buf.get(row); // bulk-read via native copy
        unmapBuffer(buf);
    }

    private static void read(FileChannel fc, long offset, short[][] array) throws IOException {
        if (array.length == 0 || array[0].length == 0) return;
        long totalSize = 2L * array.length * array[0].length;
        MappedByteBuffer buf = map(fc, FileChannel.MapMode.READ_ONLY, offset, totalSize);
        buf.order(ByteOrder.nativeOrder());
        ShortBuffer db = buf.asShortBuffer(); // bulk-read via native copy
        for (short[] row : array) db.get(row);
        unmapBuffer(buf);
    }

    private static void read(FileChannel fc, long offset, int[][] array) throws IOException {
        if (array.length == 0 || array[0].length == 0) return;
        long totalSize = 4L * array.length * array[0].length;
        MappedByteBuffer buf = map(fc, FileChannel.MapMode.READ_ONLY, offset, totalSize);
        buf.order(ByteOrder.nativeOrder());
        IntBuffer db = buf.asIntBuffer(); // bulk-read via native copy
        for (int[] row : array) db.get(row);
        unmapBuffer(buf);
    }

    private static void read(FileChannel fc, long offset, float[][] array) throws IOException {
        if (array.length == 0 || array[0].length == 0) return;
        long totalSize = 4L * array.length * array[0].length;
        MappedByteBuffer buf = map(fc, FileChannel.MapMode.READ_ONLY, offset, totalSize);
        buf.order(ByteOrder.nativeOrder());
        FloatBuffer db = buf.asFloatBuffer(); // bulk-read via native copy
        for (float[] row : array) db.get(row);
        unmapBuffer(buf);
    }

    private static void read(FileChannel fc, long offset, double[][] array) throws IOException {
        if (array.length == 0 || array[0].length == 0) return;
        long totalSize = 8L * array.length * array[0].length;
        MappedByteBuffer buf = map(fc, FileChannel.MapMode.READ_ONLY, offset, totalSize);
        buf.order(ByteOrder.nativeOrder());
        DoubleBuffer db = buf.asDoubleBuffer(); // bulk-read via native copy
        for (double[] row : array) db.get(row);
        unmapBuffer(buf);
    }

    private static void write(FileChannel fc, long offset, byte[][] array) throws IOException {
        if (array.length == 0 || array[0].length == 0) return;
        long totalSize = (long) array.length * array[0].length; // avoid int overflow
        MappedByteBuffer buf = map(fc, FileChannel.MapMode.READ_WRITE, offset, totalSize);
        buf.order(ByteOrder.nativeOrder());
        for (byte[] row : array) buf.put(row);
        unmapBuffer(buf);
    }

    private static void write(FileChannel fc, long offset, short[][] array) throws IOException {
        if (array.length == 0 || array[0].length == 0) return;
        long totalSize = 2L * array.length * array[0].length; // 2 bytes per short
        MappedByteBuffer buf = map(fc, FileChannel.MapMode.READ_WRITE, offset, totalSize);
        buf.order(ByteOrder.nativeOrder());
        ShortBuffer sb = buf.asShortBuffer(); // view avoids repeated byte-packing overhead
        for (short[] row : array) sb.put(row);
        unmapBuffer(buf);
    }

    private static void write(FileChannel fc, long offset, int[][] array) throws IOException {
        if (array.length == 0 || array[0].length == 0) return;
        long totalSize = 4L * array.length * array[0].length; // 4 bytes per int
        MappedByteBuffer buf = map(fc, FileChannel.MapMode.READ_WRITE, offset, totalSize);
        buf.order(ByteOrder.nativeOrder());
        IntBuffer sb = buf.asIntBuffer(); // view avoids repeated byte-packing overhead
        for (int[] row : array) sb.put(row);
        unmapBuffer(buf);
    }

    private static void write(FileChannel fc, long offset, float[][] array) throws IOException {
        if (array.length == 0 || array[0].length == 0) return;
        long totalSize = 4L * array.length * array[0].length; // 4 bytes per float
        MappedByteBuffer buf = map(fc, FileChannel.MapMode.READ_WRITE, offset, totalSize);
        buf.order(ByteOrder.nativeOrder());
        FloatBuffer sb = buf.asFloatBuffer(); // view avoids repeated byte-packing overhead
        for (float[] row : array) sb.put(row);
        unmapBuffer(buf);
    }

    private static void write(FileChannel fc, long offset, double[][] array) throws IOException {
        if (array.length == 0 || array[0].length == 0) return;
        long totalSize = 8L * array.length * array[0].length; // 8 bytes per double
        MappedByteBuffer buf = map(fc, FileChannel.MapMode.READ_WRITE, offset, totalSize);
        buf.order(ByteOrder.nativeOrder());
        DoubleBuffer sb = buf.asDoubleBuffer(); // view avoids repeated byte-packing overhead
        for (double[] row : array) sb.put(row);
        unmapBuffer(buf);
    }

    private interface Unmapper { void unmap(MappedByteBuffer b) throws Throwable; }

    /** null => no explicit unmap available, mappings are released by the GC. */
    private static final Unmapper UNMAPPER = findUnmapper();

    private static Unmapper findUnmapper() {
        List<Unmapper> candidates = new ArrayList<>();

        // Java 9+: Unsafe.invokeCleaner (jdk.unsupported)
        try {
            Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
            Field f = unsafeClass.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            Object unsafe = f.get(null);
            Method invokeCleaner = unsafeClass.getMethod("invokeCleaner", ByteBuffer.class);
            candidates.add(b -> invokeCleaner.invoke(unsafe, b));
        } catch (Throwable ignored) { }

        // Java 8: DirectBuffer.cleaner().clean()
        try {
            Class<?> directBuffer = Class.forName("sun.nio.ch.DirectBuffer");
            Method cleaner = directBuffer.getMethod("cleaner");
            Method clean = cleaner.getReturnType().getMethod("clean");
            candidates.add(b -> {
                Object c = cleaner.invoke(b);
                if (c != null) clean.invoke(c);
            });
        } catch (Throwable ignored) { }

        for (Unmapper u : candidates) if (works(u)) return u;
        return null;
    }

    /** Probe: map a tiny temp file and try to unmap it, so an inaccessible strategy is rejected at startup. */
    private static boolean works(Unmapper u) {
        Path p = null;
        try {
            p = Files.createTempFile("unmap", ".probe");
            try (FileChannel fc = FileChannel.open(p, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                MappedByteBuffer b = fc.map(FileChannel.MapMode.READ_WRITE, 0, 8);
                u.unmap(b);
            }
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            if (p != null) try { Files.deleteIfExists(p); } catch (IOException ignored) { }
        }
    }

    private static void unmapBuffer(MappedByteBuffer buf) {
        if (buf == null || UNMAPPER == null) return;
        try {
            UNMAPPER.unmap(buf);
        } catch (Throwable ignored) {
            // best effort: the GC will release the mapping eventually
        }
    }
}