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

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.Position;
import bacmman.configuration.experiment.PreProcessedImageStorage;
import bacmman.configuration.experiment.ChannelImage;
import bacmman.data_structure.ProcessingTest;
import bacmman.data_structure.Processor;
import bacmman.data_structure.SegmentedObjectAccessor;
import bacmman.data_structure.dao.ImageDAO;
import bacmman.data_structure.dao.MemoryMasterDAO;
import bacmman.data_structure.dao.UUID;
import bacmman.data_structure.dao.ZarrImageDAO;
import bacmman.image.Image;
import bacmman.image.ImageByte;
import bacmman.image.io.ImageFormat;
import bacmman.image.io.ImageWriter;
import bacmman.plugins.PluginFactory;
import bacmman.plugins.plugins.transformations.SimpleTranslation;
import bacmman.processing.ImageTransformation;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileNotFoundException;

import static org.junit.Assert.*;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.fail;

/**
 * The pre-processing of a position ends with a flush of the pre-processed image storage
 * ({@link Processor#preProcessImages} -&gt; {@link Position#flushPreProcessedImages}): with the Zarr storage and a
 * multi-frame chunk layout, the frames of a chunk block are buffered in memory by {@link ZarrImageDAO} until the
 * block is complete or flushed. This test shows that the frames written during the pre-processing are all on disk
 * at the end: a new DAO instance (which has no write buffer) reads them back, through the storage and through the
 * position's image manager DAO.
 */
public class TestZarrPreProcessingFlush {
    @Rule
    public TemporaryFolder testFolder = new TemporaryFolder();

