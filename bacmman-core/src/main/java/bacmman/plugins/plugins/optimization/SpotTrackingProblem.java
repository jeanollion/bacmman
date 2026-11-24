package bacmman.plugins.plugins.optimization;

import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.PluginParameter;
import bacmman.plugins.*;

public class SpotTrackingProblem implements TrackingProblem, Hint {
    final PluginParameter<TrackingObjective> objective = new PluginParameter<>("Objective", TrackingObjective.class, new AOGMObjective().setMatching(bacmman.processing.tracking_evaluation.ObjectMatcher.MODE.CENTER_TO_CENTER, 3, false), false).setHint("Objective of the tracking stage (pre-configured for spots: can be adjusted)");

    @Override
    public TrackingObjective getObjective() {
        return objective.instantiatePlugin();
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{objective};
    }

    @Override
    public String getHintText() {
        return "Spot tracking: linking and spot selection scored by AOGM, spots matched center to center. The segmentation is fixed (current segmentation parameters)";
    }
}
