package bacmman.data_structure;

import bacmman.data_structure.dao.DiskBackedImageManager;
import bacmman.data_structure.dao.DiskBackedImageManagerImageDAO;
import bacmman.data_structure.dao.DiskBackedImageManagerImpl;
import bacmman.data_structure.dao.ImageDAO;
import bacmman.utils.HashMapGetCreate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

public class DiskBackedImageManagerProvider {
    Logger logger = LoggerFactory.getLogger(DiskBackedImageManagerProvider.class);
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

    /** system property: directory of temporary files, instead of a "tmp" folder inside the dataset (e.g. datasets opened read-only by benchmarks) */
    public static final String TMP_DIR_PROPERTY = "bacmman.tmpDir";

    public static String getTempDirectory(Path parent, boolean createIfNotExisting) {
        String root = System.getProperty(TMP_DIR_PROPERTY);
        Path tmp = root == null || root.isEmpty() ? parent.resolve("tmp") : Paths.get(root).resolve(parent.toAbsolutePath().normalize().toString().replaceAll("[^A-Za-z0-9._-]", "_")).resolve("tmp");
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
