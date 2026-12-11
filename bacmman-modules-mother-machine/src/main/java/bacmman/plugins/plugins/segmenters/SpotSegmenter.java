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
package bacmman.plugins.plugins.segmenters;

import bacmman.configuration.parameters.*;
import bacmman.core.Core;
import bacmman.core.ProgressCallback;
import bacmman.core.ProgressContext;
import bacmman.data_structure.*;
import bacmman.image.*;
import bacmman.plugins.*;
import bacmman.plugins.plugins.manual_segmentation.WatershedObjectSplitter;
import bacmman.plugins.plugins.trackers.ObjectOrderTracker;
import bacmman.processing.*;
import bacmman.processing.gaussian_fit.GaussianFit;
import bacmman.processing.neighborhood.ConicalNeighborhood;
import bacmman.processing.neighborhood.CylindricalNeighborhood;
import bacmman.processing.neighborhood.Neighborhood;
import bacmman.processing.watershed.MultiScaleWatershedTransform;
import bacmman.utils.ArrayUtil;
import bacmman.utils.geom.Point;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Fluorescence spot detection, unified from the former SpotSegmenter (Laplacian, watershed propagation) and SpotSegmenterRS (radial symmetry, gaussian fit):
 * a Gaussian map and a second map (Laplacian or radial symmetry), each computed at one or several scales (scale space); seeds are local maxima of one of the two maps; contours by propagation (watershed) or gaussian fit; quality from the values of the maps and / or the fitted intensity.
 * Configurations of SpotSegmenterRS (plugin name redirected, see PluginFactory) and of the former SpotSegmenter are converted by {@link #legacyInit(JSONArray)}
 * <p>
 * Findings (2026-12, curated datasets fluo151127, fluo160428 (curated_bacteria), 63ME121R (curated with SpotSegmenterRS / gaussian fit); tuning with SpotScaleBenchmark, test half of a stable split, SpotDetectionObjective score, lower is better):
 * <ul>
 * <li>Matching criterion: with a center distance of 1 pixel, propagation lost against the gaussian fit only because its centers are slightly off (0.35–0.40 vs 0.25–0.30 pixel); with overlap matching (half of the smaller object) propagation equals or beats the fit, except on 63ME (curated with a fit)</li>
 * <li>Scales: the Laplacian scale drives performance (best 2.5–3); the Gaussian scale matters only when too small (1: clearly worse; 1.5–3: similar). With AMPLITUDE scale normalization, scale ranges never beat the best single scale; with NOISE scale normalization (pooled, see {@link #noiseNormalize}) the range 2–4 is the best setting on 160428 (Laplacian 0.191, RS 0.187 vs 0.199 / 0.206 for the best single scale with AMPLITUDE)</li>
 * <li>Second map: RS does not beat the Laplacian when contours use the same method; with NOISE normalization RS equals the Laplacian on the long datasets and is worse on 63ME</li>
 * <li>Seeds: cone scale-space local maxima are at least as good as fixed-radius local maxima (fixed radius removed)</li>
 * </ul>
 * @author Jean Ollion
 */
public class SpotSegmenter implements Segmenter, TrackConfigurable<SpotSegmenter>, ManualSegmenter, ObjectSplitter, TestableProcessingPlugin, Hint, HintSimple, MultiThreaded, PluginWithLegacyInitialization, bacmman.plugins.OptimizationObjectiveProvider, bacmman.plugins.Optimizable, bacmman.plugins.OptimizationProblemProvider {
    public final static Logger logger = LoggerFactory.getLogger(SpotSegmenter.class);
    public static boolean debug = false;

    // enums of the former SpotSegmenter: used by SpotQuality (quality computed by trackers / post-filters) and for the conversion of saved configurations
    public enum NORMALIZATION_MODE {NO_NORM, PER_CELL_CENTER_SCALE, PER_CELL_CENTER, PER_FRAME_CENTER}
    public enum QUALITY_FORMULA {GL, G, L}
    public static final String QUALITY_FORMULA_HINT = "GL : sqrt(Gaussian x Laplacian). G: Gaussian. L: Laplacian. <br /> Gaussian (resp. Laplacian) correspond to the value of the Gaussian (resp Laplacian) transform at the center of the spot";

    public enum SECOND_MAP {LAPLACIAN, RADIAL_SYMMETRY}
    public enum RADII_COMBINATION {SCALE_SPACE, SUM}
    public enum NORMALIZATION {NONE, CENTER, CENTER_SCALE, CENTER_SCALE_WINDOW}
    public enum SEED_MAP {SECOND_MAP, GAUSSIAN}
    public enum CONTOUR {PROPAGATION, GAUSSIAN_FIT}
    /** G: Gaussian, M: second map (Laplacian or radial symmetry), I: fitted intensity (gaussian fit only); sq: square root */
    public enum QUALITY {G, M, I, sqGM, sqIM, GM, IM}
    public enum SCALE_NORMALIZATION {AMPLITUDE, NOISE}
    public enum PROPAGATION_LIMIT {THRESHOLD, PEAK_FRACTION}
    /** PEAK_FRACTION propagation: safeguard on the size of the spots: radius at most this factor x the scale of the seed */
    public static final double MAX_RADIUS_SCALE_FACTOR = 2.5;

    // second map
    ArrayNumberRangeParameter scale = new ArrayNumberRangeParameter("Scale", 1, 2, 2, 0.5, 0.5, 10).setHint("Sizes of the spots to detect (in pixels), from <em>Min</em> to <em>Max</em> by <em>Step</em>: set them around the radius of the smallest and largest spots. With several sizes, each spot is detected at the size that fits it best, and two spots of different sizes can be told apart. More sizes take more time.<br />Configuration hint: determines the <em>Laplacian</em> image displayed in test mode<br /><br />Technical: scales σ of the Laplacian transform. Each Laplacian is scale-normalized (multiplied by σ² along each axis), so that a gaussian spot of amplitude A gives the same maximal value (≈ 1.25 A in 2D) at the scale that matches its size (σ = spot σ in 2D, 0.82 x spot σ in 3D), whatever its size. A spot larger (smaller) than the largest (smallest) scale is detected at that scale. Configurations saved with an explicit list of scales are converted to the range that contains them");
    NumberParameter laplacianThld = new NumberParameter<>("Seed Laplacian Threshold", 2, 2.15).setEmphasized(true).setHint("Minimal Laplacian value of a seed (center of a spot). The Laplacian measures how much the spot is brighter than its close surroundings (contrast). Higher values: fewer false spots, but more missed faint spots.<br />Configuration hint: refer to the <em>Laplacian</em> image displayed in test mode<br />Change on 2026-11-17: the Laplacian is computed with exact Gaussian derivatives; values are higher than before (up to ~25% for small spots at small scales), thresholds tuned before may need to be increased");
    ArrayNumberRangeParameter radii = new ArrayNumberRangeParameter("Radial Symmetry Radii", 1, 1, 2, 0.5, 0.5, null).setHint("Radii used in the radial symmetry transformation (in pixels): from <em>Min</em> (about the radius of the smallest spots to detect) to <em>Max</em> (largest spots) by <em>Step</em>. With <em>Radii Combination</em> = SCALE_SPACE, each spot is detected at the radius that fits it best (about 1.15 x the radius of the spot), and spots of different sizes are told apart.<br />Low values tend to add noise and detect small objects, high values tend to remove details and detect large objects.<br /><br />Technical: see <em>Radii Combination</em>. Configurations saved with an explicit list of radii are converted to the range that contains them");
    EnumChoiceParameter<RADII_COMBINATION> radiiCombination = new EnumChoiceParameter<>("Radii Combination", RADII_COMBINATION.values(), RADII_COMBINATION.SCALE_SPACE)
            .setHint("How the radial symmetry images computed at the different radii are combined.<ul><li>SCALE_SPACE: each spot is detected at the radius that fits its size best, and its value is about its amplitude (intensity at its center above the background, in normalized intensity units) whatever its size. Spots of different sizes can be told apart.</li><li>SUM: the images are added (configurations of SpotSegmenterRS saved before 2026-12-09); the value depends on the radii and on the size of the spot</li></ul>Changing this option changes the suitable <em>Radial Symmetry Threshold</em> completely.<br /><br />Technical: SCALE_SPACE: the transform at radius r uses gradients at scale 0.5·r and votes smoothed at 0.5·r (at least 1 pixel), split between neighboring pixels, and is divided by its largest value on gaussian spots of amplitude 1 (computed numerically with the same settings). Radii below 1.5 hardly distinguish spots smaller than ~1.5 pixel, and the value of a spot varies by up to ~1.4 x with its position within the pixel. SUM: transform of Loy & Zelinsky (2003) summed over the radii with gradients at scale 1.5");
    NumberParameter rsThld = new NumberParameter<>("Radial Symmetry Threshold", 3, 1).setEmphasized(true).setHint("Minimal radial symmetry value of a seed (center of a spot). Radial symmetry measures how much the intensity around a point is round and decreasing from the center. Higher values: fewer false spots, but more missed faint spots.<br />With <em>Radii Combination</em> = SCALE_SPACE, the value of a spot is about its amplitude in normalized intensity units (e.g. 1: center at least 1 background standard deviation above the background).<br />Configuration hint: refer to the <em>Radial Symmetry</em> image displayed in test mode<br /><br />Technical: radial symmetry transform: Loy & Zelinsky, IEEE, 2003, see <em>Radii Combination</em>; the threshold applies to the maximum over the radii");
    EnumChoiceParameter<SECOND_MAP> secondMap = new EnumChoiceParameter<>("Second Map", SECOND_MAP.values(), SECOND_MAP.LAPLACIAN).setHint("Second image used with the Gaussian (smoothed intensity) to detect spots.<ul><li>LAPLACIAN: contrast of the spot compared to its close surroundings (laplacian of gaussian)</li><li>RADIAL_SYMMETRY: roundness of the intensity around a point (radial symmetry transform)</li></ul>");
    ConditionalParameter<SECOND_MAP> secondMapCond = new ConditionalParameter<>(secondMap).setEmphasized(true).setActionParameters(SECOND_MAP.LAPLACIAN, scale, laplacianThld).setActionParameters(SECOND_MAP.RADIAL_SYMMETRY, radii, radiiCombination, rsThld);
    BooleanParameter planeByPlane = new BooleanParameter("Second Map Plane By Plane", true).setHint("For 3D images: computes the second map (Laplacian or radial symmetry) in each z-plane independently. Relevant when there are few z-planes or when the resolution in z is low");
    // gaussian
    ArrayNumberRangeParameter gaussScale = new ArrayNumberRangeParameter("Smooth Scale", 1, 1, 1, 0.5, 0, 10).setHint("Amount of smoothing of the intensity (in pixels), from <em>Min</em> to <em>Max</em> by <em>Step</em>. Smoothing removes noise but blurs small spots: use about the radius of the spots. With several values, each spot uses the smoothing that fits its size.<br />Configuration hint: determines the <em>Gaussian</em> image displayed in test mode<br /><br />Technical: scales σ of the gaussian transform (no smoothing below 0.5). Each gaussian is normalized by the noise level remaining after smoothing (multiplied by σ<sup>D/2</sup>, D = 2 or 3 the number of smoothed dimensions), so that values at different scales are comparable: a gaussian spot gets its largest value at σ = spot σ. Configurations saved with an explicit list of scales or a single value are converted.<br />Change on 2026-12-09: the factor was max(1, σ) whatever the dimension; values (and the suitable <em>Seed Threshold</em>) change for scales lower than 1 (e.g. x 0.5 at σ = 0.5; x 0.28 without smoothing) and in 3D for scales other than 1 (x √σ)");
    NumberParameter gaussianThld = new NumberParameter<>("Seed Threshold", 2, 1.2).setEmphasized(true).setHint("Minimal smoothed intensity of a seed (center of a spot), after normalization (see <em>Intensity normalization</em>). Higher values: fewer false spots, but more missed faint spots.<br />Configuration hint: refer to the <em>Gaussian</em> image displayed in test mode");
    FloatParameter scaleZRatio = new FloatParameter("Scale Z ratio", 0).setHint("For 3D images: takes into account the anisotropy for all transforms (and the gaussian fit): scaleZ = scaleXY x ratio. <br/>Set 0 to use the image calibration, otherwise set a value lower than 1 when the Z resolution is lower than the XY resolution");
    // normalization
    BackgroundEstimation backgroundEstimation = new BackgroundEstimation();
    BoundedNumberParameter slidingWindow = new BoundedNumberParameter("Sliding Window", 0, 2, 0, null).setHint("Number of previous and next cells along the lineage of the cell whose background noise is pooled with that of the cell (e.g. 2: the 2 previous cells, and the cells of the 2 next frames: after a division, the daughters and their next cells). 0: whole lineage (all ancestors and descendants): not recommended when the noise changes over time (e.g. bleaching in long movies).<br />Requires the cells to be tracked before the spots are segmented; untracked cells are normalized individually.<br /><br />Technical: the SD is the median of the background SD of the cells in the window; the background level (MEAN) is always estimated in the cell only");
    EnumChoiceParameter<NORMALIZATION> normMode = new EnumChoiceParameter<>("Intensity normalization", NORMALIZATION.values(), NORMALIZATION.CENTER).setHint("Normalization of the intensity before detection: the thresholds are expressed in the normalized units.<ul><li>NONE: raw intensity</li><li>CENTER: the background level of the cell is subtracted (I - MEAN)</li><li>CENTER_SCALE: the background level is subtracted and the intensity is divided by the background noise of the cell ((I - MEAN) / SD): thresholds are in units of background noise, robust to changes of exposure</li><li>CENTER_SCALE_WINDOW: as CENTER_SCALE, but the noise (SD) is the median over a sliding window of cells along the lineage (see <em>Sliding Window</em>): more stable when cells are small or have few background pixels; the background level is still that of the cell</li></ul>MEAN and SD are estimated within each cell (see <em>Background Estimation</em>).<br />Configurations of SpotSegmenterRS with GLOBAL normalization (median SD over all the cells of the parent track) are converted to CENTER_SCALE_WINDOW over the whole lineage");
    ConditionalParameter<NORMALIZATION> normCond = new ConditionalParameter<>(normMode).setActionParameters(NORMALIZATION.CENTER, backgroundEstimation.getParameter()).setActionParameters(NORMALIZATION.CENTER_SCALE, backgroundEstimation.getParameter()).setActionParameters(NORMALIZATION.CENTER_SCALE_WINDOW, backgroundEstimation.getParameter(), slidingWindow);
    // seeds
    EnumChoiceParameter<SEED_MAP> seedMap = new EnumChoiceParameter<>("Seed Map", SEED_MAP.values(), SEED_MAP.SECOND_MAP).setHint("Image whose local maxima are the seeds (centers) of the spots. With PROPAGATION contours, the spots grow on this image");
    // contours
    NumberParameter propagationThld = new NumberParameter<>("Propagation Threshold", 2, 1.63).setEmphasized(true).setHint("The spot grows from its seed while the value of the <em>Seed Map</em> is above this threshold: lower values give larger spots.<br />Configuration hint: refer to the image of the seed map displayed in test mode");
    NumberParameter propagationFraction = new BoundedNumberParameter("Propagation Fraction", 2, 0.5, 0.05, 0.95).setEmphasized(true).setHint("The spot grows from its seed while the value of the <em>Seed Map</em> is above this fraction of the value at the seed (e.g. 0.5: half maximum): contours do not depend on the brightness of the spot. Lower values give larger spots.<br /><br />Technical: the seed map at the scale of the seed; values must also be above the background level (0); the radius of a spot is at most " + MAX_RADIUS_SCALE_FACTOR + " x the scale of its seed. For a gaussian spot of σ<sub>s</sub> and a Laplacian at scale σ (2D), the contour at 0.5 is at radius ≈ 0.79·√(σ<sub>s</sub>² + σ²) (zero crossing at 1.41·√(σ<sub>s</sub>² + σ²)); for the Gaussian map: ≈ 1.18·√(σ<sub>s</sub>² + σ²)");
    EnumChoiceParameter<PROPAGATION_LIMIT> propagationLimit = new EnumChoiceParameter<>("Propagation Limit", PROPAGATION_LIMIT.values(), PROPAGATION_LIMIT.THRESHOLD).setHint("Where the growth of a spot stops.<ul><li>THRESHOLD: where the seed map goes below a fixed <em>Propagation Threshold</em> (bright spots get larger)</li><li>PEAK_FRACTION: where the seed map goes below a fraction of its value at the seed (<em>Propagation Fraction</em>): the contour depends on the size of the spot, not on its brightness. Requires a seed map whose background level is 0: invalid when the <em>Seed Map</em> is the Gaussian with <em>Intensity normalization</em> = NONE</li></ul>");
    ConditionalParameter<PROPAGATION_LIMIT> propagationLimitCond = new ConditionalParameter<>(propagationLimit).setActionParameters(PROPAGATION_LIMIT.THRESHOLD, propagationThld).setActionParameters(PROPAGATION_LIMIT.PEAK_FRACTION, propagationFraction).setLegacyInitializationValue(PROPAGATION_LIMIT.THRESHOLD);
    NumberParameter minSpotSize = new BoundedNumberParameter("Min. Spot Size", 0, 5, 1, null).setHint("Spots smaller than this size (in voxels) are removed");
    NumberParameter typicalSigma = new BoundedNumberParameter("Typical sigma", 1, 2, 1, null).setHint("Typical sigma of spot when fitted by a gaussian. Gaussian fit will be performed on an area of span 2 * σ +1 around the center. When two (or more) spot have spans that overlap, they are fitted together");
    NumberParameter maxSigma = new BoundedNumberParameter("Sigma Filter", 2, 4, 1, null);
    IntervalParameter sigmaRange = new IntervalParameter("Sigma Filter", 3, 0, null, 1, 5)
            .setLegacyParameter((p, i)->i.setValue(((NumberParameter)p[0]).getDoubleValue(), 1), maxSigma)
            .setHint("Spot with a sigma value (from the gaussian fit) outside this range will be erased.");
    NumberParameter minOverlap = new BoundedNumberParameter("Min Overlap %", 1, 20, 0, 100).setHint("When the center of a spot (after gaussian fit) is located outside the parent object class (e.g. bacteria), the spot is erased if the overlap percentage with the bacteria is inferior to this value. (0%: spots are never erased)");
    EnumChoiceParameter<CONTOUR> contour = new EnumChoiceParameter<>("Contour", CONTOUR.values(), CONTOUR.PROPAGATION).setHint("How the contour of each spot is defined.<ul><li>PROPAGATION: the spot grows from its seed on the seed map while the value is above <em>Propagation Threshold</em> (seeded watershed)</li><li>GAUSSIAN_FIT: a gaussian is fitted to the intensity around each seed (close spots are fitted together): gives the center, radius and intensity of each spot</li></ul>");
    ConditionalParameter<CONTOUR> contourCond = new ConditionalParameter<>(contour).setEmphasized(true).setActionParameters(CONTOUR.PROPAGATION, propagationLimitCond, minSpotSize).setActionParameters(CONTOUR.GAUSSIAN_FIT, typicalSigma, sigmaRange, minOverlap);
    // quality
    EnumChoiceParameter<QUALITY> quality = new EnumChoiceParameter<>("Quality Formula", QUALITY.values(), QUALITY.G).setHint("How the quality of a spot is computed (used e.g. by trackers to separate reliable from faint spots). G: Gaussian (brightness) at the center, M: second map (Laplacian: contrast, or radial symmetry) at the center, I: intensity of the fitted gaussian (GAUSSIAN_FIT contours only); sq: square root of the product (e.g. sqGM = √(G x M))");
    EnumChoiceParameter<SCALE_NORMALIZATION> scaleNorm = new EnumChoiceParameter<>("Scale Normalization", SCALE_NORMALIZATION.values(), SCALE_NORMALIZATION.AMPLITUDE).setHint("How the maps computed at different scales are made comparable.<ul><li>AMPLITUDE: a spot gets about the same value at the scale that matches its size, whatever its size (thresholds in normalized intensity units). Small scales are noisier, so the same threshold lets more noise through at small scales</li><li>NOISE: each map, at each scale, is divided by its background noise in the cell (and its background level is subtracted): values and thresholds are signal-to-noise ratios, comparable across scales and maps; in scale space, each spot is detected at the scale where it stands out best from the noise. Only when the intensity is divided by its noise (<em>Intensity normalization</em> = CENTER_SCALE or CENTER_SCALE_WINDOW); otherwise (NONE, CENTER) only the differences of noise between scales are corrected: values keep the units of the smallest scale, so that thresholds keep the units of the intensity normalization</li></ul>Technical: NOISE with CENTER_SCALE / CENTER_SCALE_WINDOW: each map is expressed in units of the background noise of the intensity of the cell (u); the radial symmetry is transformed by a cube root (its background distribution is very right-skewed, the cube root makes it close to a gaussian). Then map → (u - MEAN) / SD: MEAN is the background level of the map in the cell (ModeFit: the spots, in the upper tail, do not influence it); SD is the noise of the map at that scale, median over the cells of the parent track (a cell has too few independent values to estimate the noise of large-scale maps; the ratio between the noise of a map and the noise of the intensity depends on the scale and on the texture of the noise, not on the cell). For the radial symmetry, SD of the upper side of the background peak. With NONE / CENTER: map → (map - MEAN) x SD<sub>0</sub> / SD + MEAN<sub>0</sub>, where SD (MEAN) is the noise (background level) of the map at the scale and SD<sub>0</sub> (MEAN<sub>0</sub>) at the smallest scale; no cube root");
    Parameter[] parameters = new Parameter[]{secondMapCond, planeByPlane, gaussScale, gaussianThld, scaleZRatio, normCond, seedMap, contourCond, quality, scaleNorm};

    protected static String toolTipAlgo = "<br /><br /><em>Algorithmic Details</em>:<ul>"
            + "<li>Two maps are computed on the normalized intensity (see <em>Intensity normalization</em>): the Gaussian (smoothed intensity) and the <em>Second Map</em> (Laplacian or radial symmetry), at each of their scales. Maps are normalized so that values at different scales are comparable: Laplacian x σ², Gaussian x σ<sup>D/2</sup> (same noise level at all scales), radial symmetry: numerically, so that a spot reads about its amplitude</li>"
            + "<li>Seeds are local maxima of the <em>Seed Map</em> in space and scale (a seed at a given scale is larger than the values of each scale within a radius equal to that scale, and in the previous / next z-planes), within the mask of the segmentation parent, whose value is over the threshold of the seed map and whose value of the other map (maximum over its scales) is over its threshold</li>"
            + "<li>Contours: seeded watershed on the seed map at the scale of each seed, until the <em>Propagation Threshold</em>; or gaussian fit on the pre-filtered intensity</li>"
            + "<li>Quality: see <em>Quality Formula</em> (used e.g. by <em>NestedSpotTracker</em>)</li></ul>";
    protected static String toolTipDispImage = "<br /><br />Images displayed in test mode:" +
            "<ul><li><em>Gaussian</em>: Gaussian transform of the normalized intensity (maximum over the scales, and each scale in <em>Gaussian: Scale-space</em>).<br />It can be used to tune the <em>Seed Threshold</em> parameter, which should be lower than the value at the center of the spots and larger than the background intracellular fluorescence</li>" +
            "<li><em>Laplacian</em> / <em>Radial Symmetry</em>: second map (maximum over the scales, and each scale).<br />It can be used to tune the threshold of the second map, and the <em>Propagation Threshold</em> when it is the seed map</li>";
    protected static String toolTipDispImageAdvanced = "<li><em>Seeds</em> and <em>Seed Scale</em>: selected seeds and their scale</li></ul>";
    protected static String toolTipSimple ="<b>Fluorescence Spot Detection</b>.<br />" +
            "Segments spot-like objects in fluorescence images using a criterion on the Gaussian (smoothed intensity) and a second map: the Laplacian (contrast) or the radial symmetry (roundness). <br />If spot detection is not satisfying try changing the <em>Seed Threshold</em> and / or the threshold of the second map. With PROPAGATION contours, if spots are too big or too small, try changing the <em>Propagation Threshold</em>. Note that those values depend on normalization mode. <br/>Set the scales accordingly to spot sizes and image noise.";

    @Override
    public String getHintText() {
        return toolTipSimple+toolTipAlgo+toolTipDispImage+toolTipDispImageAdvanced;
    }

    @Override
    public String getSimpleHintText() {
        return toolTipSimple + toolTipDispImage+ "</ul>";
    }

    public SpotSegmenter() {
        quality.addValidationFunction(q -> !(CONTOUR.PROPAGATION.equals(contour.getSelectedEnum()) && usesFittedIntensity(q.getSelectedEnum()))); // fitted intensity: gaussian fit only
        propagationLimit.addValidationFunction(p -> !PROPAGATION_LIMIT.PEAK_FRACTION.equals(p.getSelectedEnum()) || seedMapCentered()); // PEAK_FRACTION: the floor of the propagation (0) is the background level of the seed map
    }

    public SpotSegmenter(double thresholdSeeds, double thresholdPropagation, double thresholdIntensity) {
        this();
        this.gaussianThld.setValue(thresholdIntensity);
        this.laplacianThld.setValue(thresholdSeeds);
        this.propagationThld.setValue(thresholdPropagation);
    }

    /**
     * @return whether the background level of the seed map is 0: the Laplacian (zero mean whatever the intensity) and the radial symmetry (≥ 0, background close to 0) are; the Gaussian is centered only when the intensity is centered (normalization other than NONE; with NOISE scale normalization and NONE, the background level of the smallest scale is kept)
     */
    boolean seedMapCentered() {
        if (!SEED_MAP.GAUSSIAN.equals(seedMap.getSelectedEnum())) return true;
        return !NORMALIZATION.NONE.equals(normMode.getSelectedEnum());
    }

    static boolean usesFittedIntensity(QUALITY q) {
        return QUALITY.I.equals(q) || QUALITY.sqIM.equals(q) || QUALITY.IM.equals(q);
    }

    // accessors
    public SpotSegmenter setThresholdSeeds(double threshold) {
        this.laplacianThld.setValue(threshold);
        return this;
    }
    public SpotSegmenter setThresholdPropagation(double threshold) {
        this.propagationLimit.setSelectedEnum(PROPAGATION_LIMIT.THRESHOLD);
        this.propagationThld.setValue(threshold);
        return this;
    }
    public SpotSegmenter setGaussianThld(double threshold) {
        this.gaussianThld.setValue(threshold);
        return this;
    }
    public SpotSegmenter setRadialSymmetryThld(double threshold) {
        this.rsThld.setValue(threshold);
        return this;
    }
    public SpotSegmenter setSecondMap(SECOND_MAP map) {
        secondMap.setSelectedEnum(map);
        return this;
    }
    public SpotSegmenter setContour(CONTOUR c) {
        contour.setSelectedEnum(c);
        return this;
    }
    public SpotSegmenter setSeedMap(SEED_MAP m) {
        seedMap.setSelectedEnum(m);
        return this;
    }
    public SpotSegmenter setNormalization(NORMALIZATION n) {
        normMode.setSelectedEnum(n);
        return this;
    }
    /** CENTER_SCALE_WINDOW: number of previous and next cells of the lineage (0: whole lineage) */
    public SpotSegmenter setSlidingWindow(int n) {
        slidingWindow.setValue(n);
        return this;
    }
    public SpotSegmenter setQuality(QUALITY q) {
        quality.setSelectedEnum(q);
        return this;
    }
    /** sets the range of the scales of the second map (Laplacian scales or radial symmetry radii) that contains {@param scale} */
    public SpotSegmenter setScale(double... scale) {
        (isRadialSymmetry() ? radii : this.scale).setFromValues(scale);
        return this;
    }
    /** sets the range of gaussian scales that contains {@param scale} */
    public SpotSegmenter setGaussianScale(double... scale) {
        this.gaussScale.setFromValues(scale);
        return this;
    }
    public SECOND_MAP getSecondMap() {return secondMap.getSelectedEnum();}
    public CONTOUR getContour() {return contour.getSelectedEnum();}
    public SEED_MAP getSeedMap() {return seedMap.getSelectedEnum();}
    public NORMALIZATION getNormalization() {return normMode.getSelectedEnum();}
    public QUALITY getQuality() {return quality.getSelectedEnum();}
    public RADII_COMBINATION getRadiiCombination() {return radiiCombination.getSelectedEnum();}
    public boolean isRadialSymmetry() {return SECOND_MAP.RADIAL_SYMMETRY.equals(secondMap.getSelectedEnum());}
    /** @return false only for a radial symmetry transform summed over the radii (legacy): a single second map */
    public boolean isScaleSpace() {return !isRadialSymmetry() || RADII_COMBINATION.SCALE_SPACE.equals(radiiCombination.getSelectedEnum());}
    /** @return scales of the second map: Laplacian scales or radial symmetry radii */
    public double[] getScale() {
        return isRadialSymmetry() ? radii.getArrayDouble() : scale.getArrayDouble();
    }
    /** @return radial symmetry radii */
    public double[] getRadii() {
        return radii.getArrayDouble();
    }
    /** @return scales of the maps of the second map: as {@link #getScale()}, except for the SUM of radii: a single map (smallest radius) */
    double[] getSecondMapScales() {
        double[] s = getScale();
        return isScaleSpace() ? s : new double[]{s[0]};
    }
    /** @return gaussian scales */
    public double[] getGaussianScale() {
        return gaussScale.getArrayDouble();
    }
    double getSecondThld() {
        return isRadialSymmetry() ? rsThld.getDoubleValue() : laplacianThld.getDoubleValue();
    }
    /** @return anisotropy: scale in Z = scale in XY x ratio */
    public double getZRatio(ImageProperties image) {
        double r = scaleZRatio.getDoubleValue();
        return r == 0 ? (image.getScaleZ() > 0 ? image.getScaleXY() / image.getScaleZ() : 1) : r;
    }

    @Override
    public Parameter[] getParameters() {
        return parameters;
    }

    // testable
    Map<SegmentedObject, TestDataStore> stores;
    @Override public void setTestDataStore(Map<SegmentedObject, TestDataStore> stores) {
        this.stores=  stores;
    }

    boolean parallel = false;
    @Override
    public void setMultiThread(boolean parallel) {
        this.parallel = parallel;
    }

    // processing
    private static class ProcessingVariables {
        Image input;
        Image[] gauss, second; // one map per scale (second: single map for a sum of radii)
        boolean gaussScaled, secondScaled;
        double[] ms;
        double[] gaussianScale;
        double windowSD = Double.NaN;
        BoundingBox work; // bounds of the maps used for detection: bounds of the input, extended by 1 pixel in XY when the maps are computed on a larger parent (see runSegmenter)

        void initPV(Image input, ImageMask mask, double[] gaussianScale, NORMALIZATION norm, BackgroundEstimation backgroundEstimation) {
            this.input = input;
            this.gaussianScale = gaussianScale;
            if (ms == null) {
                if (NORMALIZATION.NONE.equals(norm)) ms = new double[]{0, 1};
                else ms = backgroundEstimation.getMeanAndSigma(input, mask);
                if (NORMALIZATION.CENTER.equals(norm)) ms[1] = 1;
                if (NORMALIZATION.CENTER_SCALE_WINDOW.equals(norm) && !Double.isNaN(windowSD)) ms[1] = windowSD;
            }
        }

        BoundingBox work() {
            return work == null ? input.getBoundingBox() : work;
        }

        Image[] getGaussianMaps() {
            if (gauss == null) throw new RuntimeException("Gaussian map not initialized");
            if (!gaussScaled) {
                for (int i = 0; i<gauss.length; ++i) {
                    if (!gauss[i].getBoundingBox().sameBounds(work())) gauss[i] = gauss[i].cropWithOffset(work()); // map was computed on parent that differs from segmentation parent
                    ImageOperations.affineOperation2WithOffset(gauss[i], gauss[i], gaussianNormalizationFactor(gaussianScale[i], ms, gauss[i]), -ms[0]);
                }
                gaussScaled = true;
            }
            return gauss;
        }

        Image[] getSecondMaps() {
            if (second == null) throw new RuntimeException("Second map not initialized");
            if (!secondScaled) {
                for (int i = 0; i<second.length; ++i) {
                    if (!second[i].getBoundingBox().sameBounds(work())) second[i] = second[i].cropWithOffset(work());
                    ImageOperations.affineOperation2WithOffset(second[i], second[i], 1/ms[1], 0); // no offset: scale-normalized when computed
                }
                secondScaled = true;
            }
            return second;
        }
    }
    ProcessingVariables pv = new ProcessingVariables();
    Map<SegmentedObject, Double> windowSD;
    Map<String, double[]> pooledNoise;
    boolean predictNoise = true, empiricalNoiseCorrelation = true;

    /**
     * Predicted noise (see {@link #predictedNoise}): simulation with the measured correlation of the noise (default) or with the fitted 2-parameter {@link CorrelatedNoiseModel}
     */
    public SpotSegmenter setEmpiricalNoiseCorrelation(boolean empirical) {
        this.empiricalNoiseCorrelation = empirical;
        return this;
    }

    /**
     * NOISE scale normalization: noise of the maps at each scale predicted from a model of the correlation of the noise (default, see {@link #predictedNoise}) or measured on the maps and pooled over the cells (see {@link #pooledNoise})
     */
    public SpotSegmenter setPredictNoise(boolean predict) {
        this.predictNoise = predict;
        return this;
    }

    @Override
    public RegionPopulation runSegmenter(Image input, int objectClassIdx, SegmentedObject parent) {
        ImageMask parentMask = parent.getMask().sizeZ()!=input.sizeZ() ? new ImageMask2D(parent.getMask()) : parent.getMask();
        if (windowSD != null && windowSD.containsKey(parent)) pv.windowSD = windowSD.get(parent);
        pv.initPV(input, parentMask, getGaussianScale(), normMode.getSelectedEnum(), backgroundEstimation);
        if (pv.gauss==null || pv.second==null) throw new RuntimeException("SpotSegmenter not parametrized");
        // maps computed on a larger parent (e.g. cells within a microchannel): detection on the bounds of the cell extended by 1 pixel, so that seeds just outside the cell are kept
        SegmentedObject mapParent = getParent(parent, objectClassIdx);
        BoundingBox inputBounds = input.getBoundingBox();
        boolean border = mapParent != parent && !pv.gauss[0].getBoundingBox().sameBounds(inputBounds);
        if (border) {
            BoundingBox mb = pv.gauss[0].getBoundingBox();
            pv.work = new SimpleBoundingBox(Math.max(mb.xMin(), inputBounds.xMin()-1), Math.min(mb.xMax(), inputBounds.xMax()+1), Math.max(mb.yMin(), inputBounds.yMin()-1), Math.min(mb.yMax(), inputBounds.yMax()+1), inputBounds.zMin(), inputBounds.zMax());
        }
        Image[] G = pv.getGaussianMaps(), M = pv.getSecondMaps();
        if (SCALE_NORMALIZATION.NOISE.equals(scaleNorm.getSelectedEnum())) {
            noiseNormalize(G, true, parentMask, inputBounds);
            noiseNormalize(M, false, parentMask, inputBounds);
        }
        bacmman.processing.optimization.EvaluationMonitor.check(parent); // parameter optimization: stops when cancelled (maps are the longest step)
        boolean gaussSeed = SEED_MAP.GAUSSIAN.equals(seedMap.getSelectedEnum());
        Image[] primary = gaussSeed ? G : M, secondary = gaussSeed ? M : G;
        double[] primaryScales = gaussSeed ? getGaussianScale() : getSecondMapScales();
        double primaryThld = gaussSeed ? gaussianThld.getDoubleValue() : getSecondThld(), secondaryThld = gaussSeed ? getSecondThld() : gaussianThld.getDoubleValue();
        ImageByte[] cellAndSeedMasks = border ? cellAndSeedMasks(parent, mapParent, primary[0]) : null;
        ImageByte[] seedsPerScale = detectSeeds(primary, secondary, primaryScales, primaryThld, secondaryThld, border ? cellAndSeedMasks[1] : parent.getMask());
        RegionPopulation pop;
        if (CONTOUR.PROPAGATION.equals(contour.getSelectedEnum())) {
            ImageMask wsMask = parentMask;
            if (border) { // spots grow within the cell, from seeds within the cell or just outside
                ImageByte m = cellAndSeedMasks[0];
                for (ImageByte sd : seedsPerScale) BoundingBox.loop(new SimpleBoundingBox(m).resetOffset(), (x, y, z) -> m.setPixel(x, y, z, 1), sd::insideMask);
                wsMask = m;
            }
            pop = propagate(primary, secondary, seedsPerScale, wsMask, primary[0], gaussSeed);
            if (border) pop = toInputLandmark(pop.getRegions(), primary[0], input);
        } else pop = gaussianFit(input, objectClassIdx, parent, parentMask, maxOverScales(G), maxOverScales(M), seedsPerScale);
        if (stores != null) storeImages(parent, G, M, primary, seedsPerScale, primaryScales);
        return pop;
    }

    /**
     * Noise normalization of maps (in place), for each scale: map → (T(u) - MEAN) / SD, where u is the map in units of the background noise of the intensity of the cell, T the cube root for radial symmetry (its background distribution is very right-skewed; the cube root makes it close to a gaussian) and the identity otherwise.
     * MEAN: background level of T(u) in the cell (ModeFit). SD: noise of T(u) predicted from the correlation of the noise of the intensity (see {@link #predictedNoise}) or measured and pooled over the cells of the parent track (see {@link #pooledNoise}): a single cell has too few independent values at large scales; SD of the cell if not available; for radial symmetry, SD of the upper side of the background peak.
     * @param gaussian true for the Gaussian maps (normalized by {@link #gaussianNormalizationFactor}), false for the second maps
     */
    // Findings (2026-12, SpotNoiseDiagnostic, 500 cells per dataset; 99% quantile of the background pixels (farther than 4 pixels from curated spots) - mode, divided by the estimated SD: 2.33 for a gaussian background):
    // - Laplacian: gaussian background (skewness ≈ 0), ModeFit SD calibrated at all scales (ratio tail / SD 0.95–1.05)
    // - Gaussian: mildly right-skewed at large scales (cell background structure): ratio 1.1 → 2.0 from scale 1 to 4
    // - RS: skewness ≈ 2; ModeFit SD underestimates the upper tail 10–18 x (scales ≥ 2), the SD of the lower side 25–50 x (the lower side is compressed: a symmetric SD from the lower side is wrong), the SD of the upper side 4–5 x. Cube root then SD of the upper side: 1.1–1.4 x, nearly constant over scales (skewness ≈ 0.5)
    // - Per cell, the SD of large-scale maps is estimated from few independent values (e.g. < 10 for a 900-pixel cell at scale 3); the ratio map noise / intensity noise depends on the map, the scale and the noise texture (e.g. Laplacian at 2: 1.09 on 151127, 0.65 on 63ME), not on the cell: pooling over the cells of the track predicts the tail of each cell better (RS: spread of log(tail / SD) over cells 0.18–0.30 pooled vs 0.35–0.50 per cell)
    // - Tuned with overlap matching: per-cell NOISE (ModeFit per cell, no transform) was worse than AMPLITUDE everywhere (e.g. 63ME RS 0.257 vs 0.192). Pooled NOISE (this method) vs AMPLITUDE: 151127 Laplacian 0.099 vs 0.109, RS 0.102 vs 0.112; 160428 Laplacian 0.190 vs 0.199, RS 0.187 vs 0.206; 63ME Laplacian 0.206 vs 0.204, RS 0.217 vs 0.192
    // - Transfer of thresholds (pooled NOISE, propagation): tuned Gaussian seed threshold ≈ 4 SD on the 3 datasets (3.8–4.6, Laplacian and RS; except 63ME at scales 2.5–3 where the second map took over); tuned second-map threshold differs between datasets (Laplacian 1.0–2.6 / 2.2–3.3 / 4.0–4.6 on 151127 / 160428 / 63ME): the two thresholds are combined (AND), so the dataset decides which one is active. Untuned initial values (G 4) were within 0.01–0.03 of the tuned scores, vs up to 0.23 with AMPLITUDE at small scales
    // - Scales: the theoretical scale factors cancel (each scale is divided by its measured noise): values are signal-to-noise ratios at every scale, not amplitudes
    // - Predicted noise (SpotNoiseDiagnostic, autocorrelation ρ of the background intensity pooled over 500 cells): the noise is far from white on 151127 / 160428 (model w·white + (1-w)·white smoothed at τ: w = 0, 0.05, τ = 0.62, 0.66; 63ME: w = 0.8, τ = 0.72), so the white-noise prediction (theoretical scale factors) is wrong by up to 2 x (Laplacian at 1.5–2).
    //   Ratio SD(map) / SD(intensity), compared to the background tail (q99 - mode) / 2.33: Laplacian: measured (pooled ModeFit), Σ ρ·A_K and simulation all within 0.95–1.25 of the tail at all scales; Gaussian: pooled ModeFit SD underestimates the tail at large scales (tail / SD 1.4–1.85 at scale 4: the per-cell fit only sees the core of the peak), predictions within 0.81–1.10 (simulation) / 0.65–1.10 (Σ ρ·A_K, sensitive to long-range background structure on 63ME);
    //   radial symmetry (simulation only, non linear): upper-side SD predicted within 0–20% of the measured one. The prediction needs only (w, τ), estimated from the correlation at small offsets (many pixel pairs per cell): a lead to replace the pooled measurement (cells, sliding windows)
    // - Predicted noise (predictedNoise, default) vs measured pooled noise (pooledNoise), tuned test scores, LAP-PROP / RS-PROP, scales 2 / 2.5 / 3 / 1.5-4 / 2-4: the model estimated without curated spots (values within 3 SD) matches the one estimated on curated background (w 0.02 / 0.05 / 0.79, τ 0.64 / 0.66 / 0.62).
    //   Laplacian: 151127 0.111 / 0.101 / 0.103 / 0.119 / 0.106 vs 0.108 / 0.099 / 0.103 / 0.109 / 0.108; 160428 0.200 / 0.190 / 0.187 / 0.211 / 0.193 vs 0.200 / 0.193 / 0.192 / 0.193 / 0.191; 63ME 0.200 / 0.213 / 0.228 / 0.227 / 0.226 vs 0.206 / 0.214 / 0.228 / 0.241 / 0.236.
    //   RS: 151127 0.122 / 0.108 / 0.104 / 0.116 / 0.103 vs 0.122 / 0.106 / 0.102 / 0.106 / 0.106; 160428 0.213 / 0.194 / 0.189 / 0.211 / 0.188 vs 0.213 / 0.194 / 0.192 / 0.195 / 0.187; 63ME 0.211 / 0.212 / 0.229 / 0.242 / 0.238 vs 0.217 / 0.218 / 0.230 / 0.244 / 0.238.
    //   Equivalent at single scales and 2-4, better on 63ME ranges, worse with the range 1.5-4 on the correlated datasets (+0.010–0.017): the 2-parameter model underestimates the noise of the second map at small scales there (Laplacian at 1–2: tail / simulated SD 1.13–1.16, vs 1.05 with the exact sum over the measured correlation), which favours small-scale seeds.
    //   Tuned Gaussian threshold: 2.4–3.8, decreasing with the scale (predicted Gaussian noise matches the tail at large scales, the measured one underestimated it), vs ≈ 4 with the measured noise
    // - Empirical correlation (default: simulation with the measured correlation up to 6 pixels, CorrelatedNoiseModel#empirical): tail / predicted SD of the Laplacian nearly constant over scales 1–3.5 (1.08–1.12 on 151127 / 160428, 1.03–1.11 on 63ME): the error of the parametric model at small scales is gone; Gaussian: 1.02–1.27, increasing with the scale on the correlated datasets (correlation beyond 6 pixels ignored).
    //   Tuned test scores (same order as above): Laplacian 151127 0.111 / 0.100 / 0.101 / 0.113 / 0.109; 160428 0.199 / 0.187 / 0.189 / 0.206 / 0.186; 63ME 0.202 / 0.211 / 0.230 / 0.228 / 0.228. RS 151127 0.120 / 0.105 / 0.099 / 0.110 / 0.100; 160428 0.209 / 0.193 / 0.189 / 0.206 / 0.190; 63ME 0.213 / 0.213 / 0.228 / 0.230 / 0.227.
    //   Best configuration per dataset vs measured noise: Laplacian 0.100 vs 0.099, 0.186 vs 0.191, 0.202 vs 0.206; RS 0.099 vs 0.102, 0.189 vs 0.187, 0.213 vs 0.217: on par or better, without measuring the noise of each map in each cell. The range 1.5-4 is still worse than with the measured noise on 160428 (+0.011–0.013), and no range beats the best single scale.
    //   Tuned Gaussian threshold 3.3–4.6 (except 63ME at scales 2.5–3, where the second map is the active criterion): transfers between datasets as well as with the measured noise
    void noiseNormalize(Image[] maps, boolean gaussian, ImageMask cellMask, BoundingBox inputBounds) {
        boolean rs = !gaussian && isRadialSymmetry();
        boolean absolute = intensityScaled();
        boolean cbrt = absolute && rs;
        double[] scales = gaussian ? getGaussianScale() : getSecondMapScales();
        double[] pooled = pooledNoise == null ? null : pooledNoise.get(gaussian ? "G" : "M");
        // maps in units of the noise of the intensity (absolute) or in the units of the intensity normalization (relative): pooled values are in units of the noise of the intensity, without the gaussian scale factor
        double[] toPooledUnits = new double[maps.length];
        for (int i = 0; i<maps.length; ++i) toPooledUnits[i] = absolute ? 1. / (gaussian ? gaussianScaleNormalization(scales[Math.min(i, scales.length-1)] < 0.5 ? 0 : scales[Math.min(i, scales.length-1)], maps[i].sizeZ()>1 ? 3 : 2) : 1) : Double.NaN;
        double refSD = Double.NaN, refMean = 0;
        for (int i = 0; i<maps.length; ++i) {
            Image map = maps[i];
            if (absolute && (toPooledUnits[i] != 1 || cbrt)) {
                double f = toPooledUnits[i];
                ImageOperations.applyFunction(map, v -> transformNoise(v * f, cbrt), true);
            }
            Image crop = map.getBoundingBox().sameBounds(inputBounds) ? map : map.cropWithOffset(inputBounds);
            double[] ms = noiseStats(crop.stream(cellMask, true).toArray(), rs);
            if (Double.isNaN(ms[0])) continue;
            double sd = ms[1];
            if (pooled != null && i < pooled.length && pooled[i] > 0) {
                if (absolute) sd = pooled[i];
                else sd = pooled[i] * (gaussian ? gaussianScaleNormalization(scales[Math.min(i, scales.length-1)] < 0.5 ? 0 : scales[Math.min(i, scales.length-1)], map.sizeZ()>1 ? 3 : 2) : 1); // relative factors only: units of the intensity noise do not matter
            }
            if (!(sd > 0)) continue;
            if (absolute) ImageOperations.affineOperation2WithOffset(map, map, 1 / sd, -ms[0]);
            else { // relative to the smallest scale: values and thresholds stay in the units of the intensity normalization at the smallest scale
                if (Double.isNaN(refSD)) {refSD = sd; refMean = ms[0]; continue;}
                double f = refSD / sd, m = ms[0], m0 = refMean;
                ImageOperations.applyFunction(map, v -> (v - m) * f + m0, true);
            }
        }
    }

    /**
     * @return whether the intensity is divided by its background noise (CENTER_SCALE, CENTER_SCALE_WINDOW): NOISE scale normalization expresses the maps in units of their noise; otherwise only the relative noise of the scales is corrected (relative to the smallest scale), so that thresholds stay in the units of the intensity normalization
     */
    boolean intensityScaled() {
        NORMALIZATION n = normMode.getSelectedEnum();
        return NORMALIZATION.CENTER_SCALE.equals(n) || NORMALIZATION.CENTER_SCALE_WINDOW.equals(n);
    }

    static double transformNoise(double u, boolean cbrt) {
        return cbrt ? Math.cbrt(u) : u;
    }

    /**
     * @param values background-dominated values (e.g. a cell)
     * @param upperSide SD of the upper side of the background peak (right-skewed distributions)
     * @return background level (mode) and SD
     */
    static double[] noiseStats(double[] values, boolean upperSide) {
        double[] ms = bacmman.plugins.plugins.thresholders.ModeFit.fit(values, bacmman.image.HistogramBinning.linear(bacmman.image.HistogramFactory.BIN_SIZE_METHOD.MAIN_PEAK));
        if (upperSide && ms[1] > 0) {
            double up = bacmman.plugins.plugins.thresholders.ModeFit.upperSideSigma(values, ms[0], ms[1], 1.5);
            if (up > 0) ms[1] = up;
        }
        return ms;
    }

    /**
     * NOISE scale normalization: noise of each map at each scale predicted from the correlation of the background noise of the intensity: a {@link CorrelatedNoiseModel} (empirical correlation by default, see {@link #setEmpiricalNoiseCorrelation}) is estimated on the background of the cells of the parent track (values within 3 SD of the background level of each cell), the maps are computed on simulated noise of unit SD, and their SD is estimated as in {@link #noiseNormalize} (transform T, upper side for the radial symmetry)
     * @return "G": SD for each Gaussian scale, "M": for each second map scale, in units of the noise of the intensity (as {@link #pooledNoise}); null if no background
     */
    Map<String, double[]> predictedNoise(int structureIdx, List<SegmentedObject> parentTrack, int segParent) {
        int parentIdx = parentTrack.get(0).getStructureIdx();
        CorrelatedNoiseModel.Accumulator acc = new CorrelatedNoiseModel.Accumulator();
        parentTrack.parallelStream().forEach(p -> {
            Image intensity = p.getPreFilteredImage(structureIdx) != null ? p.getPreFilteredImage(structureIdx) : p.getRawImage(structureIdx);
            List<SegmentedObject> cells = parentIdx == segParent ? Collections.singletonList(p) : p.getChildren(segParent).collect(Collectors.toList());
            for (SegmentedObject c : cells) {
                double[] ms = backgroundEstimation.getMeanAndSigma(intensity, c.getMask());
                acc.add(intensity, c.getMask(), ms[0], ms[1], 3);
            }
        });
        CorrelatedNoiseModel model = empiricalNoiseCorrelation ? acc.empirical() : acc.fit();
        if (model == null) return null;
        Image ref = parentTrack.get(0).getRawImage(structureIdx);
        double maxScale = Math.max(Arrays.stream(getGaussianScale()).max().orElse(1), Arrays.stream(isRadialSymmetry() ? getRadii() : getSecondMapScales()).max().orElse(1));
        int margin = (int) Math.ceil(4 * maxScale) + 5, size = Math.max(128, 2 * margin + 96);
        Image sim = model.simulate(size, size, ref.sizeZ(), ref, new Random(0));
        Image[] maps = computeMaps(sim, sim);
        int nG = getGaussianScale().length;
        boolean rs = isRadialSymmetry(), cbrt = rs && intensityScaled();
        BoundingBox inner = new SimpleBoundingBox(margin, size - 1 - margin, margin, size - 1 - margin, 0, sim.sizeZ() - 1);
        double[] sd = new double[maps.length];
        for (int i = 0; i<maps.length; ++i) {
            boolean t = cbrt && i >= nG, up = rs && i >= nG;
            Image map = maps[i];
            double[] values = new double[inner.sizeX() * inner.sizeY() * inner.sizeZ()];
            int[] idx = new int[1];
            BoundingBox.loop(inner, (x, y, z) -> values[idx[0]++] = transformNoise(map.getPixel(x, y, z), t));
            sd[i] = noiseStats(values, up)[1];
        }
        logger.debug("SpotSegmenter: noise model of track {}: {}, predicted noise of the maps: {}", parentTrack.get(0), model, sd);
        Map<String, double[]> res = new HashMap<>();
        res.put("G", Arrays.copyOfRange(sd, 0, nG));
        res.put("M", Arrays.copyOfRange(sd, nG, sd.length));
        return res;
    }

    /**
     * NOISE scale normalization: noise of each map at each scale, pooled over the cells of the parent track: median over the cells of the SD of T(map / SD of the intensity of the cell) within the cell (see {@link #noiseNormalize})
     * @return "G": SD for each Gaussian scale, "M": for each second map scale
     */
    Map<String, double[]> pooledNoise(int structureIdx, List<SegmentedObject> parentTrack, int segParent, Map<SegmentedObject, Image[]> parentMaps, Map<SegmentedObject, Double> windowSD) {
        int parentIdx = parentTrack.get(0).getStructureIdx();
        int nG = getGaussianScale().length;
        boolean rs = isRadialSymmetry(), cbrt = rs && intensityScaled();
        List<double[]> perCell = parentTrack.parallelStream().flatMap(p -> {
            Image intensity = p.getPreFilteredImage(structureIdx) != null ? p.getPreFilteredImage(structureIdx) : p.getRawImage(structureIdx);
            Image[] maps = parentMaps.get(p);
            List<SegmentedObject> cells = parentIdx == segParent ? Collections.singletonList(p) : p.getChildren(segParent).collect(Collectors.toList());
            return cells.stream().map(c -> {
                ImageMask mask = c.getMask();
                double[] res = new double[maps.length];
                Arrays.fill(res, Double.NaN);
                double sd = windowSD != null && windowSD.containsKey(c) ? windowSD.get(c) : backgroundEstimation.getMeanAndSigma(intensity, mask)[1];
                if (!(sd > 0)) return res;
                for (int i = 0; i<maps.length; ++i) {
                    boolean t = cbrt && i >= nG, up = rs && i >= nG;
                    double[] u = maps[i].stream(mask, true).map(v -> transformNoise(v / sd, t)).toArray();
                    if (u.length >= 20) res[i] = noiseStats(u, up)[1];
                }
                return res;
            });
        }).collect(Collectors.toList());
        double[] med = new double[perCell.isEmpty() ? 0 : perCell.get(0).length];
        for (int i = 0; i<med.length; ++i) {
            int ii = i;
            double[] v = perCell.stream().mapToDouble(r -> r[ii]).filter(d -> d > 0).toArray();
            med[i] = v.length == 0 ? Double.NaN : ArrayUtil.median(v);
        }
        Map<String, double[]> res = new HashMap<>();
        res.put("G", Arrays.copyOfRange(med, 0, Math.min(nG, med.length)));
        res.put("M", Arrays.copyOfRange(med, Math.min(nG, med.length), med.length));
        return res;
    }

    public SpotSegmenter setScaleNormalization(SCALE_NORMALIZATION n) {
        scaleNorm.setSelectedEnum(n);
        return this;
    }

    /** regions located relatively to {@param work} (extended bounds), translated relatively to {@param input} */
    static RegionPopulation toInputLandmark(List<Region> regions, ImageProperties work, ImageProperties input) {
        Offset off = new SimpleOffset(work.xMin() - input.xMin(), work.yMin() - input.yMin(), work.zMin() - input.zMin());
        if (off.xMin() != 0 || off.yMin() != 0 || off.zMin() != 0) for (Region r : regions) r.translate(off);
        return new RegionPopulation(regions, input);
    }

    /**
     * Masks on the extended bounds of {@param work}: [0] the cell, [1] where seeds can be: the cell, and the pixels outside all cells of {@param mapParent} that touch the cell (8-neighborhood) and are attributed to it: among the cells they touch, the cell touched by a side (4-neighborhood) first, then the first cell (order of the cells)
     */
    static ImageByte[] cellAndSeedMasks(SegmentedObject cell, SegmentedObject mapParent, ImageProperties work) {
        List<SegmentedObject> cells = mapParent.getChildren(cell.getStructureIdx()).collect(Collectors.toList());
        int idx = cells.indexOf(cell);
        ImageByte cellMask = new ImageByte("cell", work.sizeX(), work.sizeY(), work.sizeZ());
        cellMask.translate(work);
        ImageByte seedMask = cellMask.duplicate("seeds");
        int[][] side = new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}}, corner = new int[][]{{1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
        BoundingBox.loop(new SimpleBoundingBox(cellMask).resetOffset(), (x, y, z) -> {
            int ax = x + work.xMin(), ay = y + work.yMin(), az = z + work.zMin();
            if (inside(cell, ax, ay, az)) {
                cellMask.setPixel(x, y, z, 1);
                seedMask.setPixel(x, y, z, 1);
                return;
            }
            for (SegmentedObject c : cells) if (inside(c, ax, ay, az)) return; // in another cell
            for (int[][] dirs : new int[][][]{side, corner}) {
                int owner = Integer.MAX_VALUE;
                for (int[] d : dirs) {
                    for (int i = 0; i<cells.size(); ++i) if (i < owner && inside(cells.get(i), ax + d[0], ay + d[1], az)) owner = i;
                }
                if (owner != Integer.MAX_VALUE) {
                    if (owner == idx) seedMask.setPixel(x, y, z, 1);
                    return;
                }
            }
        });
        return new ImageByte[]{cellMask, seedMask};
    }

    static boolean inside(SegmentedObject cell, int x, int y, int z) {
        ImageMask m = cell.getMask();
        int zz = m.sizeZ() == 1 ? m.zMin() : z;
        return m.containsWithOffset(x, y, zz) && m.insideMaskWithOffset(x, y, zz);
    }

    /**
     * Seeds: local maxima in space and scale of the primary map (cone neighborhood, see {@link #detectScaleSpaceSeeds})
     * @return seeds: one image per scale of the primary map
     */
    ImageByte[] detectSeeds(Image[] primary, Image[] secondary, double[] primaryScales, double primaryThld, double secondaryThld, ImageMask mask) {
        Image[] primarySPZ = ((List<Image>)Image.mergeImagesInZ((List)Arrays.asList(primary))).toArray(new Image[0]);
        Image[] secondarySPZ = ((List<Image>)Image.mergeImagesInZ((List)Arrays.asList(secondary))).toArray(new Image[0]);
        ImageByte[] seedsSPZ = detectScaleSpaceSeeds(primarySPZ, secondarySPZ, primaryScales, primaryThld, secondaryThld, mask);
        return Image.mergeImagesInZ(Arrays.asList(seedsSPZ)).toArray(new ImageByte[0]); // one image per scale
    }

    /** watershed from the seeds of each scale on the primary map of that scale, until the propagation threshold */
    RegionPopulation propagate(Image[] primary, Image[] secondary, ImageByte[] seedsPerScale, ImageMask mask, ImageProperties input, boolean gaussSeed) {
        RegionPopulation[] pops = MultiScaleWatershedTransform.watershed(primary, mask, seedsPerScale, true, propagationCriterion(gaussSeed ? getGaussianScale() : getSecondMapScales()), null);
        SubPixelLocalizator.debug=debug;
        for (int i = 0; i<pops.length; ++i) setCenterAndQuality(primary[i], secondary, pops[i], gaussSeed, quality.getSelectedEnum());
        RegionPopulation pop = MultiScaleWatershedTransform.combine(pops, input);
        pop.filter(new RegionPopulation.RemoveFlatObjects(false));
        pop.filter(new RegionPopulation.Size().setMin(minSpotSize.getValue().intValue()));
        return pop;
    }

    /**
     * @param scales scales of the seed map
     * @return propagation criterion of the watershed on the seed map
     */
    // Findings (2026-12, Laplacian scale 2.5, seeds fixed, overlap matching; IoU of matched spots with the curated spots): fixed threshold (x 0.5, 1, 2 the default ratio to the seed threshold): spots 1.3–2.5 x larger than curated, best IoU 0.53 / 0.70 / 0.61 (151127 / 160428 / 63ME), best value differs between datasets;
    // PEAK_FRACTION 0.3 / 0.5 / 0.7: IoU 0.72 / 0.75 / 0.50 (151127), 0.78 / 0.67 / 0.42 (160428), 0.58 / 0.74 / 0.58 (63ME): ~0.4 suits all datasets. Detection (seed thresholds re-tuned, fraction 0.5): unchanged on 151127 / 160428, 63ME 0.183 vs 0.204–0.235
    // Floor: 0 = background level of the seed map; inactive in practice as seeds are above their threshold (> 0), so the limit is the fraction of the peak, and the radius cap for flat spots.
    // The fraction of the peak only makes sense on a seed map centered on the background (see seedMapCentered): PEAK_FRACTION is invalid on a non-centered Gaussian (raw intensity: arbitrary offset)
    MultiScaleWatershedTransform.PropagationCriterion propagationCriterion(double[] scales) {
        if (PROPAGATION_LIMIT.PEAK_FRACTION.equals(propagationLimit.getSelectedEnum())) {
            double[] maxRadius = Arrays.stream(scales).map(s -> MAX_RADIUS_SCALE_FACTOR * Math.max(1, s)).toArray();
            return new MultiScaleWatershedTransform.RelativePropagation(propagationFraction.getDoubleValue(), 0, maxRadius);
        }
        return new MultiScaleWatershedTransform.ThresholdPropagationOnWatershedMap(propagationThld.getDoubleValue());
    }

    public SpotSegmenter setPropagationFraction(double fraction) {
        propagationLimit.setSelectedEnum(PROPAGATION_LIMIT.PEAK_FRACTION);
        propagationFraction.setValue(fraction);
        return this;
    }

    /**
     * Center at sub-pixel resolution on the primary map (at the scale of the spot), quality from the value of the primary map at the scale of the spot and the maximum over the scales of the secondary map
     */
    static void setCenterAndQuality(Image primary, Image[] secondary, RegionPopulation pop, boolean gaussSeed, QUALITY formula) {
        SubPixelLocalizator.setSubPixelCenter(primary, pop.getRegions(), true);
        for (Region o : pop.getRegions()) {
            if (o.getQuality()==0 || o.getCenter()==null) o.setCenter( o.getMassCenter(primary, false)); // localizator didnt work -> use center of mass
            o.getCenter().ensureWithinBounds(primary.getBoundingBox().resetOffset());
            double zz = o.getCenter().numDimensions()>2?o.getCenter().get(2):0;
            double z = (zz>primary.sizeZ()-1) ? primary.sizeZ()-1 : zz;
            double p = primary.getPixel(o.getCenter().get(0), o.getCenter().get(1), z);
            ToDoubleFunction<Image> getValue = im -> im.getPixel(o.getCenter().get(0), o.getCenter().get(1), z);
            double s = secondary.length==0 ? Double.NaN : secondary.length==1 ? getValue.applyAsDouble(secondary[0]) : Arrays.stream(secondary).mapToDouble(getValue).max().orElse(Double.NaN);
            double G = gaussSeed ? p : s, M = gaussSeed ? s : p;
            o.setQuality(quality(G, M, Double.NaN, formula));
        }
    }

    /**
     * @param G normalized gaussian value at the center of the spot
     * @param M value of the second map (Laplacian or radial symmetry) at the center of the spot
     * @param I intensity of the fitted gaussian (NaN without gaussian fit)
     */
    public static double quality(double G, double M, double I, QUALITY formula) {
        switch (formula) {
            case G:
            default:
                return G;
            case M:
                return M;
            case I:
                return I;
            case sqGM:
                return Math.sqrt(G * M);
            case sqIM:
                return Math.sqrt(I * M);
            case GM:
                return G * M;
            case IM:
                return I * M;
        }
    }

    /**
     * Quality of the former SpotSegmenter (used by SpotQuality)
     * @param G normalized gaussian value at the center of the spot
     * @param L normalized laplacian value at the center of the spot
     */
    public static double quality(double G, double L, QUALITY_FORMULA formula) {
        switch (formula) {
            case GL:
            default:
                return Math.sqrt(G * L);
            case G:
                return G;
            case L:
                return L;
        }
    }

    /** gaussian fit at the seeds (on the pre-filtered image of the parent) */
    RegionPopulation gaussianFit(Image input, int objectClassIdx, SegmentedObject parent, ImageMask parentMask, Image gaussMax, Image secondMax, ImageByte[] seedsPerScale) {
        List<Point> seeds = new ArrayList<>();
        ImageByte allSeeds = new ImageByte("", seedsPerScale[0]);
        for (ImageByte s : seedsPerScale) BoundingBox.loop(new SimpleBoundingBox(s).resetOffset(), (x, y, z) -> allSeeds.setPixel(x, y, z, 1), s::insideMask);
        BoundingBox.loop(new SimpleBoundingBox(allSeeds).resetOffset(), (x, y, z) -> seeds.add(new Point(x, y, z)), allSeeds::insideMask); // spatial order, as the former SpotSegmenterRS
        Image fitImage = getParent(parent, objectClassIdx).getPreFilteredImage(objectClassIdx); // we need full image to fit. In case segmentation is occurring in segmentation parent, then fit will occur in parent
        bacmman.processing.optimization.EvaluationMonitor.check(parent); // parameter optimization: stops when cancelled (gaussian fit)
        double ts = typicalSigma.getDoubleValue();
        Map<Point, Spot> seedMapSpot = fitAndSetQuality(secondMax, gaussMax, fitImage, seeds, seeds, ts, ts * getZRatio(input), quality.getSelectedEnum(), parallel);
        // filter by distance from original seed
        double maxDistSq = Math.pow(2 * ts, 2);
        seedMapSpot.entrySet().removeIf(e -> {
            double d = e.getValue().getCenter().distSq(e.getKey());
            return d >= maxDistSq || Double.isNaN(d) || Double.isInfinite(d);
        });
        List<Spot> segmentedSpots = new ArrayList<>(seedMapSpot.values());
        Offset off = new SimpleOffset(secondMax.xMin() - input.xMin(), secondMax.yMin() - input.yMin(), secondMax.zMin() - input.zMin()); // maps on extended bounds: spots relative to the input
        if (off.xMin() != 0 || off.yMin() != 0 || off.zMin() != 0) for (Spot sp : segmentedSpots) sp.translate(off);
        // remove spots with center outside mask
        double minOverlap = this.minOverlap.getValue().doubleValue()/100d;
        if (minOverlap>0) {
            segmentedSpots.removeIf(s -> {
                if (!parentMask.contains(s.getCenter()) || !parentMask.insideMask(s.getCenter().getIntPosition(0), s.getCenter().getIntPosition(1), (int) (s.getCenter().getWithDimCheck(2) + 0.5))) {
                    return (s.getOverlapArea(parent.getRegion(), parent.getBounds(), null) / s.size()) < minOverlap;
                }
                return false;
            });
        }
        double[] sigmaRange = this.sigmaRange.getValuesAsDouble();
        segmentedSpots.removeIf(s->s.getRadius()>sigmaRange[1] || s.getRadius()<sigmaRange[0]);
        RegionPopulation pop = new RegionPopulation(segmentedSpots, input);
        pop.sortBySpatialOrder(ObjectOrderTracker.IndexingOrder.YXZ);
        return pop;
    }

    private static Map<Point, Spot> fitAndSetQuality(Image secondMap, Image gauss, Image fitImage, List<Point> allSeeds, List<Point> seedsToSpots, double typicalSigma, double typicalSigmaZ, QUALITY formula, boolean parallel) {
        if (seedsToSpots.isEmpty()) return new HashMap<>();
        Offset off = !fitImage.sameDimensions(secondMap) ? new SimpleOffset(secondMap).translate(fitImage.getBoundingBox().reverseOffset()) : null;
        if (off!=null) allSeeds.forEach(p->p.translate(off)); // translate point to fitImages bounds
        GaussianFit.GaussianFitConfig config = new GaussianFit.GaussianFitConfig(typicalSigma, typicalSigmaZ, true).setMaxCenterDisplacement(Math.max(1.5, typicalSigma/2))
                .setFittingBoxRadius((int)Math.ceil(2*typicalSigma+1))
                .setCoFitDistance(2*typicalSigma+1);
        Map<Point, double[]> fit = GaussianFit.run(fitImage, allSeeds, config, null, parallel);
        Map<Point, Spot> res = seedsToSpots.stream().collect(Collectors.toMap(Function.identity(), s -> GaussianFit.spotMapper.apply(fit.get(s), false, fitImage)));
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
        BoundingBox bounds = secondMap.getBoundingBox().resetOffset();
        for (Spot o : res.values()) {
            Point center = bounds.contains(o.getCenter()) ? o.getCenter() : o.getCenter().duplicate().ensureWithinBounds(bounds);
            double zz = center.numDimensions()>2?center.get(2):0;
            double M = secondMap.getPixel(center.get(0), center.get(1), zz);
            double G = gauss.getPixel(center.get(0), center.get(1), zz);
            o.setQuality(quality(G, M, o.getIntensity(), formula));
        }
        return res;
    }

    private static SegmentedObject getParent(SegmentedObject parent, int objectClassIdx) {
        int parentIdx = parent.getExperimentStructure().getParentObjectClassIdx(objectClassIdx);
        if (parent.getStructureIdx()==parentIdx) return parent;
        else return parent.getParent(parentIdx);
    }

    void storeImages(SegmentedObject parent, Image[] G, Image[] M, Image[] primary, ImageByte[] seedsPerScale, double[] primaryScales) {
        TestDataStore store = stores.get(parent);
        String mName = isRadialSymmetry() ? "Radial Symmetry" : "Laplacian";
        Function<Image[], LazyImage5DPlane> getImage5D = (SZ) -> new LazyImage5DPlane<>("", fcz->SZ[fcz[1]].getZPlane(fcz[2]), new int[]{1, SZ.length, SZ[0].sizeZ()});
        store.addIntermediateImage("Gaussian", maxOverScales(G));
        store.addIntermediateImage(mName, maxOverScales(M));
        if (G.length>1) store.addIntermediateImage("Gaussian: Scale-space", getImage5D.apply(G));
        if (M.length>1) store.addIntermediateImage(mName+": Scale-space", getImage5D.apply(M));
        if (store.isExpertMode()) {
            ImageFloat seedScale = new ImageFloat("Seed Scale", primary[0]);
            ImageByte seeds = new ImageByte("Seeds", primary[0]);
            for (int i = 0; i<seedsPerScale.length; ++i) {
                int ii = i;
                BoundingBox.loop(new SimpleBoundingBox(seeds).resetOffset(), (x, y, z) -> {
                    seeds.setPixel(x, y, z, 1);
                    seedScale.setPixel(x, y, z, primaryScales[ii]);
                }, seedsPerScale[i]::insideMask);
            }
            store.addIntermediateImage("Seeds", seeds);
            if (primary.length>1) store.addIntermediateImage("Seed Scale", seedScale);
        }
    }

    // scale-space utilities

    /**
     * Seeds: local maxima in space and scale of the primary map over {@param primaryThld}, where the max over scales of the secondary map is over {@param secondaryThld}
     * The neighborhood of a voxel at scale i contains, at each scale j, the voxels of the same plane within a radius max(1, scale[j]) (cone in scale-space), and the same in the previous and next z-planes. Maxima at the smallest / largest scale are kept (spots smaller / larger than the scale range). When several scales of the same voxel have the same value, only the smallest scale is a seed
     * @param primarySPZ for each z-plane, primary map with scales as z-planes (see {@link Image#mergeImagesInZ(List)})
     * @param secondarySPZ same as {@param primarySPZ} for the secondary map, can be empty
     * @param scale scales of the primary map (sorted)
     * @param mask mask of the segmentation parent (2D or same number of z-planes as the input)
     * @return for each z-plane, seeds with scales as z-planes
     */
    public static ImageByte[] detectScaleSpaceSeeds(Image[] primarySPZ, Image[] secondarySPZ, double[] scale, double primaryThld, double secondaryThld, ImageMask mask) {
        int sizeZ = primarySPZ.length;
        ImageMask parentMask = mask.sizeZ()!=sizeZ ? new ImageMask2D(mask) : mask;
        double[] radii = new double[scale.length];
        for (int s = 0; s<radii.length; ++s) radii[s] = Math.max(1, scale[s]);
        Neighborhood n = radii.length>1 ? ConicalNeighborhood.generateScaleSpaceNeighborhood(radii, false) : new CylindricalNeighborhood(radii[0], 1, false);
        ImageByte[] seedsSPZ = new ImageByte[sizeZ];
        Filters.LocalMax[] lmZ = new Filters.LocalMax[sizeZ];
        for (int z = 0; z<sizeZ; ++z) {
            lmZ[z] = new Filters.LocalMax(new ImageMask2D(mask, mask.sizeZ()!=sizeZ?0:z));
            lmZ[z].setUp(primarySPZ[z], n);
            seedsSPZ[z] = new ImageByte("", primarySPZ[z]);
        }
        for (int zz = 0; zz<sizeZ; ++zz) {
            final int z = zz;
            BoundingBox.loop(primarySPZ[z].getBoundingBox().resetOffset(), (x, y, sp)->{ // sp: scale index
                double currentValue = primarySPZ[z].getPixel(x, y, sp);
                if (parentMask.insideMask(x, y, z) && currentValue>=primaryThld && (secondarySPZ.length==0 || getValueMaxZ(secondarySPZ[z], x, y)>=secondaryThld)) { // check pixel is over thresholds
                    if ( (z==0 || seedsSPZ[z-1].getPixel(x, y, sp)==0) && lmZ[z].hasNoValueOver(currentValue, x, y, sp)) { // 1) was not already a seed at previous plane (equal values) [make it not parallelizable] && 2) is local max on this z plane
                        for (int s = 0; s<sp; ++s) if (seedsSPZ[z].getPixel(x, y, s)!=0) return; // same value at a smaller scale (the loop is in increasing scale): already a seed
                        boolean lm = true;
                        if (z>0) lm = lmZ[z-1].hasNoValueOver(currentValue, x, y, sp); // check if local max on previous z plane
                        if (lm && z<sizeZ-1) lm = lmZ[z+1].hasNoValueOver(currentValue, x, y, sp); // check if local max on next z plane
                        if (lm) seedsSPZ[z].setPixel(x, y, sp, 1);
                    }
                }
            });
        }
        return seedsSPZ;
    }

    private static double getValueMaxZ(Image image, int x, int y) {
        if (image.sizeZ()==1) return image.getPixel(x, y, 0);
        return IntStream.range(0, image.sizeZ()).mapToDouble(z -> image.getPixel(x, y, z)).max().getAsDouble();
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

    // maps

    /**
     * Gaussian transform used for spot detection and quality
     * @param scaleXY gaussian scale in XY (pixels); no smoothing below 0.5
     * @param scaleZ gaussian scale in Z (slices)
     */
    public static Image computeGaussian(Image image, double scaleXY, double scaleZ) {
        if (scaleXY<0.5) return TypeConverter.toFloat(image, null);
        else return ImageDerivatives.gaussianSmooth(image, ImageDerivatives.getScaleArray(scaleXY, scaleZ, image), false);
    }

    /**
     * Laplacian transform used for spot detection and quality: inverted (spots have positive values) and scale-normalized
     * @param planeByPlane compute the laplacian of each z-plane independently
     */
    public static Image computeLaplacian(Image image, double scaleXY, double scaleZ, boolean planeByPlane) {
        Function<Image, Image> lapF = f-> {
            Image res = ImageDerivatives.getLaplacian(f, ImageDerivatives.getScaleArray(scaleXY, scaleZ, f), true, true, true, false); // scaling = scale**2 * sqrt(2pi)
            ImageOperations.affineOpMulAdd(res, res, Math.sqrt(2 * Math.PI), 0); // legacy scaling: same normalization as ImageFeatures.getLaplacian
            return res;
        };
        return planeByPlane ? ImageOperations.applyPlaneByPlane(image, lapF) : lapF.apply(image); // if too few images laplacian is not relevent in 3D
    }

    /**
     * @param scaleZRatio scaleZ = scaleXY x ratio, 0 to use the image calibration
     * @return scale in Z (slices)
     */
    public static double getScaleZ(double scaleXY, double scaleZRatio, Image image) {
        return scaleZRatio==0 ? scaleXY*image.getScaleXY()/image.getScaleZ() : scaleXY * scaleZRatio;
    }

    /**
     * Smoothing scale equivalent to no smoothing, in terms of noise: a gaussian of scale σ divides the standard deviation of white noise by (2√π σ)<sup>D/2</sup> (D dimensions)
     */
    public static final double NO_SMOOTHING_EQUIVALENT_SCALE = 1 / (2 * Math.sqrt(Math.PI));

    /**
     * Normalization of a map computed by {@link #computeGaussian(Image, double, double)}: normalized gaussian = (gaussian - ms[0]) x factor
     * @param gaussianScale scale of {@link #computeGaussian(Image, double, double)} (no smoothing below 0.5)
     * @return {@link #gaussianScaleNormalization(double, int)} / meanSigma[1]
     */
    public static double gaussianNormalizationFactor(double gaussianScale, double[] meanSigma, ImageProperties image) {
        return gaussianScaleNormalization(gaussianScale<0.5 ? 0 : gaussianScale, image.sizeZ()>1 ? 3 : 2) / meanSigma[1];
    }

    /**
     * Scale normalization of a gaussian smoothed map, so that maps smoothed at different scales are comparable (scale-space): σ<sup>D/2</sup>.
     * The standard deviation of white noise after smoothing is proportional to σ<sup>-D/2</sup>: the normalized map has the same noise level at all scales (signal-to-noise ratio), and a gaussian spot of standard deviation s has its largest normalized value at σ = s (matched filter), equal to A x (s/2)<sup>D/2</sup> for an amplitude A.
     * Anisotropic smoothing (σ along X, Y and σ x ratio along Z) has the same normalization up to the constant √ratio, which is omitted (no change at σ = 1).
     * @param smoothingScale σ along X and Y, 0: no smoothing (equivalent to {@link #NO_SMOOTHING_EQUIVALENT_SCALE})
     * @param nDims number of smoothed dimensions
     */
    public static double gaussianScaleNormalization(double smoothingScale, int nDims) {
        return Math.pow(Math.max(smoothingScale, NO_SMOOTHING_EQUIVALENT_SCALE), nDims / 2.);
    }

    /**
     * Second map at a scale (Laplacian scale or radius), scale-normalized; for a sum of radii (legacy), {@param scale} is ignored
     */
    Image computeSecondMap(Image image, double scale) {
        double ratio = getZRatio(image);
        boolean pbp = planeByPlane.getSelected() && image.sizeZ()>1;
        if (!isRadialSymmetry()) return computeLaplacian(image, scale, scale * ratio, pbp);
        Function<Image, Image> f = isScaleSpace() ? im -> RadialSymmetryScaleSpace.transform(im, scale, ratio, false) : im -> RadialSymmetryScaleSpace.legacySum(im, getRadii(), ratio, false);
        return pbp ? ImageOperations.applyPlaneByPlane(image, f) : f.apply(image);
    }

    /**
     * @return gaussian maps (one per scale), second maps (one per scale, a single map for a sum of radii)
     */
    protected Image[] computeMaps(Image rawSource, Image filteredSource) {
        double[] gScales = getGaussianScale(), mScales = getSecondMapScales();
        double ratio = getZRatio(rawSource);
        List<Image> maps = new ArrayList<>(gScales.length + mScales.length);
        for (double s : gScales) maps.add(computeGaussian(filteredSource, s, s * ratio));
        for (double s : mScales) maps.add(computeSecondMap(filteredSource, s));
        return maps.toArray(new Image[0]);
    }

    /** @return all the parameters the maps of {@link #computeMaps} depend on (not the thresholds, contours, quality or normalization, applied afterwards) */
    List<Object> mapParametersKey() {
        return Arrays.asList("SpotSegmenter maps", secondMap.getSelectedEnum(), Arrays.toString(getSecondMapScales()), isRadialSymmetry() ? Arrays.toString(getRadii()) + radiiCombination.getSelectedEnum() : "",
                planeByPlane.getSelected(), Arrays.toString(getGaussianScale()), scaleZRatio.getDoubleValue());
    }

    protected void setMaps(Image[] maps) {
        if (maps==null) return;
        int nG = getGaussianScale().length, nM = getSecondMapScales().length;
        if (maps.length!=nG+nM) throw new IllegalArgumentException("Maps should be of length "+(nG+nM)+": gaussian for each scale, second map for each scale");
        pv.gauss = Arrays.copyOfRange(maps, 0, nG);
        pv.second = Arrays.copyOfRange(maps, nG, nG+nM);
    }

    // track parametrizable
    /**
     * Compute maps on parent image
     * {@link #runSegmenter(Image, int, SegmentedObject) } is supposed to be called from bacteria, thus to avoid border effect gaussian smooth and laplacian transform should be computed on microchannel images
     */
    @Override
    public TrackConfigurer<SpotSegmenter> run(int structureIdx, List<SegmentedObject> parentTrack) {
        if (parentTrack.isEmpty()) return (p, s) -> {};
        int segParent = parentTrack.get(0).getExperimentStructure().getSegmentationParentObjectClassIdx(structureIdx);
        ProgressCallback.SubProgress progress = ProgressContext.subProgress(parentTrack.size()); // progress in frames for which maps are computed. Thread-safe
        progress.setMessage("SpotSegmenter: computing maps");
        List<Object> mapKey = mapParametersKey();
        boolean cached = bacmman.processing.optimization.OptimizationContext.isActive();
        Map<SegmentedObject, Image[]> parentMapImages = parentTrack.stream().parallel().collect(Collectors.toMap(p->p, p-> {
            Image raw = p.getRawImage(structureIdx), filtered = p.getPreFilteredImage(structureIdx);
            // parameter optimization: the maps do not depend on the optimized thresholds: computed once per parent and map parameters (and pre-filtered image: a new image when the pre-filters change). Copies are used: they are normalized in place
            Image[] maps = bacmman.processing.optimization.OptimizationContext.get(Arrays.asList(mapKey, p, structureIdx, raw, filtered), () -> computeMaps(raw, filtered));
            if (cached) maps = Arrays.stream(maps).map(Image::duplicate).toArray(Image[]::new);
            progress.increment();
            return maps;
        }));
        Map<SegmentedObject, Double> window = NORMALIZATION.CENTER_SCALE_WINDOW.equals(normMode.getSelectedEnum()) ? bacmman.processing.optimization.OptimizationContext.get(Arrays.asList("SpotSegmenter window SD", parentTrack.get(0), parentTrack.get(parentTrack.size()-1), structureIdx, backgroundEstimation.getParameter().toJSONEntry().toString(), slidingWindow.getIntValue()), () -> windowSD(structureIdx, parentTrack, segParent)) : null;
        Map<String, double[]> noise = SCALE_NORMALIZATION.NOISE.equals(scaleNorm.getSelectedEnum()) ? bacmman.processing.optimization.OptimizationContext.get(Arrays.asList("SpotSegmenter pooled noise", predictNoise, empiricalNoiseCorrelation, mapKey, parentTrack.get(0), parentTrack.get(parentTrack.size()-1), structureIdx, backgroundEstimation.getParameter().toJSONEntry().toString(), normMode.getSelectedEnum(), slidingWindow.getIntValue()), () -> predictNoise ? predictedNoise(structureIdx, parentTrack, segParent) : pooledNoise(structureIdx, parentTrack, segParent, parentMapImages, window)) : null;
        return (p, s) -> {
            s.windowSD = window;
            s.pooledNoise = noise;
            s.setMaps(parentMapImages.get(p));
        };
    }

    // Findings (SpotScaleBenchmark, NOISE scale normalization with the predicted noise, overlap matching, 30 evaluations, tuned test scores at scales 2 / 2.5 / 3 / 2-4):
    // - CENTER_SCALE (per cell) vs CENTER_SCALE_WINDOW window 2 vs window 0 (whole lineage), mean over the 3 datasets and the 4 scale settings: Laplacian 0.171 / 0.171 / 0.180; radial symmetry 0.174 / 0.174 / 0.179.
    //   Window 2: same as per cell within the tuning noise (best per dataset LAP 0.097 vs 0.100 (151127), 0.187 vs 0.186 (160428), 0.199 vs 0.202 (63ME); RS 0.099 vs 0.099, 0.190 vs 0.189, 0.212 vs 0.213). The background SD of a single cell is already precise enough on these datasets.
    //   Whole lineage: worse on fluo160428 (+0.010–0.028: the noise level changes along the movie, a single SD per lineage is wrong at the start or the end), neutral elsewhere. Hence the default window 2 (legacy GLOBAL keeps 0).
    /**
     * @return for each segmentation parent (e.g. cell) of {@param parentTrack}, median of the background standard deviation of the cells within the sliding window along its lineage ({@link #slidingWindow}): the cell, its N previous cells (links to the previous cell), and the cells of its N next frames following the links (after a division, the daughters and their next cells); whole lineage (ancestors and descendants) if N = 0. Cells outside the parent track (interval) are ignored. Only the SD uses the window: the background level is that of the cell
     */
    Map<SegmentedObject, Double> windowSD(int structureIdx, List<SegmentedObject> parentTrack, int segParent) {
        int parentIdx = parentTrack.get(0).getStructureIdx();
        List<SegmentedObject> cells = parentIdx == segParent ? parentTrack : SegmentedObjectUtils.getAllChildrenAsStream(parentTrack.stream(), segParent).collect(Collectors.toList());
        Map<SegmentedObject, Double> sd = cells.parallelStream().collect(Collectors.toMap(c -> c, c -> {
            SegmentedObject p = c.getParent(parentIdx);
            Image input = p.getPreFilteredImage(structureIdx) != null ? p.getPreFilteredImage(structureIdx) : p.getRawImage(structureIdx);
            return backgroundEstimation.getMeanAndSigma(input, c.getMask())[1];
        }));
        Map<SegmentedObject, List<SegmentedObject>> next = new HashMap<>();
        for (SegmentedObject c : cells) if (c.getPrevious() != null && sd.containsKey(c.getPrevious())) next.computeIfAbsent(c.getPrevious(), k -> new ArrayList<>()).add(c);
        int window = slidingWindow.getIntValue();
        int w = window <= 0 ? Integer.MAX_VALUE : window;
        Map<SegmentedObject, Double> res = new HashMap<>();
        for (SegmentedObject c : cells) {
            List<Double> values = new ArrayList<>();
            values.add(sd.get(c));
            SegmentedObject prev = c.getPrevious();
            for (int i = 0; i<w && prev != null && sd.containsKey(prev); ++i, prev = prev.getPrevious()) values.add(sd.get(prev));
            List<SegmentedObject> gen = next.getOrDefault(c, Collections.emptyList());
            for (int i = 0; i<w && !gen.isEmpty(); ++i) {
                for (SegmentedObject n : gen) values.add(sd.get(n));
                gen = gen.stream().flatMap(n -> next.getOrDefault(n, Collections.emptyList()).stream()).collect(Collectors.toList());
            }
            res.put(c, ArrayUtil.median(values.stream().mapToDouble(d -> d).toArray()));
        }
        return res;
    }

    @Override
    public ProcessingPipeline.PARENT_TRACK_MODE parentTrackMode() {
        return ProcessingPipeline.PARENT_TRACK_MODE.MULTIPLE_INTERVALS;
    }

    // manual segmentation & split
    protected boolean verboseManualSeg;
    public void setManualSegmentationVerboseMode(boolean verbose) {
        this.verboseManualSeg=verbose;
    }

    @Override
    public RegionPopulation manualSegment(Image input, SegmentedObject parent, ImageMask segmentationMask, int objectClassIdx, List<Point> seedsXYZ) {
        pv.initPV(input, segmentationMask, getGaussianScale(), normMode.getSelectedEnum(), backgroundEstimation);
        if (pv.gauss==null || pv.second==null) setMaps(computeMaps(input, input));
        Image[] G = pv.getGaussianMaps(), M = pv.getSecondMaps();
        boolean gaussSeed = SEED_MAP.GAUSSIAN.equals(seedMap.getSelectedEnum());
        Image[] primary = gaussSeed ? G : M, secondary = gaussSeed ? M : G;
        RegionPopulation pop;
        if (CONTOUR.PROPAGATION.equals(contour.getSelectedEnum())) {
            List<Region> seedObjects = RegionFactory.createSeedObjectsFromSeeds(seedsXYZ, input.sizeZ()==1, input.getScaleXY(), input.getScaleZ());
            // scale of each seed: scale with the largest value of the primary map at the seed
            List<Region>[] seedsPerScale = new List[primary.length];
            for (int i = 0; i<primary.length; ++i) seedsPerScale[i] = new ArrayList<>();
            for (Region seed : seedObjects) {
                Voxel v = seed.getVoxels().iterator().next();
                seedsPerScale[argMaxScale(primary, v.x, v.y, v.z)].add(seed);
            }
            RegionPopulation[] pops = MultiScaleWatershedTransform.watershed(primary, segmentationMask, seedsPerScale, true, propagationCriterion(gaussSeed ? getGaussianScale() : getSecondMapScales()), new MultiScaleWatershedTransform.SizeFusionCriterion(minSpotSize.getValue().intValue()));
            for (int i = 0; i<pops.length; ++i) setCenterAndQuality(primary[i], secondary, pops[i], gaussSeed, quality.getSelectedEnum());
            pop = MultiScaleWatershedTransform.combine(pops, input);
        } else {
            Image fitImage = getParent(parent, objectClassIdx).getPreFilteredImage(objectClassIdx);
            List<Point> allObjects = parent.getChildren(objectClassIdx).map(o->o.getRegion().getCenter().duplicate().translateRev(parent.getBounds())).collect(Collectors.toList());
            allObjects.addAll(seedsXYZ);
            double ts = typicalSigma.getDoubleValue();
            Map<Point, Spot> spots = fitAndSetQuality(maxOverScales(M), maxOverScales(G), fitImage, allObjects, seedsXYZ, ts, ts * getZRatio(input), quality.getSelectedEnum(), parallel);
            pop = new RegionPopulation(spots.values(), input);
            pop.sortBySpatialOrder(ObjectOrderTracker.IndexingOrder.YXZ);
        }
        if (verboseManualSeg) {
            Image seedMapIm = new ImageByte("seeds from: "+input.getName(), input);
            for (Point seed : seedsXYZ) seedMapIm.setPixel(seed.getIntPosition(0), seed.getIntPosition(1), seed.getIntPosition(2), 1);
            Core.showImage(seedMapIm);
            Core.showImage(maxOverScales(primary).setName("Seed map"));
            Core.showImage(pop.getLabelMap().setName("segmented from: "+input.getName()));
        }
        return pop;
    }

    @Override
    public RegionPopulation splitObject(Image input, SegmentedObject parent, int objectClassIdx, Region object) {
        ImageFloat wsMap = !isRadialSymmetry() && pv.second != null ? (ImageFloat)pv.second[0] : TypeConverter.toFloat(computeSecondMap(input, getScale()[0]), null, false);
        wsMap = object.isAbsoluteLandMark() ? wsMap.cropWithOffset(object.getBounds()) : wsMap.crop(object.getBounds());
        RegionPopulation res =  WatershedObjectSplitter.splitInTwoSeedSelect(wsMap, object.getMask(), true, isRadialSymmetry(), manualSplitVerbose, parallel);
        res.translate(object.getBounds(), object.isAbsoluteLandMark());
        return res;
    }

    boolean manualSplitVerbose;
    @Override
    public void setSplitVerboseMode(boolean verbose) {
        manualSplitVerbose=verbose;
    }

    // configurations saved before the segmenters were unified

    /**
     * Configurations of the former SpotSegmenter or SpotSegmenterRS (no "Second Map" parameter): all parameters are reset to their default values, then set from the former parameters:
     * <ul><li>SpotSegmenter: Laplacian, PROPAGATION contours; normalization NO_NORM → NONE, PER_CELL_CENTER → CENTER, PER_CELL_CENTER_SCALE → CENTER_SCALE, PER_FRAME_CENTER (dropped) → CENTER; quality GL → sqGM, L → M</li>
     * <li>SpotSegmenterRS: radial symmetry (SUM of radii unless saved with Radii Combination) (local maxima within a radius equal to the scale instead of Max local radius), GAUSSIAN_FIT contours, second map not computed plane by plane; normalization NO_NORMALIZATION → NONE, PER_CELL_CENTER → CENTER, PER_CELL → CENTER_SCALE, GLOBAL → CENTER_SCALE_WINDOW (whole lineage); thresholds: value of ConstantValue (other thresholders: default value, logged); quality by name (sqGR → √(G·M), sqIR → √(I·M), GR → G·M, IR → I·M); anisotropy from Max local radius</li></ul>
     */
    @Override
    public void legacyInit(JSONArray parameters) {
        Map<String, Object> json = new HashMap<>();
        for (Object o : parameters) {
            if (o instanceof JSONObject) for (Object e : ((JSONObject) o).entrySet()) json.put((String)((Map.Entry<?, ?>) e).getKey(), ((Map.Entry<?, ?>) e).getValue());
        }
        if (json.containsKey(secondMap.getName())) return; // current format
        boolean rs = json.containsKey("Radial Symmetry Radii") || json.containsKey("Typical sigma") || json.containsKey("Local Max Image") || json.containsKey("Radial Symmetry Threshold") || json.containsKey("Smooth globalScale");
        Parameter[] defaults = new SpotSegmenter().getParameters();
        for (int i = 0; i<this.parameters.length; ++i) this.parameters[i].setContentFrom(defaults[i]);
        if (rs) legacyInitRS(json);
        else legacyInitSpotSegmenter(json);
    }

    static void load(Parameter p, Object json) {
        if (json == null) return;
        try {
            p.initFromJSONEntry(json);
        } catch (Throwable t) {
            logger.warn("SpotSegmenter: could not convert parameter {} from {}", p.getName(), json);
        }
    }

    /** intensity normalization: same action parameters (background estimation) as the former segmenters */
    void loadNormalization(Object json, Map<String, NORMALIZATION> actions, NORMALIZATION legacyDefault) {
        String action = json instanceof JSONObject ? (String)((JSONObject) json).get("action") : null;
        NORMALIZATION n = action == null ? legacyDefault : actions.get(action);
        if (n == null) n = legacyDefault;
        JSONObject converted = new JSONObject();
        converted.put("action", n.name());
        if (json instanceof JSONObject && ((JSONObject) json).containsKey("params")) converted.put("params", ((JSONObject) json).get("params"));
        load(normCond, converted);
        normMode.setSelectedEnum(n);
    }

    void legacyInitSpotSegmenter(Map<String, Object> json) {
        secondMap.setSelectedEnum(SECOND_MAP.LAPLACIAN);
        contour.setSelectedEnum(CONTOUR.PROPAGATION);
        load(scale, json.get("Scale"));
        load(gaussScale, json.get("Smooth Scale"));
        load(scaleZRatio, json.get("Scale Z ratio"));
        load(planeByPlane, json.get("Laplacian Plane By Plane"));
        load(minSpotSize, json.get("Min. Spot Size"));
        load(laplacianThld, json.get("Seed Laplacian Threshold"));
        load(propagationThld, json.get("Propagation Threshold"));
        load(gaussianThld, json.get("Seed Threshold"));
        Map<String, NORMALIZATION> norm = new HashMap<>();
        norm.put(NORMALIZATION_MODE.NO_NORM.name(), NORMALIZATION.NONE);
        norm.put(NORMALIZATION_MODE.PER_CELL_CENTER.name(), NORMALIZATION.CENTER);
        norm.put(NORMALIZATION_MODE.PER_CELL_CENTER_SCALE.name(), NORMALIZATION.CENTER_SCALE);
        norm.put(NORMALIZATION_MODE.PER_FRAME_CENTER.name(), NORMALIZATION.CENTER); // dropped
        if (json.get("Intensity normalization") instanceof JSONObject && NORMALIZATION_MODE.PER_FRAME_CENTER.name().equals(((JSONObject) json.get("Intensity normalization")).get("action"))) logger.warn("SpotSegmenter: PER_FRAME_CENTER normalization is no longer available: converted to CENTER (per cell)");
        loadNormalization(json.get("Intensity normalization"), norm, NORMALIZATION.CENTER_SCALE); // configurations saved before the parameter: PER_CELL_CENTER_SCALE
        Object q = json.get("Quality Formula");
        String qs = q == null ? QUALITY_FORMULA.GL.name() : q.toString(); // configurations saved before the parameter: GL
        quality.setSelectedEnum(QUALITY_FORMULA.L.name().equals(qs) ? QUALITY.M : QUALITY_FORMULA.G.name().equals(qs) ? QUALITY.G : QUALITY.sqGM);
        seedMap.setSelectedEnum("GAUSSIAN".equals(json.get("Watershed Map")) ? SEED_MAP.GAUSSIAN : SEED_MAP.SECOND_MAP);
    }

    /** value of a ConstantValue thresholder, or NaN (other thresholders) */
    static double constantThreshold(Object json) {
        if (json instanceof Number) return ((Number) json).doubleValue();
        if (!(json instanceof JSONObject) || !"ConstantValue".equals(((JSONObject) json).get("pluginName"))) return Double.NaN;
        Object params = ((JSONObject) json).get("params");
        if (params instanceof JSONArray) {
            for (Object o : (JSONArray) params) {
                if (o instanceof JSONObject) {
                    for (Object v : ((JSONObject) o).values()) if (v instanceof Number) return ((Number) v).doubleValue();
                }
                if (o instanceof Number) return ((Number) o).doubleValue(); // array (not a map)
            }
        }
        return Double.NaN;
    }

    void loadThreshold(NumberParameter<?> target, Object json, double legacyDefault) {
        if (json == null) {
            target.setValue(legacyDefault);
            return;
        }
        double v = constantThreshold(json);
        if (Double.isNaN(v)) logger.warn("SpotSegmenter: the threshold {} of SpotSegmenterRS used the threshold method {}, which is no longer available: replaced by the value {}", target.getName(), json instanceof JSONObject ? ((JSONObject) json).get("pluginName") : json, target.getValue());
        else target.setValue(v);
    }

    void legacyInitRS(Map<String, Object> json) {
        secondMap.setSelectedEnum(SECOND_MAP.RADIAL_SYMMETRY);
        contour.setSelectedEnum(CONTOUR.GAUSSIAN_FIT);
        planeByPlane.setSelected(false);
        loadThreshold(rsThld, json.get("Radial Symmetry Threshold"), 0.3);
        loadThreshold(gaussianThld, json.get("Seed Threshold"), 3);
        load(radii, json.get("Radial Symmetry Radii"));
        if (json.containsKey("Radii Combination")) load(radiiCombination, json.get("Radii Combination"));
        else radiiCombination.setSelectedEnum(RADII_COMBINATION.SUM);
        load(gaussScale, json.containsKey("Smooth Scale") ? json.get("Smooth Scale") : json.get("Smooth globalScale"));
        Map<String, NORMALIZATION> norm = new HashMap<>();
        norm.put("NO_NORMALIZATION", NORMALIZATION.NONE);
        norm.put("PER_CELL_CENTER", NORMALIZATION.CENTER);
        norm.put("PER_CELL", NORMALIZATION.CENTER_SCALE);
        norm.put("GLOBAL", NORMALIZATION.CENTER_SCALE_WINDOW);
        loadNormalization(json.get("Intensity normalization"), norm, NORMALIZATION.CENTER_SCALE_WINDOW); // default of SpotSegmenterRS: GLOBAL
        slidingWindow.setValue(0);
        Object lm = json.get("Local Max Image");
        seedMap.setSelectedEnum(lm == null || "Gaussian".equals(lm) ? SEED_MAP.GAUSSIAN : SEED_MAP.SECOND_MAP);
        ScaleXYZParameter maxLocalRadius = new ScaleXYZParameter("Max local radius", 1.5, 1.5 * 3, false); // anisotropy of SpotSegmenterRS: ratio of its local max radius (seeds: local maxima of SpotSegmenter, within a radius equal to the scale)
        load(maxLocalRadius, json.get("Max local radius"));
        scaleZRatio.setValue(maxLocalRadius.getUseImageCalibration() ? 0 : maxLocalRadius.getScaleZ(1, 1) / maxLocalRadius.getScaleXY());
        load(typicalSigma, json.get("Typical sigma"));
        Object sigma = json.get("Sigma Filter");
        if (sigma instanceof Number) sigmaRange.setValue(((Number) sigma).doubleValue(), 1); // former max sigma
        else load(sigmaRange, sigma);
        load(minOverlap, json.get("Min Overlap %"));
        Object q = json.get("Quality Formula");
        String qs = q == null ? "sqGR" : q.toString(); // configurations saved before the parameter: sqGR
        switch (qs) {
            case "sqGR": quality.setSelectedEnum(QUALITY.sqGM); break;
            case "sqIR": quality.setSelectedEnum(QUALITY.sqIM); break;
            case "GR": quality.setSelectedEnum(QUALITY.GM); break;
            case "IR": quality.setSelectedEnum(QUALITY.IM); break;
            case "I": quality.setSelectedEnum(QUALITY.I); break;
            default: quality.setSelectedEnum(QUALITY.G);
        }
    }

    // optimization

    @Override
    public bacmman.plugins.SegmentationObjective getSegmentationObjective() {
        return new bacmman.plugins.plugins.optimization.SpotDetectionObjective(); // sensitivity / specificity relaxed by quality
    }

    @Override
    public bacmman.plugins.TrackingObjective getTrackingObjective() {
        return new bacmman.plugins.plugins.optimization.AOGMObjective().setMatching(bacmman.processing.tracking_evaluation.ObjectMatcher.MODE.CENTER_TO_CENTER, 3, false);
    }

    @Override
    public bacmman.plugins.SegmentationProblem getSegmentationProblem() {
        return new bacmman.plugins.plugins.optimization.SpotDetectionProblem();
    }

    // thresholds without range use the automatic range ([value / 4, value x 4], logarithmic); the propagation threshold is kept proportional to the seed threshold of the seed map
    @Override
    public List<bacmman.processing.optimization.OptimizationHint> getOptimizationHints() {
        NumberParameter<?> seedThld = SEED_MAP.GAUSSIAN.equals(seedMap.getSelectedEnum()) ? gaussianThld : isRadialSymmetry() ? rsThld : laplacianThld;
        double ratio = seedThld.getDoubleValue() != 0 ? propagationThld.getDoubleValue() / seedThld.getDoubleValue() : 1;
        return Arrays.asList(
                bacmman.processing.optimization.OptimizationHint.of(laplacianThld), // the Laplacian ignores offsets: automatic (logarithmic) range
                bacmman.processing.optimization.OptimizationHint.of(rsThld), // the radial symmetry map is only scaled (never offset): logarithmic
                NORMALIZATION.NONE.equals(normMode.getSelectedEnum()) ? bacmman.processing.optimization.OptimizationHint.aroundValue(gaussianThld, 4, -1, 1).log(false) : bacmman.processing.optimization.OptimizationHint.of(gaussianThld), // Gaussian of the raw intensity (arbitrary offset): linear range; otherwise 0 is the background level: automatic (logarithmic) range
                bacmman.processing.optimization.OptimizationHint.of(propagationThld).relativeTo(seedThld, ratio),
                bacmman.processing.optimization.OptimizationHint.of(quality),
                bacmman.processing.optimization.OptimizationHint.of(propagationFraction).range(0.2, 0.8),
                bacmman.processing.optimization.OptimizationHint.of(propagationLimit).tunable(false),
                bacmman.processing.optimization.OptimizationHint.of(minSpotSize).range(1, 50).log(true).selectedByDefault(false),
                bacmman.processing.optimization.OptimizationHint.of(gaussScale.getMin()).range(0.5, 2).influences(gaussianThld), // Min ≤ Max: validity of the scales
                bacmman.processing.optimization.OptimizationHint.of(gaussScale.getMax()).range(1, 4).influences(gaussianThld),
                bacmman.processing.optimization.OptimizationHint.of(scale.getMin()).range(1, 2).influences(laplacianThld),
                bacmman.processing.optimization.OptimizationHint.of(scale.getMax()).range(1, 4).influences(laplacianThld),
                bacmman.processing.optimization.OptimizationHint.of(radii.getMin()).range(1, 2).influences(rsThld),
                bacmman.processing.optimization.OptimizationHint.of(radii.getMax()).range(2, 3).influences(rsThld),
                bacmman.processing.optimization.OptimizationHint.of(typicalSigma).range(1, 4),
                bacmman.processing.optimization.OptimizationHint.of(minOverlap).selectedByDefault(false),
                bacmman.processing.optimization.OptimizationHint.of(seedMap).selectedByDefault(false),
                bacmman.processing.optimization.OptimizationHint.of(normMode).tunable(false), // changes the scale of the thresholds completely
                bacmman.processing.optimization.OptimizationHint.of(backgroundEstimation.getParameter().getActionableParameter()).tunable(false),
                bacmman.processing.optimization.OptimizationHint.of(secondMap).tunable(false), // changes the thresholds completely
                bacmman.processing.optimization.OptimizationHint.of(radiiCombination).tunable(false),
                bacmman.processing.optimization.OptimizationHint.of(contour).selectedByDefault(false),
                bacmman.processing.optimization.OptimizationHint.of(scaleNorm).tunable(false) // changes the scale of the thresholds completely
        );
    }
}
