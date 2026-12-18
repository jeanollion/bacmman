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
package bacmman.configuration.experiment;

import bacmman.configuration.parameters.*;
import bacmman.core.Core;
import bacmman.data_structure.DiskBackedImageManagerProvider;
import bacmman.data_structure.SegmentedObjectAccessor;
import bacmman.data_structure.TrackImage;
import bacmman.data_structure.dao.*;
import bacmman.data_structure.input_image.InputImage;
import bacmman.data_structure.input_image.InputImagesImpl;
import bacmman.data_structure.image_container.MultipleImageContainer;
import bacmman.data_structure.SegmentedObject;

import static bacmman.data_structure.SegmentedObjectUtils.setTrackLinks;
import bacmman.image.BlankMask;

import java.io.File;
import java.io.IOException;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import bacmman.data_structure.dao.DiskBackedImageManagerImageDAO;
import bacmman.utils.JSONUtils;
import bacmman.utils.Utils;
import org.json.simple.JSONObject;

import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 *
 * @author Jean Ollion
 */
public class Position extends ContainerParameterImpl<Position> implements ListElementErasable {
    
    private MultipleImageContainer sourceImages;
    PreProcessingChain preProcessingChain=new PreProcessingChain("Pre-Processing", false);
    BoundedNumberParameter defaultTimePoint = new BoundedNumberParameter("Default TimePoint", 0, defaultTP, 0, null).setHint("Frame used by default by transformations that requires a single frame");
    volatile InputImagesImpl inputImages;
    public static final int defaultTP = 50;
    private final Map<Integer, Integer> channelMapSizeZ = new HashMap<>();
    volatile ImageDAO originalImageDAO;
    volatile DiskBackedTempImageDAO tempImageDAO;
    DiskBackedImageManagerImageDAO imageDAO;
    @Override
    public Object toJSONEntry() {
        JSONObject res= new JSONObject();
        res.put("name", name);
        if (sourceImages!=null) {
            sourceImages.setPath(getExperiment().getPath());
            res.put("images", sourceImages.toJSONEntry());
        }
        this.getEndTrimFrame();
        res.put("preProcessingChain", preProcessingChain.toJSONEntry());
        res.put("defaultFrame", defaultTimePoint.toJSONEntry());

        // record sizeZ per channel
        boolean missingSizeZ = channelMapSizeZ.size() != getExperiment().getChannelImageCount(true);
        if (missingSizeZ && getImageDAO() != null && !getImageDAO().isEmpty()) {
            for (int c = 0; c < getExperiment().getChannelImageCount(true); ++c) {
                try { getSizeZ(c); } catch (RuntimeException e) { }
            }
        }
        int[] sizeZC = IntStream.range(0, channelMapSizeZ.keySet().stream().mapToInt(i->i).max().orElse(0)).map(c -> channelMapSizeZ.getOrDefault(c, -1)).toArray();
        res.put("sizeZC", JSONUtils.toJSONArray(sizeZC));
        return res;
    }

    @Override
    public void initFromJSONEntry(Object jsonEntry) {
        JSONObject jsonO = (JSONObject)jsonEntry;
        name = (String)jsonO.get("name");
        preProcessingChain.initFromJSONEntry(jsonO.get("preProcessingChain"));
        defaultTimePoint.initFromJSONEntry(jsonO.get("defaultFrame"));
        if (jsonO.containsKey("images")) {
            sourceImages = MultipleImageContainer.createImageContainerFromJSON(getExperiment().getPath(), (JSONObject)jsonO.get("images"));
            if (sourceImages.fromOmero()) sourceImages.setOmeroGateway(getExperiment().getOmeroGateway());
            initFrameParameters();
        }
        if (jsonO.containsKey("sizeZC")) {
            int[] sizeZC = JSONUtils.fromIntArray((List)jsonO.get("sizeZC"));
            for (int c = 0; c<sizeZC.length; ++c) {
                if (sizeZC[c]>0) channelMapSizeZ.put(c, sizeZC[c]);
            }
        }
    }
    
    public Position(String name) {
        super(name);
        initChildList();
        if (sourceImages!=null && sourceImages.fromOmero()) sourceImages.setOmeroGateway(getExperiment().getOmeroGateway());
    }

    @Override
    public boolean isEmphasized() {
        return false;
    }
    public int getIndex() {
        if (getParent()==null) return -1;
        return getParent().getIndex(this);
    }
    
