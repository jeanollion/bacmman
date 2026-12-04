package bacmman.data_structure;

import bacmman.data_structure.dao.DiskBackedImageManager;
import bacmman.data_structure.dao.DiskBackedImageManagerImageDAO;
import bacmman.data_structure.dao.DiskBackedImageManagerImpl;
import bacmman.data_structure.dao.ImageDAO;
import bacmman.ui.PropertyUtils;
import bacmman.utils.HashMapGetCreate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Closeable;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Predicate;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.Map;
import java.util.stream.Stream;

public class DiskBackedImageManagerProvider {
    static final Logger logger = LoggerFactory.getLogger(DiskBackedImageManagerProvider.class);
    /**
     * Cleanup of temporary files (write lock) and creation of temporary directories (read lock) are mutually exclusive, so that a cleanup running in background never removes files or directories being created
     */
    static final ReentrantReadWriteLock CLEANUP_LOCK = new ReentrantReadWriteLock();

    /**
     * Runs {@param cleanup} in a background thread, so that a slow file system (e.g. network drive) does not block the caller.
     * Until it ends, creation of temporary directories (see {@link #getTempDirectory(Path, boolean)}, {@link #createOwnedDirectory(Path, String)}) waits.
     * Returns once the cleanup holds the lock.
     */
    public static void runCleanupInBackground(String name, Runnable cleanup) {
        CountDownLatch locked = new CountDownLatch(1);
        Thread t = new Thread(() -> {
            CLEANUP_LOCK.writeLock().lock();
            locked.countDown();
            long t0 = System.currentTimeMillis();
            try {
                cleanup.run();
            } catch (Throwable e) {
                logger.error("Error during cleanup: {}", name, e);
            } finally {
                CLEANUP_LOCK.writeLock().unlock();
                logger.debug("cleanup: {} done in {}ms", name, System.currentTimeMillis() - t0);
            }
        }, "cleanup: " + name);
        t.setDaemon(true);
        t.start();
        try {
            locked.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static void lockForCreation() {
        if (CLEANUP_LOCK.isWriteLocked() && !CLEANUP_LOCK.isWriteLockedByCurrentThread()) logger.debug("waiting for cleanup of temporary files to end...");
        CLEANUP_LOCK.readLock().lock();
    }

    static void unlockForCreation() {
        CLEANUP_LOCK.readLock().unlock();
    }

    final Map<String, DiskBackedImageManager> managers = new HashMapGetCreate.HashMapGetCreateRedirected<>(DiskBackedImageManagerImpl::new);

    public synchronized boolean waitFreeMemory() {
        for (DiskBackedImageManager manager : managers.values()) {
            while(manager.isFreeingMemory()) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    return false;
                }
            }
        }
        return true;
    }
    public synchronized void addManager(String directory, DiskBackedImageManager manager) {
        managers.put(directory, manager);
    }
    public synchronized DiskBackedImageManager removeManager(String directory) {
        return managers.remove(directory);
    }
    /**
     * @return true if {@param manager} is currently registered (i.e. it has not been closed by {@link #clear()})
     */
    public synchronized boolean isRegistered(DiskBackedImageManager manager) {
        return managers.containsValue(manager);
    }
    public synchronized DiskBackedImageManager getManager(String directory) {
        DiskBackedImageManager manager = managers.get(directory);
        manager.startDaemon(DiskBackedImageManager.memoryFraction, DiskBackedImageManager.timeInterval);
        return manager;
    }

    /**
     * @param position name of the position
     * @param tmpDir temporary directory of the position: it identifies the manager, so that positions of different datasets with the same name (e.g. a dataset opened for parameter optimization while another one is opened in the GUI) do not share (and close) each other's manager
     */
    public DiskBackedImageManagerImageDAO getImageDAOManager(String position, ImageDAO imageDAO, String tmpDir, boolean replaceIfExisting) {
        String key = imageDAOKey(position, tmpDir);
        DiskBackedImageManager manager = managers.containsKey(key) ? managers.get(key) : null;
        if (manager == null || replaceIfExisting) {
            synchronized (managers) {
                manager = managers.containsKey(key) ? managers.get(key) : null;
                if (manager == null || replaceIfExisting) {
                    if (manager!=null) manager.close();
                    manager = new DiskBackedImageManagerImageDAO(position, imageDAO, tmpDir);
                    managers.put(key, manager);
                    manager.startDaemon(DiskBackedImageManager.memoryFraction, DiskBackedImageManager.timeInterval);
                }
            }
        }
        if (!(manager instanceof DiskBackedImageManagerImageDAO)) throw new RuntimeException("Image manager at position "+position+" is not a DiskBackedImageManagerImageDAO");
        return (DiskBackedImageManagerImageDAO)manager;
    }

