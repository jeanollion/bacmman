package bacmman.plugins.plugins.trackers;

import bacmman.data_structure.Region;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.SegmentedObjectUtils;
import bacmman.data_structure.Voxel;
import bacmman.image.BoundingBox;
import bacmman.image.Image;
import bacmman.image.ImageFormula;
import bacmman.image.Offset;
import bacmman.measurement.BasicMeasurements;
import bacmman.plugins.Linker;
import bacmman.processing.linking.EventProbabilityProvider;
import bacmman.processing.linking.LinkingProblem;
import bacmman.processing.matching.GraphObjectMapper;
import bacmman.utils.geom.Point;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Global linking of the objects of a parent track by a {@link Linker} (e.g. ILPLinker), from the maps predicted by {@link DiSTNet2D}:
 * <ul>
 *     <li>link distance: the distance used by the greedy matching of DiSTNet2D. The center of an object translated by its predicted displacement (median over the object) falls into the linked object: distance 0, otherwise distance to the contour of the linked object. It is computed in both directions (the source translated by its forward displacement, the target translated by its backward displacement) and combined (see {@link DISTANCE})</li>
 *     <li>event probabilities: predicted link multiplicity (median over the object) before and after each object: no link (track start / end), one link (at each gap), several links (division / merge)</li>
 *     <li>quality: maximal predicted EDM value in the object (the segmentation criterion of <em>Min Max EDM Threshold</em>)</li>
 * </ul>
 */
class DiSTNet2DLinking {
    /** how the forward and backward distances of a link are combined. When only one direction is predicted (first / last frame), it is used */
    /** MEAN / MIN / MAX: of the forward and backward pointing distances (0 if the translated center falls into the other object, otherwise distance to its contour). CENTER: smallest distance between a translated center and the center of the other object (the displacement is trained to point to the center of the object at the other frame) */
    enum DISTANCE {MEAN, MIN, MAX, CENTER}
    final DiSTNet2D.PredictionResults pred;
    final int nGaps;
    final DISTANCE mode;
    final Map<SegmentedObject, double[]> displacement = new ConcurrentHashMap<>(); // per gap: dxBW, dyBW, dzBW, dxFW, dyFW, dzFW
    final Map<SegmentedObject, double[]> probabilities = new ConcurrentHashMap<>(); // per gap: single BW, multiple BW, null BW, single FW, multiple FW, null FW
    final Map<SegmentedObject, Set<Voxel>> contour = new ConcurrentHashMap<>();
    double maxDistance = Double.POSITIVE_INFINITY;

    DiSTNet2DLinking(DiSTNet2D.PredictionResults pred, int nGaps, DISTANCE mode) {
        this.pred = pred;
        this.nGaps = nGaps;
        this.mode = mode;
    }

    static double median(SegmentedObject o, Map<SegmentedObject, Image>[] maps, int gap) {
        if (maps == null || maps[gap] == null) return Double.NaN;
        Image im = maps[gap].get(o.getParent());
        if (im == null) return Double.NaN;
        return BasicMeasurements.getQuantileValue(o.getRegion(), im, 0.5)[0];
    }

    double[] displacement(SegmentedObject o) {
        return displacement.computeIfAbsent(o, oo -> {
            double[] res = new double[6 * (nGaps + 1)];
            for (int g = 0; g <= nGaps; ++g) {
                res[6 * g] = median(oo, pred.dxBW, g);
                res[6 * g + 1] = median(oo, pred.dyBW, g);
                res[6 * g + 2] = pred.is3D ? median(oo, pred.dzBW, g) : Double.NaN;
                res[6 * g + 3] = median(oo, pred.dxFW, g);
                res[6 * g + 4] = median(oo, pred.dyFW, g);
                res[6 * g + 5] = pred.is3D ? median(oo, pred.dzFW, g) : Double.NaN;
            }
            return res;
        });
    }

