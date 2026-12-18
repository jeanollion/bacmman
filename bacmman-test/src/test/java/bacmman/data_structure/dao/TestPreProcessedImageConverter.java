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
import bacmman.configuration.experiment.Structure;
import bacmman.data_structure.image_container.MultipleImageContainerSingleFile;
import bacmman.image.Image;
import bacmman.image.ImageFloat16Scale;
import bacmman.image.ImageShort;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * Conversion of the stored pre-processed images of a position between TIFF and Zarr storage
 * ({@link PreProcessedImageConverter}): TIFF -&gt; Zarr (kymograph, ZSTD) -&gt; Zarr with another layout
 * (tiles, no compression) -&gt; TIFF, with verification through the image DAO of the position at every step,
 * no-op when the images are already in the target format, single-frame channels and failure paths (the source
 * is kept untouched, no partial target is left).
 */
public class TestPreProcessedImageConverter {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private static final double PIXEL_SIZE = 0.065;
    private static final double Z_SIZE = 0.3;
    private static final int X = 16, Y = 12; // one kymograph chunk (16 columns) and one tile chunk (128) cover the frame: plain reads

    private Experiment xp;
    private Position position;
    private final Map<String, Image> originals = new HashMap<>(); // "c:t" -> image, frames that exist in the source
    private final Map<String, Boolean> missing = new HashMap<>(); // "c:t" -> frames that must stay missing

    private void setUpPosition() throws IOException {
        xp = new Experiment("convXP", new Structure("cells"));
        xp.setOutputImageDirectory(folder.getRoot().getAbsolutePath());
        xp.getChannelImages().insert(xp.getChannelImages().createChildInstance("ch0"));
        xp.getChannelImages().insert(xp.getChannelImages().createChildInstance("ch1"));
        position = xp.createPosition("p0");
        // the input file is never read by the conversion: the frame number comes from the container parameters
        position.setImages(new MultipleImageContainerSingleFile("p0", new File(folder.getRoot(), "input001.tif").getAbsolutePath(), 0, 3, 2, 1, PIXEL_SIZE, Z_SIZE, false));
        assertEquals("the position has 3 frames", 3, position.getFrameNumber(false));
    }

    @After
    public void tearDown() {
        if (position != null) position.freeMemoryImages(true, true);
    }

    // ------------------------------------------------------------------ image factories

    private ImageShort makeShort(int frame) {
        ImageShort im = new ImageShort("short_t" + frame, X, Y, 1);
        Random r = new Random(100 + frame);
        for (int y = 0; y < Y; ++y) for (int x = 0; x < X; ++x) im.setPixel(x, y, 0, r.nextInt(30000));
        im.setCalibration(PIXEL_SIZE, Z_SIZE);
        return im;
    }
    /** ImageFloat16Scale, 3D, with different encoding parameters per frame (scale = 1 + 0.5 * frame, offset = 2 * frame) */
    private ImageFloat16Scale makeHalfScale(int frame) {
        ImageFloat16Scale im = new ImageFloat16Scale("halfscale_t" + frame, X, Y, 3, 1 + 0.5 * frame, 2 * frame);
        Random r = new Random(200 + frame);
        for (int z = 0; z < 3; ++z) for (int y = 0; y < Y; ++y) for (int x = 0; x < X; ++x) im.setPixel(x, y, z, r.nextFloat() * 200 - 100);
        im.setCalibration(PIXEL_SIZE, Z_SIZE);
        return im;
    }

    /** channel 0: ImageShort 2D, frames 0..2; channel 1: ImageFloat16Scale 3D, frames 0 and 2 (frame 1 missing) */
    private void writeTIFFSource() throws IOException {
        LocalTIFImageDAO tif = new LocalTIFImageDAO("p0", folder.getRoot().getAbsolutePath(), position::singleFrameChannel);
        for (int t = 0; t < 3; ++t) {
            ImageShort im = makeShort(t);
            tif.writePreProcessedImage(im, 0, t);
            originals.put("0:" + t, im);
        }
        for (int t : new int[]{0, 2}) {
            ImageFloat16Scale im = makeHalfScale(t);
            tif.writePreProcessedImage(im, 1, t);
            originals.put("1:" + t, im);
        }
        missing.put("1:1", true); // frame 1 of channel 1 is never written: it must stay missing after conversion
        tif.freeMemory();
    }

