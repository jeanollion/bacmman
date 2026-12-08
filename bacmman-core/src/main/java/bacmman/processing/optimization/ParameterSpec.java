package bacmman.processing.optimization;

import bacmman.configuration.parameters.*;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * A parameter of a configuration tree (e.g. the processing pipeline of an object class) chosen for optimization:
 * <ul>
 *     <li>numerical parameter, with an optional range</li>
 *     <li>choice parameter (e.g. a formula), with an optional subset of choices: all choices are tried</li>
 * </ul>
 * The parameter is identified by the names of the parameters on its path in the tree, so that a specification can be applied to a copy of the tree, can be stored (JSON), and remains valid when conditional parameters change. A specification can be inactive (unresolved) in a configuration, e.g. a parameter of a formula that is not selected.
 * Parameters that are not optimized keep their configured value.
 */
public class ParameterSpec {
    final List<String> path;
    final String name;
    List<String> choices;
    boolean optimized = true;
    Double min, max;
    Boolean log;
    List<String> sourcePath;
    double ratio = 1;
    /** paths of the parameters influenced by this one (or of parameters that contain them), see {@link OptimizationHint#influences} */
    final List<List<String>> influenced = new ArrayList<>();

    /**
     * @param path names of the parameters from a child of the root to the parameter (included)
     */
    /** path element of a parameter without name (e.g. element of a list such as a filter sequence): index in its parent, e.g. "#0" */
    public static final String INDEX_PREFIX = "#";

    /**
     * @return path element of {@param p}: its name, or its index in its parent if it has no name (see {@link #INDEX_PREFIX})
     */
    public static String pathElement(Parameter p) {
        if (p.getName() != null) return p.getName();
        Object parent = p.getParent();
        if (parent instanceof ContainerParameter) {
            List<?> children = ((ContainerParameter<?, ?>) parent).getChildren();
            for (int i = 0; i < children.size(); ++i) if (children.get(i) == p) return INDEX_PREFIX + i;
        }
        return INDEX_PREFIX + "?";
    }

    public ParameterSpec(List<String> path) {
        if (path.isEmpty()) throw new IllegalArgumentException("empty path");
        this.path = new ArrayList<>(path);
        this.name = path.get(path.size() - 1);
    }

    /**
     * @param root root of the configuration tree (e.g. processing pipeline parameter)
     * @param parameter a numerical parameter of the tree
     */
    public static ParameterSpec of(Parameter root, Parameter parameter) {
        if (!(parameter instanceof NumberParameter) && !(parameter instanceof AbstractChoiceParameter)) throw new IllegalArgumentException("Parameter " + parameter.getName() + " is neither numerical nor a choice");
        List<String> path = new ArrayList<>();
        Parameter p = parameter;
        while (p != null && p != root) {
            path.add(pathElement(p));
            p = (Parameter) p.getParent();
        }
        if (p == null) throw new IllegalArgumentException("Parameter " + parameter.getName() + " is not in the configuration tree");
        Collections.reverse(path);
        ParameterSpec res = new ParameterSpec(path);
        if (res.get(root) != parameter) throw new IllegalArgumentException("Parameter " + parameter.getName() + " cannot be identified by its name in the configuration tree");
        return res;
    }

    /**
     * @return the parameter on the path in {@param root}, or null if not found (e.g. inactive conditional parameter)
     */
    public Parameter get(Parameter root) {
        Parameter cur = root;
        for (String n : path) {
            if (!(cur instanceof ContainerParameter)) return null;
            Parameter next = null;
            List<?> children = ((ContainerParameter<?, ?>) cur).getChildren();
            if (n.startsWith(INDEX_PREFIX)) { // element without name of a list (e.g. a filter of a filter sequence): identified by its index
                try {
                    int idx = Integer.parseInt(n.substring(INDEX_PREFIX.length()));
                    if (idx >= 0 && idx < children.size() && ((Parameter) children.get(idx)).getName() == null) next = (Parameter) children.get(idx);
                } catch (NumberFormatException e) { }
            }
            if (next == null) {
                for (Object c : children) {
                    if (n.equals(((Parameter) c).getName())) {
                        next = (Parameter) c;
                        break;
                    }
                }
            }
            if (next == null) return null;
            cur = next;
        }
        return cur;
    }

    /**
     * @return whether the parameter exists in the current configuration {@param root}
     */
    public boolean isActive(Parameter root) {
        Parameter p = get(root);
        return p instanceof NumberParameter || p instanceof AbstractChoiceParameter;
    }

