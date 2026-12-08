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
    final BoundedNumberParameter missWeight = new BoundedNumberParameter("Miss Weight", 3, 1, 0, null).setHint("Importance of missing curated spots. Increase it to favor detecting all spots, even if more false spots are detected; decrease it to favor a clean detection.<br><br>Technical: weight of 1 − sensitivity (proportion of curated spots without matching spot)");
    final BoundedNumberParameter fpWeight = new BoundedNumberParameter("False Positive Weight", 3, 1, 0, null).setHint("Importance of false spots (detected but not curated) whose quality is as good as that of real spots: they could not be removed by a quality threshold. Increase it to favor a clean detection, even if some spots are missed.<br><br>Technical: weight of 1 − precision, computed only on the spots above the quality threshold (see <em>Retained Proportion</em>)");
    final BoundedNumberParameter discriminationWeight = new BoundedNumberParameter("Discrimination Weight", 3, 1, 0, null).setHint("Importance of a quality that separates real spots from false spots. Increase it to favor settings (e.g. a quality formula) for which false spots have a lower quality than real spots, so that a quality threshold can remove them. 0: the quality is not considered.<br><br>Technical: weight of 1 − discrimination, the probability that a detected curated spot has a higher quality than a false spot above the quality threshold (area under the ROC curve). It only depends on the ranking of qualities, so quality formulas of different scales can be compared");
    final BoundedNumberParameter tpRetention = new BoundedNumberParameter("Retained Proportion", 3, 0.95, 0.5, 1).setHint("Decides which false spots are considered removable by their quality: the quality threshold is placed so that it keeps this proportion of the real (curated) spots that were detected. Lower values tolerate more false spots (a stricter threshold would remove them) but accept losing more real spots to that threshold.<br><br>Technical: the threshold is the (1 − Retained Proportion) quantile of the quality of the detected curated spots, recomputed at each evaluation; false spots below it are not counted in the precision");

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
        return "Scores how well spots are detected compared to the curated spots (lower is better). It counts the curated spots that are missed and the detected spots that are not curated (false spots). False spots with a low quality are not counted: they can be removed afterwards by a quality threshold (e.g. in the tracker), so only false spots that look as good as real spots are penalized. It also rewards a quality that ranks real spots above false spots.<br><br>Technical: score = Miss Weight × (1 − sensitivity) + False Positive Weight × (1 − precision above the quality threshold) + Discrimination Weight × (1 − discrimination). The quality threshold is not a tuned parameter: it is computed at each evaluation so that it keeps the <em>Retained Proportion</em> of the detected curated spots";
    }
}
