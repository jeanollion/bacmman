package bacmman.plugins.plugins.optimization;

import bacmman.plugins.Hint;

public class SpotDetectionProblem extends AbstractOptimizationProblem implements Hint {
    public SpotDetectionProblem() {
        super(new SpotDetectionObjective(), null);
    }

    @Override
    public String getHintText() {
        return "Spot detection: segmentation stage only, scored by sensitivity, specificity relaxed by quality and discrimination of false positives by quality (spots matched center to center). When the tracker segments and tracks jointly, a single joint stage is run with the tracking objective";
    }
}
