package bacmman.plugins.plugins.segmenters;

import bacmman.configuration.parameters.*;
import bacmman.core.Core;
import bacmman.core.ProgressCallback;
import bacmman.core.ProgressContext;
import bacmman.data_structure.ExperimentStructure;
import bacmman.data_structure.Region;
import bacmman.data_structure.RegionPopulation;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.dao.DiskBackedImageManager;
import bacmman.image.*;
import bacmman.measurement.BasicMeasurements;
import bacmman.plugins.*;
import bacmman.plugins.plugins.trackers.ObjectOrderTracker;
import bacmman.processing.RegionFactory;
import bacmman.processing.ResizeUtils;
import bacmman.processing.clustering.RegionCluster;
import bacmman.processing.split_merge.SplitAndMergeEDM;
import bacmman.processing.watershed.WatershedTransform;
import bacmman.utils.ArrayUtil;
import bacmman.utils.HashMapGetCreate;
import bacmman.utils.geom.Point;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

public class ProbabilityMapSegmenter implements Segmenter, GlobalHistogramConfigurable, SegmenterSplitAndMerge, ObjectSplitter, ManualSegmenter, TrackConfigurable<ProbabilityMapSegmenter>, TestableProcessingPlugin, Hint, PluginWithLegacyInitialization {
    public final static Logger logger = LoggerFactory.getLogger(ProbabilityMapSegmenter.class);
    PluginParameter<DLEngine> dlEngine = new PluginParameter<>("model", DLEngine.class, "DefaultEngine", false).setEmphasized(true).addNewInstanceConfiguration(dle -> dle.setInputNumber(1).setOutputNumber(1)).setHint("Model for region segmentation. <br />Input: grayscale image with values in range [0;1]. <br />Output: probability map of the segmented regions, with same dimensions as the input image");
    BoundedNumberParameter frameWindow = new BoundedNumberParameter("Frame Window", 0, 200, 0, null).setHint("Limit the number of frames predicted at once");
    SimpleListParameter<ChannelImageParameter> inputChannels = new SimpleListParameter<>("Input Channels", new ChannelImageParameter("Channel", false, false)).setNewInstanceNameFunction( (l, i) -> "Channel #"+i).setHint("Input channel fed to the neural network. If None is selected, the channel associated to the current object class is used. <br>Add input to the <em>Input Size And Intensity Scaling</em> for each channel");
    BoundedNumberParameter outputChannel = new BoundedNumberParameter("Output Channel", 0, 0, 0, null).setLegacyParameter((leg, p) -> p.setValue(((NumberParameter)leg[0]).getValue()), new BoundedNumberParameter("Channel", 0, 0, 0, null)).setHint("In case the model predicts several channel, set here the channel to be used");
    BoundedNumberParameter splitThreshold = new BoundedNumberParameter("Split Threshold", 5, 0.99, 0.00001, 2 ).setEmphasized(true).setHint("This parameter controls whether touching objects are merged or not. Decrease to reduce over-segmentation. <br />Details: Define I as the mean probability value at the interface between 2 regions. Regions are merged if I is lower than this threshold");
    BoundedNumberParameter minimalProba = new BoundedNumberParameter("Minimal Probability", 5, 0.75, 0.001, 2 ).setEmphasized(true).setHint("Foreground pixels are defined where predicted probability is greater than this threshold");
    BoundedNumberParameter minimalSize = new BoundedNumberParameter("Minimal Size", 0, 40, 1, null ).setEmphasized(true).setHint("Region with size (in pixels) inferior to this value will be erased");
    BoundedNumberParameter minMaxProbaValue = new BoundedNumberParameter("Minimal Max Proba value", 5, 1, 0, null ).setHint("Cells with maximal probability value inferior to this parameter will be removed").setEmphasized(true);
    DLResizeAndScale dlResample = new DLResizeAndScale("ResizeAndScale", true, true, false)
            .addInputNumberValidation(() -> Math.max(1, inputChannels.getChildCount()))
            .setEmphasized(true);

    BoundedNumberParameter manualSegMargin = new BoundedNumberParameter("Manual Segmentation Margin", 0, 0, 0, null).setHint("Manual segmentation (create objects from points): if greater than zero, prediction is performed only in the area around the points, extended by this margin (in pixels), instead of the whole image. The area is at least the size of a tile (in TILE mode). 0 = prediction on the whole image");
    BooleanParameter predict = new BooleanParameter("Predict Probability", true).setHint("If true probability map will be computed otherwise prefiltered images will be considered as probability map.");
    ConditionalParameter<Boolean> predictCond = new ConditionalParameter<>(predict).setEmphasized(true)
            .setActionParameters(true, dlEngine, inputChannels, dlResample, outputChannel, frameWindow, manualSegMargin);

