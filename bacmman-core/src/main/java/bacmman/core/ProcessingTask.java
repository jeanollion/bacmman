/* 
 * Copyright (C) 2018 Jean Ollion
 *
 * This File is part of BACMMAN
 *
 * BACMMAN is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * BACMMAN is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with BACMMAN.  If not, see <http://www.gnu.org/licenses/>.
 */
package bacmman.core;

import bacmman.configuration.experiment.PreProcessingChain;
import bacmman.configuration.parameters.*;
import bacmman.data_structure.Processor;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.Selection;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.data_structure.MasterDAOFactory;
import bacmman.data_structure.dao.SelectionDAO;
import bacmman.image.BoundingBox;
import bacmman.image.SimpleBoundingBox;
import bacmman.measurement.MeasurementExtractor;
import bacmman.measurement.MeasurementKeyObject;
import bacmman.plugins.DLEngine;
import bacmman.plugins.FeatureExtractor;
import bacmman.plugins.Transformation;
import bacmman.ui.logger.ExperimentSearchUtils;
import bacmman.ui.logger.FileProgressLogger;
import bacmman.ui.logger.MultiProgressDisplay;
import bacmman.ui.logger.ProgressDisplay;

import bacmman.data_structure.Processor.MEASUREMENT_MODE;
import static bacmman.data_structure.Processor.deleteObjects;
import static bacmman.data_structure.Processor.executeProcessingScheme;
import static bacmman.data_structure.Processor.getOrCreateRootTrack;

import java.awt.*;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import bacmman.data_structure.DiskBackedImageManagerProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.List;
import java.util.function.*;

import bacmman.utils.*;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 *
 * @author Jean Ollion
 */
public class ProcessingTask extends AbstractTask<ProcessingTask> {
        private static final Logger logger = LoggerFactory.getLogger(ProcessingTask.class);
        boolean preProcess, segmentAndTrack, trackOnly, measurements;
        MEASUREMENT_MODE measurementMode = MEASUREMENT_MODE.ERASE_ALL;
        List<Integer> positions;
        int[] structures;
        double preProcessingMemoryThreshold = 0.5;
        double cleanMemoryProportionThld = 0.25; // if memory is over this thld after a task item is performed, cleans memory
        String selectionName;



        @Override
        public JSONObject toJSONEntry() {
            JSONObject res=  new JSONObject();
            if (this.dir!=null) res.put("dir", dir.replace(java.io.File.separatorChar, '/')); // portable path
            if (preProcess) res.put("preProcess", preProcess);
            if (segmentAndTrack) res.put("segmentAndTrack", segmentAndTrack);
            if (trackOnly) res.put("trackOnly", trackOnly);
            if (measurements) {
                res.put("measurements", measurements);
                res.put("measurementMode", measurementMode.toString());
            }
            if (positions!=null) res.put("positions", JSONUtils.toJSONArray(positions));
            if (structures!=null) res.put("structures", JSONUtils.toJSONArray(structures));
            if (selectionName!=null) res.put("selection", selectionName);
            return res;
        }

        public ProcessingTask duplicate() {
            ProcessingTask t = new ProcessingTask();
            t.initFromJSONEntry(toJSONEntry());
            return t;
        }

        public void initFromJSONEntry(JSONObject data) {
            if (data==null) return;
            if (data.containsKey("dir")) {
                dir = (String)data.get("dir");
                if (!new File(dir).exists()) dir=null;
            }
            this.preProcess = (Boolean)data.getOrDefault("preProcess", false);
            this.segmentAndTrack = (Boolean)data.getOrDefault("segmentAndTrack", false);
            this.trackOnly = (Boolean)data.getOrDefault("trackOnly", false);
            this.measurements = (Boolean)data.getOrDefault("measurements", false);
            this.measurementMode = MEASUREMENT_MODE.valueOf((String)data.getOrDefault("measurementMode", MEASUREMENT_MODE.ERASE_ALL.toString()));
            if (data.containsKey("selection")) selectionName = (String)data.get("selection");
            if (data.containsKey("positions")) positions = JSONUtils.fromIntArrayToList((JSONArray)data.get("positions"));
            if (data.containsKey("structures")) structures = JSONUtils.fromIntArray((JSONArray)data.get("structures"));
            return;
        }

    @Override
    public int hashCode() {
        int hash = 5;
        hash = 59 * hash + Objects.hashCode(this.dir);
        hash = 59 * hash + (this.preProcess ? 1 : 0);
        hash = 59 * hash + (this.segmentAndTrack ? 1 : 0);
        hash = 59 * hash + (this.trackOnly ? 1 : 0);
        hash = 59 * hash + (this.measurements ? 1 : 0);
        if (selectionName!=null) hash = 59 * hash + selectionName.hashCode();
        hash = 59 * hash + Objects.hashCode(this.positions);
        hash = 59 * hash + Arrays.hashCode(this.structures);
        return hash;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (obj == null) {
            return false;
        }
        if (getClass() != obj.getClass()) {
            return false;
        }
        final ProcessingTask other = (ProcessingTask) obj;
        if (this.preProcess != other.preProcess) {
            return false;
        }
        if (this.segmentAndTrack != other.segmentAndTrack) {
            return false;
        }
        if (this.trackOnly != other.trackOnly) {
            return false;
        }
        if (this.measurements != other.measurements) {
            return false;
        }
        if (!Objects.equals(this.dir, other.dir)) {
            return false;
        }
        if (!Objects.equals(this.positions, other.positions)) {
            return false;
        }
        if (!Arrays.equals(this.structures, other.structures)) {
            return false;
        }
        if (!Objects.equals(this.selectionName, other.selectionName)) {
            return false;
        }
        return true;
    }