    @Override
    protected void initChildList() {
        //logger.debug("MF: {}, init list..", name);
        //if (defaultTimePoint==null) defaultTimePoint = new TimePointParameter("Default Frame", defaultTP, false);
        initChildren(preProcessingChain, defaultTimePoint);
    }
    
    public void setPreProcessingChains(PreProcessingChain ppc) {
        preProcessingChain.setContentFrom(ppc);
    }
    
    public PreProcessingChain getPreProcessingChain() {
        return preProcessingChain;
    }
    public int getEndTrimFrame() {
        if (preProcessingChain.trimFrames.getValuesAsInt()[1]==0 && sourceImages!=null) return sourceImages.getFrameNumber()-1;
        return preProcessingChain.trimFrames.getValuesAsInt()[1];
    }
    public int getStartTrimFrame() {
        return preProcessingChain.trimFrames.getValuesAsInt()[0];
    }
    public boolean singleFrame(int structureIdx) {
        if (sourceImages==null) return false;
        int channelIdx = getExperiment().getChannelImageIdx(structureIdx);
        return singleFrameChannel(channelIdx);
    }
    public boolean singleFrameChannel(int channelIdx) {
        if (sourceImages==null) return false;
        if (channelIdx >= getExperiment().getChannelImageCount(true)) return false; // channel has been removed (e.g. when freeing images stored before removal)
        return sourceImages.singleFrame(getExperiment().getSourceChannel(channelIdx));
    }
    public double getCalibratedTimePoint(int t, int c, int z) {
        if (sourceImages == null) return Double.NaN;
        return sourceImages.getCalibratedTimePoint(t, c, z);
    }
    public ImageDAO getImageDAO() {
        createImageDAO();
        return imageDAO;
    }

    /** Write to disk the pre-processed images held in a write buffer by the DAOs of this position (ZarrImageDAO
     * buffers the frames of a compressed multi-frame chunk block until they are all written or flushed): called when
     * the pre-processing of the position ends, so that any later DAO instance reads all the frames from disk. */
    public void flushPreProcessedImages() throws IOException {
        if (imageDAO != null) imageDAO.flush();
        // the pre-processing writes through the original DAO (which may not be the source of the image manager DAO)
        if (originalImageDAO != null && (imageDAO == null || imageDAO.getSourceImageDAO() != originalImageDAO)) originalImageDAO.flush();
    }
    /**
     * Deletes the stored pre-processed images of this position in both storage formats (TIFF folder and Zarr store)
     * and releases its pre-processed image DAOs and input images, so that they are re-created with the storage selected
     * in the pre-processing chain. Called before the position is pre-processed: the new images are written in the
     * selected format (otherwise the DAO falls back to the format that holds the existing images), and a Zarr store
     * starts empty (its shards are append-only for compressed chunks: re-written frames would leave unused bytes).
     * Does nothing if the pre-processed images are read from the original of a local copy.
     */
    public void erasePreProcessedImages() {
        String redirected = bacmman.core.localcopy.LocalCopies.getPreProcessedImageDirectory(getExperiment().getPath(), getName());
        if (redirected != null) {
            logger.warn("pre-processed images of position {} are read from the original of a local copy ({}): not erased", getName(), redirected);
            return;
        }
        freeMemoryImages(false, true); // close the open images and shard files before deleting them
        String dir = getExperiment().getOutputImageDirectory();
        if (dir == null) return;
        File posDir = new File(dir, getName());
        Utils.deleteDirectory(new File(posDir, "pre_processed").getPath());
        Utils.deleteDirectory(new File(posDir, ZarrImageDAO.STORE_DIR_NAME).getPath());
    }
    public DiskBackedTempImageDAO getTempImageDAO() {
        if (tempImageDAO ==null || !tempImageDAO.isValid()) { // not valid: disk-backed managers have been cleared
            synchronized(this) {
                if (tempImageDAO ==null || !tempImageDAO.isValid()) {
                    String tmpDir = DiskBackedImageManagerProvider.getPreProcessingTempDirectory(Paths.get(getExperiment().getOutputImageDirectory()), getName(), true);
                    tempImageDAO = new DiskBackedTempImageDAO(tmpDir, this::singleFrameChannel); // images are written to disk only when memory is needed
                }
            }
        }
        return tempImageDAO;
    }

