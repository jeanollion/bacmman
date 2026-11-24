package bacmman.plugins.plugins.optimization;

import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.PluginParameter;
import bacmman.plugins.*;

public class SpotDetectionProblem implements SegmentationProblem, Hint {
    final PluginParameter<SegmentationObjective> objective = new PluginParameter<>("Objective", SegmentationObjective.class, new SpotDetectionObjective(), false).setHint("Objective of the segmentation stage (pre-configured for spots: can be adjusted)");

    @Override
    public SegmentationObjective getObjective() {
        return objective.instantiatePlugin();
    }

    @Override
    public TrackingProblem getDefaultTrackingProblem() {
        return new SpotTrackingProblem();
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{objective};
    }

    @Override
    public String getHintText() {
        return "Spot detection: segmentation scored by sensitivity, specificity relaxed by quality and discrimination of false positives by quality (spots matched center to center)";
    }
}
