package bacmman.plugins.plugins.optimization;

import bacmman.plugins.SegmentationObjective;

/**
 * Segmentation criterion: number of segmentation errors (missed, false, cut and merged objects), unweighted. See {@link ErrorCountObjective}
 */
public class SegmentationErrorCountObjective extends ErrorCountObjective implements SegmentationObjective {
    @Override
    boolean countsSegmentation() {
        return true;
    }

    @Override
    boolean countsLinks() {
        return false;
    }

    @Override
    public String getHintText() {
        return "Scores a segmentation by simply counting its errors (lower is better, 0 is perfect). All errors count the same (use the Segmentation Accuracy Objective to weight them, or to score the contours). " + MATCHING_HINT + "<ul>" + SEGMENTATION_ERRORS_HINT + "</ul>"
                + "Technical: score = FalseNegative + FalsePositive + OverSegmentation + UnderSegmentation (Inter + Intra) as computed by the SegmentationAndTrackingMetrics measurement, summed over the curated frames. Metrics: the counts of each error";
    }
}