    private File tifDir() {
        return new File(new File(folder.getRoot(), "p0"), "pre_processed");
    }
    private File zarrDir() {
        return new File(new File(folder.getRoot(), "p0"), ZarrImageDAO.STORE_DIR_NAME);
    }

    // ------------------------------------------------------------------ checks

    private void assertSameImage(String msg, Image expected, Image actual) {
        assertEquals(msg + ": sizeX", expected.sizeX(), actual.sizeX());
        assertEquals(msg + ": sizeY", expected.sizeY(), actual.sizeY());
        assertEquals(msg + ": sizeZ", expected.sizeZ(), actual.sizeZ());
        assertEquals(msg + ": image type", expected.getImageType().getClass(), actual.getImageType().getClass());
        assertTrue(msg + ": encoding", Image.sameEncoding(expected, actual));
        Object[] ep = expected.getPixelArray(), ap = actual.getPixelArray();
        assertEquals(msg + ": planes", ep.length, ap.length);
        for (int z = 0; z < ep.length; ++z) {
            if (ep[z] instanceof short[]) assertArrayEquals(msg + ": plane " + z, (short[]) ep[z], (short[]) ap[z]);
            else fail(msg + ": unsupported plane type " + ap[z].getClass());
        }
    }

    /** every stored frame reads back equal through the image DAO of the position, and missing frames stay missing */
    private void assertAllFramesThroughPositionDAO() throws IOException {
        ImageDAO dao = position.getImageDAO();
        assertTrue("the position image DAO is the disk backed manager", dao instanceof DiskBackedImageManagerImageDAO);
        for (Map.Entry<String, Image> e : originals.entrySet()) {
            String[] ct = e.getKey().split(":");
            assertSameImage("frame " + e.getKey(), e.getValue(), dao.openPreProcessedImage(Integer.parseInt(ct[0]), Integer.parseInt(ct[1])));
        }
        for (String key : missing.keySet()) {
            String[] ct = key.split(":");
            try {
                dao.openPreProcessedImage(Integer.parseInt(ct[0]), Integer.parseInt(ct[1]));
                fail("expected the missing frame " + key + " to stay missing");
            } catch (FileNotFoundException e) { /* expected */ }
        }
    }

    private void assertSourceDAO(Class<? extends ImageDAO> daoClass) {
        ImageDAO source = ((DiskBackedImageManagerImageDAO) position.getImageDAO()).getSourceImageDAO();
        assertTrue("the source of the position image DAO is a " + daoClass.getSimpleName() + " (was " + source.getClass().getSimpleName() + ")", daoClass.isInstance(source));
    }

    private static List<Path> filesOf(File dir) throws IOException {
        List<Path> res = new ArrayList<>();
        try (Stream<Path> s = Files.walk(dir.toPath())) {
            s.filter(Files::isRegularFile).forEach(res::add);
        }
        return res;
    }

    /** sets the modification time of every file of a folder to a fixed old date (a rewritten file gets the current time) */
    private static void setOldTimes(File dir) throws IOException {
        FileTime old = FileTime.fromMillis(946684800000L); // 2000-01-01
        for (Path f : filesOf(dir)) Files.setLastModifiedTime(f, old);
    }
    private static void assertTimesUnchanged(File dir) throws IOException {
        for (Path f : filesOf(dir))
            assertEquals("file modified by the conversion: " + f, 946684800000L, Files.getLastModifiedTime(f).toMillis());
    }
    private static void assertNoFolderNamed(File dir, String suffix) throws IOException {
        try (Stream<Path> s = Files.walk(dir.toPath())) {
            s.filter(p -> p.getFileName().toString().endsWith(suffix)).findFirst().ifPresent(p -> fail("temporary folder left: " + p));
        }
    }