    public ProcessingTask() {
        super();
    }
    public ProcessingTask(MasterDAO db) {
        super(db);
    }

    public ProcessingTask(String dir) {
        this();
        setDir(dir);
    }

    public ProcessingTask(String dbName, String dir) {
        super(dbName, dir);
    }


    public ProcessingTask setActions(boolean preProcess, boolean segment, boolean track, boolean measurements) {
        this.preProcess=preProcess;
        this.segmentAndTrack=segment;
        if (segmentAndTrack) trackOnly = false;
        else trackOnly = track;
        this.measurements=measurements;
        return this;
    }


    public ProcessingTask setMeasurementMode(MEASUREMENT_MODE mode) {
        this.measurementMode=mode;
        return this;
    }
    public boolean hasProcessingAction() {
        return preProcess || segmentAndTrack || trackOnly || measurements;
    }

    public boolean isPreProcess() {
        return preProcess;
    }

    public boolean isSegmentAndTrack() {
        return segmentAndTrack;
    }

    public boolean isTrackOnly() {
        return trackOnly;
    }

    public boolean isMeasurements() {
        return measurements;
    }



    public ProcessingTask setPositions(int... positions) {
        if (positions!=null && positions.length>0) this.positions=Utils.toList(positions);
        return this;
    }
    public ProcessingTask unsetPositions(int... positions) {
        initDB();
        if (this.positions==null) this.positions=Utils.toList(ArrayUtil.generateIntegerArray(db.getExperiment().getPositionCount()));
        for (int p : positions) this.positions.remove((Integer)p);
        logger.debug("positions: {} ({})", this.positions, Utils.transform(this.positions, i->db.getExperiment().getPositionsAsString()[i]));
        return this;
    }


    public ProcessingTask setPositions(String... positions) {
        if (positions!=null && positions.length>0) {
            boolean initDB = db==null;
            if (initDB) initDB();
            this.positions=new ArrayList<>(positions.length);
            for (int i = 0; i<positions.length; ++i) this.positions.add(db.getExperiment().getPositionIdx(positions[i]));
            if (initDB) {  // only set to null if no db was set before, to be able to run on GUI db without lock issues
                db.unlockConfiguration();
                db.unlockPositions();
                db.clearCache(true, true, true);
                clearSelections();
                db=null;
            };
        }
        return this;
    }

    public ProcessingTask setStructures(int... structures) {
        this.structures=structures;
        Arrays.sort(structures);
        return this;
    }
    public ProcessingTask setSelection(String selectionName) {
        this.selectionName = selectionName;
        return this;
    }


    private void ensurePositionAndObjectClasses(boolean positions, boolean structures) {
        if ((!positions || this.positions!=null) && (!structures || this.structures!=null)) return;
        initDB();
        if (positions && this.positions==null) this.positions = Utils.toList(ArrayUtil.generateIntegerArray(db.getExperiment().getPositionCount()));
        if (structures && this.structures==null) this.structures = ArrayUtil.generateIntegerArray(db.getExperiment().getStructureCount());
    }

