package bacmman.plugins.plugins.optimization;

import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.PluginParameter;
import bacmman.plugins.*;

public class CellSegmentationProblem implements SegmentationProblem, Hint {
    final PluginParameter<SegmentationObjective> objective = new PluginParameter<>("Objective", SegmentationObjective.class, new SegmentationAccuracyObjective(), false).setHint("Objective of the segmentation stage (pre-configured for cells: can be adjusted)");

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
        return "Cell segmentation: scored by missed, false, over- and under-segmented objects and contour accuracy (objects matched by overlap)";
    }
}
