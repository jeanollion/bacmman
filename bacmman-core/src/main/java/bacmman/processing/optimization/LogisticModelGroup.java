package bacmman.processing.optimization;

import bacmman.configuration.parameters.*;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;

import java.util.*;

/**
 * Configuration parameter storing a logistic model: an intercept and a list of variables (name, coefficient, mean and standard deviation of the feature).
 * The last fitted model is kept as a hidden value (with the settings of the computation of the features with which it was fitted, see {@link LogisticModelParameter#getSettings()}): the model is <em>modified</em> if the current values differ from it (e.g. a coefficient edited by hand), and the modified values are shown in blue in the configuration tree (see {@link #isModifiedFromFitted(Parameter)}).
 * JSON: {intercept, variables: [{name, coefficient, mean, sd}], settings, fitted}: fitted holds only the values of the last fitted model that differ from the current ones (absent if none; false if the model was never fitted)
 */
public class LogisticModelGroup extends ContainerParameterImpl<LogisticModelGroup> {
    final NumberParameter intercept = new NumberParameter<>("Intercept", 6, 0).setHint("Baseline of the model: log-odds of an object (or link) whose features are all at their mean value. Higher values make all objects (or links) more likely.<br />Technical: p = sigmoid(intercept + Σ coefficient × (feature - mean) / standard deviation)");
    final SimpleListParameter<Variable> variables = new SimpleListParameter<>("Variables", new Variable()).setHint("Features used by the model, one per element: name, weight (coefficient), and the mean and standard deviation of the feature on the data on which the model was fitted.<br />Set when the model is fitted; can be edited, e.g. a coefficient set to 0 removes the effect of a feature. Values that differ from the last fitted model are shown in blue");
    /** last fitted model, null if never fitted */
    Snapshot fitted;
    /** settings of the features of the last fitted model */
    String settings = "";

    static class Snapshot {
        final double intercept;
        final String[] names;
        final double[] coef, mean, sd;
        Snapshot(double intercept, String[] names, double[] coef, double[] mean, double[] sd) {
            this.intercept = intercept;
            this.names = names;
            this.coef = coef;
            this.mean = mean;
            this.sd = sd;
        }
        int indexOf(String name) {
            for (int i = 0; i < names.length; ++i) if (names[i].equals(name)) return i;
            return -1;
        }
        double value(int i, int field) {
            return field == 0 ? coef[i] : field == 1 ? mean[i] : sd[i];
        }
    }

    public LogisticModelGroup(String name) {
        super(name);
        children = Arrays.asList(intercept, variables);
        initChildList();
    }

    @Override
    protected void initChildList() {
        super.initChildren(children);
    }

    /** @return settings of the computation of the features with which the model was fitted (internal value) */
    public String getSettings() {
        return settings == null ? "" : settings;
    }

    public LogisticModelGroup setSettings(String settings) {
        this.settings = settings == null ? "" : settings;
        fireListeners();
        return this;
    }

    public boolean isEmpty() {
        return variables.getChildCount() == 0;
    }

    public String[] getNames() {
        return variables.getChildren().stream().map(v -> v.name.getValue() == null ? "" : v.name.getValue().trim()).toArray(String[]::new);
    }

    public double getIntercept() {
        return intercept.getDoubleValue();
    }

    public double[] getCoefficients() {
        return variables.getChildren().stream().mapToDouble(v -> v.coefficient.getDoubleValue()).toArray();
    }

    public double[] getMeans() {
        return variables.getChildren().stream().mapToDouble(v -> v.mean.getDoubleValue()).toArray();
    }

    public double[] getSds() {
        return variables.getChildren().stream().mapToDouble(v -> v.sd.getDoubleValue()).toArray();
    }

    Snapshot current() {
        return new Snapshot(getIntercept(), getNames(), getCoefficients(), getMeans(), getSds());
    }

