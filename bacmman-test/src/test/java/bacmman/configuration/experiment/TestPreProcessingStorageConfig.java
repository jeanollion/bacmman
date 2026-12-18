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
package bacmman.configuration.experiment;

import bacmman.configuration.parameters.ChoosableParameter;

import bacmman.data_structure.dao.DiskBackedImageManagerImageDAO;
import bacmman.data_structure.dao.ImageDAO;
import bacmman.data_structure.dao.LocalTIFImageDAO;
import bacmman.data_structure.dao.ZarrImageDAO;
import bacmman.plugins.plugins.transformations.BackgroundAndShadingCorrection;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/**
 * Pre-processed image storage parameters, per position: TIFF by default, old chain configurations without the
 * "imageStorage" key load as TIFF, the dataset-level "imageStorage" key of the configurations saved by the previous
 * version is migrated to the template and to the positions, the Zarr parameters (chunk layout presets, compression,
 * frames per file) round trip through the configuration JSON and map to the expected {@link ZarrImageDAO.Layout},
 * the Custom layout starts from the previously selected preset (but a saved Custom configuration keeps its values),
 * and a change frees the images of the owning position only.
 */
public class TestPreProcessingStorageConfig {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private Experiment xp;

    @After
    public void tearDown() {
        if (xp != null) for (Position p : xp.getPositions()) p.freeMemoryImages(true, true);
    }

    /** an experiment with one detection channel and one active transformation in the template, so that the
     * positions use a real image DAO (not the bypass DAO) */
    private Experiment setUpExperiment() {
        xp = new Experiment("xp");
        xp.setOutputImageDirectory(folder.getRoot().getAbsolutePath());
        xp.getChannelImages().insert(xp.getChannelImages().createChildInstance("ch0"));
        xp.getPreProcessingTemplate().addTransformation(0, 0, null, new BackgroundAndShadingCorrection());
        return xp;
    }

    @Test
    public void testDefaultIsTIFF() {
        PreProcessedImageStorage ppc = new PreProcessedImageStorage();
        assertFalse("default storage must be TIFF", ppc.useZarrStorage());
        ZarrImageDAO.Layout def = ppc.getZarrImageLayout();
        assertEquals(1, def.framesPerChunk);   // KYMOGRAPH preset
        assertEquals(0, def.chunkHeight);
        assertEquals(16, def.chunkWidth);
        assertEquals(0, def.framesPerFile);
        assertEquals(ZarrImageDAO.Compression.ZSTD, def.compression); // zstd 3 by default
        assertEquals(3, def.compressionLevel);
    }

    @Test
    public void testLegacyChainJSONLoadsAsTIFF() {
        // chain JSON written before the storage parameter existed (no "imageStorage" key): TIFF default
        Experiment xp1 = setUpExperiment();
        xp1.getPreProcessingTemplate().getPreProcessedImageStorage().setZarrStorage(true);
        JSONObject json = xp1.toJSONEntry();
        assertTrue("the chain JSON contains the storage", ((JSONObject) json.get("template")).containsKey("imageStorage"));
        ((JSONObject) json.get("template")).remove("imageStorage"); // configuration written before this parameter existed
        Experiment xp2 = new Experiment("xp");
        xp2.initFromJSONEntry(json);
        PreProcessedImageStorage storage = xp2.getPreProcessingTemplate().getPreProcessedImageStorage();
        assertFalse(storage.useZarrStorage());
        assertEquals(ZarrImageDAO.Compression.ZSTD, storage.getZarrImageLayout().compression);
    }