    Parameter[] parameters = new Parameter[]{predictCond, splitThreshold, minimalProba, minimalSize, minMaxProbaValue};

    public ProbabilityMapSegmenter() {
        inputChannels.addValidationFunction(cp -> Math.max(cp.getChildCount(), 1) == dlResample.getInputNumber());
        dlResample.addRankValidation( DLEngine.getRankSupplier(dlEngine, -1) );
        DLEngine.setZAxisValidation( dlEngine, dlResample.getRankFunction() );
    }

    IntFunction<HistogramSource> globalHistograms;
    /**
     * Global distributions of values of the input channels, used for intensity scaling of the corresponding inputs instead of the distribution computed on the processed track (see {@link GlobalHistogramConfigurable})
     */
    @Override
    public void setGlobalHistograms(IntFunction<HistogramSource> histogramSourcePerChannel) {
        this.globalHistograms = histogramSourcePerChannel;
    }

    @Override
    public void legacyInit(JSONArray parameters) {
        Stream<JSONObject> s = parameters.stream();
        Map<String, Object> params = s.map(o->(Map.Entry)o.entrySet().iterator().next()).collect(Collectors.toMap(e -> (String) e.getKey(), Map.Entry::getValue));
        if (params.containsKey("model")) dlEngine.initFromJSONEntry(params.get("model"));
        if (params.containsKey("ResizeAndScale")) dlResample.initFromJSONEntry(params.get("ResizeAndScale"));
        if (params.containsKey("model") && params.containsKey("ResizeAndScale") && params.containsKey("Split Threshold")) {
            splitThreshold.initFromJSONEntry(params.get("Split Threshold"));
            splitThreshold.setValue(1./splitThreshold.getDoubleValue());
            //logger.debug("legacy initialization : split threshold becomes: {}", splitThreshold.getDoubleValue());
        }
    }
    @Override
    public RegionPopulation runSegmenter(Image input, int objectClassIdx, SegmentedObject parent) {
        Image proba = getSegmentedImage(input, objectClassIdx, parent);
        if (stores!=null) stores.get(parent).addIntermediateImage("SegModelOutput", proba);
        // perform watershed on probability map
        Consumer<Image> imageDisp = TestableProcessingPlugin.getAddTestImageConsumer(stores, parent);
        ImageMask mask = new PredicateMask(proba, minimalProba.getValue().doubleValue(), true, false);
        ImageMask parentMask = parent.getMask();
        if (!(parentMask instanceof BlankMask)) {
            if (parent.is2D() && mask.sizeZ() > 1) parentMask = new ImageMask2D(parentMask);
            mask = PredicateMask.and(mask, parentMask);
        }
        SplitAndMergeEDM sm = (SplitAndMergeEDM)new SplitAndMergeEDM(proba, proba, splitThreshold.getValue().doubleValue(), SplitAndMergeEDM.INTERFACE_VALUE.MEDIAN, false, 1.5, minMaxProbaValue.getDoubleValue(), false)
                .setMapsProperties(false, false);
        RegionPopulation popWS = sm.split(mask, 10);
        if (stores!=null) imageDisp.accept(sm.drawInterfaceValues(popWS).setName("Foreground detection: Interface Values"));
        RegionPopulation res = sm.merge(popWS, null);
        // filter objects
        double minMaxProba = this.minMaxProbaValue.getValue().doubleValue();
        double minProba = this.minimalProba.getValue().doubleValue();
        int minSize = this.minimalSize.getValue().intValue();
        res.filter(object -> object.size()>minSize && (minMaxProba < minProba || BasicMeasurements.getMaxValue(object, proba)>=minMaxProba));
        // sort objects along largest dimension (for microchannels)
        if (input.sizeY()>input.sizeX()) {
            res.getRegions().sort(ObjectOrderTracker.getComparatorRegion(ObjectOrderTracker.IndexingOrder.YXZ));
            res.relabel(false);
        }
        return res;
    }

