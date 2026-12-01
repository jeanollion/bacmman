package bacmman.data_structure;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.Structure;
import bacmman.data_structure.dao.LocalTIFImageDAO;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.data_structure.dao.ObjectDAO;
import bacmman.data_structure.review.ReviewTestSegmenter;
import bacmman.image.BlankMask;
import bacmman.image.ImageByte;
import bacmman.plugins.plugins.processing_pipeline.SegmentThenTrack;
import bacmman.plugins.plugins.trackers.ObjectOrderTracker;
import bacmman.processing.optimization.AnnotationReview;
import bacmman.processing.optimization.CuratedTracks;
import bacmman.processing.optimization.ObjectMatcherParameter;
import bacmman.processing.tracking_evaluation.ObjectMatcher;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Constructor;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

public class AnnotationReviewTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();
    static {
        MasterDAOFactory.findModules("bacmman.data_structure.dao");
        bacmman.plugins.PluginFactory.findPlugins("bacmman.plugins.plugins");
        bacmman.plugins.PluginFactory.findPlugins("bacmman.data_structure.review");
    }
    public static final String POS = "pos";
    static final int FRAMES = 10, WRONG_FRAME = 2, MISSED_FRAME = 3, SWAP_FRAME = 5, NOT_DETECTED_FRAME = 8;

    static SegmentedObject object(SegmentedObject parent, int idx, int x, int y) {
        return new SegmentedObject(parent.getFrame(), 0, idx, new Region(new BlankMask(4, 4, 1, x, y, 0, 1, 1), idx + 1, true), parent);
    }

    /**
     * Each frame: two bright squares (true objects) and a dim square (false candidate). Curated objects: the bright squares, linked by index, except:
     * the dim square is curated at frame {@link #WRONG_FRAME}, an object is curated on the background at frame {@link #NOT_DETECTED_FRAME}, the second bright square is not curated at frame {@link #MISSED_FRAME}, links are swapped between frames {@link #SWAP_FRAME} and {@link #SWAP_FRAME} + 1
     */
    MasterDAO<?, ?> dataset() throws Exception {
        return dataset(folder.newFolder("ds").toPath(), new SegmentThenTrack(new ReviewTestSegmenter(), new ObjectOrderTracker()));
    }

    /** dataset described in {@link #dataset()}, with {@param pipeline} as processing pipeline of the curated object class */
    public static MasterDAO<?, ?> dataset(Path dir, bacmman.plugins.ProcessingPipeline pipeline) throws Exception {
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
        Constructor<SegmentedObjectAccessor> c = SegmentedObjectAccessor.class.getDeclaredConstructor();
        c.setAccessible(true);
        SegmentedObjectAccessor acc = c.newInstance();
        LocalTIFImageDAO images = new LocalTIFImageDAO(POS, xp.getOutputImageDirectory(), ch -> false);
        List<SegmentedObject> roots = new ArrayList<>();
        for (int f = 0; f < FRAMES; ++f) {
            roots.add(acc.createRoot(f, new BlankMask(20, 20, 1), dao));
            ImageByte im = new ImageByte("", 20, 20, 1);
            for (int y = 0; y < 4; ++y) for (int x = 0; x < 4; ++x) {
                im.setPixel(x + 2, y + 5, 0, 100);
                im.setPixel(x + 12, y + 5, 0, 100);
                im.setPixel(x + 12, y + 14, 0, 20);
            }
            images.writePreProcessedImage(im, 0, f);
        }
        TrackLinkEditor rootEditor = new TrackLinkEditor(-1, new HashSet<>(), false);
        for (int f = 0; f + 1 < FRAMES; ++f) rootEditor.setTrackLinks(roots.get(f), roots.get(f + 1), true, true, false);
        for (SegmentedObject r : roots) rootEditor.setTrackHead(r, roots.get(0), false, false);
        dao.store(roots);
        Set<SegmentedObject> toStore = new HashSet<>();
        SegmentedObjectFactory factory = new SegmentedObjectFactory(0);
        TrackLinkEditor editor = new TrackLinkEditor(0, toStore, false);
        List<List<SegmentedObject>> byFrame = new ArrayList<>();
        for (SegmentedObject r : roots) {
            List<SegmentedObject> l = new ArrayList<>();
            l.add(object(r, 0, 2, 5));
            l.add(r.getFrame() == MISSED_FRAME ? null : object(r, 1, 12, 5));
            if (r.getFrame() == WRONG_FRAME) l.add(object(r, 2, 12, 14));
            if (r.getFrame() == NOT_DETECTED_FRAME) l.add(object(r, 2, 2, 14));
            factory.setChildren(r, l.stream().filter(Objects::nonNull).collect(Collectors.toList()));
            byFrame.add(l);
        }
        for (int f = 0; f + 1 < FRAMES; ++f) for (int i = 0; i < 2; ++i) {
            SegmentedObject a = byFrame.get(f).get(i), b = byFrame.get(f + 1).get(f == SWAP_FRAME ? 1 - i : i);
            if (a != null && b != null) editor.setTrackLinks(a, b, true, true, false);
        }
        for (List<SegmentedObject> l : byFrame) for (SegmentedObject o : l) if (o != null) {
            SegmentedObject p = o.getPrevious();
            editor.setTrackHead(o, p != null && o.equals(p.getNext()) ? p.getTrackHead() : o, false, false);
            toStore.add(o);
        }
        dao.store(toStore);
        return db;
    }

    AnnotationReview.Result review(MasterDAO<?, ?> db, AnnotationReview.MODE mode) {
        ObjectMatcher matcher = new ObjectMatcherParameter(ObjectMatcher.MODE.CENTER_TO_CENTER, 3).getMatcher();
        List<CuratedTracks.Track> tracks = CuratedTracks.fromPositions(db, 0, Collections.singletonList(POS)).getTracks();
        return new AnnotationReview(db.getExperiment().getStructure(0).getProcessingPipelineParameter(), 0, matcher)
                .setMode(mode).setThreshold(0.2).setMissedObjects(true).run(tracks, tracks);
    }

    static Set<String> describe(Collection<SegmentedObject> objects) {
        return objects.stream().map(o -> o.getFrame() + ":" + (int) o.getBounds().xMin() + "," + (int) o.getBounds().yMin()).collect(Collectors.toCollection(TreeSet::new));
    }

    @Test
    public void currentModel() throws Exception {
        MasterDAO<?, ?> db = dataset();
        AnnotationReview.Result res = review(db, AnnotationReview.MODE.CURRENT);
        assertEquals("wrongly curated dim object", new TreeSet<>(Collections.singleton(WRONG_FRAME + ":12,14")), describe(res.segmentation.keySet()));
        assertEquals("background object", new TreeSet<>(Collections.singleton(NOT_DETECTED_FRAME + ":2,14")), describe(res.notDetected));
        assertEquals("missed bright object", new TreeSet<>(Collections.singleton(MISSED_FRAME + ":12,5")), describe(res.missed.keySet()));
        assertEquals(2, res.suspiciousLinks);
        assertEquals(2, res.missingLinks);
        assertEquals("ends of the swapped links", new TreeSet<>(Arrays.asList(SWAP_FRAME + ":2,5", SWAP_FRAME + ":12,5", (SWAP_FRAME + 1) + ":2,5", (SWAP_FRAME + 1) + ":12,5")), describe(res.tracking.keySet()));

        // written to the dataset
        List<String> names = AnnotationReviewWriter.write(db, 0, res, true, true, t -> null);
        assertEquals(4, names.size());
        assertEquals(1, db.getSelectionDAO().getOrCreate(AnnotationReviewWriter.selectionName(db, 0, "not detected"), false).count());
        Selection seg = db.getSelectionDAO().getOrCreate(AnnotationReviewWriter.selectionName(db, 0, "segmentation"), false);
        assertEquals(1, seg.count());
        SegmentedObject wrong = seg.getElements(POS).get(0);
        assertTrue(((Number) wrong.getAttribute(AnnotationReviewWriter.SEGMENTATION_ATTRIBUTE)).doubleValue() < 0.2);
        assertEquals(4, db.getSelectionDAO().getOrCreate(AnnotationReviewWriter.selectionName(db, 0, "tracking"), false).count());
        Selection missed = db.getSelectionDAO().getOrCreate(AnnotationReviewWriter.selectionName(db, 0, "missed"), false);
        assertEquals(1, missed.count());
        db.getDao(POS).clearCache();
        List<SegmentedObject> frame = db.getDao(POS).getRoots().get(MISSED_FRAME).getChildren(0).collect(Collectors.toList());
        assertEquals("missed object created", 2, frame.size());
        assertTrue(frame.stream().anyMatch(o -> o.getAttribute(AnnotationReviewWriter.MISSED_ATTRIBUTE) != null));
        db.clearCache(true, true, true);
    }

    @Test
    public void crossValidated() throws Exception {
        MasterDAO<?, ?> db = dataset();
        AnnotationReview.Result res = review(db, AnnotationReview.MODE.CROSS_VALIDATED);
        assertEquals("background object", new TreeSet<>(Collections.singleton(NOT_DETECTED_FRAME + ":2,14")), describe(res.notDetected));
        assertEquals("wrongly curated dim object", new TreeSet<>(Collections.singleton(WRONG_FRAME + ":12,14")), describe(res.segmentation.keySet()));
        assertEquals("missed bright object", new TreeSet<>(Collections.singleton(MISSED_FRAME + ":12,5")), describe(res.missed.keySet()));
        assertEquals(2, res.suspiciousLinks);
        assertTrue("ends of the swapped links", describe(res.tracking.keySet()).containsAll(Arrays.asList(SWAP_FRAME + ":2,5", SWAP_FRAME + ":12,5", (SWAP_FRAME + 1) + ":2,5", (SWAP_FRAME + 1) + ":12,5")));
        db.clearCache(true, true, true);
    }
}
