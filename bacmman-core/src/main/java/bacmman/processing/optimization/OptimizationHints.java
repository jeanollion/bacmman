package bacmman.processing.optimization;

import bacmman.configuration.parameters.*;
import bacmman.plugins.*;

import java.util.*;

/**
 * Collects the optimization hints of the plugins of a configuration tree (e.g. a processing pipeline, see {@link Optimizable}) and converts them to {@link ParameterSpec}s of this tree.
 * <p>Default range of a numerical parameter, in order: range of the hint, bounds of the parameter ({@link BoundedNumberParameter} with both bounds, linear scale), otherwise no range: the range must be set by the user, or the automatic range of {@link ParameterSpec#tunable} ([value / 4, value × 4]) is used.</p>
 * <p>A plugin can give hints on parameters of its nested plugins ({@link OptimizationHint#ofNested}): they override the hints of the nested plugins (enclosing plugins are visited first).</p>
 * <p>Default stage: stage of the hint, otherwise the stage of the closest enclosing plugin: segmentation for segmenters, pre-filters and post-filters, tracking for trackers.</p>
 */
public class OptimizationHints {

    /**
     * A hinted parameter of the tree
     */
    public static class Entry {
        public final ParameterSpec spec;
        public final OptimizationHint hint;
        public final OptimizationHint.STAGE stage;
        /** name of the plugin that gave the hint and path of its {@link PluginParameter} in the tree */
        public final String pluginName;
        public final List<String> pluginPath;

        Entry(ParameterSpec spec, OptimizationHint hint, OptimizationHint.STAGE stage, String pluginName, List<String> pluginPath) {
            this.spec = spec;
            this.hint = hint;
            this.stage = stage;
            this.pluginName = pluginName;
            this.pluginPath = pluginPath;
        }

        @Override
        public String toString() {
            return String.join("/", spec.getPath()) + " (" + pluginName + ", " + stage + "): " + spec;
        }
    }

    /**
     * @param root root of the tree (e.g. the processing pipeline parameter of an object class)
     * @return hints of all plugins of the tree that implement {@link Optimizable}, in tree order. Hints whose parameter cannot be located in the tree are ignored
     */
    public static List<Entry> collect(Parameter root) {
        List<Entry> res = new ArrayList<>();
        collect(root, root, new ArrayList<>(), res);
        return res;
    }

    static void collect(Parameter root, Parameter p, List<String> path, List<Entry> res) {
        if (p instanceof PluginParameter && ((PluginParameter<?>) p).isOnePluginSet()) {
            PluginParameter<?> pp = (PluginParameter<?>) p;
            if (Optimizable.class.isAssignableFrom(pp.getSelectedPluginClass())) {
                Plugin instance = pp.instantiatePlugin();
                if (instance instanceof Optimizable) {
                    List<OptimizationHint> hints = ((Optimizable) instance).getOptimizationHints();
                    if (hints != null) {
                        OptimizationHint.STAGE pluginStage = stage(root, pp);
                        for (OptimizationHint h : hints) {
                            if (h == null) continue;
                            ParameterSpec spec = toSpec(root, instance, path, h);
                            if (spec == null) continue;
                            if (!isEmphasized(root, spec.get(root)) || inFilter(root, spec.get(root))) spec.setOptimized(false); // selected by default: emphasized parameters only, not those of filters (shown with the main parameters, selected by the user)
                            if (res.stream().anyMatch(e -> e.spec.getPath().equals(spec.getPath()))) continue; // hint of an enclosing plugin overrides the hint of a nested plugin
                            res.add(new Entry(spec, h, h.stage == OptimizationHint.STAGE.ANY ? pluginStage : h.stage, pp.getPluginName(), new ArrayList<>(path)));
                        }
                    }
                }
            }
        }
        if (p instanceof ContainerParameter) {
            List<?> children = ((ContainerParameter<?, ?>) p).getChildren();
            for (int i = 0; i < children.size(); ++i) {
                Parameter cp = (Parameter) children.get(i);
                path.add(cp.getName() != null ? cp.getName() : ParameterSpec.INDEX_PREFIX + i);
                collect(root, cp, path, res);
                path.remove(path.size() - 1);
            }
        }
    }

    /**
     * @return relative path (names) of {@param target} among the parameters of {@param instance}, or null
     */
    static List<String> relativePath(Plugin instance, Parameter target) {
        Parameter[] params = instance.getParameters();
        if (params == null) return null;
        for (Parameter p : params) {
            List<String> path = new ArrayList<>();
            if (find(p, p.getName(), target, path)) return path;
        }
        return null;
    }

    static boolean find(Parameter p, String element, Parameter target, List<String> path) {
        path.add(element);
        if (p == target) return true;
        if (p instanceof ContainerParameter) {
            List<?> children = ((ContainerParameter<?, ?>) p).getChildren();
            for (int i = 0; i < children.size(); ++i) {
                Parameter c = (Parameter) children.get(i);
                if (find(c, c.getName() != null ? c.getName() : ParameterSpec.INDEX_PREFIX + i, target, path)) return true;
            }
        }
        path.remove(path.size() - 1);
        return false;
    }