    /**
     * Link-multiplicity probabilities, computed as in {@link DiSTNet2D} (medians of the single = 1 - multiple - null, multiple and null maps)
     */
    double[] probabilities(SegmentedObject o) {
        return probabilities.computeIfAbsent(o, oo -> {
            double[] res = new double[6 * (nGaps + 1)];
            Arrays.fill(res, Double.NaN);
            SegmentedObject p = oo.getParent();
            for (int g = 0; g <= nGaps; ++g) {
                for (int dir = 0; dir < 2; ++dir) {
                    Map<SegmentedObject, Image>[] mul = dir == 0 ? pred.multipleLinkBW : pred.multipleLinkFW;
                    Map<SegmentedObject, Image>[] nul = dir == 0 ? pred.noLinkBW : pred.noLinkFW;
                    if (mul[g] == null || nul[g] == null) continue;
                    Image m = mul[g].get(p), n = nul[g].get(p);
                    if (m == null || n == null) continue;
                    Image single = new ImageFormula(values -> 1 - values[0] - values[1], m, n);
                    res[6 * g + 3 * dir] = BasicMeasurements.getQuantileValue(oo.getRegion(), single, 0.5)[0];
                    res[6 * g + 3 * dir + 1] = BasicMeasurements.getQuantileValue(oo.getRegion(), m, 0.5)[0];
                    res[6 * g + 3 * dir + 2] = BasicMeasurements.getQuantileValue(oo.getRegion(), n, 0.5)[0];
                }
            }
            return res;
        });
    }

    /**
     * @return probabilities [single, multiple, null] of links of {@param o} at gap 0 in the given direction, null if not predicted
     */
    double[] linkMultiplicity(SegmentedObject o, boolean forward) {
        double[] p = probabilities(o);
        int off = forward ? 3 : 0;
        if (Double.isNaN(p[off])) return null;
        return new double[]{p[off], p[off + 1], p[off + 2]};
    }

    /**
     * Distance used by the greedy matching of {@link DiSTNet2D}: 0 if {@param center} falls into {@param target}, otherwise distance to the contour of {@param target}. +∞ if it is farther than the maximal distance
     */
    double pointingDistance(Point center, SegmentedObject target) {
        if (center == null) return Double.NaN;
        boolean is3D = center.numDimensions() > 2 && !Double.isNaN(center.get(2));
        BoundingBox bds = target.getBounds();
        if (DiSTNet2D.isIncluded(center, bds, is3D) && target.getRegion().contains(center)) return 0;
        int tol = Double.isFinite(maxDistance) ? (int) Math.ceil(maxDistance) : Integer.MAX_VALUE / 4;
        if (!DiSTNet2D.isIncludedWithTolerance(center, bds, tol, is3D)) return Double.POSITIVE_INFINITY;
        double min = Double.POSITIVE_INFINITY;
        for (Voxel v : contour.computeIfAbsent(target, t -> t.getRegion().getContour())) {
            double d2 = center.distSq((Offset) v);
            if (d2 < min) min = d2;
        }
        return Math.sqrt(min);
    }