    public boolean isValid() {
        initDB(); // read only by default
        String dbName = db.getDBName();
        Map<String, MLModelFileParameter> dlModelToDownload= new HashMap<>();
        Consumer<List<MLModelFileParameter>> analyzeDLModelFP = l -> l.stream()
                .filter(mfp -> {
                    try {
                        return mfp.needsToDownloadModel();
                    } catch (IOException e) {
                        errors.addExceptions(new Pair<>(mfp.getName(), e));
                        return false;
                    }
                })
                .forEach(m -> dlModelToDownload.put(m.getModelFilePath(), m));
        // DL engines that cannot run on this computer (e.g. not enough disk space to install them): message -> issue
        Map<String, DLEngine.InstallationIssue> dlEngineIssues = new LinkedHashMap<>();
        // engines used by the task that run on a GPU: "engine name (step)" -> GPUs
        Map<String, int[]> gpuEnginesKeepingMemory = new LinkedHashMap<>(), otherGPUEngines = new LinkedHashMap<>();
        BiConsumer<Parameter, String> analyzeDLEngines = (container, step) -> {
            for (PluginParameter<?> pp : ParameterUtils.getParameterByClass(container, PluginParameter.class, true)) {
                if (!DLEngine.class.isAssignableFrom(pp.getPluginType()) || !pp.isOnePluginSet()) continue;
                try {
                    DLEngine engine = (DLEngine) pp.instantiatePlugin();
                    if (engine == null) continue;
                    DLEngine.InstallationIssue issue = engine.checkInstallation();
                    if (issue != null) dlEngineIssues.putIfAbsent(issue.message, issue);
                    DLEngine effective = engine.getEffectiveEngine(); // e.g. engine chosen as default
                    int[] gpus = effective.getGPUs();
                    if (gpus != null && IntStream.of(gpus).anyMatch(g -> g >= 0)) {
                        String label = effective.getClass().getSimpleName() + (effective != engine ? " (default engine)" : "") + " (" + step + ")";
                        (effective.keepsGPUMemory() ? gpuEnginesKeepingMemory : otherGPUEngines).putIfAbsent(label, gpus);
                    }
                } catch (RuntimeException e) {
                    logger.debug("could not check DL engine: {}", pp, e);
                }
            }
        };
        if (db.getExperiment()==null) {
            errors.addExceptions(new Pair(dbName, new Exception("DB: "+ dbName+ " not found")));
            printErrors();
            return false;
        }
        if (structures!=null) checkArray(structures, 0, db.getExperiment().getStructureCount(), "Invalid structure: ");
        if (positions!=null) checkArray(positions, db.getExperiment().getPositionCount(), "Invalid position: ");
        if (preProcess) { // compare pre processing to template
            ensurePositionAndObjectClasses(true, false);
            PreProcessingChain template = db.getExperiment().getPreProcessingTemplate();
            List<Integer> posWithDifferentPP = positions.stream().filter(p -> !template.getTransformations().sameContent(db.getExperiment().getPosition(p).getPreProcessingChain().getTransformations())).collect(Collectors.toList());
            if (!posWithDifferentPP.isEmpty()) publish("Warning: the pre-processing pipeline of the following position differs from template: "+Utils.toStringArrayShort(posWithDifferentPP));
        }
        if (selectionName!=null) {
            if (preProcess) errors.addExceptions(new Pair(dbName, new Exception("Invalid action to run with selection")));
            else {
                Selection sel = db.getSelectionDAO().getOrCreate(selectionName, false);
                if (sel.isEmpty()) errors.addExceptions(new Pair<>(dbName, new Exception("Empty selection")));
                else {
                    int selObjectClass = sel.getObjectClassIdx();
                    if (segmentAndTrack || trackOnly) { // check that parent object class of all object class is selection object class
                        if (structures == null)
                            errors.addExceptions(new Pair<>(dbName, new Exception("One of the object class is not direct children of selection object class")));
                        else {
                            for (int objectClass : structures) {
                                if (!db.getExperiment().experimentStructure.isDirectChildOf(selObjectClass, objectClass))
                                    errors.addExceptions(new Pair<>(dbName, new Exception("One of the object class is not direct children of selection object class")));
                            }
                        }
                    }
                }
            }
        }
        if (!measurements && !preProcess && !segmentAndTrack && ! trackOnly) errors.addExceptions(new Pair(dbName, new Exception("No action to run!")));
        // check parametrization
        if (preProcess) {
            ensurePositionAndObjectClasses(true, false);
            for (int p : positions) {
                if (!db.getExperiment().getPosition(p).isValid()) errors.addExceptions(new Pair<>(dbName, new Exception("Configuration error @ Position: "+ db.getExperiment().getPosition(p).getName())));
                // check dl model is on disk
                List<MLModelFileParameter> dlModelFP = ParameterUtils.getParameterByClass(db.getExperiment().getPosition(p), MLModelFileParameter.class, true);
                analyzeDLModelFP.accept(dlModelFP);
                analyzeDLEngines.accept(db.getExperiment().getPosition(p), "pre-processing");
            }
        }
        if (segmentAndTrack || trackOnly) {
            ensurePositionAndObjectClasses(false, true);
            for (int s : structures) {
                if (!db.getExperiment().getStructure(s).isValid()) errors.addExceptions(new Pair<>(dbName, new Exception("Configuration error @ Object Class: "+ db.getExperiment().getStructure(s).getName())));
                List<MLModelFileParameter> dlModelFP = ParameterUtils.getParameterByClass(db.getExperiment().getStructure(s), MLModelFileParameter.class, true);
                analyzeDLModelFP.accept(dlModelFP);
                analyzeDLEngines.accept(db.getExperiment().getStructure(s), "object class " + db.getExperiment().getStructure(s).getName());
            }
        }
        if (measurements) {
            if (!db.getExperiment().getMeasurements().isValid()) errors.addExceptions(new Pair<>(dbName, new Exception("Configuration error @ Measurements: ")));
            analyzeDLEngines.accept(db.getExperiment().getMeasurements(), "measurements");
        }
        // engines whose GPU memory is kept until BACMMAN is closed (TF2Engine), together with engines that release it, on the same GPU
        List<String> keeping = new ArrayList<>(), releasing = new ArrayList<>();
        gpuEnginesKeepingMemory.forEach((k, kg) -> otherGPUEngines.forEach((o, og) -> {
            if (IntStream.of(kg).filter(g -> g >= 0).anyMatch(g -> IntStream.of(og).anyMatch(g2 -> g2 == g))) {
                if (!keeping.contains(k)) keeping.add(k);
                if (!releasing.contains(o)) releasing.add(o);
            }
        }));
        if (!keeping.isEmpty()) {
            String message = "Risk of running out of GPU memory: this task uses " + String.join(", ", keeping) + " and " + String.join(", ", releasing) + " on the same GPU. "
                    + "TF2Engine runs inside BACMMAN and keeps the GPU memory it has used until BACMMAN is closed: the other engines may then lack GPU memory, and fail from the second position on. "
                    + "To avoid it, use the same kind of engine for all modules (e.g. UnixEngine or DockerEngine everywhere, or TF2Engine everywhere), or run TF2Engine on another GPU (menu Option > Tensorflow Options) than the other engines (Option > Python Engine Options, Option > Docker Options).";
            dlEngineIssues.putIfAbsent(message, new DLEngine.InstallationIssue(false, message));
        }
        dlEngineIssues.values().stream().filter(i -> i.error).forEach(i -> errors.addExceptions(new Pair<>(dbName, new Exception(i.message))));
        for (Pair<String, Throwable> e : errors.getExceptions()) publish("Invalid Task Error @"+e.key+" "+(e.value==null?"null":e.value.toString()));
        if (errors.isEmpty()) { // warnings: in the GUI, the user can cancel
            for (DLEngine.InstallationIssue warning : dlEngineIssues.values()) {
                if (warning.error) continue;
                publish("Warning: " + warning.message);
                if (ui != null && ui.isGUI() && !Utils.promptBoolean(warning.message.replace(". ", ".\n") + "\n\nRun the task anyway?", ui instanceof Component ? (Component) ui : null)) {
                    errors.addExceptions(new Pair<>(dbName, new Exception("Task cancelled: " + warning.message)));
                    break;
                }
            }
        }

        if (!dlModelToDownload.isEmpty()) {
            StringBuilder question = new StringBuilder();
            if (ui.isGUI()) {
                question.append("DL Model need to be downloaded:");
                dlModelToDownload.forEach((path, dlModelFP) -> {
                    try {
                        dlModelFP.getLargeFileGist();
                        question.append('\n').append(path).append(" (").append(String.format("%.2f", dlModelFP.getLargeFileGist().getSizeMb())).append("Mb)");
                    } catch (Exception e) {
                        errors.addExceptions(new Pair<>("ModelFile:"+path, e));
                    }
                });
                question.append('\n').append("Proceed ? ");
            }
            boolean download = !ui.isGUI() || Utils.promptBoolean(question.toString(), ui instanceof Component ? (Component) ui : null);
            if (download) {
                dlModelToDownload.forEach( (path, dlModelFP) -> {
                    try{if (ui!=null) ui.setMessage("Downloading: "+path + " ("+ String.format("%.2f", dlModelFP.getLargeFileGist().getSizeMb()) + ')' );}catch(IOException e){}
                    try {
                        dlModelFP.getModelFile();
                    } catch (IOException e) {
                        errors.addExceptions(new Pair<>("Task validity check", e));
                    }
                } );
            } else {
                errors.addExceptions(new Pair<>("Task validity check", new IOException("Missing dl model files")));
            }
        }
        logger.info("task : {}, isValid: {}, config read only {} own db: {}", dbName, errors.isEmpty(), db.isConfigurationReadOnly(), ownDB);
        return errors.isEmpty();
    }

