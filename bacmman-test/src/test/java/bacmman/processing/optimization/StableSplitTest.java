package bacmman.processing.optimization;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.Structure;
import bacmman.data_structure.*;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.image.BlankMask;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Constructor;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

/**
 * Split of curated data between optimization and evaluation (role SPLIT): tracks added to the curated data (human-in-the-loop) do not move the others
 */
public class StableSplitTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();
    static {
        MasterDAOFactory.findModules("bacmman.data_structure.dao");
    }

    /** one track per parent object (microchannel) of the first frame */
    static List<CuratedTracks.Track> tracks(MasterDAO<?, ?> db, int n) throws Exception {
        Constructor<SegmentedObjectAccessor> c = SegmentedObjectAccessor.class.getDeclaredConstructor();
        c.setAccessible(true);
        SegmentedObject root = c.newInstance().createRoot(0, new BlankMask(10 * n, 10, 1), db.getDao("pos"));
        List<SegmentedObject> mcs = new ArrayList<>();
        for (int i = 0; i < n; ++i) mcs.add(new SegmentedObject(0, 0, i, new Region(new BlankMask(5, 10, 1, 10 * i, 0, 0, 1, 1), i + 1, true), root));
        return mcs.stream().map(m -> new CuratedTracks.Track("pos", Collections.singletonList(m), new HashMap<>(), o -> true)).collect(Collectors.toList());
    }

    static Set<String> ids(List<CuratedTracks.Track> l) {
        return l.stream().map(CuratedTracks::identity).collect(Collectors.toSet());
    }

    @Test
    public void addedTracksDoNotMoveTheOthers() throws Exception {
        Path dir = folder.newFolder("ds").toPath();
        MasterDAO db = MasterDAOFactory.getDAO(dir, "ObjectBox");
        db.setConfigurationReadOnly(false);
        Experiment xp = new Experiment("ds");
        xp.setPath(dir);
        xp.getStructures().insert(new Structure("Microchannels", -1, 0));
        xp.createPosition("pos");
        db.setExperiment(xp, true);
        List<CuratedTracks.Track> all = tracks(db, 12);
        List<List<CuratedTracks.Track>> before = CuratedTracks.of(all.subList(0, 8)).stableSplit();
        List<List<CuratedTracks.Track>> after = CuratedTracks.of(all).stableSplit(); // 4 tracks added
        System.out.println("split of 8 tracks: " + before.get(0).size() + " / " + before.get(1).size() + ", of 12 tracks: " + after.get(0).size() + " / " + after.get(1).size());
        assertTrue("optimization tracks kept", ids(after.get(0)).containsAll(ids(before.get(0))));
        assertTrue("evaluation tracks kept", ids(after.get(1)).containsAll(ids(before.get(1))));
        assertFalse(before.get(0).isEmpty());
        assertFalse(before.get(1).isEmpty());
        // alternate split: adding a track in the middle moves the following tracks
        List<CuratedTracks.Track> withInserted = new ArrayList<>(all.subList(0, 8));
        withInserted.add(1, all.get(8));
        List<List<CuratedTracks.Track>> alternate = CuratedTracks.of(withInserted).split(), alternateBefore = CuratedTracks.of(all.subList(0, 8)).split();
        assertFalse("previous behavior: tracks move", ids(alternate.get(1)).containsAll(ids(alternateBefore.get(1))));
        // two tracks: both sides non-empty
        List<List<CuratedTracks.Track>> two = CuratedTracks.of(all.subList(0, 2)).stableSplit();
        assertEquals(1, two.get(0).size());
        assertEquals(1, two.get(1).size());
        db.clearCache(true, true, true);
    }
}