    private void createImageDAO() {
        if (originalImageDAO ==null) {
            synchronized(this) {
                if (originalImageDAO ==null) {
                    String dir = bacmman.core.localcopy.LocalCopies.getPreProcessedImageDirectory(getExperiment().getPath(), getName()); // local copy: images may be read from the original
                    originalImageDAO = createOriginalImageDAO(dir != null ? dir : getExperiment().getOutputImageDirectory());
                }
            }
        }
        String tmpDir = DiskBackedImageManagerProvider.getTempDirectory(Paths.get(getExperiment().getOutputImageDirectory()).resolve(getName()), true);
        if (this.getPreProcessingChain().isEmpty(true))  { // ensure bybass DAO if no pre-filters have been set
            if (imageDAO !=null && imageDAO.getSourceImageDAO() instanceof BypassImageDAO) {
                ((BypassImageDAO) imageDAO.getSourceImageDAO()).updateXP(this.getExperiment()); // in case duplicated channels have been modified
                return;
            }
            synchronized(this) {
                if (imageDAO !=null && imageDAO.getSourceImageDAO() instanceof BypassImageDAO) {
                    ((BypassImageDAO) imageDAO.getSourceImageDAO()).updateXP(this.getExperiment()); // in case duplicated channels have been modified
                    return;
                }
                boolean ppFilesExist = !originalImageDAO.isEmpty();
                if (ppFilesExist && imageDAO!=null && !(imageDAO.getSourceImageDAO() instanceof BypassImageDAO)) {
                    return;
                }
                if (!ppFilesExist) {
                    if (sourceImages != null) imageDAO = Core.getDiskBackedManager(getName(), new BypassImageDAO(this.getExperiment(), this.sourceImages), tmpDir, true);
                }
                else imageDAO = Core.getDiskBackedManager(getName(), originalImageDAO, tmpDir, true); // image have been pre-filtered
            }
        } else { // ensure not bypass DAO
            if (imageDAO == null || imageDAO.getSourceImageDAO() instanceof BypassImageDAO) { // not init or bypass but pre-filters have been added
                synchronized (this) {
                    if (imageDAO == null || imageDAO.getSourceImageDAO() instanceof BypassImageDAO) {
                        imageDAO = Core.getDiskBackedManager(getName(), originalImageDAO, tmpDir, true); // will clear old DAO if existing
                    }
                }
            }
        }
    }
    /**
     * DAO of the pre-processed images of this position, from the "Pre-processed image storage" parameter of the
     * pre-processing chain of this position (TIFF: one file per frame, default; Zarr: one sharded array per channel).
     * If the chosen format has no data but the other format has data in the directory, the one that has data is opened
     * (so that changing the parameter never hides existing images).
     */
    private ImageDAO createOriginalImageDAO(String dir) {
        PreProcessedImageStorage storage = getPreProcessingChain().getPreProcessedImageStorage();
        boolean zarr = storage.useZarrStorage();
        if (zarr) {
            ZarrImageDAO zarrDAO = new ZarrImageDAO(getName(), dir, this::singleFrameChannel, () -> getFrameNumber(false), storage.getZarrImageLayout());
            if (zarrDAO.isEmpty() && hasTiffImages(dir)) {
                logger.info("no Zarr pre-processed images for position {} but TIFF images are stored in {}: using them", getName(), dir);
                return new LocalTIFImageDAO(getName(), dir, this::singleFrameChannel);
            }
            return zarrDAO;
        } else {
            LocalTIFImageDAO tifDAO = new LocalTIFImageDAO(getName(), dir, this::singleFrameChannel);
            if (!hasTiffImages(dir)) {
                try {
                    ZarrImageDAO zarrDAO = new ZarrImageDAO(getName(), dir, this::singleFrameChannel, () -> getFrameNumber(false), storage.getZarrImageLayout());
                    if (!zarrDAO.isEmpty()) {
                        logger.info("no TIFF pre-processed images for position {} but Zarr arrays are stored in {}: using them", getName(), dir);
                        return zarrDAO;
                    }
                } catch (IllegalArgumentException e) {
                    logger.warn("invalid Zarr image layout for position {}: {}", getName(), e.getMessage());
                }
            }
            return tifDAO;
        }
    }

    /** @return true if the directory contains TIFF pre-processed images ({@code <dir>/<position>/pre_processed/*.tif}) */
    private static boolean hasTiffImages(String dir) {
        File[] files = new File(dir, "pre_processed").listFiles();
        if (files==null) return false;
        for (File f : files) if (f.getName().endsWith(".tif")) return true;
        return false;
    }

