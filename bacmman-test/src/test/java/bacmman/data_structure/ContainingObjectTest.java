package bacmman.data_structure;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.Structure;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.data_structure.dao.ObjectDAO;
import bacmman.image.BlankMask;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Constructor;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.Assert.*;

/**
 * Object of another class that contains an object (shortcut "add containing objects to the active selection"): parent, or most overlapping object when the class is not an ancestor (e.g. bacteria and spots, both children of microchannels)
 */
public class ContainingObjectTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();
    static {
        MasterDAOFactory.findModules("bacmman.data_structure.dao");
    }

    static SegmentedObject object(SegmentedObject parent, int oc, int idx, int x, int y, int w, int h) {
        return new SegmentedObject(parent.getFrame(), oc, idx, new Region(new BlankMask(w, h, 1, x, y, 0, 1, 1), idx + 1, true), parent);
    }

    @Test
    public void containingObject() throws Exception {
        Path dir = folder.newFolder("ds").toPath();
        MasterDAO db = MasterDAOFactory.getDAO(dir, "ObjectBox");
        db.setConfigurationReadOnly(false);
        Experiment xp = new Experiment("ds");
        xp.setPath(dir);
        xp.getStructures().insert(new Structure("Microchannels", -1, 0), new Structure("Bacteria", 0, 0), new Structure("Spots", 0, 0));
        xp.createPosition("pos");
        db.setExperiment(xp, true);
        ObjectDAO<?> dao = db.getDao("pos");
        Constructor<SegmentedObjectAccessor> c = SegmentedObjectAccessor.class.getDeclaredConstructor();
        c.setAccessible(true);
        SegmentedObject root = c.newInstance().createRoot(0, new BlankMask(40, 40, 1), dao);
        SegmentedObject mc = object(root, 0, 0, 0, 0, 20, 40);
        SegmentedObjectFactory f0 = new SegmentedObjectFactory(0);
        f0.setChildren(root, Arrays.asList(mc));
        SegmentedObject b0 = object(mc, 1, 0, 0, 0, 20, 15), b1 = object(mc, 1, 1, 0, 20, 20, 15);
        new SegmentedObjectFactory(1).setChildren(mc, Arrays.asList(b0, b1));
        SegmentedObject spot = object(mc, 2, 0, 5, 24, 3, 3), outside = object(mc, 2, 1, 5, 16, 3, 3);
        new SegmentedObjectFactory(2).setChildren(mc, Arrays.asList(spot, outside));
        assertEquals("bacterium containing the spot (not an ancestor of spots: most overlapping)", b1, spot.getParent(1));
        assertEquals("ancestor", mc, spot.getParent(0));
        assertEquals("same class: the object itself", spot, spot.getParent(2));
        assertNull("spot between the bacteria: no containing bacterium", outside.getParent(1));
        // other direction: objects contained in an object (shortcut "add contained objects")
        assertEquals("spots of the bacterium (not a parent of spots: overlapping)", Arrays.asList(spot), b1.getChildren(2).collect(java.util.stream.Collectors.toList()));
        assertEquals("no spot in the other bacterium", 0, b0.getChildren(2).count());
        assertEquals("descendants", 2, mc.getChildren(2).count());
        db.clearCache(true, true, true);
    }
}
