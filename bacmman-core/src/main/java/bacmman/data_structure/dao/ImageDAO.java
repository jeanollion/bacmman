/* 
 * Copyright (C) 2018 Jean Ollion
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

import bacmman.image.BlankMask;
import bacmman.image.BoundingBox;
import bacmman.image.Image;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.function.IntUnaryOperator;

/**
 *
 * @author Jean Ollion
 */
public interface ImageDAO {
    void freeMemory();
    void eraseAll();
    String getImageExtension();
    Image openPreProcessedImage(int channelImageIdx, int timePoint) throws IOException;
    Image openPreProcessedImage(int channelImageIdx, int timePoint, BoundingBox bounds) throws IOException;
    Image openPreProcessedImagePlane(int z, int channelImageIdx, int timePoint) throws IOException;
    BlankMask getPreProcessedImageProperties(int channelImageIdx) throws IOException;
    void writePreProcessedImage(Image image, int channelImageIdx, int timePoint) throws IOException;
    void deletePreProcessedImage(int channelImageIdx, int timePoint) throws IOException;

    /**
     * Tile size {x, y, z} aligned with the storage chunks of the pre-processed images of a channel, in which
     * regions can be read efficiently (only the chunks intersecting the region are read). null (default):
     * reading a region costs about as much as reading the whole frame (frames are loaded whole).
     * The storage decides; implementations that cannot read subsets efficiently keep the default.
     * @param channelImageIdx index of the channel image
     * @return tile dimensions {x, y, z}, or null if regions are not read more efficiently than whole frames
     */
    default int[] getPartialReadTileSize(int channelImageIdx) {
        return null;
    }

    /**
     * Empty image (Image.copyType semantics: same class, same encoding parameters — per-frame scale / offset of the
     * encoded types — and same calibration) of the pre-processed frame, without reading any pixel. Used to build
     * lazy disk-backed images whose content is loaded tile by tile from the store.
     * @param channelImageIdx index of the channel image
     * @param timePoint index of the frame (or channel frame number for single-frame channels)
     * @return an empty image of the frame type, or null if the frame does not exist (not written / missing)
     */
    default Image getPreProcessedImageType(int channelImageIdx, int timePoint) throws IOException {
        return null;
    }

    boolean isEmpty();

    /**
     * Write to durable storage the pre-processed images the DAO holds in a write buffer (frames of an incomplete
     * chunk block, e.g. the compressed multi-frame chunks of {@link ZarrImageDAO}). Default: nothing is buffered.
     * Called when the pre-processing of a position ends and before the stored images are read back by another DAO
     * instance (e.g. after a store swap); incomplete blocks are written with the fill value for the frames not
     * yet written (they are not reported as written and are completed later by read-modify-write).
     * @throws IOException if a buffered block could not be written
     */
    default void flush() throws IOException {
    }

    /**
     * Copy the pre-processed images of a position from one ImageDAO to another (e.g. to convert a position
     * between storage formats, in either direction): for each channel, every source frame that exists is
     * read and written to the target at the mapped frame number. Frames missing in the source are skipped.
     * @param nChannels number of channels to copy
     * @param nFrames number of source frames to consider (per channel; 1 for single-frame channels)
     * @param sourceFrameToTargetFrame maps a source frame index to the target frame index (identity for
     * equivalent layouts)
     */
    static void copyPreProcessedImages(ImageDAO source, ImageDAO target, int nChannels, int nFrames, IntUnaryOperator sourceFrameToTargetFrame) throws IOException {
        for (int c = 0; c < nChannels; ++c) {
            for (int s = 0; s < nFrames; ++s) {
                Image image;
                try {
                    image = source.openPreProcessedImage(c, s);
                } catch (FileNotFoundException e) {
                    continue; // frame not written in the source
                }
                target.writePreProcessedImage(image, c, sourceFrameToTargetFrame.applyAsInt(s));
            }
        }
        target.flush(); // frames held in a write buffer of the target must be on disk (e.g. after a store swap)
    }
}
