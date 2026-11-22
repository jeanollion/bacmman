package bacmman.plugins.plugins.optimization;

import bacmman.plugins.Hint;

public class CellSegmentationProblem extends AbstractOptimizationProblem implements Hint {
    public CellSegmentationProblem() {
        super(new SegmentationAccuracyObjective(), null);
    }

    @Override
    public String getHintText() {
        return "Cell segmentation: segmentation stage only, scored by missed, false, over- and under-segmented objects and contour accuracy (objects matched by overlap). When the tracker segments and tracks jointly, a single joint stage is run with the tracking objective";
    }
}
