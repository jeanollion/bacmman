package bacmman.plugins.plugins.optimization;

import bacmman.configuration.parameters.BoundedNumberParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.data_structure.SegmentedObject;
import bacmman.plugins.Hint;
import bacmman.plugins.PostFilterFeature;
import bacmman.plugins.plugins.measurements.SegmentationAndTrackingMetrics;
import bacmman.processing.optimization.CuratedSample;
import bacmman.processing.optimization.ObjectMatcherParameter;
import bacmman.processing.optimization.ObjectiveScore;
import bacmman.processing.tracking_evaluation.ObjectMatcher;

import java.util.*;

/**
 * Unweighted error counts of {@link SegmentationAndTrackingMetrics}, summed over the curated samples, objects being paired by the shared matching rule ({@link ObjectMatcherParameter}). Subclasses select the counted errors: segmentation errors ({@link SegmentationErrorCountObjective}), link errors ({@link LinkErrorCountObjective}), or both ({@link SegmentationAndLinkErrorCountObjective})
 */
public abstract class ErrorCountObjective implements Hint, bacmman.plugins.PluginWithLegacyInitialization {
    static final String[] SEGMENTATION_ERRORS = new String[]{"FalsePositive", "FalseNegative", "OverSegmentation", "UnderSegmentationInter", "UnderSegmentationIntra"};
    static final String[] LINK_ERRORS = new String[]{"FalsePositiveLink", "FalseNegativeLink"};
    final SegmentationAndTrackingMetrics metrics = new SegmentationAndTrackingMetrics();
    final ObjectMatcherParameter matcher = new ObjectMatcherParameter(ObjectMatcher.MODE.OVERLAP, 3).setOverlap(0.5, ObjectMatcher.OVERLAP_REFERENCE.SMALLER_OBJECT);
    final BoundedNumberParameter divisionTolerance = new BoundedNumberParameter("Division Frame Tolerance", 0, 0, 0, null).setHint("Only for the metric <em>completeTracks</em> (it does not change the score): number of curated tracks found entirely, with all their links. A division found up to this number of frames earlier or later than in the curated tracks still counts as correct. Leave 0 for objects that do not divide (e.g. most spots).<br><br>Technical: tolerance on the frame of division events when tracks are compared (CompleteTrackCount of the SegmentationAndTrackingMetrics measurement)");

    protected ErrorCountObjective() {
        metrics.getObjectFilterParameter().setHint("Optional: only the objects kept by these filters are evaluated, e.g. cells that do not touch the edges of the image or of the microchannel, or objects larger than a minimal size. Use it to ignore objects that are not curated reliably.<br><br>Technical: post-filters applied to the curated objects and to the result objects of each frame; the objects they remove are not counted, nor the objects paired with them");
        metrics.setTrackingMetrics(countsLinks());
    }

    /** whether segmentation errors are counted */
    abstract boolean countsSegmentation();

    /** whether link errors are counted (and computed) */
    abstract boolean countsLinks();

    public ErrorCountObjective setObjectFilters(PostFilterFeature... filters) {
        metrics.setObjectFilters(filters);
        return this;
    }

    public ErrorCountObjective setMatching(ObjectMatcher.MODE mode, double maxDistance, boolean calibrated) {
        matcher.setDistance(mode, maxDistance, calibrated);
        return this;
    }

    public ErrorCountObjective setOverlapMatching(double minOverlapProportion, ObjectMatcher.OVERLAP_REFERENCE reference) {
        matcher.setOverlap(minOverlapProportion, reference);
        return this;
    }

    public ObjectMatcher getMatcher() {
        return matcher.getMatcher();
    }

    public ObjectiveScore evaluate(List<CuratedSample> samples) {
        ObjectMatcher m = matcher.getMatcher(samples);
        Map<String, Double> total = new LinkedHashMap<>();
        for (CuratedSample s : samples) {
            int objectClassIdx = s.result.values().stream().flatMap(Collection::stream).mapToInt(SegmentedObject::getStructureIdx).findAny()
                    .orElseGet(() -> s.groundTruth.values().stream().flatMap(Collection::stream).mapToInt(SegmentedObject::getStructureIdx).findAny().orElse(0));
            int firstFrame = Math.min(s.groundTruth.keySet().stream().mapToInt(i -> i).min().orElse(0), s.result.keySet().stream().mapToInt(i -> i).min().orElse(0));
            synchronized (metrics) {
                metrics.setTrackingMetrics(countsLinks());
                metrics.setDivisionFrameTolerance(divisionTolerance.getIntValue());
                metrics.compute(s.groundTruth, s.result, objectClassIdx, firstFrame, m).forEach((k, v) -> total.merge(k, v, Double::sum));
            }
        }
        double seg = Arrays.stream(SEGMENTATION_ERRORS).mapToDouble(k -> total.getOrDefault(k, 0.)).sum();
        double links = countsLinks() ? Arrays.stream(LINK_ERRORS).mapToDouble(k -> total.getOrDefault(k, 0.)).sum() : 0;
        double errors = (countsSegmentation() ? seg : 0) + links;
        ObjectiveScore res = new ObjectiveScore(errors).put("errors", errors).put("segmentationErrors", seg);
        if (countsLinks()) {
            res.put("linkErrors", links);
            Double complete = total.get("CompleteTrackCount_" + divisionTolerance.getIntValue());
            if (complete != null) res.put("completeTracks", complete);
        }
        total.forEach((k, v) -> {
            if (!k.startsWith("CompleteTrackCount_")) res.put(k, v);
        });
        return res;
    }

    public Parameter[] getParameters() {
        if (countsLinks()) return new Parameter[]{matcher.getParameter(), metrics.getObjectFilterParameter(), divisionTolerance};
        return new Parameter[]{matcher.getParameter(), metrics.getObjectFilterParameter()};
    }

    /** one error changes the score by 1 */
    public double scoreResolution(int curatedObjects) {
        return 1;
    }

    /** configurations of the former SegmentationAndTrackingMetricsObjective: matching parameters of the SegmentationAndTrackingMetrics measurement */
    @Override
    public void legacyInit(org.json.simple.JSONArray parameters) {
        Object former = RenamedParameters.get(parameters, "Matching mode");
        if (former != null && RenamedParameters.get(parameters, ObjectMatcherParameter.NAME) == null) {
            try {
                SegmentationAndTrackingMetrics stm = new SegmentationAndTrackingMetrics();
                stm.initMatching(former);
                stm.exportMatching(matcher);
            } catch (RuntimeException e) {
                // former matching could not be read: default matching
            }
        }
    }

    static final String MATCHING_HINT = "Objects are paired with curated objects by the <em>Matching</em> rule (by overlap by default: more than half of the smaller object of the pair).";
    static final String SEGMENTATION_ERRORS_HINT = "<li><b>missed objects</b>: curated objects paired with no object</li>"
            + "<li><b>false objects</b>: objects paired with no curated object</li>"
            + "<li><b>cut objects</b> (over-segmentation): each extra object paired with the same curated object counts once</li>"
            + "<li><b>merged objects</b> (under-segmentation): each extra curated object paired with the same object counts once</li>";
    static final String LINK_ERRORS_HINT = "<li><b>wrong links</b>: two objects linked in the result whose curated objects are not linked</li>"
            + "<li><b>missing links</b>: curated links that the result does not have</li>";
    static final String LINK_TECHNICAL = "a link error caused by a segmentation error (e.g. a link to a missed object) is not counted, so that segmentation errors do not count twice";
}
