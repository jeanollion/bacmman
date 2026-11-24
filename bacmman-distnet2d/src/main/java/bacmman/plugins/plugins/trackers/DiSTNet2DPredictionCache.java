package bacmman.plugins.plugins.trackers;

import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.Selection;
import bacmman.data_structure.dao.DiskBackedImageManager;
import bacmman.image.DiskBackedImage;
import bacmman.image.Image;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * Cache of the maps predicted by {@link DiSTNet2D}, kept on disk as persistent disk-backed images ({@link DiskBackedImageManager#createPersistentDiskBackedImage}): the network is run once per parent object, and later runs (other segmentation or tracking parameters, parameter optimization, separate segmentation and tracking steps) re-open the stored maps.
 * Maps are stored per parent object in {@code <directory>/<key>/<position>/<parent class>_<parent indices>/}, the key being a hash of the parameters that change the predictions (prediction parameters and number of gaps). Track pre-filters are not part of the key: the cache directory must be emptied when they change.
 */
class DiSTNet2DPredictionCache {
    final static Logger logger = LoggerFactory.getLogger(DiSTNet2DPredictionCache.class);
    static final String COMPLETE = "complete";
    final Path directory;
    final DiskBackedImageManager dbim;
    final int nGaps;

    /**
     * @param root cache directory
     * @param key identifies the parameters of the predictions (see {@link #key})
     */
    DiSTNet2DPredictionCache(Path root, String key, int nGaps, DiskBackedImageManager dbim) {
        this.directory = root.resolve(key);
        this.nGaps = nGaps;
        this.dbim = dbim;
    }

    static String key(String parameters) {
        try {
            byte[] d = MessageDigest.getInstance("MD5").digest(parameters.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; ++i) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(parameters.hashCode());
        }
    }

    Path parentDir(SegmentedObject p) {
        return directory.resolve(p.getPositionName()).resolve(p.getStructureIdx() + "_" + Selection.indicesString(p).replace('-', '_'));
    }

    File file(SegmentedObject p, String map) {
        return parentDir(p).resolve(map + ".bmimage").toFile();
    }

    boolean contains(Collection<SegmentedObject> parents) {
        for (SegmentedObject p : parents) if (!Files.exists(parentDir(p).resolve(COMPLETE))) return false;
        return true;
    }

    /**
     * @return names of the maps and the map of each name of {@param res} (by parent object)
     */
    LinkedHashMap<String, Map<SegmentedObject, Image>> maps(DiSTNet2D.PredictionResults res) {
        LinkedHashMap<String, Map<SegmentedObject, Image>> m = new LinkedHashMap<>();
        m.put("edm", res.edm);
        m.put("gcdm", res.gcdm);
        for (int g = 0; g <= nGaps; ++g) {
            m.put("dxBW" + g, res.dxBW[g]);
            m.put("dyBW" + g, res.dyBW[g]);
            m.put("dxFW" + g, res.dxFW[g]);
            m.put("dyFW" + g, res.dyFW[g]);
            m.put("mlBW" + g, res.multipleLinkBW[g]);
            m.put("nlBW" + g, res.noLinkBW[g]);
            m.put("mlFW" + g, res.multipleLinkFW[g]);
            m.put("nlFW" + g, res.noLinkFW[g]);
            if (res.is3D) {
                m.put("dzBW" + g, res.dzBW[g]);
                m.put("dzFW" + g, res.dzFW[g]);
            }
        }
        return m;
    }

    /**
     * Stores the predictions of {@param parents} (and of the previous parent of the first one, whose forward maps may be computed with the next frame) and replaces them in {@param res} by the persistent images
     * @return {@param res}
     */
    DiSTNet2D.PredictionResults save(DiSTNet2D.PredictionResults res, List<SegmentedObject> parents) {
        List<SegmentedObject> toSave = new ArrayList<>(parents.size() + 1);
        if (!parents.isEmpty() && parents.get(0).getPrevious() != null) toSave.add(parents.get(0).getPrevious());
        toSave.addAll(parents);
        try {
            for (Map.Entry<String, Map<SegmentedObject, Image>> e : maps(res).entrySet()) {
                Map<SegmentedObject, Image> map = e.getValue();
                if (map == null) continue;
                for (SegmentedObject p : toSave) {
                    Image im = map.get(p);
                    if (im == null) continue;
                    map.put(p, persistent(im, file(p, e.getKey())));
                }
            }
            if (res.cat != null) {
                for (SegmentedObject p : toSave) {
                    Image[] cat = res.cat.get(p);
                    if (cat == null) continue;
                    for (int c = 0; c < cat.length; ++c) cat[c] = persistent(cat[c], file(p, "cat" + c));
                }
            }
            for (SegmentedObject p : parents) Files.write(parentDir(p).resolve(COMPLETE), new byte[0]);
        } catch (IOException ex) {
            logger.error("Error storing DiSTNet2D predictions in cache " + directory, ex);
        }
        return res;
    }

    Image persistent(Image im, File f) throws IOException {
        Image image = im instanceof DiskBackedImage ? ((DiskBackedImage) im).getImage() : im;
        DiskBackedImage res = dbim.createPersistentDiskBackedImage(image, f);
        if (im instanceof DiskBackedImage && ((DiskBackedImage) im).getManager() != null) ((DiskBackedImage) im).getManager().detach((DiskBackedImage) im, true);
        return res;
    }

    /**
     * Opens the stored predictions of {@param parents} (all must be stored, see {@link #contains}) and appends them to {@param previous} (or to a new prediction result if null)
     */
    DiSTNet2D.PredictionResults load(List<SegmentedObject> parents, DiSTNet2D.PredictionResults previous) throws IOException {
        List<SegmentedObject> toLoad = new ArrayList<>(parents.size() + 1);
        if (!parents.isEmpty() && parents.get(0).getPrevious() != null) toLoad.add(parents.get(0).getPrevious());
        toLoad.addAll(parents);
        boolean is3D = previous != null ? previous.is3D : toLoad.stream().anyMatch(p -> file(p, "dzBW0").exists() || file(p, "dzFW0").exists());
        DiSTNet2D.PredictionResults res = previous != null ? previous : new DiSTNet2D.PredictionResults(nGaps, is3D, dbim);
        // empty maps so that maps(res) gives the target maps
        if (res.edm == null) res.setEdm(new HashMap<>());
        if (res.gcdm == null) res.setGCDM(new HashMap<>());
        for (int g = 0; g <= nGaps; ++g) {
            if (res.dxBW[g] == null) res.setDxBW(new HashMap<>(), g);
            if (res.dyBW[g] == null) res.setDyBW(new HashMap<>(), g);
            if (res.dxFW[g] == null) res.setDxFW(new HashMap<>(), g);
            if (res.dyFW[g] == null) res.setDyFW(new HashMap<>(), g);
            if (res.multipleLinkBW[g] == null) res.setMultipleLinkBW(new HashMap<>(), g);
            if (res.noLinkBW[g] == null) res.setNoLinkBW(new HashMap<>(), g);
            if (res.multipleLinkFW[g] == null) res.setMultipleLinkFW(new HashMap<>(), g);
            if (res.noLinkFW[g] == null) res.setNoLinkFW(new HashMap<>(), g);
            if (is3D) {
                if (res.dzBW[g] == null) res.setDzBW(new HashMap<>(), g);
                if (res.dzFW[g] == null) res.setDzFW(new HashMap<>(), g);
            }
        }
        for (Map.Entry<String, Map<SegmentedObject, Image>> e : maps(res).entrySet()) {
            for (SegmentedObject p : toLoad) {
                if (e.getValue().containsKey(p)) continue;
                DiskBackedImage im = dbim.openPersistentDiskBackedImage(file(p, e.getKey()));
                if (im != null) e.getValue().put(p, im);
            }
        }
        Map<SegmentedObject, Image[]> cat = new HashMap<>();
        for (SegmentedObject p : toLoad) {
            List<Image> c = new ArrayList<>();
            DiskBackedImage im;
            while ((im = dbim.openPersistentDiskBackedImage(file(p, "cat" + c.size()))) != null) c.add(im);
            if (!c.isEmpty()) cat.put(p, c.toArray(new Image[0]));
        }
        if (!cat.isEmpty()) res.setCat(cat);
        return res;
    }
}
