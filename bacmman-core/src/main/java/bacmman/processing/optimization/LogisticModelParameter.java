package bacmman.processing.optimization;

import java.util.*;
import java.util.function.Supplier;

import bacmman.configuration.parameters.*;

/**
 * Logistic model stored in the configuration (feature names, intercept, one coefficient per standardized feature, mean and standard deviation of each feature): p = sigmoid(intercept + Σ coef_i (x_i - mean_i) / sd_i). The features are defined by the plugin that holds the model.
 * The model is <em>fitted</em> if it has exactly the features expected by the plugin (see {@link #setExpectedFeatures}), in any order. It is a <em>fallback</em> if its features are a part of the expected features (e.g. fitted on a dataset that does not contain all the features of the settings): it can be used (the other features are ignored), but should be fitted again on the wanted training data. Otherwise (empty model, model with features that the settings do not compute, other feature settings) it is not fitted: the parameter is invalid and the model cannot be used until it is fitted again
 */
public class LogisticModelParameter {
    public static final String SEPARATOR = "; ";
    final TextParameter features = new TextParameter("Features", "", true, true).setHint("Names of the features of the model, in the order of the values below (separated by \"" + SEPARATOR + "\"). Set when the model is fitted");
    final TextParameter settings = new TextParameter("Feature Settings", "", true, true).setHint("Settings of the computation of the features that are not given by their names (e.g. scales of the reference values, background estimation). Set when the model is fitted: the model is not fitted for other settings");
    final NumberParameter intercept = new NumberParameter<>("Intercept", 6, 0).setHint("Intercept of the logistic model");
    final ArrayNumberParameter coefficients = array("Coefficients", "Coefficient of each standardized feature");
    final ArrayNumberParameter means = array("Feature Means", "Mean of each feature (standardization)");
    final ArrayNumberParameter sds = array("Feature Standard Deviations", "Standard deviation of each feature (standardization)");
    final GroupParameter group;
    Supplier<String[]> expectedFeatures;
    Supplier<String> expectedSettings;
    /** instances by group (instances with validation): status of a group of a configuration tree */
    static final Map<GroupParameter, LogisticModelParameter> INSTANCES = Collections.synchronizedMap(new WeakHashMap<>());

    static ArrayNumberParameter array(String name, String hint) {
        return new ArrayNumberParameter(name, -1, new BoundedNumberParameter("Value", 6, 0, null, null)).setHint(hint + ", in the order of the features of the model (see <em>Features</em>)");
    }

    /**
     * @param name name of the group
     * @param hint description of the model and of its features
     */
    public LogisticModelParameter(String name, String hint) {
        this(name, hint, true);
    }

    LogisticModelParameter(String name, String hint, boolean validation) {
        group = new GroupParameter(name, features, settings, intercept, coefficients, means, sds).setHint(hint + "<br />Fitted on curated data: Parameter Tuning tab (the model is fitted before the other parameters are optimized), or on the default dataset of the plugin (if it contains the features of the settings): right-click on this parameter. The model is not fitted (invalid parameter) if it does not have exactly the features of the current settings");
        if (validation) INSTANCES.put(group, this);
        if (validation) group.addValidationFunction(g -> { // content of g: the group may be a copy of the group of this instance
            if (g == group) return getStatus() == null;
            LogisticModelParameter copy = new LogisticModelParameter(g.getName(), "", false).setExpectedFeatures(expectedFeatures).setExpectedSettings(expectedSettings);
            ParameterUtils.setContent(copy.group.getChildren(), g.getChildren());
            return copy.getStatus() == null;
        });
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
        return settings.getValue() == null ? "" : settings.getValue();
    }

    /** @param featureSettings settings of the features with which the stored model was fitted */
    public LogisticModelParameter setSettings(String featureSettings) {
        settings.setValue(featureSettings == null ? "" : featureSettings);
        return this;
    }

    /** @return expected settings of the features, empty if none */
    public String getExpectedSettings() {
        if (expectedSettings == null) return "";
        String s = expectedSettings.get();
        return s == null ? "" : s;
    }

    public GroupParameter getParameter() {
        return group;
    }

    public boolean isEmpty() {
        return coefficients.getArrayDouble().length == 0;
    }

    /** @return names of the features of the stored model (empty if none) */
    public String[] getFeatureNames() {
        return featureNames(features.getValue());
    }

