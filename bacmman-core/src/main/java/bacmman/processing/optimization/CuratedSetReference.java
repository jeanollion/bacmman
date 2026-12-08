package bacmman.processing.optimization;

import bacmman.configuration.experiment.Experiment;
import bacmman.data_structure.MasterDAOFactory;
import bacmman.data_structure.Selection;
import bacmman.data_structure.dao.MasterDAO;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.function.IntPredicate;

/**
 * Reference to curated data used by a parameter optimization: a selection (or positions) of a dataset, the curated object class, excluded frames and the role of the set (optimization / evaluation).
 * The dataset is the current one ({@link #dataset} null) or any other dataset, read in place (read-only). It is stored in the run file of the optimization ({@link OptimizationRun}), so that a run can be executed headless ({@link OptimizationRunner}).
 */
public class CuratedSetReference {
    public enum ROLE {
        /** parameters are optimized on this set */
        TRAIN,
        /** the set is only used to evaluate the optimized parameters */
        TEST,
        /** tracks are divided between optimization and evaluation (see {@link CuratedTracks#stableSplit()}) */
        SPLIT,
        /** the same tracks are used for optimization and evaluation: the evaluation is optimistic (it does not measure how the parameters generalize), but small curated datasets can be used */
        TRAIN_AND_TEST
    }
    /** dataset directory, null: dataset of the optimized processing chain */
    public String dataset;
    /** curated selection: whole parent tracks or objects of a class containing the curated objects. Null: all objects of {@link #positions} are curated */
    public String selection;
    public List<String> positions = new ArrayList<>();
    /** curated object class (name): matched by name in other datasets. Null: optimized object class */
    public String objectClass;
    /** excluded frames, e.g. "0-4,10" */
    public String excludedFrames;
    public ROLE role = ROLE.SPLIT;
    /** stages of the optimization that use this set */
    public enum USE {
        SEGMENTATION, TRACKING, BOTH;
        public boolean segmentation() {
            return this != TRACKING;
        }
        public boolean tracking() {
            return this != SEGMENTATION;
        }
    }
    public USE use = USE.BOTH;

    public CuratedSetReference() {}

    public static CuratedSetReference ofSelection(String selection, ROLE role) {
        CuratedSetReference r = new CuratedSetReference();
        r.selection = selection;
        r.role = role;
        return r;
    }

    public static CuratedSetReference ofPositions(Collection<String> positions, ROLE role) {
        CuratedSetReference r = new CuratedSetReference();
        r.positions.addAll(positions);
        r.role = role;
        return r;
    }

    public CuratedSetReference setDataset(Path dataset) {
        this.dataset = dataset == null ? null : dataset.toAbsolutePath().toString();
        return this;
    }

    public CuratedSetReference setExcludedFrames(String excludedFrames) {
        this.excludedFrames = excludedFrames;
        return this;
    }

    /**
     * @param currentDB dataset of the optimized processing chain (used when {@link #dataset} is null or is the same dataset)
     * @param openedDBs datasets opened by previous calls (key: dataset directory): reused, and new datasets are added (the caller closes them)
     * @param objectClassIdx optimized object class (in the current dataset)
     */
    public CuratedTracks load(MasterDAO<?, ?> currentDB, Map<Path, MasterDAO<?, ?>> openedDBs, int objectClassIdx) throws Exception {
        return load(currentDB, openedDBs, objectClassIdx, null);
    }

