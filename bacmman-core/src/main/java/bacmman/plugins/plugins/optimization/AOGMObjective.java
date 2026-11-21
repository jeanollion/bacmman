package bacmman.plugins.plugins.optimization;

import bacmman.configuration.parameters.BoundedNumberParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.data_structure.SegmentedObject;
import bacmman.plugins.Hint;
import bacmman.plugins.TrackingObjective;
import bacmman.processing.optimization.CuratedSample;
import bacmman.processing.optimization.ObjectMatcherParameter;
import bacmman.processing.optimization.ObjectiveScore;
import bacmman.processing.tracking_evaluation.ObjectMatcher;
import bacmman.processing.tracking_evaluation.TrackGraphComparison;

import java.util.EnumMap;
import java.util.List;

/**
 * Tracking criterion: AOGM (acyclic oriented graph matching, as in the Cell Tracking Challenge TRA measure), i.e. the weighted number of operations to transform the tracked graph into the curated graph
 */
public class AOGMObjective implements TrackingObjective, Hint {
    final ObjectMatcherParameter matcher = new ObjectMatcherParameter(ObjectMatcher.MODE.OVERLAP, 3);
    final BoundedNumberParameter wNS = new BoundedNumberParameter("Split Object Weight", 3, 5, 0, null).setHint("Weight of an object that matches several curated objects (NS)");
    final BoundedNumberParameter wFN = new BoundedNumberParameter("Missed Object Weight", 3, 10, 0, null).setHint("Weight of a curated object without matching object (FN)");
    final BoundedNumberParameter wFP = new BoundedNumberParameter("False Object Weight", 3, 1, 0, null).setHint("Weight of an object without matching curated object (FP)");
    final BoundedNumberParameter wED = new BoundedNumberParameter("Wrong Link Weight", 3, 1, 0, null).setHint("Weight of a link to delete (ED)");
    final BoundedNumberParameter wEA = new BoundedNumberParameter("Missed Link Weight", 3, 1.5, 0, null).setHint("Weight of a link to add (EA)");
    final BoundedNumberParameter wEC = new BoundedNumberParameter("Link Type Weight", 3, 1, 0, null).setHint("Weight of a link whose type (continuation / division / merge) is wrong (EC)");

    public AOGMObjective setMatching(ObjectMatcher.MODE mode, double maxDistance, boolean calibrated) {
        matcher.setDistance(mode, maxDistance, calibrated);
        return this;
    }

    public AOGMObjective setOverlapMatching(double minOverlapProportion) {
        matcher.setOverlap(minOverlapProportion);
        return this;
    }

    public ObjectMatcher getMatcher() {
        return matcher.getMatcher();
    }

    public TrackGraphComparison.Weights getWeights() {
        TrackGraphComparison.Weights w = TrackGraphComparison.Weights.ctc();
        w.weights.put(TrackGraphComparison.ERROR.NS, wNS.getDoubleValue());
        w.weights.put(TrackGraphComparison.ERROR.FN, wFN.getDoubleValue());
        w.weights.put(TrackGraphComparison.ERROR.FP, wFP.getDoubleValue());
        w.weights.put(TrackGraphComparison.ERROR.ED, wED.getDoubleValue());
        w.weights.put(TrackGraphComparison.ERROR.EA, wEA.getDoubleValue());
        w.weights.put(TrackGraphComparison.ERROR.EC, wEC.getDoubleValue());
        return w;
    }

    @Override
    public ObjectiveScore evaluate(List<CuratedSample> samples) {
        TrackGraphComparison comp = new TrackGraphComparison(matcher.getMatcher()).setWeights(getWeights());
        double aogm = 0, aogm0 = 0;
        int curated = 0, result = 0;
        EnumMap<TrackGraphComparison.ERROR, Integer> counts = new EnumMap<>(TrackGraphComparison.ERROR.class);
        for (CuratedSample s : samples) {
            TrackGraphComparison.Result<SegmentedObject, SegmentedObject> r = comp.compare(s.groundTruthView(true), s.resultView(true));
            aogm += r.aogm();
            aogm0 += r.aogm0();
            curated += r.getGroundTruthObjects();
            result += r.getResultObjects();
            for (TrackGraphComparison.ERROR e : TrackGraphComparison.ERROR.values()) counts.merge(e, r.count(e), Integer::sum);
        }
        ObjectiveScore res = new ObjectiveScore(aogm).put("AOGM", aogm).put("AOGM0", aogm0).put("TRA", aogm0 == 0 ? Double.NaN : 1 - Math.min(aogm, aogm0) / aogm0).put("curated", curated).put("objects", result);
        counts.forEach((e, c) -> res.put(e.name(), c));
        return res;
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{matcher.getParameter(), wNS, wFN, wFP, wED, wEA, wEC};
    }

    @Override
    public String getHintText() {
        return "Tracking criterion: AOGM, weighted number of operations (object / link additions and deletions) to transform the tracked graph into the curated graph. Default weights are those of the Cell Tracking Challenge TRA measure";
    }
}