    private Image getSegmentedImage(Image input, int objectClassIdx, SegmentedObject parent) {
        if (segmentedImageMap!=null) {
            if (segmentedImageMap.containsKey(parent)) {
                Image res = segmentedImageMap.get(parent);
                if (res instanceof DiskBackedImage) {
                    DiskBackedImage sdbi = ((DiskBackedImage) res);
                    res = sdbi.getImage();

                }
                return res;
            }
            else { // test if segmentation parent differs
                ExperimentStructure xp = parent.getExperimentStructure();
                if (xp.getSegmentationParentObjectClassIdx(objectClassIdx) != xp.getParentObjectClassIdx(objectClassIdx)) {
                    Image res = segmentedImageMap.get(parent.getParent(xp.getParentObjectClassIdx(objectClassIdx)));
                    res = res.cropWithOffset(parent.is2D() ? new MutableBoundingBox(parent.getBounds()).copyZ(input) : parent.getBounds());
                    return res;
                }
            }
        }
        // perform prediction on single image
        logger.warn("Segmenter not configured! Prediction will be performed one by one, performance might be reduced.");
        return predict.getSelected() ? predict(getInputImages(parent, objectClassIdx, input))[0] : input;
    }

    /**
     * Whole-track mode: the image of the current channel is the pre-filtered image of the parent
     * @return images of all inputs for this parent
     */
    private Image[] getInputImages(SegmentedObject parent, int objectClassIdx) {
        return getInputImages(parent, objectClassIdx, () -> parent.getPreFilteredImage(objectClassIdx));
    }

    /**
     * Frame-by-frame mode: the image of the current channel is the image given to the segmenter
     * @return images of all inputs for this parent
     */
    private Image[] getInputImages(SegmentedObject parent, int objectClassIdx, Image currentChannelImage) {
        return getInputImages(parent, objectClassIdx, () -> currentChannelImage);
    }

    private Image[] getInputImages(SegmentedObject parent, int objectClassIdx, Supplier<Image> currentChannelImage) {
        return IntStream.of(getInputSources(objectClassIdx, parent.getExperimentStructure())).mapToObj(source -> getInputImage(parent, source, currentChannelImage)).toArray(Image[]::new);
    }

    /**
     * Source of each input: the current channel (channel of the segmented object class) or another channel. If no input channel is set, the single input is the current channel. If the current channel is selected several times, only its first occurrence is considered as the current channel, others are raw images.
     * @return for each input: raw channel index, or -1 for the current channel (pre-filtered image or image given to the segmenter)
     */
    private int[] getInputSources(int objectClassIdx, ExperimentStructure xp) {
        int[] inputChans = inputChannels.getChildren().stream().mapToInt(IndexChoiceParameter::getSelectedIndex).toArray();
        if (inputChans.length == 0) return new int[]{-1};
        int currentChanIdx = ArrayUtil.indicesOf(inputChans, xp.getChannelIdx(objectClassIdx)).findFirst().orElse(-1);
        if (currentChanIdx >= 0) inputChans[currentChanIdx] = -1;
        return inputChans;
    }

    /**
     * @param source raw channel index, or -1 for the current channel, see {@link #getInputSources(int, ExperimentStructure)}
     * @return image of the input: only this image is read
     */
    private Image getInputImage(SegmentedObject parent, int source, Supplier<Image> currentChannelImage) {
        return source < 0 ? currentChannelImage.get() : parent.getRawImageByChannel(source);
    }

    private Image[] predict(Image[]... inputImagesNI) {
        return predict(dlResample, inputImagesNI);
    }

    private Image[] predict(DLResizeAndScale dlResizeAndScale, Image[]... inputImagesNI) {
        return predict(dlResizeAndScale, null, 0, inputImagesNI);
    }

    /**
     * @param progress incremented by {@code steps} in total during prediction (can be null)
     */
    private Image[] predict(DLResizeAndScale dlResizeAndScale, ProgressCallback.SubProgress progress, double steps, Image[]... inputImagesNI) {
        DLEngine engine = dlEngine.instantiatePlugin();
        engine.init();
        int nI = Math.max(inputChannels.getChildCount(), 1);
        Image[][][] inputINC = new Image[nI][inputImagesNI.length][1];
        for (int i = 0; i<nI; ++i) {
            for (int n = 0; n < inputImagesNI.length; ++n) {
                inputINC[i][n][0] = inputImagesNI[n][i];
            }
        }
        Image[][][] predictionONC = dlResizeAndScale.predict(engine, progress, steps, inputINC);
        return ResizeUtils.getChannel(predictionONC[0], outputChannel.getIntValue());
    }