    void setCurrent(Snapshot s) {
        this.intercept.setValue(s.intercept);
        variables.removeAllElements();
        for (int i = 0; i < s.names.length; ++i) {
            Variable v = variables.createChildInstance();
            v.name.setValue(s.names[i]);
            v.coefficient.setValue(s.coef[i]);
            v.mean.setValue(s.mean[i]);
            v.sd.setValue(s.sd[i]);
            variables.insert(v);
        }
    }

    /**
     * Sets the model as the fitted model (settings unchanged): current values and last fitted model
     * @param coefficients coefficient of each standardized feature
     */
    public LogisticModelGroup set(double intercept, String[] names, double[] coefficients, double[] means, double[] sds) {
        Snapshot s = new Snapshot(intercept, names.clone(), coefficients.clone(), means.clone(), sds.clone());
        setCurrent(s);
        fitted = s;
        fireListeners();
        return this;
    }

    /** empty model, never fitted */
    public LogisticModelGroup clear() {
        setCurrent(new Snapshot(0, new String[0], new double[0], new double[0], new double[0]));
        fitted = null;
        settings = "";
        fireListeners();
        return this;
    }

    /** @return whether the model was fitted (it may have been modified since, see {@link #isModified()}) */
    public boolean wasFitted() {
        return fitted != null;
    }

    /** @return whether the current values differ from the last fitted model (true if the model was never fitted and is not empty) */
    public boolean isModified() {
        if (fitted == null) return !isEmpty();
        return !same(fitted, current());
    }

    /** @return description of the differences with the last fitted model, null if none */
    public String describeModification() {
        if (!isModified()) return null;
        if (fitted == null) return "set by hand (never fitted)";
        Snapshot c = current();
        List<String> res = new ArrayList<>();
        if (!eq(fitted.intercept, c.intercept)) res.add("intercept");
        if (!Arrays.equals(fitted.names, c.names)) res.add("variables");
        else for (int i = 0; i < c.names.length; ++i) if (!eq(fitted.coef[i], c.coef[i]) || !eq(fitted.mean[i], c.mean[i]) || !eq(fitted.sd[i], c.sd[i])) res.add(c.names[i]);
        return "modified since it was fitted (" + String.join(", ", res) + ")";
    }

    /** restores the last fitted model */
    public LogisticModelGroup resetToFitted() {
        if (fitted != null) {
            setCurrent(fitted);
            fireListeners();
        }
        return this;
    }

    static boolean eq(double a, double b) {
        return a == b || Math.abs(a - b) <= 1e-9 * Math.max(1, Math.max(Math.abs(a), Math.abs(b)));
    }

    static boolean same(Snapshot a, Snapshot b) {
        if (!eq(a.intercept, b.intercept) || !Arrays.equals(a.names, b.names)) return false;
        for (int i = 0; i < a.names.length; ++i) if (!eq(a.coef[i], b.coef[i]) || !eq(a.mean[i], b.mean[i]) || !eq(a.sd[i], b.sd[i])) return false;
        return true;
    }

    /**
     * @return whether {@param p} is (or contains) a value of a logistic model that differs from its last fitted model (shown in blue in the configuration tree)
     */
    public static boolean isModifiedFromFitted(Parameter p) {
        LogisticModelGroup g = null;
        Variable var = null;
        int field = -1;
        for (Parameter q = p; q != null; q = q.getParent() instanceof Parameter ? (Parameter) q.getParent() : null) {
            if (q instanceof LogisticModelGroup) {
                g = (LogisticModelGroup) q;
                break;
            }
            if (q instanceof Variable) var = (Variable) q;
        }
        if (g == null || g.fitted == null) return false;
        if (p == g || p == g.variables) return g.isModified();
        if (p == g.intercept) return !eq(g.fitted.intercept, g.getIntercept());
        if (var == null) return false;
        int i = g.fitted.indexOf(var.name.getValue() == null ? "" : var.name.getValue().trim());
        if (i < 0) return true; // variable not in the fitted model
        if (p == var.name) return false;
        if (p == var.coefficient) field = 0;
        else if (p == var.mean) field = 1;
        else if (p == var.sd) field = 2;
        if (field >= 0) return !eq(g.fitted.value(i, field), field == 0 ? var.coefficient.getDoubleValue() : field == 1 ? var.mean.getDoubleValue() : var.sd.getDoubleValue());
        return !eq(g.fitted.coef[i], var.coefficient.getDoubleValue()) || !eq(g.fitted.mean[i], var.mean.getDoubleValue()) || !eq(g.fitted.sd[i], var.sd.getDoubleValue()); // the variable
    }

