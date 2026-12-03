package bacmman.data_structure;

import bacmman.data_structure.dao.DiskBackedImageManager;
import bacmman.data_structure.dao.DiskBackedImageManagerImageDAO;
import bacmman.data_structure.dao.DiskBackedImageManagerImpl;
import bacmman.data_structure.dao.ImageDAO;
import bacmman.ui.PropertyUtils;
import bacmman.utils.HashMapGetCreate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.Map;
import java.util.stream.Stream;

public class DiskBackedImageManagerProvider {
    static final Logger logger = LoggerFactory.getLogger(DiskBackedImageManagerProvider.class);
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

    public DiskBackedImageManagerImageDAO getImageDAOManager(String position, ImageDAO imageDAO, String tmpDir, boolean replaceIfExisting) {
        DiskBackedImageManager manager = managers.get(position);
        if (manager == null || replaceIfExisting) {
            synchronized (managers) {
                manager = managers.get(position);
                if (manager == null || replaceIfExisting) {
                    if (manager!=null) manager.close();
                    manager = new DiskBackedImageManagerImageDAO(position, imageDAO, tmpDir);
                    managers.put(position, manager);
                    manager.startDaemon(DiskBackedImageManager.memoryFraction, DiskBackedImageManager.timeInterval);
                }
            }
        }
        if (!(manager instanceof DiskBackedImageManagerImageDAO)) throw new RuntimeException("Image manager at position "+position+" is not a DiskBackedImageManagerImageDAO");
        return (DiskBackedImageManagerImageDAO)manager;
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

    /**
     * @return the local directory for temporary files set by the user (see {@link PropertyUtils#LOCAL_TEMP_DIRECTORY}), or null if not set
     */
    public static Path getLocalTempRoot() {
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
        DiskBackedImageManager.clearDiskBackedImageFiles(getTempDirectory(outputImageDir, false));
        for (String p : positions) {
            DiskBackedImageManager.clearDiskBackedImageFiles(getTempDirectory(outputImageDir.resolve(p), false));
            DiskBackedImageManager.clearDiskBackedImageFiles(getPreProcessingTempDirectory(outputImageDir, p, false));
        }
        // leftovers of docker engine predictions: one sub-directory per engine instance
        Path dockerData = getDockerDataDirectory(outputImageDir);
        if (Files.isDirectory(dockerData)) {
            try (Stream<Path> s = Files.list(dockerData)) {
                s.filter(Files::isDirectory).forEach(DiskBackedImageManagerProvider::deleteRecursively);
            } catch (IOException e) {
                logger.debug("Error cleaning docker data directory: {}", dockerData, e);
            }
        }
        removeEmptyTempDirectories(outputImageDir, positions);
    }

    /**
     * @return directory where docker engines exchange data with containers when shared memory is not available
     */
    public static Path getDockerDataDirectory(Path outputImageDir) {
        return getTempParent(outputImageDir).resolve("dockerData");
    }

    /**
     * Removes temporary directories of a dataset that are empty. Directories that contain files are kept. The output image directory and position directories are never removed.
     */
    public static void removeEmptyTempDirectories(Path outputImageDir, Iterable<String> positions) {
        if (outputImageDir == null) return;
        boolean local = getLocalTempRoot() != null;
        for (String p : positions) {
            deleteIfEmpty(getPreProcessingTempDir(outputImageDir, p));
            Path posTmpParent = getTempParent(outputImageDir.resolve(p));
            deleteIfEmpty(posTmpParent.resolve("tmp"));
            if (local) deleteIfEmpty(posTmpParent); // sub-directory of the local temp directory specific to the position
        }
        Path parent = getTempParent(outputImageDir);
        deleteIfEmpty(parent.resolve("tmp"));
        deleteIfEmpty(parent.resolve("dockerData"));
        if (local) deleteIfEmpty(parent); // sub-directory of the local temp directory specific to the dataset
    }

    private static Path getPreProcessingTempDir(Path outputImageDir, String position) {
        return getTempParent(outputImageDir).resolve("tmp").resolve("preprocessing_" + position);
    }

    private static void deleteIfEmpty(Path dir) {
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
        if (!Files.exists(tmp)) {
            if (createIfNotExisting) {
                try {
                    Files.createDirectories(tmp);
                } catch (IOException e) {
                    throw new RuntimeException("Error creating temp directory for DiskBackedManager", e);
                }
            } else return null;
        }
        return tmp.toString();
    }
}