    Map<SegmentedObject, Image> segmentedImageMap;
    @Override
    public TrackConfigurer<ProbabilityMapSegmenter> run(int structureIdx, List<SegmentedObject> parentTrack) {
        if (parentTrack.isEmpty()) return (p, probabilityMapSegmenter) -> probabilityMapSegmenter.segmentedImageMap = Collections.EMPTY_MAP;
        if (!predict.getSelected()) return (p, probabilityMapSegmenter) -> probabilityMapSegmenter.segmentedImageMap = new HashMapGetCreate.HashMapGetCreateRedirectedSyncKey<>(parent -> parent.getPreFilteredImage(structureIdx));
        boolean singleFrame = parentTrack.get(0).getExperimentStructure().singleFrame(parentTrack.get(0).getPositionName(), structureIdx);
        DiskBackedImageManager imageManager = Core.getDiskBackedManager(parentTrack.get(0));
        Map<SegmentedObject, Image> segM = new HashMap<>(singleFrame ? 1 : parentTrack.size());
        int increment = frameWindow.getIntValue ()<=1 || frameWindow.getIntValue()>parentTrack.size() ? parentTrack.size () : (int)Math.ceil( parentTrack.size() / Math.ceil( (double)parentTrack.size() / frameWindow.getIntValue()) );
        // intensity scaling computed once on the whole movie so that all frame windows are scaled identically
        int[] inputSources = getInputSources(structureIdx, parentTrack.get(0).getExperimentStructure());
        int currentChannel = parentTrack.get(0).getExperimentStructure().getChannelIdx(structureIdx);
        IntFunction<HistogramSource> globalHistogramPerInput = globalHistograms == null ? null : inputIdx -> globalHistograms.apply(inputSources[inputIdx] < 0 ? currentChannel : inputSources[inputIdx]);
        DLResizeAndScale dl = dlResample.withGlobalScaling(singleFrame ? 1 : parentTrack.size(), parentTrack.get(0).getBounds(), (inputIdx, frames) -> IntStream.of(frames).mapToObj(parentTrack::get).map(p -> getInputImage(p, inputSources[inputIdx], () -> p.getPreFilteredImage(structureIdx))), globalHistogramPerInput);
        // progress in predicted frames (prediction is performed on the calling thread)
        ProgressCallback.SubProgress progress = ProgressContext.subProgress(singleFrame ? 1 : parentTrack.size());
        for (int i = 0; i<parentTrack.size(); i+=increment) {
            int maxIdx = Math.min(parentTrack.size(), i+increment);
            List<SegmentedObject> subParentTrack = parentTrack.subList(i, maxIdx);
            Image[][] inputNI = subParentTrack.stream().limit(singleFrame?1:subParentTrack.size()).map(p -> getInputImages(p, structureIdx)).toArray(Image[][]::new);
            progress.setMessage("ProbabilityMapSegmenter: predicting frames " + subParentTrack.get(0).getFrame() + "-" + subParentTrack.get(inputNI.length-1).getFrame());
            Image[] out;
            if (Image.allHaveSameDimensionsArray(Arrays.asList(inputNI))) out = predict(dl, progress, inputNI.length, inputNI);
            else out = Arrays.stream(inputNI).map(in -> predict(dl, progress, 1, in)).map(ii -> ii[0]).toArray(Image[]::new);
            for (int ii = 0; ii<subParentTrack.size(); ++ii) {
                //logger.debug("frame: {} range: {}", subParentTrack.get(ii).getFrame(), out[singleFrame?0:ii].getMinAndMax(null));
                segM.put(subParentTrack.get(ii), imageManager.createDiskBackedImage(TypeConverter.toHalfFloat(out[singleFrame?0:ii], null), false));
            }
            if (singleFrame) break;
        }

        return new TrackConfigurer<ProbabilityMapSegmenter>() {
            @Override public void apply(SegmentedObject parent, ProbabilityMapSegmenter plugin) {plugin.segmentedImageMap = segM;}
            @Override public void close() {
                if (segM.isEmpty()) return;
                SegmentedObject parent = segM.keySet().iterator().next();
                DiskBackedImageManager sdbi = Core.getDiskBackedManager(parent);
                for (Image im : segM.values()) {
                    if (im instanceof DiskBackedImage) sdbi.detach((DiskBackedImage) im, true);
                }
                segM.clear();
            }
        };
    }

    @Override
    public ProcessingPipeline.PARENT_TRACK_MODE parentTrackMode() {
        return ProcessingPipeline.PARENT_TRACK_MODE.MULTIPLE_INTERVALS;
    }

    Map<SegmentedObject, TestDataStore> stores;
    @Override
    public void setTestDataStore(Map<SegmentedObject, TestDataStore> stores) {
        this.stores=stores;
    }

    @Override
    public Parameter[] getParameters() {
        return parameters;
    }

