package bacmman.data_structure;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.Structure;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.data_structure.dao.ObjectDAO;
import bacmman.image.BlankMask;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.lang.reflect.Constructor;
import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;

/**
 * MapDB: children of a parent are retrieved through a frame index (ids of the objects at each frame). Below MapDBObjectDAO.FRAME_INDEX_LIMIT objects it is only kept in memory (not stored in the DB):
 * it must still be updated when objects are deleted or stored, otherwise children are read from the index after a manual edition (e.g. track post-filter with ctrl + Y):
 * a deleted object was still listed (NullPointerException when reading it from the DB) and a created object was missing (until Fiji was restarted)
 */
public class MapDBFrameIndexTest {
    @Rule
    public TemporaryFolder testFolder = new TemporaryFolder();
    static {MasterDAOFactory.findModules("bacmman.data_structure.dao");}
    static final String POSITION = "testField";

    @Test
    public void deleteAndCreateSingle() throws Exception {
        deleteAndCreate(false);
    }
    @Test
    public void deleteAndCreateCollection() throws Exception {
        deleteAndCreate(true);
    }

    void deleteAndCreate(boolean storeCollection) throws Exception {
        File dir = testFolder.newFolder();
        MasterDAO db = MasterDAOFactory.getDAO(Paths.get(dir.getAbsolutePath()), "MapDB");
        db.setConfigurationReadOnly(false);
        db.lockPositions();
        Experiment xp = new Experiment("");
        xp.setImportImageMethod(Experiment.IMPORT_METHOD.SINGLE_FILE);
        File output = testFolder.newFolder();
        xp.setPath(Paths.get(output.getParent()));
        xp.setOutputDirectory(output.getAbsolutePath());
        xp.getStructures().insert(new Structure("Bacteria", -1, 0));
        xp.createPosition(POSITION);
        db.setExperiment(xp, true);
        ObjectDAO<?> dao = db.getDao(POSITION);
        SegmentedObjectAccessor accessor = getAccessor();
        SegmentedObject root0 = accessor.createRoot(0, new BlankMask(1, 1, 1), dao);
        SegmentedObject root1 = accessor.createRoot(1, new BlankMask(1, 1, 1), dao);
        root0.setTrackLinks(root1, true, true);
        accessor.setChildren(root0, new ArrayList<>(Arrays.asList(newObject(0, 0, root0), newObject(0, 1, root0))), 0);
        accessor.setChildren(root1, new ArrayList<>(Collections.singletonList(newObject(1, 0, root1))), 0);
        dao.store(Arrays.asList(root0, root1));
        dao.store(SegmentedObjectUtils.getAllChildrenAsStream(Arrays.asList(root0, root1).stream(), 0).collect(Collectors.toList()));
        dao.clearCache();

        // children read through the frame index (kept in memory: few objects)
        List<SegmentedObject> roots = dao.getRoots();
        SegmentedObject r0 = roots.get(0), r1 = roots.get(1);
        List<SegmentedObject> c0 = dao.getChildren(r0, 0);
        assertEquals("2 objects at frame 0", 2, c0.size());
        assertEquals("1 object at frame 1", 1, dao.getChildren(r1, 0).size());

        // manual edition: one object deleted, one created
        SegmentedObject deleted = c0.get(0), kept = c0.get(1);
        dao.delete(Collections.singletonList(deleted), true, true, false);
        SegmentedObject created = newObject(1, 1, r1);
        accessor.getDirectChildren(r1, 0).add(created);
        if (storeCollection) dao.store(Collections.singletonList(created));
        else dao.store(created);

        assertEquals("deleted object not listed", Collections.singletonList(kept.getId()), ids(dao.getChildren(r0, 0)));
        assertEquals("created object listed", 2, dao.getChildren(r1, 0).size());
        db.unlockPositions();
        db.eraseAll();
    }

    static List<Object> ids(List<SegmentedObject> objects) {
        return objects.stream().map(SegmentedObject::getId).collect(Collectors.toList());
    }

    static SegmentedObject newObject(int frame, int idx, SegmentedObject parent) {
        Region r = new Region(new BlankMask(1, 1, 1, idx, 0, 0, 1, 1), idx + 1, false);
        return new SegmentedObject(frame, 0, idx, r, parent);
    }

    static SegmentedObjectAccessor getAccessor() {
        try {
            Constructor<SegmentedObjectAccessor> constructor = SegmentedObjectAccessor.class.getDeclaredConstructor();
            constructor.setAccessible(true);
            return constructor.newInstance();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
