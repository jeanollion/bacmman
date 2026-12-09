package bacmman.configuration.parameters;

import bacmman.utils.JSONUtils;
import org.json.simple.JSONArray;

import java.util.Arrays;

/**
 * Array of numbers defined by a range: from <em>Min</em> to <em>Max</em> (included) by <em>Step</em> (e.g. the radii of a transform).
 * Valid if it contains at least one value (Min ≤ Max): a parameter optimization only evaluates valid values.
 * It can be initialized from an {@link ArrayNumberParameter} (configurations saved with an explicit list of values, JSON or {@link #setContentFrom}): Min / Max are the smallest / largest values, and Step the largest step that produces all of them (greatest common divisor of the differences, at the precision of Step), e.g. 1, 2, 4 → 1 to 4 by 1 (3 added)
 * or from a {@link NumberParameter} (configurations saved with a single value): Min = Max = the value, Step unchanged
 */
public class ArrayNumberRangeParameter extends GroupParameterAbstract<ArrayNumberRangeParameter> {
    final BoundedNumberParameter min, max, step;

    /**
     * @param decimalPlaces decimal places of Min and Max (Step has one more)
     * @param lowerBound lower bound of Min and Max (null: none)
     * @param upperBound upper bound of Min and Max (null: none)
     */
    public ArrayNumberRangeParameter(String name, int decimalPlaces, double defaultMin, double defaultMax, double defaultStep, Number lowerBound, Number upperBound) {
        this(name,
                new BoundedNumberParameter("Min", decimalPlaces, defaultMin, lowerBound, upperBound).setHint("Smallest value"),
                new BoundedNumberParameter("Max", decimalPlaces, defaultMax, lowerBound, upperBound).setHint("Largest value (included if it is reached from Min by steps)"),
                new BoundedNumberParameter("Step", decimalPlaces + 1, defaultStep, Math.pow(10, -(decimalPlaces + 1)), null).setHint("Interval between two successive values"));
    }

    protected ArrayNumberRangeParameter(String name, BoundedNumberParameter min, BoundedNumberParameter max, BoundedNumberParameter step) {
        super(name);
        this.min = min;
        this.max = max;
        this.step = step;
        setChildren(min, max, step);
        addValidationFunction(p -> p.getArrayDouble().length > 0); // at least one value: Min ≤ Max
    }

    public BoundedNumberParameter getMin() {
        return min;
    }

    public BoundedNumberParameter getMax() {
        return max;
    }

    public BoundedNumberParameter getStep() {
        return step;
    }

    /**
     * @return values from Min to Max (included) by Step; empty if Min &gt; Max
     */
    public double[] getArrayDouble() {
        double lo = min.getDoubleValue(), hi = max.getDoubleValue(), s = step.getDoubleValue();
        if (lo > hi) return new double[0];
        if (!(s > 0)) return new double[]{lo};
        int n = (int) Math.floor((hi - lo) / s + 1e-6) + 1;
        double precision = Math.pow(10, step.getDecimalPlaceNumber());
        double[] res = new double[n];
        for (int i = 0; i < n; ++i) res[i] = Math.round((lo + i * s) * precision) / precision;
        return res;
    }

    /**
     * Sets the range that contains {@param values}: Min / Max are the smallest / largest values, Step the largest step that produces all of them (at the precision of Step). Empty: unchanged
     */
    public ArrayNumberRangeParameter setFromValues(double... values) {
        if (values == null || values.length == 0) return this;
        double[] v = values.clone();
        Arrays.sort(v);
        min.setValue(v[0]);
        max.setValue(v[v.length - 1]);
        double precision = Math.pow(10, step.getDecimalPlaceNumber());
        long g = 0;
        for (int i = 1; i < v.length; ++i) {
            long d = Math.round((v[i] - v[i - 1]) * precision);
            if (d > 0) g = gcd(g, d);
        }
        if (g > 0) step.setValue(g / precision);
        return this;
    }

    static long gcd(long a, long b) {
        return b == 0 ? a : gcd(b, a % b);
    }

    /** JSON of this parameter, of an {@link ArrayNumberParameter} (list of numbers) or of a {@link NumberParameter} (single number) */
    @Override
    public void initFromJSONEntry(Object jsonEntry) {
        if (jsonEntry instanceof Number) {
            setFromValues(((Number) jsonEntry).doubleValue());
            return;
        }
        if (jsonEntry instanceof JSONArray && isNumberList((JSONArray) jsonEntry)) {
            setFromValues(((JSONArray) jsonEntry).stream().mapToDouble(o -> ((Number) o).doubleValue()).toArray());
            return;
        }
        super.initFromJSONEntry(jsonEntry);
    }

    static boolean isNumberList(JSONArray json) {
        if (json.isEmpty()) return true;
        for (Object o : json) if (!(o instanceof Number)) return false;
        return true;
    }

    /** content of another range, of an {@link ArrayNumberParameter} or of a {@link NumberParameter} */
    @Override
    public void setContentFrom(Parameter other) {
        if (other instanceof ArrayNumberParameter) setFromValues(((ArrayNumberParameter) other).getArrayDouble());
        else if (other instanceof NumberParameter) setFromValues(((NumberParameter<?>) other).getDoubleValue());
        else super.setContentFrom(other);
    }

    /** same range, or an {@link ArrayNumberParameter} with the same values */
    @Override
    public boolean sameContent(Parameter other) {
        if (other instanceof ArrayNumberParameter) return Arrays.equals(getArrayDouble(), ((ArrayNumberParameter) other).getArrayDouble());
        return super.sameContent(other);
    }

    @Override
    public String toString() {
        return name + ": " + min.getValue() + " to " + max.getValue() + " by " + step.getValue();
    }

    @Override
    public ArrayNumberRangeParameter duplicate() {
        ArrayNumberRangeParameter res = new ArrayNumberRangeParameter(name, min.duplicate(), max.duplicate(), step.duplicate());
        transferStateArguments(this, res);
        return res;
    }
}