    /**
     * @return square distance of a link from {@param source} to a later object {@param target} (combination of the forward and backward distances), +∞ if no displacement is predicted at this frame difference
     */
    double squareDistance(SegmentedObject source, SegmentedObject target) {
        int gap = target.getFrame() - source.getFrame() - 1;
        if (gap < 0 || gap > nGaps) return Double.POSITIVE_INFINITY;
        double[] ds = displacement(source), dt = displacement(target);
        Offset transFW = target.getParent().getBounds().duplicate().translate(source.getParent().getBounds().duplicate().reverseOffset());
        Offset transBW = source.getParent().getBounds().duplicate().translate(target.getParent().getBounds().duplicate().reverseOffset());
        Point cFW = DiSTNet2D.getTranslatedCenter(source, ds[6 * gap + 3], ds[6 * gap + 4], ds[6 * gap + 5], transFW);
        Point cBW = DiSTNet2D.getTranslatedCenter(target, dt[6 * gap], dt[6 * gap + 1], dt[6 * gap + 2], transBW);
        if (DISTANCE.CENTER.equals(mode)) {
            double dc = Double.POSITIVE_INFINITY;
            if (cFW != null) dc = Math.min(dc, pred.is3D ? cFW.distSq(target.getRegion().getCenterOrGeomCenter()) : cFW.distSqXY(target.getRegion().getCenterOrGeomCenter()));
            if (cBW != null) dc = Math.min(dc, pred.is3D ? cBW.distSq(source.getRegion().getCenterOrGeomCenter()) : cBW.distSqXY(source.getRegion().getCenterOrGeomCenter()));
            return dc;
        }
        double dFW = pointingDistance(cFW, target), dBW = pointingDistance(cBW, source);
        double d;
        if (Double.isNaN(dFW) && Double.isNaN(dBW)) return Double.POSITIVE_INFINITY;
        else if (Double.isNaN(dFW)) d = dBW;
        else if (Double.isNaN(dBW)) d = dFW;
        else {
            switch (mode) {
                case MIN: d = Math.min(dFW, dBW); break;
                case MAX: d = Math.max(dFW, dBW); break;
                case MEAN:
                default: d = (dFW + dBW) / 2;
            }
        }
        return d * d;
    }

    /**
     * @return pointing distances of a link between successive frames from {@param source} to {@param target}: forward (center of the source translated by its forward displacement, to the target) and backward (center of the target translated by its backward displacement, to the source), see {@link #pointingDistance}; NaN when not predicted
     */
    double[] pointingDistances(SegmentedObject source, SegmentedObject target) {
        double[] ds = displacement(source), dt = displacement(target);
        Offset transFW = target.getParent().getBounds().duplicate().translate(source.getParent().getBounds().duplicate().reverseOffset());
        Offset transBW = source.getParent().getBounds().duplicate().translate(target.getParent().getBounds().duplicate().reverseOffset());
        Point cFW = DiSTNet2D.getTranslatedCenter(source, ds[3], ds[4], ds[5], transFW);
        Point cBW = DiSTNet2D.getTranslatedCenter(target, dt[0], dt[1], dt[2], transBW);
        return new double[]{pointingDistance(cFW, target), pointingDistance(cBW, source)};
    }

    /**
     * @return whether the backward displacement of {@param o} splits it into several parts (pixels pointing into several objects of the previous frame, see {@link #displacementSplit}): o may be under-segmented
     */
    boolean isDisplacementSplit(SegmentedObject o, List<SegmentedObject> previousFrame, double minSize) {
        if (previousFrame == null || previousFrame.size() < 2) return false;
        BoundingBox ob = o.getBounds();
        int margin = (int) Math.ceil(maxDisplacement(o)) + 2;
        List<SegmentedObject> near = new ArrayList<>();
        for (SegmentedObject q : previousFrame) if (BoundingBox.intersect2D(ob, q.getBounds(), margin)) near.add(q);
        return near.size() >= 2 && displacementSplit(o, near, minSize).size() >= 2;
    }

    /**
     * Consistent links of a first (greedy) linking: links between successive frames on which the predictions agree in both directions, to be pinned (exclusive) so that the linking algorithm only decides the ambiguous part.
     * <ul>
     *     <li>continuation a → b (a has no other next, b no other previous): predicted multiplicity single forward for a and single backward for b, each at least {@param minProbability}; both pointing distances (forward a → b, backward b → a) within {@param tolerance}</li>
     *     <li>division a → b1, b2 ({@param allowSplit}): several forward links for a; single backward link for each daughter, whose backward pointing distance to a is within the tolerance (the forward displacement of a mother points between its daughters)</li>
     *     <li>merge a1, a2 → b ({@param allowMerge}): symmetric</li>
     * </ul>
     * and no other object points to these objects (forward pointing distance of another object of the earlier frame to a later object, or backward pointing distance of another object of the later frame to an earlier object, within the tolerance), and no object of the link is split by its backward displacement (possible under-segmentation). Links across gaps are not consistent (left to the linking algorithm)
     * @param greedyLinks links of the first linking (earlier object, later object)
     * @param byFrame all objects, by frame
     * @param minSize minimal size of a part of a displacement split
     * @return consistent links (earlier object, later object)
     */
    List<bacmman.utils.UnaryPair<SegmentedObject>> consistentLinks(Collection<bacmman.utils.UnaryPair<SegmentedObject>> greedyLinks, Map<Integer, List<SegmentedObject>> byFrame, double tolerance, double minProbability, boolean allowSplit, boolean allowMerge, double minSize) {
        return consistentLinks(greedyLinks, byFrame, tolerance, minProbability, allowSplit, allowMerge, minSize, null);
    }

