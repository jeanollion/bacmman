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

import bacmman.core.Core;
import bacmman.image.BlankMask;
import bacmman.image.BoundingBox;
import bacmman.image.DiskBackedImage;
import bacmman.image.Image;
import bacmman.utils.UnaryPair;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntPredicate;

/**
 * Storage of intermediate images of pre-processing (see {@link bacmman.data_structure.input_image.InputImage#saveImage(boolean)}).
 * Images are kept as {@link DiskBackedImage}: they stay in memory and are written to disk only when memory is needed, either by the daemon of the manager or by {@link #freeMemory(double)}.
 * Images are lost when the manager is cleared (see {@link #isValid()}).
 */
public class DiskBackedTempImageDAO implements ImageDAO {
    static final Logger logger = LoggerFactory.getLogger(DiskBackedTempImageDAO.class);
    final String directory;
    final DiskBackedImageManager manager;
    final IntPredicate isSingleFrameChannel;
    final Map<UnaryPair<Integer>, DiskBackedImage> images = new HashMap<>();

    public DiskBackedTempImageDAO(String directory, IntPredicate isSingleFrameChannel) {
        this.directory = directory;
        this.isSingleFrameChannel = isSingleFrameChannel;
        this.manager = Core.getDiskBackedManager(directory); // also starts the daemon that frees memory
    }

    public String getDirectory() {
        return directory;
    }

    /**
     * @return false if the manager has been closed (e.g. all managers cleared): stored images are lost and a new instance should be created
     */
    public boolean isValid() {
        return Core.isDiskBackedManagerRegistered(manager);
    }

    /**
     * Writes images to disk until memory usage is below {@param memoryFraction} of the maximal memory
     */
    public void freeMemory(double memoryFraction) throws IOException {
        manager.freeMemory(memoryFraction);
    }

    private UnaryPair<Integer> getKey(int channelImageIdx, int timePoint) {
        if (isSingleFrameChannel != null && isSingleFrameChannel.test(channelImageIdx)) timePoint = 0;
        return new UnaryPair<>(channelImageIdx, timePoint);
    }

    @Override
    public void freeMemory() {} // images are kept until erased (same as files of LocalTIFImageDAO)

    @Override
    public void eraseAll() {
        List<DiskBackedImage> toDetach;
        synchronized (images) {
            toDetach = new ArrayList<>(images.values());
            images.clear();
        }
        for (DiskBackedImage im : toDetach) manager.detach(im, true);
    }

    @Override
    public String getImageExtension() {
        return ".bmimage";
    }

    @Override
    public Image openPreProcessedImage(int channelImageIdx, int timePoint) throws IOException {
        DiskBackedImage im;
        synchronized (images) {
            im = images.get(getKey(channelImageIdx, timePoint));
        }
        if (im == null) return null;
        return im.getImage(); // read from disk if it has been written
    }

    @Override
    public Image openPreProcessedImage(int channelImageIdx, int timePoint, BoundingBox bounds) throws IOException {
        Image im = openPreProcessedImage(channelImageIdx, timePoint);
        if (im == null) return null;
        return im.crop(bounds);
    }

    @Override
    public Image openPreProcessedImagePlane(int z, int channelImageIdx, int timePoint) throws IOException {
        Image im = openPreProcessedImage(channelImageIdx, timePoint);
        if (im == null) return null;
        return im.getZPlane(z);
    }

    @Override
    public BlankMask getPreProcessedImageProperties(int channelImageIdx) throws IOException {
        DiskBackedImage im;
        synchronized (images) {
            im = images.entrySet().stream().filter(e -> e.getKey().key == channelImageIdx).map(Map.Entry::getValue).findAny().orElse(null);
        }
        if (im == null) return null;
        return new BlankMask(im.sizeX(), im.sizeY(), im.sizeZ(), 0, 0, 0, im.getScaleXY(), im.getScaleZ());
    }

    @Override
    @SuppressWarnings("unchecked")
    public void writePreProcessedImage(Image image, int channelImageIdx, int timePoint) throws IOException {
        if (image == null) return;
        if (image instanceof DiskBackedImage) image = ((DiskBackedImage) image).getImage(); // the image is managed by this DAO's manager
        DiskBackedImage dbi = manager.createDiskBackedImage(image, false, false); // not written: kept in memory until memory is needed
        DiskBackedImage old;
        synchronized (images) {
            old = images.put(getKey(channelImageIdx, timePoint), dbi);
        }
        if (old != null && old != dbi) manager.detach(old, true);
    }

    @Override
    public void deletePreProcessedImage(int channelImageIdx, int timePoint) throws IOException {
        DiskBackedImage old;
        synchronized (images) {
            old = images.remove(getKey(channelImageIdx, timePoint));
        }
        if (old != null) manager.detach(old, true);
    }

    @Override
    public boolean isEmpty() {
        synchronized (images) {
            return images.isEmpty();
        }
    }
}
