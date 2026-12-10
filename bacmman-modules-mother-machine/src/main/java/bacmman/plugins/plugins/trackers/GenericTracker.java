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
package bacmman.plugins.plugins.trackers;

import bacmman.processing.linking.ObjectSelection.VECTOR_DIFFERENCE;
import bacmman.processing.linking.ObjectSelection.SECONDARY_REFERENCE;

import bacmman.configuration.parameters.*;
import bacmman.core.Core;
import bacmman.data_structure.*;
import bacmman.plugins.*;
import bacmman.processing.bacteria_spine.BacteriaSpineCoord;
import bacmman.processing.bacteria_spine.BacteriaSpineLocalizer;
import bacmman.measurement.MeasurementExtractor;
import bacmman.plugins.plugins.processing_pipeline.SegmentOnly;
import bacmman.processing.bacteria_spine.SpineOverlayDrawer;
import bacmman.processing.bacteria_spine.BacteriaSpineFactory;
import bacmman.image.ImageFloat;
import bacmman.image.ImageProperties;
import bacmman.image.Offset;
import bacmman.image.SimpleOffset;
import bacmman.ui.gui.image_interaction.OverlayDisplayer;
import java.awt.Color;
import java.util.function.Predicate;
import bacmman.utils.HashMapGetCreate;
import bacmman.utils.MultipleException;
import bacmman.utils.Utils;
import bacmman.utils.geom.Point;

import static bacmman.data_structure.SegmentedObjectUtils.getDivisionSiblings;

import java.util.*;

import org.jgrapht.graph.DefaultWeightedEdge;
import bacmman.plugins.plugins.segmenters.SpotSegmenter;
import bacmman.plugins.plugins.segmenters.BackgroundEstimation;
import bacmman.plugins.plugins.trackers.nested_spot_tracker.SpotFeatures;
import bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable;
import bacmman.plugins.plugins.trackers.nested_spot_tracker.DistanceComputationParameters;
import bacmman.plugins.plugins.trackers.nested_spot_tracker.NestedSpot;
import bacmman.plugins.plugins.trackers.nested_spot_tracker.SpotQuality;
import bacmman.plugins.plugins.trackers.nested_spot_tracker.post_processing.MutationTrackPostProcessing;
import bacmman.processing.matching.LAPLinker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 *
 * @author Jean Ollion
 */
public class DistanceTracker implements bacmman.plugins.Tracker, TestableProcessingPlugin, Hint, HintSimple, bacmman.plugins.OptimizationObjectiveProvider, bacmman.plugins.AnnotationReviewProvider, bacmman.plugins.Optimizable, bacmman.plugins.ObjectSelectingTracker, bacmman.plugins.DefaultDataset {
    final static Logger logger = LoggerFactory.getLogger(DistanceTracker.class);
    private static final String CONF_HINT = "<br /><br /><b>Checking the configuration</b><br />In test mode, select exactly two spots and choose <em>Display Spot Projection</em> from the right-click menu: the first spot projected into the bacterium of the second spot is shown in orange (and the second spot projected back into the bacterium of the first spot), and the distances are written in the console (projection only, with rotation correction, with gap penalty, and the linking distance compared to the thresholds). <em>Display Spine</em> also opens the spines of the two bacteria.<br />The test image <em>Bacteria Spines</em> (contour, width directions, center line and first pole) shows the spine computed for each bacterium";
    public static String calibrationTT = "<br />Unit: µm if <em>Use calibrated distance</em> is set (check that the image calibration is correct, or set it manually in the parameters of the position: see <a href='https://github.com/jeanollion/bacmman/wiki/Image-Import#Image-calibration'>Image calibration on bacmman's wiki</a>), pixels otherwise";

    ParentObjectClassParameter compartmentStructure = new ParentObjectClassParameter("Bacteria Object Class", -1, -1, false, false).setEmphasized(true).setHint("Object class of the bacteria that contain the spots. A spot can only be linked to spots of the same bacterium lineage.<br />Each spot is assigned to the bacterium it overlaps the most; a spot that overlaps no bacterium is assigned to the bacterium whose contour is the closest. Two spots can only be linked if their bacteria belong to the same track, or to tracks connected by divisions. The shape of each bacterium (its spine, see the help of the tracker) is used to correct distances for the growth and motion of the bacteria");
    public enum DISTANCE {BACTERIA_SPINE, EUCLIDEAN}
    EnumChoiceParameter<DISTANCE> distance = new EnumChoiceParameter<>("Distance", DISTANCE.values(), DISTANCE.BACTERIA_SPINE).setEmphasized(true).setHint("Distance between two spots of different frames:<ul><li>BACTERIA_SPINE: distance corrected for the motion and the growth of the bacteria: spot positions are expressed in the coordinate system of the spine of their bacterium (see the help of the tracker)</li><li>EUCLIDEAN: distance between the spot centers</li></ul>In both cases, spots can only be linked if they are in the same bacterium lineage (including across divisions)");
    EnumChoiceParameter<BacteriaSpineLocalizer.PROJECTION> projectionType = new EnumChoiceParameter<>("Bacteria Growth Mode", BacteriaSpineLocalizer.PROJECTION.values(), BacteriaSpineLocalizer.PROJECTION.PROPORTIONAL).setHint("How the spots are assumed to move when their bacterium grows. Choose it according to where the bacteria grow:<ul><li>"+ BacteriaSpineLocalizer.PROJECTION.PROPORTIONAL+": growth is uniform along the bacterium: a spot keeps its relative position between the poles (e.g. at 30% of the length)</li><li>"+ BacteriaSpineLocalizer.PROJECTION.NEAREST_POLE+": growth happens at mid-cell (<em>midcell expansion</em>): a spot keeps its distance to its nearest pole</li><li>"+ BacteriaSpineLocalizer.PROJECTION.IDENTITY+": no growth correction: a spot keeps its distance to the first pole</li></ul>Technical: the rule is applied to the curvilinear coordinate (distance along the spine), from frame to frame along the lineage. At a division, the two daughter bacteria are considered end to end as a single bacterium (sum of their spine lengths): the coordinate is computed in this virtual bacterium, then expressed in the daughter that contains it");
    BooleanParameter projectOnSameSide = new BooleanParameter("Correct Rotation", true).setHint("Ignores on which side of the bacterium a spot is when computing distances. Bacteria can rotate around their long axis, which makes a spot seem to jump from one side to the other; set this option so that such jumps do not prevent linking.<br />If the first spot is more than 1 pixel away from the spine and the second spot is on the other side, the second spot is mirrored to the same side of the spine before the distance is computed. In 3D, the second spot is rotated around the spine to the same angle as the first spot, keeping its distance to the spine");
    EnumChoiceParameter<BacteriaSpineLocalizer.DISTANCE> distanceMode = new EnumChoiceParameter<>("Distance Direction", BacteriaSpineLocalizer.DISTANCE.values(), BacteriaSpineLocalizer.DISTANCE.FORWARD).setHint("Which of the two spots is moved into the bacterium of the other one to measure their distance. "+BacteriaSpineLocalizer.DISTANCE.FORWARD+" is the usual choice; the other modes can be tried when projections into one direction are not reliable (e.g. one of the bacteria is badly segmented).<ul><li>"+BacteriaSpineLocalizer.DISTANCE.FORWARD+": the spot at frame F is projected into the bacterium of the spot at frame F+N</li><li>"+BacteriaSpineLocalizer.DISTANCE.BACKWARD+": the spot at frame F+N is projected back into the bacterium of the spot at frame F</li><li>"+BacteriaSpineLocalizer.DISTANCE.AVERAGE+": average of the forward and backward distances. Spots cannot be linked if one of the two distances cannot be computed</li></ul>Technical: the spine coordinate is carried frame by frame along the lineage (forward or backward, taking divisions into account, see <em>Bacteria Growth Mode</em>), then converted to a position in the destination bacterium, where the euclidean distance is measured");
    EnumChoiceParameter<BacteriaSpineLocalizer.COORDINATES_3D> coordinates3D = BacteriaSpineLocalizer.getCoordinates3DParameter("3D Coordinate System", false);
    ConditionalParameter<DISTANCE> distanceCond = new ConditionalParameter<>(distance).setActionParameters(DISTANCE.BACTERIA_SPINE, compartmentStructure, projectionType, projectOnSameSide, distanceMode, coordinates3D);
    BooleanParameter calibration = new BooleanParameter("Use calibrated distance", true).setHint("Unit of the distance parameters: µm if set (using the calibration of the images), pixels otherwise.<br />Applies to the <em>Distance Scale</em> of the linking algorithm");
    /** @return ILPLinker if it is installed (module bacmman-ilp), LAPLinker otherwise */
    public static String defaultLinker() {
        try {
            Class.forName("bacmman.plugins.plugins.linkers.ILPLinker", false, DistanceTracker.class.getClassLoader());
            return "ILPLinker";
        } catch (ClassNotFoundException | LinkageError e) {
            return "LAPLinker";
        }
    }
    PluginParameter<bacmman.plugins.Linker> linker = new PluginParameter<>("Linking Algorithm", bacmman.plugins.Linker.class, defaultLinker(), false).addNewInstanceConfiguration(l -> configureLinker(l)).setEmphasized(true).setHint("Algorithm that chooses the links between spots, using the distance of this tracker.<ul><li>ILPLinker (default when installed): chooses all the links of the movie at once (best overall set of tracks); can also decide which uncertain spots are kept (<em>Object Selection</em>), use a model of the probability of each link (<em>Link Model</em>), and favor tracks of a typical length (<em>Track Length</em>; for spots in bacteria, set <em>Length Borders</em> to OBJECT_CLASS with the bacteria, so that tracks cut by a division or by the start / end of a bacterium are not penalized)</li><li>LAPLinker: links frame by frame, then closes gaps; with a selection, uncertain spots are kept only if they are linked to reliable spots</li></ul>Technical: distances of the linking algorithm are in the unit of this tracker (see <em>Use calibrated distance</em>)");
    Parameter[] parameters = new Parameter[]{distanceCond, calibration, linker};

    static String toolTipSimple = "<b>Tracker for spots inside bacteria</b><br />" +
            "Follows spots (e.g. fluorescent foci) over time inside bacteria that are already segmented and tracked. Spots are only linked within the same bacterium lineage (a spot can follow its bacterium through divisions). Distances are measured in the bacterium: a spot that is just carried along by the growth or the motion of its bacterium is not considered as moving (see <em>Distance</em> and the description below)." +
            "<br /><b>How to use it</b><ul>" +
            "<li>Set <em>Bacteria Object Class</em> (the bacteria that contain the spots)</li>" +
            "<li>In the <em>Linking Algorithm</em> (ILPLinker by default), set the <em>Distance Scale</em>: typical distance a spot moves between two frames (in µm); the other distances are multiples of it</li>" +
            "<li>To remove false spots (e.g. noise) while keeping faint true ones, set <em>Object Selection</em> in the linking algorithm: a spot is kept if it is reliable, or if it fits well in a track. With PROBABILITY_MODEL, a model of spot features (LogisticSpotModel) gives the probability that each spot is true: it is provided fitted on reference data, and can be fitted on your curated data</li>" +
            "<li>Parameters and models can be adjusted automatically on curated data (Parameter Tuning tab); models can also be fitted on the default dataset provided with the tracker (right-click on a model)</li></ul>" +
            "Bacteria should be regular objects (no holes, more than 2 pixels thick); if needed, regularize them (e.g. binary close and fill holes)." +
            "<br /><br /><b>Technical</b><br />The linking algorithm defines which spots can be linked (distance scale, maximal distances, maximal gap, splits / merges), the costs of the links and the optional <em>Object Selection</em>: which spots are kept, from their quality (given by the segmenter, or computed by the tracker) or from the calibrated log-odds given by a spot model (logistic model of spot features computed by the tracker, or a neural network). With a link model, the tracker also computes the features of the candidate links (distance in units of the distance scale, number of missing frames, log-odds of the two spots...). Spots are selected with the processing pipelines SegmentAndTrack and SegmentThenTrack.";
    static String corrDesc = "<br /><br /><b>Correction of bacteria motion and growth</b><br />Between two frames, a spot moves because of: <ol><li>its own motion within the bacterium</li><li>the motion of the bacterium, e.g. when it is pushed along the microchannel by the growth of the bacteria closer to the dead-end</li><li>the growth of the bacterium</li></ol>To keep only the first one, spot positions are expressed in a coordinate system attached to the bacterium: its <em>spine</em>." +
            "<br /><br /><b>Spine coordinates</b><br />The spine is the center line of the bacterium, from one pole to the other. A position is described by its curvilinear coordinate (distance along the spine from the first pole) and its radial coordinate (signed distance to the spine, perpendicular to it). The spine length (distance between the poles along the spine) is larger than the straight distance between the poles when the bacterium is curved." +
            "<br /><br /><b>Distance between two spots</b><br />To compare a spot at frame F with a spot at frame F+N, the spine coordinate of the first spot is carried frame by frame along the lineage of its bacterium, adjusted for growth (see <em>Bacteria Growth Mode</em>) and for divisions, then converted back into a position in the bacterium of the second spot. The distance is the euclidean distance between this projected position and the second spot (or the reverse projection, see <em>Distance Direction</em>), optionally ignoring the side of the spine (<em>Correct Rotation</em>)." +
            "<br /><br /><b>Spine computation</b><br />The mask of the bacterium is regularized (binary opening of radius 1 pixel, then closing of radius 3 pixels) and its contour is smoothed (gaussian smoothing of scale 3 pixels with a correction of the shrinkage, so that bacteria are not shortened, and a lighter smoothing of scale 1.5 pixels near the poles). The center line follows the skeleton of the mask; at each end it is extended in a straight line until the contour, perpendicular to the average width direction of the last skeleton points: the end of this extension is the pole. The first pole is the end closest to the top-left corner of the image (smallest x + y; in 3D smallest x + y + z, with z in the same unit as x and y)." +
            "<br /><br /><b>3D images</b><br />Two coordinate systems are available (see <em>3D Coordinate System</em>). With the 3D spine, the center line is a 3D line traced inside the bacterium; its z coordinate is smoothed at a scale proportional to the z step (z is usually sampled more coarsely than x and y), the width is measured on the contours of the z-slices, and positions are described by the curvilinear coordinate and two coordinates in the plane perpendicular to the spine, defined by a frame that does not rotate around the spine. With the 2.5D system, the spine is computed in 2D on the projection of the bacterium in the XY plane, and the height of a position is measured relative to the mid-plane of the bacterium. In both cases distances are computed in 3D, using the calibration in z." + BacteriaSpineLocalizer.EXPERIMENTAL_3D;
    static String acknwoledge = "<br /><br />ILPLinker: global linking by integer linear programming (OR-Tools CP-SAT), as in motile (Malin-Mayor, Lambert et al.). LAPLinker is based on TrackMate's implementation (<a href='https://imagej.net/TrackMate'>https://imagej.net/TrackMate</a>) of u-track software (<a href='https://www.utsouthwestern.edu/labs/jaqaman/software/'>https://www.utsouthwestern.edu/labs/jaqaman/software/</a>)";

