package bacmman.data_structure;

import bacmman.data_structure.dao.MasterDAO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

/**
 * Keeps <em>tracked</em> selections ({@link Selection#isTracked()}) consistent with object edition, and notifies listeners of their modifications.
 * <ul>
 *     <li>Selections store objects as index paths, that change when objects are relabeled (e.g. after a deletion). For tracked selections, index paths are updated when children are relabeled (see {@link SegmentedObject#relabelChildren(int, Collection)})</li>
 *     <li>Deleted objects are removed from tracked selections (normally objects are not removed from selections when they are deleted)</li>
 *     <li>Listeners are notified when objects are added to (or re-added: object was already in the selection) or removed from a tracked selection, and when objects of a tracked selection are stored (MODIFIED: e.g. after edition)</li>
 *     <li>When an object of a tracked selection is split, the new objects are added to the selection</li>
 * </ul>
 * Selection DAOs may create several instances of the same selection (e.g. each time the selection list is reloaded) that can be referenced by the user interface: modifications are applied to all live instances, so that they remain consistent. The most recently modified instance is stored.
 * Hooks called by object edition methods / DAOs never throw: errors are logged.
 * Used e.g. by human-in-the-loop training, where selections define annotations.
 */
public class SelectionTracker {
    private static final Logger logger = LoggerFactory.getLogger(SelectionTracker.class);
    public enum CHANGE {ADDED, READDED, REMOVED, MODIFIED}

    public interface Listener {
        /**
         * @param selection modified selection
         * @param change type of modification
         * @param position position of the objects
         * @param objects concerned objects (for REMOVED: objects can be deleted objects)
         */
        void selectionChanged(Selection selection, CHANGE change, String position, List<SegmentedObject> objects);
    }

    private static final Map<String, Selection> TRACKED = new ConcurrentHashMap<>(); // name -> one instance (last registered)
    private static final Map<String, List<java.lang.ref.WeakReference<Selection>>> INSTANCES = new HashMap<>(); // name -> all registered instances
    private static final List<Listener> LISTENERS = new CopyOnWriteArrayList<>();

    /**
     * Notified of all objects stored or deleted through object DAOs / edition methods, whether they belong to a tracked selection or not (e.g. to locate where the user is editing). Called in the thread that stores the objects.
     */
    public interface StoreListener {
        void objectsChanged(Collection<SegmentedObject> objects, boolean deleted);
    }
    private static final List<StoreListener> STORE_LISTENERS = new CopyOnWriteArrayList<>();

    public static void addStoreListener(StoreListener l) {
        STORE_LISTENERS.add(l);
    }

    public static void removeStoreListener(StoreListener l) {
        STORE_LISTENERS.remove(l);
    }

    private static void notifyStore(Collection<SegmentedObject> objects, boolean deleted) {
        if (objects == null || objects.isEmpty()) return;
        for (StoreListener l : STORE_LISTENERS) {
            try {
                l.objectsChanged(objects, deleted);
            } catch (Exception e) {
                logger.error("Error in store listener", e);
            }
        }
    }

    public static void addListener(Listener l) {
        LISTENERS.add(l);
    }

    public static void removeListener(Listener l) {
        LISTENERS.remove(l);
    }

    static void register(Selection s) {
        if (s.getName() == null) return;
        synchronized (INSTANCES) {
            List<java.lang.ref.WeakReference<Selection>> refs = INSTANCES.computeIfAbsent(s.getName(), n -> new ArrayList<>());
            refs.removeIf(r -> r.get() == null || r.get() == s);
            if (s.isTracked()) refs.add(new java.lang.ref.WeakReference<>(s));
            if (refs.isEmpty()) INSTANCES.remove(s.getName());
        }
        if (s.isTracked()) TRACKED.put(s.getName(), s);
        else TRACKED.remove(s.getName(), s);
    }

    public static void unregisterAll(MasterDAO mDAO) {
        TRACKED.values().removeIf(s -> s.getMasterDAO() == null || s.getMasterDAO() == mDAO);
        synchronized (INSTANCES) {
            INSTANCES.values().forEach(refs -> refs.removeIf(r -> r.get() == null || r.get().getMasterDAO() == null || r.get().getMasterDAO() == mDAO));
            INSTANCES.values().removeIf(List::isEmpty);
        }
    }

    /**
     * @param s instance of a tracked selection
     * @return the most recently modified live instance of this selection (e.g. the instance modified by the user interface, that may differ from the instance cached by the selection DAO)
     */
    public static Selection getMostRecentInstance(Selection s) {
        if (s == null || !s.isTracked()) return s;
        return getInstances(s).get(0);
    }