    @Test
    public void testPreProcessingFlushesBufferedFrames() throws Exception {
        // set-up XP (as ProcessingTest.preProcessingTest): 19 time points (blocks of 8: 0-7, 8-15, 16-18), 2 channels
        File daoFolder = testFolder.newFolder("TestZarrFlushDAOFolder");
        Experiment xp = new Experiment("test");
        xp.setPath(testFolder.getRoot().toPath()); // output folders are resolved against the dataset path (not the working directory)
        xp.setImportImageMethod(Experiment.IMPORT_METHOD.SINGLE_FILE);
        ChannelImage ci1 = xp.getChannelImages().createChildInstance();
        ChannelImage ci2 = xp.getChannelImages().createChildInstance();
        xp.getChannelImages().insert(ci1, ci2);
        xp.setOutputDirectory(daoFolder.getAbsolutePath());
        xp.setOutputImageDirectory(daoFolder.getAbsolutePath()); // default "Output" is relative to the working directory
        ImageByte[][] images = ProcessingTest.createDummyImagesTC(6, 5, 4, 19, 2);
        File folder = testFolder.newFolder("TestZarrFlushImages");
        ImageWriter.writeToFile(folder.getAbsolutePath(), "field1", ImageFormat.OMETIF, images);
        Processor.importFiles(xp, true, false, null, folder.getAbsolutePath());
        Position f = xp.getPosition(0);
        assertEquals("number of fields detected", 1, xp.getPositionCount());
        // Zarr storage with the Kymograph (slow disk) layout: 8 frames per chunk, default compression ZSTD
        PreProcessedImageStorage ppc = f.getPreProcessingChain().getPreProcessedImageStorage();
        ppc.setZarrStorage(true);
        ppc.setZarrChunkLayout(PreProcessedImageStorage.LAYOUT_KYMOGRAPH_SLOW_DISK);
        assertEquals(ZarrImageDAO.Compression.ZSTD, ppc.getZarrImageLayout().compression);
        assertEquals(8, ppc.getZarrImageLayout().framesPerChunk);
        PluginFactory.findPlugins("bacmman.plugins.plugins.transformations");
        f.getPreProcessingChain().addTransformation(0, null, new SimpleTranslation(1, 0, 0).setInterpolationScheme(ImageTransformation.InterpolationScheme.LINEAR));
        MemoryMasterDAO<String, ?> masterDAO = new MemoryMasterDAO<>(newObjectAccessor(), UUID.generator());
        masterDAO.setExperiment(xp, true);
        Processor.preProcessImages(masterDAO, 0.5);
        // every pre-processed frame is on disk: a new DAO instance (no write buffer) reads them back
        // (the pre-processed images are stored in the experiment's output IMAGE directory, not the output directory)
        ZarrImageDAO d = new ZarrImageDAO(f.getName(), xp.getOutputImageDirectory(), f::singleFrameChannel, () -> f.getFrameNumber(false), ppc.getZarrImageLayout());
        for (int c = 0; c < 2; ++c) {
            for (int t = 0; t < 19; ++t) {
                Image im = d.openPreProcessedImage(c, t);
                assertNotNull("frame " + t + " of channel " + c + " must be on disk at the end of the pre-processing", im);
                assertEquals(6, im.sizeX());
                assertEquals(5, im.sizeY());
            }
            try {
                d.openPreProcessedImage(c, 19);
                fail("expected FileNotFoundException for the frame out of range");
            } catch (FileNotFoundException e) { /* expected */ }
        }
        // and through the position's image manager DAO (DiskBackedImageManagerImageDAO)
        ImageDAO mgr = f.getImageDAO();
        assertNotNull(mgr.openPreProcessedImage(0, 5));
        // complete blocks are compressed once at write time: no read-modify-write during the pre-processing (no garbage)
        for (int c = 0; c < 2; ++c) {
            ZarrImageDAO.ArrayInfo info = d.loadInfo(d.channel(c), c);
            for (int s = 0; s < info.nShards; ++s) {
                File sf = d.shardFile(c, s);
                long sum = 0;
                try (java.nio.channels.FileChannel fch = java.nio.channels.FileChannel.open(sf.toPath(), java.nio.file.StandardOpenOption.READ)) {
                    byte[] idx = new byte[(int) info.indexBytes];
                    ZarrImageDAO.readFully(fch, idx, 0, idx.length, 0);
                    java.nio.ByteBuffer ib = java.nio.ByteBuffer.wrap(idx).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                    for (int k = 0; k < info.chunksPerShard; ++k) {
                        long len = ib.getLong(k*16+8);
                        if (ib.getLong(k*16)==-1L && len==-1L) continue;
                        sum += len;
                    }
                }
                assertEquals("channel "+c+" shard "+s+": index + chunks == file size (no garbage)", info.indexBytes + sum, sf.length());
            }
        }
        d.freeMemory();
    }