    @Override
    public String getHintText() {
        return "Performs a watershed transform on a predicted probability map. Can optionally run a deep learning model that predicts the probability map";
    }

    protected SplitAndMergeEDM initSplitAndMerge(Image input, int objectClassIdx, SegmentedObject parent) {
        Image probaMap = predict.getSelected() ? predict(getInputImages(parent, objectClassIdx, input))[0] : input;
        return (SplitAndMergeEDM)new SplitAndMergeEDM(probaMap, probaMap, splitThreshold.getValue().doubleValue(), SplitAndMergeEDM.INTERFACE_VALUE.MEDIAN)
                .setMapsProperties(false, false);
    }

    // Manual Segmenter implementation

    private boolean verboseManualSeg;
    @Override public void setManualSegmentationVerboseMode(boolean verbose) {
        this.verboseManualSeg=verbose;
    }
    /**
     * Configures this segmenter for a model whose metadata is given
     * @param engine
     * @param metadata used to configure input scaling and resizing
     * @param outputChannel channel of the output that represents the probability of the segmented objects
     * @param manualSegmentationMargin see {@link #manualSegMargin}
     */
    public ProbabilityMapSegmenter configure(DLEngine engine, bacmman.github.gist.DLModelMetadata metadata, int outputChannel, int manualSegmentationMargin) {
        predict.setSelected(true);
        dlEngine.setPlugin(engine);
        if (metadata != null) dlResample.configureFromMetadata(metadata);
        this.outputChannel.setValue(outputChannel);
        this.manualSegMargin.setValue(manualSegmentationMargin);
        return this;
    }

    /**
     * @param channels input channels fed to the model (empty: channel of the segmented object class)
     */
    public ProbabilityMapSegmenter setInputChannels(int... channels) {
        inputChannels.setChildrenNumber(channels.length);
        for (int i = 0; i<channels.length; ++i) inputChannels.getChildAt(i).setSelectedIndex(channels[i]);
        return this;
    }

    public DLEngine getEngine() {
        return dlEngine.instantiatePlugin();
    }

    public ProbabilityMapSegmenter setEngine(DLEngine engine) {
        dlEngine.setPlugin(engine);
        return this;
    }

    /**
     * Prediction is performed in the minimal area containing the seeds extended by a margin (see {@link DLResizeAndScale#getOptimalPredictionBoundingBox(BoundingBox, BoundingBox)}), then watershed is performed from the seeds
     */
    protected RegionPopulation manualSegmentInArea(Image input, SegmentedObject parent, ImageMask segmentationMask, int objectClassIdx, List<Point> seedsXYZ) {
        Image[] wholeInputs = getInputImages(parent, objectClassIdx, input);
        int m = manualSegMargin.getIntValue();
        return manualSegmentInArea(input, parent, segmentationMask, objectClassIdx, seedsXYZ, new int[]{m, m, m, m}, 0, wholeImageScaling(wholeInputs), wholeInputs);
    }

    /**
     * Manual actions (object creation, split) predict only an area around the points / object: the intensity scaling of the inputs is computed on the whole image, and applied to the area with constant scalers (see {@link DLResizeAndScale#withGlobalScaling}), so that the area is scaled as the whole image, and only the area is sent to the engine
     * @param wholeInputs whole images of the inputs
     * @return resize and scale with constant scaling (or the configured one if <em>Scale Image by Image</em> is selected, or scalers cannot be converted)
     */
    protected DLResizeAndScale wholeImageScaling(Image[] wholeInputs) {
        return dlResample.withGlobalScaling(1, wholeInputs[0].getBoundingBox(), (inputIdx, frames) -> Stream.of(wholeInputs[inputIdx]));
    }

    /**
     * @return area to predict around {@code minimalBounds} (relative to the parent), adjusted to the constraints of the network (see {@link DLResizeAndScale#getOptimalPredictionBoundingBox})
     */
    protected BoundingBox getPredictionBounds(BoundingBox minimalBounds, Image input) {
        BoundingBox inputBounds = input.getBoundingBox().duplicate().resetOffset();
        BoundingBox predBB = dlResample.getOptimalPredictionBoundingBox(minimalBounds, inputBounds);
        if (input.sizeZ() > 1 && predBB.sizeZ() < input.sizeZ()) predBB = new MutableBoundingBox(predBB).copyZ(inputBounds);
        return predBB;
    }