    @Test
    public void testStorageIsPerPositionAndCopiedFromTemplate() {
        Experiment xp1 = setUpExperiment();
        // the storage is part of the pre-processing template (chain JSON), round trips through the Experiment JSON
        xp1.getPreProcessingTemplate().getPreProcessedImageStorage().setZarrStorage(true);
        xp1.getPreProcessingTemplate().getPreProcessedImageStorage().zarrChunkLayout.setSelectedItem(PreProcessedImageStorage.LAYOUT_TILES);
        JSONObject json = xp1.toJSONEntry();
        assertFalse("the storage is no longer a top level Experiment key", json.containsKey("imageStorage"));
        assertTrue("the template chain JSON contains the storage", ((JSONObject) json.get("template")).containsKey("imageStorage"));
        Experiment xp2 = new Experiment("xp");
        xp2.initFromJSONEntry(json);
        PreProcessedImageStorage templateStorage = xp2.getPreProcessingTemplate().getPreProcessedImageStorage();
        assertTrue(templateStorage.useZarrStorage());
        assertEquals(128, templateStorage.getZarrImageLayout().chunkWidth);
        assertTrue(templateStorage.sameContent(xp1.getPreProcessingTemplate().getPreProcessedImageStorage()));
        assertTrue(xp1.duplicate().getPreProcessingTemplate().getPreProcessedImageStorage().useZarrStorage());
        // the template -> position copy carries the storage
        Position p1 = xp2.createPosition("p1");
        assertTrue("the position chain carries the template storage", p1.getPreProcessingChain().getPreProcessedImageStorage().useZarrStorage());
        assertEquals(128, p1.getPreProcessingChain().getPreProcessedImageStorage().getZarrImageLayout().chunkWidth);
        // a later template change is not propagated to the existing position (the copy happens at creation / via the copy actions)
        xp2.getPreProcessingTemplate().getPreProcessedImageStorage().setZarrStorage(false);
        assertTrue("the existing position keeps its own storage", p1.getPreProcessingChain().getPreProcessedImageStorage().useZarrStorage());
        assertFalse("a new position gets the new template storage", xp2.createPosition("p2").getPreProcessingChain().getPreProcessedImageStorage().useZarrStorage());
        // the storage is also copied with the position (Position.duplicate copies the chain content)
        Position p1b = p1.duplicate();
        assertTrue("the duplicated position keeps the storage", p1b.getPreProcessingChain().getPreProcessedImageStorage().useZarrStorage());
        assertEquals(128, p1b.getPreProcessingChain().getPreProcessedImageStorage().getZarrImageLayout().chunkWidth);
    }

    @Test
    public void testPositionsCanHaveDifferentStorages() {
        Experiment xp1 = setUpExperiment(); // template: TIFF
        Position pA = xp1.createPosition("A");
        Position pB = xp1.createPosition("B");
        pB.getPreProcessingChain().getPreProcessedImageStorage().setZarrStorage(true); // B only: Zarr
        ImageDAO sourceA = ((DiskBackedImageManagerImageDAO) pA.getImageDAO()).getSourceImageDAO();
        ImageDAO sourceB = ((DiskBackedImageManagerImageDAO) pB.getImageDAO()).getSourceImageDAO();
        assertTrue("position A (TIFF) reads from a TIFF DAO (was " + sourceA.getClass().getSimpleName() + ")", sourceA instanceof LocalTIFImageDAO);
        assertTrue("position B (Zarr) reads from a Zarr DAO (was " + sourceB.getClass().getSimpleName() + ")", sourceB instanceof ZarrImageDAO);
    }

    @Test
    public void testLegacyDatasetImageStorageMigratedToTemplateAndPositions() {
        Experiment xp1 = setUpExperiment();
        xp1.getPreProcessingTemplate().getPreProcessedImageStorage().setZarrStorage(true);
        Position p1 = xp1.createPosition("p1");
        Position p2 = xp1.createPosition("p2");
        // the legacy dataset level storage: Zarr, kymograph slow disk layout (8 frames per chunk, compression ZSTD)
        PreProcessedImageStorage legacy = new PreProcessedImageStorage();
        legacy.setZarrStorage(true);
        legacy.zarrChunkLayout.setSelectedItem(PreProcessedImageStorage.LAYOUT_KYMOGRAPH_SLOW_DISK);
        // rewrite the configuration as saved by the version that stored the storage at the dataset level:
        // top level "imageStorage" key, chain JSONs without their own key
        JSONObject json = xp1.toJSONEntry();
        ((JSONObject) json.get("template")).remove("imageStorage");
        JSONArray positions = (JSONArray) json.get("positions");
        for (Object o : positions) ((JSONObject) ((JSONObject) o).get("preProcessingChain")).remove("imageStorage");
        json.put("imageStorage", legacy.toJSONEntry());
        Experiment xp2 = new Experiment("xp");
        xp2.initFromJSONEntry(json);
        for (PreProcessedImageStorage s : new PreProcessedImageStorage[]{
                xp2.getPreProcessingTemplate().getPreProcessedImageStorage(),
                xp2.getPosition("p1").getPreProcessingChain().getPreProcessedImageStorage(),
                xp2.getPosition("p2").getPreProcessingChain().getPreProcessedImageStorage()}) {
            assertTrue("the legacy storage is migrated to the template and to the positions", s.useZarrStorage());
            ZarrImageDAO.Layout l = s.getZarrImageLayout();
            assertEquals(8, l.framesPerChunk);
            assertEquals(ZarrImageDAO.Compression.ZSTD, l.compression); // compression is supported with 8 frames per chunk
        }
        // a chain saved with its own "imageStorage" key keeps its own setting (the legacy key is not applied to it)
        Experiment xp3 = setUpExperiment();
        Position p3 = xp3.createPosition("p3");
        p3.getPreProcessingChain().getPreProcessedImageStorage().setZarrStorage(true);
        p3.getPreProcessingChain().getPreProcessedImageStorage().zarrChunkLayout.setSelectedItem(PreProcessedImageStorage.LAYOUT_TILES);
        JSONObject json3 = xp3.toJSONEntry();
        ((JSONObject) json3.get("template")).remove("imageStorage"); // only p3 has its own setting
        json3.put("imageStorage", legacy.toJSONEntry());
        Experiment xp4 = new Experiment("xp");
        xp4.initFromJSONEntry(json3);
        assertTrue("the position without its own key is migrated", xp4.getPosition("p3").getPreProcessingChain().getPreProcessedImageStorage().useZarrStorage());
        assertEquals(128, xp4.getPosition("p3").getPreProcessingChain().getPreProcessedImageStorage().getZarrImageLayout().chunkWidth);
        assertTrue("the template is migrated", xp4.getPreProcessingTemplate().getPreProcessedImageStorage().useZarrStorage());
        assertEquals(8, xp4.getPreProcessingTemplate().getPreProcessedImageStorage().getZarrImageLayout().framesPerChunk);
    }