    public boolean isChoice(Parameter root) {
        return get(root) instanceof AbstractChoiceParameter;
    }

    /**
     * @param choices subset of choices tried for a choice parameter (default: all)
     */
    public ParameterSpec setChoices(String... choices) {
        this.choices = choices == null || choices.length == 0 ? null : Arrays.asList(choices);
        return this;
    }

    /**
     * @return choices tried for a choice parameter
     */
    public List<String> getChoices(Parameter root) {
        AbstractChoiceParameter<?, ?> p = resolveChoice(root);
        List<String> all = Arrays.asList(p.getChoiceList());
        if (choices == null) return all;
        for (String c : choices) if (!all.contains(c)) throw new IllegalArgumentException("Parameter " + name + ": unknown choice " + c);
        return choices;
    }

    public AbstractChoiceParameter<?, ?> resolveChoice(Parameter root) {
        Parameter p = get(root);
        if (!(p instanceof AbstractChoiceParameter)) throw new IllegalArgumentException("Choice parameter " + name + " not found in the configuration");
        return (AbstractChoiceParameter<?, ?>) p;
    }

    /**
     * @return first numerical parameter of the tree named {@param name} (depth-first), or null
     */
    public static NumberParameter<?> find(Parameter root, String name) {
        if (root instanceof NumberParameter && name.equals(root.getName())) return (NumberParameter<?>) root;
        if (root instanceof bacmman.configuration.parameters.ContainerParameter) {
            for (Object c : ((bacmman.configuration.parameters.ContainerParameter<?, ?>) root).getChildren()) {
                NumberParameter<?> r = find((Parameter) c, name);
                if (r != null) return r;
            }
        }
        return null;
    }

    /**
     * Optimization range. If not set, the range is derived from the configured value: [value / 4, value × 4] (logarithmic scale), within the bounds of the parameter
     */
    public ParameterSpec setRange(double min, double max) {
        this.min = min;
        this.max = max;
        return this;
    }

    public ParameterSpec setLogScale(boolean log) {
        this.log = log;
        return this;
    }

    /**
     * @param optimized false: the parameter keeps its configured value (the specification is only kept, e.g. to be displayed)
     */
    /**
     * Derived parameter: instead of being optimized, its value is set to {@param ratio} × the value of the numerical parameter {@param source} before each evaluation. E.g. a propagation threshold kept a bit lower than a seed threshold.
     */
    public ParameterSpec setRelativeTo(ParameterSpec source, double ratio) {
        this.sourcePath = source == null ? null : new ArrayList<>(source.path);
        this.ratio = ratio;
        return this;
    }

    public boolean isDerived() {
        return sourcePath != null;
    }

    /**
     * Sets the value of a derived parameter from its source parameter, if both exist in {@param root}
     */
    public void applyDerived(Parameter root) {
        if (sourcePath == null) return;
        Parameter target = get(root), source = new ParameterSpec(sourcePath).get(root);
        if (target instanceof NumberParameter && source instanceof NumberParameter) ((NumberParameter<?>) target).setValue(ratio * ((NumberParameter<?>) source).getDoubleValue());
    }

    public ParameterSpec setOptimized(boolean optimized) {
        this.optimized = optimized;
        return this;
    }

    public boolean isOptimized() {
        return optimized && sourcePath == null;
    }

    public String getName() {
        return name;
    }

    public List<String> getPath() {
        return path;
    }

    /**
     * @return the parameter in the configuration tree {@param root} (that can be a copy of the tree the specification was created from)
     */
    public NumberParameter<?> resolve(Parameter root) {
        Parameter p = get(root);
        if (!(p instanceof NumberParameter)) throw new IllegalArgumentException("Parameter " + name + " not found in the configuration");
        return (NumberParameter<?>) p;
    }

