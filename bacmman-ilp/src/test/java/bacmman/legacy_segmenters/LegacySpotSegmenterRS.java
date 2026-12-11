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
package bacmman.legacy_segmenters;

import bacmman.plugins.plugins.segmenters.*;

import bacmman.core.ProgressCallback;
import bacmman.core.ProgressContext;
import bacmman.configuration.parameters.*;
import bacmman.core.Core;
import bacmman.data_structure.*;
import bacmman.image.*;
import bacmman.plugins.*;
import bacmman.plugins.SimpleThresholder;
import bacmman.plugins.plugins.manual_segmentation.WatershedObjectSplitter;
import bacmman.plugins.plugins.thresholders.BackgroundThresholder;
import bacmman.plugins.plugins.thresholders.ConstantValue;
import bacmman.plugins.plugins.trackers.ObjectOrderTracker;
import bacmman.processing.*;
import bacmman.processing.gaussian_fit.GaussianFit;
import bacmman.processing.neighborhood.Neighborhood;
import bacmman.utils.ArrayUtil;
import bacmman.utils.geom.Point;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 *
 * @author Jean Ollion
 */
/** Copy of SpotSegmenter / SpotSegmenterRS before they were unified (commit 0e2321a1): reference for the equivalence of legacy configurations (test fixture, not a registered plugin unless PluginFactory.findPlugins("bacmman.legacy_segmenters") is called) */
public class LegacySpotSegmenterRS implements Segmenter, TrackConfigurable<LegacySpotSegmenterRS>, ManualSegmenter, ObjectSplitter, TestableProcessingPlugin, Hint, HintSimple, MultiThreaded, bacmman.plugins.Optimizable, bacmman.plugins.OptimizationObjectiveProvider, bacmman.plugins.OptimizationProblemProvider {
    public static boolean debug = false;
    public final static Logger logger = LoggerFactory.getLogger(LegacySpotSegmenterRS.class);
    // scales
    // smoothing scales (configurations saved with a single value are converted, see ArrayNumberRangeParameter). Renamed from "Smooth globalScale": loaded by position, keep it at the same index of the parameter list
    ArrayNumberRangeParameter smoothScale = new ArrayNumberRangeParameter("Smooth Scale", 2, 1.5, 1.5, 0.5, 0, 5).setHint("Amount of smoothing of the intensity (in pixels), from <em>Min</em> to <em>Max</em> by <em>Step</em>. Smoothing removes noise but blurs small spots: use about the radius of the spots. With several values, each spot uses the smoothing that fits its size best.<br />Configuration hint: determines the <em>Gaussian</em> image displayed in test mode<br /><br />Technical: scales σ of the gaussian transform (0: no smoothing). Each gaussian is normalized by the noise level remaining after smoothing (multiplied by σ<sup>D/2</sup>, D = 2 or 3 the number of smoothed dimensions), so that values at different scales are comparable: a gaussian spot gets its largest value at σ = spot σ. The <em>Gaussian</em> image is the maximum over the scales; when the <em>Local Max Image</em> is the Gaussian, seeds are local maxima in space and scale. Configurations saved with a single value are converted.<br />Change on 2026-12-09: the factor was max(1, σ) whatever the dimension; values (and the suitable <em>Seed Threshold</em>) change for scales lower than 1 (e.g. x 0.5 at σ = 0.5, x 0.28 without smoothing) and in 3D for scales other than 1 (x √σ)");
    // radii of the radial symmetry transform (configurations saved with an explicit list of radii are converted, see ArrayNumberRangeParameter)
    ArrayNumberRangeParameter radii = new ArrayNumberRangeParameter("Radial Symmetry Radii", 1, 1, 2, 0.5, 0.5, null).setHint("Radii used in the radial symmetry transformation (in pixels): from <em>Min</em> (about the radius of the smallest spots to detect) to <em>Max</em> (largest spots) by <em>Step</em>. With <em>Radii Combination</em> = SCALE_SPACE, each spot is detected at the radius that fits it best (about 1.15 x the radius of the spot), and spots of different sizes are told apart.<br />Low values tend to add noise and detect small objects, high values tend to remove details and detect large objects.<br /><br />Technical: see <em>Radii Combination</em>. With SUM, changing the radii changes the values of the radial symmetry image, and thus the suitable <em>Radial Symmetry Threshold</em>; with SCALE_SPACE the values are normalized");
    public enum RADII_COMBINATION {SCALE_SPACE, SUM}
    EnumChoiceParameter<RADII_COMBINATION> radiiCombination = new EnumChoiceParameter<>("Radii Combination", RADII_COMBINATION.values(), RADII_COMBINATION.SCALE_SPACE).setLegacyInitializationValue(RADII_COMBINATION.SUM)
            .setHint("How the radial symmetry images computed at the different radii are combined.<ul><li>SCALE_SPACE: each spot is detected at the radius that fits its size best, and its value is about its amplitude (intensity at its center above the background, in normalized intensity units) whatever its size. Spots of different sizes can be told apart.</li><li>SUM: the images are added (configurations saved before 2026-12-09); the value depends on the radii and on the size of the spot</li></ul>Changing this option changes the suitable <em>Radial Symmetry Threshold</em> completely.<br /><br />Technical: SCALE_SPACE: the transform at radius r uses gradients at scale 0.5·r (instead of 1.5) and is smoothed at 0.5·r (at least 1 pixel), so that it has the same shape at all radii; it is then divided by its largest value on gaussian spots of amplitude 1 (reached for spots of σ ≈ 0.87·r, whose gradient is steepest at distance r), computed numerically with the same settings (2D / 3D, anisotropy). Seeds are local maxima in space and radius (max over the radii, then local maxima in space within <em>Max local radius</em>). Votes are split between neighboring pixels (sub-pixel), so that the transform varies smoothly with the radius and the position of the spot. Because of the pixel size, radii below 1.5 hardly distinguish spots smaller than ~1.5 pixel, and the value of a spot varies by up to ~1.4 x with its position within the pixel (calibration: average). SUM: transform of Loy & Zelinsky (2003) summed over the radii with gradients at scale 1.5");
    NumberParameter typicalSigma = new BoundedNumberParameter("Typical sigma", 1, 2, 1, null).setHint("Typical sigma of spot when fitted by a gaussian. Gaussian fit will be performed on an area of span 2 * σ +1 around the center. When two (or more) spot have spans that overlap, they are fitted together");
    ScaleXYZParameter maxLocalRadius = new ScaleXYZParameter("Max local radius", 1.5, 1.5 * 3, false).setNumberParameters(1, null, 1, true, true).setHint("Radius of local maxima filter for seed detection step. Increasing the value will decrease false positive spots but decrease the capacity to segment close spots. <br/> This parameter also defines the z-anisotropy ratio used for gaussian fit and gaussian and radial symmetry transform");
    enum NORMALIZATION_MODE {NO_NORMALIZATION, GLOBAL, PER_CELL, PER_CELL_CENTER}
    EnumChoiceParameter<NORMALIZATION_MODE> normMode = new EnumChoiceParameter<>("Intensity normalization", NORMALIZATION_MODE.values(), NORMALIZATION_MODE.GLOBAL)
            .setHint("Normalization of the input intensity, will influence the values of <em>Radial Symmetry Threshold</em> and <em>Seed Threshold</em>.<br>MEAN and STDEV of the background intensity are estimated within the cell (see <em>Background Estimation</em>). " +
                    "<br>PER_CELL: Normalization is I -> (I - MEAN) / GLOBAL_STDEV." +
                    "<br>GLOBAL: uses a median STDEV in the parent cell line. normalization is I -> (I - MEAN) / GLOBAL_STDEV." +
                    "<br>PER_CELL_CENTER: only removes MEAN (caution: before 2025 march 19, this mode was called NO_NORM)");
    BackgroundEstimation backgroundEstimation = new BackgroundEstimation();
    ConditionalParameter<NORMALIZATION_MODE> normCond = new ConditionalParameter<>(normMode).setActionParameters(NORMALIZATION_MODE.GLOBAL, backgroundEstimation.getParameter()).setActionParameters(NORMALIZATION_MODE.PER_CELL, backgroundEstimation.getParameter()).setActionParameters(NORMALIZATION_MODE.PER_CELL_CENTER, backgroundEstimation.getParameter());
    NumberParameter maxSigma = new BoundedNumberParameter("Sigma Filter", 2, 4, 1, null);
    IntervalParameter sigmaRange = new IntervalParameter("Sigma Filter", 3, 0, null, 1, 5)
            .setLegacyParameter((p, i)->i.setValue(((NumberParameter)p[0]).getDoubleValue(), 1), maxSigma)
            .setHint("Spot with a sigma value (from the gaussian fit) outside this range will be erased.");
    enum LOCAL_MAX_MODE {RadialSymetry, Gaussian}

