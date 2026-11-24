package bacmman.data_structure;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.Structure;
import bacmman.data_structure.dao.LocalTIFImageDAO;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.data_structure.dao.ObjectDAO;
import bacmman.image.BlankMask;
import bacmman.image.ImageByte;
import bacmman.processing.optimization.CuratedTracks;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

public class SubsetDatasetExtractorTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();
    static {MasterDAOFactory.findModules("bacmman.data_structure.dao");}
    static final String POS = "pos";
    static final int FRAMES = 4;

    static SegmentedObjectAccessor accessor() throws Exception {
        Constructor<SegmentedObjectAccessor> c = SegmentedObjectAccessor.class.getDeclaredConstructor();
        c.setAccessible(true);
        return c.newInstance();
    }

    /**
     * source: classes Other (root child), MicroChannel (root child), Spots (in MicroChannel); 2 microchannels per frame with one spot each, linked over frames; selection "curated" = track of microchannel 0
     */
    MasterDAO<?, ?> source() throws Exception {
        Path dir = folder.newFolder("source").toPath();
        MasterDAO db = MasterDAOFactory.getDAO(dir, "ObjectBox");
        db.setConfigurationReadOnly(false);
        Experiment xp = new Experiment("source");
        xp.setPath(dir);
        xp.setOutputDirectory(dir.resolve("Output").toString());
        xp.getStructures().insert(new Structure("Other", -1, 0));
        xp.getStructures().insert(new Structure("MicroChannel", -1, 0));
        xp.getStructures().insert(new Structure("Spots", 1, 0));
        xp.createPosition(POS);
        db.setExperiment(xp, true);
        db.lockPositions();
        ObjectDAO<?> dao = db.getDao(POS);
        SegmentedObjectAccessor acc = accessor();
        LocalTIFImageDAO images = new LocalTIFImageDAO(POS, xp.getOutputImageDirectory(), c -> false);
        List<SegmentedObject> roots = new ArrayList<>(), mcs = new ArrayList<>(), spots = new ArrayList<>(), others = new ArrayList<>();
        for (int f = 0; f < FRAMES; ++f) {
            SegmentedObject root = acc.createRoot(f, new BlankMask(10, 10, 1), dao);
            roots.add(root);
            images.writePreProcessedImage(new ImageByte("", 10, 10, 1), 0, f);
        }
        dao.store(roots);
        for (SegmentedObject root : roots) {
            List<SegmentedObject> m = new ArrayList<>();
            for (int i = 0; i < 2; ++i) m.add(new SegmentedObject(root.getFrame(), 1, i, new Region(new BlankMask(5, 10, 1, 5 * i, 0, 0, 1, 1), i + 1, false), root));
            acc.getDirectChildren(root, 1).addAll(m);
            mcs.addAll(m);
            SegmentedObject o = new SegmentedObject(root.getFrame(), 0, 0, new Region(new BlankMask(2, 2, 1, 0, 0, 0, 1, 1), 1, false), root);
            acc.getDirectChildren(root, 0).add(o);
            others.add(o);
        }
        dao.store(mcs);
        dao.store(others);
        for (SegmentedObject mc : mcs) {
            SegmentedObject s = new SegmentedObject(mc.getFrame(), 2, 0, new Region(new BlankMask(1, 1, 1, 5 * mc.getIdx() + 2, 3, 0, 1, 1), 1, false), mc);
            acc.getDirectChildren(mc, 2).add(s);
            spots.add(s);
        }
        dao.store(spots);
        // links over frames
        for (int oc : new int[]{1, 2}) {
            TrackLinkEditor editor = new TrackLinkEditor(oc, new HashSet<>(), true);
            List<SegmentedObject> objects = oc == 1 ? mcs : spots;
            for (int i = 0; i < 2; ++i) {
                int fi = i;
                List<SegmentedObject> track = objects.stream().filter(o -> (oc == 1 ? o.getIdx() : o.getParent().getIdx()) == fi).sorted(Comparator.comparingInt(SegmentedObject::getFrame)).collect(Collectors.toList());
                for (int k = 1; k < track.size(); ++k) editor.setTrackLinks(track.get(k - 1), track.get(k), true, true, true);
                dao.store(track);
            }
        }
        Selection sel = new Selection("curated", 1, db);
        sel.addElements(mcs.stream().filter(o -> o.getIdx() == 0).collect(Collectors.toList()));
        db.getSelectionDAO().store(sel);
        dao.clearCache();
        db.unlockPositions();
        return db;
    }

    @Test
    public void extractWithClassMapping() throws Exception {
        MasterDAO<?, ?> source = source();
        // target: other class names and indices
        Experiment target = new Experiment("target");
        target.getStructures().insert(new Structure("Channels", -1, 0));
        target.getStructures().insert(new Structure("Foci", 0, 0));
        assertEquals(Arrays.asList(0, 1), SubsetDatasetExtractor.requiredObjectClasses(target, 1));
        Map<Integer, Integer> byName = SubsetDatasetExtractor.mappingByName(target, source.getExperiment(), Arrays.asList(0, 1));
        assertFalse("names differ: no mapping", SubsetDatasetExtractor.validate(target, source.getExperiment(), byName).isEmpty());
        Map<Integer, Integer> wrong = new LinkedHashMap<>();
        wrong.put(0, 0); // Other has no Spots child
        wrong.put(1, 2);
        assertFalse("hierarchy must match", SubsetDatasetExtractor.validate(target, source.getExperiment(), wrong).isEmpty());
        Map<Integer, Integer> mapping = new LinkedHashMap<>();
        mapping.put(0, 1);
        mapping.put(1, 2);
        assertTrue(SubsetDatasetExtractor.validate(target, source.getExperiment(), mapping).isEmpty());
        Selection sel = source.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals("curated")).findFirst().get();
        Path out = folder.getRoot().toPath().resolve("subset");
        List<String> log = new ArrayList<>();
        MasterDAO<?, ?> subset = SubsetDatasetExtractor.extract(source, sel, null, target, mapping, out, "ObjectBox", log::add);
        subset.clearCache(true, true, true);
        // re-open from disk
        MasterDAO<?, ?> db = MasterDAOFactory.getDAO(out);
        assertEquals(Arrays.asList("Channels", "Foci"), Arrays.asList(db.getExperiment().getStructure(0).getName(), db.getExperiment().getStructure(1).getName()));
        ObjectDAO<?> dao = db.getDao(POS);
        List<SegmentedObject> roots = dao.getRoots();
        assertEquals(FRAMES, roots.size());
        List<SegmentedObject> channels = SegmentedObjectUtils.getAllChildrenAsStream(roots.stream(), 0).collect(Collectors.toList());
        List<SegmentedObject> foci = SegmentedObjectUtils.getAllChildrenAsStream(roots.stream(), 1).collect(Collectors.toList());
        assertEquals("only the selected microchannel track", FRAMES, channels.size());
        assertTrue(channels.stream().allMatch(c -> c.getBounds().xMin() == 0));
        assertEquals("spots of the selected track", FRAMES, foci.size());
        assertTrue("links kept", foci.stream().filter(f -> f.getFrame() < FRAMES - 1).allMatch(f -> f.getNext() != null && f.getNext().getFrame() == f.getFrame() + 1));
        assertEquals("one track", 1, foci.stream().map(SegmentedObject::getTrackHead).distinct().count());
        for (int f = 0; f < FRAMES; ++f) assertTrue("image of frame " + f, Files.exists(out.resolve("Output").resolve(POS).resolve("pre_processed").resolve(String.format("t%05d_c00.tif", f))));
        Selection subSel = db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals("curated")).findFirst().orElse(null);
        assertNotNull("selection recreated", subSel);
        assertEquals(0, subSel.getObjectClassIdx());
        assertEquals(FRAMES, subSel.getElements(POS).size());
        // usable as curated data of the target object class
        CuratedTracks ct = CuratedTracks.fromSelection(db, 1, subSel);
        assertEquals(1, ct.getTracks().size());
        assertEquals(FRAMES, ct.getTracks().get(0).groundTruthObjects());
        db.clearCache(true, true, true);
        source.clearCache(true, true, true);
    }
}