    @Override
    public String getSimpleHintText() {
        return toolTipSimple+ acknwoledge;
    }

    @Override
    public String getHintText() {
        return toolTipSimple + corrDesc + CONF_HINT + acknwoledge;
    }


    public DistanceTracker setCompartimentStructure(int compartimentStructureIdx) {
        this.compartmentStructure.setSelectedClassIdx(compartimentStructureIdx);
        return this;
    }
    /**
     * Sets a numerical or choice parameter of the linking algorithm (or of its object selection), by name
     */
    public DistanceTracker setLinkerParameter(String name, Object value) {
        setByName(linker, name, value);
        return this;
    }

    static boolean setByName(Parameter root, String name, Object value) {
        if (name.equals(root.getName())) {
            if (root instanceof NumberParameter && value instanceof Number) {((NumberParameter<?>) root).setValue((Number) value); return true;}
            if (root instanceof BooleanParameter && value instanceof Boolean) {((BooleanParameter) root).setSelected((Boolean) value); return true;}
            if (root instanceof AbstractChoiceParameter && value != null) {((AbstractChoiceParameter<?, ?>) root).setSelectedItem(value.toString()); return true;}
        }
        if (root instanceof ContainerParameter) {
            boolean res = false;
            for (Object c : ((ContainerParameter<?, ?>) root).getChildren()) res |= setByName((Parameter) c, name, value);
            return res;
        }
        return false;
    }

    public DistanceTracker setLinker(bacmman.plugins.Linker l) {
        linker.setPlugin(l);
        return this;
    }

    /**
     * Linking settings of the linking algorithm (maximal distances in the unit of the spot distance, maximal gap, splits / merges, quality threshold)
     */
    bacmman.processing.linking.LinkingProblem<NestedSpot> linkingSettings(bacmman.plugins.Linker l, List<SegmentedObject> parentTrack) {
        bacmman.processing.linking.LinkingProblem<NestedSpot> settings = new bacmman.processing.linking.LinkingProblem<NestedSpot>(new bacmman.processing.matching.GraphObjectMapper.GraphObjectMapperImpl<>(), (a, b) -> 0.).setDistanceUnit(distanceUnit(parentTrack));
        l.configure(settings);
        return settings;
    }

    /**
     * @return size of the distance unit of the parameters (µm, or pixel size if distances are not calibrated): spot distances are in µm
     */
    double distanceUnit(List<SegmentedObject> parentTrack) {
        return calibration.getSelected() ? 1 : parentTrack.get(0).getScaleXY();
    }

    /**
     * Links (and selects, if the linking algorithm selects objects) spots that have been filtered (see {@link #filterSpots})
     */
    public void trackSegmented(int structureIdx, List<SegmentedObject> parentTrack, SegmentedObjectFactory factory, TrackLinkEditor editor) {
        bacmman.processing.linking.LinkingProblem<NestedSpot> settings = linkingSettings(linker.instantiatePlugin(), parentTrack);
        track(structureIdx, parentTrack, selection().selectsObjects(), settings.allowSplit(), settings.allowMerge(), factory, editor);
    }

    /**
     * Tracking with object selection of spots segmented by another plugin (e.g. SegmentThenTrack): the quality of the spots is computed if needed and spots below the minimal quality are removed, as in {@link #segment}, then spots are linked and selected
     */
    @Override
    public void trackAndSelect(int structureIdx, List<SegmentedObject> parentTrack, SegmentedObjectFactory factory, TrackLinkEditor editor) {
        filterSpots(structureIdx, parentTrack, factory);
        trackSegmented(structureIdx, parentTrack, factory, editor);
    }


    /**
     * Computes the quality of the spots if needed (see <em>Compute Spot Quality</em>) and removes the spots below the minimal quality of the object selection (unless they are scored later by a probability model, or can be secondary spots)
     */
    public void filterSpots(int structureIdx, List<SegmentedObject> parentTrack, SegmentedObjectFactory factory) {
        long t0 = System.currentTimeMillis();
        int compartmentIdx = compartmentIdx();
        bacmman.plugins.ObjectQualityComputation qc = selection().getQualityComputation();
        int nQuality = qc == null ? 0 : qc.computeQuality(parentTrack, structureIdx, s -> getContainingBacteria(s, compartmentIdx));
        long t1= System.currentTimeMillis();
        if (nQuality>0) logger.debug("spot quality computed by the tracker for {} spots in {}ms", nQuality, t1-t0);
        double minSpotQuality = effectiveMinSpotQuality();
        for (SegmentedObject p : parentTrack) {
            Stream<SegmentedObject> children = p.getChildren(structureIdx);
            if (children == null) continue;
            List<SegmentedObject> toRemove = children.filter(o -> o.getRegion().getQuality() < minSpotQuality).collect(Collectors.toList()); // collect before removal: children stream may be backed by the list of children
            if (!toRemove.isEmpty()) {
                factory.removeFromParent(toRemove.toArray(new SegmentedObject[0]));
                factory.relabelChildren(p);
            }
        }
    }

    /**
     * @return minimal quality of the spots kept by the segmentation step: with secondary spots, all spots are kept (secondary spots are chosen before linking, see {@link #secondaryMinQuality})
     */
    double effectiveMinSpotQuality() {
        bacmman.processing.linking.ObjectSelection sel = selection();
        return !sel.selectsObjects() || !bacmman.processing.linking.ObjectSelection.SECONDARY.NONE.equals(sel.getSecondary()) || sel.getModel() != null ? Double.NEGATIVE_INFINITY : sel.getMinScore(); // the minimal quality is then applied before linking (secondary spots, or quality given by the probability model)
    }

    public static final String SEGMENTER_QUALITY = "Segmenter Quality";
    public static final String[] TEMPORAL_FEATURES = {"has previous", "previous G median", "previous distance", "has next", "next G median", "next distance"};

    /**
     * @return names of the features of the spot probability model: intensity features (see {@link SpotFeatures}) then, if <em>Temporal Features</em> is selected, temporal features. No position feature: the segmenter quality is not a feature either, since the model replaces it
     */
    public String[] featureNames() {
        return featureConfig().featureNames();
    }

    static double segmenterQuality(SegmentedObject o) {
        Object q = o.getAttribute(SEGMENTER_QUALITY);
        return q instanceof Number ? ((Number) q).doubleValue() : o.getRegion().getQuality();
    }

    /**
     * Features of the spots of {@param parentTrack} used by the spot probability model (see {@link #featureNames()}): intensity features normalized by the background of the bacterium ({@link SpotFeatures}),
     * and, if <em>Temporal Features</em> is selected, for the previous (resp. next) frame: whether a spot can be linked (within the maximal linking distance between successive frames, with the distance of this tracker), the highest normalized median gaussian value of these spots and the distance to the closest spot relative to the maximal distance (capped at 3)
     */
    public Map<SegmentedObject, double[]> spotFeatures(int structureIdx, List<SegmentedObject> parentTrack) {
        SpotContext ctx = prepare(structureIdx, parentTrack, true);
        return spotFeatures(structureIdx, parentTrack, ctx);
    }

    Map<SegmentedObject, double[]> spotFeatures(int structureIdx, List<SegmentedObject> parentTrack, SpotContext ctx) {
        Map<SegmentedObject, double[]> res = new HashMap<>();
        Map<Integer, List<SegmentedObject>> byFrame = new HashMap<>();
        Map<SegmentedObject, NestedSpot> spots = new HashMap<>();
        boolean includeLQ = ctx.distParams.includeLQ;
        ctx.distParams.includeLQ = true;
        SpotFeatures.Config config = featureConfig().getFeatureConfig();
        boolean temporal = featureConfig().temporalFeatures();
        List<String> intensityNames = Arrays.asList(SpotFeatures.featureNames(config));
        int nI = intensityNames.size(), nF = nI + (temporal ? TEMPORAL_FEATURES.length : 0);
        int brightness = intensityNames.indexOf(SpotFeatures.brightness(config)); // brightness of the spots of the previous / next frames
        for (SegmentedObject p : parentTrack) {
            Stream<SegmentedObject> cs = p.getChildren(structureIdx);
            if (cs == null) continue;
            List<SegmentedObject> children = cs.collect(Collectors.toList());
            if (children.isEmpty()) continue;
            byFrame.put(p.getFrame(), children);
            List<Region> regions = children.stream().map(SegmentedObject::getRegion).collect(Collectors.toList());
            double[][] fi = SpotFeatures.intensityFeatures(p.getPreFilteredImage(structureIdx), regions, r -> ctx.mutationMapParentBacteria.get(r), p, config);
            for (int i = 0; i < children.size(); ++i) {
                SegmentedObject o = children.get(i);
                double[] f = new double[nF];
                System.arraycopy(fi[i], 0, f, 0, nI);
                res.put(o, f);
                NestedSpot sp = ctx.toSpot(o.getRegion());
                if (sp != null) spots.put(o, sp);
            }
        }
        double maxD = ctx.maxLinkingDistance;
        boolean scaled = !Double.isNaN(ctx.distanceScale);
        double unit = scaled ? ctx.distanceScale : maxD, cap = scaled ? TEMPORAL_DISTANCE_CAP / DEFAULT_MODEL_DISTANCE_SCALE : TEMPORAL_DISTANCE_CAP;
        if (temporal) for (Map.Entry<Integer, List<SegmentedObject>> e : byFrame.entrySet()) {
            for (SegmentedObject o : e.getValue()) {
                double[] f = res.get(o);
                NestedSpot so = spots.get(o);
                for (int dir = 0; dir < 2; ++dir) {
                    int off = nI + 3 * dir;
                    List<SegmentedObject> other = byFrame.get(e.getKey() + (dir == 0 ? -1 : 1));
                    double bestQ = Double.NaN, minD = Double.POSITIVE_INFINITY;
                    if (so != null && other != null) for (SegmentedObject t : other) {
                        NestedSpot st = spots.get(t);
                        if (st == null) continue;
                        double d = Math.sqrt(dir == 0 ? st.squareDistanceTo(so) : so.squareDistanceTo(st));
                        if (!Double.isFinite(d)) continue;
                        minD = Math.min(minD, d);
                        if (d <= maxD) {
                            double q = res.get(t)[brightness];
                            if (Double.isNaN(bestQ) || q > bestQ) bestQ = q;
                        }
                    }
                    f[off] = Double.isNaN(bestQ) ? 0 : 1;
                    f[off + 1] = bestQ; // NaN if none: replaced by the training mean, see has previous / next
                    f[off + 2] = Double.isFinite(minD) && unit > 0 ? Math.min(cap, minD / unit) : cap;
                }
            }
        }
        ctx.distParams.includeLQ = includeLQ;
        return res;
    }

    /** spot vector: features of a spot compared between the two spots of a link (DISTANCE_PROBABILITY_VECTOR) */
    static final String[] SPOT_VECTOR = {"G median", "L median", "G max", "log size"};

    /** @return names of the spot features of the hand-crafted spot vector for the current settings (reference values, with their scales) */
    String[] spotVector() {
        SpotFeatures.Config c = featureConfig().getFeatureConfig();
        return new String[]{SpotFeatures.gMedian(c.gaussianScale), SpotFeatures.lMedian(c.laplacianScale), SpotFeatures.gMax(c.gaussianScale), SpotFeatures.LOG_SIZE};
    }
    static final int[] SPOT_VECTOR_IDX = {0, 1, 2, 3}; // first features with both transforms (gaussian and laplacian, see SpotFeatures): the hand-crafted vector requires them
    static final int G_MEDIAN = 0;

    public static String[] linkFeatureNames(LINK_FEATURE_SET set) {
        return linkFeatureNames(set, VECTOR_DIFFERENCE.PER_COMPONENT, SPOT_VECTOR);
    }

    /**
     * @param vectorNames names of the components of the spot vector (PER_COMPONENT)
     */
    public static String[] linkFeatureNames(LINK_FEATURE_SET set, VECTOR_DIFFERENCE vectorDifference, String[] vectorNames) {
        List<String> res = new ArrayList<>(Arrays.asList("distance", "distance^2", "gap"));
        switch (set) {
            case DISTANCE_BRIGHTNESS: res.addAll(Arrays.asList("source G median", "target G median", "min G median")); break;
            case DISTANCE_PROBABILITY_VECTOR:
                res.addAll(Arrays.asList("source log-odds", "target log-odds", "min log-odds"));
                if (VECTOR_DIFFERENCE.NORM.equals(vectorDifference)) res.addAll(Arrays.asList("|delta vector|", "|delta vector|^2"));
                else for (String v : vectorNames) res.add("|delta " + v + "|");
                break;
            case DISTANCE_PROBABILITY: res.addAll(Arrays.asList("source log-odds", "target log-odds", "min log-odds")); break;
            default: break;
        }
        return res.toArray(new String[0]);
    }

    public String[] linkFeatureNames() {
        return linkFeatureNames(dnnModelOn() ? Math.max(0, lastVectorDimension) : -1);
    }

    /** dimension of the vectors of the spot model plugin at its last prediction (-1 if none) */
    int lastVectorDimension = -1;

    /**
     * @param vectorDim dimension of the spot vector of the spot model plugin, -1 for the hand-crafted spot vector (see {@link #SPOT_VECTOR})
     */
    String[] linkFeatureNames(int vectorDim) {
        return linkFeatureNames(linkFeatureSet(), vectorDim);
    }

    /** @param set link features (e.g. of a link model that is not the current one) */
    String[] linkFeatureNames(LINK_FEATURE_SET set, int vectorDim) {
        if (vectorDim < 0 && set == linkFeatureSet()) {
            double[][][] proj = vectorProjection();
            if (proj != null) vectorDim = proj[2].length;
        }
        String[] vn = vectorDim < 0 ? spotVector() : java.util.stream.IntStream.range(0, vectorDim).mapToObj(i -> "v" + i).toArray(String[]::new);
        return linkFeatureNames(set, vectorDifference(), vn);
    }

    /** @return learned projection of the spot features {mean (1 x F), sd (1 x F), W (D x F)}, null if not set or not used */
    double[][][] vectorProjection() {
        if (!LINK_FEATURE_SET.DISTANCE_PROBABILITY_VECTOR.equals(linkFeatureSet()) || dnnModelOn()) return null;
        String json = selection().getVectorProjectionJSON();
        if (json == null || json.trim().isEmpty()) return null;
        try {
            org.json.simple.JSONObject o = (org.json.simple.JSONObject) new org.json.simple.parser.JSONParser().parse(json);
            java.util.function.Function<Object, double[]> arr = a -> ((List<?>) a).stream().mapToDouble(v -> ((Number) v).doubleValue()).toArray();
            double[] mean = arr.apply(o.get("mean")), sd = arr.apply(o.get("sd"));
            double[][] W = ((List<?>) o.get("W")).stream().map(arr).toArray(double[][]::new);
            if (mean.length != featureNames().length) throw new IllegalArgumentException("Spot vector projection: " + mean.length + " features, expected " + featureNames().length);
            return new double[][][]{{mean}, {sd}, W};
        } catch (org.json.simple.parser.ParseException e) {
            throw new IllegalArgumentException("Spot vector projection: invalid JSON", e);
        }
    }