    public boolean inputImagesInstantiated() {
        return inputImages != null;
    }
    public boolean sourceImagesLinked() {
        return sourceImages!=null && !sourceImages.isEmpty();
    }

    public InputImagesImpl createInputImages(ImageDAO dao, ImageDAO tempDAO) {
        int tpOff = getStartTrimFrame();
        int tpNp = getEndTrimFrame() - tpOff+1;
        int[] duplicatedChannelSources = getExperiment().getDuplicatedChannelSources();
        InputImage[][] res = new InputImage[sourceImages.getChannelNumber()+duplicatedChannelSources.length][];
        for (int c = 0; c<res.length; ++c) {
            int inputC = c<sourceImages.getChannelNumber() ? c : duplicatedChannelSources[c-sourceImages.getChannelNumber()];
            res[c] = sourceImages.singleFrame(inputC) ? new InputImage[1] : new InputImage[tpNp];
            for (int t = 0; t<res[c].length; ++t) {
                res[c][t] = new InputImage(inputC, c, t+tpOff, t, name, sourceImages, dao,tempDAO);
                if (preProcessingChain.useCustomScale()) res[c][t].overwriteCalibration(preProcessingChain.getScaleXY(), preProcessingChain.getScaleZ());
            }
        }
        int defTp = defaultTimePoint.getValue().intValue()-tpOff;
        if (defTp<0) defTp=0;
        if (defTp>=tpNp) defTp=tpNp-1;
        String tmpDir = DiskBackedImageManagerProvider.getTempDirectory(Paths.get(getExperiment().getOutputImageDirectory()), true);
        return new InputImagesImpl(res, defTp, getExperiment().getFocusChannelAndAlgorithm(), tmpDir).setMinFrame(tpOff);
    }
    public InputImagesImpl getInputImages() {
        if (inputImages !=null && inputImages.getFrameNumber()!=getFrameNumber(false)) {
            logger.warn("current inputImages has: {} frames while there are {} input images", inputImages.getFrameNumber(), getFrameNumber(false));
        }
        if (inputImages ==null) { // || inputImages.getFrameNumber()!=getTimePointNumber(false) // should be flushed when modified from gui
            synchronized(this) {
                if (inputImages ==null) { //inputImages.getFrameNumber()!=getTimePointNumber(false)
                    logger.debug("generate input images with {} frames (old: {}) ", getFrameNumber(false), inputImages !=null? inputImages.getFrameNumber() : "null");
                    if (originalImageDAO == null) createImageDAO();
                    if (originalImageDAO ==null || sourceImages==null) return null;
                    inputImages = createInputImages(originalImageDAO, getTempImageDAO());
                    logger.debug("creation input images: def tp: {}, frames: {} ([{}; {}]), channels: {}", inputImages.getDefaultTimePoint(), inputImages.getFrameNumber(), getStartTrimFrame(),getEndTrimFrame() , inputImages.getChannelNumber());
                }
            }
        } else {
            synchronized(this) {
                int defTp = defaultTimePoint.getValue().intValue() - getStartTrimFrame();
                if (defTp < 0) defTp = 0;
                if (defTp >= inputImages.getFrameNumber()) defTp = inputImages.getFrameNumber() - 1;
                inputImages.setDefaultTimePoint(defTp);
            }
        }
        return inputImages;
    }
    // free memory, do not erase images stored on disk (except for temp images)
    public void freeMemoryImages(boolean raw, boolean preProcessed, Position... avoidFlush) {
        if (preProcessed && inputImages !=null) {
            inputImages.freeMemory();
            inputImages = null;
        }
        if (raw && sourceImages!=null) {
            if (avoidFlush==null || avoidFlush.length==0 || Stream.of(avoidFlush).allMatch(p -> sourceImages!=p.sourceImages)) sourceImages.freeMemory();
            else logger.debug("avoided clear shared sourceImage: {} with {}", getName(), Stream.of(avoidFlush).map(Position::getName).collect(Collectors.toList()));
        }
        if (imageDAO!=null) {
            imageDAO.freeMemory();
            imageDAO=null;
        }
        if (originalImageDAO !=null) {
            originalImageDAO.freeMemory();
            originalImageDAO =null;
        }
        if (tempImageDAO != null) {
            tempImageDAO.eraseAll();
            tempImageDAO = null;
        }
    }
    
