package bacmman.plugins.plugins.trackers;

import bacmman.configuration.experiment.ProcessingChain;
import bacmman.configuration.parameters.*;
import bacmman.plugins.plugins.linkers.ILPLinker;
import bacmman.plugins.plugins.processing_pipeline.SegmentAndTrack;
import bacmman.plugins.plugins.processing_pipeline.SegmentThenTrack;
import bacmman.plugins.plugins.segmenters.SpotSegmenter;
import bacmman.processing.bacteria_spine.BacteriaSpineLocalizer;
import bacmman.processing.optimization.OptimizationHints;
import org.junit.Test;

import java.util.List;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

/**
 * Optimization hints of the spot trackers (GenericTracker with ILPLinker, NestedSpotTracker)
 */
public class SpotTrackerOptimizationHintsTest {

    static List<String> hinted(ProcessingChain pc) {
        return OptimizationHints.collect(pc).stream().map(e -> e.spec.getPath().get(e.spec.getPath().size() - 1)).collect(Collectors.toList());
    }

    static OptimizationHints.Entry entry(ProcessingChain pc, String name) {
        return OptimizationHints.collect(pc).stream().filter(e -> name.equals(e.spec.getPath().get(e.spec.getPath().size() - 1))).findFirst().orElse(null);
    }

    static Parameter find(Parameter root, String name) {
        if (root instanceof ConditionalParameter && name.equals(root.getName())) return (Parameter) ((ConditionalParameter<?>) root).getActionableParameter();
        if (name.equals(root.getName())) return root;
        if (root instanceof ContainerParameter) {
            for (Object c : ((ContainerParameter<?, ?>) root).getChildren()) {
                Parameter r = find((Parameter) c, name);
                if (r != null) return r;
            }
        }
        return null;
    }

    /** linker hints follow the current layout: split / merge distances and extra costs only when set, spine choices of the tracker not selected by default */
    @Test
    public void genericTrackerHints() {
        ILPLinker l = new ILPLinker();
        GenericTracker t = new GenericTracker().setLinker(l);
        ProcessingChain pc = new ProcessingChain("Processing Pipeline");
        pc.setPlugin(new SegmentThenTrack(new SpotSegmenter(), t));
        List<String> h = hinted(pc);
        assertTrue(h.toString(), h.contains("Distance Scale"));
        assertFalse(h.contains("Split Distance"));
        OptimizationHints.Entry growth = entry(pc, BacteriaSpineLocalizer.PROJECTION_NAME);
        assertNotNull(h.toString(), growth);
        assertFalse(growth.spec.isOptimized());

        PluginParameter<?> linkerParam = (PluginParameter<?>) find(pc, "Linking Algorithm");
        ((BooleanParameter) find(linkerParam, "Allow Splits")).setSelected(true);
        ((NumberParameter<?>) find(linkerParam, "Split Distance")).setValue(3);
        ((NumberParameter<?>) find(linkerParam, "Max. Children")).setValue(3);
        h = hinted(pc);
        assertTrue(h.toString(), h.contains("Split Cost"));
        assertTrue(h.toString(), h.contains("Split Distance"));
        assertTrue(h.toString(), h.contains("Extra Child Cost"));
        assertFalse(entry(pc, "Split Distance").spec.isOptimized());
    }

    /** NestedSpotTracker: linking distances; quality thresholds only when segmentation and tracking are run together */
    @Test
    public void nestedSpotTrackerHints() {
        ProcessingChain pc = new ProcessingChain("Processing Pipeline");
        pc.setPlugin(new SegmentAndTrack(new NestedSpotTracker()));
        List<String> h = hinted(pc);
        assertTrue(h.toString(), h.contains("Maximum Linking Distance (FTF)"));
        assertTrue(h.toString(), h.contains("Maximum Linking Distance"));
        assertTrue(h.toString(), h.contains("Spot Quality Threshold"));
        assertFalse(entry(pc, "Maximum Frame Gap").spec.isOptimized());

        ProcessingChain pc2 = new ProcessingChain("Processing Pipeline");
        pc2.setPlugin(new SegmentThenTrack(new SpotSegmenter(), new NestedSpotTracker()));
        List<String> h2 = hinted(pc2);
        assertTrue(h2.toString(), h2.contains("Maximum Linking Distance (FTF)"));
        assertFalse(h2.toString(), h2.contains("Spot Quality Threshold"));
    }
}
