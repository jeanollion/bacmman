package bacmman.data_structure;

import bacmman.data_structure.dao.DuplicateObjectDAO;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.processing.optimization.AnnotationReview;
import bacmman.processing.optimization.CuratedTracks;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Writes the result of an {@link AnnotationReview} to a dataset: selections of the suspicious curated objects (segmentation, tracking), of the curated objects not detected by the segmenter, with their probability as attribute, and objects created for the possibly missed objects (in a distinct selection)
 */
public class AnnotationReviewWriter {
    public static final String SEGMENTATION_ATTRIBUTE = "Review Segmentation Probability", TRACKING_ATTRIBUTE = "Review Tracking Probability", MISSED_ATTRIBUTE = "Review Missed Probability", NOT_DETECTED_ATTRIBUTE = "Review Not Detected";

    public static String selectionName(MasterDAO<?, ?> db, int objectClassIdx, String task) {
        return "Review " + db.getExperiment().getStructure(objectClassIdx).getName() + " " + task;
    }

    /**
     * @param curatedSelection curated selection of each curated track (missed objects are added to the curated selections of the curated object class, so that they are curated if they are kept); null if unknown
     * @return names of the written selections
     */
    public static List<String> write(MasterDAO<?, ?> db, int objectClassIdx, AnnotationReview.Result result, boolean segmentation, boolean tracking, Function<CuratedTracks.Track, Selection> curatedSelection) {
        List<String> names = new ArrayList<>();
        if (segmentation) {
            names.add(writeSelection(db, selectionName(db, objectClassIdx, "segmentation"), result.segmentation, SEGMENTATION_ATTRIBUTE));
            Map<SegmentedObject, Double> notDetected = new HashMap<>();
            for (SegmentedObject o : result.notDetected) notDetected.put(o, 0d);
            names.add(writeSelection(db, selectionName(db, objectClassIdx, "not detected"), notDetected, NOT_DETECTED_ATTRIBUTE));
        }
        if (tracking) names.add(writeSelection(db, selectionName(db, objectClassIdx, "tracking"), result.tracking, TRACKING_ATTRIBUTE));
        if (!result.missed.isEmpty()) {
            Map<SegmentedObject, Double> created = createMissed(db, objectClassIdx, result, curatedSelection);
            names.add(writeSelection(db, selectionName(db, objectClassIdx, "missed"), created, MISSED_ATTRIBUTE));
        }
        return names;
    }

    /**
     * Replaces the content of the selection {@param name} by {@param objects}, with their probability as attribute {@param attribute} (removed from the objects of the previous content)
     */
    static String writeSelection(MasterDAO<?, ?> db, String name, Map<SegmentedObject, Double> objects, String attribute) {
        Selection sel = db.getSelectionDAO().getOrCreate(name, false);
        Map<String, Set<SegmentedObject>> toStore = new HashMap<>();
        for (String position : new ArrayList<>(sel.getAllPositions())) {
            List<SegmentedObject> previous = sel.getElements(position);
            if (previous == null) continue;
            for (SegmentedObject o : previous) if (o.getAttribute(attribute) != null && !objects.containsKey(o)) {
                o.setAttribute(attribute, (String) null);
                toStore.computeIfAbsent(position, p -> new HashSet<>()).add(o);
            }
        }
        sel.clear();
        objects.forEach((o, p) -> {
            o.setAttribute(attribute, p.doubleValue());
            toStore.computeIfAbsent(o.getPositionName(), pos -> new HashSet<>()).add(o);
        });
        toStore.forEach((position, l) -> db.getDao(position).store(l));
        sel.addElements(objects.keySet());
        sel.setIsDisplayingObjects(true);
        db.getSelectionDAO().store(sel);
        return name;
    }

    /**
     * Creates, in the dataset, the possibly missed objects (candidates in copies of the parent tracks)
     * @return created objects → probability
     */
    static Map<SegmentedObject, Double> createMissed(MasterDAO<?, ?> db, int objectClassIdx, AnnotationReview.Result result, Function<CuratedTracks.Track, Selection> curatedSelection) {
        Map<SegmentedObject, List<SegmentedObject>> byParent = new HashMap<>(); // real parent → candidates
        for (SegmentedObject c : result.missed.keySet()) {
            SegmentedObject dupParent = c.getParent();
            SegmentedObject parent = dupParent.dao instanceof DuplicateObjectDAO ? ((DuplicateObjectDAO<?, ?>) dupParent.dao).getSource(dupParent) : null;
            if (parent != null) byParent.computeIfAbsent(parent, p -> new ArrayList<>()).add(c);
        }
        SegmentedObjectFactory factory = new SegmentedObjectFactory(objectClassIdx);
        Map<SegmentedObject, Double> created = new HashMap<>();
        Map<Selection, List<SegmentedObject>> toCurate = new HashMap<>();
        Map<String, Set<SegmentedObject>> toStore = new HashMap<>();
        byParent.forEach((parent, candidates) -> {
            List<SegmentedObject> news = new ArrayList<>();
            for (SegmentedObject c : candidates) {
                SegmentedObject o = new SegmentedObject(parent.getFrame(), objectClassIdx, 0, c.getRegion().duplicate(), parent);
                double p = result.missed.get(c);
                created.put(o, p);
                news.add(o);
                Selection cs = curatedSelection == null ? null : curatedSelection.apply(result.missedTrack.get(c));
                if (cs != null && cs.getObjectClassIdx() == objectClassIdx) toCurate.computeIfAbsent(cs, s -> new ArrayList<>()).add(o);
            }
            Set<SegmentedObject> store = toStore.computeIfAbsent(parent.getPositionName(), pos -> new HashSet<>());
            factory.addToParent(parent, false, news.toArray(new SegmentedObject[0]));
            factory.relabelChildren(parent, store);
            store.addAll(news);
        });
        toStore.forEach((position, l) -> db.getDao(position).store(l));
        toCurate.forEach((s, l) -> {
            s.addElements(l);
            db.getSelectionDAO().store(s);
        });
        return created;
    }

    /** @return objects of {@param objects} sorted by probability (most suspicious first) */
    public static List<SegmentedObject> sorted(Map<SegmentedObject, Double> objects) {
        return objects.entrySet().stream().sorted(Map.Entry.comparingByValue()).map(Map.Entry::getKey).collect(Collectors.toList());
    }
}
