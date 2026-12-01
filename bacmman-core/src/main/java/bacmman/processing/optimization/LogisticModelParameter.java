package bacmman.processing.optimization;

import java.util.*;
import java.util.function.Supplier;

import bacmman.configuration.parameters.*;

/**
 * Logistic model stored in the configuration ({@link LogisticModelGroup}: intercept, and for each variable: feature name, coefficient of the standardized feature, mean and standard deviation of the feature): p = sigmoid(intercept + Σ coef_i (x_i - mean_i) / sd_i). The features are defined by the plugin that holds the model; the settings of their computation with which the model was fitted are an internal value of the group.
 * The model is <em>fitted</em> if it has exactly the features expected by the plugin (see {@link #setExpectedFeatures}), in any order. It is a <em>fallback</em> if its features are a part of the expected features (e.g. fitted on a dataset that does not contain all the features of the settings): it can be used (the other features are ignored), but should be fitted again on the wanted training data. Otherwise (empty model, model with features that the settings do not compute, other feature settings) it is not fitted: the parameter is invalid and the model cannot be used until it is fitted again
 */
public class LogisticModelParameter {
    final LogisticModelGroup group;
    Supplier<String[]> expectedFeatures;
    Supplier<String> expectedSettings;
    /** instances by group (instances with validation): status of a group of a configuration tree */
    static final Map<LogisticModelGroup, LogisticModelParameter> INSTANCES = Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * @param name name of the group
     * @param hint description of the model and of its features
     */
    public LogisticModelParameter(String name, String hint) {
        this(name, hint, true);
    }

    LogisticModelParameter(String name, String hint, boolean validation) {
        this(new LogisticModelGroup(name), hint, validation);
    }

    LogisticModelParameter(LogisticModelGroup group, String hint, boolean validation) {
        this.group = group;
        if (hint != null) group.setHint(hint + "<br />Values that differ from the last fitted model (e.g. edited by hand) are shown in blue.<br />How to fit it: in the Parameter Tuning tab, on curated data (the model is fitted before the other parameters are optimized), or by right-clicking on this parameter: <em>Fit on default dataset</em> (data provided with the plugin, only if it contains the features of the current settings). The parameter is shown as invalid (not fitted) when the settings of the features changed since the model was fitted: fit it again.<br />Technical: the settings with which the model was fitted are stored with it (not editable); a model fitted on a part of the features of the current settings (fallback, e.g. on the default dataset) is valid and ignores the other features");
        if (validation) {
            INSTANCES.put(group, this);
            group.addValidationFunction(g -> { // g may be a copy of the group of this instance
                if (g == group) return getStatus() == null;
                return wrap(g).getStatus() == null;
            });
        }
    }

    /** @return wrapper of {@param g} (a copy of the group of this instance) with the same expected features and settings */
    LogisticModelParameter wrap(LogisticModelGroup g) {
        return new LogisticModelParameter(g, null, false).setExpectedFeatures(expectedFeatures).setExpectedSettings(expectedSettings);
    }

    /**
     * @param expectedFeatures names of the features of the current settings of the plugin that holds the model (used for the validation of the parameter)
     */
    public LogisticModelParameter setExpectedFeatures(Supplier<String[]> expectedFeatures) {
        this.expectedFeatures = expectedFeatures;
        return this;
    }

    /**
     * @param expectedSettings settings of the computation of the features that are not given by their names (see {@link #getSettings()}), null or empty if none
     */
    public LogisticModelParameter setExpectedSettings(Supplier<String> expectedSettings) {
        this.expectedSettings = expectedSettings;
        return this;
    }

    /** @return settings of the features with which the stored model was fitted (empty: none) */
    public String getSettings() {
        return group.getSettings();
    }

    /** @param featureSettings settings of the features with which the stored model was fitted */
    public LogisticModelParameter setSettings(String featureSettings) {
        group.setSettings(featureSettings);
        return this;
    }

    /** @return expected settings of the features, empty if none */
    public String getExpectedSettings() {
        if (expectedSettings == null) return "";
        String s = expectedSettings.get();
        return s == null ? "" : s;
    }

    /** @return null if the current values are those of the last fitted model, otherwise a description of the modifications (e.g. coefficient edited by hand) */
    public String getModificationStatus() {
        return group.describeModification();
    }

    public LogisticModelGroup getParameter() {
        return group;
    }

    public boolean isEmpty() {
        return group.isEmpty();
    }

    /** @return names of the features of the stored model (empty if none) */
    public String[] getFeatureNames() {
        return group.getNames();
    }

    /** @return null if the model is fitted for the expected features (or if no features are expected), otherwise the reason why it is not fitted */
    public String getStatus() {
        if (expectedFeatures == null) return null;
        String[] exp;
        try {
            exp = expectedFeatures.get();
        } catch (RuntimeException e) {
            return null; // features cannot be computed in this context
        }
        return exp == null ? null : getStatus(exp);
    }

