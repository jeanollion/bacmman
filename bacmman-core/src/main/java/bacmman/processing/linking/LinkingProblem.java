package bacmman.processing.linking;

import bacmman.data_structure.GraphObject;
import bacmman.data_structure.Region;
import bacmman.processing.matching.GraphObjectMapper;
import bacmman.processing.matching.trackmate.Spot;
import bacmman.utils.UnaryPair;

import java.util.*;
import java.util.function.ToDoubleBiFunction;
import java.util.function.ToDoubleFunction;
import java.util.stream.Collectors;

/**
 * Description of a linking problem, independent of the solver (see {@link bacmman.plugins.Linker}).
 * <ul>
 *     <li>objects, registered with their region in a {@link GraphObjectMapper} so that the result can be written with {@link bacmman.processing.matching.ObjectGraph#setTrackLinks}</li>
 *     <li>a custom square distance between two objects (as {@link Spot#squareDistanceTo}), +∞ if they cannot be linked. It may include a gap penalty</li>
 *     <li>structural options: maximal distances, maximal gap, splits and merges (only between successive frames)</li>
 *     <li>optional: object quality, link-event probabilities, temporal borders, pinned links (exclusive or not), required objects</li>
 * </ul>
 * @param <S> graph object type
 */
public class LinkingProblem<S extends GraphObject<S>> {
    final GraphObjectMapper<S> mapper;
    final ToDoubleBiFunction<S, S> squareDistance;
    double maxDistance = Double.POSITIVE_INFINITY;
    double distanceScale = Double.NaN;
    double gapDistancePenalty = 0;
    double maxDistanceGap = Double.NaN;
    int maxGap = 0;
    boolean allowSplit = false, allowMerge = false;
    double splitDistance = Double.NaN, mergeDistance = Double.NaN;
    ToDoubleFunction<S> quality;
    double minQuality = Double.NEGATIVE_INFINITY;
    double qualityThreshold = Double.NEGATIVE_INFINITY;
    double secondaryMinQuality = Double.NaN;
    ToDoubleBiFunction<S, S> linkProbability;
    EventProbabilityProvider<S> eventProbabilities;
    BorderInfo<S> borderInfo, trackLengthBorderInfo;
    java.util.function.Function<S, bacmman.data_structure.SegmentedObject> segmentedObjects;
    final Set<UnaryPair<S>> pinnedLinks = new HashSet<>();
    /** pinned links that exclude the other links of their objects (subset of {@link #pinnedLinks}) */
    final Set<UnaryPair<S>> exclusivePinnedLinks = new HashSet<>();
    final Set<S> requiredObjects = new HashSet<>();
    java.util.function.Function<S, double[]> position;
    double searchRadius = Double.NaN;
    double distanceUnit = 1;
    final List<List<S>> coverGroups = new ArrayList<>();
    ToDoubleFunction<S> rewardScale, objectCostOffset;
    ToDoubleBiFunction<S, S> linkCostOffset;

    /**
     * @param mapper contains all objects of the problem with their regions
     * @param squareDistance square distance between a source object (earlier frame) and a target object (later frame); +∞ if they cannot be linked. May include a gap penalty
     */
    /** whether the linking must stop (e.g. cancelled parameter optimization), see {@link #checkCancelled} */
    static final java.util.function.BooleanSupplier NOT_CANCELLABLE = () -> false;
    java.util.function.BooleanSupplier cancellation = NOT_CANCELLABLE;

    /** @param cancellation whether the linking must stop; null: never */
    public LinkingProblem<S> setCancellation(java.util.function.BooleanSupplier cancellation) {
        this.cancellation = cancellation == null ? NOT_CANCELLABLE : cancellation;
        return this;
    }

    /** @return whether the linking can be cancelled (linkers may then watch long computations) */
    public boolean isCancellable() {
        return cancellation != NOT_CANCELLABLE;
    }

