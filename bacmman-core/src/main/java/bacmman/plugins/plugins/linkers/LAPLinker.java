package bacmman.plugins.plugins.linkers;

import bacmman.configuration.parameters.*;
import bacmman.data_structure.GraphObject;
import bacmman.data_structure.Region;
import bacmman.plugins.Hint;
import bacmman.plugins.Linker;
import bacmman.processing.linking.LinkingProblem;
import bacmman.processing.linking.ObjectSelection;
import bacmman.processing.matching.ObjectGraph;
import bacmman.processing.matching.trackmate.Spot;
import org.jgrapht.graph.DefaultWeightedEdge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.EnumSet;

/**
 * LAP linking (frame-to-frame linking, then gap closing, splits and merges), with an optional selection of the objects (see {@link ObjectSelection}): trackers that support it (e.g. DistanceTracker) keep low-quality objects only if they are linked to high-quality objects
 */
public class LAPLinker implements Linker, Hint {
    public final static Logger logger = LoggerFactory.getLogger(LAPLinker.class);
    static final String UNIT = "<br />Unit: distance unit of the tracker that uses this linker";
    BoundedNumberParameter distanceScale = new BoundedNumberParameter("Distance Scale", 3, 0.2, 0, null).setEmphasized(true).setHint("Typical distance between an object and its position in the next frame (e.g. the median displacement of the objects between successive frames). The maximal distances and the gap distance penalty are multiples of this scale, so that a single value adapts the linking to faster or slower objects" + UNIT);
    BoundedNumberParameter maxDistanceFTF = new BoundedNumberParameter("Max. Distance", 2, 2, 0, null).setEmphasized(true).setHint("Largest distance between objects of successive frames that can be linked, in units of the <em>Distance Scale</em>. Used in the first linking step (frame-to-frame linking)");
    BoundedNumberParameter maxGap = new BoundedNumberParameter("Maximum Frame Gap", 0, 1, 0, null).setEmphasized(true).setHint("Maximum number of consecutive frames in which an object can be missing while still being linked across the gap. 0: links only between successive frames");
    BoundedNumberParameter maxDistanceGC = new BoundedNumberParameter("Max. Gap Distance", 2, 3.75, 0, null).setEmphasized(true).setHint("Largest distance between objects that can be linked across missing frames, and largest distance of split / merge links, in units of the <em>Distance Scale</em> (gap distance penalty included). Used in the second linking step (gap closing), which links the ends of the track segments obtained by frame-to-frame linking");
    BoundedNumberParameter gapPenalty = new BoundedNumberParameter("Gap Distance Penalty", 3, 0.75, 0, null).setHint("Makes links across missing frames less likely: each missing frame adds this value (in units of the <em>Distance Scale</em>) to the distance between the two objects. The penalized distance is compared to <em>Max. Gap Distance</em> and is the cost of the link");
    BooleanParameter allowSplitting = new BooleanParameter("Allow splitting", false).setHint("If set, an object can be linked to two objects of the next frame. Splits are created in the gap-closing step");
    BooleanParameter allowMerging = new BooleanParameter("Allow merging", false).setHint("If set, two objects can be linked to the same object of the next frame. Merges are created in the gap-closing step");
    final ObjectSelection selection = new ObjectSelection(false, false);

    public LAPLinker setDistances(double scale, double maxDistanceFactor, int maxGap, double maxGapDistanceFactor, double gapPenaltyFactor) {
        distanceScale.setValue(scale);
        maxDistanceFTF.setValue(maxDistanceFactor);
        this.maxGap.setValue(maxGap);
        maxDistanceGC.setValue(maxGapDistanceFactor);
        gapPenalty.setValue(gapPenaltyFactor);
        return this;
    }

    public LAPLinker setSplitAndMerge(boolean split, boolean merge) {
        allowSplitting.setSelected(split);
        allowMerging.setSelected(merge);
        return this;
    }

    @Override
    public ObjectSelection getObjectSelection() {
        return selection;
    }