    private void checkArray(int[] array, int minValueIncl, int maxValueExcl, String message) {
        if (array.length==0) return;
        if (array[ArrayUtil.max(array)]>=maxValueExcl) errors.addExceptions(new Pair<>(getDBName(), new IllegalArgumentException(message + array[ArrayUtil.max(array)]+ " not found, max value: "+maxValueExcl)));
        if (array[ArrayUtil.min(array)]<minValueIncl) errors.addExceptions(new Pair<>(getDBName(), new IllegalArgumentException(message + array[ArrayUtil.min(array)]+ " not found")));
    }
    private void checkArray(List<Integer> array, int maxValue, String message) {
        if (array==null || array.isEmpty()) {
            errors.addExceptions(new Pair<>(getDBName(), new IllegalArgumentException(message)));
            return;
        }
        if (Collections.max(array)>=maxValue) errors.addExceptions(new Pair<>(getDBName(), new IllegalArgumentException(message + Collections.max(array)+ " not found, max value: "+maxValue)));
        if (Collections.min(array)<0) errors.addExceptions(new Pair<>(getDBName(), new IllegalArgumentException(message + Collections.min(array)+ " not found")));
    }

    @Override
    public int countSubtasks() {
        initDB();
        ensurePositionAndObjectClasses(true, true);

        Selection selection = selectionName==null ? null : db.getSelectionDAO().getOrCreate(selectionName, false);
        Predicate<String> selFilter = selectionName==null ? p->true : p->selection.getAllPositions().contains(p);
        Function<Integer, String> posIdxNameMapper = pIdx -> db.getExperiment().getPosition(pIdx).getName();
        int positionsToProcess = (int)positions.stream().map(posIdxNameMapper).filter(selFilter).count();

        int count=0;
        // preProcess:
        if (preProcess) count += positionsToProcess;
        if (this.segmentAndTrack || this.trackOnly) count += positionsToProcess * structures.length;
        if (this.measurements) {
            int nCallOC = db.getExperiment().getMeasurementsByCallStructureIdx().size();
            count += positionsToProcess * (nCallOC+1); // +1 for upsert
        }

        return count;
    }

    public void setPreprocessingMemoryThreshold(double preProcessingMemoryThreshold) {
        this.preProcessingMemoryThreshold=preProcessingMemoryThreshold;
    }

