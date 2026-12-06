package bacmman.hitl;

import bacmman.configuration.experiment.Structure;
import bacmman.configuration.parameters.*;
import bacmman.core.Core;
import bacmman.data_structure.*;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.data_structure.dao.SelectionDAO;
import bacmman.github.gist.DLModelMetadata;
import bacmman.image.*;
import bacmman.plugins.ManualSegmenter;
import bacmman.py_dataset.HDF5IO;
import bacmman.utils.FileIO;
import bacmman.utils.JSONUtils;
import ch.systemsx.cisd.hdf5.IHDF5Writer;
import org.json.simple.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Human-in-the-loop training session.
 * <ul>
 *     <li>Annotations are the objects of the foreground / background selections, that are tracked (see {@link SelectionTracker}). Adding (or re-adding), removing or deleting objects triggers a (debounced) update of the training set</li>
 *     <li>Training samples are crops of the parent images around annotations (see {@link CropManager}), written as one .h5 file per crop version in {@code <working dir>/hitl/samples}, indexed by {@code manifest.json}</li>
 *     <li>The training script (option --hitl) reloads the samples when the manifest changes, and serves predictions in the exchange directory: requests are written by the manual segmenter, through {@link bacmman.plugins.plugins.dl_engines.HumanInTheLoopEngine}</li>
 * </ul>
 */
public class HITLSession implements SelectionTracker.Listener {
    private static final Logger logger = LoggerFactory.getLogger(HITLSession.class);
    private static volatile HITLSession active;
    public static final String HITL_DIR = "hitl", SAMPLES_DIR = "samples", MANIFEST = "manifest.json", CROPS = "crops.json", STATUS = "status.json", CONTROL = "control.json", CONFIG = "hitl_configuration.json";

    public static HITLSession getActive() {
        return active;
    }

    volatile MasterDAO<?, ?> mDAO; // null when the dataset is closed (training continues, see detach / attach)
    final Path datasetDir;
    final HumanInTheLoopTrainer trainer;
    final HITLParameters params;
    final Path hitlDir, samplesDir, exchangeDir;
    final CropManager cropManager;
    final int parentOC, bckOC, fgOC;
    final int[] channels;
    final String[] channelNames;
    final int tileX, tileY;
    final Map<String, Pending> pending = new HashMap<>();
    final Map<String, Exported> exported = new HashMap<>(); // object id -> shape at last export: allows to ignore stores that do not modify the shape (e.g. relabel, links) and to re-export the previous area of modified objects
    final Map<String, String> manifest = new TreeMap<>(); // sample name -> file name
    int manifestVersion = 0;
    ScheduledExecutorService executor;
    ScheduledFuture<?> scheduledSync;
    Consumer<String> logger_ = Core::userLog;
    volatile boolean running;
    ScheduledFuture<?> modelWatcher;
    long modelSpecsStamp = -1;
    volatile boolean modelAvailable;
    Consumer<Runnable> configurationUpdater = Runnable::run;
    volatile ExchangeRelay relay; // training process without shared file system (e.g. remote host)
    public static final String MODEL_SPECS = "model_specs.json";

    static class Exported {
        final String signature, position, parent; // parent: index path of the sample parent
        final CropManager.Box box;
        Exported(String signature, CropManager.Box box, String position, String parent) {this.signature = signature; this.box = box; this.position = position; this.parent = parent;}
        JSONObject toJSON() {
            JSONObject o = new JSONObject();
            o.put("signature", signature);
            o.put("box", box.toJSON());
            o.put("position", position);
            o.put("parent", parent);
            return o;
        }
        static Exported fromJSON(JSONObject o) {
            return new Exported((String)o.get("signature"), CropManager.Box.fromJSON((org.json.simple.JSONArray)o.get("box")), (String)o.get("position"), (String)o.get("parent"));
        }
    }
    public static final String EXPORTED = "exported.json";

    /**
     * @return key of exported objects: object ids are unique only within a position and object class
     */
    protected static String exportKey(SegmentedObject o) {
        return o.getPositionName() + "/" + o.getStructureIdx() + "/" + o.getId();
    }

    protected static String getSignature(SegmentedObject o) {
        return o.getBounds().toString() + "|" + o.getRegion().size();
    }

    protected synchronized void recordExported(Collection<SegmentedObject> objects) {
        for (SegmentedObject o : objects) {
            SegmentedObject parent = getSampleParent(o);
            if (parent != null) exported.put(exportKey(o), new Exported(getSignature(o), getRelativeBox(o, parent), o.getPositionName(), Selection.indicesString(parent)));
        }
    }

    static class Pending {
        final SegmentedObject parent;
        final List<CropManager.Box> added = new ArrayList<>(), removed = new ArrayList<>();
        Pending(SegmentedObject parent) {this.parent = parent;}
    }