    public boolean isCancelled() {
        return cancellation.getAsBoolean();
    }

    /** throws {@link bacmman.processing.optimization.OptimizationCancelledException} if the linking was cancelled (linkers call it between steps) */
    public void checkCancelled() {
        if (isCancelled()) throw new bacmman.processing.optimization.OptimizationCancelledException();
    }

    public LinkingProblem(GraphObjectMapper<S> mapper, ToDoubleBiFunction<S, S> squareDistance) {
        this.mapper = Objects.requireNonNull(mapper);
        this.squareDistance = Objects.requireNonNull(squareDistance);
    }

    /**
     * Problem whose distance is {@link Spot#squareDistanceTo}
     */
    public static <S extends Spot<S>> LinkingProblem<S> ofSpots(GraphObjectMapper<S> mapper) {
        return new LinkingProblem<>(mapper, (s, t) -> s.squareDistanceTo(t));
    }

    // setters
    /**
     * @param maxDistance maximal distance between objects of successive frames
     */
    public LinkingProblem<S> setMaxDistance(double maxDistance) {
        this.maxDistance = maxDistance;
        return this;
    }

    /**
     * @param maxGap maximal number of consecutive frames where an object can be missing (0 = links only between successive frames)
     * @param maxDistanceGap maximal distance for links across gaps (including the gap penalty if the distance has one). NaN: same as {@link #getMaxDistance()}
     */
    public LinkingProblem<S> setGaps(int maxGap, double maxDistanceGap) {
        if (maxGap < 0) throw new IllegalArgumentException("Max gap must be >= 0");
        this.maxGap = maxGap;
        this.maxDistanceGap = maxDistanceGap;
        return this;
    }

    /**
     * Splits and merges are only allowed between successive frames
     */
    public LinkingProblem<S> setSplitAndMerge(boolean allowSplit, boolean allowMerge) {
        this.allowSplit = allowSplit;
        this.allowMerge = allowMerge;
        return this;
    }

    /**
     * @param distance maximal distance of split and merge links (see {@link #setSplitDistance}, {@link #setMergeDistance})
     */
    public LinkingProblem<S> setSplitMergeDistance(double distance) {
        this.splitDistance = distance;
        this.mergeDistance = distance;
        return this;
    }

    /**
     * @param distance maximal distance of split links (successive frames), e.g. between a mother cell and its daughters, which can be larger than the motion between successive frames. Pairs whose distance is between {@link #getMaxDistance()} and this value can only be used as split links. NaN: same as the maximal distance
     */
    public LinkingProblem<S> setSplitDistance(double distance) {
        this.splitDistance = distance;
        return this;
    }

    /**
     * @param distance maximal distance of merge links (successive frames). Pairs whose distance is between {@link #getMaxDistance()} and this value can only be used as merge links. NaN: same as the maximal distance
     */
    public LinkingProblem<S> setMergeDistance(double distance) {
        this.mergeDistance = distance;
        return this;
    }

    /** @return maximal distance of split links (at least the maximal distance) */
    public double getSplitDistance() {
        return Double.isNaN(splitDistance) ? maxDistance : Math.max(maxDistance, splitDistance);
    }

    /** @return maximal distance of merge links (at least the maximal distance) */
    public double getMergeDistance() {
        return Double.isNaN(mergeDistance) ? maxDistance : Math.max(maxDistance, mergeDistance);
    }

    /** @return maximal distance of the split links (if splits are allowed) and of the merge links (if merges are allowed), at least the maximal distance */
    public double getSplitMergeDistance() {
        return Math.max(allowSplit ? getSplitDistance() : maxDistance, allowMerge ? getMergeDistance() : maxDistance);
    }