    /**
     * @return all live tracked instances of the selection named as {@code s} and that belong to the same dataset, most recently modified first
     */
    static List<Selection> getInstances(Selection s) {
        List<Selection> res = new ArrayList<>();
        synchronized (INSTANCES) {
            List<java.lang.ref.WeakReference<Selection>> refs = INSTANCES.get(s.getName());
            if (refs != null) {
                refs.removeIf(r -> r.get() == null);
                for (java.lang.ref.WeakReference<Selection> r : refs) {
                    Selection i = r.get();
                    if (i != null && i.isTracked() && (i.getMasterDAO() == null || s.getMasterDAO() == null || i.getMasterDAO() == s.getMasterDAO())) res.add(i);
                }
            }
        }
        if (!res.contains(s)) res.add(s);
        res.sort(Comparator.comparingLong((Selection i) -> i.stamp).reversed());
        return res;
    }

    public static Collection<Selection> getTrackedSelections() {
        return Collections.unmodifiableCollection(TRACKED.values());
    }

    static boolean isTracking(int objectClassIdx) {
        if (TRACKED.isEmpty()) return false;
        for (Selection s : TRACKED.values()) if (s.getObjectClassIdx() == objectClassIdx) return true;
        return false;
    }

    private static List<Selection> getTracked(SegmentedObject o) {
        if (TRACKED.isEmpty()) return Collections.emptyList();
        MasterDAO mDAO = o.getDAO() == null ? null : o.getDAO().getMasterDAO();
        return TRACKED.values().stream()
                .filter(s -> s.getObjectClassIdx() == o.getStructureIdx())
                .filter(s -> mDAO == null || s.getMasterDAO() == null || s.getMasterDAO() == mDAO)
                .collect(Collectors.toList());
    }

    static void fire(Selection s, CHANGE change, String position, List<SegmentedObject> objects) {
        if (objects == null || objects.isEmpty() || LISTENERS.isEmpty()) return;
        List<SegmentedObject> objs = Collections.unmodifiableList(new ArrayList<>(objects));
        for (Listener l : LISTENERS) {
            try {
                l.selectionChanged(s, change, position, objs);
            } catch (Exception e) {
                logger.error("Error in selection listener", e);
            }
        }
    }

    /**
     * Removes objects from tracked selections. Must be called before objects are relabeled (index path of deleted objects may then be re-assigned to remaining objects).
     * @param deletedObjects
     */
    public static void objectsDeleted(Collection<SegmentedObject> deletedObjects) {
        if (!STORE_LISTENERS.isEmpty()) notifyStore(deletedObjects, true);
        if (TRACKED.isEmpty() || deletedObjects == null || deletedObjects.isEmpty()) return;
        try {
            Map<Selection, List<SegmentedObject>> candidates = new HashMap<>();
            for (SegmentedObject o : deletedObjects) {
                for (Selection s : getTracked(o)) candidates.computeIfAbsent(s, ss -> new ArrayList<>()).add(o);
            }
            candidates.forEach((s, objects) -> {
                List<Selection> instances = getInstances(s);
                Map<String, List<SegmentedObject>> byPos = SegmentedObjectUtils.splitByPosition(objects);
                boolean modified = false;
                for (Map.Entry<String, List<SegmentedObject>> e : byPos.entrySet()) {
                    Set<SegmentedObject> removed = new LinkedHashSet<>();
                    for (Selection i : instances) removed.addAll(i.removeElementsQuietly(e.getKey(), e.getValue()));
                    if (!removed.isEmpty()) {
                        modified = true;
                        fire(instances.get(0), CHANGE.REMOVED, e.getKey(), new ArrayList<>(removed));
                    }
                }
                if (modified) store(getInstances(s).get(0));
            });
        } catch (Exception e) {
            logger.error("Error while removing deleted objects from tracked selections", e);
        }
    }

    /**
     * Notifies listeners that objects of tracked selections have been stored (i.e. possibly modified). Only performed if listeners are registered.
     * Called by object DAOs.
     * @param storedObjects
     */
    public static void objectsStored(Collection<SegmentedObject> storedObjects) {
        if (!STORE_LISTENERS.isEmpty()) notifyStore(storedObjects, false);
        if (TRACKED.isEmpty() || LISTENERS.isEmpty() || storedObjects == null || storedObjects.isEmpty()) return;
        try {
            objectsStoredImpl(storedObjects);
        } catch (Exception e) {
            logger.error("Error while notifying modification of objects of tracked selections", e);
        }
    }

