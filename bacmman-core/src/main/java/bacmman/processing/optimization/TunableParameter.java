package bacmman.processing.optimization;

import bacmman.configuration.parameters.NumberParameter;

import java.util.function.Consumer;
import java.util.function.DoubleSupplier;

/**
 * A numerical parameter that an optimizer can tune within bounds. Optimizers work on a normalized coordinate in [0, 1] (linear or logarithmic scale).
 */
public class TunableParameter {
    public final String name;
    final double min, max;
    final boolean log, integer;
    final DoubleSupplier getter;
    final Consumer<Double> setter;

    /**
     * @param log logarithmic scale (min must be &gt; 0): suited to costs and weights that span orders of magnitude
     * @param integer values are rounded
     */
    public TunableParameter(String name, double min, double max, boolean log, boolean integer, DoubleSupplier getter, Consumer<Double> setter) {
        if (!(max > min)) throw new IllegalArgumentException("max must be > min for " + name);
        if (log && min <= 0) throw new IllegalArgumentException("log scale needs min > 0 for " + name);
        this.name = name;
        this.min = min;
        this.max = max;
        this.log = log;
        this.integer = integer;
        this.getter = getter;
        this.setter = setter;
    }

    /**
     * Tunable parameter backed by a bacmman configuration parameter
     */
    public static TunableParameter of(NumberParameter<?> p, double min, double max, boolean log) {
        boolean integer = p.getDecimalPlaceNumber() == 0;
        return new TunableParameter(p.getName(), min, max, log, integer, p::getDoubleValue, v -> p.setValue(v));
    }

    public double get() {
        return getter.getAsDouble();
    }

    public void set(double value) {
        double v = Math.max(min, Math.min(max, value));
        if (integer) v = Math.round(v);
        setter.accept(v);
    }

    /** @return value of the normalized coordinate u ∈ [0, 1] */
    public double fromUnit(double u) {
        u = Math.max(0, Math.min(1, u));
        double v = log ? Math.exp(Math.log(min) + u * (Math.log(max) - Math.log(min))) : min + u * (max - min);
        return integer ? Math.round(v) : v;
    }

    /** @return normalized coordinate of a value */
    public double toUnit(double value) {
        value = Math.max(min, Math.min(max, value));
        return log ? (Math.log(value) - Math.log(min)) / (Math.log(max) - Math.log(min)) : (value - min) / (max - min);
    }

    @Override
    public String toString() {
        return name + "=" + get();
    }
}