    /**
     * If a segmented object touches an edge of the prediction area (and this edge is not the border of the image), the object is likely truncated: the area is extended by the <em>Manual Segmentation Margin</em> on the touched edges only, and segmentation is performed again (at most 4 times)
     * @param margins margin added around the points on each edge: xMin, xMax, yMin, yMax
     */
    protected RegionPopulation manualSegmentInArea(Image input, SegmentedObject parent, ImageMask segmentationMask, int objectClassIdx, List<Point> seedsXYZ, int[] margins, int attempt, DLResizeAndScale dl, Image[] wholeInputs) {
        MutableBoundingBox minimalBounds = new MutableBoundingBox();
        seedsXYZ.forEach(minimalBounds::union);  // landmark = relative to parent
        minimalBounds.extend(new SimpleBoundingBox(-margins[0], margins[1], -margins[2], margins[3], 0, 0));
        BoundingBox inputBounds = input.getBoundingBox().duplicate().resetOffset();
        BoundingBox predBB = getPredictionBounds(minimalBounds, input);
        Image[] inputs = Arrays.stream(wholeInputs).map(im -> im.crop(predBB)).toArray(Image[]::new);
        Image probaMap = predict(dl, inputs)[0]; // only the area is predicted, scaled as the whole image
        probaMap.resetOffset();
        Offset rev = predBB.duplicate().reverseOffset();
        List<Point> seeds = seedsXYZ.stream().map(p -> p.duplicate().translate(rev)).collect(Collectors.toList());
        ImageMask mask = new MaskView(segmentationMask, predBB.duplicate().translate(parent.getBounds()));
        ((MaskView)mask).resetOffset();
        if (probaMap.sizeZ()==1 && input.sizeZ()>1) { // 2D objects from a 3D image
            mask = new ImageMask2D(mask);
            seeds.forEach(s -> s.set(0, 2));
        }
        List<Region> seedObjects = RegionFactory.createSeedObjectsFromSeeds(seeds, probaMap.sizeZ()==1, input.getScaleXY(), input.getScaleZ());
        PredicateMask pMask = PredicateMask.and(new PredicateMask(probaMap, minimalProba.getValue().doubleValue(), true, true), mask);
        WatershedTransform.WatershedConfiguration config = new WatershedTransform.WatershedConfiguration().decreasingPropagation(true);
        RegionPopulation res = WatershedTransform.watershed(probaMap, pMask, seedObjects, config);
        res.filter(new RegionPopulation.Size().setMin(2)); // remove seeds outside mask
        if (attempt < 4 && !predBB.sameBounds(inputBounds)) {
            boolean[] touched = touchedEdges(res, predBB, inputBounds);
            if (touched[0] || touched[1] || touched[2] || touched[3]) {
                int step = Math.max(1, manualSegMargin.getIntValue());
                int[] newMargins = margins.clone();
                for (int i = 0; i < 4; ++i) if (touched[i]) newMargins[i] += step; // only the touched edges are moved
                return manualSegmentInArea(input, parent, segmentationMask, objectClassIdx, seedsXYZ, newMargins, attempt + 1, dl, wholeInputs);
            }
        }
        if (!res.isAbsoluteLandmark()) res.translate(predBB, false); // relative to parent
        res.translate(parent.getBounds(), true);
        res.sortBySpatialOrder(ObjectOrderTracker.IndexingOrder.YXZ);
        return res;
    }

    /**
     * @param pop segmented objects (relative to the prediction area, or absolute)
     * @param area prediction area (relative to the parent)
     * @param image bounds of the image (relative to the parent)
     * @return for each edge of the prediction area (xMin, xMax, yMin, yMax): true if an object touches it and it is not the border of the image
     */
    static boolean[] touchedEdges(RegionPopulation pop, BoundingBox area, BoundingBox image) {
        boolean[] res = new boolean[4];
        for (Region r : pop.getRegions()) {
            BoundingBox b = r.getBounds();
            int xMin = pop.isAbsoluteLandmark() ? b.xMin() : b.xMin() + area.xMin(), xMax = pop.isAbsoluteLandmark() ? b.xMax() : b.xMax() + area.xMin();
            int yMin = pop.isAbsoluteLandmark() ? b.yMin() : b.yMin() + area.yMin(), yMax = pop.isAbsoluteLandmark() ? b.yMax() : b.yMax() + area.yMin();
            res[0] |= xMin <= area.xMin() && area.xMin() > image.xMin();
            res[1] |= xMax >= area.xMax() && area.xMax() < image.xMax();
            res[2] |= yMin <= area.yMin() && area.yMin() > image.yMin();
            res[3] |= yMax >= area.yMax() && area.yMax() < image.yMax();
        }
        return res;
    }