    @Test
    public void testChangeFreesTheOwnPositionImagesOnly() {
        Experiment xp1 = setUpExperiment();
        Position pA = xp1.createPosition("A");
        Position pB = xp1.createPosition("B");
        ImageDAO daoA = pA.getImageDAO();
        ImageDAO daoB = pB.getImageDAO();
        // changing the storage of position A frees the images of A only (the listener resolves the position
        // from the parameter passed to it, not from the storage instance)
        pA.getPreProcessingChain().getPreProcessedImageStorage().setZarrStorage(true);
        assertNotSame("the image DAO of position A is re-created", daoA, pA.getImageDAO());
        assertSame("the image DAO of position B is untouched", daoB, pB.getImageDAO());
        // changing the template frees nothing (and must not fail)
        xp1.getPreProcessingTemplate().getPreProcessedImageStorage().setZarrStorage(true);
        assertSame("the image DAO of position B is untouched by a template change", daoB, pB.getImageDAO());
    }

    @Test
    public void testCustomLayoutStartsFromPreviousPreset() {
        // Tiles -> Custom: 1 x 128 x 128
        PreProcessedImageStorage ppc = new PreProcessedImageStorage();
        ppc.zarrChunkLayout.setSelectedItem(PreProcessedImageStorage.LAYOUT_TILES);
        ppc.zarrChunkLayout.setSelectedItem(PreProcessedImageStorage.LAYOUT_CUSTOM);
        assertEquals(1, ppc.zarrFramesPerChunk.getValue().intValue());
        assertEquals(128, ppc.zarrChunkHeight.getValue().intValue());
        assertEquals(128, ppc.zarrChunkWidth.getValue().intValue());
        // Kymograph (slow disk) -> Custom: 8 x full height x 16, compression ZSTD stays (compression is supported)
        PreProcessedImageStorage ppc2 = new PreProcessedImageStorage();
        ppc2.zarrChunkLayout.setSelectedItem(PreProcessedImageStorage.LAYOUT_KYMOGRAPH_SLOW_DISK);
        assertEquals(PreProcessedImageStorage.COMPRESSION_ZSTD, ppc2.zarrCompression.getSelectedItem());
        ppc2.zarrChunkLayout.setSelectedItem(PreProcessedImageStorage.LAYOUT_CUSTOM);
        assertEquals(8, ppc2.zarrFramesPerChunk.getValue().intValue());
        assertEquals(0, ppc2.zarrChunkHeight.getValue().intValue());
        assertEquals(16, ppc2.zarrChunkWidth.getValue().intValue());
        assertEquals(PreProcessedImageStorage.COMPRESSION_ZSTD, ppc2.zarrCompression.getSelectedItem());
        // a saved Custom configuration keeps its values: loaded from JSON, copied with setContentFrom, duplicated
        PreProcessedImageStorage src = new PreProcessedImageStorage();
        src.imageStorageFormat.setSelectedItem(PreProcessedImageStorage.STORAGE_ZARR);
        src.zarrChunkLayout.setSelectedItem(PreProcessedImageStorage.LAYOUT_CUSTOM);
        src.zarrFramesPerChunk.setValue(3L);
        src.zarrChunkHeight.setValue(5L);
        src.zarrChunkWidth.setValue(7L);
        PreProcessedImageStorage loaded = new PreProcessedImageStorage();
        loaded.initFromJSONEntry(src.toJSONEntry());
        assertEquals("a Custom configuration loaded from JSON keeps its saved values", 3, loaded.zarrFramesPerChunk.getValue().intValue());
        assertEquals(5, loaded.zarrChunkHeight.getValue().intValue());
        assertEquals(7, loaded.zarrChunkWidth.getValue().intValue());
        PreProcessedImageStorage copied = new PreProcessedImageStorage();
        copied.setContentFrom(src);
        assertEquals("a Custom configuration copied with setContentFrom keeps its saved values", 3, copied.zarrFramesPerChunk.getValue().intValue());
        assertEquals(5, copied.zarrChunkHeight.getValue().intValue());
        assertEquals(7, copied.zarrChunkWidth.getValue().intValue());
        PreProcessedImageStorage dup = src.duplicate();
        assertEquals(3, dup.zarrFramesPerChunk.getValue().intValue());
        assertEquals(5, dup.zarrChunkHeight.getValue().intValue());
        assertEquals(7, dup.zarrChunkWidth.getValue().intValue());
    }

