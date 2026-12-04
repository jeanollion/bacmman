package bacmman.processing.optimization;

import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.dao.DiskBackedImageManagerImpl;
import bacmman.image.DiskBackedImage;
import bacmman.image.Image;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.lang.ProcessHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

/**
 * Disk cache of pre-filtered images used during a parameter optimization, in which the same parent tracks are segmented many times: pre-filters (often the most expensive step of the segmentation) are only computed once per pre-filter configuration.
 * <ul>
 *     <li>Images are written to a private directory of the cache ({@code <optimization directory>/cache/<id>/}) by a dedicated disk-backed image manager, and opened on demand (least recently used images are freed from memory)</li>
 *     <li>Several configurations of pre-filters can be cached (e.g. when pre-filter parameters are optimized): the least recently used configurations are removed when the number of images exceeds a maximum</li>
 *     <li>{@link #close()} deletes the directory: it must be called when the optimization stops (cancelled or failed included). A shutdown hook closes the cache at JVM exit, and directories left by an unclean stop (killed process) are removed by {@link #cleanStale}</li>
 * </ul>
 * The cache is used by {@link bacmman.data_structure.ProcessingSteps#segment} for the parent tracks registered with {@link #register}.
 */
public class PreFilterCache implements AutoCloseable {
    static final Logger logger = LoggerFactory.getLogger(PreFilterCache.class);
    public static final String CACHE_DIR = "cache", LOCK_FILE = ".lock";
    static final Map<SegmentedObject, PreFilterCache> REGISTERED = Collections.synchronizedMap(new WeakHashMap<>());
    static final Set<PreFilterCache> OPEN = Collections.synchronizedSet(new HashSet<>());

    final Path directory;
    final DiskBackedImageManagerImpl manager;
    final Thread shutdownHook;
    /** key: pre-filter configuration, value: (parent -> disk-backed pre-filtered image). Access order: least recently used first */
    final LinkedHashMap<String, Map<SegmentedObject, DiskBackedImage>> images = new LinkedHashMap<>(16, 0.75f, true);
    int maxImages = 10000;
    volatile boolean closed;

    /**
     * @param optimizationDirectory directory of the optimization (e.g. {@code <dataset>/Optimization}): the cache is written to a new sub-directory of {@code cache}
     */
    public PreFilterCache(Path optimizationDirectory) throws IOException {
        Path cacheRoot = optimizationDirectory.resolve(CACHE_DIR);
        Files.createDirectories(cacheRoot);
        cleanStale(optimizationDirectory);
        this.directory = Files.createTempDirectory(cacheRoot, "job");
        Files.write(directory.resolve(LOCK_FILE), (ProcessHandle.current().pid() + "\n" + System.currentTimeMillis()).getBytes(StandardCharsets.UTF_8));
        this.manager = new DiskBackedImageManagerImpl(directory.toString());
        manager.startDaemon(bacmman.data_structure.dao.DiskBackedImageManager.memoryFraction, bacmman.data_structure.dao.DiskBackedImageManager.timeInterval);
        shutdownHook = new Thread(this::closeDirectory, "PreFilterCacheCleanup@" + directory);
        Runtime.getRuntime().addShutdownHook(shutdownHook);
        OPEN.add(this);
    }

    public Path getDirectory() {
        return directory;
    }

    /**
     * @param maxImages maximal number of cached images (all pre-filter configurations): least recently used configurations are removed above
     */
    public PreFilterCache setMaxImages(int maxImages) {
        this.maxImages = maxImages;
        return this;
    }

    /**
     * Pre-filtered images of {@param parentTrack} will be cached by this cache (see {@link bacmman.data_structure.ProcessingSteps#segment})
     */
    public PreFilterCache register(List<SegmentedObject> parentTrack) {
        if (!parentTrack.isEmpty()) REGISTERED.put(parentTrack.get(0), this);
        return this;
    }

    public PreFilterCache register(Collection<CuratedTracks.Track> tracks) {
        tracks.forEach(t -> register(t.parentTrack));
        return this;
    }

    /**
     * @param head first parent of a parent track
     * @return the cache registered for the parent track, or null
     */
    public static PreFilterCache get(SegmentedObject head) {
        PreFilterCache c = REGISTERED.get(head);
        return c == null || c.closed ? null : c;
    }

    /**
     * Directory where a plugin can store intermediate results of a parent track (e.g. maps predicted by a neural network) during the optimization that registered the track: they are computed once per parent track instead of once per evaluation, and deleted with the cache.
     * One folder per dataset: curated data of several datasets may share position names.
     * @param plugin name of the plugin (folder)
     * @return null if {@param parentTrack} is not registered to an open cache
     */
    public static Path pluginDirectory(List<SegmentedObject> parentTrack, String plugin) {
        if (parentTrack == null || parentTrack.isEmpty()) return null;
        PreFilterCache c = get(parentTrack.get(0));
        if (c == null) return null;
        Path ds = parentTrack.get(0).getDatasetDir();
        String name = ds == null || ds.getFileName() == null ? "dataset" : ds.getFileName().toString();
        String dataset = name.replaceAll("[^A-Za-z0-9._-]", "_") + "_" + Integer.toHexString(String.valueOf(ds == null ? null : ds.toAbsolutePath()).hashCode());
        return c.getDirectory().resolve("plugins").resolve(plugin).resolve(dataset);
    }

