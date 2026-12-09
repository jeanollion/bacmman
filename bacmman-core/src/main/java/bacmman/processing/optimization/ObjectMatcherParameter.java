package bacmman.processing.optimization;

import bacmman.configuration.parameters.*;
import bacmman.data_structure.Region;
import bacmman.processing.tracking_evaluation.ObjectMatcher;

import java.util.Collection;

/**
 * Parameters of the matching between curated objects and result objects ({@link ObjectMatcher}), shared by all optimization objectives
 */
public class ObjectMatcherParameter {
    public static final String NAME = "Matching";
    final EnumChoiceParameter<ObjectMatcher.MODE> mode = new EnumChoiceParameter<>(NAME, ObjectMatcher.MODE.values(), ObjectMatcher.MODE.OVERLAP).setHint("How an object of the result is paired with a curated object. Every error count of the score depends on it: a result object that is not paired is a false object, a curated object that is not paired is a missed object.<ul>"
            + "<li><b>OVERLAP</b>: the two objects overlap enough (see the parameters below). Suited to cells and to objects whose contours matter. It is the only mode that can detect cut objects (over-segmentation) and merged objects (under-segmentation)</li>"
            + "<li><b>CENTER_TO_CENTER</b>: their centers are close enough. Suited to spots, whose size and contour are not precise</li>"
            + "<li><b>BORDER_TO_BORDER</b>: their contours are close enough (touching or overlapping objects are at distance 0). Suited to small objects of irregular shape</li></ul>"
            + "Technical: CENTER_TO_CENTER and BORDER_TO_BORDER pair objects one to one, the closest pairs first, up to <em>Max. Distance</em>. OVERLAP: each pair of overlapping objects is tested by the overlap rule; metrics that need a one-to-one pairing (spot detection, AOGM) pair each curated object with the result object that overlaps it most, if that pair passes the rule");
    final BoundedNumberParameter minOverlap = new BoundedNumberParameter("Min. Overlap Proportion", 3, 0.5, 0, 1).setHint("How much two objects must overlap to be paired, as a proportion of the size of the reference object (see <em>Proportion Of</em>). Higher values are stricter: shifted, too small or too large objects count as errors.<ul>"
            + "<li><b>0.5</b> (default): more than half of the reference object is covered. With <em>Proportion Of</em> = CURATED_OBJECT, a curated object can then be paired with one result object only</li>"
            + "<li><b>0.8</b>: strict: the contours must coincide well</li>"
            + "<li><b>0.2</b>: tolerant: a rough contour is enough. Risk: a result object can be paired with a neighboring curated object</li>"
            + "<li><b>0</b>: the proportion is not checked: any overlap is enough (or only the absolute criterion if one is set)</li></ul>"
            + "Technical: |curated ∩ result| ≥ value × |reference|");
    final EnumChoiceParameter<ObjectMatcher.OVERLAP_REFERENCE> reference = new EnumChoiceParameter<>("Proportion Of", ObjectMatcher.OVERLAP_REFERENCE.values(), ObjectMatcher.OVERLAP_REFERENCE.SMALLER_OBJECT).setHint("Which object the <em>Min. Overlap Proportion</em> refers to:<ul>"
            + "<li><b>SMALLER_OBJECT</b>: the smaller of the two objects. The objects are paired when one is mostly inside the other: a piece of a cut cell is paired with the cell (counted as over-segmentation), and a merged object is paired with each cell it contains (under-segmentation). Choose it to count cuts and merges</li>"
            + "<li><b>CURATED_OBJECT</b>: the curated object must be mostly covered (rule of the Cell Tracking Challenge). Small pieces of a cut cell are not paired with it: they count as false objects, and the cell as missed if no piece covers enough of it</li></ul>"
            + "Technical: reference size = min(|curated|, |result|) or |curated|");
    final EnumChoiceParameter<ObjectMatcher.ABSOLUTE_CRITERION> absolute = new EnumChoiceParameter<>("Absolute Overlap", ObjectMatcher.ABSOLUTE_CRITERION.values(), ObjectMatcher.ABSOLUTE_CRITERION.NONE).setHint("Optional second rule on the overlap in pixels, independent of the size of the objects:<ul>"
            + "<li><b>NONE</b> (default): only the proportion counts</li>"
            + "<li><b>REQUIRED</b>: the objects must also overlap by at least this number of pixels. Use it so that tiny objects are not paired just because they are inside a cell (e.g. a 3-pixel fragment fully inside a curated cell)</li>"
            + "<li><b>SUFFICIENT</b>: an overlap of at least this number of pixels is enough, even if the proportion is not reached. Use it so that a large object that covers a curated cell is paired with it, even though the cell is a small part of it (e.g. merged cells with Proportion Of = CURATED_OBJECT)</li></ul>"
            + "Technical: pair accepted if proportion AND absolute (REQUIRED), proportion OR absolute (SUFFICIENT)");
    final EnumChoiceParameter<UNIT> absoluteUnit = new EnumChoiceParameter<>("Unit", UNIT.values(), UNIT.PROPORTION_OF_MEDIAN_SIZE).setHint("How the minimal absolute overlap is given:<ul>"
            + "<li><b>PROPORTION_OF_MEDIAN_SIZE</b>: as a proportion of the typical (median) size of the curated objects: adapts to the magnification and to the type of object</li>"
            + "<li><b>PIXELS</b>: a fixed number of pixels (voxels in 3D)</li></ul>");
    final BoundedNumberParameter absolutePixels = new BoundedNumberParameter("Min. Overlap (pixels)", 1, 10, 0, null).setHint("Minimal overlap in pixels (voxels in 3D)");
    final BoundedNumberParameter absoluteMedian = new BoundedNumberParameter("Min. Overlap (median size)", 3, 0.5, 0, null).setHint("Minimal overlap, as a proportion of the median size of the curated objects of the evaluation. E.g. 0.5: at least half the size of a typical curated object.<br><br>Technical: minimal overlap = value × median size of all the curated objects used for the evaluation");
    final ConditionalParameter<UNIT> absoluteUnitCond = new ConditionalParameter<>(absoluteUnit).setActionParameters(UNIT.PIXELS, absolutePixels).setActionParameters(UNIT.PROPORTION_OF_MEDIAN_SIZE, absoluteMedian);
    final ConditionalParameter<ObjectMatcher.ABSOLUTE_CRITERION> absoluteCond = new ConditionalParameter<>(absolute).setActionParameters(ObjectMatcher.ABSOLUTE_CRITERION.REQUIRED, absoluteUnitCond).setActionParameters(ObjectMatcher.ABSOLUTE_CRITERION.SUFFICIENT, absoluteUnitCond);
    final BoundedNumberParameter maxDistance = new BoundedNumberParameter("Max. Distance", 3, 3, 0, null).setHint("How close a result object must be to a curated object to be paired with it. Larger values tolerate less precise positions, but may pair an object with a neighboring curated object. A good value is about the radius of the objects (e.g. of a spot); the distance between two neighboring objects is an upper limit.<br><br>Technical: maximal distance between the centers (CENTER_TO_CENTER) or the contours (BORDER_TO_BORDER), in pixels unless <em>Calibrated Distance</em>");
    final BooleanParameter calibrated = new BooleanParameter("Calibrated Distance", false).setHint("Whether <em>Max. Distance</em> is in physical units (e.g. µm) rather than in pixels.<br><br>Technical: the distance is multiplied by the pixel size of the dataset");
    final ConditionalParameter<ObjectMatcher.MODE> cond = new ConditionalParameter<>(mode)
            .setActionParameters(ObjectMatcher.MODE.OVERLAP, minOverlap, reference, absoluteCond)
            .setActionParameters(ObjectMatcher.MODE.CENTER_TO_CENTER, maxDistance, calibrated)
            .setActionParameters(ObjectMatcher.MODE.BORDER_TO_BORDER, maxDistance, calibrated);