    /**
     * @param parentTrackMode continuity required by the processing pipeline, checked for sets used for tracking (null: not checked)
     */
    public CuratedTracks load(MasterDAO<?, ?> currentDB, Map<Path, MasterDAO<?, ?>> openedDBs, int objectClassIdx, bacmman.plugins.ProcessingPipeline.PARENT_TRACK_MODE parentTrackMode) throws Exception {
        MasterDAO<?, ?> db = currentDB;
        if (dataset != null) {
            Path dir = Paths.get(dataset).toAbsolutePath().normalize();
            if (currentDB == null || !dir.equals(currentDB.getDatasetDir().toAbsolutePath().normalize())) {
                db = openedDBs.get(dir);
                if (db == null) {
                    db = MasterDAOFactory.getDAO(dir); // read-only by default
                    if (db == null) throw new IllegalArgumentException("Could not open dataset: " + dir);
                    openedDBs.put(dir, db);
                }
            }
        }
        if (db == null) throw new IllegalArgumentException("No dataset");
        Experiment xp = db.getExperiment();
        String ocName = objectClass != null ? objectClass : currentDB.getExperiment().getStructure(objectClassIdx).getName();
        int oc = xp.getStructureIdx(ocName);
        if (oc < 0) throw new IllegalArgumentException("Object class " + ocName + " not found in dataset " + db.getDBName());
        if (oc != objectClassIdx) throw new IllegalArgumentException("Object class " + ocName + " has index " + oc + " in dataset " + db.getDBName() + " instead of " + objectClassIdx + ": the object class structure must be the same");
        CuratedTracks res;
        if (selection != null) {
            Selection sel = db.getSelectionDAO() == null ? null : db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals(selection)).findFirst().orElse(null);
            if (sel == null) throw new IllegalArgumentException("Selection " + selection + " not found in dataset " + db.getDBName());
            res = CuratedTracks.fromSelection(db, oc, sel, use.tracking() ? parentTrackMode : null);
        } else {
            List<String> pos = positions.isEmpty() ? Arrays.asList(xp.getPositionsAsString()) : positions;
            res = CuratedTracks.fromPositions(db, oc, pos);
        }
        IntPredicate excl = parseFrames(excludedFrames);
        if (excl != null) res.excludeFrames(excl);
        return res;
    }

    /**
     * @param frames e.g. "0-4,10"
     * @return predicate true for excluded frames, null if none
     */
    public static IntPredicate parseFrames(String frames) {
        if (frames == null || frames.trim().isEmpty()) return null;
        List<int[]> ranges = new ArrayList<>();
        for (String part : frames.split(",")) {
            part = part.trim();
            if (part.isEmpty()) continue;
            int i = part.indexOf('-', 1);
            if (i > 0) ranges.add(new int[]{Integer.parseInt(part.substring(0, i).trim()), Integer.parseInt(part.substring(i + 1).trim())});
            else {
                int f = Integer.parseInt(part);
                ranges.add(new int[]{f, f});
            }
        }
        return f -> ranges.stream().anyMatch(r -> f >= r[0] && f <= r[1]);
    }

    public JSONObject toJSONEntry() {
        JSONObject res = new JSONObject();
        if (dataset != null) res.put("dataset", dataset);
        if (selection != null) res.put("selection", selection);
        if (!positions.isEmpty()) {
            JSONArray a = new JSONArray();
            a.addAll(positions);
            res.put("positions", a);
        }
        if (objectClass != null) res.put("objectClass", objectClass);
        if (excludedFrames != null) res.put("excludedFrames", excludedFrames);
        res.put("role", role.name());
        if (use != USE.BOTH) res.put("use", use.name());
        return res;
    }

    public static CuratedSetReference fromJSONEntry(JSONObject json) {
        CuratedSetReference r = new CuratedSetReference();
        r.dataset = (String) json.get("dataset");
        r.selection = (String) json.get("selection");
        if (json.containsKey("positions")) for (Object o : (JSONArray) json.get("positions")) r.positions.add((String) o);
        r.objectClass = (String) json.get("objectClass");
        r.excludedFrames = (String) json.get("excludedFrames");
        if (json.containsKey("role")) r.role = ROLE.valueOf((String) json.get("role"));
        if (json.containsKey("use")) r.use = USE.valueOf((String) json.get("use"));
        return r;
    }

    @Override
    public String toString() {
        return (dataset == null ? "" : Paths.get(dataset).getFileName() + ":") + (selection != null ? selection : "positions " + positions) + " (" + role + (use == USE.BOTH ? "" : ", " + use.name().toLowerCase()) + ")";
    }
}
