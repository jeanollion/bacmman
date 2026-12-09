package bacmman.plugins.plugins.optimization;

import bacmman.configuration.parameters.BoundedNumberParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.data_structure.Region;
import bacmman.data_structure.SegmentedObject;
import bacmman.plugins.Hint;
import bacmman.plugins.SegmentationObjective;
import bacmman.processing.optimization.CuratedSample;
import bacmman.processing.optimization.ObjectMatcherParameter;
import bacmman.processing.optimization.ObjectiveScore;
import bacmman.processing.tracking_evaluation.ObjectMatcher;
import bacmman.processing.optimization.QualityDiscrimination;

import java.util.*;

/**
 * Segmentation accuracy criterion, suited to cells: errors of detection (missed / false objects), over-segmentation (a curated object split into several objects), under-segmentation (several curated objects merged into one object), and contour accuracy (SEG: mean Jaccard index of curated objects with their matching object).
 * Objects are paired by the matching rule ({@link ObjectMatcherParameter}, {@link ObjectMatcher#matchAll}: by default, overlap of more than half of the smaller object of the pair)
 * <ul>
 *     <li>over-segmentation: number of extra objects paired with a curated object (number of objects paired with it minus one)</li>
 *     <li>under-segmentation: number of extra curated objects paired with an object</li>
 *     <li>missed: curated objects paired with no object</li>
 *     <li>false positive: objects paired with no curated object</li>
 *     <li>SEG: mean over curated objects of the Jaccard index with the paired object that overlaps them most (0 if none)</li>
 * </ul>
 * Score (minimized) = Σ weight × count / number of curated objects + contour weight × (1 - SEG) [+ discrimination weight × (1 - discrimination of false positives by quality)]
 */
public class SegmentationAccuracyObjective implements SegmentationObjective, Hint, bacmman.plugins.PluginWithLegacyInitialization {
    final ObjectMatcherParameter matcher = new ObjectMatcherParameter(ObjectMatcher.MODE.OVERLAP, 3).setOverlap(0.5, ObjectMatcher.OVERLAP_REFERENCE.SMALLER_OBJECT);
    final BoundedNumberParameter missWeight = new BoundedNumberParameter("Sensitivity Weight", 3, 1, 0, null).setHint("How much a missed cell (curated cell that no object corresponds to) costs. All the errors are counted per curated cell, so the weights compare them directly: the error with weight 2 counts twice as much as an error with weight 1. With the other weights at 1:<ul><li><b>1</b> (default): a missed cell costs as much as a false cell, a cut cell or a merge</li><li><b>2</b>: a missed cell costs as much as 2 false cells: the optimizer accepts 2 more false cells to find 1 more real cell</li><li><b>0.5</b>: a missed cell costs half a false cell: to remove 1 false cell, the optimizer accepts to miss up to 2 real cells</li><li><b>0</b>: missed cells are ignored (not recommended)</li></ul>Technical: the score contains Sensitivity Weight × missed ÷ curated, missed = curated objects paired with no object (see <em>Matching</em>). Metric: <em>missed</em>");
    final BoundedNumberParameter fpWeight = new BoundedNumberParameter("Specificity Weight", 3, 1, 0, null).setHint("How much a false cell (object that corresponds to no curated cell) costs. All the errors are counted per curated cell, so the weights compare them directly: the error with weight 2 counts twice as much as an error with weight 1. With the other weights at 1:<ul><li><b>1</b> (default): a false cell costs as much as a missed cell</li><li><b>2</b>: the optimizer accepts to miss up to 2 cells to remove 1 false cell</li><li><b>0.5</b>: it accepts up to 2 false cells to find 1 more real cell</li><li><b>0</b>: false cells are ignored (not recommended)</li></ul>Technical: the score contains Specificity Weight × false ÷ curated (not a precision: it can exceed 1), false = objects paired with no curated object (see <em>Matching</em>). Metric: <em>FP</em>");
    final BoundedNumberParameter overWeight = new BoundedNumberParameter("Over-segmentation Weight", 3, 1, 0, null).setHint("How much a cut cell costs (a curated cell split into several objects; each extra piece counts once). All the errors are counted per curated cell, so the weights compare them directly: the error with weight 2 counts twice as much as an error with weight 1. <b>2</b>: one extra piece costs as much as 2 merges or 2 missed cells: choose it if cut cells are worse for your analysis (e.g. cell counts, lineages). <b>0.5</b>: cuts are tolerated more than merges.<br><br>Technical: the score contains Over-segmentation Weight × extra pieces ÷ curated (objects paired with a curated object, minus one; only with OVERLAP matching). Metric: <em>overSegmented</em>");
    final BoundedNumberParameter underWeight = new BoundedNumberParameter("Under-segmentation Weight", 3, 1, 0, null).setHint("How much a merge costs (several curated cells in one object; each extra cell counts once). All the errors are counted per curated cell, so the weights compare them directly: the error with weight 2 counts twice as much as an error with weight 1. <b>2</b>: one merge costs as much as 2 cuts or 2 missed cells: choose it if merged cells are worse for your analysis (e.g. cell size, division detection). <b>0.5</b>: merges are tolerated more than cuts.<br><br>Technical: the score contains Under-segmentation Weight × extra merged cells ÷ curated (curated objects paired with an object, minus one; only with OVERLAP matching). Metric: <em>underSegmented</em>");
    final BoundedNumberParameter contourWeight = new BoundedNumberParameter("Contour Weight", 3, 1, 0, null).setHint("How much the precision of the contours counts, for the cells that are found. The contour precision (SEG) goes from 0 to 100% (overlap of the object with the curated cell divided by their union). With the other weights at 1:<ul><li><b>1</b> (default): improving SEG by 1 point (e.g. from 80% to 81%) is worth as much as 1 error less (missed, false, cut or merged cell) out of 100 cells</li><li><b>5</b>: 1 point of SEG is worth 5 errors out of 100: choose it if precise shapes matter (size, fluorescence measured inside the cell)</li><li><b>0</b>: contours are ignored, only detection errors count</li></ul>Technical: the score contains Contour Weight × (1 − SEG), SEG = mean over curated objects of the Jaccard index (overlap ÷ union) with the paired object that overlaps them most (0 if none). Metric: <em>SEG</em>");
    final BoundedNumberParameter discriminationWeight = new BoundedNumberParameter("Quality Separation Weight", 3, 0, 0, null).setHint("How much it counts that the quality of the objects separates real cells from false objects, so that a quality threshold applied later could remove the false objects. 0 (default): the quality is ignored.<br><br>Technical: weight of (1 − separation), separation = proportion of pairs (real object, false object with quality ≥ T) in which the real object has the higher quality (ties count ½), T being set by <em>Quality Threshold Sensitivity</em>; 1 if no false object is above T. Shown as <em>discrimination</em> in the metrics");
    final BoundedNumberParameter tpRetention = new BoundedNumberParameter("Quality Threshold Sensitivity", 3, 0.95, 0.5, 1).setHint("Used with <em>Quality Separation Weight</em> only: the quality threshold assumed to be applied later keeps this proportion of the real cells. False objects below it are ignored. Increase it (towards 1) to be stricter about false objects.<br><br>Technical: T = quality of the real object of rank ⌊(1 − value) × N⌋ (from the lowest quality, rank 0 first), N being the number of segmented objects that are not false");