    public enum UNIT {PROPORTION_OF_MEDIAN_SIZE, PIXELS}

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
        return setOverlap(minOverlapProportion, reference.getSelectedEnum());
    }

    public ObjectMatcherParameter setOverlap(double minOverlapProportion, ObjectMatcher.OVERLAP_REFERENCE reference) {
        this.mode.setSelectedEnum(ObjectMatcher.MODE.OVERLAP);
        this.minOverlap.setValue(minOverlapProportion);
        this.reference.setSelectedEnum(reference);
        return this;
    }

    /**
     * @param criterion absolute overlap criterion
     * @param value minimal absolute overlap, in pixels or as a proportion of the median size of the curated objects
     * @param medianProportion whether {@param value} is a proportion of the median size
     */
    public ObjectMatcherParameter setAbsoluteOverlap(ObjectMatcher.ABSOLUTE_CRITERION criterion, double value, boolean medianProportion) {
        absolute.setSelectedEnum(criterion);
        absoluteUnit.setSelectedEnum(medianProportion ? UNIT.PROPORTION_OF_MEDIAN_SIZE : UNIT.PIXELS);
        (medianProportion ? absoluteMedian : absolutePixels).setValue(value);
        return this;
    }

    /**
     * @return matcher; if the absolute overlap is relative to the median size of the curated objects, it is computed on the objects given to each matching call (see {@link #getMatcher(Collection)})
     */
    public ObjectMatcher getMatcher() {
        ObjectMatcher.MODE m = mode.getSelectedEnum();
        if (ObjectMatcher.MODE.OVERLAP.equals(m)) {
            boolean median = UNIT.PROPORTION_OF_MEDIAN_SIZE.equals(absoluteUnit.getSelectedEnum());
            return ObjectMatcher.overlap(minOverlap.getDoubleValue(), reference.getSelectedEnum(), absolute.getSelectedEnum(), median ? 0 : absolutePixels.getDoubleValue(), median ? absoluteMedian.getDoubleValue() : Double.NaN);
        }
        return ObjectMatcher.distance(m, maxDistance.getDoubleValue(), calibrated.getSelected());
    }

    /**
     * @param curated all curated objects of the evaluation: reference of the median size
     */
    public ObjectMatcher getMatcher(Collection<Region> curated) {
        return getMatcher().resolve(curated);
    }

    /**
     * @param samples curated samples of the evaluation: reference of the median size
     */
    public ObjectMatcher getMatcher(java.util.List<CuratedSample> samples) {
        ObjectMatcher m = getMatcher();
        if (!m.dependsOnGroundTruthSize()) return m;
        return m.resolve(samples.stream().flatMap(s -> s.groundTruth.values().stream()).flatMap(Collection::stream).map(bacmman.data_structure.SegmentedObject::getRegion).collect(java.util.stream.Collectors.toList()));
    }

    /**
     * Initializes the overlap rule from the matching parameters of {@link bacmman.plugins.plugins.measurements.SegmentationAndTrackingMetrics} (former parameters of the error count objective)
     * @param proportionMode whether the overlap proportion is checked
     * @param absoluteMode absolute criterion (NONE if not checked)
     */
    public void setFromLegacy(boolean proportionMode, double proportion, ObjectMatcher.ABSOLUTE_CRITERION absoluteMode, boolean medianProportion, double absoluteValue) {
        setOverlap(proportionMode ? proportion : 0, ObjectMatcher.OVERLAP_REFERENCE.SMALLER_OBJECT);
        if (!ObjectMatcher.ABSOLUTE_CRITERION.NONE.equals(absoluteMode)) setAbsoluteOverlap(absoluteMode, absoluteValue, medianProportion);
        else absolute.setSelectedEnum(ObjectMatcher.ABSOLUTE_CRITERION.NONE);
    }
}