    static String imageDAOKey(String position, String tmpDir) {
        return "ImageDAO:" + (tmpDir == null ? position : Paths.get(tmpDir).toAbsolutePath().normalize() + "#" + position);
    }

    public synchronized DiskBackedImageManager getManager(SegmentedObject segmentedObject) {
        String tmp = getTempDirectory(Paths.get(segmentedObject.getExperiment().getOutputImageDirectory()), true);
        return getManager(tmp);
    }

    public synchronized void clear() {
        for (DiskBackedImageManager m : managers.values()) m.close();
        managers.clear();
    }

    public synchronized void freeMemory() throws IOException {
        for (DiskBackedImageManager m : managers.values()) {
            m.freeMemory(0.1);
        }
    }

    /** system property: directory of temporary files, instead of a "tmp" folder inside the dataset (e.g. datasets opened read-only by benchmarks). Has priority over {@link PropertyUtils#LOCAL_TEMP_DIRECTORY} */
    public static final String TMP_DIR_PROPERTY = "bacmman.tmpDir";

    /**
     * @return the local directory for temporary files: system property {@link #TMP_DIR_PROPERTY} if set, else the directory set by the user (see {@link PropertyUtils#LOCAL_TEMP_DIRECTORY}), or null if none is set
     */
    public static Path getLocalTempRoot() {
        String sys = System.getProperty(TMP_DIR_PROPERTY);
        if (sys != null && !sys.trim().isEmpty()) return Paths.get(sys.trim());
        String dir = PropertyUtils.get(PropertyUtils.LOCAL_TEMP_DIRECTORY);
        if (dir == null || dir.trim().isEmpty()) return null;
        return Paths.get(dir.trim());
    }

    /**
     * Directory in which temporary files related to {@param dir} are stored: {@param dir} itself, or if a local directory for temporary files is set (see {@link #getLocalTempRoot()}), a sub-directory of it specific to {@param dir}.
     * The name of the sub-directory is built from the last elements of {@param dir} and a hash of its absolute path, so that different datasets (or positions) never share a directory
     */
    public static Path getTempParent(Path dir) {
        Path root = getLocalTempRoot();
        if (root == null) return dir;
        Path abs = dir.toAbsolutePath().normalize();
        int n = abs.getNameCount();
        String name = n == 0 ? "root" : (n>=2 ? abs.getName(n-2) + "_" : "") + abs.getName(n-1);
        name = name.replaceAll("[^A-Za-z0-9._-]", "_");
        String hash = String.format("%08x", abs.toString().hashCode());
        return root.resolve(name + "_" + hash);
    }

    /**
     * @return directory of the temporary images of pre-processing of position {@param position} (see {@link bacmman.data_structure.dao.DiskBackedTempImageDAO})
     */
    public static String getPreProcessingTempDirectory(Path outputImageDir, String position, boolean createIfNotExisting) {
        if (!createIfNotExisting) return getPreProcessingTempDirectoryImpl(outputImageDir, position, false);
        lockForCreation();
        try {
            return getPreProcessingTempDirectoryImpl(outputImageDir, position, true);
        } finally {
            unlockForCreation();
        }
    }

    private static String getPreProcessingTempDirectoryImpl(Path outputImageDir, String position, boolean createIfNotExisting) {
        String tmp = getTempDirectory(outputImageDir, createIfNotExisting);
        if (tmp == null) return null;
        Path dir = Paths.get(tmp, "preprocessing_" + position);
        if (!Files.exists(dir)) {
            if (!createIfNotExisting) return null;
            try {
                Files.createDirectories(dir);
            } catch (IOException e) {
                throw new RuntimeException("Error creating temp directory for pre-processing", e);
            }
        }
        return dir.toString();
    }

    /**
     * Deletes leftover files of disk-backed images (e.g. after a crash) in all temporary directories of a dataset
     * @param outputImageDir output image directory of the dataset
     * @param positions positions of the dataset
     */
    public static void clearTempFiles(Path outputImageDir, Iterable<String> positions) {
        if (outputImageDir == null) return;
        CLEANUP_LOCK.writeLock().lock();
        try {
            clearTempFilesImpl(outputImageDir, positions);
        } finally {
            CLEANUP_LOCK.writeLock().unlock();
        }
    }