    public void runTask() {
        //if (ui!=null) ui.setRunning(true);
        publish("Run task: "+this.toString());
        initDB();
        logger.debug("configuration read only: {}", db.isConfigurationReadOnly());
        Core.freeDisplayMemory();
        publishMemoryUsage("Before processing");
        this.ensurePositionAndObjectClasses(true, true);
        Function<Integer, String> posIdxNameMapper = pIdx -> db.getExperiment().getPosition(pIdx).getName();
        Selection selection = selectionName==null ? null : db.getSelectionDAO().getOrCreate(selectionName, false);
        Predicate<String> selFilter = selectionName==null ? p->true : p->selection.getAllPositions().contains(p);
        List<String> positionsToProcess = positions.stream().map(posIdxNameMapper).filter(selFilter).collect(Collectors.toList());
        boolean processing = preProcess || segmentAndTrack || trackOnly || measurements;
        db.lockPositions(positionsToProcess.toArray(new String[0]));
        // check that all position to be processed are effectively locked
        if (processing) {
            List<String> readOnlyPos = positionsToProcess.stream().filter(p -> db.getDao(p).isReadOnly()).collect(Collectors.toList());
            logger.debug("locked positions: {} / {}", positionsToProcess.size() - readOnlyPos.size(), positionsToProcess.size());
            if (!readOnlyPos.isEmpty()) {
                ui.setMessage("Some positions could not be locked and will not be processed: " + readOnlyPos);
                for (String p : readOnlyPos)
                    errors.addExceptions(new Pair<>(p, new RuntimeException("Locked position. Already used by another process?")));
                positionsToProcess.removeAll(readOnlyPos);
            }
        }
        boolean needToDeleteObjects = preProcess || segmentAndTrack;
        boolean deleteAll =  needToDeleteObjects && selection==null && structures.length==db.getExperiment().getStructureCount() && positionsToProcess.size()==db.getExperiment().getPositionCount();
        boolean canDeleteAll = IntStream.range(0, db.getExperiment().getStructureCount()).mapToObj(db.getExperiment()::getStructure).allMatch(s -> s.getProcessingPipelineParameter().isOnePluginSet());
        if (deleteAll) {
            if (canDeleteAll) {
                publish("deleting objects...");
                db.deleteAllObjects();
            }
        }
        boolean deleteAllPosition = needToDeleteObjects && selection==null && structures.length==db.getExperiment().getStructureCount() && !deleteAll && canDeleteAll;
        logger.info("Run task: db: {} preProcess: {}, segmentAndTrack: {}, trackOnly: {}, runMeasurements: {}, need to delete objects: {}, delete all: {}, delete all by field: {}", getDBName(), preProcess, segmentAndTrack, trackOnly, measurements, needToDeleteObjects, deleteAll, deleteAllPosition);
        if (this.progress==null) {
            this.progress = new ProgressTracker(ui);
            this.progress.setTaskNumber(this.countSubtasks());
        }
        publish("number of subtasks: "+countSubtasks());
        if (processing) {
            try {
                for (int pIdx = 0; pIdx < positionsToProcess.size(); ++pIdx) {
                    String position = positionsToProcess.get(pIdx);
                    if (Core.isStopRequested()) { // stops between positions, so that no position is partially processed
                        publish("Stopped by user: "+(positionsToProcess.size()-pIdx)+" position(s) not processed: "+positionsToProcess.subList(pIdx, positionsToProcess.size()));
                        break;
                    }
                    try {
                        process(position, deleteAllPosition, selection, preProcessingMemoryThreshold);
                    } catch (Core.StopException e) {
                        publish("Stopped by user during position "+position+": "+(stopState==null ? "" : stopState));
                        if (pIdx+1 < positionsToProcess.size()) publish("Positions not processed: "+positionsToProcess.subList(pIdx+1, positionsToProcess.size()));
                        break;
                    } catch (MultipleException e) {
                        errors.addExceptions(e.getExceptions());
                    } catch (Throwable e) {
                        errors.addExceptions(new Pair("Error while processing: db: " + db.getDBName() + " pos: " + position, e));
                    } finally {
                        db.getExperiment().getPosition(position).freeMemoryImages(true, true);
                        db.getExperiment().getDLengineProvider().closeAllEngines();
                        Core.clearDiskBackedImageManagers();
                        db.clearCache(position);
                        if (db.getSelectionDAO() != null) db.getSelectionDAO().clearCache();
                        clearSelections();
                        Core.freeDisplayMemory();
                        System.gc();
                        publishMemoryUsage("After clearing cache");
                    }
                }
            } catch (Throwable t) {
                publish("Error While Processing Positions");
                publishError(t);
                publishErrors();
            } finally {
                logger.debug("closing engines...");
                db.getExperiment().getDLengineProvider().closeAllEngines();
                logger.debug("engines closed!");
                logger.debug("clearing disk backed image manager...");
                Core.clearDiskBackedImageManagers();
                logger.debug("disk backed image manager cleared!");
                String outputImageDir = db.getExperiment().getOutputImageDirectory();
                if (outputImageDir != null && Core.getCore().getDockerGateway() != null) Core.getCore().getDockerGateway().removeEmptyDataDirectory(Paths.get(outputImageDir));
                if (outputImageDir != null) DiskBackedImageManagerProvider.removeEmptyTempDirectories(Paths.get(outputImageDir), Arrays.asList(db.getExperiment().getPositionsAsString()));
            }
        }


        if (ownDB) {
            db.unlockPositions(); // all positions: positions outside positionsToProcess may have been opened (e.g. selections), and are locked by this DB
            db.unlockConfiguration();
            db.clearCache(true, true, true);
            db=null;
        } else {
            logger.debug("clearing cache...");
            for (String position:positionsToProcess) db.clearCache(position);
            logger.debug("cache cleared...");
        }
        clearSelections();
    }


    private String stopState; // state of the position if processing is stopped during the current step

