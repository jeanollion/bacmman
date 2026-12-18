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
package bacmman.data_structure;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.Position;
import bacmman.configuration.experiment.PreProcessingChain;
import bacmman.configuration.parameters.TransformationPluginParameter;
import bacmman.core.Core;
import bacmman.core.ImageFieldFactory;
import bacmman.core.OmeroGateway;
import bacmman.core.ProgressCallback;
import bacmman.core.ProgressContext;
import bacmman.data_structure.dao.DiskBackedImageManager;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.data_structure.dao.ObjectDAO;
import bacmman.data_structure.image_container.MultipleImageContainer;
import bacmman.data_structure.input_image.InputImagesImpl;
import bacmman.image.*;
import bacmman.measurement.GeometricalMeasurements;
import bacmman.measurement.MeasurementKey;
import bacmman.plugins.*;
import bacmman.plugins.plugins.processing_pipeline.SegmentOnly;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.*;
import java.util.Map.Entry;

import bacmman.processing.matching.OverlapMatcher;
import bacmman.utils.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.*;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import java.util.stream.Collectors;

import static bacmman.plugins.ProcessingPipeline.parentTrackMode;

/**
 *
 * @author Jean Ollion
 */
public class Processor {
    public static final Logger logger = LoggerFactory.getLogger(Processor.class);

    /*public static int getRemainingMemory() {
        
    }*/
    public static void importFiles(Experiment xp, boolean relink, boolean importMetadata, ProgressCallback pcb, String... selectedFiles) {
        importFiles(xp, null, relink, importMetadata, pcb, null, selectedFiles);
    }
    public static void importFiles(Experiment xp, boolean relink, boolean importMetadata, ProgressCallback pcb, OmeroGateway omeroGateway, Runnable endOfWorkCallback) {
        importFiles(xp, omeroGateway, relink, importMetadata, pcb, endOfWorkCallback);
    }
    private static void importFiles(Experiment xp, OmeroGateway omeroGateway, boolean relink, boolean importMetadata, ProgressCallback pcb, Runnable endOfWorkCallback, String... selectedFiles) {
        Consumer<List<MultipleImageContainer>> importFun = images -> {
            int count = 0, relinkCount = 0;
            for (MultipleImageContainer c : images) {
                Position position = xp.createPosition(c.getName());
                if (c.getScaleXY() == 1 || c.getScaleXY() == 0) {
                    if (pcb != null) {
                        pcb.log("Warning: no scale set for position: " + c.getName());
                        pcb.log("Scale can be set in configuration tab, \"Pre-processing pipeline template\">\"Voxel Calibration\" and overwritten on all existing positions");
                    }
                    logger.info("no scale set for position: " + c.getName());
                }
                logger.debug("image: {} scale: {}, scaleZ: {} frame: {}", c.getName(), c.getScaleXY(), c.getScaleZ(), c.getCalibratedTimePoint(1, 0, 0));
                if (position != null) {
                    position.setImages(c);
                    count++;
                } else if (relink) {
                    xp.getPosition(c.getName()).setImages(c);
                    ++relinkCount;
                } else {
                    logger.warn("Image: {} already present in positions was no added", c.getName());
                }
            }
            logger.info("#{} fields found, #{} created, #{} relinked. From files: {}", images.size(), count, relinkCount, selectedFiles);
            if (pcb != null)
                pcb.log("#" + images.size() + " fields found, #" + count + " created, #" + relinkCount + " relinked. From files: " + Utils.toStringArray(selectedFiles));
            if (endOfWorkCallback!=null) endOfWorkCallback.run();
        };
        if (omeroGateway!=null) {
            omeroGateway.importFiles(xp, importFun, pcb);
        } else {
            List<MultipleImageContainer> images = ImageFieldFactory.importImages(selectedFiles, xp, importMetadata, pcb);
            importFun.accept(images);
        }
    }
    
    // preProcessing-related methods
    
    public static void preProcessImages(MasterDAO db, double memoryLimit)  throws Exception {
        Experiment xp = db.getExperiment();
        for (int i = 0; i<xp.getPositionCount(); ++i) {
            preProcessImages(xp.getPosition(i), db.getDao(xp.getPosition(i).getName()), true, memoryLimit, null);
        }
    }
    
