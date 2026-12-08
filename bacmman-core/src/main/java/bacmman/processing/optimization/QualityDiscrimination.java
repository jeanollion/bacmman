package bacmman.processing.optimization;

import java.util.Arrays;
import java.util.Collection;

/**
 * How well a quality value discriminates true positives (detected curated objects) from false positives, when a sensitive segmentation is followed by a quality-based selection.
 * <ul>
 *     <li>quality threshold: keeps a fraction {@code tpRetention} of true positives</li>
 *     <li>precision above the threshold: false positives below the threshold are discriminated by their quality and are not counted</li>
 *     <li>discrimination: probability that a true positive has a higher quality than a false positive above the threshold (ROC AUC restricted to false positives that are hard to discriminate: adding easily discriminated false positives does not change it). Only depends on the ranking of qualities, so that quality formulas can be compared</li>
 *     <li>AUC: ROC AUC with all false positives</li>
 * </ul>
 */
public class QualityDiscrimination {
    public final int truePositives, falsePositives, falsePositivesAboveThreshold;
    public final double qualityThreshold, precision, discrimination, auc;

    public QualityDiscrimination(Collection<Double> truePositiveQualities, Collection<Double> falsePositiveQualities, double tpRetention) {
        double[] tp = truePositiveQualities.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        double[] fp = falsePositiveQualities.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        truePositives = tp.length;
        falsePositives = fp.length;
        auc = auc(tp, fp);
        if (tp.length == 0) {
            qualityThreshold = Double.NaN;
            falsePositivesAboveThreshold = fp.length;
            precision = 0;
            discrimination = 0;
        } else {
            int idx = (int) Math.floor((1 - tpRetention) * tp.length);
            qualityThreshold = tp[Math.max(0, Math.min(tp.length - 1, idx))];
            double[] hard = Arrays.copyOfRange(fp, lowerBound(fp, qualityThreshold), fp.length);
            falsePositivesAboveThreshold = hard.length;
            int tpAbove = tp.length - lowerBound(tp, qualityThreshold);
            precision = (double) tpAbove / (tpAbove + hard.length);
            discrimination = hard.length == 0 ? 1 : auc(tp, hard);
        }
    }

    /**
     * Average precision of a quality-based selection: the detected objects are ranked by decreasing quality, and the precision is averaged over the ranks of the true positives (area under the precision-recall curve of the detected objects).
     * False positives ranked below all true positives do not change it; tied qualities are ranked pessimistically (precision at the end of the group of ties)
     * @param tp qualities of the true positives
     * @param fp qualities of the false positives
     * @return average precision, 0 if there is no true positive
     */
    public static double averagePrecision(Collection<Double> tp, Collection<Double> fp) {
        if (tp.isEmpty()) return 0;
        double[][] all = new double[tp.size() + fp.size()][];
        int k = 0;
        for (double q : tp) all[k++] = new double[]{q, 1};
        for (double q : fp) all[k++] = new double[]{q, 0};
        Arrays.sort(all, (a, b) -> Double.compare(b[0], a[0]));
        double sum = 0;
        int tpCount = 0;
        for (int start = 0; start < all.length; ) {
            int end = start;
            int tpGroup = 0;
            while (end < all.length && (all[end][0] == all[start][0] || Double.isNaN(all[end][0]) && Double.isNaN(all[start][0]))) tpGroup += (int) all[end++][1];
            tpCount += tpGroup;
            sum += tpGroup * (double) tpCount / end;
            start = end;
        }
        return sum / tp.size();
    }

    public ObjectiveScore addMetrics(ObjectiveScore score) {
        return score.put("FP", falsePositives).put("qualityThreshold", qualityThreshold).put("FPAbove", falsePositivesAboveThreshold).put("precisionAbove", precision).put("discrimination", discrimination).put("AUC", auc);
    }

    /**
     * @param tp sorted qualities of true positives
     * @param fp sorted qualities of false positives
     * @return probability that a true positive has a higher quality than a false positive (ties count 1/2), NaN if a class is empty
     */
    public static double auc(double[] tp, double[] fp) {
        if (tp.length == 0 || fp.length == 0) return Double.NaN;
        double sum = 0;
        for (double q : tp) {
            int lower = lowerBound(fp, q), upper = upperBound(fp, q);
            sum += lower + 0.5 * (upper - lower);
        }
        return sum / ((double) tp.length * fp.length);
    }

    static int lowerBound(double[] a, double v) { // first index with a[i] >= v
        int lo = 0, hi = a.length;
        while (lo < hi) {
            int m = (lo + hi) >>> 1;
            if (a[m] < v) lo = m + 1;
            else hi = m;
        }
        return lo;
    }

    static int upperBound(double[] a, double v) { // first index with a[i] > v
        int lo = 0, hi = a.length;
        while (lo < hi) {
            int m = (lo + hi) >>> 1;
            if (a[m] <= v) lo = m + 1;
            else hi = m;
        }
        return lo;
    }
}
