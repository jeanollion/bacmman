package bacmman.plugins.plugins.optimization;

import bacmman.configuration.parameters.BoundedNumberParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.data_structure.Region;
import bacmman.data_structure.SegmentedObject;
import bacmman.plugins.Hint;
import bacmman.plugins.SegmentationObjective;
import bacmman.processing.optimization.CuratedSample;
import bacmman.processing.optimization.ObjectiveScore;
import bacmman.processing.optimization.QualityDiscrimination;

import java.util.*;

/**
 * Segmentation accuracy criterion, suited to cells: errors of detection (missed / false objects), over-segmentation (a curated object split into several objects), under-segmentation (several curated objects merged into one object), and contour accuracy (SEG: mean Jaccard index of curated objects with their matching object).
 * A result object R belongs to a curated object G if more than a proportion p of R is inside G; G is covered by R if more than p of G is inside R.
 * <ul>
 *     <li>over-segmentation: number of extra objects belonging to a curated object (number of objects belonging to it minus one)</li>
 *     <li>under-segmentation: number of extra curated objects covered by an object</li>
 *     <li>missed: curated objects covered by no object and to which no object belongs</li>
 *     <li>false positive: objects that cover no curated object and belong to none</li>
 *     <li>SEG: mean over curated objects of the Jaccard index with the object covering it (0 if none)</li>
 * </ul>
 * Score (minimized) = Σ weight × count / number of curated objects + contour weight × (1 - SEG) [+ discrimination weight × (1 - discrimination of false positives by quality)]
 */
public class SegmentationAccuracyObjective implements SegmentationObjective, Hint {
    final BoundedNumberParameter proportion = new BoundedNumberParameter("Inclusion Proportion", 3, 0.5, 0.5, 1).setHint("How much of an object must be inside another to be considered part of it. Higher values are stricter: objects must coincide more to be matched.<br><br>Technical: an object belongs to (covers) a curated object if more than this proportion of the object (of the curated object) is inside the other");
    final BoundedNumberParameter missWeight = new BoundedNumberParameter("Miss Weight", 3, 1, 0, null).setHint("Importance of curated cells that are not found.<br><br>Technical: weight of the proportion of curated objects without matching object");
    final BoundedNumberParameter fpWeight = new BoundedNumberParameter("False Positive Weight", 3, 1, 0, null).setHint("Importance of segmented objects that are not curated cells (false objects).<br><br>Technical: weight of the proportion of objects without matching curated object");
    final BoundedNumberParameter overWeight = new BoundedNumberParameter("Over-segmentation Weight", 3, 1, 0, null).setHint("Importance of curated cells cut into several pieces. Increase it if cut cells are worse for your analysis than merged cells.<br><br>Technical: weight of the proportion of curated objects covered by several objects");
    final BoundedNumberParameter underWeight = new BoundedNumberParameter("Under-segmentation Weight", 3, 1, 0, null).setHint("Importance of several curated cells merged into a single object. Increase it if merged cells are worse for your analysis than cut cells.<br><br>Technical: weight of the proportion of curated objects merged with others into one object");
    final BoundedNumberParameter contourWeight = new BoundedNumberParameter("Contour Weight", 3, 1, 0, null).setHint("Importance of the precision of the contours of the cells that are found. Increase it to favor accurate shapes (e.g. for size or fluorescence measurements).<br><br>Technical: weight of 1 − SEG (mean Jaccard index of the curated objects with the object covering them)");
    final BoundedNumberParameter discriminationWeight = new BoundedNumberParameter("Discrimination Weight", 3, 0, 0, null).setHint("Importance of a quality that ranks real cells above false objects, so that a quality threshold could remove the false objects. 0 (default): the quality is ignored.<br><br>Technical: weight of 1 − discrimination of the false positives by the quality of the objects (see Spot Detection Objective)");
    final BoundedNumberParameter tpRetention = new BoundedNumberParameter("Retained Proportion", 3, 0.95, 0.5, 1).setHint("Used with the discrimination: the quality threshold is placed so that it keeps this proportion of the detected curated cells. Lower values tolerate more false objects but accept losing more real cells to the threshold.<br><br>Technical: (1 − Retained Proportion) quantile of the quality of the detected curated objects");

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

    @Override
    public ObjectiveScore evaluate(List<CuratedSample> samples) {
        double p = proportion.getDoubleValue();
        int curated = 0, missed = 0, falsePos = 0, over = 0, under = 0;
        double seg = 0;
        List<Double> tpQ = new ArrayList<>(), fpQ = new ArrayList<>();
        for (CuratedSample s : samples) {
            curated += s.groundTruthCount();
            Set<Integer> frames = new HashSet<>(s.groundTruth.keySet());
            frames.addAll(s.result.keySet());
            for (int f : frames) {
                List<SegmentedObject> gt = s.groundTruth.getOrDefault(f, Collections.emptyList()), res = s.result.getOrDefault(f, Collections.emptyList());
                double[] gSize = gt.stream().mapToDouble(o -> o.getRegion().size()).toArray();
                double[] rSize = res.stream().mapToDouble(o -> o.getRegion().size()).toArray();
                int[] belongCount = new int[gt.size()]; // objects belonging to each curated object
                int[] coverCount = new int[res.size()]; // curated objects covered by each object
                boolean[] gCovered = new boolean[gt.size()], rBelongs = new boolean[res.size()];
                double[] jaccard = new double[gt.size()];
                for (int i = 0; i < gt.size(); ++i) {
                    Region g = gt.get(i).getRegion();
                    for (int j = 0; j < res.size(); ++j) {
                        double ov = g.getOverlapArea(res.get(j).getRegion(), null, null);
                        if (ov <= 0) continue;
                        if (ov > p * rSize[j]) {
                            ++belongCount[i];
                            rBelongs[j] = true;
                        }
                        if (ov > p * gSize[i]) {
                            ++coverCount[j];
                            gCovered[i] = true;
                            jaccard[i] = Math.max(jaccard[i], ov / (gSize[i] + rSize[j] - ov));
                        }
                    }
                }
                for (int i = 0; i < gt.size(); ++i) {
                    if (belongCount[i] > 1) over += belongCount[i] - 1;
                    if (belongCount[i] == 0 && !gCovered[i]) ++missed;
                    seg += jaccard[i];
                }
                for (int j = 0; j < res.size(); ++j) {
                    if (coverCount[j] > 1) under += coverCount[j] - 1;
                    boolean fp = coverCount[j] == 0 && !rBelongs[j];
                    if (fp) ++falsePos;
                    (fp ? fpQ : tpQ).add(res.get(j).getRegion().getQuality());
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
        return new Parameter[]{proportion, missWeight, fpWeight, overWeight, underWeight, contourWeight, discriminationWeight, tpRetention};
    }

    @Override
    public String getHintText() {
        return "Scores a cell segmentation compared to curated cells (lower is better): missed cells, false cells, curated cells cut into several pieces, several curated cells merged into one, and how well the contours match. Increase a weight to make that kind of error count more.<br><br>Technical: weighted sum of the proportions of missed, false, over-segmented and under-segmented objects, and of 1 − SEG (mean Jaccard index)";
    }
}
