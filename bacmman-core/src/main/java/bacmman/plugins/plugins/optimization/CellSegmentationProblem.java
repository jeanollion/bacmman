package bacmman.plugins.plugins.optimization;

import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.PluginParameter;
import bacmman.plugins.*;

public class CellSegmentationProblem implements SegmentationProblem, Hint {
    final PluginParameter<SegmentationObjective> objective = new PluginParameter<>("Objective", SegmentationObjective.class, new SegmentationAccuracyObjective(), false).setHint("How the segmentation is scored. Pre-configured for cells: Segmentation Accuracy Objective (weighted errors and contour precision), cells paired by overlap. Alternative: Segmentation Error Count Objective (all errors counted the same, contours ignored)");

    @Override
    public SegmentationObjective getObjective() {
        return objective.instantiatePlugin();
    }

    @Override
    public TrackingProblem getDefaultTrackingProblem() {
        return new CellTrackingProblem();
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{objective};
    }

    @Override
    public String getHintText() {
        return "Tunes a cell segmentation: segmented cells are compared to curated cells by their overlap, and scored by missed cells, false cells, cells cut into pieces or merged together, and the accuracy of the contours.<br><br>Technical: segmentation objective SegmentationAccuracyObjective, objects matched by overlap";
    }
}
