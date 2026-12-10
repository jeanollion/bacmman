package bacmman.configuration.experiment;

import bacmman.configuration.parameters.*;
import bacmman.utils.IndexMapping;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Mapping of the object classes and channels between two configurations (see {@link IndexMapping}).
 * Parameters that select object classes or channels store their indices: when parameters are copied to a configuration whose object classes or channels differ, the indices of the copy are converted with {@link #remap(List, List, IndexMapping, IndexMapping)}.
 * By default, object classes and channels are matched by name, or by index for configurations blocks that have no object class / channel (e.g. a measurement block of the configuration library)
 */
public class ConfigurationMapping {
    static final Logger logger = LoggerFactory.getLogger(ConfigurationMapping.class);
    /**
     * names given to the object classes / channels added to display a configuration block that has none
     */
    public static final String OBJECT_CLASS_PLACEHOLDER = "Object Class #", CHANNEL_PLACEHOLDER = "Channel #";
    public static final String OBJECT_CLASSES = "Object classes", CHANNELS = "Channels";

    public static List<String> objectClassNames(Experiment xp) {
        return Arrays.asList(xp.getStructures().getChildrenString());
    }

    /**
     * @return names of the channels, including duplicated channels (indices of the channel parameters)
     */
    public static List<String> channelNames(Experiment xp) {
        return Arrays.asList(xp.getChannelImagesAsString(true));
    }

    /**
     * Indices of object classes and channels selected by parameters
     */
    public static class UsedIndices {
        public final SortedSet<Integer> objectClasses = new TreeSet<>(), channels = new TreeSet<>();

        public boolean isEmpty() {
            return objectClasses.isEmpty() && channels.isEmpty();
        }
    }

    /**
     * @param parameters parameters located in their configuration (indices of {@link SiblingObjectClassParameter} are converted to object class indices)
     * @return object classes and channels selected by {@param parameters} and the parameters they contain
     */
    public static UsedIndices usedIndices(Collection<? extends Parameter> parameters) {
        return usedIndices(parameters, false);
    }

    /**
     * @param raw whether stored indices are returned (indices of {@link SiblingObjectClassParameter} are not converted: parameters outside of a configuration)
     */
    public static UsedIndices usedIndices(Collection<? extends Parameter> parameters, boolean raw) {
        UsedIndices res = new UsedIndices();
        for (Parameter p : parameters) collect(p, res, raw);
        return res;
    }

    static void collect(Parameter p, UsedIndices res, boolean raw) {
        if (p instanceof ChannelImageParameter) {
            for (int i : ((ChannelImageParameter) p).getSelectedIndices()) if (i >= 0) res.channels.add(i);
        } else if (p instanceof ObjectClassParameterAbstract) {
            for (int i : raw ? ((ObjectClassOrChannelParameter<?>) p).getSelectedIndices() : objectClasses((ObjectClassOrChannelParameter<?>) p)) if (i >= 0) res.objectClasses.add(i);
        } else if (p instanceof ContainerParameter) {
            for (Object c : ((ContainerParameter<?, ?>) p).getChildren()) collect((Parameter) c, res, raw);
        }
    }

    /**
     * @return selected object class indices
     */
    static int[] objectClasses(ObjectClassOrChannelParameter<?> p) {
        if (p instanceof SiblingObjectClassParameter) { // index in the list of siblings
            int idx = p.getSelectedClassIdx();
            return idx < 0 ? new int[0] : new int[]{idx};
        }
        return p.getSelectedIndices();
    }

    /**
     * Mapping of the object classes of {@param source} to the object classes of {@param target}: by name, or by index for object classes without name ({@link #OBJECT_CLASS_PLACEHOLDER})
     * @param rows object classes of {@param source} that need a mapping
     */
    public static IndexMapping objectClasses(Experiment source, Experiment target, Collection<Integer> rows) {
        List<String> keys = withPlaceholders(objectClassNames(source), rows, OBJECT_CLASS_PLACEHOLDER);
        IndexMapping res = new IndexMapping(OBJECT_CLASSES, keys, rows, objectClassNames(target));
        boolean unnamedTarget = unnamedObjectClasses(target);
        res.matchByName(r -> unnamedTarget || (OBJECT_CLASS_PLACEHOLDER + r).equals(keys.get(r)));
        for (int r : rows) {
            int p = r < source.getStructureCount() ? source.experimentStructure.getParentObjectClassIdx(r) : -1;
            if (p >= 0) res.setHint(r, "Parent object class: " + source.getStructure(p).getName());
        }
        return res;
    }

    /**
     * Mapping of the channels of {@param source} to the channels of {@param target}: by name, or by index for channels without name ({@link #CHANNEL_PLACEHOLDER})
     * @param rows channels of {@param source} that need a mapping
     */
    public static IndexMapping channels(Experiment source, Experiment target, Collection<Integer> rows) {
        List<String> keys = withPlaceholders(channelNames(source), rows, CHANNEL_PLACEHOLDER);
        IndexMapping res = new IndexMapping(CHANNELS, keys, rows, channelNames(target));
        boolean unnamedTarget = unnamedChannels(target);
        res.matchByName(r -> unnamedTarget || (CHANNEL_PLACEHOLDER + r).equals(keys.get(r)));
        return res;
    }

    static List<String> withPlaceholders(List<String> names, Collection<Integer> rows, String prefix) {
        int max = Math.max(names.size(), rows.stream().mapToInt(i -> i + 1).max().orElse(0));
        return IntStream.range(0, max).mapToObj(i -> i < names.size() ? names.get(i) : prefix + i).collect(Collectors.toList());
    }

    /**
     * @return whether the object classes of {@param xp} are placeholders (configuration block that has no object class)
     */
    public static boolean unnamedObjectClasses(Experiment xp) {
        return IndexMapping.placeholders(objectClassNames(xp), OBJECT_CLASS_PLACEHOLDER);
    }

    /**
     * @return whether the channels of {@param xp} are placeholders (configuration block that has no channel)
     */
    public static boolean unnamedChannels(Experiment xp) {
        return IndexMapping.placeholders(channelNames(xp), CHANNEL_PLACEHOLDER);
    }

    /**
     * Mappings needed to copy {@param sources} to {@param target}: object classes used by the {@link ObjectClassParameterAbstract} and channels used by the {@link ChannelImageParameter} contained in {@param sources}.
     * By default: same name, or same index for object classes / channels without name (placeholders, in {@param sources} or in {@param target})
     * @param sources parameters located in their configuration (the source)
     * @return mappings of the object classes and channels used by {@param sources} (only those with keys: possibly empty), empty if the configuration of the sources or {@param target} is unknown
     */
    public static CopyMapping forCopy(Collection<? extends Parameter> sources, Experiment target) {
        if (sources.isEmpty() || target == null) return CopyMapping.none();
        Experiment source = ParameterUtils.getExperiment(sources.iterator().next());
        if (source == null || source == target) return CopyMapping.none();
        UsedIndices used = usedIndices(sources);
        List<IndexMapping> res = new ArrayList<>(2);
        if (!used.objectClasses.isEmpty()) res.add(objectClasses(source, target, used.objectClasses));
        if (!used.channels.isEmpty()) res.add(channels(source, target, used.channels));
        return new CopyMapping(res);
    }

    /**
     * Last choices of the user for the mappings of copies between two configurations (keys: object class / channel indices of the copied configuration), to propose them again for the next copies between the same configurations
     */
    public static class MappingMemory {
        final Map<String, Map<Integer, Integer>> choices = new HashMap<>();
        Boolean removeUnmapped;

        /**
         * Sets the remembered choices to {@param mapping}, for the object classes / channels that were chosen before
         */
        public void restore(CopyMapping mapping) {
            for (IndexMapping m : mapping.mappings) {
                Map<Integer, Integer> c = choices.get(m.title);
                if (c == null) continue;
                for (int r : m.getRows()) {
                    if (!c.containsKey(r)) continue;
                    Integer v = c.get(r);
                    if (v == null || v < m.getCandidates().size()) m.set(r, v);
                }
            }
            if (removeUnmapped != null) mapping.setRemoveUnmapped(removeUnmapped);
        }

        /**
         * Remembers the choices of {@param mapping}
         */
        public void store(CopyMapping mapping) {
            for (IndexMapping m : mapping.mappings) choices.computeIfAbsent(m.title, t -> new HashMap<>()).putAll(m.getMapping());
            removeUnmapped = mapping.removeUnmapped;
        }

        public boolean isEmpty() {
            return choices.isEmpty() && removeUnmapped == null;
        }

        /**
         * Remembers that {@param source} corresponds to {@param target} (null: no equivalent)
         * @param title {@link #OBJECT_CLASSES} or {@link #CHANNELS}
         */
        public void setChoice(String title, int source, Integer target) {
            choices.computeIfAbsent(title, t -> new HashMap<>()).put(source, target);
        }

        /**
         * Forgets the choice for {@param source}
         */
        public void removeChoice(String title, int source) {
            Map<Integer, Integer> c = choices.get(title);
            if (c != null) c.remove(source);
        }

        /**
         * Forgets the choices whose target is {@param target}
         */
        public void removeTarget(String title, int target) {
            Map<Integer, Integer> c = choices.get(title);
            if (c != null) c.values().removeIf(v -> v != null && v == target);
        }

        /**
         * @param title {@link #OBJECT_CLASSES} or {@link #CHANNELS}
         * @return remembered choices: index in the copied configuration → index in the destination (null: not mapped)
         */
        public Map<Integer, Integer> getChoices(String title) {
            Map<Integer, Integer> c = choices.get(title);
            return c == null ? Collections.emptyMap() : Collections.unmodifiableMap(c);
        }
    }

    /**
     * Mapping of the object classes and channels of copied parameters (see {@link #forCopy(Collection, Experiment)}), applied to the copies with {@link #apply(List, List)}
     */
    public static class CopyMapping {
        public final List<IndexMapping> mappings;
        boolean removeUnmapped;

        public CopyMapping(List<IndexMapping> mappings) {
            this.mappings = mappings;
        }

        public static CopyMapping none() {
            return new CopyMapping(Collections.emptyList());
        }

        /**
         * @return whether no object class or channel needs a mapping (indices are kept)
         */
        public boolean isEmpty() {
            return mappings.isEmpty();
        }

        public IndexMapping objectClasses() {
            return get(mappings, OBJECT_CLASSES);
        }

        public IndexMapping channels() {
            return get(mappings, CHANNELS);
        }

        /**
         * @param removeUnmapped measurement blocks: whether the measurements that select an object class or a channel without mapping are removed from the copy (otherwise they are kept, without selection)
         */
        public CopyMapping setRemoveUnmapped(boolean removeUnmapped) {
            this.removeUnmapped = removeUnmapped;
            return this;
        }

        public boolean isRemoveUnmapped() {
            return removeUnmapped;
        }

        /**
         * Converts the object class and channel indices of {@param copies} (see {@link #remap(List, List, IndexMapping, IndexMapping)}), then, if {@link #isRemoveUnmapped()}, removes from the copied measurement blocks the measurements that select an object class or a channel without mapping
         * @return names of the removed measurements
         */
        public List<String> apply(List<? extends Parameter> sources, List<? extends Parameter> copies) {
            if (isEmpty()) return Collections.emptyList();
            remap(sources, copies, objectClasses(), channels());
            if (!removeUnmapped) return Collections.emptyList();
            List<String> removed = new ArrayList<>();
            for (int i = 0; i < sources.size(); ++i) {
                if (!(sources.get(i) instanceof MeasurementList) || !(copies.get(i) instanceof MeasurementList)) continue;
                MeasurementList s = (MeasurementList) sources.get(i), c = (MeasurementList) copies.get(i);
                for (int m = Math.min(s.getChildCount(), c.getChildCount()) - 1; m >= 0; --m) {
                    if (unmapped(Collections.singletonList(s.getChildAt(m)))) {
                        removed.add(0, c.getChildAt(m).toString());
                        c.remove(m);
                    }
                }
            }
            return removed;
        }

        /**
         * @return whether {@param parameters} select an object class or a channel without mapping
         */
        public boolean unmapped(Collection<? extends Parameter> parameters) {
            UsedIndices used = usedIndices(parameters);
            IndexMapping oc = objectClasses(), ch = channels();
            return (oc != null && used.objectClasses.stream().anyMatch(i -> oc.map(i) < 0)) || (ch != null && used.channels.stream().anyMatch(i -> ch.map(i) < 0));
        }

        @Override
        public String toString() {
            return mappings.toString();
        }
    }

    /**
     * @return whether {@param mappings} change nothing (each object class or channel is mapped to the one of same index and name)
     */
    public static boolean isIdentity(Collection<IndexMapping> mappings) {
        return mappings.stream().allMatch(IndexMapping::isIdentity);
    }

    /**
     * @return whether the keys of {@param mappings} that have a real name (not a placeholder) all are mapped to a candidate of the same name: the default mapping can be applied without review.
     * Keys without names, or with a target without names, keep their index (legacy behavior)
     */
    public static boolean matchedByName(Collection<IndexMapping> mappings) {
        for (IndexMapping c : mappings) {
            String prefix = OBJECT_CLASSES.equals(c.title) ? OBJECT_CLASS_PLACEHOLDER : CHANNEL_PLACEHOLDER;
            if (IndexMapping.placeholders(c.getCandidates(), prefix)) continue;
            for (int r : c.getRows()) {
                String k = c.getKeys().get(r);
                if ((prefix + r).equals(k)) continue;
                Integer m = c.get(r);
                if (m == null || !k.equals(c.getCandidates().get(m))) return false;
            }
        }
        return true;
    }

    /**
     * @return description of a copied configuration block or item, for messages
     */
    public static String describe(Parameter p) {
        if (p instanceof MeasurementList) return "measurement block";
        if (p instanceof PreProcessingChain) return "pre-processing block";
        if (p instanceof ProcessingChain) return "processing block";
        if (p instanceof Experiment) return "configuration";
        return "\"" + p.getName() + "\"";
    }

    public static IndexMapping get(Collection<IndexMapping> mappings, String title) {
        return mappings.stream().filter(c -> title.equals(c.title)).findFirst().orElse(null);
    }

    /**
     * Converts the object class and channel indices of {@param dests}, copies of {@param sources} (same structure), with the mappings of the object classes and channels of the sources to those of the copies.
     * Indices without mapping are removed (no selection)
     * @param sources parameters located in their configuration (indices of {@link SiblingObjectClassParameter} are converted in the source configuration)
     * @param dests copies of {@param sources}, located in their configuration
     * @param objectClasses source object class → object class of the copy, null: indices are kept
     * @param channels source channel → channel of the copy, null: indices are kept
     */
    public static void remap(List<? extends Parameter> sources, List<? extends Parameter> dests, IndexMapping objectClasses, IndexMapping channels) {
        if (objectClasses == null && channels == null) return;
        if (sources.size() != dests.size()) throw new IllegalArgumentException("sources and copies differ");
        List<Parameter[]> pairs = new ArrayList<>();
        for (int i = 0; i < sources.size(); ++i) pairs(sources.get(i), dests.get(i), pairs);
        // new values are computed before any modification: modifications may change other parameters (listeners)
        List<Runnable> first = new ArrayList<>(), last = new ArrayList<>();
        for (Parameter[] pair : pairs) {
            ObjectClassOrChannelParameter<?> s = (ObjectClassOrChannelParameter<?>) pair[0], d = (ObjectClassOrChannelParameter<?>) pair[1];
            boolean channel = s instanceof ChannelImageParameter;
            IndexMapping c = channel ? channels : objectClasses;
            if (c == null) continue;
            int[] indices = channel ? s.getSelectedIndices() : objectClasses(s);
            int[] mapped = Arrays.stream(indices).filter(i -> i >= 0).map(c::map).filter(i -> i >= 0).distinct().toArray();
            if (d instanceof SiblingObjectClassParameter) last.add(() -> d.setSelectedClassIdx(mapped.length == 0 ? -1 : mapped[0])); // after the other parameters, that may set its parent object class
            else if (!d.isMultipleSelection()) first.add(() -> d.setSelectedIndex(mapped.length == 0 ? -1 : mapped[0]));
            else first.add(() -> d.setSelectedIndices(mapped));
        }
        // listeners may modify other parameters when a selection changes (e.g. a measurement name set to the name of the selected object class): the copy keeps the values of the source
        Map<Parameter, Object> others = new IdentityHashMap<>();
        for (Parameter d : dests) otherParameters(d, others);
        first.forEach(Runnable::run);
        last.forEach(Runnable::run);
        others.forEach((p, json) -> {
            if (!Objects.equals(json, p.toJSONEntry())) {
                try {
                    p.initFromJSONEntry(json);
                } catch (RuntimeException e) {
                    logger.warn("Could not restore {} after the mapping of object classes / channels", p, e);
                }
            }
        });
    }

    /**
     * @param res parameters contained in {@param p} that do not select object classes or channels → their JSON value
     */
    static void otherParameters(Parameter p, Map<Parameter, Object> res) {
        if (p instanceof ObjectClassOrChannelParameter) return;
        if (p instanceof ContainerParameter) {
            for (Object c : ((ContainerParameter<?, ?>) p).getChildren()) otherParameters((Parameter) c, res);
        } else res.put(p, p.toJSONEntry());
    }

    static void pairs(Parameter s, Parameter d, List<Parameter[]> res) {
        if (s == null || d == null || !s.getClass().equals(d.getClass())) return;
        if (s instanceof ObjectClassOrChannelParameter) res.add(new Parameter[]{s, d});
        else if (s instanceof ContainerParameter) {
            List<?> sc = ((ContainerParameter<?, ?>) s).getChildren(), dc = ((ContainerParameter<?, ?>) d).getChildren();
            if (sc.size() != dc.size()) logger.warn("Mapping of object classes and channels: {} and its copy differ", s);
            for (int i = 0; i < Math.min(sc.size(), dc.size()); ++i) pairs((Parameter) sc.get(i), (Parameter) dc.get(i), res);
        }
    }

    /**
     * Validator of a mapping of object classes that preserves the hierarchy: the parent of an object class is mapped to the parent of the class it is mapped to
     * @param target configuration of the keys
     * @param source configuration of the candidates
     * @return errors of a mapping target object class → source object class, empty if valid
     */
    public static List<String> hierarchyErrors(Experiment target, Experiment source, Map<Integer, Integer> mapping) {
        List<String> errors = new ArrayList<>();
        mapping.forEach((t, s) -> {
            if (s == null || s < 0) return;
            int tp = target.experimentStructure.getParentObjectClassIdx(t), sp = source.experimentStructure.getParentObjectClassIdx(s);
            Integer expected = tp < 0 ? Integer.valueOf(-1) : mapping.get(tp);
            if (expected == null || expected != sp) errors.add(target.getStructure(t).getName() + " ← " + source.getStructure(s).getName() + ": its parent (" + (sp < 0 ? "root" : source.getStructure(sp).getName()) + ") must be the class that is mapped to " + (tp < 0 ? "root" : target.getStructure(tp).getName()));
        });
        return errors;
    }
}
