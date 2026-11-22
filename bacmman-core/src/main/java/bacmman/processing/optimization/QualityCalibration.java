package bacmman.processing.optimization;

import bacmman.data_structure.SegmentedObject;
import bacmman.processing.tracking_evaluation.ObjectMatcher;

import java.util.*;

/**
 * Calibration of object qualities on curated data: the probability that a segmented object matches a curated object is fitted as logistic in its quality (maximum likelihood), P = 1 / (1 + exp(-slope × (quality - q50))).
 */
public class QualityCalibration {
    /** quality at which an object is as likely true as false */
    public final double q50;
    /** log-odds per unit of quality */
    public final double slope;
    public final int objects, trueObjects;
    /** mean log-likelihood of the fit */
    public final double meanLogLikelihood;

    QualityCalibration(double q50, double slope, int objects, int trueObjects, double meanLogLikelihood) {
        this.q50 = q50;
        this.slope = slope;
        this.objects = objects;
        this.trueObjects = trueObjects;
        this.meanLogLikelihood = meanLogLikelihood;
    }

    public double logOdds(double quality) {
        return slope * (quality - q50);
    }

    /**
     * @param samples segmented (result) and curated objects
     * @param matcher matching between curated and segmented objects: matched segmented objects are true objects
     * @return the calibration, or null if there are no true objects or no false objects
     */
    public static QualityCalibration fit(List<CuratedSample> samples, ObjectMatcher matcher) {
        List<double[]> data = new ArrayList<>();
        for (CuratedSample s : samples) {
            for (Map.Entry<Integer, List<SegmentedObject>> e : s.result.entrySet()) {
                List<SegmentedObject> gt = s.groundTruth.get(e.getKey());
                Set<SegmentedObject> matched = new HashSet<>();
                if (gt != null) for (ObjectMatcher.Match<SegmentedObject, SegmentedObject> m : matcher.match(gt, e.getValue(), SegmentedObject::getRegion, SegmentedObject::getRegion)) matched.add(m.result);
                for (SegmentedObject o : e.getValue()) data.add(new double[]{o.getRegion().getQuality(), matched.contains(o) ? 1 : 0});
            }
        }
        return fit(data);
    }

    /**
     * @param data (quality, 1 if true object else 0)
     */
    public static QualityCalibration fit(List<double[]> data) {
        List<double[]> finite = new ArrayList<>(data.size());
        for (double[] d : data) if (Double.isFinite(d[0])) finite.add(d);
        data = finite;
        int pos = 0;
        for (double[] d : data) if (d[1] == 1) ++pos;
        if (pos == 0 || pos == data.size()) return null;
        double a = Math.log((double) pos / (data.size() - pos)), b = 0; // a + b × quality, Newton iterations
        for (int it = 0; it < 100; ++it) {
            double ga = 0, gb = 0, haa = 0, hab = 0, hbb = 0;
            for (double[] d : data) {
                double p = 1 / (1 + Math.exp(-(a + b * d[0])));
                double w = p * (1 - p);
                ga += d[1] - p;
                gb += (d[1] - p) * d[0];
                haa += w;
                hab += w * d[0];
                hbb += w * d[0] * d[0];
            }
            double det = haa * hbb - hab * hab;
            if (!(det > 0)) break;
            double da = (hbb * ga - hab * gb) / det, db = (haa * gb - hab * ga) / det;
            // damped step: avoid divergence when classes are (almost) separable
            double scale = Math.min(1, 5 / (Math.abs(da) + Math.abs(db)));
            a += scale * da;
            b += scale * db;
            if (Math.abs(da) + Math.abs(db) < 1e-9) break;
        }
        double ll = 0;
        for (double[] d : data) {
            double p = 1 / (1 + Math.exp(-(a + b * d[0])));
            p = Math.min(Math.max(p, 1e-12), 1 - 1e-12);
            ll += d[1] == 1 ? Math.log(p) : Math.log(1 - p);
        }
        return new QualityCalibration(b == 0 ? Double.NaN : -a / b, b, data.size(), pos, ll / data.size());
    }

    @Override
    public String toString() {
        return String.format("quality calibration: P(true) = 0.5 at quality %.3f, slope %.3f per unit of quality (objects: %d, true: %d, mean log-likelihood: %.4f)", q50, slope, objects, trueObjects, meanLogLikelihood);
    }
}
