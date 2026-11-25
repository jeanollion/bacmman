package bacmman.processing.linking.ilp;

import bacmman.configuration.parameters.GroupParameter;
import bacmman.configuration.parameters.NumberParameter;
import bacmman.plugins.plugins.linkers.ILPLinker;
import bacmman.processing.linking.CandidateGraph;
import bacmman.processing.linking.LinkingProblem;
import bacmman.processing.linking.ilp.ILPLinkerTest.Pt;
import bacmman.processing.optimization.OptimizationHints;
import org.junit.Test;

import java.util.*;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

public class DistanceScaleTest {
    @org.junit.BeforeClass
    public static void plugins() {
        bacmman.plugins.PluginFactory.findPlugins("bacmman.plugins.plugins");
    }

    static double linkCost(double distanceScale) {
        List<Pt> pts = Arrays.asList(new Pt(0, 0), new Pt(1, 0.3));
        LinkingProblem<Pt> pb = ILPLinkerTest.problem(pts, 1, 0).setDistanceScale(distanceScale);
        ILPCosts c = new ILPCosts();
        c.distanceWeight = 2;
        AbstractLinkingSolver<Pt> s = new ILPSolver<>(new CandidateGraph<>(pb, false, false), c);
        return s.edgeCost(s.graph.edges.get(0));
    }

    @Test
    public void linkCostInUnitsOfTheScale() {
        assertEquals(2 * 0.09, linkCost(Double.NaN), 1e-9); // no scale: maximal distance (1)
        assertEquals(2 * 0.09, linkCost(0), 1e-9);
        assertEquals(2, linkCost(0.3), 1e-9); // a link at the scale costs the distance weight
        assertEquals(2 * 9, linkCost(0.1), 1e-9);
    }

    @Test
    public void hints() {
        ILPLinker l = new ILPLinker();
        GroupParameter root = new GroupParameter("root", l.getParameters());
        List<OptimizationHints.Entry> entries = OptimizationHints.collect(new bacmman.configuration.parameters.PluginParameter<>("Linker", bacmman.plugins.Linker.class, l, false));
        Map<String, OptimizationHints.Entry> byName = entries.stream().collect(Collectors.toMap(e -> e.spec.getPath().get(e.spec.getPath().size() - 1), e -> e, (a, b) -> a));
        assertTrue(byName.toString(), byName.containsKey("Distance Scale"));
        assertTrue(byName.get("Distance Scale").hint.isSelectedByDefault());
        assertTrue("maximal distance follows the scale", byName.get("Maximum Linking Distance (FTF)").spec.isDerived());
        assertTrue(byName.get("Track Start Cost").hint.isSelectedByDefault());
        assertFalse(byName.get("Distance Cost").hint.isSelectedByDefault());
        // track-length terms are proposed, not selected
        ProcessingOptimizationBenchmark.findChoice(root, "Expected Track Length").setSelectedItem("GAUSSIAN");
        entries = OptimizationHints.collect(new bacmman.configuration.parameters.PluginParameter<>("Linker", bacmman.plugins.Linker.class, l, false));
        OptimizationHints.Entry mean = entries.stream().filter(e -> e.spec.getPath().contains("Mean Length")).findAny().orElse(null);
        assertNotNull(mean);
        assertFalse(mean.hint.isSelectedByDefault());
        // legacy configurations (no scale): maximal distances are not derived
        ((NumberParameter<?>) ProcessingOptimizationBenchmark.findByName(root, "Distance Scale")).setValue(0);
        entries = OptimizationHints.collect(new bacmman.configuration.parameters.PluginParameter<>("Linker", bacmman.plugins.Linker.class, l, false));
        assertTrue(entries.stream().noneMatch(e -> e.spec.getPath().contains("Distance Scale")));
    }
}
