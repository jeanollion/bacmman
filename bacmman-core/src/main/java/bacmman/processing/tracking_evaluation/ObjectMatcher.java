package bacmman.processing.tracking_evaluation;

import bacmman.data_structure.Region;
import bacmman.data_structure.Voxel;
import bacmman.image.BoundingBox;
import bacmman.utils.geom.Point;

import java.util.*;
import java.util.function.Function;

/**
 * Matches ground-truth objects with result objects of the same frame.
 * Each ground-truth object is matched to at most one result object. Depending on the mode, a result object can be matched to several ground-truth objects (under-segmentation).
 * <ul>
 *     <li>{@link MODE#OVERLAP}: a pair (g, p) is accepted if |g∩p| ≥ minOverlapProportion·|reference| ({@link OVERLAP_REFERENCE}: g, or the smaller of g and p), combined with an optional absolute criterion |g∩p| ≥ minAbsoluteOverlap ({@link ABSOLUTE_CRITERION}: required or sufficient). {@link #match}: g is matched to the result object p with the largest overlap if the pair is accepted (with proportion &gt; 0.5 of g: Cell Tracking Challenge rule). {@link #matchAll}: all accepted pairs (over- and under-segmentation)</li>
 *     <li>{@link MODE#BORDER_TO_BORDER}: distance between the closest contour points (0 if objects overlap). One-to-one assignment, closest pairs first, up to maxDistance</li>
 *     <li>{@link MODE#CENTER_TO_CENTER}: distance between centers. One-to-one assignment, closest pairs first, up to maxDistance</li>
 * </ul>
 * Distances are calibrated (µm) if {@link #calibrated} is set, in pixels otherwise (z scaled by scaleZ/scaleXY).
 */
public class ObjectMatcher {
    public enum MODE {OVERLAP, BORDER_TO_BORDER, CENTER_TO_CENTER}
    /** overlap mode: the overlap proportion is relative to the ground-truth (curated) object, or to the smaller object of the pair (either object mostly inside the other) */
    public enum OVERLAP_REFERENCE {CURATED_OBJECT, SMALLER_OBJECT}
    /** overlap mode: absolute overlap criterion: none, required in addition to the proportion (AND), or sufficient on its own (OR) */
    public enum ABSOLUTE_CRITERION {NONE, REQUIRED, SUFFICIENT}
    final MODE mode;
    double minOverlapProportion = 0.5, minAbsoluteOverlap = 0;
    OVERLAP_REFERENCE reference = OVERLAP_REFERENCE.CURATED_OBJECT;
    ABSOLUTE_CRITERION absolute = ABSOLUTE_CRITERION.REQUIRED;
    /** if set: the minimal absolute overlap is this proportion of the median size of the ground-truth objects (see {@link #resolve}) */
    double minAbsoluteOverlapMedianProportion = Double.NaN;
    double minResultOverlapProportion = Double.NaN; // optional (overlap mode): also matched if |g∩p| ≥ minResultOverlapProportion·|p|
    double maxDistance = Double.NaN;
    boolean calibrated = false;

    public static class Match<G, P> {
        public final G groundTruth;
        public final P result;
        /** overlap (in voxels) between the two objects, NaN if not computed */
        public final double overlap;
        /** distance between the two objects, NaN for overlap mode */
        public final double distance;
        public Match(G groundTruth, P result, double overlap, double distance) {
            this.groundTruth = groundTruth;
            this.result = result;
            this.overlap = overlap;
            this.distance = distance;
        }
    }

    public ObjectMatcher(MODE mode) {
        this.mode = mode;
    }

    public static ObjectMatcher overlap(double minOverlapProportion, double minAbsoluteOverlap) {
        ObjectMatcher m = new ObjectMatcher(MODE.OVERLAP);
        m.minOverlapProportion = minOverlapProportion;
        m.minAbsoluteOverlap = minAbsoluteOverlap;
        return m;
    }

