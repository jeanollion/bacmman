package bacmman.data_structure.review;

import bacmman.configuration.parameters.BoundedNumberParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.data_structure.RegionPopulation;
import bacmman.data_structure.SegmentedObject;
import bacmman.image.Image;
import bacmman.plugins.Optimizable;
import bacmman.plugins.Segmenter;
import bacmman.plugins.plugins.segmenters.SimpleThresholder;
import bacmman.plugins.plugins.thresholders.ConstantValue;
import bacmman.processing.optimization.EvaluationMonitor;
import bacmman.processing.optimization.OptimizationHint;

import java.util.Collections;
import java.util.List;

/**
 * Test segmenter that takes about 1 s per parent object, and checks the cancellation of a parameter optimization every 20 ms (as the spot segmenters do between their steps)
 */
public class SlowTestSegmenter implements Segmenter, Optimizable {
    BoundedNumberParameter threshold = new BoundedNumberParameter("Threshold", 1, 10, 0, 200).setEmphasized(true);

    @Override
    public RegionPopulation runSegmenter(Image input, int objectClassIdx, SegmentedObject parent) {
        for (int i = 0; i < 50; ++i) {
            EvaluationMonitor.check(parent);
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return SimpleThresholder.run(input, new ConstantValue(threshold.getDoubleValue()), parent, true, false);
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{threshold};
    }

    @Override
    public List<OptimizationHint> getOptimizationHints() {
        return Collections.singletonList(OptimizationHint.of(threshold).range(5, 90).stage(OptimizationHint.STAGE.SEGMENTATION));
    }
}
