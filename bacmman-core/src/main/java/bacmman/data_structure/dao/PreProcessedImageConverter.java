/*
 * Copyright (C) 2026 Jean Ollion
 *
 * This File is part of BACMMAN
 *
 * BACMMAN is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * BACMMAN is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with BACMMAN.  If not, see <http://www.gnu.org/licenses/>.
 */
package bacmman.data_structure.dao;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.Position;
import bacmman.configuration.experiment.PreProcessedImageStorage;
import bacmman.core.ProgressCallback;
import bacmman.core.localcopy.LocalCopies;
import bacmman.image.Image;
import bacmman.utils.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * Conversion of the stored pre-processed images of a position between the TIFF storage
 * ({@code <position>/pre_processed}, {@link LocalTIFImageDAO}) and the Zarr storage
 * ({@code <position>/pre_processed.zarr}, {@link ZarrImageDAO}), and between Zarr layouts / compressions.
 * The target is the storage selected in the pre-processing of the position
 * ({@link bacmman.configuration.experiment.PreProcessingChain#getPreProcessedImageStorage()}, {@link PreProcessedImageStorage}): TIFF, or Zarr with the
 * selected chunk layout and compression.
 * <ul>
 *     <li>Nothing to do if the position already stores its images in the target format with the same layout
 *     (for Zarr: the stored chunk shape and compression of each channel are compared with the selected layout)</li>
 *     <li>The open images of the position are released first ({@link Position#freeMemoryImages(boolean, boolean)}),
 *     so that no open image or DAO refers to the files to convert; the images are read with a plain source DAO and
 *     written with a plain target DAO (not through the memory manager)</li>
 *     <li>All channels and all frames are converted (frames missing in the source are skipped and stay missing).
 *     A Zarr -&gt; Zarr conversion with another layout is written into a temporary sibling folder
 *     ({@code <outputImageDir>/<position>.pre_processed.zarr.tmp}) and swapped into place once verified</li>
 *     <li>Before the source is deleted, the target is verified: same set of frames, and every frame equal
 *     (pixels, image class, {@link Image#sameEncoding}) when read back through the target DAO. On any error the
 *     partial target is deleted, the source is kept untouched, and an exception is thrown</li>
 *     <li>Conversion is refused when the position reads its pre-processed images from the original of a local copy
 *     ({@link LocalCopies#getPreProcessedImageDirectory(java.nio.file.Path, String)}): the original must not be
 *     converted from a local copy</li>
 * </ul>
 */
public class PreProcessedImageConverter {
    final private static Logger logger = LoggerFactory.getLogger(PreProcessedImageConverter.class);

    /**
     * Converts the stored pre-processed images of {@param position} to the storage selected in the pre-processing of
     * the position (TIFF, or Zarr with the selected layout and compression). Does nothing if there is nothing to
     * convert or if the images already are in the target format with the same layout.
     * @param position the position whose pre-processed images are converted
     * @param pcb progress / log callback (can be null)
     * @throws IOException if the conversion cannot be performed: the source is then kept untouched and no partial
     * target is left (the position keeps reading its images from the source format)
     */
    public static void convert(Position position, ProgressCallback pcb) throws IOException {
        Experiment xp = position.getExperiment();
        String pos = position.getName();
        String redirected = LocalCopies.getPreProcessedImageDirectory(xp.getPath(), pos);
        if (redirected != null)
            throw new IOException("Cannot convert the pre-processed images of position " + pos + ": they are read from the original of a local copy (" + redirected + "). Convert them in the local copy where they are stored, or in the original");
        String outDir = xp.getOutputImageDirectory();
        if (outDir == null) {
            log(pcb, "no output image directory for position " + pos + ": nothing to convert");
            return;
        }
        File dir = new File(outDir);
        File tifDir = new File(new File(dir, pos), "pre_processed");
        File zarrDir = new File(new File(dir, pos), ZarrImageDAO.STORE_DIR_NAME);
        PreProcessedImageStorage storage = position.getPreProcessingChain().getPreProcessedImageStorage();
        boolean targetZarr = storage.useZarrStorage();
        ZarrImageDAO.Layout zarrLayout = null;
        if (targetZarr) {
            try {
                zarrLayout = storage.getZarrImageLayout();
            } catch (IllegalArgumentException e) {
                throw new IOException("Invalid Zarr image layout in the pre-processing of position " + pos + ": " + e.getMessage());
            }
        }
        boolean hasTif = hasTiffImages(tifDir);
        boolean hasZarr = hasZarrImages(pos, dir);
        if (!hasTif && !hasZarr) {
            log(pcb, "no pre-processed images for position " + pos + ": nothing to convert");
            return;
        }
        if (hasTif && hasZarr)
            throw new IOException("The pre-processed images of position " + pos + " are stored in both TIFF (" + tifDir + ") and Zarr (" + zarrDir + ") formats");
        int nChannels = xp.getChannelImageCount(true);
        int nFrames = position.getFrameNumber(false);
        if (!targetZarr && hasTif) {
            log(pcb, "the pre-processed images of position " + pos + " are already stored as TIFF");
            return;
        }
        if (targetZarr && hasZarr && nChannels > 0 && sameZarrLayout(position, dir, zarrLayout, nChannels)) {
            log(pcb, "the pre-processed images of position " + pos + " are already stored as Zarr with the selected layout");
            return;
        }
        if (nChannels <= 0 || nFrames <= 0) {
            log(pcb, "no channel or no frame for position " + pos + ": nothing to convert");
            return;
        }
        // no open image or DAO may refer to the files to convert
        position.freeMemoryImages(true, true);
        boolean zarrToZarr = hasZarr && targetZarr; // target is Zarr and the source is Zarr: the target is written in a temporary folder, then swapped
        File tempRoot = null;
        File targetDir;
        ImageDAO source, target;
        ZarrImageDAO.Layout readerLayout = zarrLayout != null ? zarrLayout : new ZarrImageDAO.Layout(1, 0, 0, 0, ZarrImageDAO.Compression.NONE, 1);
        ZarrImageDAO sourceZarr = new ZarrImageDAO(pos, dir.getPath(), position::singleFrameChannel, () -> position.getFrameNumber(false), readerLayout);
        if (targetZarr) {
            source = hasZarr ? sourceZarr : new LocalTIFImageDAO(pos, dir.getPath(), position::singleFrameChannel);
            if (zarrToZarr) {
                tempRoot = new File(dir, pos + "." + ZarrImageDAO.STORE_DIR_NAME + ".tmp");
                if (tempRoot.exists()) {
                    if (!Utils.deleteDirectory(tempRoot)) throw new IOException("could not delete the temporary folder of the previous conversion: " + tempRoot);
                    if (tempRoot.exists()) throw new IOException("could not delete the temporary folder of the previous conversion: " + tempRoot);
                }
                Files.createDirectories(tempRoot.toPath());
                target = new ZarrImageDAO(pos, tempRoot.getPath(), position::singleFrameChannel, () -> position.getFrameNumber(false), zarrLayout);
                targetDir = tempRoot; // the store is written at <tempRoot>/<position>/pre_processed.zarr, then moved in place
            } else {
                target = sourceZarr; // the TIFF folder is the source: the Zarr folder does not exist (or is empty)
                targetDir = zarrDir;
            }
        } else { // Zarr -> TIFF: the TIFF folder does not exist (or is empty), the Zarr folder is the source
            source = sourceZarr;
            target = new LocalTIFImageDAO(pos, dir.getPath(), position::singleFrameChannel);
            targetDir = tifDir;
        }
        logger.info("converting the pre-processed images of position {} from {} to {} ({} channels, {} frames)", pos, hasTif ? "TIFF" : "Zarr", targetZarr ? "Zarr" : "TIFF", nChannels, nFrames);
        boolean commitStarted = false;
        try {
            for (int c = 0; c < nChannels; ++c) {
                long t0 = System.currentTimeMillis();
                boolean single = position.singleFrameChannel(c);
                int frames = single ? 1 : nFrames; // single-frame channels: frame 0 only
                int n = 0;
                for (int t = 0; t < frames; ++t) {
                    Image image = openOrNull(source, c, t);
                    if (image == null) continue; // frame missing in the source: stays missing
                    target.writePreProcessedImage(image, c, t);
                    ++n;
                }
                String msg = "position " + pos + ", channel " + c + ": " + n + " frame" + (n > 1 ? "s" : "") + " converted in " + (System.currentTimeMillis() - t0) + " ms";
                logger.info(msg);
                if (pcb != null) pcb.log(msg);
            }
            verify(position, source, target, nChannels, nFrames);
            // the target is verified: delete the source (and swap the temporary store if needed)
            commitStarted = true;
            if (zarrToZarr) {
                File tempStore = new File(new File(tempRoot, pos), ZarrImageDAO.STORE_DIR_NAME);
                File old = new File(zarrDir.getParentFile(), ZarrImageDAO.STORE_DIR_NAME + ".old");
                if (old.exists() && !Utils.deleteDirectory(old)) logger.warn("could not delete the previous {} folder: {}", old, "");
                moveReplacing(zarrDir.toPath(), old.toPath()); // the source is moved aside first: the target is in place whatever happens next
                try {
                    moveReplacing(tempStore.toPath(), zarrDir.toPath());
                } catch (IOException | RuntimeException e) {
                    moveReplacing(old.toPath(), zarrDir.toPath()); // restore the source
                    throw e;
                }
                if (!Utils.deleteDirectory(old)) logger.warn("could not delete the old Zarr store of position {}: {}", pos, old);
            } else if (targetZarr) {
                if (!Utils.deleteDirectory(tifDir)) logger.warn("could not delete the TIFF folder of position {}: {}", pos, tifDir);
            } else {
                if (!Utils.deleteDirectory(zarrDir)) logger.warn("could not delete the Zarr store of position {}: {}", pos, zarrDir);
            }
        } catch (IOException | RuntimeException e) {
            if (!commitStarted) { // delete the partial target: the source is kept untouched
                try {
                    if (!zarrToZarr && targetDir.exists() && !Utils.deleteDirectory(targetDir)) logger.warn("could not delete the partial target of position {}: {}", pos, targetDir);
                } catch (RuntimeException e2) {
                    logger.warn("could not delete the partial target of position {}: {}", pos, targetDir);
                }
            }
            throw e;
        } finally {
            if (tempRoot != null) {
                try {
                    Utils.deleteDirectory(tempRoot);
                } catch (RuntimeException e) {
                    logger.warn("could not delete the temporary folder of the conversion of position {}: {}", pos, tempRoot);
                }
            }
            source.freeMemory();
            target.freeMemory();
        }
        position.freeMemoryImages(true, true); // the position re-creates its DAO from the new files
    }

    /** @return true if the folder contains TIFF pre-processed images ({@code *.tif}) */
    static boolean hasTiffImages(File tifDir) {
        File[] files = tifDir.listFiles();
        if (files == null) return false;
        for (File f : files) if (f.getName().endsWith(".tif")) return true;
        return false;
    }

    /** @return true if the Zarr store of the position ({@code <dir>/<position>/pre_processed.zarr}) exists and has at least one written frame */
    static boolean hasZarrImages(String pos, File dir) {
        if (!new File(new File(dir, pos), ZarrImageDAO.STORE_DIR_NAME).isDirectory()) return false;
        // isEmpty only reads the stored metadata and indexes: the layout passed is irrelevant
        return !new ZarrImageDAO(pos, dir.getPath(), i -> false, () -> 1, new ZarrImageDAO.Layout(1, 0, 0, 0, ZarrImageDAO.Compression.NONE, 1)).isEmpty();
    }

    /**
     * @return true if every stored array of the position already has the selected chunk shape (resolved against the
     * array shape) and compression. A channel whose metadata cannot be read makes the check fail (the conversion is
     * attempted, and fails with a clear error if the store is unreadable)
     */
    static boolean sameZarrLayout(Position position, File outDir, ZarrImageDAO.Layout cfg, int nChannels) {
        // the Zarr store of the position is <outDir>/<position>/pre_processed.zarr: the DAO takes the output directory
        ZarrImageDAO stored = new ZarrImageDAO(position.getName(), outDir.getPath(), position::singleFrameChannel, () -> position.getFrameNumber(false), cfg);
        try {
            for (int c = 0; c < nChannels; ++c) {
                ZarrImageDAO.Layout s = stored.getStoredLayout(c);
                if (s == null) continue; // channel without array: nothing stored, stays missing
                int[] shape = stored.getStoredShape(c);
                if (s.framesPerChunk != cfg.framesPerChunk || s.compression != cfg.compression) return false;
                if (cfg.chunkHeight > 0 ? s.chunkHeight != cfg.chunkHeight : s.chunkHeight != shape[2]) return false;
                if (cfg.chunkWidth > 0 ? s.chunkWidth != cfg.chunkWidth : s.chunkWidth != shape[3]) return false;
            }
            return true;
        } catch (IOException | RuntimeException e) {
            logger.warn("could not compare the stored Zarr layout of position {}: {}", position.getName(), e.getMessage());
            return false;
        } finally {
            stored.freeMemory();
        }
    }

    /** reads a frame, null if it is missing (as a missing TIFF file or an unwritten Zarr frame) */
    static Image openOrNull(ImageDAO dao, int c, int t) throws IOException {
        try {
            return dao.openPreProcessedImage(c, t);
        } catch (FileNotFoundException e) {
            return null;
        }
    }

    /**
     * Verifies the conversion: same set of frames in the source and the target, and every frame equal (pixels, image
     * class, encoding parameters) when read back through both DAOs. Throws an IOException on the first mismatch.
     */
    static void verify(Position position, ImageDAO source, ImageDAO target, int nChannels, int nFrames) throws IOException {
        String pos = position.getName();
        for (int c = 0; c < nChannels; ++c) {
            boolean single = position.singleFrameChannel(c);
            int frames = single ? 1 : nFrames;
            for (int t = 0; t < frames; ++t) {
                Image src = openOrNull(source, c, t);
                Image tgt = openOrNull(target, c, t);
                String where = "position " + pos + ", channel " + c + ", frame " + t;
                if (src == null || tgt == null) {
                    if (src == tgt) continue; // missing in both: stays missing
                    throw new IOException("conversion verification failed (" + where + "): frame " + (src == null ? "missing in the target" : "missing in the source after conversion"));
                }
                if (src.sizeX() != tgt.sizeX() || src.sizeY() != tgt.sizeY() || src.sizeZ() != tgt.sizeZ())
                    throw new IOException("conversion verification failed (" + where + "): size " + src.sizeX() + "x" + src.sizeY() + "x" + src.sizeZ() + " != " + tgt.sizeX() + "x" + tgt.sizeY() + "x" + tgt.sizeZ());
                if (src.getImageType().getClass() != tgt.getImageType().getClass() || !Image.sameEncoding(src, tgt))
                    throw new IOException("conversion verification failed (" + where + "): image type or encoding differs (" + src.getImageType().getClass().getSimpleName() + " vs " + tgt.getImageType().getClass().getSimpleName() + ")");
                Object[] sp = src.getPixelArray(), tp = tgt.getPixelArray();
                if (sp.length != tp.length) throw new IOException("conversion verification failed (" + where + "): number of planes");
                for (int z = 0; z < sp.length; ++z) {
                    boolean equal;
                    if (sp[z] instanceof byte[]) equal = java.util.Arrays.equals((byte[]) sp[z], (byte[]) tp[z]);
                    else if (sp[z] instanceof short[]) equal = java.util.Arrays.equals((short[]) sp[z], (short[]) tp[z]);
                    else if (sp[z] instanceof int[]) equal = java.util.Arrays.equals((int[]) sp[z], (int[]) tp[z]);
                    else if (sp[z] instanceof float[]) equal = java.util.Arrays.equals((float[]) sp[z], (float[]) tp[z]);
                    else if (sp[z] instanceof double[]) equal = java.util.Arrays.equals((double[]) sp[z], (double[]) tp[z]);
                    else throw new IOException("conversion verification failed (" + where + "): unsupported plane type " + sp[z].getClass());
                    if (!equal) throw new IOException("conversion verification failed (" + where + "): pixels of plane " + z + " differ");
                }
            }
        }
    }

    /** moves a file or folder, replacing the destination if it exists (atomic move when the file system supports it) */
    static void moveReplacing(java.nio.file.Path src, java.nio.file.Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static void log(ProgressCallback pcb, String message) {
        logger.info(message);
        if (pcb != null) pcb.log(message);
    }
}