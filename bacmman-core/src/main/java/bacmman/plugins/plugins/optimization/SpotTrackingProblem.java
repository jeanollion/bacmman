package bacmman.plugins.plugins.optimization;

import bacmman.plugins.Hint;

public class SpotTrackingProblem extends AbstractOptimizationProblem implements Hint {
    public SpotTrackingProblem() {
        super(new SpotDetectionObjective(), new AOGMObjective().setMatching(bacmman.processing.tracking_evaluation.ObjectMatcher.MODE.CENTER_TO_CENTER, 3, false));
    }

    @Override
    public String getHintText() {
        return "Spot detection and tracking: segmentation stage scored by spot detection, then tracking stage (linking and spot selection) scored by AOGM, spots matched center to center. When the tracker segments and tracks jointly, a single joint stage is run with the tracking objective";
    }
}