    @Override public RegionPopulation manualSegment(Image input, SegmentedObject parent, ImageMask segmentationMask, int objectClassIdx, List<Point> seedsXYZ) {
        if (predict.getSelected() && manualSegMargin.getIntValue()>0 && !seedsXYZ.isEmpty()) return manualSegmentInArea(input, parent, segmentationMask, objectClassIdx, seedsXYZ);
        Image probaMap = predict.getSelected() ? predict(getInputImages(parent, objectClassIdx, input))[0] : input;
        PredicateMask mask = new PredicateMask(probaMap, minimalProba.getValue().doubleValue(), true, true);
        if (probaMap.sizeZ()==1 && input.sizeZ()>1) { // handle a special case: 2D objects from a 3D image
            segmentationMask = new ImageMask2D(segmentationMask);
            seedsXYZ.forEach(s -> s.set(0, 2));
        }
        List<Region> seedObjects = RegionFactory.createSeedObjectsFromSeeds(seedsXYZ, input.sizeZ()==1, input.getScaleXY(), input.getScaleZ());
        mask = PredicateMask.and(mask, segmentationMask);
        WatershedTransform.WatershedConfiguration config = new WatershedTransform.WatershedConfiguration().decreasingPropagation(true);
        RegionPopulation res = WatershedTransform.watershed(probaMap, mask, seedObjects, config);
        res.sortBySpatialOrder(ObjectOrderTracker.IndexingOrder.YXZ);
        return res;
    }

    // Object Splitter implementation
    @Override
    public RegionPopulation splitObject(Image input, SegmentedObject parent, int objectClassIdx, Region object) {
        if (predict.getSelected() && manualSegMargin.getIntValue() > 0) return splitObjectInArea(input, parent, objectClassIdx, object);
        return splitObject(input, parent, objectClassIdx, object, initSplitAndMerge(input, objectClassIdx, parent) );
    }

    /**
     * Manual split: only the area around the object (+ <em>Manual Segmentation Margin</em>) is predicted, scaled as the whole image (see {@link #wholeImageScaling(Image[])})
     */
    protected RegionPopulation splitObjectInArea(Image input, SegmentedObject parent, int objectClassIdx, Region object) {
        if (input == null) input = parent.getPreFilteredImage(objectClassIdx);
        int margin = manualSegMargin.getIntValue();
        MutableBoundingBox minimalBounds = new MutableBoundingBox(object.getBounds());
        if (object.isAbsoluteLandMark()) minimalBounds.translate(parent.getBounds().duplicate().reverseOffset()); // relative to parent
        minimalBounds.extend(new SimpleBoundingBox(-margin, margin, -margin, margin, 0, 0));
        BoundingBox predBB = getPredictionBounds(minimalBounds, input);
        Image[] wholeInputs = getInputImages(parent, objectClassIdx, input);
        Image[] inputs = Arrays.stream(wholeInputs).map(im -> im.crop(predBB)).toArray(Image[]::new);
        Image probaMap = predict(wholeImageScaling(wholeInputs), inputs)[0];
        probaMap.resetOffset();
        SplitAndMergeEDM sm = (SplitAndMergeEDM)new SplitAndMergeEDM(probaMap, probaMap, splitThreshold.getValue().doubleValue(), SplitAndMergeEDM.INTERFACE_VALUE.MEDIAN).setMapsProperties(false, false);
        BoundingBox area = object.isAbsoluteLandMark() ? predBB.duplicate().translate(parent.getBounds()) : predBB; // area in the landmark of the object
        ImageInteger mask = object.getMaskAsImageInteger().cropWithOffset(area);
        if (smVerbose && stores!=null) sm.setTestMode(TestableProcessingPlugin.getAddTestImageConsumer(stores, parent));
        RegionPopulation res = sm.splitAndMerge(mask, 10, sm.objectNumberLimitCondition(2)); // relative to the area
        res.sortBySpatialOrder(ObjectOrderTracker.IndexingOrder.YXZ);
        res.translate(area, object.isAbsoluteLandMark()); // landmark of the object
        if (res.getRegions().size()>2) RegionCluster.mergeUntil(res, 2, 0); // merge most connected until 2 objects remain
        return res;
    }