    public BlankMask getMask() throws IOException {
        BlankMask mask = getImageDAO().getPreProcessedImageProperties(0);
        if (mask==null) return null;
        if (mask.sizeZ()>1) mask = new BlankMask(mask.sizeX(), mask.sizeY(), 1);
        else mask.resetOffset();
        mask.setCalibration(getScaleXY(), getScaleZ());
        return mask;
    }
    
    public  List<SegmentedObject> createRootObjects(ObjectDAO dao) throws IOException {
        int frameNumber = getFrameNumber(false);
        List<SegmentedObject> res = new ArrayList<>(frameNumber);
        BlankMask mask = getMask();
        if (mask==null) {
            logger.info("Could not initiate root objects, perform preProcessing first");
            return null;
        }
        for (int t = 0; t<frameNumber; ++t) res.add(dao.getMasterDAO().getAccess().createRoot(t, mask, dao));
        setOpenedImageToRootTrack(res, dao.getMasterDAO().getAccess());
        setTrackLinks(res);
        return res;
    }

    public void setOpenedImageToRootTrack(List<SegmentedObject> rootTrack, SegmentedObjectAccessor accessor) {
        if (inputImages ==null) return;
        for (int channelIdx = 0; channelIdx<getExperiment().getChannelImageCount(true); ++channelIdx) {
            final int cIdx = channelIdx;
            rootTrack.stream().filter(root -> inputImages.imageOpened(cIdx, root.getFrame())).forEach(root-> {
                try {
                    accessor.setRawImage(root, cIdx, inputImages.getImage(cIdx, root.getFrame()));
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
        }
    }
    
    public Experiment getExperiment() {
        return (Experiment) parent.getParent();
    }
    
    public float getScaleXY(){
        if (!preProcessingChain.useCustomScale()) {
            if (sourceImages!=null && sourceImages.getScaleXY()!=0) return sourceImages.getScaleXY();
            else return 1;
        } else return (float)preProcessingChain.getScaleXY();
        
    }
    public float getScaleZ(){
        if (!preProcessingChain.useCustomScale()) {
            if (sourceImages!=null && sourceImages.getScaleZ()!=0) return sourceImages.getScaleZ();
            else return 1;
        } else return (float)preProcessingChain.getScaleZ();
    }
    public double getFrameDuration() {
        return preProcessingChain.getFrameDuration();
    }
    
    public int getFrameNumber(boolean raw) {
        if (sourceImages!=null) {
            if (raw) return sourceImages.getFrameNumber();
            else return getEndTrimFrame() - getStartTrimFrame()+1;
        }
        else return 0;
    }

    public int getDefaultTimePoint() {
        return defaultTimePoint.getValue().intValue();
    }
    public Position setDefaultFrame(int frame) {
        this.defaultTimePoint.setValue(frame);
        return this;
    }
    public void recomputeSizeZ() {
        channelMapSizeZ.clear();
        for (int c = 0; c<getExperiment().getChannelImageCount(true); ++c) getSizeZ(c);
    }
    public int getSizeZ(int channelIdx) {
        /*try {
            logger.debug("get size Z channel: {} -> {}. prop: {}", channelIdx, channelMapSizeZ.get(channelIdx), getImageDAO().getPreProcessedImageProperties(channelIdx));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }*/
        if (channelMapSizeZ.containsKey(channelIdx)) return channelMapSizeZ.get(channelIdx);
        else {
            synchronized (channelMapSizeZ) {
                if (channelMapSizeZ.containsKey(channelIdx)) return channelMapSizeZ.get(channelIdx);
                else {
                    getImageDAO();
                    if (sourceImages != null && getPreProcessingChain().isEmpty(true) && originalImageDAO.isEmpty()) { // get from source image DAO
                        int sizeZ = sourceImages.getSizeZ(getExperiment().getSourceChannel(channelIdx)); // if duplicated -> get source channel
                        if (channelIdx == getExperiment().getSourceChannel(channelIdx)) channelMapSizeZ.put(channelIdx, sizeZ); // only store if not duplicated
                        return sizeZ;
                    }
                    try {
                        BlankMask props = getImageDAO().getPreProcessedImageProperties(channelIdx);
                        channelMapSizeZ.put(channelIdx, props.sizeZ());
                        return props.sizeZ();
                    } catch (IOException e) {
                        // legacy : images could be stored as track images
                        TrackImage.TrackImageDAO trackImageDAO = new TrackImage.TrackImageDAO(getName(), getExperiment().getOutputImageDirectory());
                        for (int oc = -1; oc<getExperiment().getStructureCount(); ++oc) {
                            if (!trackImageDAO.isEmpty(oc)) {
                                try {
                                    int sizeZ = trackImageDAO.getSizeZ(oc, channelIdx);
                                    channelMapSizeZ.put(channelIdx, sizeZ);
                                    return sizeZ;
                                } catch (IOException ex) {}
                            }
                        }
                        //Core.userLog("Error getting sizeZ at position: "+this.name+ " "+e.getMessage());
                        //logger.error("Error getting sizeZ", e);
                        throw new RuntimeException(e);
                    }

                }
            }
        }
    }
    
    /**
     * @return container of the input images of this position, or null if images are not imported
     */
    public MultipleImageContainer getSourceImages() {
        return sourceImages;
    }

    public void setImages(MultipleImageContainer images) {
        this.sourceImages=images;
        if (images.fromOmero()) images.setOmeroGateway(getExperiment().getOmeroGateway());
        logger.debug("setting images: from omero: {}, gateway null ? {}", images.fromOmero(), getExperiment().getOmeroGateway()==null);
        this.inputImages =null;
        initFrameParameters();
    }

    private void initFrameParameters() {
        if (sourceImages!=null) {
            int frameNb = sourceImages.getFrameNumber();
            preProcessingChain.trimFrames.setUpperBound(frameNb-1);
            if (preProcessingChain.trimFrames.getValuesAsInt()[1]<0 || preProcessingChain.trimFrames.getValuesAsInt()[1]>=frameNb) preProcessingChain.trimFrames.setValue(0, 1);
            defaultTimePoint.setUpperBound(frameNb-1);
            if (defaultTimePoint.getValue().intValue()>frameNb-1) defaultTimePoint.setValue(frameNb-1);
        }
    }

    void setDefaultTimePointBounds() {
        int[] bds = preProcessingChain.trimFrames.getValuesAsInt();
        defaultTimePoint.setLowerBound(bds[0]);
        defaultTimePoint.setUpperBound(bds[1]);
        if (!defaultTimePoint.isValid()) {
            int dTP = defaultTimePoint.getValue().intValue();
            if (dTP<bds[0]) defaultTimePoint.setValue(bds[0]);
            else defaultTimePoint.setValue(bds[1]);
        }
    }
    
    @Override public Position duplicate() {
        Position mf = super.duplicate();
        if (sourceImages!=null) mf.setImages(sourceImages.duplicate());
        transferStateArguments(this, mf);
        return mf;
    }
    
    @Override
    public String toString() {
        if (sourceImages!=null) return name+ " [#"+getIndex()+ ("][#frames:"+getFrameNumber(false)) +"]";
        return name + " [no images]";
    }
    
    @Override
    public void removeFromParent() { // when removed from GUI
        super.removeFromParent();
        
    }
    
    @Override 
    public void setContentFrom(Parameter other) {
        super.setContentFrom(other);
        if (other instanceof Position) {
            Position otherP = (Position) other;
            if (otherP.sourceImages!=null) sourceImages = otherP.sourceImages.duplicate();
        }
        if (this instanceof Deactivable && other instanceof Deactivable) ((Deactivable)this).setActivated(((Deactivable)other).isActivated());
    }
    @Override 
    public boolean sameContent(Parameter other) {
        if (!super.sameContent(other)) return false;
        if (other instanceof Position) {
            Position otherP = (Position) other;
            if (otherP.sourceImages!=null && sourceImages!=null) {
                if (!sourceImages.sameContent(otherP.sourceImages)) {
                    logger.trace("Position: {}!={} content differs at images");
                    return true; // just warn, do not concerns configuration
                } else return true;
            } else if (otherP.sourceImages==null && sourceImages==null) return true;
            else return false;
        }
        return false;
    }

    // listElementErasable
    @Override 
    public boolean eraseData() {
        logger.debug("calling erase data method for position: {}", getName());
        if (deletePositionCallBack!=null) {
            return deletePositionCallBack.test(this);
        }
        return false;
    }
    Predicate<Position> deletePositionCallBack;
    public void setDeletePositionCallBack(Predicate<Position> deletePositionCallBack) {
        this.deletePositionCallBack=deletePositionCallBack;
    }
}
