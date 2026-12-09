package bacmman.plugins.plugins.optimization;

import bacmman.plugins.TrackingObjective;

/**
 * Tracking criterion: number of segmentation errors and of link errors, unweighted (formerly SegmentationAndTrackingMetricsObjective). See {@link ErrorCountObjective}
 */
public class SegmentationAndLinkErrorCountObjective extends ErrorCountObjective implements TrackingObjective {
    @Override
    boolean countsSegmentation() {
        return true;
    }

    @Override
    boolean countsLinks() {
        return true;
    }

    @Override
    public String getHintText() {
        return "Scores segmentation and tracking together by counting all errors (lower is better, 0 is perfect): use it when the tracker also chooses or modifies the objects (e.g. it removes false objects or segments jointly). All errors count the same (use the AOGM Objective to weight them). " + MATCHING_HINT + "<ul>" + SEGMENTATION_ERRORS_HINT + LINK_ERRORS_HINT + "</ul>"
                + "Technical: score = FalseNegative + FalsePositive + OverSegmentation + UnderSegmentation + FalsePositiveLink + FalseNegativeLink as computed by the SegmentationAndTrackingMetrics measurement; " + LINK_TECHNICAL;
    }
}