    /** layouts with more than one frame per chunk are valid without compression (the compression parameter used to be always invalid) */
    /** compression is supported with more than one frame per chunk: the slow-disk preset keeps the default
     * compression (ZSTD) and a custom layout with several frames per chunk accepts any compression */
    @Test
    public void testMultiFrameLayoutAllowsCompression() {
        PreProcessedImageStorage ppc = new PreProcessedImageStorage();
        ppc.setZarrStorage(true);
        ppc.zarrChunkLayout.setSelectedItem(PreProcessedImageStorage.LAYOUT_KYMOGRAPH_SLOW_DISK);
        // the slow-disk preset keeps the default compression (ZSTD) with 8 frames per chunk
        assertEquals(PreProcessedImageStorage.COMPRESSION_ZSTD, ppc.zarrCompression.getSelectedItem());
        assertTrue("compression ZSTD with 8 frames per chunk", ppc.zarrCompression.isValid());
        assertTrue(ppc.zarrFramesPerChunk.isValid());
        assertTrue(ppc.isValid());
        ppc.zarrCompression.setSelectedItem(PreProcessedImageStorage.COMPRESSION_GZIP);
        assertTrue("compression GZIP with 8 frames per chunk", ppc.zarrCompression.isValid());
        assertTrue(ppc.isValid());
        ppc.zarrChunkLayout.setSelectedItem(PreProcessedImageStorage.LAYOUT_CUSTOM);
        ppc.zarrFramesPerChunk.setValue(4L);
        assertTrue("compression with 4 frames per chunk (custom)", ppc.zarrCompression.isValid());
        assertTrue(ppc.isValid());
        ppc.zarrCompression.setSelectedItem(PreProcessedImageStorage.COMPRESSION_NONE);
        assertTrue("compression NONE with 4 frames per chunk (custom)", ppc.zarrCompression.isValid());
        assertTrue(ppc.isValid());
    }

