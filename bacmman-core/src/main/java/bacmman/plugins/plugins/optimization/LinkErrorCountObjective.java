package bacmman.plugins.plugins.optimization;

import bacmman.plugins.TrackingObjective;

/**
 * Tracking criterion: number of link errors that are not due to segmentation errors, unweighted. See {@link ErrorCountObjective}
 */
public class LinkErrorCountObjective extends ErrorCountObjective implements TrackingObjective {
    @Override
    boolean countsSegmentation() {
        return false;
    }

    @Override
    boolean countsLinks() {
        return true;
    }

    @Override
    public String getHintText() {
        return "Scores tracking alone by counting the link errors between consecutive frames (lower is better, 0 is perfect). Errors of the objects themselves (missed, false, cut or merged objects) are not counted: use it when the segmentation is not tuned, or when objects are chosen before tracking. All link errors count the same. " + MATCHING_HINT + "<ul>" + LINK_ERRORS_HINT + "</ul>"
                + "Technical: score = FalsePositiveLink + FalseNegativeLink as computed by the SegmentationAndTrackingMetrics measurement; " + LINK_TECHNICAL + ". Segmentation errors are still reported in the metrics (segmentationErrors)";
    }
}
