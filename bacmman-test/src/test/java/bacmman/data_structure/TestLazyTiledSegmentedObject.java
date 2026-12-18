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
package bacmman.data_structure;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.Position;
import bacmman.configuration.experiment.Structure;
import bacmman.data_structure.dao.DiskBackedImageManagerImageDAO;
import bacmman.data_structure.dao.ImageDAO;
import bacmman.data_structure.dao.MemoryMasterDAO;
import bacmman.data_structure.dao.ObjectDAO;
import bacmman.data_structure.dao.UUID;
import bacmman.data_structure.dao.ZarrImageDAO;
import bacmman.image.BoundingBox;
import bacmman.image.BlankMask;
import bacmman.image.Image;
import bacmman.image.ImageShort;
import bacmman.image.LazyTiledImage;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Random;

import static org.junit.Assert.*;

/**
 * SegmentedObject level of the lazy tiled pre-processed images: with a Zarr storage whose chunks are smaller
 * than the frame, the root raw image of a frame is a LazyTiledImage and the raw image of a child object is the
 * crop of the full frame, with the root having loaded fewer bytes than the full frame.
 */
public class TestLazyTiledSegmentedObject {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private static ImageShort makeShort(int X, int Y, int Z, String name, long seed) {
        ImageShort im = new ImageShort(name, X, Y, Z);
        Random r = new Random(seed);
        for (int z = 0; z < Z; ++z) for (int y = 0; y < Y; ++y) for (int x = 0; x < X; ++x) im.setPixel(x, y, z, r.nextInt(30000));
        im.setCalibration(0.065, 0.3);
        return im;
    }

    @Test
    public void testRootRawImageIsLazyAndChildCropsIt() throws IOException {
        Experiment xp = new Experiment("lazyXP", new Structure("cells"));
        xp.setOutputImageDirectory(folder.getRoot().getAbsolutePath());
        xp.getPreProcessingTemplate().getPreProcessedImageStorage().setZarrStorage(true); // default layout: kymograph (full height, 16 columns wide chunks)
        String posName = "p";
        Position position = xp.createPosition(posName);
        int X = 200, Y = 200, Z = 2;
        ZarrImageDAO zarrDAO = new ZarrImageDAO(posName, xp.getOutputImageDirectory(), i -> false, () -> 4, xp.getPreProcessingTemplate().getPreProcessedImageStorage().getZarrImageLayout());
        ImageShort frame = makeShort(X, Y, Z, "raw", 61);
        zarrDAO.writePreProcessedImage(frame, 0, 0);
        zarrDAO.freeMemory(); // the position reads the frames through its own DAO instance
        MemoryMasterDAO<String, ?> mDAO = new MemoryMasterDAO<>(new SegmentedObjectAccessor(), UUID.generator());
        mDAO.setExperiment(xp, true);
        ObjectDAO dao = mDAO.getDao(posName);
        try {
            SegmentedObject root = new SegmentedObject(0, new BlankMask(X, Y, Z), dao);
            root.setChildren(new ArrayList<>(), 0);
            SegmentedObject child = new SegmentedObject(0, 0, 0, new Region(new BlankMask(10, 10, Z), 1, false), root);
            root.setChildren(new ArrayList<>(Arrays.asList(child)), 0);

            Image rootImage = root.getRawImageByChannel(0);
            assertNotNull("root raw image", rootImage);
            assertTrue("the root raw image is a lazy tiled image", rootImage instanceof LazyTiledImage);
            Image childImage = child.getRawImageByChannel(0);
            assertNotNull("child raw image", childImage);
            BoundingBox bb = child.getRelativeBoundingBox(root);
            Image expected = frame.crop(bb);
            assertEquals("child raw image class", expected.getClass(), childImage.getClass());
            assertTrue("child raw image encoding", Image.sameEncoding(expected, childImage));
            assertEquals("child raw image xMin", expected.getBoundingBox().xMin(), childImage.getBoundingBox().xMin());
            assertEquals("child raw image xMax", expected.getBoundingBox().xMax(), childImage.getBoundingBox().xMax());
            assertEquals("child raw image yMin", expected.getBoundingBox().yMin(), childImage.getBoundingBox().yMin());
            assertEquals("child raw image yMax", expected.getBoundingBox().yMax(), childImage.getBoundingBox().yMax());
            assertEquals("child raw image zMin", expected.getBoundingBox().zMin(), childImage.getBoundingBox().zMin());
            assertEquals("child raw image zMax", expected.getBoundingBox().zMax(), childImage.getBoundingBox().zMax());
            // SegmentedObject.getRawImageByChannel sets the calibration of the image to the position scale
            assertEquals("child raw image scaleXY", position.getScaleXY(), childImage.getScaleXY(), 0);
            assertEquals("child raw image scaleZ", position.getScaleZ(), childImage.getScaleZ(), 0);
            assertArrayPixels("the child raw image is the crop of the full frame", expected.getPixelArray(), childImage.getPixelArray());
            long fullBytes = (long) X * Y * Z * 2; // ImageShort
            assertTrue("the root has loaded fewer bytes than the full frame (" + ((LazyTiledImage) rootImage).usedHeapMemory() + " >= " + fullBytes + ")",
                    ((LazyTiledImage) rootImage).usedHeapMemory() < fullBytes);
            // the image DAO of the position is the manager wrapping the Zarr store
            ImageDAO positionDAO = position.getImageDAO();
            assertTrue("position image DAO", positionDAO instanceof DiskBackedImageManagerImageDAO);
            assertSame("the root image belongs to the position manager",
                    ((LazyTiledImage) rootImage).getManager(), ((DiskBackedImageManagerImageDAO) positionDAO));
        } finally {
            position.freeMemoryImages(true, true); // close the manager of the position
        }
    }

    private static void assertArrayPixels(String msg, Object[] expected, Object[] actual) {
        assertEquals(msg + ": planes", expected.length, actual.length);
        for (int z = 0; z < expected.length; ++z) {
            if (expected[z] instanceof short[]) assertTrue(msg + ": plane " + z, Arrays.equals((short[]) expected[z], (short[]) actual[z]));
            else fail(msg + ": unsupported plane type " + actual[z].getClass());
        }
    }
}