    public EnumChoiceParameter<LOCAL_MAX_MODE> localMaxMode = new EnumChoiceParameter<>("Local Max Image", LOCAL_MAX_MODE.values(), LOCAL_MAX_MODE.Gaussian).setHint("On which image local max filter will be run to detects seeds");

    //NumberParameter symmetryThresholdLegacy = new NumberParameter<>("Radial Symmetry Threshold", 2, 5).setEmphasized(true) // was 2.25
    PluginParameter<Thresholder> symmetryThreshold = new PluginParameter<>("Radial Symmetry Threshold", Thresholder.class, new ConstantValue(1), false).setEmphasized(true).setHint("Radial Symmetry threshold for selection of watershed seeds (applied to the maximum over the radii).<br />With <em>Radii Combination</em> = SCALE_SPACE, the value of a spot is about its amplitude in normalized intensity units (e.g. in background standard deviations), e.g. 1 keeps spots whose center is at least 1 background standard deviation above the background (default; on curated data the best values were between 0.5 and 2) (configurations with <em>Radii Combination</em> = SUM used 0.3 by default).<br />Higher values tend to increase false negative detections and decrease false positive detection.<br /><br />Radial Symmetry transform allows to highlight spots in an image by estimating the local radial symmetry. Implementation of the algorithm described in Loy & Zelinsky, IEEE, 2003<br />  Configuration hint: refer to the <em>Radial Symmetry</em> image displayed in test mode");
    PluginParameter<Thresholder> intensityThreshold = new PluginParameter<>("Seed Threshold", Thresholder.class, new ConstantValue(3), false).setEmphasized(true).setHint("Threshold on gaussian for selection of watershed seeds (applied to the maximum over the smoothing scales).<br /> Higher values tend to increase false negative detections and decrease false positive detections.<br />Configuration hint: refer to <em>Gaussian</em> image displayed in test mode"); // was 1.6
    NumberParameter minOverlap = new BoundedNumberParameter("Min Overlap %", 1, 20, 0, 100).setHint("When the center of a spot (after gaussian fit) is located oustide the parent object class (e.g. bacteria), the spot is erased if the overlap percentage with the bacteria is inferior to this value. (0%: spots are never erased)");

    enum QUALITY {sqGR, sqIR, GR, IR, G, I}
    EnumChoiceParameter<QUALITY> quality = new EnumChoiceParameter<>("Quality Formula", QUALITY.values(), QUALITY.IR).setLegacyInitializationValue(QUALITY.sqGR).setHint("G = gaussian value at center, I = fit Intensity (amplitude of fitted  gaussian), R = radial symetry transform value at center, sq = square root. e.g.: sqIR = sqrt(I x R)");

    Parameter[] parameters = new Parameter[]{symmetryThreshold, intensityThreshold, normCond, radii, smoothScale, localMaxMode, maxLocalRadius, typicalSigma, sigmaRange, minOverlap, quality, radiiCombination}; // new parameters at the end: renamed parameters are loaded by position
    ProcessingVariables pv = new ProcessingVariables();
    boolean planeByPlane = false; // TODO set as parameter for "true" 3D images
    protected static String toolTipAlgo = "<br /><br /><em>Algorithmic Details</em>:<ul>"
            + "<li>Spots are detected by performing a gaussian fit on raw intensity at the location of <em>seeds</em>, defined as the regional maxima of the Radial Symmetry transform (or of the Gaussian transform, see <em>Local Max Image</em>), within the mask of the segmentation parent. Selected seeds have a Radial Symmetry value larger than <em>Radial Symmetry Seed Threshold</em> and a Gaussian value superior to <em>Seed Threshold</em></li>"
            + "<li>Scale space: when several radii (<em>Radii Combination</em> = SCALE_SPACE) or several smoothing scales are given, the transform is computed at each of them and normalized so that values at different scales are comparable. Seeds are local maxima in space and scale: the maximum over the scales is computed at each pixel, then its local maxima in space (within <em>Max local radius</em>). The thresholds apply to the maximum over the scales</li>"
            +"<li>A Gaussian Fit is performed on each spot: see <em>Typical Sigma</em> parameter. Segmented spots can be Filtered according to their radii: see <em>Sigma Filter</em> parameter</li>"
            + "<li>A quality parameter defined as √(Radial Symmetry x Gaussian) at the center of the spot is computed (e.g. used in <em>NestedSpotTracker</em>)</li></ul>" +
            "<br />In order to increase robustness to variations in the background fluorescence in bacteria, the input image can be first normalized by subtracting the mean value and dividing by the standard-deviation value of the background signal within the cell. See <em>Intensity normalization parameter</em><br/>Radial Symmetry & Gaussian transforms are then computed on the normalized image.";
    protected static String toolTipDispImage = "<br /><br />Images displayed in test mode:" +
            "<ul><li><em>Gaussian</em>: Gaussian transform applied to the normalized input image.<br />This image can be used to tune the <em>Seed Threshold</em> parameter, which should be lower than the intensity of the center of the spots and larger than the background intracellular fluorescence on the <em>Gaussian</em> transformed image.</li>" +
            "<li><em>Radial Symmetry</em>: Radial Symmetry transform applied to the normalized input image.<br />This image can be used to tune the <em>Radial Symmetry Seed Threshold</em> parameter, which should be lower than the intensity of the center of the spots and larger than the background intracellular fluorescence on the <em>Radial Symmetry</em> transformed image.<br />This image can also be used to tune the <em>Propagation Threshold</em> parameter, which value should be lower than the intensity inside the spots and larger than the background intracellular fluorescence on the <em>Radial Symmetry</em> transformed image</li>";
    protected static String toolTipDispImageAdvanced = "<li><em>Seeds</em>: Selected seeds for gaussian fit</li></ul>";
    protected static String toolTipSimple ="<b>Fluorescence Spot Detection</b>.<br />" +
            "Segments spot-like objects in fluorescence images using a criterion on the Gaussian and the Radial Symmetry transforms. <br />If spot detection is not satisfying try changing the <em>Seed Threshold</em> and/or <em>Radial Symmetry Seed Threshold</em>. ";