    /** v = W (f - mean) / sd, NaN features set to 0 */
    static double[] project(double[][][] proj, double[] f) {
        double[] mean = proj[0][0], sd = proj[1][0];
        double[][] W = proj[2];
        double[] v = new double[W.length];
        for (int k = 0; k < W.length; ++k) {
            double s = 0;
            for (int j = 0; j < f.length; ++j) {
                double z = (f[j] - mean[j]) / sd[j];
                if (Double.isFinite(z)) s += W[k][j] * z;
            }
            v[k] = s;
        }
        return v;
    }

    public static String vectorProjectionToJSON(double[] mean, double[] sd, double[][] W) {
        org.json.simple.JSONObject o = new org.json.simple.JSONObject();
        o.put("mean", bacmman.utils.JSONUtils.toJSONArray(mean));
        o.put("sd", bacmman.utils.JSONUtils.toJSONArray(sd));
        org.json.simple.JSONArray w = new org.json.simple.JSONArray();
        for (double[] r : W) w.add(bacmman.utils.JSONUtils.toJSONArray(r));
        o.put("W", w);
        return o.toJSONString();
    }

    /** hand-crafted spot vector (see {@link #SPOT_VECTOR}) from the spot features */
    static double[] handCraftedVector(double[] f) {
        if (f == null) return null;
        double[] v = new double[SPOT_VECTOR_IDX.length];
        for (int i = 0; i < v.length; ++i) v[i] = f[SPOT_VECTOR_IDX[i]];
        return v;
    }

    /**
     * @param fa features of the source spot (see {@link #featureNames()})
     * @param la log-odds of the source spot (spot probability model), NaN if none
     */
    static double[] linkFeatures(NestedSpot a, NestedSpot b, double[] fa, double[] fb, double la, double lb, double maxD, LINK_FEATURE_SET set) {
        return linkFeatures(a, b, fa, fb, la, lb, handCraftedVector(fa), handCraftedVector(fb), maxD, set, VECTOR_DIFFERENCE.PER_COMPONENT);
    }

    /**
     * @param fa features of the source spot (see {@link #featureNames()}), used by DISTANCE_BRIGHTNESS
     * @param la log-odds of the source spot (spot probability model), NaN if none
     * @param va vector of the source spot (DISTANCE_PROBABILITY_VECTOR)
     */
    static double[] linkFeatures(NestedSpot a, NestedSpot b, double[] fa, double[] fb, double la, double lb, double[] va, double[] vb, double maxD, LINK_FEATURE_SET set, VECTOR_DIFFERENCE vectorDifference) {
        double d = Math.sqrt(a.squareDistanceTo(b)) / (maxD > 0 ? maxD : 1);
        double[] base = {d, d * d, b.getFrame() - a.getFrame() - 1};
        switch (set) {
            case DISTANCE_BRIGHTNESS: return new double[]{d, d * d, base[2], fa[G_MEDIAN], fb[G_MEDIAN], Math.min(fa[G_MEDIAN], fb[G_MEDIAN])};
            case DISTANCE_PROBABILITY: return new double[]{d, d * d, base[2], la, lb, Math.min(la, lb)};
            case DISTANCE_PROBABILITY_VECTOR: {
                boolean norm = VECTOR_DIFFERENCE.NORM.equals(vectorDifference);
                int nv = norm ? 2 : (va != null ? va.length : (vb != null ? vb.length : 0));
                double[] r = new double[6 + nv];
                r[0] = d; r[1] = d * d; r[2] = base[2]; r[3] = la; r[4] = lb; r[5] = Math.min(la, lb);
                if (va == null || vb == null) Arrays.fill(r, 6, r.length, Double.NaN); // no vector: NaN (replaced by the training mean)
                else if (norm) {
                    double n2 = 0;
                    for (int i = 0; i < va.length; ++i) n2 += Math.pow(va[i] - vb[i], 2);
                    r[6] = Math.sqrt(n2);
                    r[7] = n2;
                } else for (int i = 0; i < va.length; ++i) r[6 + i] = Math.abs(va[i] - vb[i]);
                return r;
            }
            default: return base;
        }
    }

    /**
     * Log-odds and vector of each spot used by the link features: spot model plugin if set, otherwise logistic spot model (log-odds) and hand-crafted vector
     * @param sf hand-crafted features (see {@link #spotFeatures}), can be null with the spot model plugin
     * @param predictions predictions of the spot model plugin (null if not set)
     * @return {log-odds map, vector map} by region
     */
    Map<Region, double[]>[] linkScores(Map<SegmentedObject, double[]> sf, Map<SegmentedObject, bacmman.plugins.SpotProbabilityModel.Prediction> predictions) {
        Map<Region, double[]> logOdds = new HashMap<>(), vectors = new HashMap<>();
        if (predictions != null) {
            predictions.forEach((o, p) -> {
                logOdds.put(o.getRegion(), new double[]{p.logOdds});
                if (p.vector != null) vectors.put(o.getRegion(), p.vector);
            });
        } else if (sf != null) {
            bacmman.processing.optimization.LogisticModel sm = linkModelNeedsSpotModel() ? spotModel() : spotModelIfFitted(); // the log-odds are only needed by the link features that use them
            double[][][] proj = vectorProjection();
            sf.forEach((o, f) -> {
                if (sm != null) logOdds.put(o.getRegion(), new double[]{sm.logit(f)});
                vectors.put(o.getRegion(), proj == null ? handCraftedVector(f) : project(proj, f));
            });
        }
        return new Map[]{logOdds, vectors};
    }

    /**
     * @return predictions of the spot model plugin for the spots of {@param parentTrack} (null if not set). Models with temporal inputs and no projection use the spine projection of this tracker
     */
    public Map<SegmentedObject, bacmman.plugins.SpotProbabilityModel.Prediction> spotModelPredictions(int structureIdx, List<SegmentedObject> parentTrack) {
        if (!dnnModelOn()) return null;
        bacmman.plugins.SpotProbabilityModel m = selection().getModel();
        if (m == null) throw new IllegalArgumentException("Spot model plugin: no model set");
        bacmman.plugins.SpotPositionProjection proj = compartmentIdx() < 0 ? null : new bacmman.plugins.plugins.spot_projection.BacteriaSpineProjection(compartmentIdx(), projectionType.getSelectedEnum(), coordinates3D.getSelectedEnum()); // euclidean distance: no spine projection
        Map<SegmentedObject, bacmman.plugins.SpotProbabilityModel.Prediction> res = m.predict(structureIdx, parentTrack, proj);
        lastVectorDimension = m.vectorDimension();
        return res;
    }

    /**
     * Quality of each spot replaced by the log-odds of the spot model plugin (the segmenter quality is kept as attribute {@link #SEGMENTER_QUALITY})
     */
    static void applySpotModelPlugin(Map<SegmentedObject, bacmman.plugins.SpotProbabilityModel.Prediction> predictions) {
        if (predictions == null) return;
        predictions.forEach((o, p) -> {
            if (o.getAttribute(SEGMENTER_QUALITY) == null) o.setAttribute(SEGMENTER_QUALITY, o.getRegion().getQuality());
            o.getRegion().setQuality(p.logOdds);
        });
    }

    /**
     * @return JSON of a default model (resource of this class, fitted on curated data, see DefaultSpotLinkModels in the tests), null if none
     */
    static String defaultModel(String resource) {
        try (java.io.InputStream in = DistanceTracker.class.getResourceAsStream("nested_spot_tracker/" + resource)) {
            if (in == null) return null;
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            return null;
        }
    }

    /** distance scale (µm) at which the default models are equivalent to the models fitted with a maximal frame-to-frame linking distance of 1 µm (distance features relative to it): median displacement of the true links between successive frames of the curated data */
    public static final double DEFAULT_MODEL_DISTANCE_SCALE = 0.19; // median 0.187 µm (fluo160428) and 0.190 µm (fluo151127), 90%: 0.37 µm, 99%: 0.60 µm
    /** cap of the distance to the closest spot of the previous / next frame (temporal spot features), in units of the maximal frame-to-frame distance (no distance scale) or in µm (distance scale, in units of the scale: this value / the default model scale) */
    static final double TEMPORAL_DISTANCE_CAP = 3;
    static final Map<String, Integer> DISTANCE_FEATURES = new HashMap<String, Integer>() {{
        put("distance", 1); put("distance^2", 2); put("previous distance", 1); put("next distance", 1);
    }};

    static final bacmman.processing.linking.ObjectSelection NO_SELECTION = new bacmman.processing.linking.ObjectSelection(false, false);
    static final bacmman.plugins.plugins.spot_models.LogisticSpotModel DEFAULT_FEATURES = new bacmman.plugins.plugins.spot_models.LogisticSpotModel();

    /** @return the object selection of the linking algorithm (no selection if it has none) */
    bacmman.processing.linking.ObjectSelection selection() {
        bacmman.plugins.Linker l = linker.instantiatePlugin();
        bacmman.processing.linking.ObjectSelection s = l == null ? null : l.getObjectSelection();
        return s == null ? NO_SELECTION : s;
    }

    /** @return the logistic spot model of the object selection, null if none */
    bacmman.plugins.plugins.spot_models.LogisticSpotModel logisticModel() {
        bacmman.plugins.SpotProbabilityModel m = selection().getModel();
        return m instanceof bacmman.plugins.plugins.spot_models.LogisticSpotModel ? (bacmman.plugins.plugins.spot_models.LogisticSpotModel) m : null;
    }

    /** @return settings of the spot features: those of the logistic spot model of the object selection, or the default settings */
    bacmman.plugins.plugins.spot_models.LogisticSpotModel featureConfig() {
        bacmman.plugins.plugins.spot_models.LogisticSpotModel m = logisticModel();
        return m == null ? DEFAULT_FEATURES : m;
    }

    boolean probabilityModelOn() {
        return logisticModel() != null;
    }

    /** @return whether the object selection uses a probability model plugin other than the logistic spot model (e.g. a neural network) */
    boolean dnnModelOn() {
        bacmman.plugins.SpotProbabilityModel m = selection().getModel();
        return m != null && !(m instanceof bacmman.plugins.plugins.spot_models.LogisticSpotModel);
    }

    boolean linkModelOn() {
        return !bacmman.processing.linking.ObjectSelection.LINK_MODEL.NONE.equals(selection().getLinkModel());
    }

    public enum LINK_FEATURE_SET {DISTANCE, DISTANCE_BRIGHTNESS, DISTANCE_PROBABILITY, DISTANCE_PROBABILITY_VECTOR}

    /** @return the features of the link model of the object selection */
    LINK_FEATURE_SET linkFeatureSet() {
        switch (selection().getLinkModel()) {
            case DISTANCE_PROBABILITY: return LINK_FEATURE_SET.DISTANCE_PROBABILITY;
            case DISTANCE_PROBABILITY_VECTOR: return LINK_FEATURE_SET.DISTANCE_PROBABILITY_VECTOR;
            default: return LINK_FEATURE_SET.DISTANCE;
        }
    }

    VECTOR_DIFFERENCE vectorDifference() {
        return selection().getVectorDifference();
    }

    /**
     * @return a default model (resource of this class, fitted on curated data with distances in µm, see DefaultSpotLinkModels in the tests), converted to distances in units of the distance scale (reference: {@link #DEFAULT_MODEL_DISTANCE_SCALE}); null if none
     */
    public static bacmman.processing.optimization.LogisticModel defaultLogisticModel(String resource) {
        String json = defaultModel(resource);
        if (json == null) return null;
        Map<String, Integer> distanceFeatures = new HashMap<>();
        distanceFeatures.put("distance", 1); distanceFeatures.put("distance^2", 2); distanceFeatures.put("previous distance", 1); distanceFeatures.put("next distance", 1);
        return bacmman.processing.optimization.LogisticModel.fromJSON(json).withFeatureUnit(1 / 0.19, distanceFeatures); // DEFAULT_MODEL_DISTANCE_SCALE (literal: this method is called during the static initialization)
    }

    /** @return the default model of link features {@param set}, null if none */
    static bacmman.processing.optimization.LogisticModel defaultLinkModel(LINK_FEATURE_SET set) {
        return defaultLogisticModel("default_link_model_" + set.name().toLowerCase() + ".json");
    }

    /** sets the default link models of this tracker in the empty link models of the object selection of {@param linker} */
    static void setDefaultModels(bacmman.plugins.Linker linker) {
        bacmman.processing.linking.ObjectSelection sel = linker == null ? null : linker.getObjectSelection();
        if (sel != null) sel.setDefaultLinkModels(m -> m == bacmman.processing.linking.ObjectSelection.LINK_MODEL.NONE ? null : defaultLinkModel(LINK_FEATURE_SET.valueOf(m.name())));
    }

    /** new instance of the linking algorithm: default link models, and features expected by the link models (validation: a link model is not fitted if it does not have the link features of the current settings) */
    void configureLinker(bacmman.plugins.Linker linker) {
        setDefaultModels(linker);
        bacmman.processing.linking.ObjectSelection sel = linker == null ? null : linker.getObjectSelection();
        if (sel != null) sel.setExpectedLinkFeatures(m -> linkFeatureNames(LINK_FEATURE_SET.valueOf(m.name()), dnnModelOn() ? Math.max(0, lastVectorDimension) : -1));
    }

    /** @return JSON of the spot probability model (stored in the logistic spot model, or the default model if it is empty) */
    String spotModelJSON() {
        return spotLogisticModel().toJSON().toJSONString();
    }

    /** @return JSON of the link probability model (stored in the object selection, or the default model of the link features if it is empty), null if none */
    String linkModelJSONValue() {
        bacmman.processing.optimization.LogisticModel m;
        try {
            m = linkLogisticModel();
        } catch (IllegalArgumentException e) {
            return null;
        }
        return m == null ? null : m.toJSON().toJSONString();
    }

    /**
     * @return the logistic spot model stored in the configuration
     * @throws IllegalArgumentException if it is not fitted for the features of the current settings
     */
    bacmman.processing.optimization.LogisticModel spotLogisticModel() {
        bacmman.processing.optimization.LogisticModel m = featureConfig().getModel(featureNames());
        if (m == null) throw new IllegalArgumentException("Spot probability model: " + featureConfig().getModelStatus());
        return m;
    }

    /**
     * @return the link model stored in the object selection; null if there is no link model (NONE)
     * @throws IllegalArgumentException if it is not fitted for the link features of the current settings
     */
    bacmman.processing.optimization.LogisticModel linkLogisticModel() {
        return linkLogisticModel(linkFeatureNames());
    }