    /** the chunk layout and compression parameters are package-private: set through reflection (as the configuration tree does) */
    private void selectZarr(String layout, String compression) throws Exception {
        setChoiceParameter("zarrChunkLayout", layout);
        setChoiceParameter("zarrCompression", compression);
    }
    private void setChoiceParameter(String field, String item) throws Exception {
        java.lang.reflect.Field f = PreProcessedImageStorage.class.getDeclaredField(field);
        f.setAccessible(true);
        ((bacmman.configuration.parameters.ChoiceParameter) f.get(position.getPreProcessingChain().getPreProcessedImageStorage())).setSelectedItem(item);
    }

    // ------------------------------------------------------------------ tests

    /** TIFF -> Zarr (kymograph, ZSTD) -> Zarr (tiles, no compression) -> TIFF: at every step the images read through the
     * image DAO of the position are the originals, only the target format exists on disk, and the source of the DAO of
     * the position is the target format */
    @Test
    public void testConvertTIFFToZarrAndBack() throws Exception {
        setUpPosition();
        writeTIFFSource();
        assertEquals("the source is TIFF", 5, filesOf(tifDir()).size());
        // TIFF -> Zarr, kymograph layout with ZSTD compression (the default layout of the Zarr storage)
        position.getPreProcessingChain().getPreProcessedImageStorage().setZarrStorage(true);
        PreProcessedImageConverter.convert(position, null);
        assertFalse("the TIFF folder is deleted", tifDir().exists());
        assertTrue("the Zarr store exists", zarrDir().isDirectory());
        assertSourceDAO(ZarrImageDAO.class);
        assertAllFramesThroughPositionDAO();
        String meta = new String(Files.readAllBytes(new File(zarrDir(), "c00/zarr.json").toPath()), StandardCharsets.UTF_8);
        assertTrue("kymograph chunks (1, 1, 12, 16): " + meta, meta.contains("\"chunk_shape\":[1,1,12,16]"));
        assertTrue("ZSTD compression: " + meta, meta.contains("\"name\":\"zstd\""));
        // Zarr -> Zarr with another layout (tiles, no compression): rewritten, verified, swapped
        selectZarr(PreProcessedImageStorage.LAYOUT_TILES, PreProcessedImageStorage.COMPRESSION_NONE);
        PreProcessedImageConverter.convert(position, null);
        assertNoFolderNamed(folder.getRoot(), ".tmp");
        assertTrue("the Zarr store exists", zarrDir().isDirectory());
        assertSourceDAO(ZarrImageDAO.class);
        assertAllFramesThroughPositionDAO();
        meta = new String(Files.readAllBytes(new File(zarrDir(), "c00/zarr.json").toPath()), StandardCharsets.UTF_8);
        assertTrue("tiles chunks (1, 1, 128, 128): " + meta, meta.contains("\"chunk_shape\":[1,1,128,128]"));
        assertFalse("no compression: " + meta, meta.contains("\"name\":\"zstd\"") || meta.contains("\"name\":\"gzip\""));
        // Zarr -> TIFF
        position.getPreProcessingChain().getPreProcessedImageStorage().setZarrStorage(false);
        PreProcessedImageConverter.convert(position, null);
        assertFalse("the Zarr store is deleted", zarrDir().exists());
        assertTrue("the TIFF folder exists", tifDir().isDirectory());
        assertEquals("all the frames are stored", 5, filesOf(tifDir()).size());
        assertSourceDAO(LocalTIFImageDAO.class);
        assertAllFramesThroughPositionDAO();
        // missing frames stay missing
        for (String key : missing.keySet()) {
            String[] ct = key.split(":");
            try {
                position.getImageDAO().openPreProcessedImage(Integer.parseInt(ct[0]), Integer.parseInt(ct[1]));
                fail("expected the missing frame " + key + " to stay missing");
            } catch (FileNotFoundException e) { /* expected */ }
        }
    }

