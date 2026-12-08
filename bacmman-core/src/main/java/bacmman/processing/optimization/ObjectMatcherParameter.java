package bacmman.processing.optimization;

import bacmman.configuration.parameters.*;
import bacmman.processing.tracking_evaluation.ObjectMatcher;

/**
 * Parameters of the matching between curated objects and result objects ({@link ObjectMatcher})
 */
public class ObjectMatcherParameter {
    final EnumChoiceParameter<ObjectMatcher.MODE> mode = new EnumChoiceParameter<>("Matching", ObjectMatcher.MODE.values(), ObjectMatcher.MODE.OVERLAP).setHint("How a detected object is paired with a curated object:<ul><li>OVERLAP: they overlap enough (suited to cells)</li><li>CENTER_TO_CENTER: their centers are close enough (suited to spots)</li><li>BORDER_TO_BORDER: their contours are close enough</li></ul><br><br>Technical: CENTER_TO_CENTER and BORDER_TO_BORDER match one-to-one, the closest pairs first, below the maximal distance");
    final BoundedNumberParameter minOverlap = new BoundedNumberParameter("Min. Overlap Proportion", 3, 0.5, 0, 1).setHint("How much a detected object must overlap a curated object to be paired with it, as a proportion of the curated object. Higher values are stricter: shifted or smaller objects count as errors.<br><br>Technical: minimal overlap divided by the size of the curated object");
    final BoundedNumberParameter maxDistance = new BoundedNumberParameter("Max. Distance", 3, 3, 0, null).setHint("How close a detected object must be to a curated object to be paired with it. Larger values tolerate less precise positions, but may pair neighboring objects by mistake.<br><br>Technical: maximal distance between matched objects (centers or borders, see <em>Matching</em>), in pixels unless <em>Calibrated Distance</em>");
    final BooleanParameter calibrated = new BooleanParameter("Calibrated Distance", false).setHint("Whether the maximal distance is in physical units (e.g. µm) rather than in pixels.<br><br>Technical: the distance is scaled by the pixel size of the dataset");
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