    /** @param names names of the link features (they depend on the vector dimension of the spot model plugin) */
    bacmman.processing.optimization.LogisticModel linkLogisticModel(String[] names) {
        if (!linkModelOn()) return null;
        bacmman.processing.optimization.LogisticModel m = selection().getLinkLogisticModel(names);
        if (m == null) throw new IllegalArgumentException("Link probability model: " + selection().getLinkModelStatus(names));
        return m;
    }

    /**
     * @return spot probability model, null if not set
     * @throws IllegalArgumentException if it is not fitted for the current settings
     */
    bacmman.processing.optimization.LogisticModel spotModel() {
        if (!probabilityModelOn()) return null;
        return spotLogisticModel();
    }

    /** @return spot probability model, null if not set or not fitted for the current settings */
    bacmman.processing.optimization.LogisticModel spotModelIfFitted() {
        if (!probabilityModelOn()) return null;
        return featureConfig().getModel(featureNames());
    }

    boolean linkModelNeedsSpotModel() {
        LINK_FEATURE_SET set = linkFeatureSet();
        return LINK_FEATURE_SET.DISTANCE_PROBABILITY.equals(set) || LINK_FEATURE_SET.DISTANCE_PROBABILITY_VECTOR.equals(set);
    }

    /**
     * Candidate links of the spots of {@param parentTrack} (frame difference at most the maximal gap + 1, distance within the maximal distances of the linking algorithm), with their features (see {@link #LINK_FEATURES})
     * @return for each candidate link: {source object, target object, features}
     */
    public List<Object[]> candidateLinks(int structureIdx, List<SegmentedObject> parentTrack) {
        SpotContext ctx = prepare(structureIdx, parentTrack, true);
        boolean includeLQ = ctx.distParams.includeLQ;
        ctx.distParams.includeLQ = true;
        Map<Integer, List<SegmentedObject>> byFrame = new TreeMap<>();
        Map<SegmentedObject, NestedSpot> spots = new HashMap<>();
        for (SegmentedObject p : parentTrack) {
            Stream<SegmentedObject> cs = p.getChildren(structureIdx);
            if (cs == null) continue;
            cs.forEach(o -> {
                NestedSpot sp = ctx.toSpot(o.getRegion());
                if (sp == null) return;
                spots.put(o, sp);
                byFrame.computeIfAbsent(o.getFrame(), f -> new ArrayList<>()).add(o);
            });
        }
        Map<SegmentedObject, double[]> sf = spotFeatures(structureIdx, parentTrack, ctx);
        Map<SegmentedObject, bacmman.plugins.SpotProbabilityModel.Prediction> pred = spotModelPredictions(structureIdx, parentTrack);
        if (linkModelNeedsSpotModel() && pred == null && spotModel() == null) throw new IllegalArgumentException("Link features " + linkFeatureSet() + " require a spot probability model");
        Map<Region, double[]>[] scores = linkScores(sf, pred);
        LINK_FEATURE_SET set = linkFeatureSet();
        VECTOR_DIFFERENCE vd = vectorDifference();
        java.util.function.Function<SegmentedObject, Double> lo = o -> {double[] l = scores[0].get(o.getRegion()); return l == null ? Double.NaN : l[0];};
        List<Object[]> res = new ArrayList<>();
        for (Map.Entry<Integer, List<SegmentedObject>> e : byFrame.entrySet()) {
            for (int d = 1; d <= ctx.maxFrameDiff; ++d) {
                List<SegmentedObject> next = byFrame.get(e.getKey() + d);
                if (next == null) continue;
                double maxD = d == 1 ? ctx.maxLinkingDistance : ctx.maxLinkingDistanceGC;
                for (SegmentedObject a : e.getValue()) for (SegmentedObject b : next) {
                    double d2 = spots.get(a).squareDistanceTo(spots.get(b));
                    if (!(d2 <= maxD * maxD)) continue;
                    double[] fa = sf.get(a), fb = sf.get(b);
                    res.add(new Object[]{a, b, linkFeatures(spots.get(a), spots.get(b), fa, fb, lo.apply(a), lo.apply(b), scores[1].get(a.getRegion()), scores[1].get(b.getRegion()), ctx.featureDistanceUnit(), set, vd)});
                }
            }
        }
        ctx.distParams.includeLQ = includeLQ;
        return res;
    }

    /**
     * With the spot probability model: the quality of each spot is replaced by its log-odds of being a true spot (the segmenter quality is kept as attribute {@link #SEGMENTER_QUALITY})
     */
    void applyProbabilityModel(Map<SegmentedObject, double[]> features) {
        if (!probabilityModelOn()) return;
        bacmman.processing.optimization.LogisticModel model = spotLogisticModel();
        features.forEach((o, f) -> {
            if (o.getAttribute(SEGMENTER_QUALITY) == null) o.setAttribute(SEGMENTER_QUALITY, o.getRegion().getQuality());
            o.getRegion().setQuality(model.logit(f));
        });
    }

    /**
     * @param qualities qualities of the spots of the track of parents
     * @param qualityThreshold quality threshold of the linking algorithm (for the MEDIUM reference)
     * @return minimal quality of the secondary spots: the round(ratio × reference count) spots of highest quality below the minimal quality are secondary spots (ties included). NaN: none
     */
    public static double secondaryMinQuality(double[] qualities, double minQuality, double qualityThreshold, double ratio, SECONDARY_REFERENCE reference) {
        int ref = 0;
        List<Double> below = new ArrayList<>();
        for (double q : qualities) {
            if (Double.isNaN(q)) continue;
            if (q >= minQuality) {
                if (SECONDARY_REFERENCE.ALL.equals(reference) || q < qualityThreshold) ++ref;
            } else below.add(q);
        }
        int n = (int) Math.round(ratio * ref);
        if (n <= 0 || below.isEmpty()) return Double.NaN;
        below.sort(Comparator.reverseOrder());
        return below.get(Math.min(n, below.size()) - 1);
    }

    /**
     * Removes the secondary spots (quality below the minimal quality), for linking algorithms that do not use them
     */
    void removeSecondarySpots(List<SegmentedObject> parentTrack, int structureIdx, SegmentedObjectFactory factory) {
        if (!!bacmman.processing.linking.ObjectSelection.SECONDARY.NONE.equals(selection().getSecondary()) || factory == null) return; // all spots below the minimal quality are removed
        double m = selection().getMinScore();
        for (SegmentedObject p : parentTrack) {
            Stream<SegmentedObject> children = p.getChildren(structureIdx);
            if (children == null) continue;
            List<SegmentedObject> toRemove = children.filter(o -> o.getRegion().getQuality() < m).collect(Collectors.toList());
            if (!toRemove.isEmpty()) {
                factory.removeFromParent(toRemove.toArray(new SegmentedObject[0]));
                factory.relabelChildren(p);
            }
        }
    }

    /**
     * Criteria of parameter optimization: spot detection (sensitivity / specificity relaxed by quality) and AOGM with spots matched by center distance (the segmenter of the pipeline gives its own criteria, if any)
     */
    @Override
    public bacmman.plugins.SegmentationObjective getSegmentationObjective() {
        return new bacmman.plugins.plugins.optimization.SpotDetectionObjective();
    }

    @Override
    public bacmman.plugins.TrackingObjective getTrackingObjective() {
        return new bacmman.plugins.plugins.optimization.AOGMObjective().setMatching(bacmman.processing.tracking_evaluation.ObjectMatcher.MODE.CENTER_TO_CENTER, 3, false);
    }

    // ---------- annotation review (see bacmman.processing.optimization.AnnotationReview) ----------

    /** segmentation model of the review: spot model plugin (log-odds), logistic spot probability model (spot features), or segmenter quality */
    enum REVIEW_OBJECT_MODEL {SPOT_MODEL_PLUGIN, PROBABILITY_MODEL, QUALITY}

    REVIEW_OBJECT_MODEL reviewObjectModel() {
        if (dnnModelOn()) return REVIEW_OBJECT_MODEL.SPOT_MODEL_PLUGIN;
        if (probabilityModelOn()) return REVIEW_OBJECT_MODEL.PROBABILITY_MODEL;
        return REVIEW_OBJECT_MODEL.QUALITY;
    }

    static bacmman.plugins.AnnotationReviewProvider.Model model(bacmman.processing.optimization.LogisticModel m) {
        return m == null ? null : m::probability;
    }

    static bacmman.plugins.AnnotationReviewProvider.Model fit(String[] names, List<double[]> X, List<Boolean> y) {
        try {
            return model(bacmman.processing.optimization.LogisticModel.fit(names, X, y, 1));
        } catch (RuntimeException e) {
            logger.debug("review model could not be fitted", e);
            return null;
        }
    }

    @Override
    public void configureForReview() {
        setLinkerParameter("Min. Quality", -1e9).setLinkerParameter("Min. Log-Odds", -1e9); // all candidate spots are kept
    }

    @Override
    public Map<SegmentedObject, double[]> objectFeatures(int structureIdx, List<SegmentedObject> parentTrack) {
        switch (reviewObjectModel()) {
            case SPOT_MODEL_PLUGIN: {
                Map<SegmentedObject, bacmman.plugins.SpotProbabilityModel.Prediction> pred = spotModelPredictions(structureIdx, parentTrack);
                Map<SegmentedObject, double[]> res = new HashMap<>();
                pred.forEach((o, p) -> res.put(o, new double[]{p.logOdds}));
                return res;
            }
            case PROBABILITY_MODEL:
                return spotFeatures(structureIdx, parentTrack);
            default: {
                Map<SegmentedObject, double[]> res = new HashMap<>();
                SegmentedObjectUtils.getAllChildrenAsStream(parentTrack.stream(), structureIdx).forEach(o -> {
                    Object q = o.getAttribute(SEGMENTER_QUALITY);
                    res.put(o, new double[]{q instanceof Number ? ((Number) q).doubleValue() : o.getRegion().getQuality()});
                });
                return res;
            }
        }
    }

    String[] reviewObjectFeatureNames() {
        switch (reviewObjectModel()) {
            case SPOT_MODEL_PLUGIN: return new String[]{"spot model log-odds"};
            case PROBABILITY_MODEL: return featureNames();
            default: return new String[]{"quality"};
        }
    }

    @Override
    public bacmman.plugins.AnnotationReviewProvider.Model objectModel() {
        switch (reviewObjectModel()) {
            case SPOT_MODEL_PLUGIN: return x -> 1 / (1 + Math.exp(-x[0]));
            case PROBABILITY_MODEL: {
                try {
                    return model(spotModel());
                } catch (IllegalArgumentException e) { // not fitted: the review fits a model on the curated data
                    return null;
                }
            }
            default: return null; // the segmenter quality is not a probability
        }
    }

    @Override
    public bacmman.plugins.AnnotationReviewProvider.Model fitObjectModel(List<double[]> X, List<Boolean> y) {
        return fit(reviewObjectFeatureNames(), X, y);
    }

    @Override
    public List<Object[]> linkFeatures(int structureIdx, List<SegmentedObject> parentTrack) {
        return candidateLinks(structureIdx, parentTrack);
    }