    @Override
    public void setContentFrom(Parameter other) {
        super.setContentFrom(other);
        if (other instanceof LogisticModelGroup) {
            settings = ((LogisticModelGroup) other).getSettings();
            fitted = ((LogisticModelGroup) other).fitted;
        }
    }

    @Override
    public boolean sameContent(Parameter other) {
        if (!(super.sameContent(other) && other instanceof LogisticModelGroup && getSettings().equals(((LogisticModelGroup) other).getSettings()))) return false;
        Snapshot f = ((LogisticModelGroup) other).fitted;
        return fitted == null ? f == null : f != null && same(fitted, f);
    }

    @Override
    public LogisticModelGroup duplicate() {
        LogisticModelGroup res = new LogisticModelGroup(name);
        res.setContentFrom(this);
        transferStateArguments(this, res);
        return res;
    }

    static JSONArray variablesJSON(Snapshot s) {
        JSONArray res = new JSONArray();
        for (int i = 0; i < s.names.length; ++i) res.add(variableJSON(s, i, true, true, true));
        return res;
    }

    static JSONObject variableJSON(Snapshot s, int i, boolean coef, boolean mean, boolean sd) {
        JSONObject v = new JSONObject();
        v.put("name", s.names[i]);
        if (coef) v.put("coefficient", s.coef[i]);
        if (mean) v.put("mean", s.mean[i]);
        if (sd) v.put("sd", s.sd[i]);
        return v;
    }

    @Override
    public Object toJSONEntry() {
        Snapshot c = current();
        JSONObject res = new JSONObject();
        res.put("intercept", c.intercept);
        res.put("variables", variablesJSON(c));
        res.put("settings", getSettings());
        if (fitted == null) res.put("fitted", false);
        else if (!same(fitted, c)) { // only the values of the last fitted model that differ from the current ones
            JSONObject f = new JSONObject();
            if (!eq(fitted.intercept, c.intercept)) f.put("intercept", fitted.intercept);
            if (!Arrays.equals(fitted.names, c.names)) f.put("variables", variablesJSON(fitted));
            else {
                JSONArray changed = new JSONArray();
                for (int i = 0; i < c.names.length; ++i) {
                    boolean dc = !eq(fitted.coef[i], c.coef[i]), dm = !eq(fitted.mean[i], c.mean[i]), ds = !eq(fitted.sd[i], c.sd[i]);
                    if (dc || dm || ds) changed.add(variableJSON(fitted, i, dc, dm, ds));
                }
                if (!changed.isEmpty()) f.put("changed", changed);
            }
            res.put("fitted", f);
        }
        return res;
    }

    static Snapshot fromJSON(Object intercept, Object variables) {
        List<?> vl = variables instanceof List ? (List<?>) variables : Collections.emptyList();
        int n = vl.size();
        String[] names = new String[n];
        double[] coef = new double[n], mean = new double[n], sd = new double[n];
        for (int i = 0; i < n; ++i) {
            JSONObject v = (JSONObject) vl.get(i);
            names[i] = String.valueOf(v.get("name"));
            coef[i] = num(v.get("coefficient"), 0);
            mean[i] = num(v.get("mean"), 0);
            sd[i] = num(v.get("sd"), 1);
        }
        return new Snapshot(num(intercept, 0), names, coef, mean, sd);
    }