    public static ObjectMatcher distance(MODE mode, double maxDistance, boolean calibrated) {
        if (MODE.OVERLAP.equals(mode)) throw new IllegalArgumentException("Use overlap(...) for overlap mode");
        ObjectMatcher m = new ObjectMatcher(mode);
        m.maxDistance = maxDistance;
        m.calibrated = calibrated;
        return m;
    }

    /**
     * Overlap mode: copy of this matcher where a ground-truth object g is also matched to its most overlapping result object p when |g∩p| ≥ {@param proportion}·|p| (p mostly inside g, e.g. result contours tighter than the ground truth). With a proportion &gt; 0.5, p is mostly inside at most one ground-truth object
     */
    public ObjectMatcher withMinResultOverlapProportion(double proportion) {
        if (!MODE.OVERLAP.equals(mode)) throw new IllegalArgumentException("Only for overlap mode");
        ObjectMatcher m = copy();
        m.minResultOverlapProportion = proportion;
        return m;
    }

    /**
     * Overlap mode: general rule
     * @param minOverlapProportion minimal overlap, as a proportion of the size of {@param reference}
     * @param reference object whose size is the reference of the proportion
     * @param absolute how the absolute criterion combines with the proportion
     * @param minAbsoluteOverlap minimal overlap in pixels (voxels), used if {@param minAbsoluteOverlapMedianProportion} is NaN
     * @param minAbsoluteOverlapMedianProportion if not NaN: minimal absolute overlap as a proportion of the median size of the ground-truth objects
     */
    public static ObjectMatcher overlap(double minOverlapProportion, OVERLAP_REFERENCE reference, ABSOLUTE_CRITERION absolute, double minAbsoluteOverlap, double minAbsoluteOverlapMedianProportion) {
        ObjectMatcher m = overlap(minOverlapProportion, minAbsoluteOverlap);
        m.reference = reference;
        m.absolute = absolute;
        m.minAbsoluteOverlapMedianProportion = minAbsoluteOverlapMedianProportion;
        return m;
    }

    ObjectMatcher copy() {
        ObjectMatcher m = new ObjectMatcher(mode);
        m.minOverlapProportion = minOverlapProportion;
        m.minAbsoluteOverlap = minAbsoluteOverlap;
        m.reference = reference;
        m.absolute = absolute;
        m.minAbsoluteOverlapMedianProportion = minAbsoluteOverlapMedianProportion;
        m.minResultOverlapProportion = minResultOverlapProportion;
        m.maxDistance = maxDistance;
        m.calibrated = calibrated;
        return m;
    }

    /**
     * @return whether the absolute overlap criterion depends on the size of the ground-truth objects (see {@link #resolve})
     */
    public boolean dependsOnGroundTruthSize() {
        return MODE.OVERLAP.equals(mode) && !ABSOLUTE_CRITERION.NONE.equals(absolute) && !Double.isNaN(minAbsoluteOverlapMedianProportion);
    }

    /**
     * @param groundTruth all ground-truth objects of the evaluation
     * @return a matcher whose minimal absolute overlap is computed from the median size of {@param groundTruth} (this matcher if it does not depend on it). Otherwise the median is computed on the ground-truth objects given to each call of {@link #match} / {@link #matchAll}
     */
    public ObjectMatcher resolve(Collection<Region> groundTruth) {
        if (!dependsOnGroundTruthSize()) return this;
        ObjectMatcher m = copy();
        m.minAbsoluteOverlap = minAbsoluteOverlapMedianProportion * medianSize(groundTruth);
        m.minAbsoluteOverlapMedianProportion = Double.NaN;
        return m;
    }

    static double medianSize(Collection<Region> regions) {
        double[] sizes = regions.stream().mapToDouble(Region::size).sorted().toArray();
        if (sizes.length == 0) return 0;
        int n = sizes.length;
        return n % 2 == 1 ? sizes[n / 2] : (sizes[n / 2 - 1] + sizes[n / 2]) / 2;
    }