    static String[] featureNames(String text) {
        if (text == null || text.trim().isEmpty()) return new String[0];
        return Arrays.stream(text.split(SEPARATOR.trim())).map(String::trim).toArray(String[]::new);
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
     * @return null if the model has exactly these features, otherwise the reason why it is not fitted
     */
    public String getStatus(String[] names) {
        if (isEmpty()) return group.getName() + ": not fitted";
        String[] stored = getFeatureNames();
        int n = coefficients.getArrayDouble().length;
        if (stored.length != n || means.getArrayDouble().length != n || sds.getArrayDouble().length != n) return group.getName() + ": not fitted (inconsistent model: " + stored.length + " feature names, " + n + " coefficients, " + means.getArrayDouble().length + " means, " + sds.getArrayDouble().length + " standard deviations)";
        Set<String> s = new LinkedHashSet<>(Arrays.asList(stored)), e = new LinkedHashSet<>(Arrays.asList(names));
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
    public static String getFallbackStatus(GroupParameter group) {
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
        double[] c = coefficients.getArrayDouble(), m = means.getArrayDouble(), sd = sds.getArrayDouble();
        Map<String, Integer> idx = new HashMap<>();
        for (int i = 0; i < stored.length; ++i) idx.put(stored[i], i);
        double[] coef = new double[names.length + 1], mm = new double[names.length], ss = new double[names.length];
        coef[0] = intercept.getDoubleValue();
        for (int i = 0; i < names.length; ++i) {
            Integer j = idx.get(names[i]);
            if (j == null) { // fallback model: feature not used
                ss[i] = 1;
                continue;
            }
            coef[i + 1] = c[j];
            mm[i] = m[j];
            ss[i] = sd[j];
        }
        return LogisticModel.of(names, mm, ss, coef);
    }

    /**
     * @return the model with the features and the order in which they are stored, null if empty
     */
    public LogisticModel getStoredModel() {
        if (isEmpty() || getFeatureNames().length != coefficients.getArrayDouble().length) return null;
        double[] c = coefficients.getArrayDouble();
        double[] coef = new double[c.length + 1];
        coef[0] = intercept.getDoubleValue();
        System.arraycopy(c, 0, coef, 1, c.length);
        return LogisticModel.of(getFeatureNames(), means.getArrayDouble(), sds.getArrayDouble(), coef);
    }

    public LogisticModelParameter setModel(LogisticModel m) {
        setModel(this, m);
        return this;
    }

    static void setModel(LogisticModelParameter p, LogisticModel m) {
        if (m == null) {
            p.features.setValue("");
            p.settings.setValue("");
            p.coefficients.setValue(new double[0]);
            p.means.setValue(new double[0]);
            p.sds.setValue(new double[0]);
            p.intercept.setValue(0);
            return;
        }
        double[] coef = m.getCoefficients();
        p.features.setValue(String.join(SEPARATOR, m.names));
        p.intercept.setValue(coef[0]);
        p.coefficients.setValue(Arrays.copyOfRange(coef, 1, coef.length));
        p.means.setValue(m.getMean());
        p.sds.setValue(m.getSd());
    }

    /** @return whether {@param p} is a group parameter storing a logistic model (see {@link #getParameter()}) */
    public static boolean isModelGroup(Parameter p) {
        if (!(p instanceof GroupParameter)) return false;
        List<Parameter> c = ((GroupParameter) p).getChildren();
        return c.size() == 6 && "Features".equals(c.get(0).getName()) && "Feature Settings".equals(c.get(1).getName()) && "Intercept".equals(c.get(2).getName()) && "Feature Standard Deviations".equals(c.get(5).getName());
    }

    /** sets the model stored in group parameter {@param group} (see {@link #getParameter()}), e.g. a group found in a configuration tree by name. The feature settings are unchanged */
    public static void setModel(GroupParameter group, LogisticModel m) {
        setModel(group, m, null);
    }

    /**
     * @param featureSettings settings of the features with which the model was fitted (null: unchanged)
     */
    public static void setModel(GroupParameter group, LogisticModel m, String featureSettings) {
        LogisticModelParameter p = new LogisticModelParameter(group.getName(), "", false);
        ParameterUtils.setContent(p.group.getChildren(), group.getChildren());
        p.setModel(m);
        if (featureSettings != null) p.setSettings(featureSettings);
        ParameterUtils.setContent(group.getChildren(), p.group.getChildren());
    }

    /** @return the model stored in group parameter {@param group} (features in stored order), null if empty */
    public static LogisticModel getStoredModel(GroupParameter group) {
        LogisticModelParameter p = new LogisticModelParameter(group.getName(), "", false);
        ParameterUtils.setContent(p.group.getChildren(), group.getChildren());
        return p.getStoredModel();
    }
}