    @Test
    public void testChunkLayoutHintMentionsAllPresets() {
        PreProcessedImageStorage ppc = new PreProcessedImageStorage();
        assertNotNull(ppc.zarrChunkLayout.getHintText());
        // the tool tip shows the hint of the parameter followed by the list of the choice hints
        String hint = ChoosableParameter.getChoiceHintList(ppc.zarrChunkLayout);
        assertNotNull(hint);
        for (String preset : new String[]{PreProcessedImageStorage.LAYOUT_KYMOGRAPH, PreProcessedImageStorage.LAYOUT_KYMOGRAPH_SLOW_DISK,
                PreProcessedImageStorage.LAYOUT_TILES, PreProcessedImageStorage.LAYOUT_FRAME, PreProcessedImageStorage.LAYOUT_CUSTOM})
            assertTrue("the chunk layout hint must describe " + preset + ": " + hint, hint.contains(preset));
        // the chunk shapes of the presets are mentioned (frames x height x width)
        assertTrue(hint.contains("1 x full height x 16"));
        assertTrue(hint.contains("8 x full height x 16"));
        assertTrue(hint.contains("1 x 128 x 128"));
        assertTrue(hint.contains("full width"));
        // the per item choice hints are consistent with the hint
        assertEquals("1 x full height x 16: microchannel kymographs / narrow full-height regions, best on SSD", ppc.zarrChunkLayout.getChoiceHint(PreProcessedImageStorage.LAYOUT_KYMOGRAPH));
        assertTrue(ppc.zarrChunkLayout.getChoiceHint(PreProcessedImageStorage.LAYOUT_KYMOGRAPH_SLOW_DISK).contains("hard disk"));
        assertFalse("the slow-disk preset no longer requires Compression = NONE", ppc.zarrChunkLayout.getChoiceHint(PreProcessedImageStorage.LAYOUT_KYMOGRAPH_SLOW_DISK).contains("NONE"));
        assertTrue(ppc.zarrChunkLayout.getChoiceHint(PreProcessedImageStorage.LAYOUT_TILES).startsWith("1 x 128 x 128"));
        assertTrue(ppc.zarrChunkLayout.getChoiceHint(PreProcessedImageStorage.LAYOUT_FRAME).contains("whole frames only"));
        assertTrue(ppc.zarrChunkLayout.getChoiceHint(PreProcessedImageStorage.LAYOUT_CUSTOM).contains("previously selected preset"));
        // the format hint mentions the folder names and the conversion action
        String formatHint = ppc.imageStorageFormat.getHintText();
        String formatChoices = ChoosableParameter.getChoiceHintList(ppc.imageStorageFormat);
        assertTrue(formatChoices.contains("&lt;position&gt;/pre_processed.zarr"));
        assertTrue(formatChoices.contains("&lt;position&gt;/pre_processed "));
        assertFalse("raw angle brackets are swallowed by the HTML tool tip", formatChoices.contains("<position>"));
        assertTrue(formatHint.contains("Convert Pre-processed Images to Selected Storage"));
    }

    @Test
    public void testZarrParametersRoundTrip() {
        PreProcessedImageStorage ppc = new PreProcessedImageStorage();
        ppc.imageStorageFormat.setSelectedItem(PreProcessedImageStorage.STORAGE_ZARR);
        ppc.zarrChunkLayout.setSelectedItem(PreProcessedImageStorage.LAYOUT_CUSTOM);
        ppc.zarrFramesPerChunk.setValue(3L);
        ppc.zarrChunkHeight.setValue(5L);
        ppc.zarrChunkWidth.setValue(7L);
        ppc.zarrFramesPerFile.setValue(4L);
        // the custom layout with 3 frames per chunk keeps the default compression (ZSTD): compression is supported
        assertEquals(PreProcessedImageStorage.COMPRESSION_ZSTD, ppc.zarrCompression.getSelectedItem());
        assertTrue(ppc.zarrCompression.isValid());
        ZarrImageDAO.Layout l = ppc.getZarrImageLayout();
        assertEquals(3, l.framesPerChunk);
        assertEquals(5, l.chunkHeight);
        assertEquals(7, l.chunkWidth);
        assertEquals(4, l.framesPerFile);
        assertEquals(ZarrImageDAO.Compression.ZSTD, l.compression);
        // round trip through JSON
        PreProcessedImageStorage ppc3 = new PreProcessedImageStorage();
        ppc3.initFromJSONEntry(ppc.toJSONEntry());
        assertTrue(ppc3.useZarrStorage());
        assertEquals(PreProcessedImageStorage.LAYOUT_CUSTOM, ppc3.zarrChunkLayout.getSelectedItem());
        assertEquals(3, ppc3.zarrFramesPerChunk.getValue().intValue());
        assertEquals(5, ppc3.zarrChunkHeight.getValue().intValue());
        assertEquals(7, ppc3.zarrChunkWidth.getValue().intValue());
        assertEquals(4, ppc3.zarrFramesPerFile.getValue().intValue());
        ZarrImageDAO.Layout l3 = ppc3.getZarrImageLayout();
        assertEquals(3, l3.framesPerChunk);
        assertEquals(5, l3.chunkHeight);
        assertEquals(7, l3.chunkWidth);
        assertEquals(4, l3.framesPerFile);
        assertEquals(ZarrImageDAO.Compression.ZSTD, l3.compression);
        // compression with more than one frame per chunk is valid (the frames of a chunk block are buffered)
        ppc.zarrCompression.setSelectedItem(PreProcessedImageStorage.COMPRESSION_ZSTD);
        ppc.zarrZstdLevel.setValue(5L);
        assertTrue(ppc.zarrCompression.isValid());
        assertTrue(ppc.zarrFramesPerChunk.isValid());
        ZarrImageDAO.Layout l4 = ppc.getZarrImageLayout();
        assertEquals(ZarrImageDAO.Compression.ZSTD, l4.compression);
        assertEquals(5, l4.compressionLevel);
        PreProcessedImageStorage ppc5 = new PreProcessedImageStorage();
        ppc5.initFromJSONEntry(ppc.toJSONEntry());
        assertEquals(PreProcessedImageStorage.COMPRESSION_ZSTD, ppc5.zarrCompression.getSelectedItem());
        assertEquals(5, ppc5.zarrZstdLevel.getValue().intValue());
        // gzip level round trips (with one frame per chunk)
        ppc.zarrChunkLayout.setSelectedItem(PreProcessedImageStorage.LAYOUT_KYMOGRAPH);
        ppc.zarrCompression.setSelectedItem(PreProcessedImageStorage.COMPRESSION_GZIP);
        ppc.zarrGzipLevel.setValue(9L);
        PreProcessedImageStorage ppc4 = new PreProcessedImageStorage();
        ppc4.initFromJSONEntry(ppc.toJSONEntry());
        assertEquals(PreProcessedImageStorage.COMPRESSION_GZIP, ppc4.zarrCompression.getSelectedItem());
        assertEquals(9, ppc4.zarrGzipLevel.getValue().intValue());
        assertEquals(ZarrImageDAO.Compression.GZIP, ppc4.getZarrImageLayout().compression);
        assertEquals(9, ppc4.getZarrImageLayout().compressionLevel);
    }