    // tool tip interface
    @Override
    public String getHintText() {
        return toolTipSimple+toolTipAlgo+toolTipDispImage+toolTipDispImageAdvanced;
    }

    @Override
    public String getSimpleHintText() {
        return toolTipSimple + toolTipDispImage+ "</ul>";
    }

    public LegacySpotSegmenterRS() {}


    /**
     * See {@link #run(Image, int, SegmentedObject, Thresholder, Thresholder)}
     * @param input
     * @param objectClassIdx
     * @param parent
     * @return 
     */
    @Override
    public RegionPopulation runSegmenter(Image input, int objectClassIdx, SegmentedObject parent) {
        return run(input, objectClassIdx, parent, symmetryThreshold.instantiatePlugin(), intensityThreshold.instantiatePlugin());
    }
    // testable
    Map<SegmentedObject, TestDataStore> stores;
    @Override public void setTestDataStore(Map<SegmentedObject, TestDataStore> stores) {
        this.stores=  stores;
    }

    private static class ProcessingVariables {
        Image input;
        Image[] smooth, radialSymmetry; // one map per scale
        ImageByte localMax; // precomputed local maxima (single map), or null
        boolean symScaled, smoothScaled;
        double[] ms;
        double[] smoothScales;
        boolean smoothPlaneByPlane;
        double globalScale = Double.NaN;
        public void initPV(Image input, ImageMask mask, double[] smoothScales, boolean smoothPlaneByPlane, NORMALIZATION_MODE norm, BackgroundEstimation backgroundEstimation) {
            this.input=input;
            this.smoothScales=smoothScales;
            this.smoothPlaneByPlane = smoothPlaneByPlane;
            if (ms == null) {
                if (NORMALIZATION_MODE.NO_NORMALIZATION.equals(norm)) {
                    ms = new double[]{0, 1};
                } else ms = backgroundEstimation.getMeanAndSigma(input, mask);
                if (NORMALIZATION_MODE.GLOBAL.equals(norm) && !Double.isNaN(globalScale)) ms[1] = globalScale;
                if (NORMALIZATION_MODE.PER_CELL_CENTER.equals(norm)) ms[1] = 1;
            }
        }

        public ImageByte getLocalMaxMap() {
            if (localMax==null) return null;
            if (!localMax.sameDimensions(input)) localMax = localMax.cropWithOffset(input.getBoundingBox());
            return localMax;
        }

        public Image getScaledInput() {
            return ImageOperations.affineOperation2WithOffset(input, null, 1/ms[1], -ms[0]).setName("Scaled Input");
        }
        protected Image[] getSmoothedMaps() {
            if (smooth==null) throw new RuntimeException("Smooth map not initialized");
            if (!smoothScaled) {
                for (int i = 0; i<smooth.length; ++i) {
                    if (!smooth[i].sameDimensions(input)) smooth[i] = smooth[i].cropWithOffset(input.getBoundingBox()); // map was computed on parent that differs from segmentation parent
                    double s = LegacySpotSegmenter.gaussianScaleNormalization(smoothScales[i], smooth[i].sizeZ()>1 && !smoothPlaneByPlane ? 3 : 2); // scale-space normalization
                    ImageOperations.affineOperation2WithOffset(smooth[i], smooth[i], s/ms[1], -ms[0]);
                }
                smoothScaled=true;
            }
            return smooth;
        }

