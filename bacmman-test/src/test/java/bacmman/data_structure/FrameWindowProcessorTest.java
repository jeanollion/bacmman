package bacmman.data_structure;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.Structure;
import bacmman.data_structure.dao.LocalTIFImageDAO;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.data_structure.dao.ObjectDAO;
import bacmman.image.BlankMask;
import bacmman.image.ImageByte;
import bacmman.plugins.ProcessingPipeline;
import bacmman.plugins.plugins.processing_pipeline.SegmentThenTrack;
import bacmman.plugins.plugins.segmenters.SimpleThresholder;
import bacmman.plugins.plugins.trackers.ObjectOrderTracker;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Constructor;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

public class FrameWindowProcessorTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();
    static {
        MasterDAOFactory.findModules("bacmman.data_structure.dao");
        bacmman.plugins.PluginFactory.findPlugins("bacmman.plugins.plugins");
    }
    static final String POS = "pos";
    static final int FRAMES = 10;

    static SegmentedObjectAccessor accessor() throws Exception {
        Constructor<SegmentedObjectAccessor> c = SegmentedObjectAccessor.class.getDeclaredConstructor();
        c.setAccessible(true);
        return c.newInstance();
    }

    /**
     * Class Cells (child of root), no object; each frame has 2 bright squares; pipeline: threshold then link by index
     */
    MasterDAO<?, ?> dataset() throws Exception {
        Path dir = folder.newFolder("ds").toPath();
        MasterDAO db = MasterDAOFactory.getDAO(dir, "ObjectBox");
        db.setConfigurationReadOnly(false);
        Experiment xp = new Experiment("ds");
        xp.setPath(dir);
        xp.setOutputDirectory(dir.resolve("Output").toString());
        xp.getStructures().insert(new Structure("Cells", -1, 0));
        xp.getStructure(0).getProcessingPipelineParameter().setPlugin(new SegmentThenTrack(new SimpleThresholder(50), new ObjectOrderTracker()));
        xp.createPosition(POS);
        db.setExperiment(xp, true);
        db.lockPositions();
        ObjectDAO<?> dao = db.getDao(POS);
        SegmentedObjectAccessor acc = accessor();
        LocalTIFImageDAO images = new LocalTIFImageDAO(POS, xp.getOutputImageDirectory(), c -> false);
        List<SegmentedObject> roots = new ArrayList<>();
        for (int f = 0; f < FRAMES; ++f) {
            roots.add(acc.createRoot(f, new BlankMask(20, 20, 1), dao));
            ImageByte im = new ImageByte("", 20, 20, 1);
            for (int y = 5; y < 9; ++y) for (int x = 2; x < 6; ++x) {
                im.setPixel(x, y, 0, 100);
                im.setPixel(x + 10, y, 0, 100);
            }
            images.writePreProcessedImage(im, 0, f);
        }
        dao.store(roots);
        return db;
    }

    static List<SegmentedObject> cells(List<SegmentedObject> roots) {
        return SegmentedObjectUtils.getAllChildrenAsStream(roots.stream(), 0).sorted().collect(Collectors.toList());
    }

    @Test
    public void windowsAreStitched() throws Exception {
        MasterDAO<?, ?> db = dataset();
        List<SegmentedObject> roots = db.getDao(POS).getRoots();
        FrameWindowProcessor proc = new FrameWindowProcessor(db, 0, roots);
        ProcessingPipeline pipeline = db.getExperiment().getStructure(0).getProcessingPipelineParameter().instantiatePlugin();
        for (int from = 0; from < FRAMES; from += 4) proc.compute(from, Math.min(FRAMES - 1, from + 3), pipeline).apply();
        List<SegmentedObject> cells = cells(roots);
        assertEquals(2 * FRAMES, cells.size());
        for (SegmentedObject c : cells) {
            if (c.getFrame() < FRAMES - 1) {
                assertNotNull("next of " + c, c.getNext());
                assertEquals(c.getFrame() + 1, c.getNext().getFrame());
                assertEquals(c.getIdx(), c.getNext().getIdx());
            }
            assertEquals("track head of " + c, 0, c.getTrackHead().getFrame());
        }
        // stored: read again from the database
        db.getDao(POS).clearCache();
        List<SegmentedObject> stored = cells(db.getDao(POS).getRoots());
        assertEquals(2 * FRAMES, stored.size());
        assertEquals("two tracks", 2, stored.stream().map(SegmentedObject::getTrackHead).distinct().count());

        // a window computed again replaces its objects and stays linked to the previous frame
        roots = db.getDao(POS).getRoots();
        proc = new FrameWindowProcessor(db, 0, roots);
        proc.compute(4, 6, pipeline).apply();
        cells = cells(roots);
        assertEquals(2 * FRAMES, cells.size());
        for (SegmentedObject c : cells) if (c.getFrame() <= 6) {
            assertEquals("track head of " + c, 0, c.getTrackHead().getFrame());
            if (c.getFrame() < 6) assertNotNull(c.getNext());
        }

        // protected objects: their frames are not modified
        Set<SegmentedObject> curated = cells.stream().filter(c -> c.getFrame() == 5).collect(Collectors.toSet());
        proc.setProtectedObjects(curated::contains);
        assertTrue(proc.isProtected(5));
        assertFalse(proc.isProtected(4));
        FrameWindowProcessor.Window w = proc.compute(4, 6, pipeline);
        try {
            w.apply();
            fail("frame 5 is curated");
        } catch (IllegalStateException e) { }
        assertTrue("curated objects kept", cells(roots).containsAll(curated));
        db.clearCache(true, true, true);
    }

    @Test
    public void segmentOnlyAndTrackOnly() throws Exception {
        MasterDAO<?, ?> db = dataset();
        List<SegmentedObject> roots = db.getDao(POS).getRoots();
        ProcessingPipeline pipeline = db.getExperiment().getStructure(0).getProcessingPipelineParameter().instantiatePlugin();
        FrameWindowProcessor proc = new FrameWindowProcessor(db, 0, roots).setAction(FrameWindowProcessor.ACTION.SEGMENT);
        proc.compute(0, FRAMES - 1, pipeline).apply();
        List<SegmentedObject> cells = cells(roots);
        assertEquals(2 * FRAMES, cells.size());
        assertTrue("not linked", cells.stream().allMatch(c -> c.getPrevious() == null && c.getNext() == null));
        proc.setAction(FrameWindowProcessor.ACTION.TRACK);
        proc.compute(0, 4, pipeline).apply();
        proc.compute(5, FRAMES - 1, pipeline).apply();
        cells = cells(roots);
        assertEquals("objects are kept", 2 * FRAMES, cells.size());
        for (SegmentedObject c : cells) {
            if (c.getFrame() < FRAMES - 1) assertNotNull("next of " + c, c.getNext());
            assertEquals("track head of " + c, 0, c.getTrackHead().getFrame());
        }
        db.clearCache(true, true, true);
    }
}
