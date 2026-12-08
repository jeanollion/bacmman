package bacmman.plugins.plugins.optimization;

import bacmman.configuration.parameters.BoundedNumberParameter;
import bacmman.configuration.parameters.ConditionalParameter;
import bacmman.configuration.parameters.EnumChoiceParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.data_structure.SegmentedObject;
import bacmman.plugins.Hint;
import bacmman.plugins.TrackingObjective;
import bacmman.processing.optimization.CuratedSample;
import bacmman.processing.optimization.ObjectMatcherParameter;
import bacmman.processing.optimization.ObjectiveScore;
import bacmman.processing.tracking_evaluation.ObjectMatcher;
import bacmman.processing.tracking_evaluation.TrackGraphComparison;

import java.util.*;

/**
 * Tracking criterion: AOGM (acyclic oriented graph matching, as in the Cell Tracking Challenge TRA measure), i.e. the weighted number of operations to transform the tracked graph into the curated graph
 */
public class AOGMObjective implements TrackingObjective, Hint {
    final ObjectMatcherParameter matcher = new ObjectMatcherParameter(ObjectMatcher.MODE.OVERLAP, 3);
    final BoundedNumberParameter wNS = new BoundedNumberParameter("Split Object Weight", 3, 5, 0, null).setHint("Importance of one object of the result that covers several curated objects (e.g. two spots or cells detected as one).<br><br>Technical: weight of the NS operation (split of a result object)");
    final BoundedNumberParameter wFN = new BoundedNumberParameter("Missed Object Weight", 3, 10, 0, null).setHint("Importance of curated objects that are missing in the result. High by default: a missing object also breaks its track.<br><br>Technical: weight of the FN operation (object addition)");
    final BoundedNumberParameter wFP = new BoundedNumberParameter("False Object Weight", 3, 1, 0, null).setHint("Importance of objects of the result that are not curated (false objects).<br><br>Technical: weight of the FP operation (object deletion)");
    final BoundedNumberParameter wED = new BoundedNumberParameter("Wrong Link Weight", 3, 1, 0, null).setHint("Importance of wrong links: two objects linked in the result but not in the curated tracks.<br><br>Technical: weight of the ED operation (edge deletion)");
    final BoundedNumberParameter wEA = new BoundedNumberParameter("Missed Link Weight", 3, 1.5, 0, null).setHint("Importance of missing links: curated links that the result does not have.<br><br>Technical: weight of the EA operation (edge addition)");
    final BoundedNumberParameter wEC = new BoundedNumberParameter("Link Type Weight", 3, 1, 0, null).setHint("Importance of links of the wrong type, e.g. a division linked as a simple continuation.<br><br>Technical: weight of the EC operation (change of the semantics of an edge: continuation, division, merge)");

    public enum REFERENCE {CURATED, DETECTED}
    final EnumChoiceParameter<REFERENCE> reference = new EnumChoiceParameter<>("Reference", REFERENCE.values(), REFERENCE.CURATED).setHint("What the result is compared to:<ul><li>CURATED: all curated objects and links: errors of detection and of tracking both count</li><li>DETECTED: only the curated objects that the detection found, with links bridged across the undetected ones. Use it to judge the tracking alone, without penalizing it for objects the detection missed</li></ul><br><br>Technical: DETECTED evaluates the tracking step (object selection and linking) independently of the segmentation: the reference objects are the curated objects matched by a candidate object given to the tracking step; linking across a missed object is correct, not linking across it is an error. It is only possible when the candidate objects are known (e.g. tracking stage of the parameter optimization), otherwise CURATED is used. When candidate objects are known, the selection of objects by the tracker is also measured (metrics Sel*: proportion of true candidates kept, of false candidates removed, of candidates rightly selected) and the AOGM relative to the detected reference is reported (metrics prefixed by T_)");
    final BoundedNumberParameter maxBridgedGap = new BoundedNumberParameter("Max. Bridged Gap", 0, 3, 0, null).setHint("With Reference = DETECTED: a curated track is still considered continuous across undetected objects if at most this number of frames are missing. Set it like the largest gap the linker can bridge.<br><br>Technical: maximal number of consecutive missing frames between detected curated objects for which a bridged link is created");
    final ConditionalParameter<REFERENCE> referenceCond = new ConditionalParameter<>(reference).setActionParameters(REFERENCE.DETECTED, maxBridgedGap);

    public AOGMObjective setReference(REFERENCE ref, int maxBridgedGap) {
        reference.setSelectedEnum(ref);
        this.maxBridgedGap.setValue(maxBridgedGap);
        return this;
    }

    public AOGMObjective setMaxBridgedGap(int maxBridgedGap) {
        this.maxBridgedGap.setValue(maxBridgedGap);
        return this;
    }