    /** reasons why a greedy link (by its earlier object) is not consistent, counted by {@link #consistentLinks} */
    static final String[] INCONSISTENCY = {"gap", "split earlier", "no multiplicity", "multiplicity", "pointing", "pointed by others", "split later", "structure"};

    /**
     * @param rejected receives the number of earlier objects of greedy links rejected for each reason of {@link #INCONSISTENCY} (null: not counted)
     */
    List<bacmman.utils.UnaryPair<SegmentedObject>> consistentLinks(Collection<bacmman.utils.UnaryPair<SegmentedObject>> greedyLinks, Map<Integer, List<SegmentedObject>> byFrame, double tolerance, double minProbability, boolean allowSplit, boolean allowMerge, double minSize, int[] rejected) {
        int[] rej = rejected != null ? rejected : new int[INCONSISTENCY.length];
        Map<SegmentedObject, List<SegmentedObject>> next = new HashMap<>(), prev = new HashMap<>();
        Set<SegmentedObject> gapLinked = new HashSet<>(); // objects with a link across a gap: side ambiguous for the solver
        for (bacmman.utils.UnaryPair<SegmentedObject> l : greedyLinks) {
            SegmentedObject a = l.key.getFrame() < l.value.getFrame() ? l.key : l.value, b = a == l.key ? l.value : l.key;
            if (b.getFrame() - a.getFrame() != 1) {
                gapLinked.add(a);
                gapLinked.add(b);
                continue;
            }
            List<SegmentedObject> n = next.computeIfAbsent(a, k -> new ArrayList<>());
            if (!n.contains(b)) n.add(b);
            List<SegmentedObject> p = prev.computeIfAbsent(b, k -> new ArrayList<>());
            if (!p.contains(a)) p.add(a);
        }
        Map<SegmentedObject, Boolean> split = new HashMap<>();
        java.util.function.Predicate<SegmentedObject> isSplit = o -> split.computeIfAbsent(o, k -> isDisplacementSplit(k, byFrame.get(k.getFrame() - 1), minSize));
        Map<UnaryKey, double[]> pointing = new HashMap<>();
        java.util.function.BiFunction<SegmentedObject, SegmentedObject, double[]> pd = (a, b) -> pointing.computeIfAbsent(new UnaryKey(a, b), k -> pointingDistances(a, b));
        java.util.function.BiPredicate<Double, Double> within = (d, t) -> d != null && !Double.isNaN(d) && d <= t;
        // other objects pointing to a later object (forward) / to an earlier object (backward)
        java.util.function.BiPredicate<SegmentedObject, Collection<SegmentedObject>> pointedForwardByOthers = (b, partners) -> {
            List<SegmentedObject> l = byFrame.get(b.getFrame() - 1);
            if (l != null) for (SegmentedObject x : l) if (!partners.contains(x) && within.test(pd.apply(x, b)[0], tolerance)) return true;
            return false;
        };
        java.util.function.BiPredicate<SegmentedObject, Collection<SegmentedObject>> pointedBackwardByOthers = (a, partners) -> {
            List<SegmentedObject> l = byFrame.get(a.getFrame() + 1);
            if (l != null) for (SegmentedObject y : l) if (!partners.contains(y) && within.test(pd.apply(a, y)[1], tolerance)) return true;
            return false;
        };
        List<bacmman.utils.UnaryPair<SegmentedObject>> res = new ArrayList<>();
        for (Map.Entry<SegmentedObject, List<SegmentedObject>> e : next.entrySet()) {
            SegmentedObject a = e.getKey();
            List<SegmentedObject> nexts = e.getValue();
            if (gapLinked.contains(a)) {rej[0]++; continue;}
            if (isSplit.test(a)) {rej[1]++; continue;}
            double[] pa = linkMultiplicity(a, true);
            if (pa == null) {rej[2]++; continue;}
            if (nexts.size() == 1) {
                SegmentedObject b = nexts.get(0);
                List<SegmentedObject> prevs = prev.get(b);
                if (prevs.size() == 1) { // continuation
                    double[] pb = linkMultiplicity(b, false);
                    if (pb == null) {rej[2]++; continue;}
                    if (gapLinked.contains(b)) {rej[0]++; continue;}
                    if (pa[0] < minProbability || pb[0] < minProbability) {rej[3]++; continue;}
                    double[] d = pd.apply(a, b);
                    if (!within.test(d[0], tolerance) || !within.test(d[1], tolerance)) {rej[4]++; continue;}
                    if (pointedForwardByOthers.test(b, prevs) || pointedBackwardByOthers.test(a, nexts)) {rej[5]++; continue;}
                    if (isSplit.test(b)) {rej[6]++; continue;}
                    res.add(new bacmman.utils.UnaryPair<>(a, b));
                } else if (prevs.size() == 2 && allowMerge) { // merge: decided from the merged object
                    if (gapLinked.contains(b) || isSplit.test(b)) continue;
                    double[] pb = linkMultiplicity(b, false);
                    if (pb == null || pb[1] < minProbability) continue;
                    boolean ok = true;
                    for (SegmentedObject ai : prevs) {
                        List<SegmentedObject> ni = next.get(ai);
                        double[] pai = linkMultiplicity(ai, true);
                        if (ni.size() != 1 || gapLinked.contains(ai) || pai == null || pai[0] < minProbability || !within.test(pd.apply(ai, b)[0], tolerance) || isSplit.test(ai) || pointedBackwardByOthers.test(ai, ni)) {ok = false; break;}
                    }
                    if (!ok || pointedForwardByOthers.test(b, prevs) || a != prevs.get(0)) continue; // added once, from the first source
                    for (SegmentedObject ai : prevs) res.add(new bacmman.utils.UnaryPair<>(ai, b));
                }
            } else if (nexts.size() == 2 && allowSplit) { // division
                if (pa[1] < minProbability || pointedBackwardByOthers.test(a, nexts)) continue;
                boolean ok = true;
                for (SegmentedObject bi : nexts) {
                    List<SegmentedObject> pi = prev.get(bi);
                    double[] pbi = linkMultiplicity(bi, false);
                    if (pi.size() != 1 || gapLinked.contains(bi) || pbi == null || pbi[0] < minProbability || !within.test(pd.apply(a, bi)[1], tolerance) || isSplit.test(bi) || pointedForwardByOthers.test(bi, pi)) {ok = false; break;}
                }
                if (!ok) {rej[7]++; continue;}
                for (SegmentedObject bi : nexts) res.add(new bacmman.utils.UnaryPair<>(a, bi));
            }
        }
        return res;
    }