    /** re-running the pre-processing after a change of storage writes the selected format (the existing images of the
     * other format are deleted, the DAO does not fall back to them), and re-running it with Zarr starts from an empty
     * store: the shards hold no unused bytes of the previous run */
    @Test
    public void testPreProcessingAgainUsesSelectedStorageAndEmptyStore() throws Exception {
        Experiment xp = new Experiment("test");
        xp.setPath(testFolder.getRoot().toPath());
        xp.setImportImageMethod(Experiment.IMPORT_METHOD.SINGLE_FILE);
        ChannelImage ci1 = xp.getChannelImages().createChildInstance();
        ChannelImage ci2 = xp.getChannelImages().createChildInstance();
        xp.getChannelImages().insert(ci1, ci2);
        File daoFolder = testFolder.newFolder("TestZarrAgainDAOFolder");
        xp.setOutputDirectory(daoFolder.getAbsolutePath());
        xp.setOutputImageDirectory(daoFolder.getAbsolutePath());
        ImageByte[][] images = ProcessingTest.createDummyImagesTC(6, 5, 4, 19, 2);
        File folder = testFolder.newFolder("TestZarrAgainImages");
        ImageWriter.writeToFile(folder.getAbsolutePath(), "field1", ImageFormat.OMETIF, images);
        Processor.importFiles(xp, true, false, null, folder.getAbsolutePath());
        Position f = xp.getPosition(0);
        PluginFactory.findPlugins("bacmman.plugins.plugins.transformations");
        f.getPreProcessingChain().addTransformation(0, null, new SimpleTranslation(1, 0, 0).setInterpolationScheme(ImageTransformation.InterpolationScheme.LINEAR));
        MemoryMasterDAO<String, ?> masterDAO = new MemoryMasterDAO<>(newObjectAccessor(), UUID.generator());
        masterDAO.setExperiment(xp, true);
        File posDir = new File(xp.getOutputImageDirectory(), f.getName());
        // 1) TIFF
        Processor.preProcessImages(masterDAO, 0.5);
        assertTrue("TIFF images", new File(posDir, "pre_processed").isDirectory());
        Image tif5 = f.getImageDAO().openPreProcessedImage(1, 5).duplicate();
        // 2) Zarr selected: the pre-processing writes Zarr, the TIFF images are deleted
        PreProcessedImageStorage ppc = f.getPreProcessingChain().getPreProcessedImageStorage();
        ppc.setZarrStorage(true);
        ppc.setZarrChunkLayout(PreProcessedImageStorage.LAYOUT_KYMOGRAPH_SLOW_DISK);
        Processor.preProcessImages(masterDAO, 0.5);
        assertFalse("the TIFF images are deleted", new File(posDir, "pre_processed").exists());
        assertTrue("Zarr store", new File(posDir, ZarrImageDAO.STORE_DIR_NAME).isDirectory());
        assertTrue("the position reads the Zarr store", ((DiskBackedImageManagerImageDAO) f.getImageDAO()).getSourceImageDAO() instanceof ZarrImageDAO);
        assertArrayEquals("same pre-processed pixels", (byte[]) tif5.getPixelArray()[0], (byte[]) f.getImageDAO().openPreProcessedImage(1, 5).getPixelArray()[0]);
        // 3) again with Zarr: empty store first, no unused bytes in the shards
        Processor.preProcessImages(masterDAO, 0.5);
        f.freeMemoryImages(true, true);
        ZarrImageDAO d = new ZarrImageDAO(f.getName(), xp.getOutputImageDirectory(), f::singleFrameChannel, () -> f.getFrameNumber(false), ppc.getZarrImageLayout());
        for (int c = 0; c < 2; ++c) {
            ZarrImageDAO.ArrayInfo info = d.loadInfo(d.channel(c), c);
            for (int s = 0; s < info.nShards; ++s) {
                File sf = d.shardFile(c, s);
                long sum = 0;
                try (java.nio.channels.FileChannel fch = java.nio.channels.FileChannel.open(sf.toPath(), java.nio.file.StandardOpenOption.READ)) {
                    byte[] idx = new byte[(int) info.indexBytes];
                    ZarrImageDAO.readFully(fch, idx, 0, idx.length, 0);
                    java.nio.ByteBuffer ib = java.nio.ByteBuffer.wrap(idx).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                    for (int k = 0; k < info.chunksPerShard; ++k) {
                        long len = ib.getLong(k*16+8);
                        if (ib.getLong(k*16)==-1L && len==-1L) continue;
                        sum += len;
                    }
                }
                assertEquals("channel "+c+" shard "+s+": index + chunks == file size after a second pre-processing", info.indexBytes + sum, sf.length());
            }
            for (int t = 0; t < 19; ++t) assertNotNull(d.openPreProcessedImage(c, t));
        }
        assertArrayEquals((byte[]) tif5.getPixelArray()[0], (byte[]) d.openPreProcessedImage(1, 5).getPixelArray()[0]);
        d.freeMemory();
    }

    /** SegmentedObjectAccessor has a package-private constructor (bacmman.data_structure): instantiate it reflectively */
    private static SegmentedObjectAccessor newObjectAccessor() {
        try {
            java.lang.reflect.Constructor<SegmentedObjectAccessor> ctor = SegmentedObjectAccessor.class.getDeclaredConstructor();
            ctor.setAccessible(true);
            return ctor.newInstance();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
