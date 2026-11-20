package bacmman.plugins.plugins.linkers;

import bacmman.configuration.parameters.*;
import bacmman.data_structure.GraphObject;
import bacmman.plugins.Hint;
import bacmman.plugins.Linker;
import bacmman.plugins.plugins.trackers.NestedSpotTracker;
import bacmman.processing.linking.LinkingProblem;

import java.util.EnumSet;

/**
 * Linking algorithm of {@link NestedSpotTracker} before linking plugins existed: LAP (frame-to-frame linking then gap closing) with rules for low-quality spots. The rules are applied by {@link NestedSpotTracker} (they need to remove spots); used by another tracker, this plugin performs plain LAP linking.
 * Its parameters were parameters of {@link NestedSpotTracker} (configurations saved before are initialized from them).
 */
public class NestedSpotLAPLinker implements Linker, Hint {
    NumberParameter spotQualityThreshold = new NumberParameter<>("Spot Quality Threshold", 3, 3.5).setEmphasized(true).setHint("Faint spots below this quality are kept only if they can be linked to reliable spots. Lower it to keep fainter spots, raise it to remove more false detections.<br />Only used when segmentation and tracking are run together. Spots with a quality at least equal to this threshold are high-quality spots (HQ), the others are low-quality spots (LQ). Frame-to-frame linking is first done between HQ spots only, then LQ spots are added. LQ spots that are not linked, directly or through other spots, to a HQ spot are removed, and a track cannot start with a LQ spot followed by a gap. The quality value is given by the segmenter, or computed by the tracker (see <em>Compute Spot Quality</em>)");
    NumberParameter maxGap = new BoundedNumberParameter("Maximum Frame Gap", 0, 1, 0, null).setEmphasized(true).setHint("Maximum number of consecutive frames in which a spot can be missing (e.g. not detected) while still being linked across the gap. 0: spots are only linked between consecutive frames.<br />Links across gaps are made in the second linking step (gap closing): their distance is limited by <em>Maximum Linking Distance</em> and increased by <em>Gap Distance Penalty</em> for each missing frame");
    NumberParameter maxLinkingDistance = new BoundedNumberParameter("Maximum Linking Distance (FTF)", 2, 0.4, 0, null).setEmphasized(true).setHint("Largest distance a spot can move between two consecutive frames. Increase it if tracks are broken because spots move fast; decrease it to avoid wrong links between close spots.<br />Used in the first linking step (frame-to-frame linking). The distance is measured after correction for the growth and motion of the bacteria (see the help of the tracker and <em>Distance Direction</em>)"+NestedSpotTracker.calibrationTT);
    NumberParameter maxLinkingDistanceGC = new BoundedNumberParameter("Maximum Linking Distance", 2, 0.75, 0, null).setEmphasized(true).setHint("Largest distance allowed when linking spots across missing frames. It should be at least equal to <em>Maximum Linking Distance (FTF)</em>.<br />Used in the second linking step (gap closing), which links the ends of the track fragments obtained by frame-to-frame linking, across gaps of up to <em>Maximum Frame Gap</em> frames (and creates splits or merges if allowed). The distance compared to this value includes the gap penalty: corrected distance + <em>Gap Distance Penalty</em> × number of missing frames"+NestedSpotTracker.calibrationTT);
    BooleanParameter allowSplitting = new BooleanParameter("Allow splitting", false).setHint("If set, a spot can be linked to two spots in the following frames, e.g. when a spot divides, or when two close spots that were seen as one become separated.<br />Splits are created in the gap-closing step, within <em>Maximum Linking Distance</em>");
    BooleanParameter allowMerging = new BooleanParameter("Allow merging", false).setHint("If set, two spots can be linked to the same spot in a following frame, e.g. when two spots become too close to be separated.<br />Merges are created in the gap-closing step, within <em>Maximum Linking Distance</em>");

    public NestedSpotLAPLinker() {}

    public NestedSpotLAPLinker setLinkingMaxDistance(double maxDist, double maxDistGapClosing, int maxFrameGap) {
        maxLinkingDistance.setValue(maxDist);
        maxLinkingDistanceGC.setValue(maxDistGapClosing);
        maxGap.setValue(maxFrameGap);
        return this;
    }

    public NestedSpotLAPLinker setSpotQualityThreshold(double threshold) {
        spotQualityThreshold.setValue(threshold);
        return this;
    }

    public double getMaxLinkingDistance() {return maxLinkingDistance.getDoubleValue();}
    public double getMaxLinkingDistanceGC() {return maxLinkingDistanceGC.getDoubleValue();}
    public int getMaxGap() {return maxGap.getIntValue();}
    public double getSpotQualityThreshold() {return spotQualityThreshold.getDoubleValue();}
    public boolean allowSplitting() {return allowSplitting.getSelected();}
    public boolean allowMerging() {return allowMerging.getSelected();}

    @Override
    public <S extends GraphObject<S>> void configure(LinkingProblem<S> problem) {
        double u = problem.getDistanceUnit();
        problem.setMaxDistance(maxLinkingDistance.getDoubleValue() * u)
                .setGaps(maxGap.getIntValue(), maxLinkingDistanceGC.getDoubleValue() * u)
                .setSplitAndMerge(allowSplitting.getSelected(), allowMerging.getSelected())
                .setQualityThreshold(spotQualityThreshold.getDoubleValue());
    }

    @Override
    public EnumSet<FEATURE> supportedFeatures() {
        return EnumSet.of(FEATURE.GAPS, FEATURE.SPLIT_MERGE);
    }

    @Override
    public <S extends GraphObject<S>> LinkingResult<S> link(LinkingProblem<S> problem) {
        return new LAPLinkerPlugin().link(problem); // plain LAP: the low-quality spot rules are applied by NestedSpotTracker
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{maxLinkingDistance, maxLinkingDistanceGC, maxGap, spotQualityThreshold, allowSplitting, allowMerging};
    }

    @Override
    public String getHintText() {
        return "LAP algorithm (Jaqaman et al., Nat Methods 2008; implementation by Jean-Yves Tinevez for TrackMate): spots are first linked between successive frames, then track segments are linked across gaps (and splits / merges are created if allowed).<br />With NestedSpotTracker, when segmentation and tracking are run together, low-quality spots (see <em>Spot Quality Threshold</em>) are kept only if they can be linked to high-quality spots";
    }
}