    /** ordered pair of objects compared by identity (cache key) */
    static final class UnaryKey {
        final SegmentedObject a, b;
        UnaryKey(SegmentedObject a, SegmentedObject b) {this.a = a; this.b = b;}
        @Override public boolean equals(Object o) {return o instanceof UnaryKey && ((UnaryKey) o).a == a && ((UnaryKey) o).b == b;}
        @Override public int hashCode() {return 31 * System.identityHashCode(a) + System.identityHashCode(b);}
    }

    /**
     * @return largest norm of the predicted backward displacement (gap 0) over the pixels of {@param o}
     */
    double maxDisplacement(SegmentedObject o) {
        if (pred.dxBW == null || pred.dxBW[0] == null) return 0;
        Image dx = pred.dxBW[0].get(o.getParent()), dy = pred.dyBW[0].get(o.getParent());
        if (dx == null || dy == null) return 0;
        double max = 0;
        for (Voxel v : o.getRegion().getVoxels()) {
            double a = dx.getPixelWithOffset(v.x, v.y, v.z), b = dy.getPixelWithOffset(v.x, v.y, v.z);
            max = Math.max(max, a * a + b * b);
        }
        return Math.sqrt(max);
    }

    /**
     * Split of an under-segmented object by its predicted backward displacement: each pixel of {@param o} translated by its displacement (gap 0) falls into one of the objects of the previous frame ({@param previous}); pixels are grouped by this object (pixels that fall into none join the group of their nearest grouped pixel). The displacement of each pixel is trained to point to the center of the object it belongs to at the previous frame, so an object made of two cells points into two different objects; the daughters of a division all point into the mother
     * @param minSize parts smaller than this size are not kept (their pixels join the nearest part)
     * @return the parts (at least 2), or an empty list
     */
    List<Region> displacementSplit(SegmentedObject o, Collection<SegmentedObject> previous, double minSize) {
        if (previous.size() < 2 || pred.dxBW == null || pred.dxBW[0] == null) return Collections.emptyList();
        Image dx = pred.dxBW[0].get(o.getParent()), dy = pred.dyBW[0].get(o.getParent());
        if (dx == null || dy == null) return Collections.emptyList();
        SegmentedObject anyPrev = previous.iterator().next();
        Offset trans = anyPrev.getParent().getBounds().duplicate().translate(o.getParent().getBounds().duplicate().reverseOffset());
        Map<SegmentedObject, Set<Voxel>> groups = new LinkedHashMap<>();
        List<Voxel> unassigned = new ArrayList<>();
        for (Voxel v : o.getRegion().getVoxels()) {
            double ddx = dx.getPixelWithOffset(v.x, v.y, v.z), ddy = dy.getPixelWithOffset(v.x, v.y, v.z);
            Point p = new Point((float) (v.x - ddx), (float) (v.y - ddy), (float) v.z).translate(trans);
            SegmentedObject target = null;
            for (SegmentedObject q : previous) if (DiSTNet2D.isIncluded(p, q.getBounds(), false) && q.getRegion().contains(p)) {
                target = q;
                break;
            }
            if (target == null) unassigned.add(v);
            else groups.computeIfAbsent(target, k -> new HashSet<>()).add(v.duplicate());
        }
        // small groups are dissolved
        List<SegmentedObject> small = groups.entrySet().stream().filter(e -> e.getValue().size() < minSize).map(Map.Entry::getKey).collect(java.util.stream.Collectors.toList());
        for (SegmentedObject q : small) unassigned.addAll(groups.remove(q));
        if (groups.size() < 2) return Collections.emptyList();
        for (Voxel v : unassigned) { // nearest grouped pixel
            Set<Voxel> best = null;
            double bd = Double.POSITIVE_INFINITY;
            for (Set<Voxel> g : groups.values()) for (Voxel w : g) {
                double d = v.getDistanceSquare(w);
                if (d < bd) {
                    bd = d;
                    best = g;
                }
            }
            best.add(v.duplicate());
        }
        List<Region> res = new ArrayList<>();
        Region r0 = o.getRegion();
        for (Set<Voxel> g : groups.values()) {
            Region r = new Region(g, 1, r0.is2D(), r0.getScaleXY(), r0.getScaleZ()).setIsAbsoluteLandmark(r0.isAbsoluteLandMark());
            r.setCenter(bacmman.processing.Medoid.computeMedoid(r));
            res.add(r);
        }
        return res;
    }