    /**
     * @return square distance if the two objects (successive frames) can only be linked by a split or merge link (distance between the maximal distance and the split or merge distance), +∞ otherwise. See {@link #canBeSplitLink}, {@link #canBeMergeLink}
     */
    public double eventOnlyLinkSquareDistance(S source, S target) {
        if (source.getFrame() > target.getFrame()) return eventOnlyLinkSquareDistance(target, source);
        if (!(allowSplit || allowMerge) || target.getFrame() - source.getFrame() != 1) return Double.POSITIVE_INFINITY;
        double sd = getSplitMergeDistance();
        if (sd <= maxDistance) return Double.POSITIVE_INFINITY;
        double d2 = squareDistance(source, target);
        return d2 > maxDistance * maxDistance && d2 <= sd * sd ? d2 : Double.POSITIVE_INFINITY;
    }

    /** @return whether a link of square distance {@param squareDistance} between successive frames can be a link of a split */
    public boolean canBeSplitLink(double squareDistance) {
        double d = getSplitDistance();
        return allowSplit && squareDistance <= d * d;
    }

    /** @return whether a link of square distance {@param squareDistance} between successive frames can be a link of a merge */
    public boolean canBeMergeLink(double squareDistance) {
        double d = getMergeDistance();
        return allowMerge && squareDistance <= d * d;
    }

    /**
     * @param quality quality of each object (higher = more reliable)
     * @param minQuality objects with lower quality are removed before linking
     * @param qualityThreshold objects with quality at least equal to this value are high-quality objects (used by track-level rules)
     */
    public LinkingProblem<S> setQuality(ToDoubleFunction<S> quality, double minQuality, double qualityThreshold) {
        this.quality = quality;
        this.minQuality = minQuality;
        this.qualityThreshold = qualityThreshold;
        return this;
    }

    /**
     * Secondary objects: objects whose quality is lower than the minimal quality (see {@link #setQuality}) but at least {@param secondaryMinQuality}. They are not objects of the problem ({@link #getObjectsByFrame()}), but linkers that support them can use them in a restricted way, e.g. only to fill a gap of a track or to extend a track (see {@link #getObjectsByFrame(boolean)}).
     * @param secondaryMinQuality NaN: no secondary objects
     */
    public LinkingProblem<S> setSecondaryMinQuality(double secondaryMinQuality) {
        this.secondaryMinQuality = secondaryMinQuality;
        return this;
    }

    /**
     * @param linkProbability calibrated probability that a candidate link (source: earlier frame, target: later frame) is a true link, e.g. from a logistic model of the distance, the gap and the qualities; used by linkers that support it (cost -w log P)
     */
    public LinkingProblem<S> setLinkProbability(ToDoubleBiFunction<S, S> linkProbability) {
        this.linkProbability = linkProbability;
        return this;
    }

    /**
     * @return probability that the link between {@param source} and {@param target} is true, NaN if the problem has no link probability
     */
    public double getLinkProbability(S source, S target) {
        if (linkProbability == null) return Double.NaN;
        return source.getFrame() > target.getFrame() ? linkProbability.applyAsDouble(target, source) : linkProbability.applyAsDouble(source, target);
    }

    public boolean hasLinkProbability() {
        return linkProbability != null;
    }

    public boolean hasSecondaryObjects() {
        return quality != null && !Double.isNaN(secondaryMinQuality) && secondaryMinQuality < minQuality;
    }

    /**
     * @return whether {@param object} is a secondary object (see {@link #setSecondaryMinQuality})
     */
    public boolean isSecondary(S object) {
        if (!hasSecondaryObjects()) return false;
        double q = quality.applyAsDouble(object);
        return q < minQuality && q >= secondaryMinQuality;
    }

    /**
     * @param qualityThreshold objects with quality at least equal to this value are high-quality objects (used by quality rules of linkers)
     */
    public LinkingProblem<S> setQualityThreshold(double qualityThreshold) {
        this.qualityThreshold = qualityThreshold;
        return this;
    }