    /**
     * @return a tunable parameter that sets the value of the parameter of the configuration tree {@param root}
     */
    public TunableParameter tunable(Parameter root) {
        NumberParameter<?> p = resolve(root);
        boolean integer = p.getDecimalPlaceNumber() == 0;
        double v = p.getDoubleValue();
        Double lb = null, ub = null;
        if (p instanceof BoundedNumberParameter) {
            BoundedNumberParameter b = (BoundedNumberParameter) p;
            if (b.getLowerBound() != null) lb = b.getLowerBound().doubleValue();
            if (b.getUpperBound() != null) ub = b.getUpperBound().doubleValue();
        }
        double lo, hi;
        if (min != null && max != null) {
            lo = min;
            hi = max;
        } else {
            if (!(v > 0) && (min == null || max == null)) throw new IllegalArgumentException("Parameter " + name + ": an optimization range must be set (configured value " + v + " is not positive)");
            lo = min != null ? min : v / 4;
            hi = max != null ? max : v * 4;
        }
        if (lb != null) lo = Math.max(lo, lb);
        if (ub != null) hi = Math.min(hi, ub);
        if (integer) {
            lo = Math.ceil(lo);
            hi = Math.floor(hi);
        }
        if (!(hi > lo)) throw new IllegalArgumentException("Parameter " + name + ": empty optimization range [" + lo + "; " + hi + "]");
        boolean logScale = log != null ? log : (min == null && max == null && lo > 0);
        if (logScale && lo <= 0) logScale = false;
        // validity: the parameter and the parameters that contain it within its plugin (e.g. Min ≤ Max of a range of values)
        List<Parameter> chain = new ArrayList<>();
        for (Object cur = p; cur instanceof Parameter && !(cur instanceof PluginParameter) && cur != root; cur = ((Parameter) cur).getParent()) chain.add((Parameter) cur);
        return new TunableParameter(name, lo, hi, logScale, integer, p::getDoubleValue, p::setValue).setValidity(() -> chain.stream().allMatch(Parameter::isValid));
    }

    /** @return paths of the parameters influenced by this one (or of parameters that contain them) */
    public List<List<String>> getInfluenced() {
        return Collections.unmodifiableList(influenced);
    }

    public ParameterSpec addInfluenced(List<String> path) {
        if (!influenced.contains(path)) influenced.add(new ArrayList<>(path));
        return this;
    }

    /** @return whether changing this parameter changes the meaning of {@param other} (declared influence on {@param other} or on a parameter that contains it) */
    public boolean influences(ParameterSpec other) {
        if (other == this) return false;
        for (List<String> ip : influenced) if (other.path.size() >= ip.size() && other.path.subList(0, ip.size()).equals(ip)) return true;
        return false;
    }

    public JSONObject toJSONEntry() {
        JSONObject res = new JSONObject();
        JSONArray p = new JSONArray();
        p.addAll(path);
        res.put("path", p);
        if (choices != null) {
            JSONArray ch = new JSONArray();
            ch.addAll(choices);
            res.put("choices", ch);
        }
        res.put("optimized", optimized);
        if (min != null) res.put("min", min);
        if (max != null) res.put("max", max);
        if (log != null) res.put("log", log);
        if (sourcePath != null) {
            JSONArray sp = new JSONArray();
            sp.addAll(sourcePath);
            res.put("relativeTo", sp);
            res.put("ratio", ratio);
        }
        if (!influenced.isEmpty()) {
            JSONArray inf = new JSONArray();
            for (List<String> ip : influenced) {
                JSONArray a = new JSONArray();
                a.addAll(ip);
                inf.add(a);
            }
            res.put("influences", inf);
        }
        return res;
    }

    public static ParameterSpec fromJSONEntry(JSONObject json) {
        List<String> path = new ArrayList<>();
        for (Object o : (JSONArray) json.get("path")) path.add((String) o);
        ParameterSpec res = new ParameterSpec(path);
        if (json.containsKey("choices")) {
            List<String> ch = new ArrayList<>();
            for (Object o : (JSONArray) json.get("choices")) ch.add((String) o);
            res.choices = ch;
        }
        if (json.containsKey("optimized")) res.optimized = (Boolean) json.get("optimized");
        if (json.containsKey("min")) res.min = ((Number) json.get("min")).doubleValue();
        if (json.containsKey("max")) res.max = ((Number) json.get("max")).doubleValue();
        if (json.containsKey("log")) res.log = (Boolean) json.get("log");
        if (json.containsKey("relativeTo")) {
            List<String> sp = new ArrayList<>();
            for (Object o : (JSONArray) json.get("relativeTo")) sp.add((String) o);
            res.sourcePath = sp;
            res.ratio = ((Number) json.get("ratio")).doubleValue();
        }
        if (json.containsKey("influences")) for (Object o : (JSONArray) json.get("influences")) {
            List<String> ip = new ArrayList<>();
            for (Object e : (JSONArray) o) ip.add((String) e);
            res.influenced.add(ip);
        }
        return res;
    }

    @Override
    public String toString() {
        if (sourcePath != null) return name + " = " + ratio + " × " + sourcePath.get(sourcePath.size() - 1);
        if (choices != null) return name + (optimized ? " " + choices : " (fixed)");
        return name + (optimized ? (min != null || max != null ? " [" + min + "; " + max + "]" : " [auto]") : " (fixed)");
    }
}
