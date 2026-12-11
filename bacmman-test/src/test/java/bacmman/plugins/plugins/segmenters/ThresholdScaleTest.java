package bacmman.plugins.plugins.segmenters;

import bacmman.configuration.experiment.ProcessingChain;
import bacmman.configuration.parameters.*;
import bacmman.plugins.Plugin;
import bacmman.plugins.plugins.processing_pipeline.SegmentOnly;
import bacmman.plugins.plugins.thresholders.ConstantValue;
import bacmman.processing.optimization.OptimizationSettings;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Scale of the search of seed (intensity) thresholds: logarithmic when the intensity is normalized (0 is the background level), linear without normalization (raw intensity with an arbitrary offset, e.g. camera baseline)
 */
public class ThresholdScaleTest {
    static {
        bacmman.plugins.PluginFactory.findPlugins("bacmman.plugins.plugins");
    }

    /** @return position of the current value in the range [value / 4, value × 4]: 0.5 on a logarithmic scale, 0.2 on a linear scale */
    static double position(Plugin segmenter, String normalization, String... path) {
        for (Parameter p : segmenter.getParameters()) if (p instanceof ConditionalParameter && ((ConditionalParameter<?>) p).getActionableParameter().getName().equals("Intensity normalization")) ((AbstractChoiceParameter) ((ConditionalParameter<?>) p).getActionableParameter()).setSelectedItem(normalization);
        ProcessingChain pc = new ProcessingChain("Processing Chain");
        pc.setPlugin(new SegmentOnly((bacmman.plugins.Segmenter) segmenter));
        for (OptimizationSettings.Resolved r : pc.getOptimizationSettings().resolve(pc)) {
            if (!r.spec.getPath().subList(r.spec.getPath().size() - path.length, r.spec.getPath().size()).equals(java.util.Arrays.asList(path))) continue;
            bacmman.processing.optimization.TunableParameter t = r.spec.tunable(pc);
            return t.toUnit(t.get());
        }
        throw new IllegalArgumentException("not found: " + String.join("/", path));
    }

    @Test
    public void spotSegmenterRS() {
        SpotSegmenter seg = new SpotSegmenter().setSecondMap(SpotSegmenter.SECOND_MAP.RADIAL_SYMMETRY).setRadialSymmetryThld(2).setGaussianThld(2);
        assertEquals("normalized: logarithmic", 0.5, position(seg, "CENTER_SCALE", "Seed Threshold"), 1e-6);
        assertEquals("not normalized: linear", 0.2, position(seg, "NONE", "Seed Threshold"), 1e-6);
        assertEquals("radial symmetry (never offset): logarithmic", 0.5, position(seg, "NONE", "Radial Symmetry Threshold"), 1e-6);
    }

    @Test
    public void spotSegmenter() {
        SpotSegmenter seg = new SpotSegmenter();
        assertEquals("normalized: logarithmic", 0.5, position(seg, "CENTER_SCALE", "Seed Threshold"), 1e-6);
        assertEquals("not normalized: linear", 0.2, position(seg, "NONE", "Seed Threshold"), 1e-6);
        assertEquals("laplacian (offset-free): logarithmic", 0.5, position(seg, "NONE", "Seed Laplacian Threshold"), 1e-6);
    }
}
