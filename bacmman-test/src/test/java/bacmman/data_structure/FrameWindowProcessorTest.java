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
        return dataset(new SegmentThenTrack(new SimpleThresholder(50), new ObjectOrderTracker()), -1);
    }

    /**
     * @param extraFrame frame with a third square (below the others), -1: none
     */
    MasterDAO<?, ?> dataset(ProcessingPipeline pipeline, int extraFrame) throws Exception {
        Path dir = folder.newFolder("ds").toPath();
        MasterDAO db = MasterDAOFactory.getDAO(dir, "ObjectBox");
        db.setConfigurationReadOnly(false);
        Experiment xp = new Experiment("ds");
        xp.setPath(dir);
        xp.setOutputDirectory(dir.resolve("Output").toString());
        xp.getStructures().insert(new Structure("Cells", -1, 0));
        xp.getStructure(0).getProcessingPipelineParameter().setPlugin(pipeline);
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
                if (f == extraFrame) im.setPixel(x, y + 9, 0, 100);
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

        // curated objects: their frames are processed, curated objects are kept
        Set<SegmentedObject> curated = cells.stream().filter(c -> c.getFrame() == 5).collect(Collectors.toSet());
        proc.setProtectedObjects(curated::contains);
        assertFalse(proc.isProtected(5));
        proc.compute(4, 6, pipeline).apply();
        assertTrue("curated objects kept", cells(roots).containsAll(curated));
        assertEquals(2 * FRAMES, cells(roots).size());
        db.clearCache(true, true, true);
    }

    /** curated region: 3x3 corner of the left square of frame 5 */
    static Region curatedRegion() {
        Set<Voxel> vox = new HashSet<>();
        for (int y = 5; y < 8; ++y) for (int x = 2; x < 5; ++x) vox.add(new Voxel(x, y, 0));
        return new Region(vox, 1, true, 1, 1);
    }

    @Test
    public void curatedObjectsAreKept() throws Exception {
        MasterDAO<?, ?> db = dataset(new SegmentThenTrack(new SimpleThresholder(50), new ObjectOrderTracker()), 5); // third square in frame 5
        List<SegmentedObject> roots = db.getDao(POS).getRoots();
        ProcessingPipeline pp = db.getExperiment().getStructure(0).getProcessingPipelineParameter().instantiatePlugin();
        new FrameWindowProcessor(db, 0, roots).compute(0, FRAMES - 1, pp).apply();
        // curation in frame 5: left square edited (smaller), third square
        List<SegmentedObject> f5 = cells(roots).stream().filter(c -> c.getFrame() == 5).sorted(Comparator.comparingInt(c -> c.getBounds().yMin() * 100 + c.getBounds().xMin())).collect(Collectors.toList());
        assertEquals(3, f5.size());
        SegmentedObject left = f5.get(0), third = f5.get(2);
        left.setRegion(curatedRegion());
        db.getDao(POS).store(Arrays.asList(left));
        Set<SegmentedObject> curated = new HashSet<>(Arrays.asList(left, third));
        // 1) same segmentation: segmented objects paired with curated objects are replaced by them
        FrameWindowProcessor proc = new FrameWindowProcessor(db, 0, roots).setProtectedObjects(curated::contains);
        proc.compute(3, 7, pp).apply();
        List<SegmentedObject> cells = cells(roots);
        assertTrue("curated objects kept", cells.containsAll(curated));
        assertEquals("curated region unchanged", 9, left.getRegion().size(), 0);
        assertEquals("no duplicate of curated objects", 3, cells.stream().filter(c -> c.getFrame() == 5).count());
        assertEquals(2 * FRAMES + 1, cells.size());
        assertNotNull("other objects linked to the curated object", left.getPrevious());
        assertEquals(left, left.getPrevious().getNext());
        assertNotNull(left.getNext());
        assertEquals(left, left.getNext().getPrevious());
        // 2) nothing segmented: curated objects are added
        SegmentThenTrack none = new SegmentThenTrack(new SimpleThresholder(150), new ObjectOrderTracker());
        proc.compute(3, 7, none).apply();
        cells = cells(roots);
        assertEquals("only curated objects in frames 3-7", 2 * (FRAMES - 5) + 2, cells.size());
        assertTrue(cells.containsAll(curated));
        assertEquals(9, left.getRegion().size(), 0);
        // 3) curated objects changed during the computation: not applied
        FrameWindowProcessor.Window w = proc.compute(3, 7, pp);
        curated.remove(third);
        try {
            w.apply();
            fail("curated objects changed");
        } catch (ConcurrentModificationException e) { }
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

    @Test
    public void wholeTrackPreFiltersAreCached() throws Exception {
        SegmentThenTrack pipeline = new SegmentThenTrack(new SimpleThresholder(0.5), new ObjectOrderTracker());
        pipeline.addTrackPreFilters(new bacmman.plugins.plugins.track_pre_filters.NormalizeTrack(1, false));
        MasterDAO<?, ?> db = dataset(pipeline, -1);
        List<SegmentedObject> roots = db.getDao(POS).getRoots();
        ProcessingPipeline pp = db.getExperiment().getStructure(0).getProcessingPipelineParameter().instantiatePlugin();
        try (bacmman.processing.optimization.PreFilterCache cache = new bacmman.processing.optimization.PreFilterCache(folder.newFolder("opt").toPath())) {
            FrameWindowProcessor proc = new FrameWindowProcessor(db, 0, roots).setPreFilterCache(cache);
            proc.compute(0, 2, pp).apply();
            assertEquals("whole parent track pre-filtered at the first window", FRAMES, cache.size());
            proc.compute(3, FRAMES - 1, pp).apply();
            assertEquals("reused", FRAMES, cache.size());
        }
        List<SegmentedObject> cells = cells(roots);
        assertEquals("pre-filtered images used by the segmentation", 2 * FRAMES, cells.size());
        assertTrue(cells.stream().allMatch(c -> c.getTrackHead().getFrame() == 0));
        db.clearCache(true, true, true);
    }

    @Test
    public void trackPostFiltersWithLag() throws Exception {
        SegmentThenTrack pipeline = new SegmentThenTrack(new SimpleThresholder(50), new ObjectOrderTracker());
        pipeline.addTrackPostFilters(new bacmman.plugins.plugins.track_post_filter.TrackLengthFilter().setMinSize(2));
        MasterDAO<?, ?> db = dataset(pipeline, 3); // a track of length 1 at frame 3
        List<SegmentedObject> roots = db.getDao(POS).getRoots();
        ProcessingPipeline pp = db.getExperiment().getStructure(0).getProcessingPipelineParameter().instantiatePlugin();
        assertEquals(FrameWindowProcessor.POST_FILTER_MODE.LAG, FrameWindowProcessor.postFilterMode(pp));
        FrameWindowProcessor proc = new FrameWindowProcessor(db, 0, roots);
        proc.compute(0, 4, pp).apply();
        proc.compute(5, FRAMES - 1, pp).apply();
        assertEquals("not post-filtered yet", 2 * FRAMES + 1, cells(roots).size());
        List<SegmentedObject> frame4 = cells(roots).stream().filter(c -> c.getFrame() == 4).collect(Collectors.toList());
        proc.computePostFilters(0, 4, FRAMES - 1, pp).apply();
        List<SegmentedObject> cells = cells(roots);
        assertEquals("short track removed", 2 * FRAMES, cells.size());
        assertTrue("unchanged objects are kept", cells.containsAll(frame4));
        for (SegmentedObject c : cells) {
            if (c.getFrame() < FRAMES - 1) {
                assertNotNull("next of " + c, c.getNext());
                assertEquals(c.getFrame() + 1, c.getNext().getFrame());
            }
            assertEquals("track head of " + c, 0, c.getTrackHead().getFrame());
        }
        db.getDao(POS).clearCache();
        List<SegmentedObject> stored = cells(db.getDao(POS).getRoots());
        assertEquals(2 * FRAMES, stored.size());
        assertEquals("two tracks", 2, stored.stream().map(SegmentedObject::getTrackHead).distinct().count());
        db.clearCache(true, true, true);
    }

    @Test
    public void windowIsLinkedToTheFollowingProtectedFrame() throws Exception {
        MasterDAO<?, ?> db = dataset();
        List<SegmentedObject> roots = db.getDao(POS).getRoots();
        ProcessingPipeline pp = db.getExperiment().getStructure(0).getProcessingPipelineParameter().instantiatePlugin();
        new FrameWindowProcessor(db, 0, roots).compute(0, FRAMES - 1, pp).apply();
        // frame 5 edited by the user: the window 0-4 (computed again) is linked to its objects, that are not modified
        for (FrameWindowProcessor.ACTION action : new FrameWindowProcessor.ACTION[]{FrameWindowProcessor.ACTION.SEGMENT_AND_TRACK, FrameWindowProcessor.ACTION.TRACK}) {
            List<SegmentedObject> edited = cells(roots).stream().filter(c -> c.getFrame() == 5).collect(Collectors.toList());
            FrameWindowProcessor proc = new FrameWindowProcessor(db, 0, roots).setAction(action).setProtectedFrames(f -> f == 5);
            FrameWindowProcessor.Window w = proc.compute(0, 4, pp);
            assertEquals("edits in frame 5 invalidate the window", 5, w.lastFrame());
            w.apply();
            List<SegmentedObject> cells = cells(roots);
            assertEquals(2 * FRAMES, cells.size());
            assertTrue("objects of frame 5 are kept", cells.containsAll(edited));
            for (SegmentedObject c : edited) {
                assertNotNull(action + ": previous of " + c, c.getPrevious());
                assertEquals(c.getIdx(), c.getPrevious().getIdx());
                assertEquals(c, c.getPrevious().getNext());
                assertEquals("track head of " + c, 0, c.getTrackHead().getFrame());
            }
            for (SegmentedObject c : cells) assertEquals("track head of " + c, 0, c.getTrackHead().getFrame());
        }
        db.getDao(POS).clearCache();
        List<SegmentedObject> stored = cells(db.getDao(POS).getRoots());
        assertEquals("two tracks", 2, stored.stream().map(SegmentedObject::getTrackHead).distinct().count());
        db.clearCache(true, true, true);
    }

    @Test
    public void protectedFrames() throws Exception {
        MasterDAO<?, ?> db = dataset();
        List<SegmentedObject> roots = db.getDao(POS).getRoots();
        ProcessingPipeline pp = db.getExperiment().getStructure(0).getProcessingPipelineParameter().instantiatePlugin();
        FrameWindowProcessor proc = new FrameWindowProcessor(db, 0, roots).setProtectedFrames(f -> f == 2);
        assertTrue(proc.isProtected(2));
        try {
            proc.compute(0, 3, pp).apply();
            fail("frame 2 is protected");
        } catch (IllegalStateException e) { }
        assertTrue("nothing written", cells(roots).isEmpty());
        db.clearCache(true, true, true);
    }
}