    /**
     * @param workingDir training working directory (mounted as /data in the training container)
     * @param exchangeDir directory used to exchange prediction requests with the training container
     * @param tileYX training tile shape (Y, X)
     */
    public HITLSession(MasterDAO<?, ?> mDAO, HumanInTheLoopTrainer trainer, Path workingDir, Path exchangeDir, int[] tileYX) {
        this.mDAO = mDAO;
        this.datasetDir = mDAO.getDatasetDir();
        this.trainer = trainer;
        this.params = trainer.getHITLParameters();
        this.hitlDir = workingDir.resolve(HITL_DIR);
        this.samplesDir = hitlDir.resolve(SAMPLES_DIR);
        this.exchangeDir = exchangeDir;
        this.tileY = tileYX[tileYX.length - 2];
        this.tileX = tileYX[tileYX.length - 1];
        this.cropManager = new CropManager(params.getCropParameters(tileX, tileY));
        this.parentOC = trainer.getHITLParentObjectClass();
        int[] ocs = trainer.getHITLObjectClasses();
        this.bckOC = ocs[0];
        this.fgOC = ocs[1];
        this.channels = trainer.getHITLChannels();
        String[] allChannels = mDAO.getExperiment().experimentStructure.getChannelNames();
        this.channelNames = Arrays.stream(channels).mapToObj(c -> allChannels[c]).toArray(String[]::new);
    }

    public Path getHitlDir() {return hitlDir;}
    public Path getExchangeDir() {return exchangeDir;}
    public String getFgSelectionName() {return params.getFgSelectionName();}
    public String getBckSelectionName() {return params.getBckSelectionName();}

    /**
     * @param relay transfers files to / from a training process that does not share the file system (null: shared file system)
     */
    public HITLSession setRelay(ExchangeRelay relay) {
        this.relay = relay;
        return this;
    }

    public ExchangeRelay getRelay() {
        return relay;
    }

    protected void relayHitlDir() {
        ExchangeRelay r = relay;
        if (r != null) r.hitlDirChanged();
    }
    public MasterDAO<?, ?> getMasterDAO() {return mDAO;}
    public boolean isRunning() {return running;}
    public boolean isModelAvailable() {return modelAvailable;}

    /**
     * @param updater executes modifications of the configuration (e.g. replacement of the manual segmenter when the model becomes available), e.g. in the GUI thread, followed by a refresh of the configuration display. Default: runs directly.
     */
    public HITLSession setConfigurationUpdater(Consumer<Runnable> updater) {
        this.configurationUpdater = updater == null ? Runnable::run : updater;
        return this;
    }