    /** conversion is a no-op when the images are already in the target format with the same layout: no file is touched */
    @Test
    public void testNoOpWhenAlreadyConverted() throws Exception {
        setUpPosition();
        writeTIFFSource();
        // TIFF -> Zarr
        position.getPreProcessingChain().getPreProcessedImageStorage().setZarrStorage(true);
        PreProcessedImageConverter.convert(position, null);
        // Zarr -> Zarr with the same layout: nothing is rewritten
        setOldTimes(zarrDir());
        PreProcessedImageConverter.convert(position, null);
        assertTimesUnchanged(zarrDir());
        assertAllFramesThroughPositionDAO();
        // a different compression is a change: the store is rewritten
        selectZarr(PreProcessedImageStorage.LAYOUT_KYMOGRAPH, PreProcessedImageStorage.COMPRESSION_NONE);
        setOldTimes(zarrDir());
        PreProcessedImageConverter.convert(position, null);
        assertNotEquals("the store has been rewritten", 946684800000L, Files.getLastModifiedTime(zarrDir().toPath().resolve("c00/zarr.json")).toMillis());
        assertAllFramesThroughPositionDAO();
        // Zarr -> TIFF, then TIFF -> TIFF: nothing is rewritten
        position.getPreProcessingChain().getPreProcessedImageStorage().setZarrStorage(false);
        PreProcessedImageConverter.convert(position, null);
        setOldTimes(tifDir());
        PreProcessedImageConverter.convert(position, null);
        assertTimesUnchanged(tifDir());
        assertAllFramesThroughPositionDAO();
    }

    /** single-frame channels: only frame 0 is converted, and the frame reads back through any frame number */
    @Test
    public void testSingleFrameChannel() throws Exception {
        xp = new Experiment("convXP2", new Structure("cells"));
        xp.setOutputImageDirectory(folder.getRoot().getAbsolutePath());
        xp.getChannelImages().insert(xp.getChannelImages().createChildInstance("ch0"));
        xp.getChannelImages().insert(xp.getChannelImages().createChildInstance("ch1"));
        position = xp.createPosition("p0");
        Set<Integer> single = new java.util.HashSet<>(Arrays.asList(1));
        position.setImages(new SingleFrameImages("p0", new File(folder.getRoot(), "input002.tif").getAbsolutePath(), 3, 2, single));
        assertTrue(position.singleFrameChannel(1));
        assertFalse(position.singleFrameChannel(0));
        LocalTIFImageDAO tif = new LocalTIFImageDAO("p0", folder.getRoot().getAbsolutePath(), position::singleFrameChannel);
        ImageShort im0 = makeShort(0);
        tif.writePreProcessedImage(im0, 0, 0);
        originals.put("0:0", im0);
        ImageFloat16Scale im1 = makeHalfScale(0);
        tif.writePreProcessedImage(im1, 1, 0); // single-frame channel: frame 0 only
        originals.put("1:0", im1);
        tif.freeMemory();
        position.getPreProcessingChain().getPreProcessedImageStorage().setZarrStorage(true);
        PreProcessedImageConverter.convert(position, null);
        assertFalse(tifDir().exists());
        assertAllFramesThroughPositionDAO();
        // the single-frame channel reads back the same image for any frame number
        assertSameImage("single-frame channel, frame 5", im1, position.getImageDAO().openPreProcessedImage(1, 5));
        // and back to TIFF
        position.getPreProcessingChain().getPreProcessedImageStorage().setZarrStorage(false);
        PreProcessedImageConverter.convert(position, null);
        assertFalse(zarrDir().exists());
        assertAllFramesThroughPositionDAO();
        assertSameImage("single-frame channel, frame 5", im1, position.getImageDAO().openPreProcessedImage(1, 5));
    }