    private static void clearTempFilesImpl(Path outputImageDir, Iterable<String> positions) {
        DiskBackedImageManager.clearDiskBackedImageFiles(getTempDirectory(outputImageDir, false));
        for (String p : positions) {
            DiskBackedImageManager.clearDiskBackedImageFiles(getTempDirectory(outputImageDir.resolve(p), false));
            DiskBackedImageManager.clearDiskBackedImageFiles(getPreProcessingTempDirectory(outputImageDir, p, false));
        }
        removeEmptyTempDirectories(outputImageDir, positions);
    }

    static final String OWNER_LOCK_FILE = ".bacmman_owner.lock";
    static final Set<Path> OWNED_DIRS = Collections.synchronizedSet(new HashSet<>());

    /**
     * Directory in use by this process: a lock is held on a file inside the directory until {@link #close()}, so that {@link #deleteUnusedDirectories(Path, Predicate, Predicate)} never removes it, even when called from another process.
     * The lock is released by the system if the process ends without closing.
     */
    public static class OwnedDirectory implements Closeable {
        public final Path dir;
        final FileChannel channel;
        final FileLock lock;
        OwnedDirectory(Path dir) throws IOException {
            this.dir = dir.toAbsolutePath().normalize();
            OWNED_DIRS.add(this.dir);
            Files.createDirectories(this.dir);
            FileChannel ch = null;
            FileLock l = null;
            try {
                ch = FileChannel.open(this.dir.resolve(OWNER_LOCK_FILE), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                l = ch.tryLock();
            } catch (IOException | UnsupportedOperationException e) { // e.g. file system without lock support: the directory is then only protected by its age (see deleteUnusedDirectories)
                logger.debug("Could not lock directory: {}", this.dir, e);
                if (ch != null) try {ch.close();} catch (IOException ignored) {}
                ch = null;
                try {Files.deleteIfExists(this.dir.resolve(OWNER_LOCK_FILE));} catch (IOException ignored) {}
            }
            this.channel = ch;
            this.lock = l;
        }
        @Override
        public void close() {
            if (lock != null) try {lock.release();} catch (IOException ignored) {}
            if (channel != null) {
                try {channel.close();} catch (IOException ignored) {}
                try {Files.deleteIfExists(dir.resolve(OWNER_LOCK_FILE));} catch (IOException ignored) {}
            }
            OWNED_DIRS.remove(dir);
        }
    }

    /**
     * Creates a uniquely named directory in {@param parent}, in use by this process until the returned object is closed
     * @param prefix prefix of the directory name, allowing to identify directories created by a given component (see {@link #deleteUnusedDirectories(Path, Predicate, Predicate)})
     */
    public static OwnedDirectory createOwnedDirectory(Path parent, String prefix) throws IOException {
        lockForCreation();
        try {
            return new OwnedDirectory(parent.resolve(prefix + bacmman.data_structure.dao.UUID.get().toHexString()));
        } finally {
            unlockForCreation();
        }
    }

    /**
     * Removes leftover directories (e.g. after a crash) among the sub-directories of {@param parent}. Directories in use by a running process (see {@link OwnedDirectory}) are never removed.
     * @param candidate sub-directories to consider (e.g. selection by name prefix)
     * @param isLeftoverIfNoLock decides for directories without lock file (e.g. lock not supported by the file system, or created by a previous version): removed only if it returns true
     */
    public static void deleteUnusedDirectories(Path parent, Predicate<Path> candidate, Predicate<Path> isLeftoverIfNoLock) {
        if (parent == null) return;
        CLEANUP_LOCK.writeLock().lock();
        try {
            deleteUnusedDirectoriesImpl(parent, candidate, isLeftoverIfNoLock);
        } finally {
            CLEANUP_LOCK.writeLock().unlock();
        }
    }

