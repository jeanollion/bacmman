package bacmman.processing.optimization;

import bacmman.configuration.parameters.*;
import bacmman.processing.tracking_evaluation.ObjectMatcher;

/**
 * Parameters of the matching between curated objects and result objects ({@link ObjectMatcher})
 */
public class ObjectMatcherParameter {
    final EnumChoiceParameter<ObjectMatcher.MODE> mode = new EnumChoiceParameter<>("Matching", ObjectMatcher.MODE.values(), ObjectMatcher.MODE.OVERLAP).setHint("How a result object is matched to a curated object: <ul><li>OVERLAP: overlap larger than a proportion of the curated object (suited to cells)</li><li>CENTER_TO_CENTER / BORDER_TO_BORDER: distance smaller than a threshold, one-to-one (suited to spots)</li></ul>");
    final BoundedNumberParameter minOverlap = new BoundedNumberParameter("Min. Overlap Proportion", 3, 0.5, 0, 1).setHint("Minimal overlap, as a proportion of the size of the curated object");
    final BoundedNumberParameter maxDistance = new BoundedNumberParameter("Max. Distance", 3, 3, 0, null).setHint("Maximal distance between matched objects");
    final BooleanParameter calibrated = new BooleanParameter("Calibrated Distance", false).setHint("Distance in calibrated unit (otherwise in pixels)");
    final ConditionalParameter<ObjectMatcher.MODE> cond = new ConditionalParameter<>(mode)
            .setActionParameters(ObjectMatcher.MODE.OVERLAP, minOverlap)
            .setActionParameters(ObjectMatcher.MODE.CENTER_TO_CENTER, maxDistance, calibrated)
            .setActionParameters(ObjectMatcher.MODE.BORDER_TO_BORDER, maxDistance, calibrated);

    public ObjectMatcherParameter(ObjectMatcher.MODE defaultMode, double defaultMaxDistance) {
        mode.setSelectedEnum(defaultMode);
        maxDistance.setValue(defaultMaxDistance);
    }

    public ConditionalParameter<ObjectMatcher.MODE> getParameter() {
        return cond;
    }

    public ObjectMatcherParameter setDistance(ObjectMatcher.MODE mode, double maxDistance, boolean calibrated) {
        this.mode.setSelectedEnum(mode);
        this.maxDistance.setValue(maxDistance);
        this.calibrated.setSelected(calibrated);
        return this;
    }

    public ObjectMatcherParameter setOverlap(double minOverlapProportion) {
        this.mode.setSelectedEnum(ObjectMatcher.MODE.OVERLAP);
        this.minOverlap.setValue(minOverlapProportion);
        return this;
    }

    public ObjectMatcher getMatcher() {
        ObjectMatcher.MODE m = mode.getSelectedEnum();
        if (ObjectMatcher.MODE.OVERLAP.equals(m)) return ObjectMatcher.overlap(minOverlap.getDoubleValue(), 0);
        return ObjectMatcher.distance(m, maxDistance.getDoubleValue(), calibrated.getSelected());
    }
}