    @Override
    public <S extends GraphObject<S>> void configure(LinkingProblem<S> problem) {
        double u = problem.getDistanceUnit() * distanceScale.getDoubleValue();
        problem.setDistanceScale(u)
                .setMaxDistance(maxDistanceFTF.getDoubleValue() * u)
                .setGaps(maxGap.getIntValue(), maxDistanceGC.getDoubleValue() * u)
                .setGapDistancePenalty(gapPenalty.getDoubleValue() * u)
                .setSplitAndMerge(allowSplitting.getSelected(), allowMerging.getSelected());
        if (selection.selectsObjects()) problem.setQualityThreshold(selection.getScoreThreshold());
    }

    @Override
    public EnumSet<FEATURE> supportedFeatures() {
        return EnumSet.of(FEATURE.GAPS, FEATURE.SPLIT_MERGE);
    }

    /**
     * Generic LAP linking: objects below the minimal score of the selection are not linked (the rules for low-quality objects are applied by the trackers that support them)
     */
    @Override
    public <S extends GraphObject<S>> LinkingResult<S> link(LinkingProblem<S> problem) {
        double minScore = selection.getMinScore();
        bacmman.processing.matching.LAPLinker<ProxySpot<S>> lap = new bacmman.processing.matching.LAPLinker<>((Region r, int frame) -> {
            S s = problem.getMapper().getGraphObject(r);
            if (s == null) return null;
            if (problem.hasQuality() && (problem.getQuality(s) < problem.getMinQuality() || problem.getQuality(s) < minScore)) return null;
            return new ProxySpot<>(s, problem);
        });
        problem.getMapper().regions().forEach(r -> lap.addObject(r, problem.getMapper().getGraphObject(r).getFrame()));
        ObjectGraph<S> result = new ObjectGraph<>(problem.getMapper(), true);
        if (lap.graphObjectMapper.isEmpty()) return new LinkingResult<>(result, null);
        boolean ok = lap.processFTF(problem.getMaxDistance());
        boolean segments = problem.getMaxGap() > 0 || problem.allowSplit() || problem.allowMerge();
        if (ok && segments) ok = lap.processSegments(Math.max(problem.getSplitMergeDistance(), Math.max(problem.getMaxDistance(), problem.getMaxDistanceGap())), problem.getMaxGap(), problem.allowSplit(), problem.allowMerge());
        if (!ok) throw new RuntimeException("LAP linking failed: " + lap.errorMessage);
        for (DefaultWeightedEdge e : lap.getEdges()) {
            ProxySpot<S> source = lap.getObject(e, true);
            ProxySpot<S> target = lap.getObject(e, false);
            result.addEdge(source.object, target.object, problem.squareDistance(source.object, target.object));
        }
        return new LinkingResult<>(result, null);
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{distanceScale, maxDistanceFTF, maxGap, maxDistanceGC, gapPenalty, allowSplitting, allowMerging, selection.getParameter()};
    }

    @Override
    public String getHintText() {
        return "Links objects with the LAP algorithm (Jaqaman et al., Nat Methods 2008; implementation by Jean-Yves Tinevez for TrackMate): objects are first linked between successive frames, then the resulting track segments are linked across gaps, and splits and merges are added if allowed. Each step minimizes the sum of the costs (square distances), but decisions taken frame-to-frame are not revised." +
                "<br />With an <em>Object Selection</em>, trackers that support it (e.g. DistanceTracker) link the high-quality objects first, and keep low-quality objects only if they are linked to high-quality objects (they fill gaps or extend tracks); objects below the minimal quality are discarded";
    }

    /**
     * Wraps a graph object into a {@link Spot} whose distance is the one of the problem (+∞ beyond the maximal distances or the maximal gap)
     */
    static class ProxySpot<S extends GraphObject<S>> extends Spot<ProxySpot<S>> {
        final S object;
        final LinkingProblem<S> problem;
        ProxySpot(S object, LinkingProblem<S> problem) {
            super(0, 0, 0, 1, 1);
            this.object = object;
            this.problem = problem;
            putFeature(Spot.FRAME, (double) object.getFrame());
        }

        @Override
        public double squareDistanceTo(ProxySpot<S> other) {
            return Math.min(problem.linkSquareDistance(object, other.object), problem.eventOnlyLinkSquareDistance(object, other.object)); // split / merge links: only used by the segment step (frame-to-frame linking is limited to the maximal distance)
        }
    }
}