    final Object lifecycle = new Object();
    public void start() throws IOException {
        if (active != null && active != this) active.stop();
        synchronized (lifecycle) {
        Files.createDirectories(samplesDir);
        Files.createDirectories(exchangeDir);
        deleteSilently(exchangeDir.resolve(MODEL_SPECS)); // stale specs of a previous training process: the manual segmenter is set when the model of this session is available
        loadState();
        writeConfiguration();
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "HITL-sync");
            t.setDaemon(true);
            return t;
        });
        running = true;
        active = this;
        attachDataset();
        modelWatcher = executor.scheduleWithFixedDelay(this::checkModel, 1, 1, TimeUnit.SECONDS);
        logger_.accept("Human-in-the-loop session started: " + countAnnotations()[1] + " foreground and " + countAnnotations()[0] + " background objects. Annotate with shift+Z (foreground) / shift+E (background). The manual segmenter will use the model as soon as it is available");
        }
    }

    /**
     * Initializes annotation tracking on the current dataset: selections, listener, initial synchronization; the manual segmenter is set if the model is available
     */
    protected void attachDataset() {
        initSelections();
        recoverManualSegmenter();
        SelectionTracker.addListener(this);
        // initial synchronization: all current annotations
        Map<String, Exported> previouslyExported = loadExported();
        boolean fullSync = manifest.isEmpty() || previouslyExported == null;
        if (!fullSync) { // check that sample files exist
            fullSync = manifest.values().stream().anyMatch(f -> !Files.exists(samplesDir.resolve(f)));
        }
        if (!fullSync) { // annotations modified while they were not tracked (dataset closed, session stopped) are exported
            int[] diff = diffWithExported(previouslyExported);
            if (diff[0] + diff[1] + diff[2] > 0) {
                logger_.accept("Human-in-the-loop: annotations modified since last export: " + diff[0] + " added, " + diff[1] + " modified, " + diff[2] + " removed");
                executor.submit(this::sync);
            } else refreshManifestCounts();
        }
        if (fullSync) {
            cropManager.initFromJSON(new JSONObject());
            manifest.clear();
            clearSampleDir();
            for (Selection s : new Selection[]{getFgSelection(), getBckSelection()}) {
                for (String pos : s.getAllPositions()) {
                    List<SegmentedObject> objects = s.getElements(pos);
                    if (objects != null) addPending(objects.stream().filter(Objects::nonNull).collect(Collectors.toList()), false);
                }
            }
            executor.submit(this::sync);
        }
        if (modelAvailable) onModelExported();
    }

    /**
     * Called when the dataset is closed while the session is running: pending annotations are exported, the manual segmenter is restored, and annotations are no longer tracked. Training continues on the exported annotations. Call {@link #attach(MasterDAO)} when the dataset is re-opened.
     */
    public void detach() { // not synchronized on this: waits for the sync task, that synchronizes on this
        synchronized (lifecycle) {
        if (!running || mDAO == null) return;
        SelectionTracker.removeListener(this);
        if (scheduledSync != null) scheduledSync.cancel(false);
        flushSync();
        writeExported();
        restoreManualSegmenter();
        synchronized (this) {
            pending.clear();
            exported.clear();
        }
        mDAO = null;
        logger_.accept("Human-in-the-loop: dataset closed, training continues on exported annotations. Re-open the dataset to resume annotation");
        }
    }

    /**
     * Resumes annotation tracking after the dataset was re-opened (see {@link #detach()})
     * @param mDAO re-opened dataset
     * @return true if the session was attached to {@code mDAO}; false if the session is not running, is already attached, or {@code mDAO} is another dataset
     */
    public boolean attach(MasterDAO<?, ?> mDAO) {
        synchronized (lifecycle) {
        if (!running || this.mDAO != null || mDAO == null) return false;
        if (!datasetDir.equals(mDAO.getDatasetDir())) return false;
        this.mDAO = mDAO;
        for (Parameter p : trainer.getDatasetExtractionParameters()) p.setParent(mDAO.getExperiment());
        attachDataset();
        logger_.accept("Human-in-the-loop: dataset re-opened, annotation resumed (" + countAnnotations()[1] + " foreground and " + countAnnotations()[0] + " background objects)");
        return true;
        }
    }

    public boolean isAttached() {return mDAO != null;}

    /**
     * @return true if {@code mDAO} is the dataset of this session
     */
    public boolean isSameDataset(MasterDAO<?, ?> mDAO) {
        return mDAO != null && datasetDir.equals(mDAO.getDatasetDir());
    }

    protected void flushSync() {
        if (executor == null || executor.isShutdown()) return;
        try {
            executor.submit(this::sync).get(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            logger.error("Error while exporting pending annotations", e);
        }
    }

    /**
     * Watches the model specification written by the training process: each time the model is (re-)exported, the manual segmenter is set to use it
     */
    protected void checkModel() {
        try {
            Path specs = exchangeDir.resolve(MODEL_SPECS);
            if (Files.exists(specs) && !Files.exists(exchangeDir.resolve("model_specs.lock"))) {
                long stamp = Files.getLastModifiedTime(specs).toMillis();
                if (stamp != modelSpecsStamp) {
                    modelSpecsStamp = stamp;
                    modelAvailable = true;
                    onModelExported();
                }
            } else if (!Files.exists(specs) && modelAvailable) {
                modelAvailable = false;
                modelSpecsStamp = -1;
            }
        } catch (Exception e) {
            logger.debug("error checking model", e);
        }
    }

    /**
     * The model is available: the manual segmenter of the foreground class is set to use it (or re-configured if it already does)
     */
    protected void onModelExported() {
        MasterDAO<?, ?> db = mDAO;
        if (db == null || !running) return;
        configurationUpdater.accept(() -> {
            if (!running || mDAO != db) return;
            try {
                ensureManualSegmenter();
            } catch (Exception e) {
                logger.error("Could not set the human-in-the-loop manual segmenter", e);
                logger_.accept("Human-in-the-loop: could not set the manual segmenter: " + e.getMessage());
            }
        });
    }

    public void stop() { // not synchronized on this: waits for the sync task, that synchronizes on this
        synchronized (lifecycle) {
        if (!running) return;
        SelectionTracker.removeListener(this);
        if (scheduledSync != null) scheduledSync.cancel(false);
        if (modelWatcher != null) modelWatcher.cancel(false);
        if (executor != null) {
            if (mDAO != null) executor.submit(this::sync); // flush pending modifications
            executor.shutdown();
            try {
                executor.awaitTermination(60, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        running = false;
        if (mDAO != null) {
            writeExported();
            restoreManualSegmenter();
        }
        if (active == this) active = null;
        logger_.accept("Human-in-the-loop session stopped");
        }
    }

    // -- annotations --

    protected void initSelections() {
        SelectionDAO dao = mDAO.getSelectionDAO();
        getOrCreate(dao, params.getFgSelectionName(), fgOC, "Green");
        getOrCreate(dao, params.getBckSelectionName(), bckOC, "Magenta");
    }

    Map<String, int[]> savedSelectionState; // selection name -> [active group, displaying objects]

    protected static int getActiveGroup(Selection s) {
        return s.isActive(0) ? 0 : (s.isActive(1) ? 1 : -1);
    }

    /**
     * Saves the state (active group, display) of {@code selections}, then sets the foreground selection active in group 0 (shift + Z), the background selection active in group 1 (shift + E), displays them, and de-activates other selections of groups 0 and 1.
     * State is restored by {@link #restoreSelectionState(Collection)}.
     * @param selections selection instances used by the interface (e.g. selection list of the GUI), that must include the HITL selections
     */
    public synchronized void setSelectionState(Collection<Selection> selections) {
        if (savedSelectionState == null) { // do not overwrite the state saved before the session
            savedSelectionState = new HashMap<>();
            for (Selection s : selections) savedSelectionState.put(s.getName(), new int[]{getActiveGroup(s), s.isDisplayingObjects() ? 1 : 0});
        }
        for (Selection s : selections) {
            if (s.getName().equals(params.getFgSelectionName())) {
                s.setActive(0);
                s.setIsDisplayingObjects(true);
            } else if (s.getName().equals(params.getBckSelectionName())) {
                s.setActive(1);
                s.setIsDisplayingObjects(true);
            } else if (s.isActive(0) || s.isActive(1)) s.setActive(-1);
        }
    }

    /**
     * Restores the state saved by {@link #setSelectionState(Collection)}. Selections created by the session are de-activated
     */
    public synchronized void restoreSelectionState(Collection<Selection> selections) {
        if (savedSelectionState == null) return;
        for (Selection s : selections) {
            int[] state = savedSelectionState.get(s.getName());
            if (state == null) {
                if (s.getName().equals(params.getFgSelectionName()) || s.getName().equals(params.getBckSelectionName())) s.setActive(-1);
            } else {
                s.setActive(state[0]);
                s.setIsDisplayingObjects(state[1] == 1);
            }
        }
        savedSelectionState = null;
    }

    /**
     * Selection instances must not be kept: the selection DAO may re-load them (e.g. when the selection list is refreshed), and the user interface may modify another instance. This returns the most recently modified instance
     */
    protected Selection getFgSelection() {
        return SelectionTracker.getMostRecentInstance(mDAO.getSelectionDAO().getOrCreate(params.getFgSelectionName(), false));
    }

    protected Selection getBckSelection() {
        return SelectionTracker.getMostRecentInstance(mDAO.getSelectionDAO().getOrCreate(params.getBckSelectionName(), false));
    }

    protected static Selection getOrCreate(SelectionDAO dao, String name, int objectClass, String color) {
        Selection s = dao.getOrCreate(name, false);
        if (s.getObjectClassIdx() == -2 || s.isEmpty()) s.setObjectClassIdx(objectClass);
        else if (s.getObjectClassIdx() != objectClass) throw new IllegalArgumentException("Selection: " + name + " contains objects of class " + s.getObjectClassIdx() + " instead of " + objectClass);
        if (!s.isTracked()) {
            s.setTracked(true);
            s.setColor(color);
        }
        dao.store(s);
        return s;
    }

    /**
     * @return number of background and foreground annotations
     */
    public int[] countAnnotations() {
        return new int[]{getBckSelection().count(), getFgSelection().count()};
    }

    /**
     * @return number of background and foreground pixels (voxels) of the exported annotations
     */
    public synchronized long[] countAnnotationPixels() {
        long[] res = new long[2];
        String bck = "/" + bckOC + "/", fg = "/" + fgOC + "/";
        exported.forEach((k, e) -> {
            int i = e.signature.lastIndexOf('|');
            long size;
            try {
                size = i < 0 ? 0 : Math.round(Double.parseDouble(e.signature.substring(i + 1))); // size of the region: written as a decimal number (e.g. 619.0)
            } catch (NumberFormatException ex) {
                size = 0;
            }
            if (k.contains(bck)) res[0] += size;
            else if (k.contains(fg)) res[1] += size;
        });
        return res;
    }

    public boolean enoughAnnotations() {
        long[] c = countAnnotationPixels();
        return c[0] >= params.getMinBckPixels() && c[1] >= params.getMinFgPixels();
    }

    @Override
    public void selectionChanged(Selection selection, SelectionTracker.CHANGE change, String position, List<SegmentedObject> objects) {
        if (!running) return;
        if (!selection.getName().equals(params.getFgSelectionName()) && !selection.getName().equals(params.getBckSelectionName())) return;
        switch (change) {
            case REMOVED:
                addPending(objects, true);
                synchronized (this) {for (SegmentedObject o : objects) exported.remove(exportKey(o));}
                break;
            case MODIFIED: { // object stored: re-export only if its shape changed since last export. Previous area is also re-exported
                List<SegmentedObject> changed = new ArrayList<>();
                synchronized (this) {
                    for (SegmentedObject o : objects) {
                        Exported e = exported.get(exportKey(o));
                        if (e != null && e.signature.equals(getSignature(o))) continue;
                        changed.add(o);
                        if (e != null) {
                            SegmentedObject parent = getSampleParent(o);
                            if (parent != null) pending.computeIfAbsent(getParentKey(parent), k -> new Pending(parent)).removed.add(e.box);
                        }
                    }
                }
                if (changed.isEmpty()) return;
                addPending(changed, false);
                break;
            }
            default:
                addPending(objects, false);
        }
        scheduleSync();
    }

    protected SegmentedObject getSampleParent(SegmentedObject o) {
        return parentOC < 0 ? o.getRoot() : o.getParent(parentOC);
    }

    protected static String getParentKey(SegmentedObject parent) {
        return parent.getPositionName() + "_" + Selection.indicesString(parent);
    }

    protected static CropManager.Box getRelativeBox(SegmentedObject o, SegmentedObject parent) {
        BoundingBox b = o.getBounds(), p = parent.getBounds();
        return new CropManager.Box(b.xMin() - p.xMin(), b.xMax() - p.xMin(), b.yMin() - p.yMin(), b.yMax() - p.yMin());
    }

    protected static CropManager.Box getParentBox(SegmentedObject parent) {
        return CropManager.Box.ofSize(0, 0, parent.getBounds().sizeX(), parent.getBounds().sizeY());
    }

    protected synchronized void addPending(List<SegmentedObject> objects, boolean removed) {
        for (SegmentedObject o : objects) {
            SegmentedObject parent = getSampleParent(o);
            if (parent == null) continue;
            Pending p = pending.computeIfAbsent(getParentKey(parent), k -> new Pending(parent));
            (removed ? p.removed : p.added).add(getRelativeBox(o, parent));
        }
    }

    protected synchronized void scheduleSync() {
        if (executor == null || executor.isShutdown()) return;
        if (scheduledSync != null) scheduledSync.cancel(false);
        scheduledSync = executor.schedule(this::sync, (long)(params.getDebounceSeconds() * 1000), TimeUnit.MILLISECONDS);
    }

    /**
     * Synchronizes pending modifications now
     */
    public void syncNow() {
        if (executor != null && !executor.isShutdown()) executor.submit(this::sync);
    }

    protected List<SegmentedObject> getAnnotations(Selection s, SegmentedObject parent) {
        List<SegmentedObject> objects = s.getElements(parent.getPositionName());
        if (objects == null) return Collections.emptyList();
        return objects.stream().filter(Objects::nonNull).filter(o -> parent.equals(getSampleParent(o))).collect(Collectors.toList());
    }

    protected void sync() {
        if (mDAO == null) return;
        Map<String, Pending> toProcess;
        synchronized (this) {
            if (pending.isEmpty()) return;
            toProcess = new HashMap<>(pending);
            pending.clear();
        }
        boolean modified = false;
        int nChanged = 0, nRemoved = 0;
        for (Map.Entry<String, Pending> e : toProcess.entrySet()) {
            try {
                SegmentedObject parent = e.getValue().parent;
                List<SegmentedObject> fg = getAnnotations(getFgSelection(), parent);
                List<SegmentedObject> bck = getAnnotations(getBckSelection(), parent);
                List<CropManager.Box> all = new ArrayList<>();
                for (SegmentedObject o : fg) all.add(getRelativeBox(o, parent));
                for (SegmentedObject o : bck) all.add(getRelativeBox(o, parent));
                recordExported(fg);
                recordExported(bck);
                CropManager.Update update = cropManager.update(e.getKey(), getParentBox(parent), e.getValue().added, e.getValue().removed, all);
                for (CropManager.Crop c : update.removed) {
                    removeSample(sampleName(e.getKey(), c));
                    ++nRemoved;
                }
                for (CropManager.Crop c : update.changed) {
                    String name = sampleName(e.getKey(), c);
                    String fileName = name + "_v" + c.getVersion() + ".h5";
                    writeSample(parent, c.getBox(), name, samplesDir.resolve(fileName), fg, bck);
                    String old = manifest.put(name, fileName);
                    if (old != null && !old.equals(fileName)) deleteSilently(samplesDir.resolve(old));
                    ++nChanged;
                }
                modified |= !update.isEmpty();
            } catch (Exception ex) {
                logger.error("Error while synchronizing HITL annotations for parent: " + e.getKey(), ex);
                logger_.accept("Human-in-the-loop: error while exporting annotations: " + ex.getMessage());
            }
        }
        if (modified) {
            ++manifestVersion;
            writeState();
            int[] count = countAnnotations();
            long[] pixels = countAnnotationPixels();
            logger_.accept("Human-in-the-loop: training set updated (" + nChanged + " sample(s) exported, " + nRemoved + " removed; " + manifest.size() + " samples, " + count[1] + " foreground objects (" + pixels[1] + " pixels) / " + count[0] + " background objects (" + pixels[0] + " pixels))" + (enoughAnnotations() ? "" : ". Not enough annotations to start training (at least " + params.getMinFgPixels() + " foreground and " + params.getMinBckPixels() + " background pixels)"));
        }
    }

    protected static String sampleName(String parentKey, CropManager.Crop c) {
        return (parentKey + "_c" + c.id).replaceAll("[^A-Za-z0-9_.\\-]", "_");
    }

    protected void removeSample(String name) {
        String f = manifest.remove(name);
        if (f != null) deleteSilently(samplesDir.resolve(f));
    }

    /**
     * Writes a training sample: channels and label image (0: not annotated, 1: background, 2: foreground, 3: contours (optional)).
     * File is written to a temporary file and then moved, so that it is never read partially.
     */
    protected void writeSample(SegmentedObject parent, CropManager.Box box, String name, Path file, List<SegmentedObject> fg, List<SegmentedObject> bck) throws IOException {
        BoundingBox pb = parent.getBounds();
        Image ref = parent.getRawImageByChannel(channels[0]);
        MutableBoundingBox cropBB = new MutableBoundingBox(pb.xMin() + box.xMin, pb.xMin() + box.xMax, pb.yMin() + box.yMin, pb.yMin() + box.yMax, ref.zMin(), ref.zMax());
        Path tmp = file.resolveSibling(file.getFileName().toString() + ".tmp");
        deleteSilently(tmp);
        IHDF5Writer writer = HDF5IO.getWriter(tmp.toFile(), false);
        try {
            ImageByte labels = null;
            for (int i = 0; i < channels.length; ++i) {
                Image raw = parent.getRawImageByChannel(channels[i]).cropWithOffset(cropBB);
                if (labels == null) labels = new ImageByte(trainer.getHITLClassesKeyword(), raw);
                HDF5IO.savePyDataset(Collections.singletonList(raw), writer, "/" + name + "/" + channelNames[i], 0, null, null, null);
            }
            for (SegmentedObject o : bck) o.getRegion().draw(labels, 1);
            for (SegmentedObject o : fg) o.getRegion().draw(labels, 2);
            if (trainer.autoContours() && !fg.isEmpty()) {
                List<Region> regions = new ArrayList<>(fg.size());
                for (int i = 0; i < fg.size(); ++i) {
                    Region r = fg.get(i).getRegion().duplicate();
                    r.setLabel(i + 1);
                    regions.add(r);
                }
                RegionPopulation pop = new RegionPopulation(regions, new SimpleImageProperties(labels));
                pop.drawContours(labels, 3, trainer.contourWidth(), trainer.contourLowConnectivity());
            }
            HDF5IO.savePyDataset(Collections.singletonList(labels), writer, "/" + name + "/" + trainer.getHITLClassesKeyword(), 0, null, null, null);
        } finally {
            writer.close();
        }
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    // -- prediction configuration --

    /**
     * Ensures that the manual segmenter of the foreground object class uses the model trained in the loop
     */
    public static final String PREVIOUS_MANUAL_SEGMENTER = "previous_manual_segmenter.json", HITL_MANUAL_SEGMENTER = "hitl_manual_segmenter.json";
    JSONObject previousManualSegmenter; // configuration of the manual segmenter before the session, restored at stop

    protected PluginParameter<ManualSegmenter> getManualSegmenterParameter() {
        Structure s = mDAO.getExperiment().getStructure(fgOC);
        return (PluginParameter<ManualSegmenter>)s.getChildren().stream()
                .filter(p -> p instanceof PluginParameter && ManualSegmenter.class.equals(((PluginParameter<?>)p).getPluginType()))
                .findFirst().orElseThrow(() -> new RuntimeException("Manual segmenter parameter not found"));
    }

    /**
     * If the previous session was not stopped properly (e.g. crash), the manual segmenter that uses the model is still set: the one set before is restored, until the model is available.
     */
    protected void recoverManualSegmenter() {
        try {
            Path prevFile = hitlDir.resolve(PREVIOUS_MANUAL_SEGMENTER);
            JSONObject prev = readJSON(prevFile);
            if (prev == null) return;
            PluginParameter<ManualSegmenter> msParam = getManualSegmenterParameter();
            if (!trainer.isHITLManualSegmenter(msParam.instantiatePlugin())) return;
            previousManualSegmenter = prev;
            restoreManualSegmenter();
        } catch (Exception e) {
            logger.error("Could not recover manual segmenter", e);
        }
    }

    /**
     * Replaces the manual segmenter of the foreground object class by the one that uses the model trained in the loop (see {@link HumanInTheLoopTrainer#getHITLManualSegmenter(ManualSegmenter, int)}).
     * The previous segmenter is saved (also in a file, in case the session is not stopped properly) and restored by {@link #restoreManualSegmenter()}.
     * The configuration of the HITL segmenter (e.g. thresholds tuned by the user) is saved at stop and re-used at next start.
     */
    protected void ensureManualSegmenter() {
        Structure s = mDAO.getExperiment().getStructure(fgOC);
        PluginParameter<ManualSegmenter> msParam = getManualSegmenterParameter();
        ManualSegmenter current = msParam.instantiatePlugin();
        Path prevFile = hitlDir.resolve(PREVIOUS_MANUAL_SEGMENTER);
        JSONObject prevFromFile = readJSON(prevFile);
        if (trainer.isHITLManualSegmenter(current) && prevFromFile != null) previousManualSegmenter = prevFromFile; // previous session was not stopped properly
        else {
            previousManualSegmenter = (JSONObject)msParam.toJSONEntry();
            writeJSON(prevFile, previousManualSegmenter);
        }
        JSONObject hitlConf = readJSON(hitlDir.resolve(HITL_MANUAL_SEGMENTER));
        if (hitlConf != null && !trainer.isHITLManualSegmenter(current)) { // re-use configuration of previous sessions
            msParam.initFromJSONEntry(hitlConf);
            current = msParam.instantiatePlugin();
        }
        boolean set = !trainer.isHITLManualSegmenter(current);
        int margin = (int)Math.round(params.getPredictionMarginFactor() * Math.max(tileX, tileY));
        s.setManualSegmenter(trainer.getHITLManualSegmenter(current, margin)); // user-defined parameters (thresholds, margin) are kept if the segmenter is already set
        // configure parameters from the model metadata, as when configuring from the DL model library
        DLModelMetadata metadata = trainer.getDLModelMetadata(hitlDir.getParent().toString()).setDLTrainer(trainer);
        MLModelFileParameter modelFile = findParameter(msParam, MLModelFileParameter.class);
        if (modelFile != null) DLMetadataConfigurable.configureParentsAndSiblings(metadata, modelFile);
        else logger.error("Model parameter not found in manual segmenter: could not configure it from metadata");
        if (!mDAO.isConfigurationReadOnly()) mDAO.storeExperiment();
        logger_.accept("Human-in-the-loop: manual segmenter of object class " + s.getName() + (set ? " has been set to use the model trained in the loop" : " configured from the model trained in the loop"));
    }

    /**
     * Restores the manual segmenter of the foreground object class that was set before the session. The configuration of the HITL segmenter is saved for next sessions
     */
    protected void restoreManualSegmenter() {
        if (previousManualSegmenter == null) return;
        try {
            PluginParameter<ManualSegmenter> msParam = getManualSegmenterParameter();
            if (trainer.isHITLManualSegmenter(msParam.instantiatePlugin())) writeJSON(hitlDir.resolve(HITL_MANUAL_SEGMENTER), (JSONObject)msParam.toJSONEntry());
            msParam.initFromJSONEntry(previousManualSegmenter);
            if (!mDAO.isConfigurationReadOnly()) mDAO.storeExperiment();
            deleteSilently(hitlDir.resolve(PREVIOUS_MANUAL_SEGMENTER));
            logger_.accept("Human-in-the-loop: manual segmenter of object class " + mDAO.getExperiment().getStructure(fgOC).getName() + " restored");
        } catch (Exception e) {
            logger.error("Could not restore manual segmenter", e);
            logger_.accept("Human-in-the-loop: could not restore manual segmenter: " + e.getMessage() + ". Its previous configuration is in " + hitlDir.resolve(PREVIOUS_MANUAL_SEGMENTER));
            return;
        }
        previousManualSegmenter = null;
    }

    protected static <P extends Parameter> P findParameter(Parameter root, Class<P> clazz) {
        if (clazz.isInstance(root)) return (P)root;
        if (root instanceof ContainerParameter) {
            for (Object c : ((ContainerParameter<?, ?>)root).getChildren()) {
                P res = findParameter((Parameter)c, clazz);
                if (res != null) return res;
            }
        }
        return null;
    }

    // -- state --

    protected void writeConfiguration() {
        JSONObject conf = params.getPythonConfiguration();
        conf.put("channel_names", JSONUtils.toJSONArray(channelNames));
        conf.put("classes_name", trainer.getHITLClassesKeyword());
        conf.put("n_classes", trainer.autoContours() ? 3 : 2);
        writeJSON(hitlDir.resolve(CONFIG), conf);
    }

    protected synchronized void writeState() {
        JSONObject m = new JSONObject();
        m.put("version", manifestVersion);
        m.put("samples", new JSONObject(manifest));
        int[] count = countAnnotations();
        m.put("n_background", count[0]);
        m.put("n_foreground", count[1]);
        long[] pixels = countAnnotationPixels();
        m.put("n_background_pixels", pixels[0]);
        m.put("n_foreground_pixels", pixels[1]);
        m.put("enough_annotations", enoughAnnotations());
        writeJSON(samplesDir.resolve(MANIFEST), m);
        writeJSON(hitlDir.resolve(CROPS), cropManager.toJSON());
        writeExported();
        relayHitlDir();
    }

    /**
     * Annotation counts (and thus whether training can start) are read by the training process from the manifest, that is re-loaded when its version changes: the manifest is re-written with a new version if its counts are outdated (e.g. selections modified while the session was not running)
     */
    /**
     * Compares current annotations with annotations at last export: added / modified objects and removed objects are set as pending
     * @return number of added, modified and removed objects
     */
    protected synchronized int[] diffWithExported(Map<String, Exported> previous) {
        exported.clear();
        int added = 0, modified = 0, removed = 0;
        Set<String> currentIds = new HashSet<>();
        for (Selection s : new Selection[]{getFgSelection(), getBckSelection()}) {
            for (String pos : s.getAllPositions()) {
                List<SegmentedObject> objects = s.getElements(pos);
                if (objects == null) continue;
                for (SegmentedObject o : objects) {
                    if (o == null) continue;
                    String id = exportKey(o);
                    currentIds.add(id);
                    Exported e = previous.get(id);
                    if (e != null && e.signature.equals(getSignature(o))) {
                        exported.put(id, e);
                        continue;
                    }
                    if (e == null) ++added;
                    else {
                        ++modified;
                        addPendingRemoved(e);
                    }
                    addPending(Collections.singletonList(o), false);
                }
            }
        }
        for (Map.Entry<String, Exported> e : previous.entrySet()) {
            if (currentIds.contains(e.getKey())) continue;
            ++removed;
            addPendingRemoved(e.getValue());
        }
        return new int[]{added, modified, removed};
    }

    protected void addPendingRemoved(Exported e) {
        SegmentedObject parent = getParentObject(e.position, e.parent);
        if (parent != null) pending.computeIfAbsent(getParentKey(parent), k -> new Pending(parent)).removed.add(e.box);
    }

    protected SegmentedObject getParentObject(String position, String indices) {
        try {
            Selection tmp = new Selection("tmp", parentOC, mDAO);
            tmp.addElementString(position, indices);
            List<SegmentedObject> l = tmp.getElements(position);
            return l == null || l.isEmpty() ? null : l.get(0);
        } catch (Exception ex) {
            logger.debug("parent not found: {} {}", position, indices);
            return null;
        }
    }

    protected Map<String, Exported> loadExported() {
        JSONObject o = readJSON(hitlDir.resolve(EXPORTED));
        if (o == null) return null;
        Map<String, Exported> res = new HashMap<>();
        o.forEach((k, v) -> res.put((String)k, Exported.fromJSON((JSONObject)v)));
        return res;
    }

    protected synchronized void writeExported() {
        JSONObject o = new JSONObject();
        exported.forEach((k, v) -> o.put(k, v.toJSON()));
        writeJSON(hitlDir.resolve(EXPORTED), o);
    }

    protected synchronized void refreshManifestCounts() {
        JSONObject m = readJSON(samplesDir.resolve(MANIFEST));
        int[] count = countAnnotations();
        boolean upToDate = m != null && ((Number)m.getOrDefault("n_background", -1)).intValue() == count[0] && ((Number)m.getOrDefault("n_foreground", -1)).intValue() == count[1] && Boolean.valueOf(enoughAnnotations()).equals(m.get("enough_annotations"))
                && ((Number)m.getOrDefault("n_background_pixels", -1)).longValue() == countAnnotationPixels()[0] && ((Number)m.getOrDefault("n_foreground_pixels", -1)).longValue() == countAnnotationPixels()[1];
        if (upToDate) return;
        ++manifestVersion;
        writeState();
    }

    protected void loadState() {
        JSONObject crops = readJSON(hitlDir.resolve(CROPS));
        if (crops != null) cropManager.initFromJSON(crops);
        JSONObject m = readJSON(samplesDir.resolve(MANIFEST));
        manifest.clear();
        if (m != null) {
            manifestVersion = ((Number)m.getOrDefault("version", 0)).intValue();
            Map<?, ?> samples = (Map<?, ?>)m.get("samples");
            if (samples != null) samples.forEach((k, v) -> manifest.put((String)k, (String)v));
        }
    }

    protected void clearSampleDir() {
        File[] files = samplesDir.toFile().listFiles();
        if (files != null) for (File f : files) if (f.getName().endsWith(".h5") || f.getName().endsWith(".tmp")) f.delete();
    }

    /**
     * @return status written by the training process, or null
     */
    public JSONObject getStatus() {
        return readJSON(hitlDir.resolve(STATUS));
    }

    public void sendCommand(String command) {
        JSONObject o = new JSONObject();
        o.put("command", command);
        o.put("time", System.currentTimeMillis());
        writeJSON(hitlDir.resolve(CONTROL), o);
        relayHitlDir();
    }

    protected static void writeJSON(Path path, JSONObject o) {
        Path tmp = path.resolveSibling(path.getFileName().toString() + ".tmp");
        FileIO.writeToFile(tmp.toString(), Collections.singletonList(o), (JSONObject jo) -> jo.toJSONString());
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            logger.error("Could not write: " + path, e);
        }
    }

    protected static JSONObject readJSON(Path path) {
        if (!Files.exists(path)) return null;
        try {
            List<String> lines = FileIO.readFromFile(path.toString(), s -> s, null);
            if (lines.isEmpty()) return null;
            return JSONUtils.parse(String.join("\n", lines));
        } catch (Exception e) {
            logger.debug("could not read: {}", path);
            return null;
        }
    }

    protected static void deleteSilently(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException e) { }
    }
}