        protected Image[] getRadialSymmetryMaps() {
            if (radialSymmetry==null) throw new RuntimeException("Radial Symmetry map not initialized");
            if (!symScaled) {
                for (int i = 0; i<radialSymmetry.length; ++i) {
                    if (!radialSymmetry[i].sameDimensions(input)) radialSymmetry[i] = radialSymmetry[i].cropWithOffset(input.getBoundingBox()); // map was computed on parent that differs from segmentation parent
                    ImageOperations.affineOperation2WithOffset(radialSymmetry[i], radialSymmetry[i], 1/ms[1], 0); // scale-space normalization is applied when the maps are computed
                }
                symScaled =true;
            }
            return radialSymmetry;
        }
    }
    /**
     * Spots are detected using a seeded watershed algorithm in the laplacian transform
     * Input image is scaled by removing the mean value and dividing by the standard-deviation value of the background within the segmentation parent
     * Seeds are set on regional maxima of the laplacian transform, within the mask of {@param parent}, with laplacian value superior to {@param thresholdSeeds} and gaussian value superior to {@param intensityThreshold}
     * If several scales are provided, the laplacian globalScale space will be computed (3D for 2D input, and 4D for 3D input) and the seeds will be 3D/4D local extrema in the globalScale space in order to determine at the same time their globalScale and spatial localization
     * Watershed propagation is done within the mask of {@param parent} until laplacian values reach {@param thresholdPropagation}
     * A quality parameter in computed as √(radial symmetry x gaussian) at the center of the spot
     * @param input pre-filtered image from which spots will be detected
     * @param parent segmentation parent
     * @param thresholderSeeds minimal laplacian value to segment a spot
     * @param intensityThresholder minimal gaussian value to segment a spot
     * @return segmented spots
     */
    public RegionPopulation run(Image input, int objectClassIdx, SegmentedObject parent, Thresholder thresholderSeeds, Thresholder intensityThresholder) {
        ImageMask parentMask = parent.getMask().sizeZ()!=input.sizeZ() ? new ImageMask2D(parent.getMask()) : parent.getMask();
        this.pv.initPV(input, parentMask, getSmoothScales(), planeByPlane, normMode.getSelectedEnum(), backgroundEstimation);
        if (pv.smooth==null || pv.radialSymmetry==null) throw new RuntimeException("Spot Segmenter not parametrized");//setMaps(computeMaps(input, input));
        Image[] smoothMaps = pv.getSmoothedMaps();
        Image[] radSymMaps = pv.getRadialSymmetryMaps();
        Image smooth = maxOverScales(smoothMaps).setName("Gaussian");
        Image radSym = maxOverScales(radSymMaps).setName("RadialSymmetryTransform");
        bacmman.processing.optimization.EvaluationMonitor.check(parent); // parameter optimization: stops when cancelled (maps are the longest step)

        double thresholdSeeds = thresholderSeeds.runThresholder(radSym, parent);
        double intensityThreshold = intensityThresholder.runThresholder(smooth, parent);

        if (stores!=null) {
            if (!(thresholderSeeds instanceof ConstantValue)) Core.userLog("Radial Symmetry Threshold: "+thresholdSeeds);
            if (!(intensityThresholder instanceof ConstantValue)) Core.userLog("Intensity Threshold: "+intensityThreshold);
        }

        Image[] primaryMaps = LOCAL_MAX_MODE.Gaussian.equals(localMaxMode.getSelectedEnum()) ? smoothMaps : radSymMaps;
        ImageByte precomputedLM = primaryMaps.length == 1 ? pv.getLocalMaxMap() : null; // single scale: local maxima computed on the parent (same as before scale space)
        final ImageByte seedMap = precomputedLM != null ? precomputedLM : scaleSpaceLocalMax(primaryMaps, parentMask, getLocalMaxNeighborhood(input), parallel);
        //logger.debug("get seeds...");
        List<Point> seeds = new ArrayList<>();
        BoundingBox.loop(new SimpleBoundingBox(seedMap).resetOffset(),
                (x, y, z)->seeds.add(new Point(x, y, z)),
                (x, y, z)->seedMap.insideMask(x, y, z)
                        && smooth.getPixel(x, y, z)>=intensityThreshold
                        && radSym.getPixel(x, y, z)>=thresholdSeeds, parallel);
        seeds.removeIf(Objects::isNull);
        //logger.debug("get seeds done (parallel: {})", parallel);
        if (stores!=null) {
            //Image seeMapDisplay = new ImageByte("Seeds", seedMap);
            //seeds.forEach(p -> seeMapDisplay.setPixel(p.getIntPosition(0), p.getIntPosition(1), p.getIntPosition(2), 1));
            //stores.get(parent).addIntermediateImage("Seeds", seeMapDisplay);
            stores.get(parent).addIntermediateImage("Gaussian", smooth);
            stores.get(parent).addIntermediateImage("RadialSymmetryTransform", radSym);
            Function<Image[], LazyImage5DPlane> getImage5D = (SZ) -> new LazyImage5DPlane<>("", fcz->SZ[fcz[1]].getZPlane(fcz[2]), new int[]{1, SZ.length, SZ[0].sizeZ()});
            if (smoothMaps.length>1) stores.get(parent).addIntermediateImage("Gaussian: Scale-space", getImage5D.apply(smoothMaps));
            if (radSymMaps.length>1) stores.get(parent).addIntermediateImage("RadialSymmetryTransform: Scale-space", getImage5D.apply(radSymMaps));
            if (primaryMaps.length>1 && stores.get(parent).isExpertMode()) { // scale of each seed
                ImageFloat seedScale = new ImageFloat("Seed Scale", seedMap);
                double[] scales = primaryMaps == smoothMaps ? getSmoothScales() : getRadii();
                for (Point p : seeds) seedScale.setPixel(p.getIntPosition(0), p.getIntPosition(1), p.getIntPosition(2), scales[argMaxScale(primaryMaps, p.getIntPosition(0), p.getIntPosition(1), p.getIntPosition(2))]);
                stores.get(parent).addIntermediateImage("Seed Scale", seedScale);
            }
        }
        List<Spot> segmentedSpots;
        Image fitImage = getParent(parent, objectClassIdx).getPreFilteredImage(objectClassIdx); // we need full image to fit. In case segmentation is occurring in segmentation parent, then fit will occur in parent

        Consumer<Map<Point, Spot>> removeSpotsFarFromSeeds = seedMapSpot -> { // filter by distance from original seed
            Map<Point, Double> distSqFromSeed = seedMapSpot.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, e->e.getValue().getCenter().distSq(e.getKey())));
            double maxDistSq = Math.pow(2 * typicalSigma.getValue().doubleValue(), 2);
            distSqFromSeed.entrySet().stream()
                    .filter(e->e.getValue()>=maxDistSq || Double.isNaN(e.getValue()) || Double.isInfinite(e.getValue()) )
                    .forEach(e -> seedMapSpot.remove(e.getKey()));
        };

        segmentedSpots = new ArrayList<>();
        if (planeByPlane && seedMap.sizeZ()>1) {
            List<Image> fitImagePlanes = fitImage.splitZPlanes();
            List<Image> smoothPlanes = smooth.splitZPlanes();
            List<Image> radSymPlanes = radSym.splitZPlanes();
            IntStream.range(0, fitImagePlanes.size()).forEachOrdered(z -> {
                List<Point> seedsZ = seeds.stream().filter(p -> p.get(2)==z).collect(Collectors.toList());
                bacmman.processing.optimization.EvaluationMonitor.check(parent); // parameter optimization: stops when cancelled (gaussian fit)
                Map<Point, Spot> seedMapSpotsZ = fitAndSetQuality(radSymPlanes.get(z), smoothPlanes.get(z), fitImagePlanes.get(z), seedsZ, seedsZ, typicalSigma.getDoubleValue(), typicalSigma.getDoubleValue() * getAnisotropyRatio(input), quality.getSelectedEnum(), parallel);
                removeSpotsFarFromSeeds.accept(seedMapSpotsZ);
                segmentedSpots.addAll(seedMapSpotsZ.values());
            });
            segmentedSpots.forEach(s->s.setIs2D(false));
        } else {
            //logger.debug("gaussian fit...");
            bacmman.processing.optimization.EvaluationMonitor.check(parent); // parameter optimization: stops when cancelled (gaussian fit)
            Map<Point, Spot> seedMapSpot = fitAndSetQuality(radSym, smooth, fitImage, seeds, seeds, typicalSigma.getDoubleValue(), typicalSigma.getDoubleValue() * getAnisotropyRatio(input), quality.getSelectedEnum(), parallel);
            removeSpotsFarFromSeeds.accept(seedMapSpot);
            segmentedSpots.addAll(seedMapSpot.values());
        }
        // remove spots with center outside mask
        double minOverlap = this.minOverlap.getValue().doubleValue()/100d;
        if (minOverlap>0) {
            segmentedSpots.removeIf(s -> {
                if (!parentMask.contains(s.getCenter()) || !parentMask.insideMask(s.getCenter().getIntPosition(0), s.getCenter().getIntPosition(1), (int) (s.getCenter().getWithDimCheck(2) + 0.5))) {
                    //logger.debug("spot center outside mask. overlap: {}, size: {}, ratio: {}", s.getOverlapArea(parent.getRegion(), parent.getBounds(), null), s.size(), s.getOverlapArea(parent.getRegion(), parent.getBounds(), null) / s.size());
                    return (s.getOverlapArea(parent.getRegion(), parent.getBounds(), null) / s.size()) < minOverlap;
                }
                return false;
            });
        }
        // filter by radius
        double[] sigmaRange = this.sigmaRange.getValuesAsDouble();
        segmentedSpots.removeIf(s->s.getRadius()>sigmaRange[1] || s.getRadius()<sigmaRange[0]);
        RegionPopulation pop = new RegionPopulation(segmentedSpots, smooth);
        pop.sortBySpatialOrder(ObjectOrderTracker.IndexingOrder.YXZ);

        return pop;
    }
    /**
     * @return pixel-wise maximum of {@param maps} (the map itself if there is only one)
     */
    public static Image maxOverScales(Image[] maps) {
        if (maps.length == 1) return maps[0];
        ImageFloat res = new ImageFloat("", maps[0]);
        BoundingBox.loop(new SimpleBoundingBox(res).resetOffset(), (x, y, z) -> {
            double max = maps[0].getPixel(x, y, z);
            for (int i = 1; i<maps.length; ++i) max = Math.max(max, maps[i].getPixel(x, y, z));
            res.setPixel(x, y, z, max);
        });
        return res;
    }

    /**
     * @return index of the map with the largest value at (x, y, z) (smallest index in case of equality)
     */
    public static int argMaxScale(Image[] maps, int x, int y, int z) {
        int best = 0;
        for (int i = 1; i<maps.length; ++i) if (maps[i].getPixel(x, y, z) > maps[best].getPixel(x, y, z)) best = i;
        return best;
    }

    /**
     * Local maxima in space and scale: local maxima in space of the maximum over the scales, the scale of a local maximum is given by {@link #argMaxScale(Image[], int, int, int)}.
     * Equivalent to a neighborhood made of {@param neighborhood} at all scales: at each position, at most one scale is selected
     * @param maps one map per scale, normalized so that values at different scales are comparable
     * @param mask local maxima are searched within this mask
     * @param neighborhood spatial neighborhood
     * @return local maxima
     */
    public static ImageByte scaleSpaceLocalMax(Image[] maps, ImageMask mask, Neighborhood neighborhood, boolean parallel) {
        return Filters.localExtrema(maxOverScales(maps), null, true, mask, neighborhood, parallel);
    }

    protected Neighborhood getLocalMaxNeighborhood(Image image) {
        return Filters.getNeighborhood(maxLocalRadius.getScaleXY(), maxLocalRadius.getScaleZ(image.getScaleXY(), image.getScaleZ()), image);
    }

    // radial symmetry in scale space
    /** gradient scale of the radial symmetry transform at radius r, in scale space: proportional to r so that the transform has the same shape at all radii */
    public static double radialSymmetryGradientScale(double radius) {
        return Math.max(0.5, 0.5 * radius);
    }
    /** smoothing of the votes at radius r: max(0.5 r, 1) pixel: proportional to r (same shape at all radii), at least 1 pixel so that the peak of the transform is not narrower than a pixel (its sampled value would depend on the sub-pixel position of the spot) */
    public static double radialSymmetryVoteSmoothing(double radius) {
        return Math.max(1, 0.5 * radius);
    }

    /**
     * Size of the gaussian spot that matches a radius: the gradient magnitude (at scale g) of a gaussian spot of standard deviation σ is maximal at distance √(σ² + g²) from its center, whose pixels vote for the center at radius r = √(σ² + g²)
     * @return σ = √(r² - g²) (0.87 r for r ≥ 1), at least 0.5
     */
    public static double radialSymmetryMatchedSpotScale(double radius) {
        double g = radialSymmetryGradientScale(radius);
        return Math.max(0.5, Math.sqrt(Math.max(0, radius * radius - g * g)));
    }

    /**
     * Radial symmetry transform at a single radius, normalized for scale space (see {@link #radialSymmetryScaleNormalization(double, boolean, double)}): a gaussian spot of amplitude A whose size matches the radius gives ≈ A
     * @param zRatio anisotropy: scale in Z = scale in XY x zRatio
     */
    public static Image radialSymmetryScaleSpace(Image image, double radius, double zRatio, boolean parallel) {
        double g = radialSymmetryGradientScale(radius);
        Image res = FastRadialSymmetryTransformUtil.runTransform(image, new double[]{radius}, FastRadialSymmetryTransformUtil.fluoSpotKappa, false, FastRadialSymmetryTransformUtil.GRADIENT_SIGN.POSITIVE_ONLY, radialSymmetryVoteSmoothing(radius) / radius, 1, 0, true, parallel, g, g * zRatio);
        double c = radialSymmetryScaleNormalization(radius, image.sizeZ()>1, zRatio);
        return ImageOperations.affineOpMulAdd(res, res, c, 0).setName("radial symmetry: "+radius);
    }

    private static final Map<String, Double> RS_NORMALIZATION = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Scale normalization of the radial symmetry transform at a radius: inverse of the largest value of the transform over gaussian spots of amplitude 1 and any size, so that values at different radii are comparable and correspond to the amplitude of the spot (a spot gets ≈ its amplitude at the radius that fits it best).
     * In the continuum, the largest value is reached for the spot whose gradient is steepest at distance r (see {@link #radialSymmetryMatchedSpotScale(double)}). The transform is linear in the amplitude, but no analytic normalization exists: it depends on kappa(r), and on the sampling (spots smaller than ~1 pixel are under-sampled, which shifts the best spot size at small radii). It is thus computed numerically, with the same settings (2D / 3D, anisotropy), for spot sizes from 0.5 x to 1.5 x the matched size, averaged over 2 sub-pixel positions of the spot (largest value around the center), and cached
     * @param is3D 3D transform
     * @param zRatio anisotropy (3D only)
     */
    public static double radialSymmetryScaleNormalization(double radius, boolean is3D, double zRatio) {
        String key = radius + (is3D ? ";" + zRatio : ";2D");
        return RS_NORMALIZATION.computeIfAbsent(key, k -> {
            double sm = radialSymmetryMatchedSpotScale(radius);
            double max = 0;
            for (int i = 0; i<9; ++i) max = Math.max(max, spotRadialSymmetry(radius, Math.max(0.4, sm * (0.5 + i * 0.125)), is3D, zRatio));
            return max > 0 ? 1 / max : 1;
        });
    }

    /** value of the transform at radius {@param radius} at the center of a gaussian spot of amplitude 1 and standard deviation {@param s} (s x zRatio in Z) */
    static double spotRadialSymmetry(double radius, double s, boolean is3D, double zRatio) {
        double sz = s * zRatio;
        double g = radialSymmetryGradientScale(radius);
        int half = (int)Math.ceil(Math.max(5 * radius, 4 * s) + 4 * g + 4);
        int halfZ = is3D ? Math.max(2, (int)Math.ceil(half * zRatio)) : 0;
        int size = 2 * half + 1, sizeZ = 2 * halfZ + 1;
        double[][] offsets = new double[][]{{0, 0}, {0.5, 0.5}};
        double sum = 0;
        for (double[] o : offsets) {
            ImageFloat im = new ImageFloat("", size, size, sizeZ);
            BoundingBox.loop(new SimpleBoundingBox(im), (x, y, z) -> {
                double dx = x - half - o[0], dy = y - half - o[1], dz = z - halfZ;
                double v = (dx * dx + dy * dy) / (2 * s * s) + (is3D ? dz * dz / (2 * sz * sz) : 0);
                im.setPixel(x, y, z, Math.exp(-v));
            });
            Image rs = FastRadialSymmetryTransformUtil.runTransform(im, new double[]{radius}, FastRadialSymmetryTransformUtil.fluoSpotKappa, false, FastRadialSymmetryTransformUtil.GRADIENT_SIGN.POSITIVE_ONLY, radialSymmetryVoteSmoothing(radius) / radius, 1, 0, true, false, g, g * zRatio);
            double max = Double.NEGATIVE_INFINITY;
            for (int z = Math.max(0, halfZ - 1); z <= Math.min(sizeZ - 1, halfZ + 1); ++z) {
                for (int y = half - 1; y <= half + 1; ++y) {
                    for (int x = half - 1; x <= half + 1; ++x) max = Math.max(max, rs.getPixel(x, y, z));
                }
            }
            sum += max;
        }
        return sum / offsets.length;
    }

    public static void removeCloseSpots(List<Region> regions, double minDist) {
        for (int i = 0; i<regions.size()-1; ++i) {
            for (int j=i+1; j<regions.size(); ++j) {
                logger.debug("i: {}, j: {}, dist: {}, would remove last: {}", i, j, regions.get(i).getCenter().dist(regions.get(j).getCenter()), regions.get(i).getQuality()>=regions.get(j).getQuality());
                if (regions.get(i).getCenter().dist(regions.get(j).getCenter())<=minDist) {
                    if (regions.get(i).getQuality()>=regions.get(j).getQuality()) {
                        regions.remove(j);
                        --j;
                    } else {
                        regions.set(i, regions.get(j));
                        regions.remove(j);
                        j=i;
                    }
                }
            }
        }
    }
    private static Map<Point, Spot> fitAndSetQuality(Image radSym, Image smoothedIntensity, Image fitImage, List<Point> allSeeds, List<Point> seedsToSpots, double typicalSigma, double typicalSigmaZ, QUALITY formula, boolean parallel) {
        if (seedsToSpots.isEmpty()) return Collections.emptyMap();
        Offset off = !fitImage.sameDimensions(radSym) ? new SimpleOffset(radSym).translate(fitImage.getBoundingBox().reverseOffset()) : null;
        if (off!=null) allSeeds.forEach(p->p.translate(off)); // translate point to fitImages bounds
        long t0 = System.currentTimeMillis();
        GaussianFit.GaussianFitConfig config = new GaussianFit.GaussianFitConfig(typicalSigma, typicalSigmaZ, true).setMaxCenterDisplacement(Math.max(1.5, typicalSigma/2))
                .setFittingBoxRadius((int)Math.ceil(2*typicalSigma+1))
                .setCoFitDistance(2*typicalSigma+1);
        Map<Point, double[]> fit = GaussianFit.run(fitImage, allSeeds, config, null, parallel);
         long t1 = System.currentTimeMillis();
        //logger.debug("spot fitting: {}ms / spot", ((double)(t1-t0))/allSeeds.size());
        Map<Point, Spot> res = seedsToSpots.stream()
                .collect(Collectors.toMap(Function.identity(), s -> GaussianFit.spotMapper.apply(fit.get(s), false, fitImage)));
        res.entrySet().removeIf(e -> {
            Spot s = e.getValue();
            return Double.isNaN(s.getRadius()) || Double.isNaN(s.getIntensity()) || !s.getCenter().isValid() || !s.getBounds().isValid();
        });
        if (off!=null) {
            Offset rev = off.duplicate().reverseOffset();
            res.forEach((seed, spot)-> {
                seed.translateRev(off); // translate back
                spot.translate(rev);
            });
        }
        BoundingBox bounds = radSym.getBoundingBox().resetOffset();
        for (Spot o : res.values()) { // quality criterion : sqrt (smooth * radSym)
            Point center = bounds.contains(o.getCenter()) ? o.getCenter() : o.getCenter().duplicate().ensureWithinBounds(bounds);
            double zz = center.numDimensions()>2?center.get(2):0;
            double R = radSym.getPixel(center.get(0), center.get(1), zz);
            double I = o.getIntensity();
            double G = smoothedIntensity.getPixel(center.get(0), center.get(1), zz);
            double Q;
            switch (formula) {
                case I:
                    Q = I;
                    break;
                case G:
                    Q = G;
                    break;
                case IR:
                    Q = I * R;
                    break;
                case GR:
                    Q = G * R;
                    break;
                case sqGR:
                    Q = Math.sqrt(I * R);
                    break;
                case sqIR:
                default:
                    Q = Math.sqrt(G * R);
                    break;
            }
            o.setQuality(Q);
        }
        return res;
    }

    @Override
    public Parameter[] getParameters() {
        return parameters;
    }


    protected boolean verboseManualSeg;
    public void setManualSegmentationVerboseMode(boolean verbose) {
        this.verboseManualSeg=verbose;
    }

    private static SegmentedObject getParent(SegmentedObject parent, int objectClassIdx) {
        int parentIdx = parent.getExperimentStructure().getParentObjectClassIdx(objectClassIdx);
        if (parent.getStructureIdx()==parentIdx) return parent;
        else return parent.getParent(parentIdx);
    }

    @Override
    public RegionPopulation manualSegment(Image input, SegmentedObject parent, ImageMask segmentationMask, int objectClassIdx, List<Point> seedObjects) {
        this.pv.initPV(input, segmentationMask, getSmoothScales(), planeByPlane, normMode.getSelectedEnum(), backgroundEstimation);
        if (pv.smooth==null || pv.radialSymmetry==null) setMaps(computeMaps(parent.getRawImage(objectClassIdx), input, parent.getMask(), false), Double.NaN);
        else logger.debug("manual seg: maps already set!");
        Image radialSymmetryMap = maxOverScales(pv.getRadialSymmetryMaps());
        Image smooth = maxOverScales(pv.getSmoothedMaps());
        Image fitImage = getParent(parent, objectClassIdx).getPreFilteredImage(objectClassIdx);
        List<Point> allObjects = parent.getChildren(objectClassIdx)
                .map(o->o.getRegion().getCenter().duplicate().translateRev(parent.getBounds()))
                .collect(Collectors.toList());

        allObjects.addAll(seedObjects);
        Map<Point, Spot> segmentedSpots = fitAndSetQuality(radialSymmetryMap, smooth, fitImage, allObjects, seedObjects, typicalSigma.getDoubleValue(), typicalSigma.getDoubleValue() * getAnisotropyRatio(input), quality.getSelectedEnum(), parallel);
        RegionPopulation pop = new RegionPopulation(segmentedSpots.values(), smooth);
        pop.sortBySpatialOrder(ObjectOrderTracker.IndexingOrder.YXZ);
        if (verboseManualSeg) {
            Image seedMap = new ImageByte("seeds from: "+input.getName(), input);
            for (Point p : seedObjects) seedMap.setPixel(p.getIntPosition(0), p.getIntPosition(1), p.getIntPosition(2), 1);
            //Core.showImage(seedMap);
            Core.showImage(radialSymmetryMap.setName("Radial Symmetry (watershedMap). "));
            Core.showImage(smooth.setName("Smoothed. Scales: "+Arrays.toString(getSmoothScales())));
        }
        return pop;
    }

    protected double getAnisotropyRatio(Image input) {
        return maxLocalRadius.getScaleZ(input.getScaleXY(), input.getScaleZ()) / maxLocalRadius.getScaleXY();
    }

    @Override
    public RegionPopulation splitObject(Image input, SegmentedObject parent, int objectClassIdx, Region object) {
        Image wsMap = FastRadialSymmetryTransformUtil.runTransform(input, getRadii(), FastRadialSymmetryTransformUtil.fluoSpotKappa, false, FastRadialSymmetryTransformUtil.GRADIENT_SIGN.POSITIVE_ONLY, 1.5, 1, 0, parallel, 1.5, 1.5 * getAnisotropyRatio(input));
        wsMap = object.isAbsoluteLandMark() ? wsMap.cropWithOffset(object.getBounds()) : wsMap.crop(object.getBounds());
        RegionPopulation res =  WatershedObjectSplitter.splitInTwoSeedSelect(wsMap, object.getMask(), true, true, manualSplitVerbose, parallel);
        res.translate(object.getBounds(), object.isAbsoluteLandMark());
        return res;
    }

    boolean manualSplitVerbose;
    @Override
    public void setSplitVerboseMode(boolean verbose) {
        manualSplitVerbose=verbose;
    }

    // track parametrizable
    /**
     * Compute Maps on parent image 
     * {@link #runSegmenter(Image, int, SegmentedObject) } is supposed to be called from bacteria, thus to avoid border effect gaussian smooth and laplacian transform should be computed on microchannel images
     * @param structureIdx
     * @param parentTrack
     * @return 
     */
    @Override
    public TrackConfigurer<LegacySpotSegmenterRS> run(int structureIdx, List<SegmentedObject> parentTrack) {
        if (parentTrack.isEmpty()) return (p, s) -> {};
        Function<SegmentedObject, ImageMask> getParentMask = p -> {
            int segParent = p.getExperimentStructure().getSegmentationParentObjectClassIdx(structureIdx);
            if (segParent == p.getStructureIdx()) return p.getMask();
            return p.getChildRegionPopulation(segParent).getLabelMap();
        };
        ProgressCallback.SubProgress progress = ProgressContext.subProgress(parentTrack.size()); // progress in frames for which maps are computed
        progress.setMessage("LegacySpotSegmenterRS: computing maps");
        Map<SegmentedObject, Image[]> parentMapImages = parentTrack.stream().collect(Collectors.toMap(p->p, p-> {
            Image[] maps = computeMaps(p.getRawImage(structureIdx), p.getPreFilteredImage(structureIdx), getParentMask.apply(p), true);
            progress.increment();
            return maps;
        }));
        return (p, s) -> s.setMaps(parentMapImages.get(p), getScale(structureIdx, parentTrack));
    }

    @Override
    public ProcessingPipeline.PARENT_TRACK_MODE parentTrackMode() {
        return ProcessingPipeline.PARENT_TRACK_MODE.MULTIPLE_INTERVALS;
    }

    /**
     * @return gaussian maps (one per smoothing scale), radial symmetry maps (one per radius in scale space, one otherwise), local maxima of the primary map if it is a single map ({@param localMax}), otherwise null
     */
    protected Image[] computeMaps(Image rawSource, Image filteredSource, ImageMask parentMask, boolean localMax) {
        double[] smoothScales = getSmoothScales();
        double ratio = getAnisotropyRatio(rawSource);
        boolean pbp = planeByPlane && filteredSource.sizeZ()>1;
        List<Image> maps = new ArrayList<>();
        for (double smoothScale : smoothScales) {
            Function<Image, Image> gaussF = smoothScale > 0 ? f->ImageDerivatives.gaussianSmooth(f, ImageDerivatives.getScaleArray(smoothScale, smoothScale * ratio, rawSource), parallel).setName("gaussian: "+smoothScale) : f -> TypeConverter.toFloat(f, null, true);
            maps.add(pbp && smoothScale > 0 ? ImageOperations.applyPlaneByPlane(filteredSource, gaussF) : gaussF.apply(filteredSource));
        }
        if (isScaleSpace()) {
            for (double r : getRadii()) {
                Function<Image, Image> symF = f -> radialSymmetryScaleSpace(f, r, ratio, parallel);
                maps.add(pbp ? ImageOperations.applyPlaneByPlane(filteredSource, symF) : symF.apply(filteredSource));
            }
        } else {
            Function<Image, Image> symF = f->FastRadialSymmetryTransformUtil.runTransform(f, getRadii(), FastRadialSymmetryTransformUtil.fluoSpotKappa, false, FastRadialSymmetryTransformUtil.GRADIENT_SIGN.POSITIVE_ONLY, 0.5,1, 0, parallel, 1.5, 1.5 * ratio);
            maps.add(pbp ? ImageOperations.applyPlaneByPlane(filteredSource, symF) : symF.apply(filteredSource));
        }
        int nG = smoothScales.length;
        if (parentMask.sizeZ() == 1 && filteredSource.sizeZ() > 1) parentMask = new ImageMask2D(parentMask);
        ImageByte lm = null;
        if (localMax) { // single primary map: local maxima are computed on the parent. Otherwise in scale space after normalization, see run
            List<Image> primary = LOCAL_MAX_MODE.Gaussian.equals(localMaxMode.getSelectedEnum()) ? maps.subList(0, nG) : maps.subList(nG, maps.size());
            if (primary.size() == 1) {
                Neighborhood n = Filters.getNeighborhood(maxLocalRadius.getScaleXY(), maxLocalRadius.getScaleZ(rawSource.getScaleXY(), rawSource.getScaleZ()), filteredSource);
                lm = Filters.localExtrema(primary.get(0), null, true, parentMask, n, false);
            }
        }
        maps.add(lm);
        return maps.toArray(new Image[0]);
    }

    private double getScale(int structureIdx, List<SegmentedObject> parentTrack) {
        switch (normMode.getSelectedEnum()) {
            case NO_NORMALIZATION:
            default: {
                return 1;
            }
            case PER_CELL: {
                return Double.NaN;
            }
            case GLOBAL: {
                int segmentationParentIdx = parentTrack.get(0).getExperimentStructure().getSegmentationParentObjectClassIdx(structureIdx);
                int parentIdx = parentTrack.get(0).getStructureIdx();
                Stream<SegmentedObject> allParents = parentIdx==segmentationParentIdx ? parentTrack.stream() : SegmentedObjectUtils.getAllChildrenAsStream(parentTrack.stream(), segmentationParentIdx);
                return ArrayUtil.median(allParents.parallel().mapToDouble(p -> {
                    Image input = p.getParent(parentIdx).getPreFilteredImage(structureIdx);
                    ImageMask mask = p.getMask();
                    return backgroundEstimation.getMeanAndSigma(input, mask)[1];
                }).toArray());
            }
        }
    }
    
    protected void setMaps(Image[] maps, double scale) {
        if (maps==null) return;
        int nG = getSmoothScales().length, nR = isScaleSpace() ? getRadii().length : 1;
        if (maps.length!=nG+nR+1) throw new IllegalArgumentException("Maps should be of length "+(nG+nR+1)+": gaussian for each smoothing scale, radial symmetry (for each radius in scale space), local maxima");
        this.pv.smooth=Arrays.copyOfRange(maps, 0, nG);
        this.pv.radialSymmetry=Arrays.copyOfRange(maps, nG, nG+nR);
        this.pv.globalScale = scale;
        this.pv.localMax = maps[nG+nR]==null? null : (ImageByte)maps[nG+nR];
    }

    boolean parallel = false;

    @Override
    public void setMultiThread(boolean parallel) {
        this.parallel = parallel;
    }

    // optimization hints: thresholds are given by the thresholder plugins (e.g. sigma factors of BackgroundThresholder)
    /**
     * @return radii of the radial symmetry transform
     */
    public double[] getRadii() {
        return radii.getArrayDouble();
    }

    /**
     * @return smoothing scales of the gaussian transform
     */
    public double[] getSmoothScales() {
        return smoothScale.getArrayDouble();
    }

    /** @return true if the radial symmetry transform is computed in scale space, false if summed over the radii */
    public boolean isScaleSpace() {
        return RADII_COMBINATION.SCALE_SPACE.equals(radiiCombination.getSelectedEnum());
    }

    @Override
    public java.util.List<bacmman.processing.optimization.OptimizationHint> getOptimizationHints() {
        // constant seed threshold: applied to the smoothed image, whose 0 is the background level only with normalization (logarithmic range, as ConstantValue); without normalization it is a raw intensity (arbitrary offset, e.g. camera baseline): linear range
        bacmman.processing.optimization.OptimizationHint seedValue = NORMALIZATION_MODE.NO_NORMALIZATION.equals(normMode.getSelectedEnum()) ? bacmman.processing.optimization.OptimizationHint.ofNested(intensityThreshold, "Value") : null;
        if (seedValue != null) seedValue = bacmman.processing.optimization.OptimizationHint.aroundValue((NumberParameter<?>) seedValue.parameter, 4, -1, 1).log(false);
        // the radial symmetry map is only scaled (never offset): its 0 always means no symmetry, the logarithmic range of ConstantValue is kept
        return java.util.stream.Stream.of(
                seedValue,
                bacmman.processing.optimization.OptimizationHint.of(smoothScale.getMin()).range(0.5, 2).influences(intensityThreshold), // the seed threshold applies to the smoothed image; Min ≤ Max: validity of the scales
                bacmman.processing.optimization.OptimizationHint.of(smoothScale.getMax()).range(1, 4).influences(intensityThreshold),
                bacmman.processing.optimization.OptimizationHint.of(radiiCombination).tunable(false), // changes the scale of the radial symmetry threshold completely
                bacmman.processing.optimization.OptimizationHint.of(normMode).tunable(false), // changes the scale of the thresholds completely
                bacmman.processing.optimization.OptimizationHint.of(radii.getMin()).range(1, 2).influences(symmetryThreshold), // the values of the radial symmetry image depend on the radii (SUM; in scale space the values are normalized, but the maximum over the radii depends on the range); Min ≤ Max: validity of the radii
                bacmman.processing.optimization.OptimizationHint.of(radii.getMax()).range(2, 3).influences(symmetryThreshold),
                bacmman.processing.optimization.OptimizationHint.of(backgroundEstimation.getParameter().getActionableParameter()).tunable(false),
                bacmman.processing.optimization.OptimizationHint.of(typicalSigma).range(1, 4),
                bacmman.processing.optimization.OptimizationHint.of(minOverlap).selectedByDefault(false),
                bacmman.processing.optimization.OptimizationHint.of(quality),
                bacmman.processing.optimization.OptimizationHint.of(localMaxMode).selectedByDefault(false),
                // seed thresholds (nested thresholders): selected
                bacmman.processing.optimization.OptimizationHint.ofNested(symmetryThreshold, "Sigma factor"),
                bacmman.processing.optimization.OptimizationHint.ofNested(intensityThreshold, "Sigma factor")
        ).filter(java.util.Objects::nonNull).map(h -> !h.parameter.getName().equals("Sigma factor") ? h : h.range(0.5, 10).log(true)).collect(java.util.stream.Collectors.toList());
    }

    @Override
    public bacmman.plugins.SegmentationObjective getSegmentationObjective() {
        return new bacmman.plugins.plugins.optimization.SpotDetectionObjective();
    }

    @Override
    public bacmman.plugins.TrackingObjective getTrackingObjective() {
        return new bacmman.plugins.plugins.optimization.AOGMObjective().setMatching(bacmman.processing.tracking_evaluation.ObjectMatcher.MODE.CENTER_TO_CENTER, 3, false);
    }

    // default problem types of the parameter optimization: spot detection, then spot tracking
    @Override
    public bacmman.plugins.SegmentationProblem getSegmentationProblem() {
        return new bacmman.plugins.plugins.optimization.SpotDetectionProblem();
    }
}