    static double num(Object o, double def) {
        return o instanceof Number ? ((Number) o).doubleValue() : def;
    }

    @Override
    public void initFromJSONEntry(Object jsonEntry) {
        if (!(jsonEntry instanceof JSONObject)) return; // other formats (e.g. configurations saved before): empty model, to be fitted
        JSONObject o = (JSONObject) jsonEntry;
        Snapshot c = fromJSON(o.get("intercept"), o.get("variables"));
        setCurrent(c);
        settings = o.get("settings") == null ? "" : o.get("settings").toString();
        Object f = o.get("fitted");
        if (Boolean.FALSE.equals(f)) fitted = null;
        else if (!(f instanceof JSONObject)) fitted = c; // identical to the current values
        else {
            JSONObject fo = (JSONObject) f;
            double ic = fo.containsKey("intercept") ? num(fo.get("intercept"), 0) : c.intercept;
            if (fo.containsKey("variables")) {
                Snapshot fv = fromJSON(ic, fo.get("variables"));
                fitted = fv;
            } else {
                double[] coef = c.coef.clone(), mean = c.mean.clone(), sd = c.sd.clone();
                if (fo.get("changed") instanceof List) for (Object v : (List<?>) fo.get("changed")) {
                    JSONObject vo = (JSONObject) v;
                    int i = c.indexOf(String.valueOf(vo.get("name")));
                    if (i < 0) continue;
                    if (vo.containsKey("coefficient")) coef[i] = num(vo.get("coefficient"), coef[i]);
                    if (vo.containsKey("mean")) mean[i] = num(vo.get("mean"), mean[i]);
                    if (vo.containsKey("sd")) sd[i] = num(vo.get("sd"), sd[i]);
                }
                fitted = new Snapshot(ic, c.names.clone(), coef, mean, sd);
            }
        }
    }

    /**
     * One variable of the model
     */
    public static class Variable extends ContainerParameterImpl<Variable> {
        final TextParameter name = new TextParameter("Name", "", true, false).setHint("Name of the feature (computed by the plugin that holds the model)");
        final NumberParameter coefficient = new NumberParameter<>("Coefficient", 6, 0).setHint("Weight of the feature: positive: objects with a higher value are more likely true; negative: less likely; 0: the feature has no effect. Larger absolute values give the feature more influence.<br />Technical: coefficient of the standardized feature (feature - mean) / standard deviation, in log-odds per standard deviation");
        final NumberParameter mean = new NumberParameter<>("Mean", 6, 0).setHint("Mean of the feature on the data on which the model was fitted (standardization; do not modify unless the coefficient is modified accordingly)");
        final NumberParameter sd = new BoundedNumberParameter("Standard Deviation", 6, 1, 0, null).setHint("Standard deviation of the feature on the data on which the model was fitted (standardization; do not modify unless the coefficient is modified accordingly)");

        public Variable() {
            this("Variable");
        }

        public Variable(String name) {
            super(name);
            children = Arrays.asList(this.name, coefficient, mean, sd);
            initChildList();
        }

        @Override
        protected void initChildList() {
            super.initChildren(children);
        }

        @Override
        public String toString() {
            String n = name.getValue() == null || name.getValue().isEmpty() ? "Variable" : name.getValue();
            return n + ": " + bacmman.utils.Utils.format(coefficient.getDoubleValue(), 3);
        }

        @Override
        public Variable duplicate() {
            Variable res = new Variable(getName());
            res.setContentFrom(this);
            transferStateArguments(this, res);
            return res;
        }

        @Override
        public Object toJSONEntry() {
            return bacmman.utils.JSONUtils.toJSONArrayMap(children);
        }

        @Override
        public void initFromJSONEntry(Object jsonEntry) {
            if (jsonEntry instanceof JSONArray) bacmman.utils.JSONUtils.fromJSONArrayMap(children, (JSONArray) jsonEntry);
        }
    }
}