    private static void objectsStoredImpl(Collection<SegmentedObject> storedObjects) {
        Map<Selection, Map<String, Set<String>>> elementCache = new HashMap<>();
        Map<Selection, Map<String, List<SegmentedObject>>> modified = new HashMap<>();
        for (SegmentedObject o : storedObjects) {
            if (o == null || o.isRoot() || !isTracking(o.getStructureIdx())) continue;
            String position = o.getPositionName();
            for (Selection s : getTracked(o)) {
                Set<String> elements = elementCache.computeIfAbsent(s, ss -> new HashMap<>()).computeIfAbsent(position, pos -> { // union over all instances: objects may have been added through another instance
                    Set<String> res = new HashSet<>();
                    for (Selection i : getInstances(s)) res.addAll(i.getElementStrings(pos));
                    return res;
                });
                if (elements.contains(Selection.indicesString(o))) modified.computeIfAbsent(s, ss -> new HashMap<>()).computeIfAbsent(position, p -> new ArrayList<>()).add(o);
            }
        }
        modified.forEach((s, byPos) -> byPos.forEach((pos, objects) -> fire(s, CHANGE.MODIFIED, pos, objects)));
    }

    public static void objectsStored(SegmentedObject storedObject) {
        if (storedObject == null) return;
        if (!STORE_LISTENERS.isEmpty()) notifyStore(Collections.singletonList(storedObject), false);
        if (TRACKED.isEmpty() || LISTENERS.isEmpty()) return;
        try {
            objectsStoredImpl(Collections.singletonList(storedObject));
        } catch (Exception e) {
            logger.error("Error while notifying modification of objects of tracked selections", e);
        }
    }

    /**
     * When an object of a tracked selection is split, new objects are added to the selection
     * @param original split object (modified)
     * @param newObjects objects resulting from the split, excluding {@code original}
     */
    static void objectsSplit(SegmentedObject original, List<SegmentedObject> newObjects) {
        if (TRACKED.isEmpty() || newObjects.isEmpty()) return;
        try {
            String position = original.getPositionName();
            String idx = Selection.indicesString(original);
            for (Selection s : getTracked(original)) {
                List<Selection> instances = getInstances(s);
                if (instances.stream().noneMatch(i -> i.getElementStrings(position).contains(idx))) continue;
                Set<SegmentedObject> added = new LinkedHashSet<>();
                for (Selection i : instances) added.addAll(i.addElementsQuietly(position, newObjects));
                fire(instances.get(0), CHANGE.ADDED, position, new ArrayList<>(added));
                fire(instances.get(0), CHANGE.MODIFIED, position, Collections.singletonList(original));
                store(getInstances(s).get(0));
            }
        } catch (Exception e) {
            logger.error("Error while adding split objects to tracked selections", e);
        }
    }

    /**
     * Updates index paths of tracked selections after children of {@code parent} were relabeled
     * @param parent
     * @param objectClassIdx
     * @param oldIndices relabeled objects mapped to their index path before relabel
     */
    static void relabeled(SegmentedObject parent, int objectClassIdx, Map<SegmentedObject, String> oldIndices) {
        if (oldIndices.isEmpty()) return;
        try {
            SegmentedObject ref = oldIndices.keySet().iterator().next();
            String position = parent.getPositionName();
            for (Selection s : getTracked(ref)) {
                boolean modified = false;
                for (Selection i : getInstances(s)) {
                    Set<String> current = i.getElementStrings(position);
                    if (current.isEmpty()) continue;
                    List<String> toRemove = new ArrayList<>();
                    List<String> toAdd = new ArrayList<>();
                    for (Map.Entry<SegmentedObject, String> e : oldIndices.entrySet()) {
                        if (current.contains(e.getValue())) {
                            toRemove.add(e.getValue());
                            toAdd.add(Selection.indicesString(e.getKey()));
                        }
                    }
                    if (toRemove.isEmpty()) continue;
                    // remove all then add all: handles permutations of indices
                    i.remapElementStrings(position, toRemove, toAdd);
                    modified = true;
                }
                if (modified) store(getInstances(s).get(0));
            }
        } catch (Exception e) {
            logger.error("Error while updating tracked selections after relabel", e);
        }
    }

    private static void store(Selection s) {
        if (s.getMasterDAO() != null && s.getMasterDAO().getSelectionDAO() != null && !s.getMasterDAO().isConfigurationReadOnly()) {
            try {
                s.getMasterDAO().getSelectionDAO().store(s);
            } catch (Exception e) {
                logger.error("Could not store selection: " + s.getName(), e);
            }
        }
    }
}
