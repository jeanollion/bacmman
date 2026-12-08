package bacmman.plugins.plugins.optimization;

import bacmman.configuration.parameters.Parameter;
import bacmman.data_structure.SegmentedObject;
import bacmman.plugins.Hint;
import bacmman.plugins.TrackingObjective;
import bacmman.plugins.plugins.measurements.SegmentationAndTrackingMetrics;
import bacmman.processing.optimization.CuratedSample;
import bacmman.processing.optimization.ObjectiveScore;

import java.util.*;

/**
 * Tracking criterion: metrics of {@link SegmentationAndTrackingMetrics} (overlap matching) summed over the curated samples. The value is the unweighted number of errors: false positives + false negatives + over- and under-segmentations + false positive and false negative links (link errors due to segmentation errors are not counted)
 */
public class SegmentationAndTrackingMetricsObjective implements TrackingObjective, Hint {
    final SegmentationAndTrackingMetrics metrics = new SegmentationAndTrackingMetrics().setMitosisFrameTolerance(0);
    static final String[] ERRORS = new String[]{"FalsePositive", "FalseNegative", "OverSegmentation", "UnderSegmentationInter", "UnderSegmentationIntra", "FalsePositiveLink", "FalseNegativeLink"};

    /**
     * @param filters filters selecting the objects that are evaluated (see {@link SegmentationAndTrackingMetrics#setObjectFilters})
     */
    public SegmentationAndTrackingMetricsObjective setObjectFilters(bacmman.plugins.PostFilterFeature... filters) {
        metrics.setObjectFilters(filters);
        return this;
    }

    public SegmentationAndTrackingMetricsObjective setTrackingMetrics(boolean tracking) {
        metrics.setTrackingMetrics(tracking);
        return this;
    }

    @Override
    public ObjectiveScore evaluate(List<CuratedSample> samples) {
        Map<String, Double> total = new LinkedHashMap<>();
        for (CuratedSample s : samples) {
            int objectClassIdx = s.result.values().stream().flatMap(Collection::stream).mapToInt(SegmentedObject::getStructureIdx).findAny()
                    .orElseGet(() -> s.groundTruth.values().stream().flatMap(Collection::stream).mapToInt(SegmentedObject::getStructureIdx).findAny().orElse(0));
            int firstFrame = Math.min(s.groundTruth.keySet().stream().mapToInt(i -> i).min().orElse(0), s.result.keySet().stream().mapToInt(i -> i).min().orElse(0));
            synchronized (metrics) {
                metrics.compute(s.groundTruth, s.result, objectClassIdx, firstFrame).forEach((k, v) -> total.merge(k, v, Double::sum));
            }
        }
        double errors = Arrays.stream(ERRORS).mapToDouble(k -> total.getOrDefault(k, 0.)).sum();
        ObjectiveScore res = new ObjectiveScore(errors).put("errors", errors);
        total.forEach(res::put);
        return res;
    }

    @Override
    public Parameter[] getParameters() {
        return metrics.getMatchingParameters();
    }

    @Override
    public String getHintText() {
        return "Scores segmentation and tracking by simply counting the errors (lower is better): missed and false objects, objects cut or merged, and missing or wrong links between consecutive frames (a link that is wrong only because of a segmentation error is not counted twice). All errors count the same.<br><br>Technical: unweighted sum as computed by the SegmentationAndTrackingMetrics measurement, objects matched by overlap";
    }
}
