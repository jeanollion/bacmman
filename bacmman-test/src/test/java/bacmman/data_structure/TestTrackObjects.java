package bacmman.data_structure;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.Structure;
import bacmman.data_structure.dao.MemoryMasterDAO;
import bacmman.data_structure.dao.ObjectDAO;
import bacmman.data_structure.dao.UUID;
import bacmman.image.BlankMask;

import java.util.ArrayList;
import java.util.List;

/**
 * Minimal in-memory dataset to build objects and links in tests of other packages (constructors of objects and editors are package-private):
 * one object class, a parent track of root objects, objects are 4 x 4 squares at a given X position
 */
public class TestTrackObjects {
    public final List<SegmentedObject> roots = new ArrayList<>();
    public final TrackLinkEditor editor = new TrackLinkEditor(0);
    public final SegmentedObjectFactory factory = new SegmentedObjectFactory(0);

    public TestTrackObjects(int nFrames) {
        Experiment xp = new Experiment("test", new Structure("cells"));
        xp.createPosition("p");
        MemoryMasterDAO<String, ?> mDAO = new MemoryMasterDAO<>(new SegmentedObjectAccessor(), UUID.generator());
        mDAO.setExperiment(xp, true);
        ObjectDAO dao = mDAO.getDao("p");
        for (int f = 0; f < nFrames; ++f) {
            SegmentedObject r = new SegmentedObject(f, new BlankMask(1000, 20, 1), dao);
            r.setChildren(new ArrayList<>(), 0);
            roots.add(r);
        }
        SegmentedObjectUtils.setTrackLinks(roots);
    }

    /**
     * creates a 4x4 square object at frame f and position x
     */
    public SegmentedObject object(int f, int x) {
        SegmentedObject root = roots.get(f);
        int idx = root.getDirectChildren(0).size();
        SegmentedObject o = new SegmentedObject(f, 0, idx, new Region(new BlankMask(4, 4, 1, x, 8, 0, 1, 1), idx + 1, true).setIsAbsoluteLandmark(true), root);
        root.getDirectChildren(0).add(o);
        o.setTrackHead(o, false, false, null);
        return o;
    }
}