    /**
     * Main parameter: {@param p} and the parameters that contain it within its segmenter / tracker / filter are emphasized (e.g. the value of a constant threshold is a main parameter if the threshold is emphasized in the segmenter)
     * @return whether {@param p} is a main parameter
     */
    public static boolean isEmphasized(Parameter root, Parameter p) {
        if (p == null) return false;
        for (Parameter cur = p; cur != null && cur != root; cur = cur.getParent() instanceof Parameter ? (Parameter) cur.getParent() : null) {
            if (cur != p && cur instanceof PluginParameter && ((PluginParameter<?>) cur).isOnePluginSet()) { // parameters of the main plugins: segmenter, tracker, processing pipeline
                Class<?> c = ((PluginParameter<?>) cur).getSelectedPluginClass();
                if (bacmman.plugins.Segmenter.class.isAssignableFrom(c) || bacmman.plugins.Tracker.class.isAssignableFrom(c) || bacmman.plugins.ProcessingPipeline.class.isAssignableFrom(c) || isFilter(c)) return true;
            }
            if (!cur.isEmphasized()) return false;
        }
        return true;
    }

    static boolean isFilter(Class<?> c) {
        return PreFilter.class.isAssignableFrom(c) || TrackPreFilter.class.isAssignableFrom(c) || PostFilter.class.isAssignableFrom(c) || TrackPostFilter.class.isAssignableFrom(c);
    }

    /** @return whether {@param p} is a parameter of a pre / post filter or track pre / post filter (or of a plugin within it) */
    static boolean inFilter(Parameter root, Parameter p) {
        for (Object cur = p; cur != null && cur != root; cur = ((Parameter) cur).getParent()) {
            if (cur != p && cur instanceof PluginParameter && ((PluginParameter<?>) cur).isOnePluginSet() && isFilter(((PluginParameter<?>) cur).getSelectedPluginClass())) return true;
        }
        return false;
    }

    static ParameterSpec toSpec(Parameter root, Plugin instance, List<String> pluginPath, OptimizationHint h) {
        List<String> rel = relativePath(instance, h.parameter);
        if (rel == null) return null;
        List<String> path = new ArrayList<>(pluginPath);
        path.addAll(rel);
        ParameterSpec spec = new ParameterSpec(path);
        Parameter target = spec.get(root);
        if (target == null || !target.getClass().equals(h.parameter.getClass())) return null;
        if (h.choices != null) spec.setChoices(h.choices.toArray(new String[0]));
        if (target instanceof NumberParameter) {
            if (h.min != null && h.max != null) spec.setRange(h.min, h.max);
            else {
                double[] b = bounds(target);
                if (b != null) {
                    spec.setRange(b[0], b[1]);
                    if (h.log == null) spec.setLogScale(false);
                }
            }
            if (h.log != null) spec.setLogScale(h.log);
        }
        if (h.relativeTo != null) {
            List<String> srcRel = relativePath(instance, h.relativeTo);
            if (srcRel != null) {
                List<String> srcPath = new ArrayList<>(pluginPath);
                srcPath.addAll(srcRel);
                spec.setRelativeTo(new ParameterSpec(srcPath), h.ratio);
            }
        }
        if (!h.selectedByDefault) spec.setOptimized(false);
        for (Parameter t : h.influenced) {
            List<String> tRel = relativePath(instance, t);
            if (tRel == null) continue;
            List<String> tPath = new ArrayList<>(pluginPath);
            tPath.addAll(tRel);
            spec.addInfluenced(tPath);
        }
        return spec;
    }

    /**
     * @return finite lower and upper bounds of a bounded numerical parameter, or null
     */
    public static double[] bounds(Parameter p) {
        if (!(p instanceof BoundedNumberParameter)) return null;
        BoundedNumberParameter b = (BoundedNumberParameter) p;
        if (b.getLowerBound() == null || b.getUpperBound() == null) return null;
        double lo = b.getLowerBound().doubleValue(), hi = b.getUpperBound().doubleValue();
        if (!Double.isFinite(lo) || !Double.isFinite(hi) || !(hi > lo)) return null;
        return new double[]{lo, hi};
    }

    /**
     * @return stage of parameter {@param p}: given by the closest enclosing plugin (including itself if it is a plugin parameter) that is a segmenter, pre / post filter (segmentation) or a tracker (tracking)
     */
    static OptimizationHint.STAGE stage(Parameter root, Parameter p) {
        for (Object cur = p; cur != null; cur = cur == root ? null : ((Parameter) cur).getParent()) { // anything within a track post-filter (e.g. a post-filter applied as track post-filter) runs after tracking
            if (cur instanceof PluginParameter && ((PluginParameter<?>) cur).isOnePluginSet() && TrackPostFilter.class.isAssignableFrom(((PluginParameter<?>) cur).getSelectedPluginClass())) return OptimizationHint.STAGE.TRACKING;
        }
        Object cur = p;
        while (cur != null) {
            if (cur instanceof PluginParameter && ((PluginParameter<?>) cur).isOnePluginSet()) {
                Class<?> c = ((PluginParameter<?>) cur).getSelectedPluginClass();
                if (Segmenter.class.isAssignableFrom(c) || PreFilter.class.isAssignableFrom(c) || TrackPreFilter.class.isAssignableFrom(c) || PostFilter.class.isAssignableFrom(c)) return OptimizationHint.STAGE.SEGMENTATION;
                if (Tracker.class.isAssignableFrom(c) || TrackPostFilter.class.isAssignableFrom(c)) return OptimizationHint.STAGE.TRACKING;
            }
            if (cur == root) break;
            cur = ((Parameter) cur).getParent();
        }
        return OptimizationHint.STAGE.SEGMENTATION;
    }
}