    public SegmentationAccuracyObjective setWeights(double miss, double falsePositive, double overSegmentation, double underSegmentation, double contour) {
        missWeight.setValue(miss);
        fpWeight.setValue(falsePositive);
        overWeight.setValue(overSegmentation);
        underWeight.setValue(underSegmentation);
        contourWeight.setValue(contour);
        return this;
    }

    public SegmentationAccuracyObjective setDiscriminationWeight(double weight, double retainedProportion) {
        discriminationWeight.setValue(weight);
        tpRetention.setValue(retainedProportion);
        return this;
    }

    public SegmentationAccuracyObjective setMatching(ObjectMatcher.MODE mode, double maxDistance, boolean calibrated) {
        matcher.setDistance(mode, maxDistance, calibrated);
        return this;
    }

    public SegmentationAccuracyObjective setOverlapMatching(double minOverlapProportion, ObjectMatcher.OVERLAP_REFERENCE reference) {
        matcher.setOverlap(minOverlapProportion, reference);
        return this;
    }

    public ObjectMatcher getMatcher() {
        return matcher.getMatcher();
    }

    @Override
    public ObjectiveScore evaluate(List<CuratedSample> samples) {
        ObjectMatcher m = matcher.getMatcher(samples);
        int curated = 0, missed = 0, falsePos = 0, over = 0, under = 0;
        double seg = 0;
        List<Double> tpQ = new ArrayList<>(), fpQ = new ArrayList<>();
        for (CuratedSample s : samples) {
            curated += s.groundTruthCount();
            Set<Integer> frames = new HashSet<>(s.groundTruth.keySet());
            frames.addAll(s.result.keySet());
            for (int f : frames) {
                List<SegmentedObject> gt = s.groundTruth.getOrDefault(f, Collections.emptyList()), res = s.result.getOrDefault(f, Collections.emptyList());
                Map<SegmentedObject, List<ObjectMatcher.Match<SegmentedObject, SegmentedObject>>> byG = new HashMap<>();
                Map<SegmentedObject, Integer> byR = new HashMap<>();
                for (ObjectMatcher.Match<SegmentedObject, SegmentedObject> match : m.matchAll(gt, res, SegmentedObject::getRegion, SegmentedObject::getRegion)) {
                    byG.computeIfAbsent(match.groundTruth, k -> new ArrayList<>()).add(match);
                    byR.merge(match.result, 1, Integer::sum);
                }
                for (SegmentedObject g : gt) {
                    List<ObjectMatcher.Match<SegmentedObject, SegmentedObject>> ms = byG.get(g);
                    if (ms == null) {
                        ++missed;
                        continue;
                    }
                    over += ms.size() - 1;
                    double best = 0;
                    Region rg = g.getRegion();
                    for (ObjectMatcher.Match<SegmentedObject, SegmentedObject> match : ms) {
                        Region rr = match.result.getRegion();
                        double ov = Double.isNaN(match.overlap) ? rg.getOverlapArea(rr, null, null) : match.overlap;
                        best = Math.max(best, ov / (rg.size() + rr.size() - ov));
                    }
                    seg += best;
                }
                for (SegmentedObject r : res) {
                    int n = byR.getOrDefault(r, 0);
                    if (n > 1) under += n - 1;
                    (n == 0 ? fpQ : tpQ).add(r.getRegion().getQuality());
                    if (n == 0) ++falsePos;
                }
            }
        }
        double n = Math.max(1, curated);
        double segScore = curated == 0 ? 1 : seg / curated;
        double value = (missWeight.getDoubleValue() * missed + fpWeight.getDoubleValue() * falsePos + overWeight.getDoubleValue() * over + underWeight.getDoubleValue() * under) / n + contourWeight.getDoubleValue() * (1 - segScore);
        ObjectiveScore res = new ObjectiveScore(value);
        if (discriminationWeight.getDoubleValue() > 0) {
            QualityDiscrimination q = new QualityDiscrimination(tpQ, fpQ, tpRetention.getDoubleValue());
            value += discriminationWeight.getDoubleValue() * (1 - q.discrimination);
            res = new ObjectiveScore(value).put("discrimination", q.discrimination);
        }
        return res.put("curated", curated).put("missed", missed).put("FP", falsePos).put("overSegmented", over).put("underSegmented", under).put("SEG", segScore);
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{matcher.getParameter(), missWeight, fpWeight, overWeight, underWeight, contourWeight, discriminationWeight, tpRetention};
    }

