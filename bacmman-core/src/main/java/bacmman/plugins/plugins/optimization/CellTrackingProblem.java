package bacmman.plugins.plugins.optimization;

import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.PluginParameter;
import bacmman.plugins.*;

public class CellTrackingProblem implements TrackingProblem, Hint {
    final PluginParameter<TrackingObjective> objective = new PluginParameter<>("Objective", TrackingObjective.class, new AOGMObjective(), false).setHint("How the tracking is scored. Pre-configured for cells: AOGM Objective, cells paired by overlap (see its <em>Matching</em>). Alternatives:<ul><li>Link Error Count Objective: only the link errors, all counted the same</li><li>Segmentation And Link Error Count Objective: also counts missed, false, cut and merged cells, when the tracker modifies the segmentation</li></ul>");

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