    public static void preProcessImages(Position position, ObjectDAO dao, boolean deleteObjects, double memoryLimit, ProgressCallback pcb) throws IOException {
        if (!dao.getPositionName().equals(position.getName())) throw new IllegalArgumentException("field name should be equal");
        // local copy whose pre-processed images are read from the original: from now on, images of this position are stored in the local copy
        if (bacmman.core.localcopy.LocalCopies.setPreProcessedLocally(position.getExperiment().getPath(), position.getName())) position.freeMemoryImages(true, true);
        InputImagesImpl images = position.getInputImages();
        images.setMemoryProportionLimit(memoryLimit);
        try {
            if (images==null || images.getImage(0, images.getDefaultTimePoint())==null) {
                if (pcb!=null) pcb.log("Error: no input images found for position: "+position.getName());
                throw new RuntimeException("No images found for position");
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        // pre-processed images are re-computed: existing objects (including the root track) are no longer valid.
        // erase() is a no-op on a read-only DAO, so stale objects would survive: refuse to pre-process in that case
        if (dao.isReadOnly()) throw new IOException("Position: "+position.getName()+" is read-only (locked by another process?): cannot delete existing objects before pre-processing");
        if (deleteObjects) dao.erase();
        images.deleteFromDAO(); // eraseAll images if existing in imageDAO
        // delete the stored pre-processed images of both formats and re-create the image DAOs and input images: the new
        // images are written in the storage selected in the pre-processing chain, in an empty store (Zarr)
        position.erasePreProcessedImages();
        images = position.getInputImages();
        images.setMemoryProportionLimit(memoryLimit);
        setTransformations(position, memoryLimit, pcb); // perform pre-processing
        position.flushPreProcessedImages(); // write the frames buffered by the storage (ZarrImageDAO buffers the frames of a compressed multi-frame chunk)
        position.recomputeSizeZ(); // set sizeZC
        checkPreProcessedImageSizeXY(position);
        if (pcb!=null) pcb.incrementSubTask();
        System.gc();
        logger.debug("after applying: {}", Utils.getMemoryUsage());
    }
    public static void setTransformations(Position position, double memoryLimit, ProgressCallback pcb) throws IOException {
        InputImagesImpl images = position.getInputImages();
        PreProcessingChain ppc = position.getPreProcessingChain();
        logger.info("pre-processing position: {}", position.getName());
        Runnable clearMem = setTransformations(images, ppc.getTransformations(true), memoryLimit, pcb);
        if (pcb!=null) pcb.setSubTaskMessage("Applying transformations and saving");
        logger.debug("applying all transformation, save & close. {} ", Utils.getMemoryUsage());
        images.applyTransformationsAndSave(true, false); // here : should be able to close if necessary
        clearMem.run();
    }

    public static Runnable setTransformations(InputImagesImpl images, List<TransformationPluginParameter<Transformation>> transformations, double memoryLimit, ProgressCallback pcb) throws IOException {
        images.setMemoryProportionLimit(memoryLimit);
        if (pcb!=null) {
            int confTransfo = (int)transformations.stream().filter(t->t.instantiatePlugin() instanceof Transformation.ConfigurableTransformation).count();
            pcb.setSubtaskNumber(confTransfo+1);
        }
        List<Transformation.ConfigurableTransformation> configurableTransformations = new ArrayList<>();
        for (int i = 0; i<transformations.size(); ++i) {
            TransformationPluginParameter<Transformation> tpp = transformations.get(i);
            Transformation transfo = tpp.instantiatePlugin();
            logger.info("adding transformation: {} of class: {}, input channel:{}, output channel: {}", transfo, transfo.getClass(), tpp.getInputChannel(), tpp.getOutputChannels());
            if (transfo instanceof Transformation.ConfigurableTransformation) {
                Transformation.ConfigurableTransformation ct = (Transformation.ConfigurableTransformation)transfo;
                if (pcb!=null) pcb.setSubTaskMessage("Configuring: "+transfo.getClass().getSimpleName());
                logger.debug("before configuring: {}", Utils.getMemoryUsage());
                try {
                    ProgressContext.run(pcb, () -> { // transformations that predict report their progress through the context
                        try {
                            ct.computeConfigurationData(tpp.getInputChannel(), images);
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    });
                } catch (UncheckedIOException e) {
                    throw e.getCause();
                }
                logger.debug("after configuring: {}", Utils.getMemoryUsage());
                if (pcb!=null) pcb.incrementSubTask();
                configurableTransformations.add((Transformation.ConfigurableTransformation)transfo);
            }
            images.addTransformation(tpp.getInputChannel(), tpp.getOutputChannels(), transfo);
            if (i<transformations.size()-1 && (Utils.getMemoryUsageProportion()>memoryLimit || transfo instanceof TransformationApplyDirectly)) { // TransformationApplyDirectly plugins are cases where keeping a copy of all the images can be too expensive in memory so applyTransformation must be called directly after computeConfigurationData
                //if (pcb!=null) pcb.log(Utils.getMemoryUsage() + "limit is set to "+memoryLimit+" -> saving temporarily images to disk");
                logger.debug("{} -> performing temp save & close", Utils.getMemoryUsage());
                images.applyTransformationsAndSave(true, true);
                System.gc();
                logger.debug("after temp save: {}", Utils.getMemoryUsage());
                configurableTransformations.forEach(Transformation.ConfigurableTransformation::clear);
                configurableTransformations.clear();
            }
        }
        return () -> {
            configurableTransformations.forEach(Transformation.ConfigurableTransformation::clear);
            configurableTransformations.clear();
        };
    }
    // processing-related methods
    
    public static List<SegmentedObject> getOrCreateRootTrack(ObjectDAO dao) throws IOException {
        List<SegmentedObject> res = dao.getRoots();
        Position position = dao.getExperiment().getPosition(dao.getPositionName());
        if (res==null || res.isEmpty()) {
            res = position.createRootObjects(dao);
            if (res!=null && !res.isEmpty()) {
                dao.setRoots(res); // also stores
            }
        } else {
            checkRootTrackSize(position, res);
            res = adjustRootTrackToFrameNumber(dao, position, res);
            position.setOpenedImageToRootTrack(res, new SegmentedObjectAccessor());
        }
        if (res==null || res.isEmpty()) throw new IOException("no pre-processed image found");
        return res;
    }

    /**
     * Root objects are created with the XY size of pre-processed images (see {@link Position#getMask()}) and are not updated afterwards.
     * If pre-processed images have a different size, stored objects do not correspond to them and must be deleted (or images pre-processed again)
     */
    protected static void checkRootTrackSize(Position position, List<SegmentedObject> roots) throws IOException {
        BlankMask mask;
        try {
            mask = position.getMask();
        } catch (FileNotFoundException e) { // no pre-processed images (e.g. datasets with objects and track images only): nothing to check
            return;
        }
        if (mask==null) return;
        List<SegmentedObject> wrongSize = roots.stream().filter(r -> r.getBounds().sizeX()!=mask.sizeX() || r.getBounds().sizeY()!=mask.sizeY()).collect(Collectors.toList());
        if (!wrongSize.isEmpty()) {
            SegmentedObject r = wrongSize.get(0);
            throw new IOException("Objects of position "+position.getName()+" do not match pre-processed images: "+wrongSize.size()+"/"+roots.size()+" root objects (e.g. frame "+r.getFrame()+": "+r.getBounds().sizeX()+"x"+r.getBounds().sizeY()+") differ from pre-processed images ("+mask.sizeX()+"x"+mask.sizeY()+"). Re-run pre-processing or delete objects of this position");
        }
    }

    /**
     * All channels of pre-processed images must have the same size in XY: root objects are created with the size of the first channel
     */
    protected static void checkPreProcessedImageSizeXY(Position position) throws IOException {
        int nC = position.getExperiment().getChannelImageCount(true);
        BlankMask ref = position.getImageDAO().getPreProcessedImageProperties(0);
        if (ref==null) return;
        for (int c = 1; c<nC; ++c) {
            BlankMask props = position.getImageDAO().getPreProcessedImageProperties(c);
            if (props!=null && (props.sizeX()!=ref.sizeX() || props.sizeY()!=ref.sizeY())) {
                throw new IOException("Position "+position.getName()+": pre-processed channel "+c+" has size "+props.sizeX()+"x"+props.sizeY()+" whereas channel 0 has size "+ref.sizeX()+"x"+ref.sizeY()+". All channels must have the same size in XY: check that transformations that change image size (crop, rotation, stabilization...) are applied to all channels");
            }
        }
    }

    /**
     * Makes sure the stored root track has exactly one root per frame of the position (e.g. if frame trimming was modified after pre-processing):
     * roots (and their children) beyond the last frame are deleted, missing roots are created, and track links are updated.
     * @return the adjusted root track, sorted by frame
     */
    protected static List<SegmentedObject> adjustRootTrackToFrameNumber(ObjectDAO dao, Position position, List<SegmentedObject> roots) throws IOException {
        int frameNumber = position.getFrameNumber(false);
        if (frameNumber<=0) return roots;
        roots = new ArrayList<>(roots);
        roots.sort(Comparator.comparingInt(SegmentedObject::getFrame));
        List<SegmentedObject> toDelete = roots.stream().filter(r -> r.getFrame()>=frameNumber).collect(Collectors.toList());
        Set<Integer> existingFrames = roots.stream().map(SegmentedObject::getFrame).filter(f -> f<frameNumber).collect(Collectors.toSet());
        int[] missingFrames = IntStream.range(0, frameNumber).filter(f -> !existingFrames.contains(f)).toArray();
        if (toDelete.isEmpty() && missingFrames.length==0) return roots;
        logger.debug("Position: {} root track has {} frames but position has {} frames: deleting {} roots, creating {} roots", position.getName(), roots.size(), frameNumber, toDelete.size(), missingFrames.length);
        if (!toDelete.isEmpty()) {
            dao.delete(toDelete, true, false, false);
            roots.removeAll(toDelete);
        }
        List<SegmentedObject> modified = new ArrayList<>();
        if (missingFrames.length>0) {
            BlankMask mask;
            try {
                mask = position.getMask();
            } catch (IOException e) {
                if (roots.isEmpty()) throw e;
                mask = new BlankMask(roots.get(0).getMask());
            }
            SegmentedObjectAccessor accessor = dao.getMasterDAO().getAccess();
            for (int f : missingFrames) {
                SegmentedObject r = accessor.createRoot(f, mask, dao);
                roots.add(r);
                modified.add(r);
            }
            roots.sort(Comparator.comparingInt(SegmentedObject::getFrame));
        }
        // reset root track links
        if (!roots.isEmpty()) {
            roots.get(0).setPrevious(null);
            roots.get(roots.size()-1).setNext(null);
            SegmentedObjectUtils.setTrackLinks(roots);
            modified = roots; // track head and links may have changed for all roots
        }
        // children of the new last frame may link to deleted objects
        if (!toDelete.isEmpty() && !roots.isEmpty()) {
            SegmentedObject lastRoot = roots.get(roots.size()-1);
            List<SegmentedObject> modifiedChildren = new ArrayList<>();
            for (int oc = 0; oc<dao.getExperiment().getStructureCount(); ++oc) {
                lastRoot.getChildren(oc).filter(c -> c.getNextId()!=null).forEach(c -> {
                    c.setNext(null);
                    modifiedChildren.add(c);
                });
            }
            if (!modifiedChildren.isEmpty()) dao.store(modifiedChildren);
        }
        dao.store(modified);
        return roots;
    }
    
    public static void processAndTrackStructures(MasterDAO db, boolean deleteObjects, int... structures) {
        Experiment xp = db.getExperiment();
        if (deleteObjects && structures.length==0) {
            if (IntStream.range(0, xp.getStructureCount()).mapToObj(xp::getStructure).allMatch(s -> s.getProcessingPipelineParameter().isOnePluginSet())) { // special case: do not erease objects when no processing pipeline is set
                db.deleteAllObjects();
                deleteObjects = false;
            }
        }
        for (String fieldName : xp.getPositionsAsString()) {
            try {
                processAndTrackStructures(db.getDao(fieldName), deleteObjects, false, structures);
            } catch (MultipleException e) {
                  for (Pair<String, Throwable> p : e.getExceptions()) logger.error(p.key, p.value);
            } catch (Exception e) {
                logger.error("error while processing", e);
            }
            db.getDao(fieldName).clearCache();
            xp.getDLengineProvider().closeAllEngines();
            Core.clearDiskBackedImageManagers();
        }

    }
    public static void deleteObjects(ObjectDAO dao, int...structures) {
        Experiment xp = dao.getExperiment();
        boolean canDeleteAll = IntStream.range(0, xp.getStructureCount()).mapToObj(xp::getStructure).allMatch(s -> s.getProcessingPipelineParameter().isOnePluginSet());
        boolean allOC = structures.length==0 || structures.length==xp.getStructureCount();
        if (allOC && canDeleteAll) {
            dao.erase();
        } else {
            for (int s : structures) {
                if (xp.getStructure(s).getProcessingPipelineParameter().isOnePluginSet()) {
                    dao.deleteObjectsByStructureIdx(structures);
                }
            }
        }
    }
    public static void processAndTrackStructures(ObjectDAO dao, boolean deleteObjects, boolean trackOnly, int... structures) {
        Experiment xp = dao.getExperiment();
        if (deleteObjects) deleteObjects(dao, structures);
        try {
            List<SegmentedObject> root = getOrCreateRootTrack(dao);
            if (structures.length == 0) structures = xp.experimentStructure.getStructuresInHierarchicalOrderAsArray();
            for (int s : structures) {
                if (!trackOnly)
                    logger.info("Segmentation & Tracking: Position: {}, Structure: {} available mem: {}/{}GB", dao.getPositionName(), s, (Runtime.getRuntime().freeMemory() / 1000000) / 1000d, (Runtime.getRuntime().totalMemory() / 1000000) / 1000d);
                else logger.info("Tracking: Position: {}, Structure: {}", dao.getPositionName(), s);
                executeProcessingScheme(root, s, trackOnly, false, null, null);
                System.gc();
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
    @SuppressWarnings("unchecked")
    public static void executeProcessingScheme(List<SegmentedObject> parentTrack, final int structureIdx, final boolean trackOnly, final boolean deleteChildren, final Selection selection, ProgressCallback pcb) {
        if (parentTrack.isEmpty()) return;
        final ObjectDAO dao = parentTrack.get(0).getDAO();
        Experiment xp = parentTrack.get(0).getExperiment();
        final ProcessingPipeline ps = xp.getStructure(structureIdx).getProcessingScheme();
        if (ps==null) return;
        int directParentStructure = xp.getStructure(structureIdx).getParentStructure();
        String position = parentTrack.get(0).getPositionName();
        if (selection!=null) {
            if (selection.getElementStrings(position).isEmpty()) return;
            if (selection.getObjectClassIdx()!=directParentStructure) return;
        }
        if (trackOnly && ps instanceof SegmentOnly) return  ;
        SegmentedObjectUtils.setAllChildren(parentTrack, structureIdx);
        Map<SegmentedObject, List<SegmentedObject>> allParentTracks;
        if (directParentStructure==-1 || parentTrack.get(0).getStructureIdx()==directParentStructure) { // parents = roots or parentTrack is parent structure
            allParentTracks = new HashMap<>(1);
            allParentTracks.put(parentTrack.get(0), parentTrack);
        } else {
            allParentTracks = SegmentedObjectUtils.getAllTracks(parentTrack, directParentStructure);
        }
        if (selection!=null) {
            //TODO prefilters on whole track and seg/tracking on right interval!
            // remove parent tracks that are not included in selection
            logger.debug("run on selection: parent tracks #{}", allParentTracks.size());
            Set<SegmentedObject> selTh = selection.getElements(position).stream().map(SegmentedObject::getTrackHead).collect(Collectors.toSet());
            allParentTracks.keySet().retainAll(selTh);
            // if processing scheme allows to run only on a subset of the tracks -> subset all the tracks
            ProcessingPipeline.PARENT_TRACK_MODE mode = parentTrackMode(ps);
            switch (mode) {
                case MULTIPLE_INTERVALS: {
                    Collection<SegmentedObject> sel = selection.getElements(position);
                    Map<SegmentedObject, List<SegmentedObject>> selByTh = sel.stream().collect(Collectors.groupingBy(SegmentedObject::getTrackHead));
                    allParentTracks.forEach((th, t)-> {
                        if (selByTh.containsKey(th)) t.retainAll(selByTh.get(th));
                        else t.clear();
                    });
                    break;
                }
                case SINGLE_INTERVAL: {
                    // get first-last element for each track are remove all others
                    Collection<SegmentedObject> sel = selection.getElements(position);
                    Map<SegmentedObject, List<SegmentedObject>> selByTh = sel.stream().collect(Collectors.groupingBy(SegmentedObject::getTrackHead));
                    allParentTracks.forEach((th, t)-> { // TODO or split in continuous intervals ?
                        if (selByTh.containsKey(th)) {
                            List<SegmentedObject> selT = selByTh.get(th);
                            int minFrame = selT.stream().mapToInt(SegmentedObject::getFrame).min().getAsInt();
                            int maxFrame = selT.stream().mapToInt(SegmentedObject::getFrame).max().getAsInt();
                            t.removeIf(o -> o.getFrame()<minFrame || o.getFrame()>maxFrame);
                        } else t.clear();
                    });
                    break;
                }
            }
            allParentTracks.entrySet().removeIf(e->e.getValue().isEmpty());
            logger.debug("after remove selection: parent tracks: #{} mode: {}", allParentTracks.size(), mode);
        }
        if (pcb !=null) pcb.setSubtaskNumber(allParentTracks.size()+1);
        logger.debug("ex ps: structure: {}, allParentTracks: {}", structureIdx, allParentTracks.size());

        ensureScalerConfiguration(dao, structureIdx);
        MultipleException me=null;
        try { // execute sequentially, store what has been processed, and throw exception in the end
            allParentTracks = new TreeMap<>(allParentTracks); // sort parents
            int total = allParentTracks.size();
            int totalFrame = allParentTracks.values().stream().mapToInt(List::size).sum();
            int[] count = new int[2];
            long t0 = System.currentTimeMillis();
            ThreadRunner.executeAndThrowErrors(allParentTracks.values().stream(), pt -> { // sequential: a single parent track is processed at a time
                Core.checkStop(); // stopped: objects are not stored (Core.StopException is not caught)
                if (pcb !=null) pcb.setSubTaskMessage(total>1 ? "Parent track "+(count[0]+1)+"/"+total : "Frames: "+pt.size());
                ProgressContext.run(pcb, () -> execute(xp.getStructure(structureIdx).getProcessingScheme(), structureIdx, pt, trackOnly, deleteChildren, dao));
                if (pcb !=null) pcb.incrementSubTask();
                count[0]+=1;
                count[1]+=pt.size();
                long t1 = System.currentTimeMillis();
                logger.debug("Progress for oc={} : {}/{} {}s/track (frames: {}/{} {}ms/frame)", structureIdx, count[0], total, Utils.format((t1-t0)/(1000 * count[0]), 5), count[1], totalFrame, Utils.format((t1-t0)/count[1], 5));
            });
        } catch (MultipleException e) {
            me=e;
        } finally {
            xp.getDLengineProvider().closeAllEngines();
            Core.clearDiskBackedImageManagers();
        }
        //if (pcb!=null) pcb.log("Storing objects...");
        // store in DAO
        List<SegmentedObject> children = new ArrayList<>();
        parentTrack.stream().flatMap(p->{
            Stream<SegmentedObject> s = p.getChildren(structureIdx);
            if (s==null) return Stream.empty();
            else return s;
        }).forEachOrdered(children::add);
        logger.debug("total objects to store: {}, dao type: {}", children.size(), dao.getClass().getSimpleName());
        if (pcb!=null) pcb.setSubTaskMessage("Storing objects");
        dao.store(children);
        if (pcb!=null) {
            pcb.incrementSubTask();
        }
        // create error selection
        /*
        if (dao.getMasterDAO().getSelectionDAO()!=null) {
            Selection errors = dao.getMasterDAO().getSelectionDAO().getOrCreate(dao.getExperiment().getStructure(structureIdx).getName()+"_TrackingErrors", false);
            boolean hadObjectsBefore=errors.count(dao.getPositionName())>0;
            if (hadObjectsBefore) {
                int nBefore = errors.count(dao.getPositionName());
                errors.removeChildrenOf(parentTrack);
                logger.debug("remove childre: count before: {} after: {}", nBefore, errors.count(dao.getPositionName()));
            } // if selection already exists: remove children of parentTrack
            children.removeIf(o -> !o.hasTrackLinkError(true, true));
            logger.debug("errors: {}", children.size());
            if (hadObjectsBefore || !children.isEmpty()) {
                errors.addElements(children);
                dao.getMasterDAO().getSelectionDAO().store(errors);
            }
        }
        */
        if (me!=null) throw me;
    }
    public static void ensureScalerConfiguration(ObjectDAO dao, int objectClassIdx) {
        dao.getExperiment().getStructure(objectClassIdx).ensureScalerConfiguration(dao.getPositionName());
        HistogramScaler scaler = dao.getExperiment().getStructure(objectClassIdx).getScalerForPosition(dao.getPositionName());
        if (scaler==null || scaler.isConfigured()) return;
        // check if there is an histogram in 1st root object
        SegmentedObject root = dao.getRoot(0);
        Histogram histogram;
        int channelIdx = dao.getExperiment().getChannelImageIdx(objectClassIdx);
        String histoKey = "global_histogram_"+channelIdx;
        Object histoData = root.getAttribute(histoKey);
        if (histoData!=null) {
            histogram=new Histogram(new long[0], 0, 0);
            histogram.initFromJSONEntry(histoData);
            logger.debug("global histogram for position : {} channel {} found", dao.getPositionName(), channelIdx);
        } else { // generate histogram and save
            long t0 = System.currentTimeMillis();
            histogram = createHistogramForPosition(dao, objectClassIdx);
            long t1 = System.currentTimeMillis();
            logger.info("generating global histogram for position: {}, channel: {}. Elapsed time: {}ms", dao.getPositionName(), objectClassIdx, t1-t0);
            root.setAttribute(histoKey, histogram.toJSONEntry());
            dao.store(root);
        }
        scaler.setHistogram(HistogramSource.of(histogram)); // stored histogram is fine (one bin per value for 8 and 16-bit images): each scaler derives its binning from it
    }
    public static Histogram createHistogramForPosition(ObjectDAO dao, int objectClassIdx) {
        int parentClassIdx = dao.getExperiment().experimentStructure.getParentObjectClassIdx(objectClassIdx);
        List<SegmentedObject> object = SegmentedObjectUtils.getAllObjectsAsStream(dao, parentClassIdx).collect(Collectors.toList());
        double min, binSize;
        int nBins;
        Image refImage= object.get(0).getRawImage(objectClassIdx);
        if (refImage.floatingPoint() || refImage.byteCount()>2) {
            double[] minAndMax = HistogramFactory.getMinAndMax(object.stream().map(o -> o.getRawImage(objectClassIdx)));
            min = minAndMax[0];
            nBins = 1000;
            binSize = HistogramFactory.getBinSize(minAndMax[0], minAndMax[1], nBins);
        } else if (refImage.byteCount()==1) {
            min = -0.5; // bins centered on integer values
            binSize = 1;
            nBins = 256;
        } else if (refImage.byteCount() == 2) {
            min = -0.5; // bins centered on integer values
            binSize = 1;
            nBins = 65536;
        } else throw new RuntimeException("Unsupported image type: "+ refImage.getClass());
        Histogram histo = HistogramFactory.getHistogram(object.stream().map(o -> o.getRawImage(objectClassIdx)), binSize, nBins, min);
        return histo.getShortenedHistogram();
    }

    private static void execute(ProcessingPipeline ps, int structureIdx, List<SegmentedObject> parentTrack, boolean trackOnly, boolean deleteChildren, ObjectDAO dao) {
        if (parentTrack.isEmpty()) return;
        if (!trackOnly && deleteChildren) dao.deleteChildren(parentTrack, structureIdx);
        if (ps==null) return;
        if (trackOnly) ps.trackOnly(structureIdx, parentTrack, new SegmentedObjectFactory(structureIdx), new TrackLinkEditor(structureIdx));
        else {
            try {
                ps.segmentAndTrack(structureIdx, parentTrack, new SegmentedObjectFactory(structureIdx), new TrackLinkEditor(structureIdx));
                logger.debug("processing pipeline {} executed on track: {}, structure: {}", ps.getClass(), parentTrack.get(0), structureIdx);
            } catch(Throwable e) {
                parentTrack.forEach(p -> p.setChildren(Collections.EMPTY_LIST, structureIdx)); // remove segmented objects if present to avoid saving them in DAO
                logger.debug("error while executing processing pipeline: @"+parentTrack.get(0)+ " oc="+structureIdx, e);
                throw e;
            } finally { // clear voxels & pre-filtered images
                parentTrack.stream().peek(p -> {
                    p.flushImages(false, true); // erase preFiltered images
                        }).filter(p -> p.childrenRetrieved(structureIdx))
                  .forEachOrdered(p -> {
                      p.getChildren(structureIdx)
                              .filter(SegmentedObject::hasRegion)
                              .forEachOrdered((c) -> c.getRegion().freeMemory());
                });
                // sub segmentation: clear pre-filtered images
                int segPIdx = parentTrack.get(0).getExperimentStructure().getSegmentationParentObjectClassIdx(structureIdx);
                if (segPIdx!=parentTrack.get(0).structureIdx) {
                    parentTrack.stream().flatMap(p -> p.getChildren(segPIdx)).distinct().forEach( p -> p.setPreFilteredImage(null, structureIdx));
                }
                DiskBackedImageManager imageManager = Core.getDiskBackedManager(parentTrack.get(0));
                imageManager.clear(true);
                logger.debug("prefiltered images erased: {} for structure: {}", parentTrack.get(0), structureIdx);
            }
        }
    }
    
    // measurement-related methods
    public enum MEASUREMENT_MODE {ERASE_ALL, OVERWRITE, ONLY_NEW}
    
    public static void performMeasurements(MasterDAO db, MEASUREMENT_MODE mode, Selection selection, ProgressCallback pcb) {
        List<String> positions = selection==null ? Arrays.asList(db.getExperiment().getPositionsAsString()) :
                selection.getAllPositions().stream().filter(p->!selection.getElementStrings(p).isEmpty()).collect(Collectors.toList());
        for (String position : positions) {
            performMeasurements(db.getDao(position), mode, selection, pcb);
            //if (dao!=null) dao.clearCacheLater(xp.getPosition(i).getName());
            db.getDao(position).clearCache();
            db.getExperiment().getPosition(position).freeMemoryImages(true, true);
        }
    }
    
    public static void performMeasurements(final ObjectDAO dao, MEASUREMENT_MODE mode, Selection selection, ProgressCallback pcb) {
        long t0 = System.currentTimeMillis();
        List<SegmentedObject> roots = dao.getRoots();
        logger.debug("Measurements : {} number of roots: {}, mode: {}", dao.getPositionName(), roots.size(), mode);
        final Map<Integer, List<Measurement>> measurements = dao.getExperiment().getMeasurementsByCallStructureIdx();
        if (roots.isEmpty()) {
            if (pcb!=null) for (int i = 0; i<=measurements.size(); ++i) pcb.incrementProgress(); // keep progress consistent with the expected number of tasks
            return;
        }
        Map<SegmentedObject, List<SegmentedObject>> rootTrack = new HashMap<>(1); rootTrack.put(roots.get(0), roots);
        boolean containsObjects=false;
        BiPredicate<SegmentedObject, Measurement> measurementMissing = (SegmentedObject callObject, Measurement m) -> {
            return mode!=MEASUREMENT_MODE.ONLY_NEW || m.getMeasurementKeys().stream().anyMatch(k -> callObject.getChildren(k.getStoreStructureIdx()).anyMatch(o -> !o.getMeasurements().getKeys().contains(k.getKey())));
        };
        if (mode!=MEASUREMENT_MODE.ERASE_ALL) { // retrieve measurements for all objects
            Set<Integer> targetStructures = Utils.flattenMap(measurements).stream()
                    .flatMap(m->m.getMeasurementKeys().stream().map(MeasurementKey::getStoreStructureIdx))
                    .collect(Collectors.toSet());
            dao.retrieveMeasurements(targetStructures.stream().mapToInt(i->i).toArray());
        } else {
            //logger.debug("position: {} delete all measurements", dao.getPositionName());
            dao.deleteAllMeasurements();
            // TODO if selection not null -> erase only corresponding measurements!
        }
        MultipleException globE = new MultipleException();
        Set<SegmentedObject> selectionTH = selection==null ? null : selection.getElements(dao.getPositionName()).stream().map(SegmentedObject::getTrackHead).collect(Collectors.toSet());
        for(Entry<Integer, List<Measurement>> e : measurements.entrySet()) { // measurements by call structure idx
            Map<SegmentedObject, List<SegmentedObject>> allParentTracks, filteredParentTracks, filteredParentTracksSegment;
            if (e.getKey()==-1) {
                allParentTracks= rootTrack;
            } else {
                allParentTracks = SegmentedObjectUtils.getAllTracks(roots, e.getKey());
            }
            if (selection!=null) { // compute measurement only on objects contained in selection or children. only full tracks
                if (e.getKey()==selection.getObjectClassIdx()) {
                    allParentTracks.keySet().retainAll(selectionTH);
                    filteredParentTracks = new HashMapGetCreate.HashMapGetCreateRedirectedSyncKey<>(t -> {
                        List<SegmentedObject> track = new ArrayList<>(allParentTracks.get(t));
                        track.retainAll(selection.getElements(t.getPositionName()));
                        return track;
                    });

                } else {
                    Set<SegmentedObject> sel = selection.getElements(dao.getPositionName()).stream().flatMap(o->{
                        Stream<SegmentedObject> s = o.getChildren(e.getKey(), false);
                        if (s==null) return Stream.empty();
                        return s;
                    }).collect(Collectors.toSet());
                    Set<SegmentedObject> th = sel.stream().map(SegmentedObject::getTrackHead).collect(Collectors.toSet());
                    allParentTracks.keySet().retainAll(th);
                    filteredParentTracks = new HashMapGetCreate.HashMapGetCreateRedirectedSyncKey<>(t -> {
                        List<SegmentedObject> track = new ArrayList<>(allParentTracks.get(t));
                        track.retainAll(sel);
                        return track;
                    });
                }
                filteredParentTracksSegment = new HashMapGetCreate.HashMapGetCreateRedirectedSyncKey<>(t -> {
                    List<SegmentedObject> track = new ArrayList<>(allParentTracks.get(t)); // ensure continuity
                    List<SegmentedObject> selT = filteredParentTracks.get(t);
                    if (selT.isEmpty()) return Collections.emptyList();
                    int minFrame = selT.stream().mapToInt(SegmentedObject::getFrame).min().getAsInt();
                    int maxFrame = selT.stream().mapToInt(SegmentedObject::getFrame).max().getAsInt();
                    track.removeIf(o -> o.getFrame()<minFrame || o.getFrame()>maxFrame);
                    return track;
                });
            } else {
                filteredParentTracks = allParentTracks;
                filteredParentTracksSegment = allParentTracks;
            }
            BiFunction<Measurement.TrackMeasurement, SegmentedObject, List<SegmentedObject>> getTrackArg = (m, th) -> {
                switch (m.parentTrackMode()) {
                    case MULTIPLE_INTERVALS:
                        return filteredParentTracks.get(th);
                    case SINGLE_INTERVAL:
                        return filteredParentTracksSegment.get(th);
                    default:
                        return allParentTracks.get(th);
                }
            };
            //if (pcb!=null) pcb.log("Executing #"+e.getValue().size()+" measurement"+(e.getValue().size()>1?"s":"")+" on object class: "+e.getKey()+" (#"+allParentTracks.size()+" tracks): "+Utils.toStringList(e.getValue(), m->m.getClass().getSimpleName()));
            logger.debug("Executing: #{} measurements from parent: {} (#{} parentTracks) : {}", e.getValue().size(), e.getKey(), allParentTracks.size(), Utils.toStringList(e.getValue(), m->m.getClass().getSimpleName()));
            // measurement are run separately depending on their characteristics to optimize parallel processing
            // start with non parallel measurements on tracks -> give 1 CPU to the measurement and perform track by track
            List<Pair<Measurement.TrackMeasurement, SegmentedObject>> nonParallelTrackMeasurements = new ArrayList<>();
            allParentTracks.keySet().forEach(pt -> dao.getExperiment().getMeasurementsByCallStructureIdx(e.getKey()).get(e.getKey()).stream()
                    .filter(m->m instanceof Measurement.TrackMeasurement && !(m instanceof MultiThreaded))
                    .map(m -> (Measurement.TrackMeasurement)m)
                    .filter(m->measurementMissing.test(pt, m)) // only test on trackhead object
                    .forEach(m-> nonParallelTrackMeasurements.add(new Pair<>(m, pt))));
            int subTaskNumber = 0;
            if (!nonParallelTrackMeasurements.isEmpty()) {
                subTaskNumber+=nonParallelTrackMeasurements.size();
            }
            // count parallel measurement on tracks -
            int parallelMeasCount = (int)e.getValue().stream().filter(m->m instanceof Measurement.TrackMeasurement && (m instanceof MultiThreaded) ).count();
            if (parallelMeasCount>0) {
                subTaskNumber+=allParentTracks.size() * parallelMeasCount;
            }
            // count measurements on objects
            List<Measurement.ObjectMeasurement> measObj = dao.getExperiment().getMeasurementsByCallStructureIdx(e.getKey()).get(e.getKey()).stream()
                    .filter(m->m instanceof Measurement.ObjectMeasurement).map(m -> (Measurement.ObjectMeasurement)m).collect(Collectors.toList());
            if (!measObj.isEmpty()) subTaskNumber+=measObj.size();
            if (subTaskNumber>0 && pcb!=null) pcb.setSubtaskNumber(subTaskNumber);
            if (pcb!=null) pcb.setSubTaskMessage("Measurements on: "+(e.getKey()<0 ? "Viewfield" : dao.getExperiment().getStructure(e.getKey()).getName()));
            if (!nonParallelTrackMeasurements.isEmpty()) containsObjects=true;
            if (!nonParallelTrackMeasurements.isEmpty()) {
                Function<Measurement, Set<Integer>> modifiedOC = m -> m.getMeasurementKeys().stream().map(MeasurementKey::getStoreStructureIdx).collect(Collectors.toSet());
                Map<SegmentedObject, Set<Integer>> modifiedOCByTH = nonParallelTrackMeasurements.stream().reduce(
                    new HashMap<>(),
                    (map, p) -> {
                        Set<Integer> ocs = map.get(p.value);
                        if (ocs==null) map.put(p.value, modifiedOC.apply(p.key));
                        else ocs.addAll(modifiedOC.apply(p.key));
                        return map;
                    }, (map1, map2) -> {
                        for (Entry<SegmentedObject, Set<Integer>> ee : map2.entrySet()) {
                            Set<Integer> ocs = map1.get(ee.getKey());
                            if (ocs==null) map1.put(ee.getKey(), ee.getValue());
                            else ocs.addAll(ee.getValue());
                        }
                        return map1;
                    });

                nonParallelTrackMeasurements.stream().map(p->p.value).distinct()
                        .forEach(th -> {
                            Set<Integer> oc = modifiedOCByTH.get(th);
                            if (oc!=null) {
                                List<SegmentedObject> track = allParentTracks.get(th);
                                oc.forEach(idx -> track.forEach(o -> o.getChildren(idx).forEach(SegmentedObject::getMeasurements)));
                            }
                        }); // retrieve all measurement objects to avoid thread idle at measurement creation
                //if (pbb!=null) pcb.log("Executing: #"+nonParallelTrackMeasurements.size()+" non-multithreaded track measurements");
                try {
                    ThreadRunner.executeAndThrowErrors(nonParallelTrackMeasurements.parallelStream(), p -> {
                        //pcb.log("performing: "+p.key+"@"+p.value);
                        p.key.performMeasurement(getTrackArg.apply(p.key, p.value));
                        if (pcb != null) pcb.incrementSubTask();
                    });
                } catch (MultipleException me) {
                    globE.addExceptions(me.getExceptions());
                }
            }
            // parallel measurement on tracks -> give all resources to the measurement and perform track by track
            if (parallelMeasCount>0) {
                //if (pcb!=null) pcb.log("Executing: #" + parallelMeasCount * allParentTracks.size() + " multithreaded track measurements");
                try {
                    ThreadRunner.executeAndThrowErrors(allParentTracks.keySet().stream(), pt -> {
                        dao.getExperiment().getMeasurementsByCallStructureIdx(e.getKey()).get(e.getKey()).stream()
                                .filter(m -> m instanceof Measurement.TrackMeasurement && (m instanceof MultiThreaded))
                                .map(m -> (Measurement.TrackMeasurement)m)
                                .forEach(m -> {
                                    if (measurementMissing.test(pt, m)) { // only test on trackhead object
                                        ((MultiThreaded) m).setMultiThread(true);
                                        ProgressContext.run(pcb, () -> m.performMeasurement(getTrackArg.apply(m, pt))); // run on this thread: measurements that predict report their progress through the context
                                    }
                                    if (pcb != null) pcb.incrementSubTask(); // also when skipped, so that the count matches the sub-task number
                                });
                    });
                } catch (MultipleException me) {
                    globE.addExceptions(me.getExceptions());
                }
            }
            int allObCount = allParentTracks.values().stream().mapToInt(List::size).sum();
            
            // measurements on objects
            measObj.forEach(m-> {
                //if (pcb!=null) pcb.log("Executing Measurement: "+m.getClass().getSimpleName()+" on #"+allObCount+" objects");
                Stream<SegmentedObject> callObjectStream = StreamConcatenation.concat((Stream<SegmentedObject>[])filteredParentTracks.values().stream().map(l->l.parallelStream()).toArray(s->new Stream[s]));
                try {
                    //callObjectStream.sequential().filter(o->measurementMissing.test(o, m)).forEach(o->m.performMeasurement(o));
                    ThreadRunner.executeAndThrowErrors(callObjectStream.filter(o->measurementMissing.test(o, m)), o->m.performMeasurement(o));
                } catch(MultipleException me) {
                    globE.addExceptions(me.getExceptions());
                } catch (Core.StopException se) { // stopped: measurements are not stored
                    throw se;
                } catch (Throwable t) {
                    globE.addExceptions(new Pair<>(dao.getPositionName()+"/objectClassIdx:"+e.getKey()+"/measurement"+m.getClass().getSimpleName(), t));
                } finally {
                    if (pcb!=null) pcb.incrementSubTask();
                }
            });
            if (pcb!=null) pcb.incrementProgress();
            if (!containsObjects && allObCount>0) containsObjects = e.getValue().stream().filter(m->m instanceof Measurement.ObjectMeasurement).findAny().orElse(null)!=null;
        }
        long t1 = System.currentTimeMillis();
        final Set<SegmentedObject> allModifiedObjects = new HashSet<>();
        for (List<Measurement> lm : measurements.values()) {
            for (int sOut : getOutputStructures(lm)) {
                for (SegmentedObject root : roots) {
                    root.getChildren(sOut).filter(o->o.getMeasurements().modified()).forEachOrdered(allModifiedObjects::add);
                }
            }
        }
        logger.debug("measurements on field: {}: computation time: {}, #modified objects: {}", dao.getPositionName(), t1-t0, allModifiedObjects.size());
        if (pcb!=null) pcb.setSubTaskMessage("Storing measurements");
        Core.checkStop(); // stopped: measurements are not stored
        dao.upsertMeasurements(allModifiedObjects);
        if (pcb!=null) pcb.incrementProgress();
        if (!globE.isEmpty()) throw globE;
        if (containsObjects && allModifiedObjects.isEmpty()) {
            //throw new RuntimeException("No Measurement preformed");
        }
    }

    // apply filter to children. children can be a subset of parent objects. if new objects are created they are added to parent, and relabeled
    public static List<SegmentedObject> applyFilterToSegmentedObjects(SegmentedObject parent, List<SegmentedObject> children, BiFunction<SegmentedObject, RegionPopulation, RegionPopulation> filter, boolean requiresRelativeLandmark, SegmentedObjectFactory factory, boolean allowOverlap, boolean relabel, Set<SegmentedObject> modifiedObjects) {
        if (children.isEmpty()) return Collections.emptyList();
        int structureIdx = SegmentedObjectUtils.keepOnlyObjectsFromSameStructureIdx(children);
        List<SegmentedObject> allChildren;
        List<Region> allChildrenR;
        Map<Region, SegmentedObject> regionMapSO;
        if (allowOverlap) {
            allChildren = children;
            allChildrenR = allChildren.stream().map(SegmentedObject::getRegion).collect(Collectors.toList());
            regionMapSO = children.stream().collect(Collectors.toMap(SegmentedObject::getRegion, so->so));
        } else { // need to include all neighboring children as well
            Map<Region, Set<Voxel>> contours = children.stream().map(SegmentedObject::getRegion).collect(Collectors.toMap(r->r, Region::getContour));
            //characteristic size to define neighbors
            double size = contours.values().stream().mapToDouble(c -> GeometricalMeasurements.getFeretMax(c, parent.getScaleXY(), parent.getScaleZ())).max().getAsDouble();
            Predicate<Region> isNeighbor = cand -> contours.entrySet().stream()
                    .anyMatch(e -> BoundingBox.outerDistance(cand.getBounds(), e.getKey().getBounds())<=size && GeometricalMeasurements.getDistance(cand.getContour(), contours.get(e.getKey()), parent.getScaleXY(), parent.getScaleZ())<=size);
            allChildren = parent.getChildren(structureIdx).filter(c -> contours.containsKey(c.getRegion()) || isNeighbor.test(c.getRegion()) ).collect(Collectors.toList());
            regionMapSO = new HashMap<>(allChildren.size());
            allChildrenR = allChildren.stream().map(so -> {
                Region r = !contours.containsKey(so.getRegion()) ? so.getRegion().duplicate() : so.getRegion();
                regionMapSO.put(r, so);
                return r;
            }).collect(Collectors.toList());
        }

        RegionPopulation pop = new RegionPopulation(allChildrenR, parent.getMaskPropertiesForObjects(structureIdx, allChildrenR));
        if (requiresRelativeLandmark && !parent.isRoot()) {
            pop.translate(parent.getBounds().duplicate().reverseOffset(), false); // go back to relative landmark for post-filter
        }
        pop = filter.apply(parent, pop);
        if (requiresRelativeLandmark) {
            if (!parent.isRoot()) {
                Offset off = parent.getBounds();
                pop.translate(off, true); // go back to absolute landmark
                // also translate old regions only if there were not translated back (i.e. new regions were created by post filter)
                allChildren.stream().map(SegmentedObject::getRegion).filter(r -> !r.isAbsoluteLandMark()).forEach(r -> {
                    r.translate(off);
                    r.setIsAbsoluteLandmark(true);
                });
            } else pop.getRegions().forEach(r -> r.setIsAbsoluteLandmark(true));
        }

        // map new regions to segmented objects
        List<SegmentedObject> toRemove=null;
        // first try to map regions with segmented object by hashcode (same region instance)
        List<Region> newRegions = pop.getRegions();
        Iterator<Region> it = newRegions.iterator();
        while (it.hasNext()) {
            SegmentedObject so = regionMapSO.get(it.next());
            if (so!=null) {
                it.remove();
                allChildren.remove(so);
                boolean toModify = allowOverlap || children.remove(so);
                if (toModify && modifiedObjects!=null) modifiedObjects.add(so);
            }
        }

        // then if there are unmapped objects -> map by overlap
        if (!allChildren.isEmpty() && !newRegions.isEmpty()) { // max overlap matching
            OverlapMatcher<Region> matcher = new OverlapMatcher<>(OverlapMatcher.regionOverlap(null, null));
            Map<Region, OverlapMatcher.Overlap<Region>> oldMaxOverlap = new HashMap<>();
            Map<Region, OverlapMatcher.Overlap<Region>> newMaxOverlap = new HashMap<>();
            List<Region> oldR = allChildren.stream().map(SegmentedObject::getRegion).collect(Collectors.toList());
            matcher.addMaxOverlap(oldR, newRegions, oldMaxOverlap, newMaxOverlap);
            // edge case: if 2 objects match the same new object: resolve conflict
            allChildren.stream().filter(c -> oldMaxOverlap.get(c.getRegion())!=null).collect(Collectors.groupingBy(c -> oldMaxOverlap.get(c.getRegion()).o2)).forEach((newO, oldL) -> {
                if (oldL.size()>1) {
                    //logger.debug("new: {} matches: {}", newO.getLabel(), oldL.stream().mapToInt(o -> o.getRegion().getLabel()).toArray());
                    oldL.sort( Comparator.comparingDouble( old -> -oldMaxOverlap.get(old.getRegion()).overlap ) ); // max overlap first
                    oldL.remove(0); // discard max overlap
                    for (SegmentedObject old : oldL) {
                        Map.Entry<Region, OverlapMatcher.Overlap<Region>> newO2 = newMaxOverlap.entrySet().stream()
                                .filter( e -> e.getValue().o1.equals(old.getRegion())) // look for new max overlap that overlap with this old object
                                .filter(e -> oldMaxOverlap.values().stream().noneMatch(o -> o.o2.equals(e.getValue().o2))) // the new max overlap should not be the max of another old
                                .max( Comparator.comparingDouble( e -> e.getValue().overlap)).orElse(null);

                        if (newO2 != null) oldMaxOverlap.put(old.getRegion(), newO2.getValue());
                        else oldMaxOverlap.remove(old.getRegion());
                    }
                }
            });
            for (SegmentedObject o : allChildren) {
                boolean toModify = allowOverlap || children.contains(o);
                OverlapMatcher.Overlap<Region> maxNew = oldMaxOverlap.remove(o.getRegion());
                if (maxNew==null) {
                    if (toModify) {
                        if (toRemove == null) toRemove = new ArrayList<>();
                        toRemove.add(o);
                    }
                } else {
                    newRegions.remove(maxNew.o2);
                    if (toModify) {
                        // copy some region attributes to avoid loosing them
                        if (o.getAttribute("Category") != null) {
                            maxNew.o2.setCategory(o.getAttribute("Category", 0), o.getAttribute("CategoryProbability", 1.));
                        }
                        factory.setRegion(o, maxNew.o2);
                        if (modifiedObjects != null) modifiedObjects.add(o);
                    }
                }
            }
        } else if (!children.isEmpty()) {
            toRemove=children;
        }
        //logger.debug("total before modification: {} added: {} removed: {} ", parent.getChildren(structureIdx).count(), newRegions.size(), toRemove==null ? 0 : toRemove.size());
        if (!newRegions.isEmpty()) { // create unmatched objects
            Stream<SegmentedObject> s = parent.getChildren(structureIdx);
            List<SegmentedObject> newChildren = s==null ? new ArrayList<>(newRegions.size()) : s.collect(Collectors.toList());
            int startLabel = newChildren.stream().mapToInt(o->o.getRegion().getLabel()).max().orElse(0)+1;
            //logger.debug("creating {} objects starting from label: {}", newRegions, startLabel);
            for (Region r : newRegions) {
                SegmentedObject o =  new SegmentedObject(parent.getFrame(), structureIdx, startLabel++, r, parent);
                newChildren.add(o);
                if (modifiedObjects!=null) modifiedObjects.add(o);
            }
            factory.setChildren(parent, newChildren);
            if (relabel) factory.relabelChildren(parent);
        }
        if (toRemove==null) return Collections.emptyList();
        return toRemove;
    }


    private static Set<Integer> getOutputStructures(List<Measurement> mList) {
        Set<Integer> l = new HashSet<>(5);
        for (Measurement m : mList) for (MeasurementKey k : m.getMeasurementKeys()) l.add(k.getStoreStructureIdx());
        return l;
    }
}