    /** calibrated link evidence (see {@link #linkFeatures}): coefficients then intercept; null: not used */
    double[] linkCoefficients;
    double linkWeight = 1;
    /** false: links between successive frames (single links) have no link-multiplicity cost, only their distance cost */
    boolean useSingleLinkProbability = false;

    /**
     * Edge rule: size (pixels) under which an object that touches the edge of its parent is considered as a small edge object; 0: not used.
     * Training of the link multiplicity removes small objects that touch the edges of the crops: the link multiplicity of such objects, and of the objects whose displacement points to them (predicted "no link"), is unreliable and is ignored (see {@link #linkMultiplicityIgnored})
     */
    int edgeObjectSize = 0;
    final Map<SegmentedObject, Boolean> smallEdge = new ConcurrentHashMap<>();
    final Map<SegmentedObject, boolean[]> multiplicityIgnored = new ConcurrentHashMap<>();

    boolean isSmallEdgeObject(SegmentedObject o) {
        if (edgeObjectSize <= 0) return false;
        return smallEdge.computeIfAbsent(o, oo -> oo.getRegion().size() <= edgeObjectSize && DiSTNet2D.touchesParentEdge(oo));
    }

    /**
     * Edge rule (see {@link #edgeObjectSize}): the predicted probabilities of no link and single link of {@param o} in a direction are ignored if o is a small edge object, or if a small edge object of the adjacent frame in this direction is linked to o by the displacements (pointing distance in either direction within the maximal distance)
     */
    boolean linkMultiplicityIgnored(SegmentedObject o, boolean forward) {
        if (edgeObjectSize <= 0) return false;
        return multiplicityIgnored.computeIfAbsent(o, oo -> {
            boolean self = isSmallEdgeObject(oo);
            return new boolean[]{self || pointsToSmallEdgeObject(oo, false), self || pointsToSmallEdgeObject(oo, true)};
        })[forward ? 1 : 0];
    }