    /**
     * Overlap mode: whether a ground-truth object of size {@param gSize} and a result object of size {@param pSize} that overlap by {@param overlap} match
     */
    public boolean accepts(double overlap, double gSize, double pSize, double minAbsoluteOverlap) {
        if (overlap <= 0) return false;
        double ref = OVERLAP_REFERENCE.SMALLER_OBJECT.equals(reference) ? Math.min(gSize, pSize) : gSize;
        boolean prop = overlap >= minOverlapProportion * ref || (!Double.isNaN(minResultOverlapProportion) && overlap >= minResultOverlapProportion * pSize);
        boolean abs = overlap >= minAbsoluteOverlap;
        switch (absolute) {
            case NONE:
            default:
                return prop;
            case REQUIRED:
                return prop && abs;
            case SUFFICIENT:
                return prop || abs;
        }
    }

    double minAbsoluteOverlap(Collection<Region> groundTruth) {
        return Double.isNaN(minAbsoluteOverlapMedianProportion) ? minAbsoluteOverlap : minAbsoluteOverlapMedianProportion * medianSize(groundTruth);
    }

    /**
     * All matching pairs: in overlap mode, every pair of overlapping objects accepted by the overlap rule (a ground-truth object can match several result objects: over-segmentation, and conversely: under-segmentation); in distance modes, the one-to-one matching of {@link #match}
     */
    public <G, P> List<Match<G, P>> matchAll(Collection<G> groundTruth, Collection<P> result, Function<G, Region> gRegion, Function<P, Region> pRegion) {
        if (groundTruth == null || groundTruth.isEmpty() || result == null || result.isEmpty()) return Collections.emptyList();
        if (!MODE.OVERLAP.equals(mode)) return match(groundTruth, result, gRegion, pRegion);
        double minAbs = minAbsoluteOverlap(groundTruth.stream().map(gRegion).collect(java.util.stream.Collectors.toList()));
        List<Match<G, P>> res = new ArrayList<>();
        for (G g : groundTruth) {
            Region rg = gRegion.apply(g);
            for (P p : result) {
                Region rp = pRegion.apply(p);
                if (!BoundingBox.intersect(rg.getBounds(), rp.getBounds(), 0)) continue;
                double o = rg.getOverlapArea(rp);
                if (accepts(o, rg.size(), rp.size(), minAbs)) res.add(new Match<>(g, p, o, Double.NaN));
            }
        }
        return res;
    }

    public MODE getMode() {
        return mode;
    }

    /**
     * @return whether a result object can be matched by several ground-truth objects
     */
    public boolean allowsUnderSegmentation() {
        return MODE.OVERLAP.equals(mode);
    }

    public <G, P> List<Match<G, P>> match(Collection<G> groundTruth, Collection<P> result, Function<G, Region> gRegion, Function<P, Region> pRegion) {
        if (groundTruth == null || groundTruth.isEmpty() || result == null || result.isEmpty()) return Collections.emptyList();
        switch (mode) {
            case OVERLAP:
            default:
                return matchOverlap(groundTruth, result, gRegion, pRegion);
            case BORDER_TO_BORDER:
            case CENTER_TO_CENTER:
                return matchDistance(groundTruth, result, gRegion, pRegion);
        }
    }