    /**
     * @param names names of the features expected by the plugin
     * @return null if the model is fitted for these features (all of them, or a part of them: fallback), otherwise the reason why it is not fitted
     */
    public String getStatus(String[] names) {
        if (isEmpty()) return group.getName() + ": not fitted";
        String[] stored = getFeatureNames();
        Set<String> s = new LinkedHashSet<>(Arrays.asList(stored)), e = new LinkedHashSet<>(Arrays.asList(names));
        if (s.size() != stored.length) return group.getName() + ": not fitted (duplicated variable names)";
        if (e.containsAll(s)) { // fitted, or fallback (part of the features)
            String es;
            try {
                es = getExpectedSettings();
            } catch (RuntimeException ex) {
                return null;
            }
            if (!es.equals(getSettings())) return group.getName() + ": not fitted for the current settings of the features (fitted with: " + (getSettings().isEmpty() ? "unknown settings" : getSettings()) + "; current: " + es + "). Fit the model again";
            return null;
        }
        Set<String> missing = new LinkedHashSet<>(e);
        missing.removeAll(s);
        Set<String> extra = new LinkedHashSet<>(s);
        extra.removeAll(e);
        return group.getName() + ": not fitted for the current settings" + (missing.isEmpty() ? "" : "; features missing from the model: " + String.join(", ", missing)) + (extra.isEmpty() ? "" : "; features of the model that the settings do not compute: " + String.join(", ", extra)) + ". Fit the model again";
    }

    /**
     * @param names names of the features expected by the plugin
     * @return null if the model is fitted with all these features, otherwise (fallback model, fitted on a part of the features, see {@link #getStatus(String[])}) the features that it does not use
     */
    public String getFallbackStatus(String[] names) {
        if (getStatus(names) != null) return null;
        Set<String> missing = new LinkedHashSet<>(Arrays.asList(names));
        missing.removeAll(Arrays.asList(getFeatureNames()));
        return missing.isEmpty() ? null : group.getName() + ": fallback model, fitted without the features " + String.join(", ", missing) + ". Fit it on the wanted training data (e.g. curated data, Parameter Tuning tab)";
    }

    /** @return fallback status (see {@link #getFallbackStatus(String[])}) for the expected features, null if fitted or if no features are expected */
    public String getFallbackStatus() {
        if (expectedFeatures == null) return null;
        try {
            String[] exp = expectedFeatures.get();
            return exp == null ? null : getFallbackStatus(exp);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** @return fallback status of a group storing a model in a configuration tree (see {@link #getFallbackStatus()}), null if fitted or unknown */
    public static String getFallbackStatus(LogisticModelGroup group) {
        LogisticModelParameter p = INSTANCES.get(group);
        return p == null ? null : p.getFallbackStatus();
    }

    /**
     * @param names names of the features expected by the plugin, in the order in which they are computed
     * @return the model with its features in the order of {@param names}, null if the model is not fitted for these features (see {@link #getStatus(String[])}). A fallback model has a coefficient 0 for the features it does not use
     */
    public LogisticModel getModel(String[] names) {
        if (getStatus(names) != null) return null;
        String[] stored = getFeatureNames();
        double[] c = group.getCoefficients(), m = group.getMeans(), sd = group.getSds();
        Map<String, Integer> idx = new HashMap<>();
        for (int i = 0; i < stored.length; ++i) idx.put(stored[i], i);
        double[] coef = new double[names.length + 1], mm = new double[names.length], ss = new double[names.length];
        coef[0] = group.getIntercept();
        for (int i = 0; i < names.length; ++i) {
            Integer j = idx.get(names[i]);
            if (j == null) { // fallback model: feature not used
                ss[i] = 1;
                continue;
            }
            coef[i + 1] = c[j];
            mm[i] = m[j];
            ss[i] = sd[j] > 0 ? sd[j] : 1;
        }
        return LogisticModel.of(names, mm, ss, coef);
    }

    /**
     * @return the model with the features and the order in which they are stored, null if empty
     */
    public LogisticModel getStoredModel() {
        return getStoredModel(group);
    }

    /** sets the model (null: empty model). The settings are unchanged */
    public LogisticModelParameter setModel(LogisticModel m) {
        setModel(group, m, null);
        return this;
    }

    /** @return whether {@param p} is a parameter storing a logistic model (see {@link #getParameter()}) */
    public static boolean isModelGroup(bacmman.configuration.parameters.Parameter p) {
        return p instanceof LogisticModelGroup;
    }

    /** sets the model stored in {@param group}, e.g. a group found in a configuration tree by name. The feature settings are unchanged */
    public static void setModel(LogisticModelGroup group, LogisticModel m) {
        setModel(group, m, null);
    }

    /**
     * @param m model, null: empty model (settings cleared)
     * @param featureSettings settings of the features with which the model was fitted (null: unchanged)
     */
    public static void setModel(LogisticModelGroup group, LogisticModel m, String featureSettings) {
        if (m == null) group.clear();
        else {
            double[] coef = m.getCoefficients();
            group.set(coef[0], m.names, Arrays.copyOfRange(coef, 1, coef.length), m.getMean(), m.getSd());
        }
        if (featureSettings != null) group.setSettings(featureSettings);
    }

    /** @return the model stored in {@param group} (features in stored order), null if empty */
    public static LogisticModel getStoredModel(LogisticModelGroup group) {
        if (group.isEmpty()) return null;
        double[] c = group.getCoefficients();
        double[] coef = new double[c.length + 1];
        coef[0] = group.getIntercept();
        System.arraycopy(c, 0, coef, 1, c.length);
        return LogisticModel.of(group.getNames(), group.getMeans(), group.getSds(), coef);
    }
}