    private boolean pointsToSmallEdgeObject(SegmentedObject o, boolean forward) {
        if (o.getParent() == null) return false;
        SegmentedObject adjParent = forward ? o.getParent().getNext() : o.getParent().getPrevious();
        if (adjParent == null || Math.abs(adjParent.getFrame() - o.getFrame()) != 1) return false;
        double tol = Double.isFinite(maxDistance) ? maxDistance : 0;
        return adjParent.getChildren(o.getStructureIdx()).filter(this::isSmallEdgeObject).anyMatch(c -> {
            double[] d = forward ? pointingDistances(o, c) : pointingDistances(c, o);
            return (!Double.isNaN(d[0]) && d[0] <= tol) || (!Double.isNaN(d[1]) && d[1] <= tol);
        });
    }

    static double logit(double p) {
        if (Double.isNaN(p)) return 0;
        p = Math.min(1 - 1e-3, Math.max(1e-3, p));
        return Math.log(p / (1 - p));
    }

    /**
     * Features of a candidate link from {@param source} to a later {@param target}: smallest pointing distance (forward / backward, pixels, see {@link #pointingDistance}), logit of the predicted probability of a single forward link of the source and of a single backward link of the target (at the frame difference of the link)
     */
    double[] linkFeatures(SegmentedObject source, SegmentedObject target) {
        int gap = target.getFrame() - source.getFrame() - 1;
        double[] ds = displacement(source), dt = displacement(target);
        Offset transFW = target.getParent().getBounds().duplicate().translate(source.getParent().getBounds().duplicate().reverseOffset());
        Offset transBW = source.getParent().getBounds().duplicate().translate(target.getParent().getBounds().duplicate().reverseOffset());
        Point cFW = DiSTNet2D.getTranslatedCenter(source, ds[6 * gap + 3], ds[6 * gap + 4], ds[6 * gap + 5], transFW);
        Point cBW = DiSTNet2D.getTranslatedCenter(target, dt[6 * gap], dt[6 * gap + 1], dt[6 * gap + 2], transBW);
        double dFW = pointingDistance(cFW, target), dBW = pointingDistance(cBW, source);
        double d = Double.isNaN(dFW) ? dBW : (Double.isNaN(dBW) ? dFW : Math.min(dFW, dBW));
        if (!Double.isFinite(d)) d = Double.isFinite(maxDistance) ? maxDistance : 100;
        double[] ps = probabilities(source), pt = probabilities(target);
        return new double[]{d, logit(ps[6 * gap + 3]), logit(pt[6 * gap])};
    }

