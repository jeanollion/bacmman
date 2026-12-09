package bacmman.plugins.plugins.optimization;

import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.PluginParameter;
import bacmman.plugins.*;

public class SpotTrackingProblem implements TrackingProblem, Hint {
    final PluginParameter<TrackingObjective> objective = new PluginParameter<>("Objective", TrackingObjective.class, new AOGMObjective().setMatching(bacmman.processing.tracking_evaluation.ObjectMatcher.MODE.CENTER_TO_CENTER, 3, false), false).setHint("How the tracking is scored. Pre-configured for spots: AOGM Objective, spots paired when their centers are within 3 pixels (see its <em>Matching</em>). Alternatives:<ul><li>Link Error Count Objective: only the link errors, all counted the same</li><li>Segmentation And Link Error Count Objective: also counts missed and false spots, when the tracker chooses which spots are kept</li></ul>After changing the objective, set its <em>Matching</em> to CENTER_TO_CENTER (spots)");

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
        return "Tunes spot tracking: the links between spots, and the choice of the spots that are kept, are compared to the curated tracks. The detection of the spots is not changed.<br><br>Technical: tracking objective AOGM, spots matched center to center (3 pixels); the segmentation is fixed (current segmentation parameters)";
    }
}
