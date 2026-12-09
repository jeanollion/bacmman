package bacmman.plugins.plugins.optimization;

import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.PluginParameter;
import bacmman.plugins.*;

public class SpotDetectionProblem implements SegmentationProblem, Hint {
    final PluginParameter<SegmentationObjective> objective = new PluginParameter<>("Objective", SegmentationObjective.class, new SpotDetectionObjective(), false).setHint("How the detection is scored. Pre-configured for spots: Spot Detection Objective, spots paired when their centers are within 1 pixel (see its <em>Matching</em>). Alternative: Segmentation Error Count Objective (missed and false spots, all counted the same; set its <em>Matching</em> to CENTER_TO_CENTER)");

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
