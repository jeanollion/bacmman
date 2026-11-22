package bacmman.plugins.plugins.optimization;

import bacmman.configuration.parameters.BooleanParameter;
import bacmman.configuration.parameters.ConditionalParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.PluginParameter;
import bacmman.plugins.Hint;
import bacmman.plugins.OptimizationProblem;
import bacmman.plugins.SegmentationObjective;
import bacmman.plugins.TrackingObjective;

public class CustomOptimizationProblem implements OptimizationProblem, Hint {
    final BooleanParameter segStage = new BooleanParameter("Segmentation Stage", true);
    final PluginParameter<SegmentationObjective> segObjective = new PluginParameter<>("Segmentation Objective", SegmentationObjective.class, true).setHint("No selection: default objective of the pipeline");
    final ConditionalParameter<Boolean> segCond = new ConditionalParameter<>(segStage).setActionParameters(true, segObjective);
    final BooleanParameter trackStage = new BooleanParameter("Tracking Stage", true);
    final PluginParameter<TrackingObjective> trackObjective = new PluginParameter<>("Tracking Objective", TrackingObjective.class, true).setHint("No selection: default objective of the pipeline");
    final ConditionalParameter<Boolean> trackCond = new ConditionalParameter<>(trackStage).setActionParameters(true, trackObjective);

    public CustomOptimizationProblem setStages(boolean segmentation, boolean tracking) {
        segStage.setSelected(segmentation);
        trackStage.setSelected(tracking);
        return this;
    }

    @Override
    public boolean segmentationStage() {
        return segStage.getSelected();
    }

    @Override
    public boolean trackingStage() {
        return trackStage.getSelected();
    }

    @Override
    public SegmentationObjective getSegmentationObjective() {
        return segObjective.isOnePluginSet() ? segObjective.instantiatePlugin() : null;
    }

    @Override
    public TrackingObjective getTrackingObjective() {
        return trackObjective.isOnePluginSet() ? trackObjective.instantiatePlugin() : null;
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{segCond, trackCond};
    }

    @Override
    public String getHintText() {
        return "Stages and objectives chosen by the user. Objectives that are not set are given by the pipeline (segmenter or tracker)";
    }
}