    private static void deleteUnusedDirectoriesImpl(Path parent, Predicate<Path> candidate, Predicate<Path> isLeftoverIfNoLock) {
        if (!Files.isDirectory(parent)) return;
        try (Stream<Path> s = Files.list(parent)) {
            s.filter(Files::isDirectory).filter(candidate).forEach(dir -> {
                if (OWNED_DIRS.contains(dir.toAbsolutePath().normalize())) return; // in use by this process
                if (Files.exists(dir.resolve(OWNER_LOCK_FILE))) {
                    if (isLocked(dir)) return;
                } else if (!isLeftoverIfNoLock.test(dir)) return;
                logger.debug("removing leftover directory: {}", dir);
                deleteRecursively(dir);
            });
        } catch (IOException | SecurityException e) {
            logger.debug("Error removing leftover directories in: {}", parent, e);
        }
    }

    private static boolean isLocked(Path dir) { // directories locked by this process must be excluded beforehand: closing a channel may release all locks held by the process on the file
        try (FileChannel ch = FileChannel.open(dir.resolve(OWNER_LOCK_FILE), StandardOpenOption.WRITE)) {
            FileLock l = ch.tryLock();
            if (l == null) return true; // locked by another process
            l.release();
            return false;
        } catch (OverlappingFileLockException e) { // locked by this process
            return true;
        } catch (IOException | UnsupportedOperationException e) {
            return true; // cannot check: keep
        }
    }

    /**
     * @return time in ms since last modification of {@param path}, 0 if it cannot be read
     */
    public static long getTimeSinceModification(Path path) {
        try {
            return System.currentTimeMillis() - Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return 0;
        }
    }

    /**
     * Removes temporary directories of a dataset that are empty. Directories that contain files are kept. The output image directory and position directories are never removed.
     */
    public static void removeEmptyTempDirectories(Path outputImageDir, Iterable<String> positions) {
        if (outputImageDir == null) return;
        CLEANUP_LOCK.writeLock().lock();
        try {
            removeEmptyTempDirectoriesImpl(outputImageDir, positions);
        } finally {
            CLEANUP_LOCK.writeLock().unlock();
        }
    }

    private static void removeEmptyTempDirectoriesImpl(Path outputImageDir, Iterable<String> positions) {
        boolean local = getLocalTempRoot() != null;
        for (String p : positions) {
            deleteIfEmpty(getPreProcessingTempDir(outputImageDir, p));
            Path posTmpParent = getTempParent(outputImageDir.resolve(p));
            deleteIfEmpty(posTmpParent.resolve("tmp"));
            if (local) deleteIfEmpty(posTmpParent); // sub-directory of the local temp directory specific to the position
        }
        Path parent = getTempParent(outputImageDir);
        deleteIfEmpty(parent.resolve("tmp"));
        if (local) deleteIfEmpty(parent); // sub-directory of the local temp directory specific to the dataset
    }

    private static Path getPreProcessingTempDir(Path outputImageDir, String position) {
        return getTempParent(outputImageDir).resolve("tmp").resolve("preprocessing_" + position);
    }

    public static void deleteIfEmpty(Path dir) {
        CLEANUP_LOCK.writeLock().lock();
        try {
            deleteIfEmptyImpl(dir);
        } finally {
            CLEANUP_LOCK.writeLock().unlock();
        }
    }

    private static void deleteIfEmptyImpl(Path dir) {
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> s = Files.list(dir)) {
            if (s.findAny().isPresent()) return;
        } catch (IOException e) {
            return;
        }
        try {
            Files.delete(dir);
        } catch (IOException e) { // e.g. a file has just been created
            logger.debug("Could not remove temp directory: {}", dir, e);
        }
    }

    private static void deleteRecursively(Path dir) {
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(f -> {
                try {
                    Files.delete(f);
                } catch (IOException e) {
                    logger.debug("Could not delete: {}", f, e);
                }
            });
        } catch (IOException e) {
            logger.debug("Could not delete: {}", dir, e);
        }
    }

    /**
     * @param parent directory the temporary files are related to (e.g. output image directory of a dataset, or of a position)
     * @return "tmp" sub-directory of {@link #getTempParent(Path)} applied to {@param parent}
     */
    public static String getTempDirectory(Path parent, boolean createIfNotExisting) {
        Path tmp = getTempParent(parent).resolve("tmp");
        if (!createIfNotExisting) return Files.exists(tmp) ? tmp.toString() : null;
        lockForCreation();
        try {
            if (!Files.exists(tmp)) {
                try {
                    Files.createDirectories(tmp);
                } catch (IOException e) {
                    throw new RuntimeException("Error creating temp directory for DiskBackedManager", e);
                }
            }
            return tmp.toString();
        } finally {
            unlockForCreation();
        }
    }
}
