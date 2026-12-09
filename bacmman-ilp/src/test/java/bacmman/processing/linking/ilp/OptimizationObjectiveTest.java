package bacmman.processing.linking.ilp;

import bacmman.data_structure.Region;
import bacmman.data_structure.SegmentedObject;
import bacmman.image.BlankMask;
import bacmman.plugins.plugins.optimization.SegmentationAccuracyObjective;
import bacmman.plugins.plugins.optimization.SegmentationErrorCountObjective;
import bacmman.plugins.plugins.optimization.SpotDetectionObjective;
import bacmman.processing.optimization.CuratedSample;
import bacmman.processing.optimization.ObjectiveScore;
import bacmman.processing.tracking_evaluation.ObjectMatcher;
import org.junit.Test;

import java.util.*;

import static org.junit.Assert.assertEquals;

/**
 * Segmentation objectives on synthetic regions with known errors
 */
public class OptimizationObjectiveTest {
    static int idx = 0;

    static SegmentedObject rect(int x, int y, int w, int h, double quality) {
        Region r = new Region(new BlankMask(w, h, 1, x, y, 0, 1, 1), 1, true).setIsAbsoluteLandmark(true);
        r.setQuality(quality);
        return new SegmentedObject(0, 0, idx++, r, null);
    }

    static CuratedSample sample(List<SegmentedObject> gt, List<SegmentedObject> res) {
        Map<Integer, List<SegmentedObject>> g = new HashMap<>(), r = new HashMap<>();
        g.put(0, gt);
        r.put(0, res);
        return new CuratedSample(g, r);
    }

    @Test
    public void segmentationAccuracy() {
        List<SegmentedObject> gt = Arrays.asList(rect(0, 0, 10, 10, 0), rect(20, 0, 10, 10, 0), rect(40, 0, 10, 10, 0), rect(60, 0, 10, 10, 0), rect(80, 0, 10, 10, 0));
        List<SegmentedObject> res = Arrays.asList(
                rect(0, 0, 10, 10, 0), // exact
                rect(20, 0, 5, 10, 0), rect(25, 0, 5, 10, 0), // second curated object split in two
                rect(40, 0, 30, 10, 0), // third and fourth merged
                rect(100, 0, 10, 10, 0)); // false positive; fifth curated object missed
        ObjectiveScore s = new SegmentationAccuracyObjective().evaluate(Collections.singletonList(sample(gt, res)));
        assertEquals(5, s.get("curated"), 0);
        assertEquals(1, s.get("missed"), 0);
        assertEquals(1, s.get("FP"), 0);
        assertEquals(1, s.get("overSegmented"), 0);
        assertEquals(1, s.get("underSegmented"), 0);
        double seg = (1 + 0.5 + 1. / 3 + 1. / 3) / 5; // split object: Jaccard index with the larger piece
        assertEquals(seg, s.get("SEG"), 1e-9);
        assertEquals(4. / 5 + (1 - seg), s.value, 1e-9);
    }

    @Test
    public void segmentationAndTrackingMetrics() { // segmentation metrics only: under-segmentation and tracking metrics need track heads (objects stored in a DAO)
        List<SegmentedObject> gt = Arrays.asList(rect(0, 0, 10, 10, 0), rect(20, 0, 10, 10, 0), rect(40, 0, 10, 10, 0), rect(80, 0, 10, 10, 0));
        List<SegmentedObject> res = Arrays.asList(rect(0, 0, 10, 10, 0), rect(20, 0, 5, 10, 0), rect(25, 0, 5, 10, 0), rect(40, 0, 10, 10, 0), rect(100, 0, 10, 10, 0));
        ObjectiveScore s = new SegmentationErrorCountObjective().evaluate(Collections.singletonList(sample(gt, res)));
        assertEquals(4, s.get("GtCount"), 0);
        assertEquals(5, s.get("PredictionCount"), 0);
        assertEquals(1, s.get("FalseNegative"), 0);
        assertEquals(1, s.get("FalsePositive"), 0);
        assertEquals(1, s.get("OverSegmentation"), 0);
        assertEquals(0, s.get("UnderSegmentationInter") + s.get("UnderSegmentationIntra"), 0);
        assertEquals(3, s.value, 0);
    }

    @Test
    public void spotDetection() {
        List<SegmentedObject> gt = Arrays.asList(rect(0, 0, 3, 3, 0), rect(20, 0, 3, 3, 0), rect(40, 0, 3, 3, 0), rect(60, 0, 3, 3, 0));
        List<SegmentedObject> res = Arrays.asList(rect(1, 0, 3, 3, 5), rect(20, 1, 3, 3, 6), rect(40, 0, 3, 3, 7), // detected (4th missed)
                rect(100, 0, 3, 3, 1), // false positive discriminated by its quality
                rect(120, 0, 3, 3, 6.5)); // false positive with a high quality
        SpotDetectionObjective o = new SpotDetectionObjective().setMatching(ObjectMatcher.MODE.CENTER_TO_CENTER, 3, false).setWeights(1, 1);
        // ranking by quality: 7 (TP), 6.5 (FP), 6 (TP), 5 (TP), 1 (FP): average precision = (1 + 2/3 + 3/4) / 3
        double ap = (1 + 2. / 3 + 3. / 4) / 3;
        ObjectiveScore s = o.evaluate(Collections.singletonList(sample(gt, res)));
        assertEquals(0.75, s.get("sensitivity"), 1e-9);
        assertEquals(2, s.get("FP"), 0);
        assertEquals(3. / 5, s.get("precision"), 1e-9);
        assertEquals(ap, s.get("AP"), 1e-9);
        assertEquals("default relaxation 0.5", 0.5 * 3. / 5 + 0.5 * ap, s.get("specificity"), 1e-9);
        assertEquals(0.25 + 1 - (0.5 * 3. / 5 + 0.5 * ap), s.value, 1e-9);
        // no relaxation: precision of all detected spots; full relaxation: the false positive ranked below all true positives is free
        assertEquals(3. / 5, o.setSpecificityRelaxation(0).evaluate(Collections.singletonList(sample(gt, res))).get("specificity"), 1e-9);
        List<SegmentedObject> resWithoutWeak = Arrays.asList(res.get(0), res.get(1), res.get(2), res.get(4));
        o.setSpecificityRelaxation(1);
        assertEquals(o.evaluate(Collections.singletonList(sample(gt, resWithoutWeak))).value, o.evaluate(Collections.singletonList(sample(gt, res))).value, 1e-9);
    }

    @Test
    public void qualityCalibration() {
        Random r = new Random(1);
        List<double[]> data = new ArrayList<>();
        for (int i = 0; i < 20000; ++i) {
            double q = r.nextDouble() * 8;
            double p = 1 / (1 + Math.exp(-2 * (q - 3)));
            data.add(new double[]{q, r.nextDouble() < p ? 1 : 0});
        }
        bacmman.processing.optimization.QualityCalibration c = bacmman.processing.optimization.QualityCalibration.fit(data);
        assertEquals(3, c.q50, 0.05);
        assertEquals(2, c.slope, 0.1);
    }
}