    @Test
    public void testPresetChunkShapes() {
        PreProcessedImageStorage ppc = new PreProcessedImageStorage();
        ppc.imageStorageFormat.setSelectedItem(PreProcessedImageStorage.STORAGE_ZARR);
        ppc.zarrChunkLayout.setSelectedItem(PreProcessedImageStorage.LAYOUT_KYMOGRAPH);
        ZarrImageDAO.Layout k = ppc.getZarrImageLayout();
        assertEquals(1, k.framesPerChunk); assertEquals(0, k.chunkHeight); assertEquals(16, k.chunkWidth);
        ppc.zarrChunkLayout.setSelectedItem(PreProcessedImageStorage.LAYOUT_KYMOGRAPH_SLOW_DISK);
        ZarrImageDAO.Layout ks = ppc.getZarrImageLayout(); // the slow disk preset keeps the default compression (ZSTD)
        assertEquals(ZarrImageDAO.Compression.ZSTD, ks.compression);
        assertEquals(8, ks.framesPerChunk); assertEquals(0, ks.chunkHeight); assertEquals(16, ks.chunkWidth);
        ppc.zarrChunkLayout.setSelectedItem(PreProcessedImageStorage.LAYOUT_TILES);
        ZarrImageDAO.Layout t = ppc.getZarrImageLayout();
        assertEquals(1, t.framesPerChunk); assertEquals(128, t.chunkHeight); assertEquals(128, t.chunkWidth);
        ppc.zarrChunkLayout.setSelectedItem(PreProcessedImageStorage.LAYOUT_FRAME);
        ZarrImageDAO.Layout f = ppc.getZarrImageLayout();
        assertEquals(1, f.framesPerChunk); assertEquals(0, f.chunkHeight); assertEquals(0, f.chunkWidth);
        assertEquals(1, ppc.effectiveZarrFramesPerChunk());
    }

    @Test
    public void testTIFFStorageHidesZarrParametersInJSON() {
        // with TIFF selected (default), no Zarr parameter is stored: old configurations keep loading
        PreProcessedImageStorage ppc = new PreProcessedImageStorage();
        String s = String.valueOf(ppc.toJSONEntry());
        assertFalse("Zarr parameters must not be stored while TIFF is selected: " + s, s.contains("Chunk layout"));
        assertFalse(s.contains("Frames per file"));
    }
}