    private void process(String position, boolean deleteAllPosition, Selection selection, double preProcessingMemoryThreshold) {
        stopState = null;
        publish("Dataset" + getDBName()+ " Position: "+position);
        String positionLabel = "Position #"+db.getExperiment().getPositionIdx(position); // progress messages: index is shorter than name
        logger.debug("position: {} delete all position: {}", position, deleteAllPosition);
        if (deleteAllPosition) db.getDao(position).erase();
        boolean ok = true;
        if (preProcess) {
            publish("Pre-Processing...");
            setProgressMessage(positionLabel+" · Pre-Processing");
            logger.info("Pre-Processing: DB: {}, Position: {}", getDBName(), position);
            try {
                stopState = "pre-processing was interrupted: the position has no pre-processed images and no objects (pre-processing must be run again)";
                Processor.preProcessImages(db.getExperiment().getPosition(position), db.getDao(position), !deleteAllPosition, preProcessingMemoryThreshold, this);
                boolean createRoot = true; //segmentAndTrack || trackOnly || generateTrackImages;
                if (createRoot) Processor.getOrCreateRootTrack(db.getDao(position)); // will set opened pre-processed images to root -> no need to open them once again in further steps
            } catch (Core.StopException e) { // clean state: no partial pre-processed images
                if (db.getExperiment().getPosition(position).inputImagesInstantiated()) db.getExperiment().getPosition(position).getInputImages().deleteFromDAO();
                throw e;
            } catch (IOException e) {
                if (db.getExperiment().getPosition(position).inputImagesInstantiated()) db.getExperiment().getPosition(position).getInputImages().deleteFromDAO(); // erase pre-processed images that where temporarily saved
                throw new RuntimeException(e);
            } finally {
                db.getExperiment().getPosition(position).freeMemoryImages(true, true);
                System.gc();
                incrementProgress();
                publishMemoryUsage("After PreProcessing:");
            }

        }
        
        if (ok && (segmentAndTrack || trackOnly)) {
            publish("Processing...");
            if (selection==null) {
                int[] structuresToDelete = IntStream.of(structures).filter(s -> db.getExperiment().getStructure(s).getProcessingPipelineParameter().isOnePluginSet()).toArray();
                deleteObjects(db.getDao(position), structuresToDelete);
            }
            List<SegmentedObject> root = null;
            try {
                root = getOrCreateRootTrack(db.getDao(position));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
            for (int sIdx = 0; sIdx<structures.length; ++sIdx) { // TODO take code from processor
                int s = structures[sIdx];
                String ocNames = IntStream.of(structures).skip(sIdx).mapToObj(oc -> db.getExperiment().getStructure(oc).getName()).collect(Collectors.joining(", "));
                stopState = trackOnly ? "tracking of object class(es): "+ocNames+" was not done: their tracking links are unchanged"
                        : "processing of object class(es): "+ocNames+" was not done: they have no objects in this position (processing must be run again)";
                publish("Processing object class: "+s);
                setProgressMessage(positionLabel+" · "+(trackOnly ? "Tracking" : "Processing")+" of: "+db.getExperiment().getStructure(s).getName());
                try {
                    executeProcessingScheme(root, s, trackOnly, selection!=null, selection, this);
                } catch (Core.StopException e) {
                    throw e;
                } catch (MultipleException e) {
                    ok = false;
                    errors.addExceptions(e.getExceptions());
                } catch (Throwable e) {
                    ok = false;
                    errors.addExceptions(new Pair<>("Error while processing: db: "+db.getDBName()+" pos: "+position+" structure: "+s, e));
                }
                incrementProgress();
                //db.getDao(position).applyOnAllOpenedObjects(o->{if (o.hasRegion()) o.getRegion().clearVoxels();}); // possible memory leak at this stage : list of voxels of big objects -> no necessary for further processing.
                // TODO : when no more processing with direct parent as root: get all images of direct root children & remove images from root
                // free memory of disk-backed images (raw images, predictions...) after each object class, so that the next object class starts with the memory used by objects only. Images are re-opened if they are needed again
                try {
                    Core.freeDiskManagersMemory();
                } catch (IOException e) {
                    this.errors.addExceptions(new Pair<>("Task level", e));
                    ok = false;
                }
                System.gc();
                publishMemoryUsage("After Processing structure:"+s);
                if (Utils.getMemoryUsageProportion() > cleanMemoryProportionThld) { // for heavy tasks: intermediate free memory
                    try {
                        Core.freeDiskManagersMemory();
                    } catch (IOException e) {
                        this.errors.addExceptions(new Pair<>("Task level", e));
                        ok = false;
                    }
                    try { Thread.sleep(10000); } catch (InterruptedException e) { }
                    if (Utils.getMemoryUsageProportion() > cleanMemoryProportionThld) {
                        db.getDao(position).clearCache();
                        System.gc();
                        try { Thread.sleep(10000); } catch (InterruptedException e) { }
                    }
                    if (Utils.getMemoryUsageProportion() > cleanMemoryProportionThld) {
                        db.clearCache(position);
                        System.gc();
                        try { Thread.sleep(10000); } catch (InterruptedException e) { }
                    }
                    if (Utils.getMemoryUsageProportion() > cleanMemoryProportionThld) {
                        db.getExperiment().getDLengineProvider().closeAllEngines();
                        System.gc();
                        try { Thread.sleep(10000); } catch (InterruptedException e) { }
                    }
                }
                if (!ok) break;
            }
            publishMemoryUsage("After Processing:");
        }
        
        if (ok && measurements) {
            publish("Measurements...");
            setProgressMessage(positionLabel+" · Measurements");
            logger.info("Measurements: DB: {}, Position: {}", getDBName(), position);
            stopState = "measurements were interrupted: they are not stored for this position"+(measurementMode== Processor.MEASUREMENT_MODE.ERASE_ALL ? " (previous measurements were erased)" : " (previous measurements are kept)")+": measurements must be run again";
            Processor.performMeasurements(db.getDao(position), measurementMode, selection, this); // increments progress once per call object class + once for storing
            //publishMemoryUsage("After Measurements");
        }
    }
    @Override public String toString() {
        String sep = "; " ;
        StringBuilder sb = new StringBuilder();
        sb.append("Processing: ");
        int start = sb.length();
        Runnable addSep = () -> {if (sb.length()>start) sb.append(sep);};
        if (structures!=null) {
            addSep.run();
            sb.append("structures:").append(ArrayUtil.toString(structures));
        }
        if (positions!=null) {
            addSep.run();
            sb.append("positions:").append(Utils.toStringArrayShort(positions));
        }
        if (selectionName!=null) {
            addSep.run();
            sb.append("selection:").append(selectionName);
        }
        if (preProcess) {
            addSep.run();
            sb.append("preProcess");
        }
        if (segmentAndTrack) {
            addSep.run();
            sb.append("segmentAndTrack");
        } else if (trackOnly) {
            addSep.run();
            sb.append("trackOnly");
        }
        if (measurements) {
            addSep.run();
            sb.append("measurements[").append(measurementMode.toString()).append("]");
        }

        addSep.run();
        sb.append("db:").append(getDBName());
        sb.append(sep).append("dir:").append(dir);
        return sb.toString();
    }

    public Stream<ProcessingTask> splitByPosition() {
        ensurePositionAndObjectClasses(true, true);
        Function<Integer, ProcessingTask> subTaskCreator = p -> {
            ProcessingTask res = new ProcessingTask(dir).setPositions(p).setStructures(structures);
            if (preProcess) res.preProcess = true;
            res.setStructures(structures);
            res.segmentAndTrack = segmentAndTrack;
            res.trackOnly = trackOnly;
            if (measurements) res.measurements = true;
            return res;
        };
        return positions.stream().map(subTaskCreator);
    }

    /**
     * Pre-processing erases all objects (and measurements) of a position. A task list in which a pre-processing task runs after another processing task on the same positions of the same dataset erases the results of that task (e.g. pre-processing left selected when adding a task that segments other object classes)
     * @param tasks tasks in execution order (tasks that are not processing tasks are ignored)
     * @return one warning per pre-processing task that erases the results of previous tasks, empty if none
     */
    public static List<String> getPreProcessingConflicts(List<? extends Task> tasks) {
        List<String> res = new ArrayList<>();
        for (int i = 1; i < tasks.size(); ++i) {
            if (!(tasks.get(i) instanceof ProcessingTask) || !((ProcessingTask) tasks.get(i)).preProcess) continue;
            ProcessingTask t = (ProcessingTask) tasks.get(i);
            List<String> previous = new ArrayList<>();
            Set<Integer> erased = new TreeSet<>(); // empty: all positions
            boolean allPositions = false;
            for (int j = 0; j < i; ++j) {
                if (!(tasks.get(j) instanceof ProcessingTask)) continue;
                ProcessingTask p = (ProcessingTask) tasks.get(j);
                if (!p.hasProcessingAction() || !sameDir(t.dir, p.dir)) continue;
                List<Integer> common = commonPositions(t.positions, p.positions);
                if (common != null && common.isEmpty()) continue;
                previous.add("#" + (j + 1) + " (" + p.actionsToString() + ")");
                if (common == null) allPositions = true;
                else erased.addAll(common);
            }
            if (previous.isEmpty()) continue;
            String pos = allPositions ? "all positions" : "position(s) " + Utils.toStringArrayShort(new ArrayList<>(erased));
            res.add("Task #" + (i + 1) + " (" + t.actionsToString() + ") pre-processes " + pos + " of dataset " + (t.dir == null ? "?" : Paths.get(t.dir).getFileName())
                    + " after task(s) " + String.join(", ", previous) + ": pre-processing erases all objects and measurements of a position, so the results of these tasks will be lost");
        }
        return res;
    }

    private static boolean sameDir(String d1, String d2) {
        if (d1 == null || d2 == null) return Objects.equals(d1, d2);
        try {
            return Paths.get(d1).toAbsolutePath().normalize().equals(Paths.get(d2).toAbsolutePath().normalize());
        } catch (java.nio.file.InvalidPathException e) {
            return d1.equals(d2);
        }
    }

    /**
     * @return positions in both lists (null list: all positions), null if both are all positions
     */
    private static List<Integer> commonPositions(List<Integer> p1, List<Integer> p2) {
        if (p1 == null && p2 == null) return null;
        if (p1 == null) return new ArrayList<>(p2);
        if (p2 == null) return new ArrayList<>(p1);
        return p1.stream().filter(p2::contains).collect(Collectors.toList());
    }

    private String actionsToString() {
        List<String> a = new ArrayList<>(4);
        if (preProcess) a.add("pre-processing");
        if (segmentAndTrack) a.add("segmentation & tracking");
        else if (trackOnly) a.add("tracking");
        if (measurements) a.add("measurements");
        String res = String.join(" + ", a);
        if (structures != null && (segmentAndTrack || trackOnly)) res += " of object classes " + Utils.toStringArrayShort(structures);
        return res;
    }

    public static Map<XP_POS, List<ProcessingTask>> getProcessingTasksByPosition(List<ProcessingTask> tasks) {
        //checkXPNameDir(tasks);
        BinaryOperator<ProcessingTask> taskMerger=(t1, t2) -> {
            if (!Arrays.equals(t1.structures, t2.structures)) throw new IllegalArgumentException("Tasks should have same structures to be merged");
            if (t2.measurements) t1.measurements= true;
            if (t2.preProcess) t1.preProcess = true;
            if (t2.segmentAndTrack) {
                t1.segmentAndTrack = true;
                t1.trackOnly = false;
            } else if (t2.trackOnly && !t1.segmentAndTrack) t1.trackOnly = true;
            
            return t1;
        };
        Map<XP_POS, List<ProcessingTask>> res = tasks.stream().flatMap(ProcessingTask::splitByPosition) // split by db / position
                .collect(Collectors.groupingBy(t->new XP_POS_S(t.dir, t.positions.get(0), new StructureArray(t.structures)))) // group including structures;
                .entrySet().stream().map(e -> e.getValue().stream().reduce(taskMerger).get()) // merge all tasks from same group
                .collect(Collectors.groupingBy(t->new XP_POS(t.dir, t.positions.get(0)))); // merge without including structures
        Function<ProcessingTask, Stream<ProcessingTask>> splitByStructure = t -> {
            return Arrays.stream(t.structures).mapToObj(s->  new ProcessingTask(t.dir).setActions(false, t.segmentAndTrack, t.trackOnly, false).setPositions(t.positions.get(0)).setStructures(s));
        };
        Comparator<ProcessingTask> subTComp = (t1, t2)-> {
            int sC = Integer.compare(t1.structures[0], t2.structures[0]);
            if (sC!=0) return sC;
            if (t1.segmentAndTrack && t2.segmentAndTrack) return 0;
            if (t1.segmentAndTrack && !t2.segmentAndTrack) return -1;
            else return 1;
        };
        res.entrySet().stream().filter(e->e.getValue().size()>1).forEach(e-> { // remove redundent tasks
            boolean meas = false, pp = false;
            for (ProcessingTask t : e.getValue()) {
                if (t.measurements) {
                    meas = true;
                    t.measurements=false;
                }
                if (t.preProcess) {
                    pp = true;
                    t.preProcess=false;
                }
            }
            ProcessingTask ta = e.getValue().get(0);
            e.getValue().removeIf(t->!t.segmentAndTrack && !t.trackOnly);
            if (e.getValue().isEmpty() && (meas || pp) ) e.getValue().add(ta);
            else { // tasks are only segment / track : reduce tasks in minimal number
                // split in one task per structure
                List<ProcessingTask> subT = e.getValue().stream().flatMap(splitByStructure).distinct().sorted(subTComp).collect(Collectors.toList());
                logger.debug("subtT: {}", subT);
                // remove redondent tasks
                BiPredicate<ProcessingTask, ProcessingTask> removeNext = (t1, t2) -> t1.structures[0] == t2.structures[0] && t2.trackOnly; // sorted tasks
                for (int i = 0; i<subT.size()-1; ++i) { 
                    while(subT.size()>i+1 && removeNext.test(subT.get(i), subT.get(i+1))) subT.remove(i+1);
                }
                logger.debug("subtT after remove: {}", subT);
                // merge per segment
                BiPredicate<ProcessingTask, ProcessingTask> mergeNext = (t1, t2) -> t1.segmentAndTrack == t2.segmentAndTrack && t1.trackOnly == t2.trackOnly ;
                BiConsumer<ProcessingTask, ProcessingTask> merge = (t1, t2) -> {
                    List<Integer> allS = Utils.toList(t1.structures);
                    allS.addAll(Utils.toList(t2.structures));
                    Utils.removeDuplicates(allS, false);
                    Collections.sort(allS);
                    t1.setStructures(Utils.toArray(allS, false));
                };
                for (int i = 0; i<subT.size()-1; ++i) {
                    while(subT.size()>i+1 && mergeNext.test(subT.get(i), subT.get(i+1))) merge.accept(subT.get(i), subT.remove(i+1));
                }
                logger.debug("subtT after merge: {}", subT);
                e.setValue(subT);
            }
            if (pp) e.getValue().get(0).preProcess=true;
            if (meas) e.getValue().get(e.getValue().size()-1).measurements = true;
        });
        return res;
    }

    // utility classes for task split & merge
    public static class XP {
        public final String dir;

        public XP(String dir) {
            this.dir = dir;
        }

        public String getDBName() {
            return Paths.get(dir).getFileName().toString();
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(dir);
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (obj == null) {
                return false;
            }
            if (getClass() != obj.getClass()) {
                return false;
            }
            final XP other = (XP) obj;
            return Objects.equals(this.dir, other.dir);
        }
        
    }
    
    public static class XP_POS extends XP {
        public final int position;
        
        public XP_POS(String dir, int position) {
            super(dir);
            this.position = position;
        }

        @Override
        public int hashCode() {
            int hash = 7;
            hash = 53 * hash + Objects.hashCode(this.dir);
            hash = 53 * hash + this.position;
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (obj == null) {
                return false;
            }
            if (getClass() != obj.getClass()) {
                return false;
            }
            final XP_POS other = (XP_POS) obj;
            if (this.position != other.position) {
                return false;
            }
            return Objects.equals(this.dir, other.dir);
        }
        
        
    }
    private static class XP_POS_S extends XP_POS {
        StructureArray structures;
        
        public XP_POS_S(String dir, int position, StructureArray structures) {
            super(dir, position);
            this.structures=structures;
        }

        @Override
        public int hashCode() {
            int hash = 7;
            hash = 37 * hash + Objects.hashCode(this.dir);
            hash = 37 * hash + Objects.hashCode(this.structures);
            hash = 37 * hash + this.position;
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (obj == null) {
                return false;
            }
            if (getClass() != obj.getClass()) {
                return false;
            }
            final XP_POS_S other = (XP_POS_S) obj;
            if (this.position != other.position) {
                return false;
            }
            if (!Objects.equals(this.dir, other.dir)) {
                return false;
            }
            return Objects.equals(this.structures, other.structures);
        }
        
    }
    
    private static class StructureArray implements Comparable<StructureArray> {
        final int[] structures;

        public StructureArray(int[] structures) {
            this.structures = structures;
        }

        @Override
        public int hashCode() {
            int hash = 7;
            hash = 97 * hash + Arrays.hashCode(this.structures);
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (obj == null) {
                return false;
            }
            if (getClass() != obj.getClass()) {
                return false;
            }
            final StructureArray other = (StructureArray) obj;
            return Arrays.equals(this.structures, other.structures);
        }

        @Override
        public int compareTo(StructureArray o) {
            if (structures==null) {
                if (o.structures==null) return 0;
                else return o.structures[0] == 0 ? 0 : -1;
            } else {
                if (o.structures==null) return structures[0] == 0 ? 0 : 1;
                else return Integer.compare(structures[0], o.structures[0]); // structures is a sorted array
            }
        }
        
    }
}
