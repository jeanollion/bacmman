package bacmman.data_structure;

import bacmman.configuration.experiment.ChannelImage;
import bacmman.configuration.experiment.ChannelImageDuplicated;
import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.Position;
import bacmman.configuration.experiment.Structure;
import bacmman.image.io.ImageFormat;
import bacmman.image.io.ImageWriter;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Images of a position are stored by channel index: removing a channel must free them, and freeing images stored before the removal must not fail
 * (it used to throw IndexOutOfBoundsException when closing the dataset after removing a duplicated channel).
 */
public class ChannelRemovalTest {
    @Rule
    public TemporaryFolder testFolder = new TemporaryFolder();
    static final String POSITION = "pos";

    private Experiment createExperiment() throws IOException {
        File input = testFolder.newFolder("input");
        ImageWriter.writeToFile(input.getAbsolutePath(), POSITION, ImageFormat.OMETIF, ProcessingTest.createDummyImagesTC(6, 5, 2, 2, 2)); // sizeZ >= channel number (dummy pixel at z = channel)
        Experiment xp = new Experiment("xp", new Structure("structure"));
        xp.setImportImageMethod(Experiment.IMPORT_METHOD.SINGLE_FILE);
        xp.setOutputDirectory(testFolder.newFolder("output").getAbsolutePath());
        xp.getChannelImages().insert(new ChannelImage("channel1"), new ChannelImage("channel2"));
        xp.getChannelImagesDuplicated().insert(new ChannelImageDuplicated("duplicated", 0));
        Processor.importFiles(xp, true, false, null, input.getAbsolutePath());
        assertEquals("channels", 3, xp.getChannelImageCount(true));
        Position p = xp.getPosition(POSITION);
        assertTrue("input images", p.getInputImages() != null && p.inputImagesInstantiated());
        return xp;
    }

    @Test
    public void removingDuplicatedChannelFreesImages() throws IOException {
        Experiment xp = createExperiment();
        Position p = xp.getPosition(POSITION);
        xp.getChannelImagesDuplicated().remove(0);
        assertEquals("channels", 2, xp.getChannelImageCount(true));
        assertFalse("images freed at channel removal", p.inputImagesInstantiated());
        p.freeMemoryImages(true, true); // e.g. when closing the dataset
    }

    @Test
    public void freeingImagesOfRemovedChannel() throws IOException {
        Experiment xp = createExperiment();
        Position p = xp.getPosition(POSITION);
        xp.getChannelImagesDuplicated().getChildren().remove(0); // removal without notification: images of channel 2 are still stored
        assertTrue(p.inputImagesInstantiated());
        p.freeMemoryImages(true, true); // threw IndexOutOfBoundsException
        assertFalse(p.inputImagesInstantiated());
        assertFalse("removed channel", p.singleFrameChannel(2));
    }
}