    @Override
    public bacmman.plugins.AnnotationReviewProvider.Model linkModel() {
        bacmman.processing.optimization.LogisticModel lm;
        try {
            lm = linkLogisticModel();
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (lm == null || lm.numFeatures() != linkFeatureNames().length) return null;
        return model(lm);
    }

    @Override
    public bacmman.plugins.AnnotationReviewProvider.Model fitLinkModel(List<double[]> X, List<Boolean> y) {
        return fit(linkFeatureNames(), X, y);
    }

    // ---------- fitting of the stored models (see bacmman.processing.optimization.ModelFitting) ----------

    @Override
    public String objectModelParameterName() {
        return probabilityModelOn() ? "Logistic Model" : null; // stored in the logistic spot model
    }

    @Override
    public String linkModelParameterName() {
        return linkModelOn() ? "Link Logistic Model" : null; // stored in the object selection of the linking algorithm
    }

    @Override
    public String[] objectModelFeatureNames() {
        return featureNames();
    }

    @Override
    public String[] linkModelFeatureNames() {
        return linkFeatureNames();
    }

    @Override
    public String objectFeatureSettings() {
        return featureConfig().featureSettings();
    }

    // ---------- default dataset (see bacmman.plugins.DefaultDataset) ----------

    static final String DEFAULT_DATASET = "default_dataset.bin.gz";
    static TrainingDataTable defaultDataset;
    static boolean defaultDatasetRead;

    /** @return the default dataset (resource of this class), null if none */
    static synchronized TrainingDataTable defaultDataset() {
        if (!defaultDatasetRead) {
            defaultDatasetRead = true;
            try (java.io.InputStream in = DistanceTracker.class.getResourceAsStream("nested_spot_tracker/" + DEFAULT_DATASET)) {
                if (in != null) defaultDataset = TrainingDataTable.read(in);
            } catch (java.io.IOException e) {
                logger.error("Could not read the default dataset", e);
            }
        }
        return defaultDataset;
    }

    /** linking settings without parent track (calibrated distances: µm) */
    bacmman.processing.linking.LinkingProblem<NestedSpot> linkingSettings() {
        return linkingSettings(linker.instantiatePlugin(), null);
    }

    @Override
    public String defaultDatasetStatus(bacmman.processing.optimization.ModelFitting.TASK task) {
        TrainingDataTable t = defaultDataset();
        if (t == null) return "no default dataset";
        if (!calibration.getSelected()) return "the default dataset has distances in µm: <em>Use calibrated distance</em> must be set";
        if (!t.distance.equals(distance.getSelectedEnum().name())) return "the default dataset was computed with the distance " + t.distance;
        bacmman.processing.linking.LinkingProblem<NestedSpot> ls = linkingSettings();
        if (bacmman.processing.optimization.ModelFitting.TASK.OBJECT.equals(task) || linkModelNeedsSpotModel()) {
            if (!probabilityModelOn()) return "no logistic spot model";
            if (!t.featureSettings.equals(featureConfig().featureSettings())) return "the default dataset was computed with other feature settings (" + t.featureSettings + "; current: " + featureConfig().featureSettings() + ")";
            if (bacmman.processing.optimization.ModelFitting.TASK.OBJECT.equals(task) && defaultDatasetFeatureNames(t, ls).length == 0) return "none of the features of the settings is in the default dataset";
        }
        if (bacmman.processing.optimization.ModelFitting.TASK.LINK.equals(task)) {
            if (!linkModelOn()) return "no link model";
            if (dnnModelOn()) return "the link features use the spot model plugin: not available in the default dataset";
            if (vectorProjection() != null) return "the link features use a learned vector projection: not available in the default dataset";
            if (LINK_FEATURE_SET.DISTANCE_PROBABILITY_VECTOR.equals(linkFeatureSet())) {
                List<String> missing = t.missing(spotVector());
                if (!missing.isEmpty()) return "spot vector features missing from the default dataset: " + String.join(", ", missing);
            }
            if (linkModelNeedsSpotModel()) {
                if (spotModelIfFitted() == null) return "the link features use the spot probability model, which is not fitted: fit it first";
                List<String> missing = t.missing(Arrays.stream(featureConfig().getModelParameter().getFeatureNames()).filter(n -> !Arrays.asList(TEMPORAL_FEATURES).contains(n)).toArray(String[]::new));
                if (!missing.isEmpty()) return "the link features use the spot probability model, whose features are not all in the default dataset: " + String.join(", ", missing);
                if (Arrays.asList(featureConfig().getModelParameter().getFeatureNames()).contains(TEMPORAL_FEATURES[0]) && !defaultDatasetTemporal(t, ls)) return "the link features use the spot probability model with temporal features, which cannot be computed from the default dataset for the maximal linking distance";
            }
            if (ls.getMaxGap() > t.maxGap) return "the maximal frame gap (" + ls.getMaxGap() + ") is larger than that of the default dataset (" + t.maxGap + ")";
            if (ls.getMaxDistance() > t.maxDistance + 1e-9 || ls.getMaxDistanceGap() > t.maxGapDistance + 1e-9) return String.format(java.util.Locale.US, "the maximal linking distances (%.3g / %.3g µm) are larger than those of the default dataset (%.3g / %.3g µm)", ls.getMaxDistance(), ls.getMaxDistanceGap(), t.maxDistance, t.maxGapDistance);
        }
        return null;
    }

    /** @return whether the temporal features can be computed from the default dataset: the spots of the previous / next frames are those within the maximal linking distance, which must be within the distance of its candidate links */
    static boolean defaultDatasetTemporal(TrainingDataTable t, bacmman.processing.linking.LinkingProblem<NestedSpot> ls) {
        return ls.getMaxDistance() <= t.maxDistance + 1e-9;
    }

    /**
     * @return features of the settings that the default dataset contains (intensity features, then temporal features if they are selected and can be computed): a model fitted on them is a fallback model if some features of the settings are missing
     */
    String[] defaultDatasetFeatureNames(TrainingDataTable t, bacmman.processing.linking.LinkingProblem<NestedSpot> ls) {
        List<String> res = Arrays.stream(SpotFeatures.featureNames(featureConfig().getFeatureConfig())).filter(t::has).collect(Collectors.toList());
        if (res.isEmpty()) return new String[0];
        if (featureConfig().temporalFeatures() && defaultDatasetTemporal(t, ls)) res.addAll(Arrays.asList(TEMPORAL_FEATURES));
        return res.toArray(new String[0]);
    }

    /**
     * @param names names of features of the default dataset: intensity features, then optionally all the temporal features
     * @return features of the spots of the default dataset
     */
    double[][] defaultDatasetSpotFeatures(TrainingDataTable t, bacmman.processing.linking.LinkingProblem<NestedSpot> ls, String[] names) {
        List<String> temporal = Arrays.asList(TEMPORAL_FEATURES);
        String[] intensity = Arrays.stream(names).filter(n -> !temporal.contains(n)).toArray(String[]::new);
        boolean withTemporal = intensity.length < names.length;
        boolean scaled = ls.hasDistanceScale();
        double unit = scaled ? ls.getDistanceScale() : ls.getMaxDistance(), cap = scaled ? TEMPORAL_DISTANCE_CAP / DEFAULT_MODEL_DISTANCE_SCALE : TEMPORAL_DISTANCE_CAP;
        return t.spotFeatures(intensity, SpotFeatures.brightness(featureConfig().getFeatureConfig()), withTemporal, ls.getMaxDistance(), unit, cap);
    }

    /** @return names of the features of the stored spot model, intensity features then temporal features (order of {@link #defaultDatasetSpotFeatures}) */
    String[] storedSpotModelFeatureNames() {
        List<String> temporal = Arrays.asList(TEMPORAL_FEATURES);
        String[] stored = featureConfig().getModelParameter().getFeatureNames();
        List<String> res = Arrays.stream(stored).filter(n -> !temporal.contains(n)).collect(Collectors.toList());
        if (Arrays.asList(stored).contains(TEMPORAL_FEATURES[0])) res.addAll(temporal);
        return res.toArray(new String[0]);
    }

    @Override
    public bacmman.processing.optimization.LogisticModel fitOnDefaultDataset(bacmman.processing.optimization.ModelFitting.TASK task) {
        String status = defaultDatasetStatus(task);
        if (status != null) throw new IllegalArgumentException(status);
        TrainingDataTable t = defaultDataset();
        bacmman.processing.linking.LinkingProblem<NestedSpot> ls = linkingSettings();
        double l2 = bacmman.processing.optimization.ModelFitting.L2;
        if (bacmman.processing.optimization.ModelFitting.TASK.OBJECT.equals(task)) { // features of the settings that the default dataset contains: fallback model if some are missing
            String[] names = defaultDatasetFeatureNames(t, ls);
            double[][] X = defaultDatasetSpotFeatures(t, ls, names);
            List<Boolean> y = new ArrayList<>(X.length);
            for (boolean b : t.curated) y.add(b);
            return bacmman.processing.optimization.LogisticModel.fit(names, Arrays.asList(X), y, l2);
        }
        // links: candidate links within the maximal distances of the current settings
        boolean scaled = ls.hasDistanceScale();
        double unit = scaled ? ls.getDistanceScale() : ls.getMaxDistance();
        LINK_FEATURE_SET set = linkFeatureSet();
        VECTOR_DIFFERENCE vd = vectorDifference();
        String brightness = SpotFeatures.brightness(featureConfig().getFeatureConfig());
        String[] smNames = linkModelNeedsSpotModel() ? storedSpotModelFeatureNames() : new String[]{brightness};
        double[][] sf = linkModelNeedsSpotModel() || LINK_FEATURE_SET.DISTANCE_BRIGHTNESS.equals(set) ? defaultDatasetSpotFeatures(t, ls, smNames) : null; // features of the spot model (log-odds), or G median (brightness)
        bacmman.processing.optimization.LogisticModel sm = linkModelNeedsSpotModel() ? featureConfig().getModelParameter().getModel(smNames) : null;
        double[][] vCols = LINK_FEATURE_SET.DISTANCE_PROBABILITY_VECTOR.equals(set) ? Arrays.stream(spotVector()).map(t::column).toArray(double[][]::new) : null;
        int gMedian = Arrays.asList(smNames).indexOf(brightness);
        List<double[]> X = new ArrayList<>();
        List<Boolean> y = new ArrayList<>();
        for (int l = 0; l < t.source.length; ++l) {
            int g = t.gap[l];
            if (g > ls.getMaxGap() || !(t.linkDistance[l] <= (g == 0 ? ls.getMaxDistance() : ls.getMaxDistanceGap()))) continue;
            double d = t.linkDistance[l] / (unit > 0 ? unit : 1);
            int a = t.source[l], b = t.target[l];
            double[] r;
            switch (set) {
                case DISTANCE_BRIGHTNESS: r = new double[]{d, d * d, g, sf[a][gMedian], sf[b][gMedian], Math.min(sf[a][gMedian], sf[b][gMedian])}; break;
                case DISTANCE_PROBABILITY: {
                    double la = sm.logit(sf[a]), lb = sm.logit(sf[b]);
                    r = new double[]{d, d * d, g, la, lb, Math.min(la, lb)};
                    break;
                }
                case DISTANCE_PROBABILITY_VECTOR: {
                    double la = sm.logit(sf[a]), lb = sm.logit(sf[b]);
                    double[] va = Arrays.stream(vCols).mapToDouble(c -> c[a]).toArray(), vb = Arrays.stream(vCols).mapToDouble(c -> c[b]).toArray();
                    boolean norm = VECTOR_DIFFERENCE.NORM.equals(vd);
                    r = new double[6 + (norm ? 2 : va.length)];
                    r[0] = d; r[1] = d * d; r[2] = g; r[3] = la; r[4] = lb; r[5] = Math.min(la, lb);
                    if (norm) {
                        double n2 = 0;
                        for (int i = 0; i < va.length; ++i) n2 += Math.pow(va[i] - vb[i], 2);
                        r[6] = Math.sqrt(n2);
                        r[7] = n2;
                    } else for (int i = 0; i < va.length; ++i) r[6 + i] = Math.abs(va[i] - vb[i]);
                    break;
                }
                default: r = new double[]{d, d * d, g};
            }
            X.add(r);
            y.add(t.curatedLink[l]);
        }
        return bacmman.processing.optimization.LogisticModel.fit(linkFeatureNames(), X, y, l2);
    }

    @Override
    public String describeReview() {
        String seg;
        switch (reviewObjectModel()) {
            case SPOT_MODEL_PLUGIN: seg = "spot model plugin (log-odds recalibrated when cross-validated: the plugin is not trained again)"; break;
            case PROBABILITY_MODEL: seg = "spot probability model"; break;
            default: seg = "segmenter quality (logistic calibration)";
        }
        return "segmentation: " + seg + "; tracking: link probability model (" + linkFeatureSet() + (linkModelOn() ? "" : ", model fitted on the curated data") + ")";
    }

    @Override public void track(int structureIdx, List<SegmentedObject> parentTrack, TrackLinkEditor editor) {
        bacmman.processing.linking.LinkingProblem<NestedSpot> settings = linkingSettings(linker.instantiatePlugin(), parentTrack);
        track(structureIdx, parentTrack, false, settings.allowSplit(), settings.allowMerge(), null, editor);
    }
    /**
     * Mutation tracking within bacteria using <a href='https://imagej.net/TrackMate' target="_top">TrackMate</a>
     * Distance between spots is relative to the nearest bacteria pole (or division point for dividing bacteria)
     * If {@param LQSpots} is true, a first step of removal of low-quality (LQ) spots will be applied: only LQ spots that can be linked (directly or indirectly) to high-quality (HQ) spots are kept, allowing a better selection of true-positives spots of low intensity
     * A global linking with remaining LQ and HQ spots is applied allowing gaps
     * @param structureIdx mutation structure index
     * @param parentTrack parent track containing objects to link at structure {@param structureIdx}
     * @param LQSpots whether objects of structure: {@param structureIdx} contain high- and low-quality spots (unlinkable low quality spots will be removed)
     */
    /**
     * Spots of a parent track with the distance of the tracker: parameters, containing bacteria and spine localizers
     */
    class SpotContext {
        bacmman.plugins.Linker linker;
        double distanceUnit;
        int compartmentStructure, maxFrameDiff;
        double spotQualityThreshold, maxLinkingDistance, maxLinkingDistanceGC, gapPenalty;
        /** distance scale of the linking algorithm, NaN if none (see {@link #distanceScaled}) */
        double distanceScale = Double.NaN;

        /** @return unit of the distance features of the models: the distance scale, or the maximal frame-to-frame linking distance */
        double featureDistanceUnit() {
            return Double.isNaN(distanceScale) ? maxLinkingDistance : distanceScale;
        }
        DistanceComputationParameters distParams;
        Map<Region, SegmentedObject> mutationMapParentBacteria;
        HashMapGetCreate<SegmentedObject, BacteriaSpineLocalizer> localizerMap;
        MultipleException me;

        /**
         * @return the spot of the region, or null if its bacteria or the spine of its bacteria is not found
         */
        NestedSpot toSpot(Region o) {
            SegmentedObject b = mutationMapParentBacteria.get(o);
            if (b==null) return null;
            if (!distParams.euclidean && localizerMap.get(b)==null) return null;
            if (o.getCenter()==null) o.setCenter(o.getGeomCenter(false));
            return new NestedSpot(o, b, localizerMap, distParams);
        }
    }

    /**
     * Spine of a bacterium (cached during parameter optimizations: spots can be re-segmented without changing the bacteria)
     */
    static BacteriaSpineLocalizer spineLocalizer(SegmentedObject bacterium, BacteriaSpineLocalizer.COORDINATES_3D coordinates3D) throws BacteriaSpineFactory.InvalidObjectException {
        Region r = bacterium.getRegion();
        try {
            return bacmman.processing.optimization.OptimizationContext.get(Arrays.asList("BacteriaSpineLocalizer", r, coordinates3D), () -> {
                try {
                    return new BacteriaSpineLocalizer(r, coordinates3D);
                } catch (BacteriaSpineFactory.InvalidObjectException e) {
                    throw new SpineException(e);
                }
            });
        } catch (SpineException e) {
            throw (BacteriaSpineFactory.InvalidObjectException) e.getCause();
        }
    }

    static class SpineException extends RuntimeException {
        SpineException(Throwable cause) {
            super(cause);
        }
    }

    SpotContext prepare(int structureIdx, List<SegmentedObject> parentTrack, boolean LQSpots) {
        int compartmentStructure=compartmentIdx();
        boolean euclidean = compartmentStructure < 0;
        bacmman.plugins.Linker linkerInstance = linker.instantiatePlugin();
        bacmman.processing.linking.LinkingProblem<NestedSpot> settings = linkingSettings(linkerInstance, parentTrack);
        int maxFrameDiff  = settings.getMaxGap()+1; // parameter = count only the frames where the spot is missing
        double spotQualityThreshold = LQSpots ? settings.getQualityThreshold() : Double.NEGATIVE_INFINITY;
        double maxLinkingDistance = settings.getMaxDistance(); // already in the unit of spot distances
        double maxLinkingDistanceGC = settings.getMaxDistanceGap();
        double gapPenalty = settings.getGapDistancePenalty(); // already in the unit of spot distances
        BacteriaSpineLocalizer.COORDINATES_3D coordinates3D = this.coordinates3D.getSelectedEnum();
        DistanceComputationParameters distParams = new DistanceComputationParameters()
                .setQualityThreshold(spotQualityThreshold)
                .setGapDistancePenalty(gapPenalty)
                //.setAlternativeDistance(alternativeDistance.getValue().doubleValue())
                .setAllowGCBetweenLQ(true)
                .setMaxFrameDifference(maxFrameDiff)
                .setProjectionType(projectionType.getSelectedEnum())
                .setProjOnSameSide(this.projectOnSameSide.getSelected())
                .setDistanceMode(this.distanceMode.getSelectedEnum())
                .setEuclidean(DISTANCE.EUCLIDEAN.equals(distance.getSelectedEnum()));
        
        logger.debug("distanceFTF: {}, distance GC: {}, gapP: {}", maxLinkingDistance, maxLinkingDistanceGC, gapPenalty);
        Map<Region, SegmentedObject> mutationMapParentBacteria = Utils.toMapWithNullValues(SegmentedObjectUtils.getAllChildrenAsStream(parentTrack.stream(), structureIdx), SegmentedObject::getRegion, e->getContainingBacteria(e, compartmentStructure), false);
        final Map<SegmentedObject, List<Region>> bacteriaMapMutation = mutationMapParentBacteria.keySet().stream().collect(Collectors.groupingBy(mutationMapParentBacteria::get));

        // get all potential spine localizers: for each bacteria with mutation look if there are bacteria with mutations in previous bacteria within gap range
        Set<SegmentedObject> parentWithSpine = new HashSet<>();
        if (!euclidean) parentWithSpine.addAll(bacteriaMapMutation.keySet()); // euclidean distance: no spine
        if (!euclidean) bacteriaMapMutation.keySet().forEach(b-> {
            int frameDiff = 1;
            SegmentedObject prev =b.getPrevious();
            while (prev!=null && frameDiff<maxFrameDiff && !bacteriaMapMutation.containsKey(prev)) {
                ++frameDiff;
                prev = prev.getPrevious();
            }
            if (prev!=null && bacteriaMapMutation.containsKey(prev)) { // add all bacteria between b & prev (prev contains spots within the frame range)
                SegmentedObject p = b.getPrevious();
                if (b.isTrackHead()) parentWithSpine.addAll(getDivisionSiblings(b, false)); // for division point computation
                while(p!=prev) {
                    parentWithSpine.add(p);
                    if (p.isTrackHead()) parentWithSpine.addAll(getDivisionSiblings(p, false)); // for division point computation
                    p=p.getPrevious();
                }
            }
        });
        //Map<SegmentedObject, BacteriaSpineLocalizer> lMap = parallele(parentWithSpine.stream(), true).collect(Collectors.toMap(b->b, b->new BacteriaSpineLocalizer(b.getRegion()))); // spine are long to compute: better performance when computed all at once
        MultipleException me = new MultipleException();
        Map<SegmentedObject, BacteriaSpineLocalizer> lMap = Utils.toMapWithNullValues(Utils.parallel(parentWithSpine.stream(), true), b->b, Utils.applyREx(b-> spineLocalizer(b, coordinates3D)), true, me);  // spine are long to compute: better performances when computed all at once
        final HashMapGetCreate<SegmentedObject, BacteriaSpineLocalizer> localizerMap = HashMapGetCreate.getRedirectedMap(Utils.applyCollectEx((SegmentedObject s) -> spineLocalizer(s, coordinates3D), me), HashMapGetCreate.Syncronization.SYNC_ON_KEY);
        localizerMap.putAll(lMap);
        
        SpotContext ctx = new SpotContext();
        ctx.linker = linkerInstance;
        ctx.distanceUnit = distanceUnit(parentTrack);
        ctx.compartmentStructure = compartmentStructure;
        ctx.maxFrameDiff = maxFrameDiff;
        ctx.spotQualityThreshold = spotQualityThreshold;
        ctx.maxLinkingDistance = maxLinkingDistance;
        ctx.distanceScale = settings.hasDistanceScale() ? settings.getDistanceScale() : Double.NaN;
        ctx.maxLinkingDistanceGC = maxLinkingDistanceGC;
        ctx.gapPenalty = gapPenalty;
        ctx.distParams = distParams;
        ctx.mutationMapParentBacteria = mutationMapParentBacteria;
        ctx.localizerMap = localizerMap;
        ctx.me = me;
        return ctx;
    }

    /**
     * Linking with the selected {@link bacmman.plugins.Linker} plugin: spots discarded by the linker are removed when a factory is given (segmentation and tracking run together)
     */
    void trackWithLinker(int structureIdx, List<SegmentedObject> parentTrack, boolean LQSpots, boolean allowSplit, boolean allowMerge, SpotContext ctx, SegmentedObjectFactory factory, TrackLinkEditor editor) {
        long t0 = System.currentTimeMillis();
        bacmman.processing.optimization.EvaluationMonitor.step(parentTrack.get(0), "tracking: candidate links"); // parameter optimization: progress, stops when cancelled
        bacmman.processing.linking.LinkingProblem<NestedSpot> problem = linkingProblem(structureIdx, parentTrack, LQSpots, allowSplit, allowMerge, ctx);
        problem.setCancellation(bacmman.processing.optimization.EvaluationMonitor.cancellation(parentTrack.get(0))); // the linker stops when the optimization is cancelled
        bacmman.processing.optimization.EvaluationMonitor.step(parentTrack.get(0), "tracking: linking");
        bacmman.plugins.Linker l = ctx.linker;
        bacmman.plugins.Linker.LinkingResult<NestedSpot> res = l.link(problem);
        problem.checkCancelled();
        bacmman.processing.optimization.EvaluationMonitor.step(parentTrack.get(0), "tracking: links set");
        if (factory != null) { // remove discarded spots
            for (SegmentedObject p : parentTrack) {
                List<SegmentedObject> toRemove = p.getChildren(structureIdx).filter(o -> {
                    NestedSpot s = problem.getMapper().getGraphObject(o.getRegion());
                    return s == null ? LQSpots : !res.isSelected(s);
                }).collect(Collectors.toList());
                if (!toRemove.isEmpty()) factory.removeFromParent(toRemove.toArray(new SegmentedObject[0]));
            }
        }
        Map<Integer, List<SegmentedObject>> objectsF = SegmentedObjectUtils.getChildrenByFrame(parentTrack, structureIdx);
        res.graph.setTrackLinks(objectsF, editor);
        if (factory != null) {
            for (SegmentedObject p : parentTrack) {
                List<SegmentedObject> children = factory.getChildren(p);
                if (children != null) {
                    Collections.sort(children, ObjectOrderTracker.getComparator(ObjectOrderTracker.IndexingOrder.YXZ));
                    factory.relabelChildren(p);
                }
            }
        }
        logger.debug("Mutation Tracker ({}): {} spots, time: {}ms", l.getClass().getSimpleName(), problem.getMapper().graphObjects().size(), System.currentTimeMillis() - t0);
    }

    /**
     * Linking problem of the spots of {@param parentTrack} with the distance of the tracker (spine coordinates, gap penalty), its maximal distances, maximal gap and spot quality. Nothing is modified: the problem can be solved with any {@link bacmman.plugins.Linker}.
     * @param LQSpots whether low-quality spots are present (quality threshold and minimal quality of the tracker are then set in the problem)
     */
    public bacmman.processing.linking.LinkingProblem<NestedSpot> getLinkingProblem(int structureIdx, List<SegmentedObject> parentTrack, boolean LQSpots, boolean allowSplit, boolean allowMerge) {
        return linkingProblem(structureIdx, parentTrack, LQSpots, allowSplit, allowMerge, prepare(structureIdx, parentTrack, LQSpots));
    }

    bacmman.processing.linking.LinkingProblem<NestedSpot> linkingProblem(int structureIdx, List<SegmentedObject> parentTrack, boolean LQSpots, boolean allowSplit, boolean allowMerge, SpotContext ctx) {
        Map<SegmentedObject, bacmman.plugins.SpotProbabilityModel.Prediction> pred = LQSpots || linkModelOn() ? spotModelPredictions(structureIdx, parentTrack) : null; // spot model plugin: takes precedence over the logistic spot model
        Map<SegmentedObject, double[]> sf = (LQSpots && probabilityModelOn() && pred == null) || (linkModelOn() && (pred == null || LINK_FEATURE_SET.DISTANCE_BRIGHTNESS.equals(linkFeatureSet()))) ? spotFeatures(structureIdx, parentTrack, ctx) : null;
        if (LQSpots) {
            if (pred != null) applySpotModelPlugin(pred);
            else applyProbabilityModel(sf);
        }
        ctx.distParams.includeLQ = true;
        bacmman.processing.matching.GraphObjectMapper<NestedSpot> mapper = new bacmman.processing.matching.GraphObjectMapper.GraphObjectMapperImpl<>();
        Map<Region, SegmentedObject> objects = new HashMap<>();
        SegmentedObjectUtils.getAllChildrenAsStream(parentTrack.stream(), structureIdx).forEach(o -> {
            NestedSpot s = ctx.toSpot(o.getRegion());
            if (s != null) {
                mapper.add(o.getRegion(), s);
                objects.put(o.getRegion(), o);
            }
        });
        bacmman.processing.linking.LinkingProblem<NestedSpot> problem = bacmman.processing.linking.LinkingProblem.ofSpots(mapper).setDistanceUnit(ctx.distanceUnit)
                .setSegmentedObjects(s -> objects.get(mapper.getRegion(s))); // e.g. track-length borders defined by the bacteria (see the linker)
        ctx.linker.configure(problem);
        problem.setGapDistancePenalty(0); // already in the distance of the spots
        problem.setSplitAndMerge(allowSplit, allowMerge);
        if (linkModelOn()) {
            String[] lfn = linkFeatureNames(pred != null ? lastVectorDimension : -1);
            bacmman.processing.optimization.LogisticModel lm = linkLogisticModel(lfn);
            if (linkModelNeedsSpotModel() && spotModel() == null && pred == null) throw new IllegalArgumentException("Link features " + linkFeatureSet() + " require a spot probability model");
            Map<Region, double[]> features = new HashMap<>();
            if (sf != null) sf.forEach((o, f) -> features.put(o.getRegion(), f));
            Map<Region, double[]>[] scores = linkScores(sf, pred);
            double maxD = ctx.featureDistanceUnit();
            LINK_FEATURE_SET set = linkFeatureSet();
            VECTOR_DIFFERENCE vd = vectorDifference();
            java.util.function.Function<Region, Double> lo = r -> {double[] l = scores[0].get(r); return l == null ? Double.NaN : l[0];};
            problem.setLinkProbability((a, b) -> lm.probability(linkFeatures(a, b, features.get(a.getRegion()), features.get(b.getRegion()), lo.apply(a.getRegion()), lo.apply(b.getRegion()), scores[1].get(a.getRegion()), scores[1].get(b.getRegion()), maxD, set, vd)));
        }
        if (LQSpots) {
            problem.setQuality(s -> s.getFeature(bacmman.processing.matching.trackmate.Spot.QUALITY), selection().getMinScore(), problem.getQualityThreshold());
            if (!bacmman.processing.linking.ObjectSelection.SECONDARY.NONE.equals(selection().getSecondary())) {
                double[] q = mapper.graphObjects().stream().mapToDouble(sp -> sp.getFeature(bacmman.processing.matching.trackmate.Spot.QUALITY)).toArray();
                problem.setSecondaryMinQuality(secondaryMinQuality(q, selection().getMinScore(), problem.getQualityThreshold(), selection().getSecondaryRatio(), selection().getSecondaryReference()));
            }
        }
        return problem;
    }

    public void track(int structureIdx, List<SegmentedObject> parentTrack, boolean LQSpots, boolean allowSplit, boolean allowMerge, SegmentedObjectFactory factory, TrackLinkEditor editor) {
        SpotContext ctx = prepare(structureIdx, parentTrack, LQSpots);
        int compartmentStructure = ctx.compartmentStructure;
        int maxFrameDiff = ctx.maxFrameDiff;
        double spotQualityThreshold = ctx.spotQualityThreshold;
        double maxLinkingDistance = ctx.maxLinkingDistance;
        double maxLinkingDistanceGC = ctx.maxLinkingDistanceGC;
        DistanceComputationParameters distParams = ctx.distParams;
        Map<Region, SegmentedObject> mutationMapParentBacteria = ctx.mutationMapParentBacteria;
        final HashMapGetCreate<SegmentedObject, BacteriaSpineLocalizer> localizerMap = ctx.localizerMap;
        MultipleException me = ctx.me;
        if (LQSpots && !ctx.linker.supportedFeatures().contains(bacmman.plugins.Linker.FEATURE.SECONDARY_OBJECTS)) removeSecondarySpots(parentTrack, structureIdx, factory); // secondary spots are only given to linkers that select them
        if (!(ctx.linker instanceof bacmman.plugins.plugins.linkers.LAPLinker)) {
            trackWithLinker(structureIdx, parentTrack, LQSpots, allowSplit, allowMerge, ctx, factory, editor);
            if (!me.isEmpty()) throw me;
            return;
        }
        LAPLinker<NestedSpot> tmi = new LAPLinker<>((o, frame) -> ctx.toSpot(o));
        Map<Integer, List<SegmentedObject>> objectsF = SegmentedObjectUtils.getChildrenByFrame(parentTrack, structureIdx);
        long t0 = System.currentTimeMillis();
        tmi.addObjects(objectsF);
        long t1 = System.currentTimeMillis();
        if (LQSpots || logger.isDebugEnabled()) {
            int lQCount = 0;
            for (NestedSpot s : tmi.graphObjectMapper.graphObjects()) if (s.isLowQuality()) ++lQCount;
            logger.debug("LAP Tracker: {}, spot HQ: {}, #spots LQ: {} (thld: {}), time: {}", parentTrack.get(0), tmi.graphObjectMapper.graphObjects().size()-lQCount, lQCount, spotQualityThreshold, t1-t0);
        }
        if (LQSpots) { // sequence to remove LQ spots
            distParams.includeLQ=false;
            boolean ok = tmi.processFTF(maxLinkingDistance); //FTF only with HQ
            distParams.includeLQ=true;
            if (ok) ok = tmi.processFTF(maxLinkingDistance); // FTF HQ+LQ
            distParams.includeLQ=true;
            if (ok) ok = tmi.processSegments(maxLinkingDistanceGC, maxFrameDiff-1, false, false); // GC HQ+LQ (gap closing between two LQ spots is allowed: see setAllowGCBetweenLQ)
            if (ok) {
                tmi.setTrackLinks(objectsF, editor);
                tmi.resetEdges();
                MutationTrackPostProcessing postProcessor = new MutationTrackPostProcessing(structureIdx, parentTrack, tmi.graphObjectMapper, o->tmi.removeObject(o.getRegion(), o.getFrame()), factory, editor);
                postProcessor.connectShortTracksByDeletingLQSpot(maxLinkingDistanceGC);
                removeUnlinkedLQSpots(parentTrack, structureIdx, tmi, factory);
                objectsF = SegmentedObjectUtils.getChildrenByFrame(parentTrack, structureIdx);
            } else return;
        }
        long t2 = System.currentTimeMillis();
        boolean ok = true; 
        ok = tmi.processFTF(maxLinkingDistance);
        if (ok) ok = tmi.processSegments(maxLinkingDistanceGC, maxFrameDiff-1, allowSplit, allowMerge);
        if (ok && LQSpots) {
            //switchCrossingLinksWithLQBranches(tmi, maxLinkingDistanceGC/Math.sqrt(2), maxLinkingDistanceGC, maxGap); // remove crossing links
            tmi.setTrackLinks(objectsF, editor);
            MutationTrackPostProcessing postProcessor = new MutationTrackPostProcessing(structureIdx, parentTrack, tmi.graphObjectMapper, o->tmi.removeObject(o.getRegion(), o.getFrame()), factory, editor); // TODO : do directly in graph
            postProcessor.connectShortTracksByDeletingLQSpot(maxLinkingDistanceGC); //
            trimLQExtremityWithGaps(tmi, 2, true, true); // a track cannot start with a LQ spot separated by a gap
        }
        if (ok) {
            objectsF = SegmentedObjectUtils.getChildrenByFrame(parentTrack, structureIdx);
            tmi.setTrackLinks(objectsF, editor);
        }
        
        if (LQSpots) {
            tmi.resetEdges();
            removeUnlinkedLQSpots(parentTrack, structureIdx, tmi, factory);
        }
        
        long t3 = System.currentTimeMillis();
        
        if (factory!=null) {
            // relabel
            for (SegmentedObject p : parentTrack) {
                List<SegmentedObject> children = factory.getChildren(p);
                if (children != null) {
                    Collections.sort(children, ObjectOrderTracker.getComparator(ObjectOrderTracker.IndexingOrder.YXZ));
                    factory.relabelChildren(p);
                }
            }
        }
        logger.debug("Mutation Tracker: {}, total processing time: {}, create spots: {}, remove LQ: {}, link: {}", parentTrack.get(0), t3-t0, t1-t0, t2-t1, t3-t2);
        
        // TEST MODE: spine images & right-click commands
        if (stores!=null) {
            addSpineTestImages(parentTrack, compartmentStructure, localizerMap, stores);
            boolean projOnSameSide = this.projectOnSameSide.getSelected();
            int maxGap = maxFrameDiff - 1;
            double maxDistFTF = maxLinkingDistance, maxDistGC = maxLinkingDistanceGC;
            distParams.includeLQ = true;
            for (SegmentedObject p : parentTrack) {
                // commands are run for each store within the selection: only run them once
                Predicate<List<SegmentedObject>> runHere = sel -> sel.isEmpty() ? p.equals(parentTrack.get(0)) : p.equals(sel.get(0).getParent(p.getStructureIdx()));
                stores.get(p).addMisc("Display Spot Projection", sel -> {
                    if (!runHere.test(sel)) return;
                    SpotPair pair = SpotPair.get(sel, structureIdx, mutationMapParentBacteria, localizerMap);
                    if (pair == null) return;
                    pair.log(distParams, projOnSameSide, maxGap, maxDistFTF, maxDistGC);
                    pair.displayOverlay(stores.get(p).overlayDisplayer);
                });
                stores.get(p).addMisc("Display Spine", sel -> {
                    if (!runHere.test(sel)) return;
                    SpotPair pair = SpotPair.get(sel, structureIdx, mutationMapParentBacteria, localizerMap);
                    if (pair == null) return;
                    pair.log(distParams, projOnSameSide, maxGap, maxDistFTF, maxDistGC);
                    pair.displaySpines();
                });
            }
        }
        if (!me.isEmpty()) throw me;
    }
    
    
    /**
     * @return the bacteria that overlaps most with {@param spot}. If no bacteria overlaps, the bacteria with the closest contour to the spot center (e.g. spot located between two daughter cells after division)
     */
    /** @return object class of the bacteria (spine distance), -1 with the euclidean distance (the parent of a spot is its segmentation parent) */
    int compartmentIdx() {
        return DISTANCE.EUCLIDEAN.equals(distance.getSelectedEnum()) ? -1 : compartmentStructure.getSelectedIndex();
    }

    private static SegmentedObject getContainingBacteria(SegmentedObject spot, int compartmentIdx) {
        if (compartmentIdx < 0) return spot.getParent();
        List<SegmentedObject> bacteria = spot.getParent().getChildren(compartmentIdx).collect(Collectors.toList());
        if (bacteria.isEmpty()) return null;
        SegmentedObject container = SegmentedObjectUtils.getContainer(spot.getRegion(), bacteria.stream(), null);
        if (container!=null) return container;
        Point center = spot.getRegion().getCenterOrGeomCenter();
        SegmentedObject res = bacteria.stream().min(Comparator.comparingDouble(b -> distSqToContour(center, b.getRegion()))).get();
        logger.debug("spot: {} does not overlap any bacteria: assigned to closest bacteria: {} (distance: {}px)", spot, res, Math.sqrt(distSqToContour(center, res.getRegion())));
        return res;
    }
    /**
     * @return square distance (in XY pixels) between {@param p} and the closest contour voxel of {@param r}. In 3D, the z difference is scaled by the anisotropy (scaleZ / scaleXY)
     */
    private static double distSqToContour(Point p, Region r) {
        double x = p.get(0), y = p.get(1);
        boolean is3D = !r.is2D() && p.numDimensions()>2;
        double z = is3D ? p.get(2) : 0, az = is3D && r.getScaleXY()>0 ? r.getScaleZ() / r.getScaleXY() : 0;
        return r.getContour().stream().mapToDouble(v -> Math.pow(v.x - x, 2) + Math.pow(v.y - y, 2) + (is3D ? Math.pow((v.z - z) * az, 2) : 0)).min().orElse(Double.POSITIVE_INFINITY);
    }

    /**
     * Test images: spine & contour of each bacteria, and curvilinear coordinate (normalized) of each pixel of each bacteria
     */
    private static void addSpineTestImages(List<SegmentedObject> parentTrack, int compartmentIdx, Map<SegmentedObject, BacteriaSpineLocalizer> localizerMap, Map<SegmentedObject, TestDataStore> stores) {
        for (SegmentedObject p : parentTrack) {
            if (!stores.get(p).isExpertMode()) return;
            ImageProperties props = p.getMaskProperties();
            ImageFloat spines = new ImageFloat("Bacteria Spines", props);
            //ImageFloat curv = new ImageFloat("Spine Curvilinear Coordinate", props);
            p.getChildren(compartmentIdx).forEach(b -> {
                BacteriaSpineLocalizer bsl = localizerMap.get(b);
                if (bsl!=null) BacteriaSpineFactory.drawSpineAndContour(spines, bsl.spine, new double[]{1, 10, 20, 30}, 4); // drawn at 4x resolution then averaged (gray levels)
                /*b.getRegion().loop((x, y, z) -> {
                    if (!curv.containsWithOffset(x, y, z)) return;
                    BacteriaSpineCoord c = bsl == null ? null : bsl.getSpineCoord(new Point(x, y));
                    curv.setPixelWithOffset(x, y, z, c == null ? -1 : c.curvilinearCoord(true)); // -1 : coordinate could not be computed
                });*/
            });
            stores.get(p).addIntermediateImage("Bacteria Spines (contour=1, width=10, center line=20, first pole=30)", spines);
            //stores.get(p).addIntermediateImage("Spine Curvilinear Coordinate (normalized, -1 = failed)", curv);
        }
    }

    /**
     * Two spots selected in test mode, used to display the projection of the first one in the bacteria of the second one and the distance between them
     */
    private static class SpotPair {
        final SegmentedObject s1, s2, b1, b2;
        final BacteriaSpineLocalizer bsl1, bsl2;
        final Point c1, c2;
        final BacteriaSpineCoord coord1, coord2;
        final Map<SegmentedObject, BacteriaSpineLocalizer> localizerMap;
        Point proj;
        final Map<SegmentedObject, Point> projections = new LinkedHashMap<>(); // projection of source spot in each bacteria of the lineage (after source bacteria)
        final Map<SegmentedObject, Point> backwardProjections = new LinkedHashMap<>(); // backward projection of destination spot in each bacteria of the lineage (before destination bacteria)

        private SpotPair(SegmentedObject s1, SegmentedObject s2, SegmentedObject b1, SegmentedObject b2, Map<SegmentedObject, BacteriaSpineLocalizer> localizerMap) {
            this.s1 = s1; this.s2 = s2; this.b1 = b1; this.b2 = b2;
            this.localizerMap = localizerMap;
            this.bsl1 = localizerMap.get(b1);
            this.bsl2 = localizerMap.get(b2);
            this.c1 = ensureCenter(s1.getRegion());
            this.c2 = ensureCenter(s2.getRegion());
            this.coord1 = bsl1.getSpineCoord(c1);
            this.coord2 = bsl2.getSpineCoord(c2);
        }
        private static Point ensureCenter(Region r) {
            if (r.getCenter()==null) r.setCenter(r.getGeomCenter(false)); // geom center is in absolute coordinates
            return r.getCenter();
        }
        static SpotPair get(List<SegmentedObject> selection, int structureIdx, Map<Region, SegmentedObject> spotMapBacteria, Map<SegmentedObject, BacteriaSpineLocalizer> localizerMap) {
            List<SegmentedObject> spots = selection.stream().filter(o -> o.getStructureIdx()==structureIdx).distinct().sorted().collect(Collectors.toList());
            if (spots.size()!=2) {
                Core.userLog("Select exactly two spots (currently selected: "+spots.size()+")");
                return null;
            }
            SegmentedObject s1 = spots.get(0), s2 = spots.get(1);
            if (s1.getFrame()==s2.getFrame()) {
                Core.userLog("The two selected spots must be at different frames");
                return null;
            }
            SegmentedObject b1 = spotMapBacteria.get(s1.getRegion()), b2 = spotMapBacteria.get(s2.getRegion());
            for (SegmentedObject[] sb : new SegmentedObject[][]{{s1, b1}, {s2, b2}}) {
                if (sb[1]==null) {
                    Core.userLog("Parent bacteria not found for spot: "+sb[0]);
                    return null;
                }
                if (localizerMap.get(sb[1])==null) {
                    Core.userLog("Spine could not be computed for bacteria: "+sb[1]+" (parent of spot: "+sb[0]+")");
                    return null;
                }
            }
            return new SpotPair(s1, s2, b1, b2, localizerMap);
        }
        /**
         * @return bacteria lineage from b1 to b2 or null if b2 is not a descendant of b1
         */
        List<SegmentedObject> lineage() {
            List<SegmentedObject> res = new ArrayList<>();
            SegmentedObject cur = b2;
            while (cur!=null && cur.getFrame()>b1.getFrame()) {
                res.add(cur);
                cur = cur.getPrevious();
            }
            if (cur!=b1) return null;
            res.add(b1);
            Collections.reverse(res);
            return res;
        }
        static String distToString(double raw, double corr, boolean projOnSameSide) {
            if (Double.isInfinite(raw)) return "could not be computed";
            return String.format("%.4f µm (projection only)", raw) + (projOnSameSide ? String.format(", %.4f µm (with rotation correction)", corr) : "");
        }
        static String toString(BacteriaSpineCoord c, double scale) {
            if (c==null) return "could not be computed";
            String res = String.format("curvilinear: %.3f/%.3f µm (normalized: %.3f), radial: %.3f µm (width: %.3f µm)", c.curvilinearCoord(false)*scale, c.spineLength()*scale, c.curvilinearCoord(true), c.radialCoord(false)*scale, c.spineRadius()*scale);
            if (c.radialCoord2()!=0 || c.halfThickness()!=0) res += c.halfThickness()>0 ? String.format(", height: %.3f µm (half-thickness: %.3f µm)", c.radialCoord2()*scale, c.halfThickness()*scale) : String.format(", second radial: %.3f µm, distance to spine: %.3f µm", c.radialCoord2()*scale, c.distanceToSpine()*scale);
            return res;
        }
        void log(DistanceComputationParameters distParams, boolean projOnSameSide, int maxGap, double maxDistFTF, double maxDistGC) {
            double scale = s1.getScaleXY();
            int gap = s2.getFrame() - s1.getFrame() - 1;
            List<String> lines = new ArrayList<>();
            lines.add("Spot projection: "+s1+" -> "+s2+" (frame gap: "+gap+")");
            s1.setAttribute("Curvilinear Coordinate", coord1==null? "could not be computed": MeasurementExtractor.numberFormater.apply(coord1.curvilinearCoord(false))+"/"+ MeasurementExtractor.numberFormater.apply(coord1.spineLength()));
            s1.setAttribute("Radial Coordinate", coord1==null? "could not be computed": MeasurementExtractor.numberFormater.apply(coord1.radialCoord(false))+"/"+ MeasurementExtractor.numberFormater.apply(coord1.spineRadius()));
            s2.setAttribute("Curvilinear Coordinate", coord2==null? "could not be computed": MeasurementExtractor.numberFormater.apply(coord2.curvilinearCoord(false))+"/"+ MeasurementExtractor.numberFormater.apply(coord2.spineLength()));
            s2.setAttribute("Radial Coordinate", coord2==null? "could not be computed": MeasurementExtractor.numberFormater.apply(coord2.radialCoord(false))+"/"+ MeasurementExtractor.numberFormater.apply(coord2.spineRadius()));
            List<SegmentedObject> lineage = lineage();
            String notLinkable = null; // reason why the two spots cannot be linked (lineage, distance, gap)
            if (lineage==null) {
                notLinkable = "bacteria "+b1+" and "+b2+" are not in the same lineage";
                lines.add("  "+notLinkable+": spots cannot be linked");
            } else {
                StringBuilder sb = new StringBuilder("  lineage: ").append(lineage.get(0));
                for (int i = 1; i<lineage.size(); ++i) sb.append(lineage.get(i).getTrackHead()!=lineage.get(i-1).getTrackHead() ? " -(division)-> " : " -> ").append(lineage.get(i));
                lines.add(sb.toString());
                BacteriaSpineCoord projCoord = BacteriaSpineLocalizer.transport(coord1, b1, b2, distParams.projectionType, localizerMap, false);
                proj = projCoord == null ? null : bsl2.project(projCoord, BacteriaSpineLocalizer.PROJECTION.IDENTITY);
                for (int i = 1; i<lineage.size(); ++i) {
                    SegmentedObject b = lineage.get(i);
                    BacteriaSpineLocalizer bsl = localizerMap.get(b);
                    if (bsl==null) continue;
                    BacteriaSpineCoord c = b==b2 ? projCoord : BacteriaSpineLocalizer.transport(coord1, b1, b, distParams.projectionType, localizerMap, false);
                    Point pb = c == null ? null : bsl.project(c, BacteriaSpineLocalizer.PROJECTION.IDENTITY);
                    if (pb!=null) projections.put(b, pb);
                }
                for (int i = 0; i<lineage.size()-1; ++i) {
                    SegmentedObject b = lineage.get(i);
                    BacteriaSpineLocalizer bsl = localizerMap.get(b);
                    if (bsl==null) continue;
                    BacteriaSpineCoord c = BacteriaSpineLocalizer.transportBackward(coord2, b2, b, distParams.projectionType, localizerMap, false);
                    Point pb = c == null ? null : bsl.project(c, BacteriaSpineLocalizer.PROJECTION.IDENTITY);
                    if (pb!=null) backwardProjections.put(b, pb);
                    if (b==b1) {
                        lines.add("  backward projected coordinate of destination spot: "+toString(c, scale));
                    }
                }
                lines.add("  source spot coordinate:       "+toString(coord1, scale));
                lines.add("  projected coordinate:         "+toString(projCoord, scale));
                lines.add("  destination spot coordinate:  "+toString(coord2, scale));
                BacteriaSpineLocalizer.PROJECTION pt = distParams.projectionType;
                Point bproj = backwardProjections.get(b1);
                double fwRaw = proj==null ? Double.POSITIVE_INFINITY : proj.dist(c2) * scale;
                double fwCorr = Math.sqrt(BacteriaSpineLocalizer.distanceSq(coord1, c2, b1, b2, pt, projOnSameSide, localizerMap, false));
                double bwRaw = bproj==null ? Double.POSITIVE_INFINITY : bproj.dist(c1) * scale;
                double bwCorr = Math.sqrt(BacteriaSpineLocalizer.distanceSqBackward(c1, coord2, b1, b2, pt, projOnSameSide, localizerMap, false));
                lines.add("  forward distance:  "+distToString(fwRaw, fwCorr, projOnSameSide));
                lines.add("  backward distance: "+distToString(bwRaw, bwCorr, projOnSameSide));
                double used = Math.sqrt(BacteriaSpineLocalizer.distanceSq(c1, coord1, c2, coord2, b1, b2, distParams.distanceMode, pt, projOnSameSide, localizerMap, false));
                if (Double.isInfinite(used)) {
                    notLinkable = "the distance ("+distParams.distanceMode+") could not be computed (spine coordinate could not be computed or projection is out of the bacteria)";
                    lines.add("  "+notLinkable+": spots cannot be linked");
                } else {
                    lines.add(String.format("  distance used (%s): %.4f µm", distParams.distanceMode, used));
                    NestedSpot n1 = new NestedSpot(s1.getRegion(), b1, localizerMap, distParams);
                    NestedSpot n2 = new NestedSpot(s2.getRegion(), b2, localizerMap, distParams);
                    double linkDist = Math.sqrt(n1.squareDistanceTo(n2));
                    if (gap>0) lines.add(String.format("  gap penalty: +%.4f µm", linkDist-used));
                    String status;
                    if (gap>maxGap) {
                        notLinkable = "the frame gap ("+gap+") is larger than the maximum frame gap ("+maxGap+")";
                        status = "gap is larger than maximum frame gap ("+maxGap+"): cannot be linked";
                    } else {
                        double thld = gap==0 ? maxDistFTF : maxDistGC;
                        if (linkDist>thld) notLinkable = String.format("the linking distance (%.4f µm) is larger than the %s (%.4f µm)", linkDist, gap==0 ? "maximum linking distance (FTF)" : "maximum linking distance", thld);
                        status = String.format("threshold: %.4f µm -> %s", thld, linkDist<=thld ? "can be linked" : "too far to be linked");
                    }
                    lines.add(String.format("  linking distance: %.4f µm (%s)", linkDist, status));
                }
            }
            lines.addAll(linkDiagnosis(distParams, gap, notLinkable));
            for (String l : lines) {
                Core.userLog(l);
                logger.info(l);
            }
        }
        /**
         * Explains why the two spots are linked or not in the tracking result: lineage, distance or gap ({@param notLinkable}), otherwise quality of the spots (low-quality spots rules) and links of the spots (gap closing only links track ends to track starts)
         * @param notLinkable reason why the spots cannot be linked (lineage, distance, gap), or null if they can be linked
         */
        List<String> linkDiagnosis(DistanceComputationParameters distParams, int gap, String notLinkable) {
            List<String> lines = new ArrayList<>();
            boolean qualityUsed = distParams.qualityThreshold > Double.NEGATIVE_INFINITY; // only when segmentation and tracking are run together
            boolean lq1 = qualityUsed && s1.getRegion().getQuality() < distParams.qualityThreshold, lq2 = qualityUsed && s2.getRegion().getQuality() < distParams.qualityThreshold;
            if (qualityUsed) lines.add(String.format("  spot quality: source %.3f (%s), destination %.3f (%s) (threshold: %.3f)", s1.getRegion().getQuality(), lq1?"low quality":"high quality", s2.getRegion().getQuality(), lq2?"low quality":"high quality", distParams.qualityThreshold));
            else lines.add("  spot quality: not used (tracking only: all spots are high quality)");
            SegmentedObject next1 = s1.getNext(), prev1 = s1.getPrevious(), prev2 = s2.getPrevious(), next2 = s2.getNext();
            lines.add("  links in the tracking result: source: previous="+prev1+" next="+next1+" ; destination: previous="+prev2+" next="+next2);
            if (next1==s2 || prev2==s1) {
                lines.add("  -> the two spots are linked");
                return lines;
            }
            if (notLinkable!=null) {
                lines.add("  -> not linked: "+notLinkable);
                return lines;
            }
            List<String> reasons = new ArrayList<>();
            if (next1!=null) reasons.add("the source spot is linked to "+next1+" (frame "+next1.getFrame()+"): links across a gap are only created between the end of a track and the start of another track (unless splitting is allowed)");
            if (prev2!=null) reasons.add("the destination spot is linked from "+prev2+" (frame "+prev2.getFrame()+"): links across a gap are only created between the end of a track and the start of another track (unless merging is allowed)");
            if (gap>=2 && ((lq1 && prev1==null) || (lq2 && next2==null))) reasons.add("a link across 2 or more missing frames is removed when it starts a track with a low-quality spot or ends a track with a low-quality spot: here the "+(lq1 && prev1==null ? "source spot is a low-quality spot that starts a track" : "destination spot is a low-quality spot that ends a track"));
            if (reasons.isEmpty()) reasons.add("both spots are free track ends: the link was probably not chosen because a competing link of lower cost involving one of the two spots was chosen in the global assignment, or because of the processing of low-quality spots (removal of low-quality spots that cannot be linked to high-quality spots)");
            for (String r : reasons) lines.add("  -> not linked: "+r);
            return lines;
        }
        void displayOverlay(OverlayDisplayer disp) {
            if (disp==null) {
                logger.info("no overlay displayer available");
                return;
            }
            disp.hideLabileObjects();
            // selected spots: default color
            for (SegmentedObject s : new SegmentedObject[]{s1, s2}) disp.displayContours(s.getRegion().duplicate().translate(s.getParent().getBounds().duplicate().reverseOffset()), s.getFrame(), 0, 0, Color.cyan, false);
            // projections of the source spot in each bacteria of the lineage: orange
            projections.forEach((b, p) -> disp.displayContours(projectedSpot(s1, c1, p, b.getParent().getBounds()), b.getFrame(), 0, 0, Color.ORANGE, false));
            // backward projections of the destination spot in each bacteria of the lineage: orange
            backwardProjections.forEach((b, p) -> disp.displayContours(projectedSpot(s2, c2, p, b.getParent().getBounds()), b.getFrame(), 0, 0, Color.ORANGE, false));
            disp.updateDisplay();
        }
        /**
         * @return {@param spot} (with center {@param center}) moved to {@param position} (absolute coordinates), relative to {@param parentOffset}
         */
        static Region projectedSpot(SegmentedObject spot, Point center, Point position, Offset parentOffset) {
            Region source = spot.getRegion();
            if (source instanceof Spot) {
                Spot s = (Spot)source;
                Point rel = new Point(position.get(0) - parentOffset.xMin(), position.get(1) - parentOffset.yMin(), (position.numDimensions()>2 ? position.get(2) : center.getWithDimCheck(2)) - parentOffset.zMin());
                return new Spot(rel, s.getRadius(), s.getAspectRatioZ(), 0, 1, s.is2D(), s.getScaleXY(), s.getScaleZ());
            } else { // translate source region (pixel precision)
                int dx = (int)Math.round(position.get(0) - center.get(0)), dy = (int)Math.round(position.get(1) - center.get(1));
                int dz = position.numDimensions()>2 && center.numDimensions()>2 ? (int)Math.round(position.get(2) - center.get(2)) : 0;
                return source.duplicate().translate(new SimpleOffset(dx - parentOffset.xMin(), dy - parentOffset.yMin(), dz - parentOffset.zMin()));
            }
        }
        void displaySpines() {
            SpineOverlayDrawer drawer = SpineOverlayDrawer.get();
            if (drawer==null) {
                Core.userLog("Spine drawer not available");
                return;
            }
            SegmentedObject mc1 = b1.getParent(), mc2 = b2.getParent();
            Object spineDest = drawer.getSpineOverlay(drawer.trimSpine(bsl2.spine, 0.3), mc2.getBounds(), "blue", "yellow", 0.5);
            drawer.drawPoint(spineDest, mc2.getBounds(), c2, "green", 2);
            if (proj!=null) drawer.drawPoint(spineDest, mc2.getBounds(), proj, "orange", 2);
            Object spineSource = drawer.getSpineOverlay(drawer.trimSpine(bsl1.spine, 0.3), mc1.getBounds(), "blue", "yellow", 0.5);
            drawer.drawPoint(spineSource, mc1.getBounds(), c1, "orange", 2);
            drawer.display("Source", mc1.getRawImage(s1.getStructureIdx()), spineSource);
            drawer.display("Destination", mc2.getRawImage(s1.getStructureIdx()), spineDest);
        }
    }

    private static void trimLQExtremityWithGaps(LAPLinker<NestedSpot> tmi, double gapTolerance, boolean start, boolean end) {
        long t0 = System.currentTimeMillis();
        //--gapTolerance;
        Set<DefaultWeightedEdge> toRemove = new HashSet<>();
        for (DefaultWeightedEdge e : tmi.getEdges()) {
            if (toRemove.contains(e)) continue;
            addLQSpot(tmi, e, gapTolerance, start, end, toRemove, true);
        }
        tmi.logGraphStatus("before trim extremities ("+toRemove.size()+")", 0);
        tmi.removeFromGraph(toRemove, null, false);
        long t1 = System.currentTimeMillis();
        tmi.logGraphStatus("trim extremities ("+toRemove.size()+")", t1-t0);
    }
    private static boolean addLQSpot(LAPLinker<NestedSpot> tmi, DefaultWeightedEdge e, double gapTolerance, boolean start, boolean end, Set<DefaultWeightedEdge> toRemove, boolean wholeTrack) {
        //if (true) return false;
        NestedSpot s = tmi.getObject(e, true);
        NestedSpot t = tmi.getObject(e, false);
        //logger.debug("check trim: {}({})->{}({}) no gap? {}", s, s.lowQuality?"LQ":"HQ", t, t.lowQuality?"LQ":"HQ",t.frame-s.frame-1<gapTolerance );
        if (t.getFrame()-s.getFrame()-1<gapTolerance) return false; // no gap
        if (start && s.isLowQuality()) {
            NestedSpot prev = tmi.getPrevious(s);
            if (prev==null || toRemove.contains(tmi.getEdge(prev, s))) { // start of track -> remove edge
                //logger.debug("start trim {}->{}", s, t);
                toRemove.add(e);
                if (wholeTrack) {
                    // check if following edge verify same conditions
                    NestedSpot n = tmi.getNext(t);
                    DefaultWeightedEdge nextEdge = tmi.getEdge(t, n);
                    //logger.debug("start trim {}->{}, check trim: {}->{} edge null? {}, LQ: {}, np gap{}", s, t, t, n, nextEdge==null, t.lowQuality, n.frame-t.frame-1<=gapTolerance);
                    while(n!=null && nextEdge!=null && addLQSpot(tmi, nextEdge, gapTolerance, start, end, toRemove, false)) {
                        NestedSpot nn = tmi.getNext(n);
                        nextEdge = tmi.getEdge(n, nn);
                        //logger.debug("start trim {}->{}, check trim: {}->{} edge null? {}", s, t, n, nn, nextEdge==null);
                        n=nn;
                    }
                }
                return true;
            } 
        }
        if (end && t.isLowQuality()) {
            NestedSpot next = tmi.getNext(t);
            if (next==null || toRemove.contains(tmi.getEdge(t, next))) {
                //logger.debug("end trim {}->{}", s, t);
                toRemove.add(e);
                if (wholeTrack) {
                    // check if previous edge verify same conditions
                    NestedSpot p = tmi.getPrevious(s);
                    DefaultWeightedEdge prevEdge = tmi.getEdge(p, s);
                    //logger.debug("end trim {}->{}, check trim: {}->{} edge null? {}, LQ: {}, np gap{}", s, t, p, s, prevEdge==null, t.lowQuality, p.frame-s.frame-1<=gapTolerance);
                    while(p!=null && prevEdge!=null && addLQSpot(tmi, prevEdge, gapTolerance, start, end, toRemove, false)) {
                        NestedSpot pp = tmi.getPrevious(p);
                        prevEdge = tmi.getEdge(pp, p);
                        //logger.debug("end trim {}->{}, check trim: {}->{} edge null? {}", s, p, s, pp, prevEdge==null);
                        p=pp;
                    }
                }
                return true;
            }
        }
        return false;
    }

    private static void removeUnlinkedLQSpots(List<SegmentedObject> parentTrack, int structureIdx, LAPLinker<NestedSpot> tmi, SegmentedObjectFactory factory) {
        Map<SegmentedObject, List<SegmentedObject>> allTracks = SegmentedObjectUtils.getAllTracks(parentTrack, structureIdx);
        Set<SegmentedObject> parentsToRelabel = new HashSet<>();
        int eraseCount = 0;
        for (List<SegmentedObject> list : allTracks.values()) {
            boolean hQ = false;
            for (SegmentedObject o : list) {
                NestedSpot s = tmi.graphObjectMapper.getGraphObject(o.getRegion());
                if (s!=null && !s.isLowQuality()) {
                    hQ = true;
                    break;
                }
            }
            if (!hQ) { // erase track
                for (SegmentedObject o : list) {
                    factory.removeFromParent(o);
                    tmi.removeObject(o.getRegion(), o.getFrame());
                    parentsToRelabel.add(o.getParent());
                    eraseCount++;
                }
            }
        }
        for (SegmentedObject p : parentsToRelabel) factory.relabelChildren(p);
        logger.debug("erased LQ spots: {}", eraseCount);
    }
    
    private static void putNext(SegmentedObject prev, List<SegmentedObject> bucket) {
        bucket.clear();
        SegmentedObject nextP = prev.getParent().getNext();
        if (nextP==null) return;
        nextP.getChildren(prev.getStructureIdx()).filter(o->prev.equals(o.getPrevious())).forEachOrdered(bucket::add);
    }
    
    /**
     * No hint of its own: the parameters of the linking algorithm and of its object selection have their hints (e.g. ILPLinker: distance scale, costs, minimal score)
     */
    @Override
    public java.util.List<bacmman.processing.optimization.OptimizationHint> getOptimizationHints() {
        return new java.util.ArrayList<>();
    }

    @Override
    public Parameter[] getParameters() {
        return parameters;
    }


    @Override
    public ProcessingPipeline.PARENT_TRACK_MODE parentTrackMode() {
        return ProcessingPipeline.PARENT_TRACK_MODE.SINGLE_INTERVAL;
    }

    // testable
    Map<SegmentedObject, TestDataStore> stores;
    @Override public void setTestDataStore(Map<SegmentedObject, TestDataStore> stores) {
        this.stores=  stores;
    }
    
}
