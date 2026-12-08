package bacmman.plugins.plugins.optimization;

import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.PluginParameter;
import bacmman.plugins.*;

public class CellTrackingProblem implements TrackingProblem, Hint {
    final PluginParameter<TrackingObjective> objective = new PluginParameter<>("Objective", TrackingObjective.class, new AOGMObjective(), false).setHint("How the tracking is scored (pre-configured for cells). It can be adjusted, e.g. the importance of missed links versus wrong links");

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
        return "Tunes cell tracking: the links between cells are compared to the curated tracks. The segmentation is not changed (except with joint segmentation and tracking).<br><br>Technical: tracking objective AOGM, cells matched by overlap";
    }
}