    /**
     * @param unit value of one distance unit of the linker parameters, in the units of the distance function (e.g. the pixel size in µm if linker distances are given in pixels and the distance function is in µm). Used by {@link bacmman.plugins.Linker#configure}
     */
    public LinkingProblem<S> setDistanceUnit(double unit) {
        this.distanceUnit = unit;
        return this;
    }

    public double getDistanceUnit() {
        return distanceUnit;
    }

    public LinkingProblem<S> setEventProbabilities(EventProbabilityProvider<S> eventProbabilities) {
        this.eventProbabilities = eventProbabilities;
        return this;
    }

    public LinkingProblem<S> setBorderInfo(BorderInfo<S> borderInfo) {
        this.borderInfo = borderInfo;
        return this;
    }

    /**
     * @param borderInfo borders used by track-length constraints and costs (a track that starts at a start border, or ends at an end border, is only penalized for being too long). null: same as {@link #getBorderInfo()}
     */
    public LinkingProblem<S> setSegmentedObjects(java.util.function.Function<S, bacmman.data_structure.SegmentedObject> segmentedObjects) {
        this.segmentedObjects = segmentedObjects;
        return this;
    }

    /** @return the segmented object of each object of the problem (used e.g. by borders defined by an object class), null if unknown. Default: the object itself if it is a segmented object */
    public java.util.function.Function<S, bacmman.data_structure.SegmentedObject> getSegmentedObjects() {
        if (segmentedObjects != null) return segmentedObjects;
        return s -> s instanceof bacmman.data_structure.SegmentedObject ? (bacmman.data_structure.SegmentedObject) s : null;
    }

    public LinkingProblem<S> setTrackLengthBorderInfo(BorderInfo<S> borderInfo) {
        this.trackLengthBorderInfo = borderInfo;
        return this;
    }

    /**
     * Links that must be part of the solution (e.g. manually edited links)
     */
    public LinkingProblem<S> addPinnedLink(S source, S target) {
        return addPinnedLink(source, target, false);
    }

    /**
     * Link that must be part of the solution
     * @param exclusive whether the exclusive pinned links of an object are its only links on that side: the earlier object has no other next link than its exclusive pinned links, the later object no other previous link. Used to fix the consistent part of a first linking (e.g. greedy) so that the solver only decides the ambiguous part: a continuation is one exclusive link, a division two (or more) exclusive links from the mother, a merge two exclusive links to the merged object. The other candidate links of these objects are not created, so that the candidate graph falls apart into small components. Not exclusive (e.g. manually edited links): the objects may have other links
     */
    public LinkingProblem<S> addPinnedLink(S source, S target, boolean exclusive) {
        if (source.getFrame() == target.getFrame()) throw new IllegalArgumentException("a pinned link must join objects of different frames: " + source + " " + target);
        UnaryPair<S> p = source.getFrame() > target.getFrame() ? new UnaryPair<>(target, source) : new UnaryPair<>(source, target);
        pinnedLinks.add(p);
        if (exclusive) exclusivePinnedLinks.add(p);
        return this;
    }

    /**
     * Object that must be kept by the solver whatever its cost, when the solver selects objects (with exclusive groups, the other objects of its groups are discarded)
     */
    public LinkingProblem<S> addRequiredObject(S object) {
        requiredObjects.add(object);
        return this;
    }

    public boolean isRequired(S object) {
        return requiredObjects.contains(object);
    }

    public boolean hasRequiredObjects() {
        return !requiredObjects.isEmpty();
    }

    /**
     * @return pinned links (earlier object, later object) that are exclusive (see {@link #addPinnedLink(GraphObject, GraphObject, boolean)})
     */
    public Set<UnaryPair<S>> getExclusivePinnedLinks() {
        return Collections.unmodifiableSet(exclusivePinnedLinks);
    }

