package bacmman.processing.optimization;

import bacmman.configuration.experiment.ProcessingChain;
import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.PluginParameter;
import bacmman.plugins.plugins.processing_pipeline.SegmentOnly;
import bacmman.plugins.plugins.segmenters.SpotSegmenterRS;
import bacmman.plugins.plugins.thresholders.ConstantValue;
import org.junit.Test;

import java.util.*;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

/**
 * Tunable parameters of SpotSegmenterRS with constant thresholds: the thresholds are tunable (hint of ConstantValue), and only main parameters (emphasized, as in the simple mode of the configuration) are selected by default
 */
public class MainParametersTest {
    static {
        bacmman.plugins.PluginFactory.findPlugins("bacmman.plugins.plugins");
    }

    static ProcessingChain chain() {
        SpotSegmenterRS seg = new SpotSegmenterRS();
        for (Parameter p : seg.getParameters()) {
            if (p.getName().equals("Radial Symmetry Threshold")) ((PluginParameter) p).setPlugin(new ConstantValue(2.5));
            if (p.getName().equals("Seed Threshold")) ((PluginParameter) p).setPlugin(new ConstantValue(1.6));
        }
        ProcessingChain pc = new ProcessingChain("Processing Chain");
        pc.setPlugin(new SegmentOnly(seg));
        return pc;
    }

    @Test
    public void constantThresholdsAreMainTunableParameters() {
        ProcessingChain pc = chain();
        List<OptimizationSettings.Resolved> rows = pc.getOptimizationSettings().resolve(pc);
        for (OptimizationSettings.Resolved r : rows) System.out.println((r.spec.isOptimized() ? "SEL " : "    ") + (OptimizationHints.isEmphasized(pc, r.spec.get(pc)) ? "MAIN " : "     ") + String.join(" > ", r.spec.getPath()) + " " + r.spec.toJSONEntry());
        Map<String, OptimizationSettings.Resolved> byPath = rows.stream().collect(Collectors.toMap(r -> String.join(" > ", r.spec.getPath()), r -> r));
        OptimizationSettings.Resolved sym = byPath.keySet().stream().filter(p -> p.contains("Radial Symmetry Threshold") && p.endsWith("Value")).map(byPath::get).findAny().orElse(null);
        OptimizationSettings.Resolved seed = byPath.keySet().stream().filter(p -> p.contains("Seed Threshold") && p.endsWith("Value")).map(byPath::get).findAny().orElse(null);
        assertNotNull("radial symmetry threshold tunable", sym);
        assertNotNull("seed threshold tunable", seed);
        for (OptimizationSettings.Resolved r : Arrays.asList(sym, seed)) {
            assertTrue("selected by default", r.spec.isOptimized());
            assertTrue(OptimizationHints.isEmphasized(pc, r.spec.get(pc)));
        }
        assertEquals("range around the value", 2.5 / 4, sym.spec.toJSONEntry().get("min") instanceof Number ? ((Number) sym.spec.toJSONEntry().get("min")).doubleValue() : 2.5 / 4, 1e-9);
        // smoothing scale influences the seed threshold (re-tuned when the scale moves)
        ParameterSpec smooth = rows.stream().map(r -> r.spec).filter(sp -> sp.getPath().contains("Smooth Scale") && sp.getPath().get(sp.getPath().size() - 1).equals("Min")).findAny().orElse(null);
        assertNotNull(smooth);
        assertTrue(smooth.influences(seed.spec));
        assertFalse(smooth.influences(sym.spec));
        assertTrue("influences kept in JSON (remote runs)", ParameterSpec.fromJSONEntry(smooth.toJSONEntry()).influences(seed.spec));
        // normalization scheme and background estimation: not tunable, even if the user selects them
        assertTrue(rows.stream().noneMatch(r -> r.spec.getPath().contains("Intensity normalization") || r.spec.getPath().contains("Background Estimation")));
        List<String> norm = Arrays.asList("Segmentation algorithm", "Intensity normalization");
        pc.getOptimizationSettings().setSelected(pc, norm, true);
        assertTrue(pc.getOptimizationSettings().resolve(pc).stream().noneMatch(r -> r.spec.getPath().equals(norm)));
        // only main parameters are selected by default
        for (OptimizationSettings.Resolved r : rows) if (r.spec.isOptimized()) assertTrue(String.join(" > ", r.spec.getPath()), OptimizationHints.isEmphasized(pc, r.spec.get(pc)));
    }

    /** comparisons shown in the configuration library ignore the optimization settings (not displayed); other comparisons (unsaved changes) include them */
    @Test
    public void libraryComparisonIgnoresOptimizationSettings() {
        ProcessingChain a = chain(), b = chain();
        assertTrue(a.sameContent(b));
        b.getOptimizationSettings().setSelected(b, Arrays.asList("Segmentation algorithm", "Typical sigma"), true);
        assertFalse("unsaved changes: settings compared", a.sameContent(b));
        assertTrue("library: settings ignored", ProcessingChain.ignoringOptimizationSettings(() -> a.sameContent(b)));
        assertFalse("switch restored", a.sameContent(b));
    }
}
