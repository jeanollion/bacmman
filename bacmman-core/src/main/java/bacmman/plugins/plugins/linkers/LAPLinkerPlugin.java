package bacmman.plugins.plugins.linkers;

import bacmman.configuration.parameters.*;
import bacmman.data_structure.GraphObject;
import bacmman.data_structure.Region;
import bacmman.plugins.Hint;
import bacmman.plugins.Linker;
import bacmman.processing.linking.LinkingProblem;
import bacmman.processing.matching.LAPLinker;
import bacmman.processing.matching.ObjectGraph;
import bacmman.processing.matching.trackmate.Spot;
import org.jgrapht.graph.DefaultWeightedEdge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.EnumSet;

/**
 * {@link Linker} that solves a {@link LinkingProblem} with {@link LAPLinker}: frame-to-frame linking, then gap closing (and splits / merges) between track segments.
 * Track-length constraints, object selection, event probabilities and pinned links are ignored.
 */
public class LAPLinkerPlugin implements Linker, Hint {
    public final static Logger logger = LoggerFactory.getLogger(LAPLinkerPlugin.class);
    static final String UNIT = "<br />Unit: distance unit of the tracker that uses this linker";
    BoundedNumberParameter maxDistanceFTF = new BoundedNumberParameter("Maximum Linking Distance (FTF)", 3, 0.4, 0, null).setEmphasized(true).setHint("Largest distance between objects of successive frames that can be linked. Used in the first linking step (frame-to-frame linking)" + UNIT);
    BoundedNumberParameter maxDistanceGC = new BoundedNumberParameter("Maximum Linking Distance", 3, 0.75, 0, null).setEmphasized(true).setHint("Largest distance between objects that can be linked across missing frames, and largest distance of split / merge links. Used in the second linking step (gap closing), which links the ends of the track segments obtained by frame-to-frame linking" + UNIT);
    BoundedNumberParameter maxGap = new BoundedNumberParameter("Maximum Frame Gap", 0, 1, 0, null).setEmphasized(true).setHint("Maximum number of consecutive frames in which an object can be missing while still being linked across the gap. 0: links only between successive frames");
    BooleanParameter allowSplitting = new BooleanParameter("Allow splitting", false).setHint("If set, an object can be linked to two objects of the next frame. Splits are created in the gap-closing step");
    BooleanParameter allowMerging = new BooleanParameter("Allow merging", false).setHint("If set, two objects can be linked to the same object of the next frame. Merges are created in the gap-closing step");

    @Override
    public <S extends GraphObject<S>> void configure(LinkingProblem<S> problem) {
        double u = problem.getDistanceUnit();
        problem.setMaxDistance(maxDistanceFTF.getDoubleValue() * u)
                .setGaps(maxGap.getIntValue(), maxDistanceGC.getDoubleValue() * u)
                .setSplitAndMerge(allowSplitting.getSelected(), allowMerging.getSelected());
    }

    @Override
    public EnumSet<FEATURE> supportedFeatures() {
        return EnumSet.of(FEATURE.GAPS, FEATURE.SPLIT_MERGE);
    }

    @Override
    public <S extends GraphObject<S>> LinkingResult<S> link(LinkingProblem<S> problem) {
        LAPLinker<ProxySpot<S>> lap = new LAPLinker<>((Region r, int frame) -> {
            S s = problem.getMapper().getGraphObject(r);
            if (s == null) return null;
            if (problem.hasQuality() && problem.getQuality(s) < problem.getMinQuality()) return null;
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
        return new Parameter[]{maxDistanceFTF, maxDistanceGC, maxGap, allowSplitting, allowMerging};
    }

    @Override
    public String getHintText() {
        return "Links objects with the LAP algorithm (Jaqaman et al., Nat Methods 2008; implementation by Jean-Yves Tinevez for TrackMate): objects are first linked between successive frames, then the resulting track segments are linked across gaps, and splits and merges are added if allowed. Each step minimizes the sum of the costs (square distances), but decisions taken frame-to-frame are not revised.";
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
