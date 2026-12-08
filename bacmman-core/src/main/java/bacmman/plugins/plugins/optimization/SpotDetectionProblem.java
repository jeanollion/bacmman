package bacmman.plugins.plugins.optimization;

import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.PluginParameter;
import bacmman.plugins.*;

public class SpotDetectionProblem implements SegmentationProblem, Hint {
    final PluginParameter<SegmentationObjective> objective = new PluginParameter<>("Objective", SegmentationObjective.class, new SpotDetectionObjective(), false).setHint("How the detection is scored (pre-configured for spots). It can be adjusted, e.g. the importance of missed spots versus false spots");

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
        return "Tunes a spot detection: detected spots are compared to curated spots by the distance between their centers, and scored by missed spots and by false spots that a quality threshold could not remove (see <em>Spot Detection Objective</em>).<br><br>Technical: segmentation objective SpotDetectionObjective, objects matched center to center";
    }
}