    public RegionPopulation splitObject(Image input, SegmentedObject parent, int objectClassIdx, Region object, SplitAndMergeEDM sm) {
        ImageInteger mask = object.isAbsoluteLandMark() ? object.getMaskAsImageInteger().cropWithOffset(input.getBoundingBox()) :object.getMaskAsImageInteger().cropWithOffset(input.getBoundingBox().resetOffset()); // extend mask to get the same size as the image
        if (smVerbose && stores!=null) sm.setTestMode(TestableProcessingPlugin.getAddTestImageConsumer(stores, parent));
        RegionPopulation res = sm.splitAndMerge(mask, 10, sm.objectNumberLimitCondition(2));
        res.sortBySpatialOrder(ObjectOrderTracker.IndexingOrder.YXZ);
        if (object.isAbsoluteLandMark()) res.translate(parent.getBounds(), true);
        if (res.getRegions().size()>2) RegionCluster.mergeUntil(res, 2, 0); // merge most connected until 2 objects remain
        return res;
    }

    boolean smVerbose;
    @Override
    public void setSplitVerboseMode(boolean verbose) {
        smVerbose=verbose;
    }

    // Split and Merge implementation

    // segmenter split and merge interface
    private SplitAndMergeEDM.Interface getInterface(Region o1, Region o2, SplitAndMergeEDM sm, ImageByte tempSplitMask) {
        o1.draw(tempSplitMask, o1.getLabel());
        o2.draw(tempSplitMask, o2.getLabel());
        SplitAndMergeEDM.Interface inter = RegionCluster.getInteface(o1, o2, tempSplitMask, sm.getFactory());
        inter.updateInterface();
        o1.draw(tempSplitMask, 0);
        o2.draw(tempSplitMask, 0);
        return inter;
    }
    @Override
    public double split(Image input, SegmentedObject parent, int objectClassIdx, Region o, List<Region> result) {
        result.clear();
        if (input==null) parent.getPreFilteredImage(objectClassIdx);
        SplitAndMergeEDM sm = initSplitAndMerge(input, objectClassIdx, parent);
        RegionPopulation pop =  splitObject(input, parent, objectClassIdx, o, sm); // after this step pop is in same landmark as o's landmark
        if (pop.getRegions().size()<=1) return Double.POSITIVE_INFINITY;
        else {
            result.addAll(pop.getRegions());
            if (pop.getRegions().size()>2) return 0; //   objects could not be merged during step process means no contact (effect of local threshold)
            SplitAndMergeEDM.Interface inter = getInterface(result.get(0), result.get(1), sm, new ImageByte("split mask", parent.getMask()));
            //logger.debug("split @ {}-{}, inter size: {} value: {}/{}", parent, o.getLabel(), inter.getVoxels().size(), inter.value, splitAndMerge.splitThresholdValue);
            if (inter.getVoxels().size()<=1) return 0;
            double cost = getCost(inter.value, splitThreshold.getValue().doubleValue(), true);
            return cost;
        }
    }

    @Override public double computeMergeCost(Image input, SegmentedObject parent, int objectClassIdx, List<Region> objects) {
        if (objects.isEmpty() || objects.size()==1) return 0;
        if (input==null) input = parent.getPreFilteredImage(objectClassIdx);
        RegionPopulation mergePop = new RegionPopulation(objects, objects.get(0).isAbsoluteLandMark() ? input : new BlankMask(input).resetOffset());
        mergePop.relabel(false); // ensure distinct labels , if not cluster cannot be found
        SplitAndMergeEDM sm = initSplitAndMerge(input, objectClassIdx, parent);

        RegionCluster c = new RegionCluster(mergePop, true, sm.getFactory());
        List<Set<Region>> clusters = c.getClusters();
        if (clusters.size()>1) { // merge impossible : presence of disconnected objects
            if (stores!=null) logger.debug("merge impossible: {} disconnected clusters detected", clusters.size());
            return Double.POSITIVE_INFINITY;
        }
        double maxCost = Double.NEGATIVE_INFINITY;
        Set<SplitAndMergeEDM.Interface> allInterfaces = c.getInterfaces(clusters.get(0));
        for (SplitAndMergeEDM.Interface i : allInterfaces) {
            i.updateInterface();
            if (i.value>maxCost) maxCost = i.value;
        }

        if (Double.isInfinite(maxCost)) return Double.POSITIVE_INFINITY;
        return getCost(maxCost, splitThreshold.getValue().doubleValue(), false);

    }
    public static double getCost(double value, double threshold, boolean valueShouldBeBelowThresholdForAPositiveCost)  {
        if (valueShouldBeBelowThresholdForAPositiveCost) {
            if (value>=threshold) return 0;
            else return (threshold-value);
        } else {
            if (value<=threshold) return 0;
            else return (value-threshold);
        }
    }


}
