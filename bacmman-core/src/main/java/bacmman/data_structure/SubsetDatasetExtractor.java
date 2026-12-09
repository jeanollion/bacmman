package bacmman.data_structure;

import bacmman.configuration.experiment.ConfigurationMapping;
import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.Position;
import bacmman.configuration.parameters.ContainerParameter;
import bacmman.configuration.parameters.ObjectClassParameterAbstract;
import bacmman.configuration.parameters.Parameter;
import bacmman.data_structure.dao.LocalTIFImageDAO;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.data_structure.dao.ObjectDAO;
import bacmman.image.Image;
import bacmman.utils.IndexMapping;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Extracts curated data of a dataset into a small, self-contained dataset (subset) whose object classes are those of a target configuration, e.g. to use curated data of another experiment for the parameter optimization of the current one (or to freeze curated data, or to run an optimization remotely).
 * <ul>
 *     <li>the subset has the configuration of the target experiment (object classes, channels, processing chains), so that the processing chain of the target runs on it unchanged</li>
 *     <li>object classes of the source are mapped to those of the target ({@link #requiredObjectClasses}: curated class, its parents and segmentation parents, classes referenced by the processing chain): class names and indices may differ between datasets. The hierarchy must match: the parent of a mapped source class is the source class mapped to the target parent class</li>
 *     <li>only the curated tracks are copied: the selected objects, their ancestors and their descendants of mapped classes, with links, in the frames of the selected objects. Regions are copied as stored (contours)</li>
 *     <li>pre-processed images of these frames are copied for the channels of the mapped classes (channel of a target class ← channel of the mapped source class)</li>
 *     <li>the curated selection is recreated in the subset (same name)</li>
 * </ul>
 */
public class SubsetDatasetExtractor {
    static final Logger logger = LoggerFactory.getLogger(SubsetDatasetExtractor.class);

    /**
     * @return object classes of {@param target} needed to run the processing chain of {@param objectClassIdx}, in hierarchical order: the class, its parent, its segmentation parent (if different), the object classes referenced by the parameters of the segmenter / tracker of the pipeline, and the ancestors of these classes (needed to store their objects)
     */
    public static List<Integer> requiredObjectClasses(Experiment target, int objectClassIdx) {
        Set<Integer> res = new HashSet<>();
        Deque<Integer> queue = new ArrayDeque<>();
        queue.add(objectClassIdx);
        queue.add(target.experimentStructure.getSegmentationParentObjectClassIdx(objectClassIdx));
        Set<Integer> referenced = new HashSet<>();
        collectScopeReferencedClasses(target.getStructure(objectClassIdx).getProcessingPipelineParameter(), referenced, false);
        queue.addAll(referenced);
        while (!queue.isEmpty()) { // with ancestors
            int oc = queue.poll();
            if (oc < 0 || !res.add(oc)) continue;
            queue.add(target.experimentStructure.getParentObjectClassIdx(oc));
        }
        int[] order = target.experimentStructure.getStructuresInHierarchicalOrderAsArray();
        return Arrays.stream(order).filter(res::contains).boxed().collect(Collectors.toList());
    }

    /**
     * object classes referenced by parameters of the segmenter / tracker plugins of a processing chain (and their nested plugins), not by pre / post filters
     */
    static void collectScopeReferencedClasses(Parameter p, Set<Integer> res, boolean inScope) {
        if (p instanceof bacmman.configuration.parameters.PluginParameter && ((bacmman.configuration.parameters.PluginParameter<?>) p).isOnePluginSet()) {
            Class<?> c = ((bacmman.configuration.parameters.PluginParameter<?>) p).getSelectedPluginClass();
            if (bacmman.plugins.Segmenter.class.isAssignableFrom(c) || bacmman.plugins.Tracker.class.isAssignableFrom(c)) inScope = true;
        }
        if (inScope && p instanceof ObjectClassParameterAbstract) for (int i : ((ObjectClassParameterAbstract<?>) p).getSelectedIndices()) if (i >= 0) res.add(i);
        if (p instanceof ContainerParameter) for (Object c : ((ContainerParameter<?, ?>) p).getChildren()) collectScopeReferencedClasses((Parameter) c, res, inScope);
    }

    static void collectReferencedClasses(Parameter p, Set<Integer> res) {
        if (p instanceof ObjectClassParameterAbstract) for (int i : ((ObjectClassParameterAbstract<?>) p).getSelectedIndices()) if (i >= 0) res.add(i);
        if (p instanceof ContainerParameter) for (Object c : ((ContainerParameter<?, ?>) p).getChildren()) collectReferencedClasses((Parameter) c, res);
    }

    /**
     * Mapping of the object classes of {@param target} needed by the processing chain of an object class ({@link #requiredObjectClasses(Experiment, int)}) to the object classes of {@param source}: by default the source class of the same name. Each needed class must have a distinct source class, and the hierarchy must be preserved ({@link #validate(Experiment, Experiment, Map)})
     * @param targetClasses keys of the mapping
     */
    public static IndexMapping classMapping(Experiment target, Experiment source, Collection<Integer> targetClasses) {
        return new IndexMapping(ConfigurationMapping.OBJECT_CLASSES, ConfigurationMapping.objectClassNames(target), targetClasses, ConfigurationMapping.objectClassNames(source))
                .matchByName(null).setArrow("←").setAllowNone(false).setInjective(true)
                .setValidator(m -> ConfigurationMapping.hierarchyErrors(target, source, m));
    }

    /**
     * Default mapping: source class of the same name, or null
     */
    public static Map<Integer, Integer> mappingByName(Experiment target, Experiment source, Collection<Integer> targetClasses) {
        return classMapping(target, source, targetClasses).getMapping();
    }

    /**
     * @return errors of a mapping (missing classes, hierarchy that does not match), empty if valid
     */
    public static List<String> validate(Experiment target, Experiment source, Map<Integer, Integer> mapping) {
        IndexMapping c = classMapping(target, source, mapping.keySet());
        mapping.forEach(c::set);
        return c.errors();
    }

    /**
     * @param source dataset of the curated data
     * @param selection curated selection of the source (whole parent tracks, or objects of a class containing the curated objects), or null: all objects of {@param positions}
     * @param positions positions of the source (used when {@param selection} is null; empty: all positions)
     * @param target configuration of the subset (e.g. the current experiment): object classes, channels, processing chains
     * @param mapping target object class → source object class (see {@link #requiredObjectClasses}, {@link #validate})
     * @param subset directory of the subset dataset (must not exist or be empty)
     * @param daoType type of the database of the subset (e.g. "ObjectBox")
     * @return the subset dataset (configuration read-only; the caller closes it)
     */
    public static MasterDAO<?, ?> extract(MasterDAO<?, ?> source, Selection selection, Collection<String> positions, Experiment target, Map<Integer, Integer> mapping, Path subset, String daoType, Consumer<String> log) throws Exception {
        List<String> errors = validate(target, source.getExperiment(), mapping);
        if (!errors.isEmpty()) throw new IllegalArgumentException("Invalid object class mapping: " + String.join("; ", errors));
        if (Files.exists(subset)) {
            try (java.util.stream.Stream<Path> s = Files.list(subset)) {
                if (s.findAny().isPresent()) throw new IOException("Directory is not empty: " + subset);
            }
        }
        Files.createDirectories(subset);
        MasterDAO<?, ?> db = MasterDAOFactory.getDAO(subset, daoType);
        if (db == null) throw new IOException("Could not create dataset in " + subset);
        db.setConfigurationReadOnly(false);
        Experiment xp = target.duplicate();
        xp.clearPositions();
        xp.setPath(subset);
        xp.setOutputDirectory(subset.resolve("Output").toString());
        xp.setOutputImageDirectory(subset.resolve("Output").toString());
        Collection<String> pos = selection != null ? selection.getAllPositions() : (positions == null || positions.isEmpty() ? Arrays.asList(source.getExperiment().getPositionsAsString()) : positions);
        for (String p : pos) xp.createPosition(p);
        db.setExperiment(xp, true);
        Map<Integer, Integer> channels = new HashMap<>(); // target channel → source channel
        mapping.forEach((t, s) -> channels.putIfAbsent(xp.getStructure(t).getChannelImage(), source.getExperiment().getStructure(s).getChannelImage()));
        int[] order = xp.experimentStructure.getStructuresInHierarchicalOrderAsArray();
        List<Integer> targetClasses = Arrays.stream(order).filter(mapping::containsKey).boxed().collect(Collectors.toList());
        Selection subsetSelection = selection == null ? null : new Selection(selection.getName(), targetClassOf(mapping, selection.getObjectClassIdx()), db);
        try {
            db.lockPositions(pos.toArray(new String[0]));
            for (String p : pos) {
                ObjectDAO<?> sdao = source.getDao(p);
                ObjectDAO<?> tdao = db.getDao(p);
                // scope: selected objects, their ancestors and descendants
                List<SegmentedObject> selected = selection == null ? null : selection.getElements(p).stream().collect(Collectors.toList());
                Set<SegmentedObject> ancestors = new HashSet<>();
                Set<Integer> frames = new TreeSet<>();
                if (selected != null) {
                    for (SegmentedObject o : selected) {
                        frames.add(o.getFrame());
                        for (SegmentedObject a = o; a != null; a = a.isRoot() ? null : a.getParent()) ancestors.add(a);
                    }
                }
                List<SegmentedObject> roots = sdao.getRoots().stream().filter(r -> selected == null || frames.contains(r.getFrame())).collect(Collectors.toList());
                if (selected == null) roots.forEach(r -> frames.add(r.getFrame()));
                Set<SegmentedObject> selectedSet = selected == null ? null : new HashSet<>(selected);
                // roots
                Map<SegmentedObject, SegmentedObject> dup = new HashMap<>();
                Map<Object, Object> ids = new HashMap<>();
                for (SegmentedObject r : roots) {
                    SegmentedObject d = r.duplicate(tdao, null, true, false, false, false);
                    dup.put(r, d);
                    ids.put(r.getId(), d.getId());
                }
                dup.forEach((s, d) -> d.setLinks(ids, s));
                tdao.store(dup.values());
                int count = 0;
                for (int t : targetClasses) {
                    int s = mapping.get(t);
                    List<SegmentedObject> objects = SegmentedObjectUtils.getAllChildrenAsStream(roots.stream(), s)
                            .filter(o -> selectedSet == null || inScope(o, selectedSet, ancestors))
                            .collect(Collectors.toList());
                    Map<SegmentedObject, SegmentedObject> cur = new LinkedHashMap<>();
                    ids.clear();
                    for (SegmentedObject o : objects) {
                        SegmentedObject parent = dup.get(o.getParent());
                        if (parent == null) continue; // parent out of scope
                        SegmentedObject d = new SegmentedObject(o.getFrame(), t, o.getIdx(), o.getRegion() == null ? null : o.getRegion().duplicate(), parent); // ID generated for the target class
                        if (o.attributes != null && !o.attributes.isEmpty()) {
                            d.attributes = new HashMap<>(o.attributes.size());
                            SegmentedObjectUtils.deepCopyAttributes(o.attributes, d.attributes);
                        }
                        cur.put(o, d);
                        ids.put(o.getId(), d.getId());
                    }
                    cur.forEach((so, d) -> d.setLinks(ids, so));
                    tdao.store(cur.values());
                    dup.putAll(cur);
                    count += cur.size();
                    if (subsetSelection != null && selection.getObjectClassIdx() == s) subsetSelection.addElements(selected.stream().map(dup::get).filter(Objects::nonNull).collect(Collectors.toList()));
                }
                // images of the copied frames
                Position sp = source.getExperiment().getPosition(p);
                LocalTIFImageDAO images = new LocalTIFImageDAO(p, xp.getOutputImageDirectory(), c -> false);
                int nImages = 0;
                for (int f : frames) {
                    for (Map.Entry<Integer, Integer> c : channels.entrySet()) {
                        Image im = sp.getImageDAO().openPreProcessedImage(c.getValue(), f);
                        if (im == null) throw new IOException("Missing pre-processed image: position " + p + " channel " + c.getValue() + " frame " + f);
                        images.writePreProcessedImage(im, c.getKey(), f);
                        ++nImages;
                    }
                }
                log.accept(String.format("position %s: %d frames, %d objects, %d images", p, frames.size(), count + roots.size(), nImages));
                sdao.clearCache();
                tdao.clearCache();
            }
            if (subsetSelection != null) db.getSelectionDAO().store(subsetSelection);
            db.storeExperiment();
        } finally {
            db.unlockPositions();
            db.unlockConfiguration();
        }
        return db;
    }

    /**
     * @return whether {@param o} is in the curated scope: a selected object, an ancestor of one, or a descendant of one
     */
    static boolean inScope(SegmentedObject o, Set<SegmentedObject> selected, Set<SegmentedObject> ancestors) {
        if (ancestors.contains(o)) return true;
        for (SegmentedObject a = o; a != null; a = a.isRoot() ? null : a.getParent()) if (selected.contains(a)) return true;
        return false;
    }

    static int targetClassOf(Map<Integer, Integer> mapping, int sourceClass) {
        for (Map.Entry<Integer, Integer> e : mapping.entrySet()) if (e.getValue() != null && e.getValue() == sourceClass) return e.getKey();
        throw new IllegalArgumentException("The object class of the selection must be mapped to an object class of the target");
    }
}
