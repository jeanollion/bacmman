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
 * Detection criterion, suited to spots: the segmentation should be sensitive (curated objects are detected) and specific; the specificity can be relaxed by the quality: false positives ranked below the curated objects by their quality can be removed by a later quality-based selection, and count partially.
 * Score (minimized) = sensitivity weight × (1 - sensitivity) + specificity weight × (1 - specificity), specificity = (1 - relaxation) × precision + relaxation × average precision over the quality ranking. See {@link QualityDiscrimination#averagePrecision}
 */
public class SpotDetectionObjective implements SegmentationObjective, Hint, bacmman.plugins.PluginWithLegacyInitialization {
    final ObjectMatcherParameter matcher = new ObjectMatcherParameter(ObjectMatcher.MODE.CENTER_TO_CENTER, 1);
    final BoundedNumberParameter missWeight = new BoundedNumberParameter("Sensitivity Weight", 3, 1, 0, null).setHint("How much a missed spot costs, compared to a false spot. Only the ratio between <em>Sensitivity Weight</em> and <em>Specificity Weight</em> matters (2 and 2 is the same as 1 and 1). With a Specificity Weight of 1:<ul>"
            + "<li><b>1</b> (default): no preference. Detecting 1 more spot out of 100 curated spots is worth the same as 1 point of specificity (e.g. 1 false spot less out of 100 detected spots)</li>"
            + "<li><b>2</b>: detecting is preferred. The optimizer accepts to lose up to 2 points of specificity to detect 1 more real spot out of 100. Choose it if missed spots are worse for your analysis (e.g. counting events)</li>"
            + "<li><b>0.5</b>: a clean detection is preferred. The optimizer accepts to miss up to 2 more real spots to gain 1 point of specificity. Choose it if false spots are worse (e.g. measuring spot intensity)</li>"
            + "<li><b>0</b>: missed spots are ignored (not recommended: settings that detect only the brightest spots would be best)</li></ul>"
            + "How to choose: run with the defaults, then look at the metrics of the best evaluation (hover on the score plot or log): if <em>sensitivity</em> is too low for you, double this weight; if there are too many false spots, halve it."
            + "<br><br>Technical: the score contains Sensitivity Weight × (1 − sensitivity), sensitivity = curated spots paired with a detected spot ÷ curated spots (all frames of the curated tracks used for optimization; pairing: one detected spot per curated spot per frame, see <em>Matching</em>; every detected spot counts, whatever its quality). Metric: <em>sensitivity</em>");
    final BoundedNumberParameter fpWeight = new BoundedNumberParameter("Specificity Weight", 3, 1, 0, null).setHint("How much false spots (detected but not curated) cost, compared to missed spots. How much weak false spots (lower quality than the real spots) count is set by <em>Specificity Relaxation</em>. Only the ratio with <em>Sensitivity Weight</em> matters. With a Sensitivity Weight of 1:<ul>"
            + "<li><b>1</b> (default): 1 point of specificity is worth 1 more detected spot out of 100</li>"
            + "<li><b>2</b>: a clean detection is preferred: the optimizer accepts to miss up to 2 more real spots (out of 100) to gain 1 point of specificity</li>"
            + "<li><b>0.5</b>: detecting is preferred: it accepts to lose up to 2 points of specificity to detect 1 more real spot</li>"
            + "<li><b>0</b>: false spots are ignored (not recommended: settings that detect everything would be best)</li></ul>"
            + "How to choose: if the best evaluation has too many false spots (metrics <em>FP</em>, <em>precision</em>), double this weight or lower <em>Specificity Relaxation</em>; if it misses too many spots, halve it."
            + "<br><br>Technical: the score contains Specificity Weight × (1 − specificity), see <em>Specificity Relaxation</em> for the definition of the specificity. Detection has no true negatives, so the specificity of a classification test cannot be computed: precisions (proportions of detected spots that are real) play its role. Metrics: <em>specificity</em>, <em>precision</em>, <em>AP</em>, <em>FP</em>");
    final BoundedNumberParameter relaxation = new BoundedNumberParameter("Specificity Relaxation", 3, 0.5, 0, 1).setHint("How much weak false spots are tolerated. A weak false spot has a lower quality than the real spots: a quality threshold applied later (by the tracker or a quality filter) can remove it without losing real spots. But too many weak false spots make that filtering harder, so they can still be made to cost something. False spots whose quality is as high as that of real spots always count fully.<br>"
            + "Example: 90 real spots detected, 30 weak false spots (lower quality than every real spot) and 10 false spots mixed among the real spots (specificity in points, out of 100):<ul>"
            + "<li><b>0</b>: every false spot counts the same, whatever its quality: specificity 69 (90 real spots out of 130 detected). Choose it if nothing after the segmentation removes spots by their quality</li>"
            + "<li><b>0.5</b> (default): a weak false spot costs about half a false spot: specificity 80; the 30 weak ones cost 12.5 points, the 10 mixed ones 9.6 points. 300 weak false spots (and no other) would give 62: they are tolerated, but not in any number</li>"
            + "<li><b>1</b>: weak false spots are free: specificity 91 (only the 10 mixed false spots count), and also 100 with 300 weak false spots and no other. Choose it only if the later quality filtering works whatever the number of weak false spots</li></ul>"
            + "Technical: specificity = (1 − relaxation) × precision + relaxation × AP, where precision = TP ÷ (TP + FP) over all detected spots, and AP = average precision when the detected spots are ranked by decreasing quality: mean, over the detected curated spots, of the precision among the spots of higher or equal quality (area under the precision-recall curve of the detected spots). False spots ranked below every real spot do not change AP; ties are ranked pessimistically. AP only depends on the ranking, so quality formulas of different scales can be compared. Metrics: <em>specificity</em>, <em>precision</em>, <em>AP</em>");

    public ObjectMatcher getMatcher() {
        return matcher.getMatcher();
    }

    public SpotDetectionObjective setMatching(ObjectMatcher.MODE mode, double maxDistance, boolean calibrated) {
        matcher.setDistance(mode, maxDistance, calibrated);
        return this;
    }

    /** pairs a detected spot with a curated spot if they overlap by at least {@param minOverlapProportion} of the smaller one (see {@link ObjectMatcher.MODE#OVERLAP}) */
    public SpotDetectionObjective setOverlapMatching(double minOverlapProportion) {
        matcher.setOverlap(minOverlapProportion, ObjectMatcher.OVERLAP_REFERENCE.SMALLER_OBJECT);
        return this;
    }

    /** @param relaxation how much false spots below the quality threshold are forgiven: 0 they count fully, 1 they are ignored */
    public SpotDetectionObjective setSpecificityRelaxation(double relaxation) {
        this.relaxation.setValue(relaxation);
        return this;
    }

    public SpotDetectionObjective setWeights(double miss, double falsePositive) {
        missWeight.setValue(miss);
        fpWeight.setValue(falsePositive);
        return this;
    }

    @Override
    public ObjectiveScore evaluate(List<CuratedSample> samples) {
        ObjectMatcher m = matcher.getMatcher(samples);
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
        double precision = tp.isEmpty() ? 0 : (double) tp.size() / (tp.size() + fp.size());
        double ap = QualityDiscrimination.averagePrecision(tp, fp);
        double r = relaxation.getDoubleValue();
        double specificity = (1 - r) * precision + r * ap;
        double value = missWeight.getDoubleValue() * (1 - sensitivity) + fpWeight.getDoubleValue() * (1 - specificity);
        return new ObjectiveScore(value).put("sensitivity", sensitivity).put("specificity", specificity).put("precision", precision).put("AP", ap).put("detected", tp.size()).put("FP", fp.size()).put("curated", curated);
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{matcher.getParameter(), missWeight, fpWeight, relaxation};
    }

    /** one more missed spot changes the score by Sensitivity Weight ÷ curated spots; one false spot by about Specificity Weight ÷ detected spots: the smallest positive weight ÷ curated spots */
    @Override
    public double scoreResolution(int curatedObjects) {
        double w = java.util.stream.DoubleStream.of(missWeight.getDoubleValue(), fpWeight.getDoubleValue()).filter(x -> x > 0).min().orElse(1);
        return w / Math.max(1, curatedObjects);
    }

    /** configurations saved before the parameters were renamed */
    @Override
    public void legacyInit(org.json.simple.JSONArray parameters) {
        Map<String, Parameter> former = new HashMap<>();
        former.put("Miss Weight", missWeight);
        former.put("False Positive Weight", fpWeight);
        RenamedParameters.init(parameters, former);
    }

    @Override
    public String getHintText() {
        return "Scores how well spots are detected compared to the curated spots (lower is better, 0 is perfect). It combines two criteria, each between 0 (perfect) and 1, whose importance is set by a weight:<ul>"
                + "<li><b>sensitivity</b>: proportion of curated spots that are detected</li>"
                + "<li><b>specificity</b>: proportion of detected spots that are real. Weak false spots (lower quality than the real spots) can be partly tolerated, because a quality threshold applied later (e.g. in the tracker) can remove them: see <em>Specificity Relaxation</em></li></ul>"
                + "The weights set the trade-off: with a Sensitivity Weight of 2 and a Specificity Weight of 1, detecting 1 more spot out of 100 is worth 2 points of specificity. Start with the defaults, look at the metrics of the best evaluation (sensitivity, specificity, FP), and increase the weight of the criterion you are not satisfied with."
                + "<br><br>Technical: score = Sensitivity Weight × (1 − sensitivity) + Specificity Weight × (1 − specificity), specificity = (1 − Specificity Relaxation) × precision + Specificity Relaxation × average precision over the quality ranking (see the hint of each parameter).<br>"
                + "Example: 100 curated spots, 90 detected, 30 weak false spots and 10 false spots mixed among the real spots: sensitivity = 0.90, specificity = 0.80 with Specificity Relaxation 0.5; with weights 1: score = 0.10 + 0.20 = 0.30";
    }
}