    /**
     * Consistency of the pinned links and required objects with the objects of the candidate graph ({@param objects}), the allowed events and the exclusive groups.
     * @throws IllegalArgumentException when they make the problem infeasible: several pinned links on the same side of an object while the matching event (split / merge) is not allowed, or across a gap; a split whose child is also a merge (many-to-many); a pinned link on the side of an object that has exclusive pinned links on that side; several required objects (or objects of pinned links) in the same exclusive group
     * @return warnings (the problem stays feasible): pinned links or required objects that are not objects of the graph (ignored), pinned links on an object of an exclusive group (the link decides the alternative)
     */
    public List<String> checkConsistency(Set<S> objects) {
        List<String> warnings = new ArrayList<>();
        Map<S, List<UnaryPair<S>>> out = new HashMap<>(), in = new HashMap<>();
        Set<S> forced = new HashSet<>();
        for (UnaryPair<S> p : pinnedLinks) {
            if (!objects.contains(p.key) || !objects.contains(p.value)) {
                warnings.add("pinned link " + p.key + "->" + p.value + " ignored: object not in the problem (e.g. below the minimal quality)");
                continue;
            }
            out.computeIfAbsent(p.key, k -> new ArrayList<>()).add(p);
            in.computeIfAbsent(p.value, k -> new ArrayList<>()).add(p);
            forced.add(p.key);
            forced.add(p.value);
        }
        for (int side = 0; side < 2; ++side) {
            boolean forward = side == 0;
            for (Map.Entry<S, List<UnaryPair<S>>> e : (forward ? out : in).entrySet()) {
                List<UnaryPair<S>> links = e.getValue();
                long exclusive = links.stream().filter(exclusivePinnedLinks::contains).count();
                if (exclusive > 0 && exclusive < links.size()) throw new IllegalArgumentException("object " + e.getKey() + " has exclusive and non-exclusive pinned " + (forward ? "next" : "previous") + " links: " + links);
                if (links.size() < 2) continue;
                if (forward ? !allowSplit : !allowMerge) throw new IllegalArgumentException("object " + e.getKey() + " has " + links.size() + " pinned " + (forward ? "next links but splits" : "previous links but merges") + " are not allowed");
                for (UnaryPair<S> p : links) {
                    if (p.value.getFrame() - p.key.getFrame() != 1) throw new IllegalArgumentException((forward ? "split" : "merge") + " link " + p.key + "->" + p.value + " across a gap: splits and merges are only between successive frames");
                    if (forward && in.getOrDefault(p.value, Collections.emptyList()).size() > 1) throw new IllegalArgumentException("pinned link " + p.key + "->" + p.value + " is both a split link and a merge link");
                }
            }
        }
        for (S r : requiredObjects) {
            if (objects.contains(r)) forced.add(r);
            else warnings.add("required object " + r + " ignored: not in the problem (e.g. below the minimal quality)");
        }
        for (List<S> g : coverGroups) {
            List<S> f = g.stream().filter(forced::contains).collect(Collectors.toList());
            if (f.size() > 1) throw new IllegalArgumentException("objects " + f + " of the same exclusive group are all required or linked by pinned links");
            if (f.size() == 1 && !requiredObjects.contains(f.get(0))) warnings.add("pinned link on " + f.get(0) + ", which belongs to an exclusive group: the link decides the alternative");
        }
        return warnings;
    }

    /**
     * Limits candidate links to pairs of objects whose positions are within {@param searchRadius} (euclidean distance, e.g. center to center): the distance function is only evaluated for these pairs.
     * Without this, all pairs of objects within the frame range are evaluated. The radius must be an upper bound of the position distance of any pair that can be linked (including across gaps); with a distance that corrects for motion (e.g. predicted displacement), add the largest displacement.
     * @param position position of an object (2 or 3 coordinates)
     */
    public LinkingProblem<S> setCandidateSearch(java.util.function.Function<S, double[]> position, double searchRadius) {
        this.position = position;
        this.searchRadius = searchRadius;
        return this;
    }

    public boolean hasCandidateSearch() {
        return position != null && Double.isFinite(searchRadius);
    }

