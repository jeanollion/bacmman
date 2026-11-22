package bacmman.plugins.plugins.optimization;

import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.PluginParameter;
import bacmman.plugins.OptimizationProblem;
import bacmman.plugins.SegmentationObjective;
import bacmman.plugins.TrackingObjective;

import java.util.ArrayList;
import java.util.List;

/**
 * Preset of stages and objectives: objectives are pre-configured parameters that the user can adjust
 */
public abstract class AbstractOptimizationProblem implements OptimizationProblem {
    protected final PluginParameter<SegmentationObjective> segmentationObjective;
    protected final PluginParameter<TrackingObjective> trackingObjective;

    protected AbstractOptimizationProblem(SegmentationObjective segmentation, TrackingObjective tracking) {
        segmentationObjective = segmentation == null ? null : new PluginParameter<>("Segmentation Objective", SegmentationObjective.class, segmentation, false);
        trackingObjective = tracking == null ? null : new PluginParameter<>("Tracking Objective", TrackingObjective.class, tracking, false);
    }

    @Override
    public boolean segmentationStage() {
        return segmentationObjective != null;
    }

    @Override
    public boolean trackingStage() {
        return trackingObjective != null;
    }

    @Override
    public SegmentationObjective getSegmentationObjective() {
        return segmentationObjective == null ? null : segmentationObjective.instantiatePlugin();
    }

    @Override
    public TrackingObjective getTrackingObjective() {
        return trackingObjective == null ? null : trackingObjective.instantiatePlugin();
    }

    @Override
    public Parameter[] getParameters() {
        List<Parameter> res = new ArrayList<>(2);
        if (segmentationObjective != null) res.add(segmentationObjective);
        if (trackingObjective != null) res.add(trackingObjective);
        return res.toArray(new Parameter[0]);
    }
}
