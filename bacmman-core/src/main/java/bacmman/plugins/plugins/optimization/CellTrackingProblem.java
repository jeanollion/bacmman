package bacmman.plugins.plugins.optimization;

import bacmman.plugins.Hint;

public class CellTrackingProblem extends AbstractOptimizationProblem implements Hint {
    public CellTrackingProblem() {
        super(new SegmentationAccuracyObjective(), new AOGMObjective());
    }

    @Override
    public String getHintText() {
        return "Cell segmentation and tracking: segmentation stage scored by segmentation accuracy, then tracking stage scored by AOGM, cells matched by overlap. When the tracker segments and tracks jointly, a single joint stage is run with the tracking objective";
    }
}
