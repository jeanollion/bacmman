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
 *     <li>Listeners are notified when objects are added to (or re-added: object was already in the selection) or removed from a tracked selection</li>
 * </ul>
 * Used e.g. by human-in-the-loop training, where selections define annotations.
 */
public class SelectionTracker {
    private static final Logger logger = LoggerFactory.getLogger(SelectionTracker.class);
    public enum CHANGE {ADDED, READDED, REMOVED}

    public interface Listener {
        /**
         * @param selection modified selection
         * @param change type of modification
         * @param position position of the objects
         * @param objects concerned objects (for REMOVED: objects can be deleted objects)
         */
        void selectionChanged(Selection selection, CHANGE change, String position, List<SegmentedObject> objects);
    }

    private static final Map<String, Selection> TRACKED = new ConcurrentHashMap<>();
    private static final List<Listener> LISTENERS = new CopyOnWriteArrayList<>();

    public static void addListener(Listener l) {
        LISTENERS.add(l);
    }

    public static void removeListener(Listener l) {
        LISTENERS.remove(l);
    }

    static void register(Selection s) {
        if (s.isTracked()) TRACKED.put(s.getName(), s);
        else TRACKED.remove(s.getName(), s);
    }

    public static void unregisterAll(MasterDAO mDAO) {
        TRACKED.values().removeIf(s -> s.getMasterDAO() == null || s.getMasterDAO() == mDAO);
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
        if (TRACKED.isEmpty() || deletedObjects == null || deletedObjects.isEmpty()) return;
        Map<Selection, List<SegmentedObject>> toRemove = new HashMap<>();
        for (SegmentedObject o : deletedObjects) {
            for (Selection s : getTracked(o)) {
                if (s.contains(o)) toRemove.computeIfAbsent(s, ss -> new ArrayList<>()).add(o);
            }
        }
        toRemove.forEach((s, objects) -> {
            s.removeElements(objects); // fires REMOVED
            store(s);
        });
    }

    /**
     * Updates index paths of tracked selections after children of {@code parent} were relabeled
     * @param parent
     * @param objectClassIdx
     * @param oldIndices relabeled objects mapped to their index path before relabel
     */
    static void relabeled(SegmentedObject parent, int objectClassIdx, Map<SegmentedObject, String> oldIndices) {
        if (oldIndices.isEmpty()) return;
        SegmentedObject ref = oldIndices.keySet().iterator().next();
        String position = parent.getPositionName();
        for (Selection s : getTracked(ref)) {
            Set<String> current = s.getElementStrings(position);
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
            s.remapElementStrings(position, toRemove, toAdd);
            store(s);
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