    /**
     * @return the cached pre-filtered images of {@param key} for each parent of {@param parentTrack}, or null if they are not all cached
     */
    public synchronized List<Image> get(String key, List<SegmentedObject> parentTrack) {
        if (closed) return null;
        Map<SegmentedObject, DiskBackedImage> m = images.get(key);
        if (m == null) return null;
        List<Image> res = new ArrayList<>(parentTrack.size());
        for (SegmentedObject p : parentTrack) {
            DiskBackedImage im = m.get(p);
            if (im == null) return null;
            res.add(im);
        }
        return res;
    }

    /**
     * Writes pre-filtered images to the cache, for the pre-filter configuration {@param key}
     * @param preFiltered pre-filtered image of each parent
     * @return disk-backed images (that replace the pre-filtered images), or null if the images could not be cached
     */
    public List<Image> store(String key, List<SegmentedObject> parentTrack, List<Image> preFiltered) {
        if (closed) return null;
        Map<SegmentedObject, DiskBackedImage> stored = new HashMap<>(parentTrack.size());
        List<Image> res = new ArrayList<>(parentTrack.size());
        try {
            for (int i = 0; i < parentTrack.size(); ++i) {
                Image im = preFiltered.get(i);
                if (im == null) throw new IOException("Missing pre-filtered image");
                DiskBackedImage dbi;
                if (im instanceof DiskBackedImage && ((DiskBackedImage<?>) im).getManager() == manager) dbi = (DiskBackedImage) im;
                else {
                    if (im instanceof DiskBackedImage) im = ((DiskBackedImage<?>) im).getImage().duplicate(); // disk-backed by another manager
                    dbi = manager.createDiskBackedImage((Image) im, false, true); // written to disk and freed from memory
                }
                stored.put(parentTrack.get(i), dbi);
                res.add(dbi);
            }
        } catch (IOException | RuntimeException e) {
            logger.error("Could not cache pre-filtered images", e);
            stored.values().forEach(i -> manager.detach(i, true));
            return null;
        }
        synchronized (this) {
            if (closed) return null;
            images.computeIfAbsent(key, k -> new HashMap<>()).putAll(stored);
            evict();
        }
        return res;
    }

    void evict() {
        int count = images.values().stream().mapToInt(Map::size).sum();
        Iterator<Map.Entry<String, Map<SegmentedObject, DiskBackedImage>>> it = images.entrySet().iterator();
        while (count > maxImages && images.size() > 1 && it.hasNext()) { // keep the most recent configuration
            Map.Entry<String, Map<SegmentedObject, DiskBackedImage>> e = it.next();
            count -= e.getValue().size();
            e.getValue().values().forEach(i -> manager.detach(i, true));
            it.remove();
        }
    }

    public synchronized int size() {
        return images.values().stream().mapToInt(Map::size).sum();
    }

    /**
     * Removes cached images and deletes the cache directory
     */
    @Override
    public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            images.clear();
        }
        REGISTERED.values().removeIf(c -> c == this);
        OPEN.remove(this);
        closeDirectory();
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        } catch (IllegalStateException e) { } // JVM shutting down
    }

    void closeDirectory() {
        try {
            manager.close();
        } catch (Throwable t) {
            logger.error("Error closing pre-filtered image manager", t);
        }
        deleteRecursively(directory);
    }

    /**
     * Removes cache directories of optimizations that are not running anymore (process of the lock file not alive, or no lock file)
     * @param optimizationDirectory directory of the optimization (e.g. {@code <dataset>/Optimization})
     * @return number of removed directories
     */
    public static int cleanStale(Path optimizationDirectory) {
        Path cacheRoot = optimizationDirectory.resolve(CACHE_DIR);
        if (!Files.isDirectory(cacheRoot)) return 0;
        int count = 0;
        File[] dirs = cacheRoot.toFile().listFiles(File::isDirectory);
        if (dirs == null) return 0;
        Set<Path> open = new HashSet<>();
        synchronized (OPEN) {
            OPEN.forEach(c -> open.add(c.directory.toAbsolutePath().normalize()));
        }
        for (File d : dirs) {
            if (open.contains(d.toPath().toAbsolutePath().normalize())) continue;
            if (isAlive(d.toPath())) continue;
            deleteRecursively(d.toPath());
            ++count;
        }
        if (count > 0) logger.info("Removed {} stale pre-filter cache director{} in {}", count, count > 1 ? "ies" : "y", cacheRoot);
        return count;
    }

    static boolean isAlive(Path dir) {
        Path lock = dir.resolve(LOCK_FILE);
        if (!Files.exists(lock)) return false;
        try {
            String[] content = new String(Files.readAllBytes(lock), StandardCharsets.UTF_8).trim().split("\n");
            long pid = Long.parseLong(content[0].trim());
            if (pid == ProcessHandle.current().pid()) return false; // same process: the cache is not open anymore (open caches are skipped)
            return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    logger.warn("Could not delete {}", p);
                }
            });
        } catch (IOException e) {
            logger.warn("Could not delete {}", dir);
        }
    }
}