    /** failure paths: the source is kept untouched and no partial target is left */
    @Test
    public void testFailureKeepsSourceAndNoPartialTarget() throws Exception {
        // TIFF -> Zarr with the target path occupied by a file: nothing is written, the TIFF source is intact
        setUpPosition();
        writeTIFFSource();
        position.getPreProcessingChain().getPreProcessedImageStorage().setZarrStorage(true);
        Files.createFile(zarrDir().toPath());
        try {
            PreProcessedImageConverter.convert(position, null);
            fail("expected an IOException: the target path is occupied by a file");
        } catch (IOException e) { /* expected */ }
        assertEquals("the TIFF source is intact", 5, filesOf(tifDir()).size());
        assertFalse("no partial target left", zarrDir().exists());
        // Zarr -> Zarr (tiles) with an unreadable channel: the partial target (temporary store) is deleted, the source is intact
        setUpPosition();
        writeTIFFSource();
        position.getPreProcessingChain().getPreProcessedImageStorage().setZarrStorage(true);
        PreProcessedImageConverter.convert(position, null);
        Files.write(new File(zarrDir(), "c01/zarr.json").toPath(), "[[".getBytes(StandardCharsets.UTF_8)); // corrupt the metadata of channel 1
        selectZarr(PreProcessedImageStorage.LAYOUT_TILES, PreProcessedImageStorage.COMPRESSION_NONE);
        try {
            PreProcessedImageConverter.convert(position, null);
            fail("expected an exception: the metadata of channel 1 is invalid");
        } catch (IOException | RuntimeException e) { /* expected */ }
        assertNoFolderNamed(folder.getRoot(), ".tmp");
        assertTrue("the Zarr store is intact", zarrDir().isDirectory());
        ZarrImageDAO check = new ZarrImageDAO("p0", folder.getRoot().getAbsolutePath(), i -> false, () -> 3, new ZarrImageDAO.Layout(1, 0, 16, 0, ZarrImageDAO.Compression.ZSTD, 3));
        for (int t = 0; t < 3; ++t) assertSameImage("channel 0 frame " + t, originals.get("0:" + t), check.openPreProcessedImage(0, t));
        check.freeMemory();
        // the position still reads its images from the source Zarr store: channel 0 is intact, the corrupted channel 1 fails to read
        ImageDAO dao = position.getImageDAO();
        for (int t = 0; t < 3; ++t) assertSameImage("channel 0 frame " + t, originals.get("0:" + t), dao.openPreProcessedImage(0, t));
        try {
            dao.openPreProcessedImage(1, 0);
            fail("expected the corrupted channel 1 to fail reading");
        } catch (IOException | RuntimeException e) { /* expected */ }
    }

    /** the conversion of a position reading its pre-processed images from the original of a local copy is refused */
    @Test
    public void testRefusedForLocalCopyRedirectedPosition() throws Exception {
        setUpPosition();
        writeTIFFSource();
        position.getPreProcessingChain().getPreProcessedImageStorage().setZarrStorage(true);
        // a local copy of the dataset whose pre-processed images are not copied: the position reads them from the original
        Path dataset = folder.newFolder("dataset").toPath();
        org.json.simple.JSONObject info = new org.json.simple.JSONObject();
        info.put("original", folder.getRoot().toPath().resolve("share/dataset").toString());
        info.put("local", folder.getRoot().toString());
        info.put("copyPreProcessedImages", false);
        info.put("originalImageDirectory", folder.getRoot().toPath().resolve("originalOutput").toString());
        Files.write(dataset.resolve(bacmman.core.localcopy.LocalCopies.INFO_FILE), info.toJSONString().getBytes(StandardCharsets.UTF_8));
        xp.setPath(dataset);
        try {
            PreProcessedImageConverter.convert(position, null);
            fail("expected an IOException: the images are read from the original of a local copy");
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("local copy"));
        }
        assertEquals("nothing converted", 5, filesOf(tifDir()).size());
        assertFalse("no target written", zarrDir().exists());
    }

    /** image container with single-frame channels (MultipleImageContainerSingleFile reports none) */
    static class SingleFrameImages extends MultipleImageContainerSingleFile {
        final Set<Integer> singleChannels;
        SingleFrameImages(String name, String imagePath, int timePointNumber, int channelNumber, Set<Integer> singleChannels) {
            super(name, imagePath, 0, timePointNumber, channelNumber, 1, PIXEL_SIZE, Z_SIZE, false);
            this.singleChannels = singleChannels;
        }
        @Override
        public boolean singleFrame(int channel) {
            return singleChannels.contains(channel);
        }
    }
}