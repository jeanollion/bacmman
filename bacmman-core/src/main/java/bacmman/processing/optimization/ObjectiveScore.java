package bacmman.processing.optimization;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Value of an optimization objective (minimized), with the metrics it is made of (for display)
 */
public class ObjectiveScore {
    public final double value;
    public final Map<String, Double> metrics = new LinkedHashMap<>();

    public ObjectiveScore(double value) {
        this.value = value;
    }

    public ObjectiveScore put(String metric, double value) {
        metrics.put(metric, value);
        return this;
    }

    public double get(String metric) {
        Double v = metrics.get(metric);
        return v == null ? Double.NaN : v;
    }

    @Override
    public String toString() {
        return String.format("score=%.4f ", value) + metrics.entrySet().stream().map(e -> e.getKey() + "=" + format(e.getValue())).collect(Collectors.joining(" "));
    }

    static String format(double v) {
        if (v == Math.rint(v) && Math.abs(v) < 1e9) return String.valueOf((long) v);
        return String.format("%.4g", v);
    }
}
