package bacmman.processing.linking.ilp;

import bacmman.configuration.parameters.GroupParameter;
import bacmman.plugins.plugins.linkers.ILPLinker;
import bacmman.processing.linking.TrackLengthParameter;
import bacmman.processing.optimization.ModelFitting;
import bacmman.processing.optimization.OptimizationRun;
import bacmman.processing.optimization.ParameterSpec;
import org.json.simple.JSONObject;
import org.junit.Test;

import java.util.*;

import static org.junit.Assert.*;

public class TrackLengthParameterTest {

    static List<TrackLengthParameter.Sample> samples(int... lengths) {
        List<TrackLengthParameter.Sample> res = new ArrayList<>();
        for (int l : lengths) res.add(new TrackLengthParameter.Sample(l, true));
        res.add(new TrackLengthParameter.Sample(100, false)); // censored: ignored
        return res;
    }

    @Test
    public void fit() {
        TrackLengthParameter p = new TrackLengthParameter();
        assertNotNull(p.getFitStatus());
        String d = p.fit(samples(18, 20, 22, 19, 21));
        assertTrue(d, d.contains("5 complete tracks"));
        assertEquals(TrackLengthParameter.DISTRIBUTION.GAUSSIAN, p.getDistribution()); // NONE → GAUSSIAN
        assertEquals(20, p.getMean(), 1e-9);
        assertEquals(Math.sqrt(2.5) / 20, p.getRelativeSD(), 1e-3);
        assertNull(p.getFitStatus());
        p.setDistribution(TrackLengthParameter.DISTRIBUTION.GAUSSIAN, 25, 0.3, 0.3);
        assertNotNull("modified after the fit", p.getFitStatus());
        try {
            p.fit(samples(10, 12));
            fail("too few complete tracks");
        } catch (IllegalArgumentException e) {
            // expected
        }
        // JSON round trip keeps the fit
        p.fit(samples(18, 20, 22, 19, 21));
        TrackLengthParameter q = new TrackLengthParameter();
        q.initFromJSONEntry(p.toJSONEntry());
        assertEquals(20, q.getMean(), 1e-9);
        assertNull(q.getFitStatus());
        assertNull(p.duplicate().getFitStatus());
    }

    /** the expected track length of an ILPLinker is a fittable model when the track length is set; fitted values are recorded as run values */
    @Test
    public void fittableInLinker() {
        ILPLinker l = new ILPLinker();
        GroupParameter root = new GroupParameter("root", l.getParameters());
        assertNull(ModelFitting.fittableModels(root).get(ModelFitting.TASK.TRACK_LENGTH));
        l.setTrackLength(TrackLengthParameter.DISTRIBUTION.GAUSSIAN, 20, 0.4, 1);
        List<String> path = ModelFitting.fittableModels(root).get(ModelFitting.TASK.TRACK_LENGTH);
        assertNotNull(path);
        assertSame(l.getExpectedTrackLength(), new ParameterSpec(path).get(root));
        assertNotNull(l.getCosts().trackLength);
        l.getExpectedTrackLength().fit(samples(30, 32, 28, 31, 29));
        Object v = OptimizationRun.getValue(l.getExpectedTrackLength());
        assertTrue(v instanceof JSONObject);
        assertTrue(OptimizationRun.describeValue(v), OptimizationRun.describeValue(v).contains("mean 30.0"));
        ILPLinker l2 = new ILPLinker().setTrackLength(TrackLengthParameter.DISTRIBUTION.GAUSSIAN, 20, 0.4, 1);
        GroupParameter root2 = new GroupParameter("root", l2.getParameters());
        assertTrue(OptimizationRun.setValues(root2, Collections.singletonMap(path, v)).isEmpty());
        assertEquals(30, l2.getExpectedTrackLength().getMean(), 1e-9);
        // track length off: no track-length terms
        l2.setTrackLength(null, 0, 0, 0);
        assertNull(l2.getCosts().trackLength);
        assertNull(ModelFitting.fittableModels(root2).get(ModelFitting.TASK.TRACK_LENGTH));
    }

    /** separate maximal numbers of children (splits) and parents (merges) */
    @Test
    public void maxChildrenAndParents() {
        ILPCosts c = new ILPCosts();
        c.maxChildren = 3;
        c.maxParents = 2;
        assertEquals(3, c.maxLinks(true));
        assertEquals(2, c.maxLinks(false));
        assertEquals(c.extraChildCost, c.extraLinkCost(true), 0);
        assertEquals(0, c.extraLinkCost(false), 0);
    }
}