    /**
     * @return additional cost of a link with the calibrated link evidence: - weight × log(P(true link)) (≥ 0: a link is never a reward, otherwise the solver would add links to collect rewards; P is clipped to 1e-4), 0 if not calibrated
     */
    double linkCost(SegmentedObject source, SegmentedObject target) {
        if (linkCoefficients == null) return 0;
        double[] f = linkFeatures(source, target);
        double l = linkCoefficients[f.length];
        for (int i = 0; i < f.length; ++i) l += linkCoefficients[i] * f[i];
        double p = 1 / (1 + Math.exp(-l));
        return -linkWeight * Math.log(Math.max(1e-4, p));
    }

    EventProbabilityProvider<SegmentedObject> eventProbabilities() {
        return new EventProbabilityProvider<SegmentedObject>() {
            @Override
            public double probability(SegmentedObject object, boolean forward, EVENT event, int frameDiff) {
                double[] p = probabilities(object);
                int off = forward ? 3 : 0;
                if (!EVENT.MULTIPLE.equals(event) && linkMultiplicityIgnored(object, forward)) return Double.NaN; // edge rule
                switch (event) {
                    case NONE: return p[off + 2];
                    case MULTIPLE: return p[off + 1];
                    case SINGLE:
                    default:
                        if (linkCoefficients != null || !useSingleLinkProbability) return Double.NaN; // no single-link cost (included in the calibrated link evidence, or not used)
                        int gap = frameDiff - 1;
                        if (gap < 0 || gap > nGaps) return Double.NaN;
                        return p[6 * gap + off];
                }
            }

            @Override
            public int maxFrameDiff() {
                return nGaps + 1;
            }
        };
    }

    double quality(SegmentedObject o) {
        double rq = o.getRegion().getQuality();
        if (Double.isFinite(rq)) return rq; // set at segmentation
        Image edm = pred.edm == null ? null : pred.edm.get(o.getParent());
        if (edm == null) return 0;
        double q = BasicMeasurements.getMaxValue(o.getRegion(), edm);
        return Double.isNaN(q) ? 0 : q;
    }

    /**
     * @return linking problem of the objects of {@param parentTrack}, configured by {@param linker} (distances in pixels, splits / merges, maximal gap limited by the predicted gaps)
     */
    LinkingProblem<SegmentedObject> problem(Linker linker, int objectClassIdx, List<SegmentedObject> parentTrack) {
        return problem(linker, objectClassIdx, parentTrack, Collections.emptyList());
    }

    /**
     * @param hypotheses additional objects (segmentation alternatives, not children of their parents)
     */
    LinkingProblem<SegmentedObject> problem(Linker linker, int objectClassIdx, List<SegmentedObject> parentTrack, Collection<SegmentedObject> hypotheses) {
        GraphObjectMapper.SegmentedObjectMapper mapper = new GraphObjectMapper.SegmentedObjectMapper();
        SegmentedObjectUtils.getAllChildrenAsStream(parentTrack.stream(), objectClassIdx).forEach(o -> mapper.add(o.getRegion(), o));
        for (SegmentedObject h : hypotheses) mapper.add(h.getRegion(), h);
        LinkingProblem<SegmentedObject> problem = new LinkingProblem<>(mapper, this::squareDistance).setDistanceUnit(1);
        linker.configure(problem);
        if (problem.getMaxGap() > nGaps) problem.setGaps(nGaps, problem.getMaxDistanceGap());
        maxDistance = Math.max(problem.getMaxDistance(), Math.max(problem.getMaxDistanceGap(), problem.getSplitMergeDistance()));
        problem.setEventProbabilities(eventProbabilities());
        if (linkCoefficients != null) problem.setLinkCostOffset(this::linkCost);
        problem.setQuality(this::quality, Double.NEGATIVE_INFINITY, problem.getQualityThreshold());
        return problem;
    }
}
