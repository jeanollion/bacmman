package bacmman.plugins.plugins.optimization;

import bacmman.configuration.parameters.BoundedNumberParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.data_structure.SegmentedObject;
import bacmman.plugins.Hint;
import bacmman.plugins.SegmentationObjective;
import bacmman.processing.optimization.CuratedSample;
import bacmman.processing.optimization.ObjectMatcherParameter;
import bacmman.processing.optimization.ObjectiveScore;
import bacmman.processing.optimization.QualityDiscrimination;
import bacmman.processing.tracking_evaluation.ObjectMatcher;

import java.util.*;

/**
 * Detection criterion, suited to spots: the segmentation should be sensitive (curated objects are detected), and specific, relaxed by the quality: false positives whose quality discriminates them from curated objects can be removed by object selection and are not penalized.
 * Score (minimized) = miss weight × (1 - sensitivity) + false-positive weight × (1 - precision above the quality threshold) + discrimination weight × (1 - discrimination). See {@link QualityDiscrimination}
 */
public class SpotDetectionObjective implements SegmentationObjective, Hint {
    final ObjectMatcherParameter matcher = new ObjectMatcherParameter(ObjectMatcher.MODE.CENTER_TO_CENTER, 3);
    final BoundedNumberParameter missWeight = new BoundedNumberParameter("Miss Weight", 3, 1, 0, null).setHint("Weight of the proportion of curated objects that are not detected (1 - sensitivity)");
    final BoundedNumberParameter fpWeight = new BoundedNumberParameter("False Positive Weight", 3, 1, 0, null).setHint("Weight of the proportion of false positives among objects above the quality threshold (1 - precision)");
    final BoundedNumberParameter discriminationWeight = new BoundedNumberParameter("Discrimination Weight", 3, 1, 0, null).setHint("Weight of 1 - discrimination: discrimination is the probability that a detected curated object has a higher quality than a false positive above the quality threshold. It rewards qualities that separate true from false positives, and only depends on their ranking (quality formulas can be compared)");
    final BoundedNumberParameter tpRetention = new BoundedNumberParameter("Retained Proportion", 3, 0.95, 0.5, 1).setHint("The quality threshold keeps this proportion of detected curated objects: false positives below it are considered discriminated by their quality");

    public ObjectMatcher getMatcher() {
        return matcher.getMatcher();
    }

    public SpotDetectionObjective setMatching(ObjectMatcher.MODE mode, double maxDistance, boolean calibrated) {
        matcher.setDistance(mode, maxDistance, calibrated);
        return this;
    }

    public SpotDetectionObjective setWeights(double miss, double falsePositive, double discrimination, double retainedProportion) {
        missWeight.setValue(miss);
        fpWeight.setValue(falsePositive);
        discriminationWeight.setValue(discrimination);
        tpRetention.setValue(retainedProportion);
        return this;
    }

    @Override
    public ObjectiveScore evaluate(List<CuratedSample> samples) {
        ObjectMatcher m = matcher.getMatcher();
        List<Double> tp = new ArrayList<>(), fp = new ArrayList<>();
        int curated = 0;
        for (CuratedSample s : samples) {
            curated += s.groundTruthCount();
            for (Map.Entry<Integer, List<SegmentedObject>> e : s.result.entrySet()) {
                List<SegmentedObject> gt = s.groundTruth.get(e.getKey());
                Set<SegmentedObject> matched = new HashSet<>();
                if (gt != null) for (ObjectMatcher.Match<SegmentedObject, SegmentedObject> match : m.match(gt, e.getValue(), SegmentedObject::getRegion, SegmentedObject::getRegion)) matched.add(match.result);
                for (SegmentedObject o : e.getValue()) (matched.contains(o) ? tp : fp).add(o.getRegion().getQuality());
            }
        }
        double sensitivity = curated == 0 ? 1 : (double) tp.size() / curated;
        QualityDiscrimination q = new QualityDiscrimination(tp, fp, tpRetention.getDoubleValue());
        double value = missWeight.getDoubleValue() * (1 - sensitivity) + fpWeight.getDoubleValue() * (1 - q.precision) + discriminationWeight.getDoubleValue() * (1 - q.discrimination);
        return q.addMetrics(new ObjectiveScore(value).put("sensitivity", sensitivity).put("detected", tp.size()).put("curated", curated));
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{matcher.getParameter(), missWeight, fpWeight, discriminationWeight, tpRetention};
    }

    @Override
    public String getHintText() {
        return "Segmentation criterion suited to spots: sensitivity (curated spots are detected) and specificity relaxed by quality (false positives that the quality discriminates are not penalized), and discrimination of false positives by quality";
    }
}