    /** each error counts weight ÷ curated objects: the smallest positive error weight ÷ curated objects */
    @Override
    public double scoreResolution(int curatedObjects) {
        double w = java.util.stream.DoubleStream.of(missWeight.getDoubleValue(), fpWeight.getDoubleValue(), overWeight.getDoubleValue(), underWeight.getDoubleValue()).filter(x -> x > 0).min().orElse(1);
        return w / Math.max(1, curatedObjects);
    }

    /** configurations saved before the parameters were renamed */
    @Override
    public void legacyInit(org.json.simple.JSONArray parameters) {
        Map<String, Parameter> former = new HashMap<>();
        former.put("Miss Weight", missWeight);
        former.put("False Positive Weight", fpWeight);
        former.put("Discrimination Weight", discriminationWeight);
        former.put("Retained Proportion", tpRetention);
        RenamedParameters.init(parameters, former);
        Object inclusion = RenamedParameters.get(parameters, "Inclusion Proportion"); // former matching rule: proportion of the smaller object
        if (inclusion instanceof Number && RenamedParameters.get(parameters, ObjectMatcherParameter.NAME) == null) matcher.setOverlap(((Number) inclusion).doubleValue(), ObjectMatcher.OVERLAP_REFERENCE.SMALLER_OBJECT);
    }

    @Override
    public String getHintText() {
        return "Scores a cell segmentation compared to curated cells (lower is better): missed cells, false cells, curated cells cut into several pieces, several curated cells merged into one, and how well the contours match. Increase a weight to make that kind of error count more: the weights set the trade-off (with a Sensitivity Weight of 2, a missed cell costs as much as two false cells).<br><br>Technical: score = (Sensitivity Weight × missed + Specificity Weight × false + Over-segmentation Weight × extra pieces + Under-segmentation Weight × extra merged cells) ÷ number of curated cells + Contour Weight × (1 − SEG) [+ Quality Separation Weight × (1 − separation)], SEG being the mean Jaccard index of the curated cells with the object covering them (0 if none)";
    }
}