    public java.util.function.Function<S, double[]> getPositionFunction() {
        return position;
    }

    public double getSearchRadius() {
        return searchRadius;
    }

    /**
     * Segmentation alternatives: the objects of a group are mutually exclusive (e.g. an object of the initial segmentation and the hypotheses that overlap it: its parts, its merges with neighbors). A solver that selects objects keeps at most one object of each group; a solver that keeps all objects keeps exactly one (each group is a region that must be covered once). An object can belong to several groups
     */
    public LinkingProblem<S> addCoverGroup(Collection<S> group) {
        if (group.size() > 1) coverGroups.add(new ArrayList<>(group));
        return this;
    }

    public List<List<S>> getCoverGroups() {
        return Collections.unmodifiableList(coverGroups);
    }

    public boolean hasCoverGroups() {
        return !coverGroups.isEmpty();
    }

    /**
     * @param rewardScale multiplies the reward of keeping an object (e.g. the number of objects of the initial segmentation covered by a merge hypothesis, or the size proportion of a part of a split hypothesis), so that alternatives covering the same region have comparable rewards. null: 1
     * @param costOffset additional cost of keeping an object (e.g. cost of a segmentation hypothesis). null: 0
     */
    public LinkingProblem<S> setObjectCostModifiers(ToDoubleFunction<S> rewardScale, ToDoubleFunction<S> costOffset) {
        this.rewardScale = rewardScale;
        this.objectCostOffset = costOffset;
        return this;
    }

    /**
     * @param linkCost additional cost of a link from a source object to a later target object (e.g. calibrated evidence of the link), added to the distance cost of the solver. null: 0
     */
    public LinkingProblem<S> setLinkCostOffset(ToDoubleBiFunction<S, S> linkCost) {
        this.linkCostOffset = linkCost;
        return this;
    }

    public double getLinkCostOffset(S source, S target) {
        return linkCostOffset == null ? 0 : linkCostOffset.applyAsDouble(source, target);
    }

    public double getRewardScale(S object) {
        return rewardScale == null ? 1 : rewardScale.applyAsDouble(object);
    }

    public double getObjectCostOffset(S object) {
        return objectCostOffset == null ? 0 : objectCostOffset.applyAsDouble(object);
    }

    // getters
    public GraphObjectMapper<S> getMapper() {
        return mapper;
    }

    /**
     * @return objects of the problem whose quality is at least {@link #getMinQuality()}, by frame
     */
    public SortedMap<Integer, List<S>> getObjectsByFrame() {
        return getObjectsByFrame(false);
    }

    /**
     * @param withSecondary whether secondary objects are included (see {@link #setSecondaryMinQuality})
     * @return objects of the problem (quality at least {@link #getMinQuality()}), and secondary objects if {@param withSecondary}, by frame
     */
    public SortedMap<Integer, List<S>> getObjectsByFrame(boolean withSecondary) {
        double minQ = withSecondary && hasSecondaryObjects() ? secondaryMinQuality : minQuality;
        return mapper.graphObjects().stream()
                .filter(o -> quality == null || quality.applyAsDouble(o) >= minQ)
                .collect(Collectors.groupingBy(GraphObject::getFrame, TreeMap::new, Collectors.toList()));
    }

    /**
     * @return square distance between {@param source} and {@param target}, whatever their frame order. +∞ if they cannot be linked
     */
    public double squareDistance(S source, S target) {
        if (source.getFrame() > target.getFrame()) return squareDistance(target, source);
        double d2 = squareDistance.applyAsDouble(source, target);
        if (Double.isNaN(d2)) return Double.POSITIVE_INFINITY;
        int gap = target.getFrame() - source.getFrame() - 1;
        if (gap > 0 && gapDistancePenalty > 0 && Double.isFinite(d2)) {
            double d = Math.sqrt(d2) + gap * gapDistancePenalty;
            return d * d;
        }
        return d2;
    }