    protected <G, P> List<Match<G, P>> matchOverlap(Collection<G> groundTruth, Collection<P> result, Function<G, Region> gRegion, Function<P, Region> pRegion) {
        List<Match<G, P>> res = new ArrayList<>();
        double minAbs = minAbsoluteOverlap(groundTruth.stream().map(gRegion).collect(java.util.stream.Collectors.toList()));
        for (G g : groundTruth) {
            Region rg = gRegion.apply(g);
            P best = null;
            double bestOverlap = 0;
            for (P p : result) {
                Region rp = pRegion.apply(p);
                if (!BoundingBox.intersect(rg.getBounds(), rp.getBounds(), 0)) continue;
                double o = rg.getOverlapArea(rp);
                if (o > bestOverlap) {
                    bestOverlap = o;
                    best = p;
                }
            }
            if (best == null || bestOverlap <= 0) continue;
            if (accepts(bestOverlap, rg.size(), pRegion.apply(best).size(), minAbs)) res.add(new Match<>(g, best, bestOverlap, Double.NaN));
        }
        return res;
    }

    protected <G, P> List<Match<G, P>> matchDistance(Collection<G> groundTruth, Collection<P> result, Function<G, Region> gRegion, Function<P, Region> pRegion) {
        List<Match<G, P>> candidates = new ArrayList<>();
        for (G g : groundTruth) {
            Region rg = gRegion.apply(g);
            for (P p : result) {
                Region rp = pRegion.apply(p);
                double d = distance(rg, rp);
                if (d <= maxDistance) candidates.add(new Match<>(g, p, Double.NaN, d));
            }
        }
        candidates.sort(Comparator.comparingDouble(m -> m.distance));
        Set<G> matchedG = new HashSet<>();
        Set<P> matchedP = new HashSet<>();
        List<Match<G, P>> res = new ArrayList<>();
        for (Match<G, P> m : candidates) {
            if (matchedG.contains(m.groundTruth) || matchedP.contains(m.result)) continue;
            matchedG.add(m.groundTruth);
            matchedP.add(m.result);
            res.add(m);
        }
        return res;
    }

    public double distance(Region r1, Region r2) {
        switch (mode) {
            case CENTER_TO_CENTER:
                return distance(r1.getCenterOrGeomCenter(), r2.getCenterOrGeomCenter(), r1);
            case BORDER_TO_BORDER: {
                if (boundsDistanceLowerBound(r1, r2) > maxDistance) return Double.POSITIVE_INFINITY;
                if (r1.getOverlapArea(r2) > 0) return 0;
                Set<Voxel> c1 = r1.getContour();
                Set<Voxel> c2 = r2.getContour();
                double min = Double.POSITIVE_INFINITY;
                for (Voxel v1 : c1) {
                    for (Voxel v2 : c2) {
                        double d = distance(v1.x, v1.y, v1.z, v2.x, v2.y, v2.z, r1);
                        if (d < min) min = d;
                    }
                }
                return min;
            }
            default:
                throw new IllegalArgumentException("No distance for mode: " + mode);
        }
    }

    protected double boundsDistanceLowerBound(Region r1, Region r2) {
        BoundingBox b1 = r1.getBounds(), b2 = r2.getBounds();
        double dx = Math.max(0, Math.max(b1.xMin() - b2.xMax(), b2.xMin() - b1.xMax()));
        double dy = Math.max(0, Math.max(b1.yMin() - b2.yMax(), b2.yMin() - b1.yMax()));
        double dz = Math.max(0, Math.max(b1.zMin() - b2.zMax(), b2.zMin() - b1.zMax()));
        return distance(0, 0, 0, dx, dy, dz, r1);
    }

    protected double distance(Point p1, Point p2, Region ref) {
        double dz = p1.numDimensions() > 2 && p2.numDimensions() > 2 ? p1.get(2) - p2.get(2) : 0;
        return distance(0, 0, 0, p1.get(0) - p2.get(0), p1.get(1) - p2.get(1), dz, ref);
    }

    protected double distance(double x1, double y1, double z1, double x2, double y2, double z2, Region ref) {
        double sXY = ref.getScaleXY(), sZ = ref.getScaleZ();
        double dx = x2 - x1, dy = y2 - y1;
        double dz = (z2 - z1) * (sZ / sXY);
        double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
        return calibrated ? d * sXY : d;
    }
}