    public AOGMObjective setWeights(double fn, double fp) {
        wFN.setValue(fn);
        wFP.setValue(fp);
        return this;
    }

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

    /** curated objects detected by the candidates of a sample: candidates of the linking stage are the same between evaluations */
    final Map<Map<Integer, List<SegmentedObject>>, Set<SegmentedObject>> detectedCache = new IdentityHashMap<>(); // keys: candidates (identity)

    Set<SegmentedObject> detected(CuratedSample s, ObjectMatcher m) {
        synchronized (detectedCache) {
            Set<SegmentedObject> d = detectedCache.get(s.getCandidates());
            if (d != null) return d;
        }
        Set<SegmentedObject> d = s.detectedGroundTruth(m);
        synchronized (detectedCache) {
            if (detectedCache.size() > 256) detectedCache.clear();
            detectedCache.put(s.getCandidates(), d);
        }
        return d;
    }

    @Override
    public ObjectiveScore evaluate(List<CuratedSample> samples) {
        ObjectMatcher m = matcher.getMatcher();
        TrackGraphComparison comp = new TrackGraphComparison(m).setWeights(getWeights());
        boolean candidates = !samples.isEmpty() && samples.stream().allMatch(s -> s.getCandidates() != null);
        Accumulator cur = new Accumulator(), det = candidates ? new Accumulator() : null;
        int nCand = 0, nTrueCand = 0;
        for (CuratedSample s : samples) {
            cur.add(comp.compare(s.groundTruthView(true), s.resultView(true)));
            if (candidates) {
                Set<SegmentedObject> detected = detected(s, m);
                CuratedSample ref = s.detectedReference(detected, maxBridgedGap.getIntValue());
                det.add(comp.compare(ref.groundTruthView(true), ref.resultView(true)));
                nCand += s.getCandidates().values().stream().mapToInt(List::size).sum();
                nTrueCand += detected.size();
            }
        }
        boolean useDetected = candidates && REFERENCE.DETECTED.equals(reference.getSelectedEnum());
        Accumulator main = useDetected ? det : cur;
        ObjectiveScore res = new ObjectiveScore(main.aogm);
        cur.put(res, "");
        if (candidates) {
            det.put(res, "T_");
            // selection: true candidates = detected curated objects; result objects are candidates
            int keptTrue = det.curated - det.counts.getOrDefault(TrackGraphComparison.ERROR.FN, 0);
            int keptFalse = det.counts.getOrDefault(TrackGraphComparison.ERROR.FP, 0);
            int falseCand = Math.max(0, nCand - nTrueCand);
            res.put("SelCandidates", nCand).put("SelTrueCandidates", nTrueCand).put("SelTrueKept", keptTrue).put("SelFalseKept", keptFalse)
                .put("SelTrueKeptRate", nTrueCand == 0 ? Double.NaN : (double) keptTrue / nTrueCand)
                .put("SelFalseRemovedRate", falseCand == 0 ? Double.NaN : (double) (falseCand - keptFalse) / falseCand)
                .put("SelAccuracy", nCand == 0 ? Double.NaN : (double) (keptTrue + falseCand - keptFalse) / nCand);
        }
        return res;
    }

    static class Accumulator {
        double aogm, aogm0;
        int curated, result;
        final EnumMap<TrackGraphComparison.ERROR, Integer> counts = new EnumMap<>(TrackGraphComparison.ERROR.class);

        void add(TrackGraphComparison.Result<SegmentedObject, SegmentedObject> r) {
            aogm += r.aogm();
            aogm0 += r.aogm0();
            curated += r.getGroundTruthObjects();
            result += r.getResultObjects();
            for (TrackGraphComparison.ERROR e : TrackGraphComparison.ERROR.values()) counts.merge(e, r.count(e), Integer::sum);
        }

        void put(ObjectiveScore res, String prefix) {
            res.put(prefix + "AOGM", aogm).put(prefix + "AOGM0", aogm0).put(prefix + "TRA", aogm0 == 0 ? Double.NaN : 1 - Math.min(aogm, aogm0) / aogm0).put(prefix + "curated", curated).put(prefix + "objects", result);
            counts.forEach((e, c) -> res.put(prefix + e.name(), c));
        }
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{matcher.getParameter(), referenceCond, wNS, wFN, wFP, wED, wEA, wEC};
    }

    @Override
    public String getHintText() {
        return "Scores tracking by counting the corrections needed to turn the result into the curated tracks: objects to add or remove, links to add or remove, links of the wrong type (lower is better). Each kind of correction has a weight: increase a weight to make that kind of error count more.<br><br>Technical: AOGM (acyclic oriented graph matching): weighted number of operations to transform the result graph into the curated graph. The default weights are those of the TRA measure of the Cell Tracking Challenge";
    }
}