    /**
     * @param penalty added to the distance of links across missing frames, for each missing frame (distance unit of the problem): links between successive frames are favoured. The penalized distance is compared to the maximal distance and used by the distance costs
     */
    public LinkingProblem<S> setGapDistancePenalty(double penalty) {
        this.gapDistancePenalty = penalty;
        return this;
    }

    public double getGapDistancePenalty() {
        return gapDistancePenalty;
    }

    /**
     * @return square distance if the two objects can be linked according to the maximal distances and the maximal gap, +∞ otherwise
     */
    public double linkSquareDistance(S source, S target) {
        if (source.getFrame() > target.getFrame()) return linkSquareDistance(target, source);
        int frameDiff = target.getFrame() - source.getFrame();
        if (frameDiff <= 0 || frameDiff > maxGap + 1) return Double.POSITIVE_INFINITY;
        double d2 = squareDistance(source, target);
        double maxD = frameDiff == 1 ? maxDistance : getMaxDistanceGap();
        return d2 <= maxD * maxD ? d2 : Double.POSITIVE_INFINITY;
    }

    public double getMaxDistance() {
        return maxDistance;
    }

    /**
     * @param distanceScale typical distance between an object and its next position (e.g. median displacement of true links between successive frames): unit of the distances of the link costs and of the link probability model. NaN or ≤ 0: the maximal distance between successive frames ({@link #getMaxDistance()})
     */
    public LinkingProblem<S> setDistanceScale(double distanceScale) {
        this.distanceScale = distanceScale;
        return this;
    }

    /** @return whether a distance scale is set (otherwise the maximal distance is the scale) */
    public boolean hasDistanceScale() {
        return !Double.isNaN(distanceScale) && distanceScale > 0;
    }

    /** @return the distance scale (see {@link #setDistanceScale}) */
    public double getDistanceScale() {
        return Double.isNaN(distanceScale) || distanceScale <= 0 ? maxDistance : distanceScale;
    }

    public double getMaxDistanceGap() {
        return Double.isNaN(maxDistanceGap) ? maxDistance : maxDistanceGap;
    }

    public int getMaxGap() {
        return maxGap;
    }

    public boolean allowSplit() {
        return allowSplit;
    }

    public boolean allowMerge() {
        return allowMerge;
    }

    public boolean hasQuality() {
        return quality != null;
    }

    public double getQuality(S object) {
        return quality == null ? Double.NaN : quality.applyAsDouble(object);
    }

    public double getMinQuality() {
        return minQuality;
    }

    public double getSecondaryMinQuality() {
        return secondaryMinQuality;
    }

    public double getQualityThreshold() {
        return qualityThreshold;
    }

    public boolean isHighQuality(S object) {
        return quality == null || quality.applyAsDouble(object) >= qualityThreshold;
    }

    /**
     * @return provider of link-event probabilities, or null if the problem has none: in that case solvers add no term depending on them
     */
    public EventProbabilityProvider<S> getEventProbabilities() {
        return eventProbabilities;
    }

    /**
     * @return temporal borders. Default: first and last frames of the problem
     */
    /**
     * @return borders used by track-length constraints and costs. Default: {@link #getBorderInfo()}
     */
    public BorderInfo<S> getTrackLengthBorderInfo() {
        return trackLengthBorderInfo != null ? trackLengthBorderInfo : getBorderInfo();
    }

    public BorderInfo<S> getBorderInfo() {
        if (borderInfo == null) {
            IntSummaryStatistics frames = mapper.graphObjects().stream().mapToInt(GraphObject::getFrame).summaryStatistics();
            borderInfo = BorderInfo.frameRange(frames.getMin(), frames.getMax());
        }
        return borderInfo;
    }

    public Set<UnaryPair<S>> getPinnedLinks() {
        return Collections.unmodifiableSet(pinnedLinks);
    }

    public Region getRegion(S object) {
        return mapper.getRegion(object);
    }
}
