package bacmman.processing.tracking_evaluation;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Compares a result graph of objects with a ground-truth graph, following the Acyclic Oriented Graph Matching measure (AOGM, Matula et al. PLoS One 2015) used by the Cell Tracking Challenge.
 * <ol>
 *     <li>Objects are matched frame by frame with an {@link ObjectMatcher}: each ground-truth object matches at most one result object</li>
 *     <li>Object errors: false negative (FN, unmatched ground-truth object), false positive (FP, unmatched result object), split needed (NS: a result object matched by k&gt;1 ground-truth objects counts k-1)</li>
 *     <li>Link errors: a result link p1→p2 is correct if a ground-truth link g1→g2 exists with g1 matched to p1 and g2 matched to p2; otherwise it must be deleted (ED). A ground-truth link without correct result link must be added (EA). A correct link whose type differs (continuation / division / merge) must be changed (EC). Links across gaps count as any other link</li>
 *     <li>AOGM = Σ weight × count; AOGM₀ = cost of building the ground truth from nothing (FN weight × #objects + EA weight × #links); TRA = 1 - min(AOGM, AOGM₀) / AOGM₀</li>
 *     <li>Divisions are matched with a frame tolerance (see {@link #setDivisionTolerance})</li>
 * </ol>
 * Approximation compared to the reference implementation: when an under-segmented result object carries one link that corresponds to several ground-truth links, all of them are considered correct.
 */
public class TrackGraphComparison {
    public enum ERROR {
        /** ground-truth object without matching result object */
        FN,
        /** result object without matching ground-truth object */
        FP,
        /** result object matching several ground-truth objects (under-segmentation) */
        NS,
        /** result link that does not exist in the ground truth: to delete */
        ED,
        /** ground-truth link that does not exist in the result: to add */
        EA,
        /** link that exists in both but with a different type (continuation / division / merge) */
        EC
    }
    public enum LINK_TYPE {CONTINUATION, DIVISION, MERGE}

    public static class Weights {
        public final EnumMap<ERROR, Double> weights = new EnumMap<>(ERROR.class);
        /**
         * Weights of the Cell Tracking Challenge TRA measure
         */
        public static Weights ctc() {
            Weights w = new Weights();
            w.weights.put(ERROR.NS, 5.);
            w.weights.put(ERROR.FN, 10.);
            w.weights.put(ERROR.FP, 1.);
            w.weights.put(ERROR.ED, 1.);
            w.weights.put(ERROR.EA, 1.5);
            w.weights.put(ERROR.EC, 1.);
            return w;
        }
        public static Weights unweighted() {
            Weights w = new Weights();
            for (ERROR e : ERROR.values()) w.weights.put(e, 1.);
            return w;
        }
        public double get(ERROR e) {
            return weights.getOrDefault(e, 0.);
        }
    }

    final ObjectMatcher matcher;
    Weights weights = Weights.ctc();
    int divisionTolerance = 0;

    public TrackGraphComparison(ObjectMatcher matcher) {
        this.matcher = matcher;
    }

    public TrackGraphComparison setWeights(Weights weights) {
        this.weights = weights;
        return this;
    }

    /**
     * @param frames a ground-truth division and a result division match if the result division is at most {@param frames} frames before or after, along the same lineage
     */
    public TrackGraphComparison setDivisionTolerance(int frames) {
        this.divisionTolerance = frames;
        return this;
    }

    public <G, P> Result<G, P> compare(TrackGraphView<G> groundTruth, TrackGraphView<P> result) {
        Result<G, P> res = new Result<>(weights);
        // 1) matching
        Set<Integer> frames = new TreeSet<>(groundTruth.objectsByFrame().keySet());
        frames.addAll(result.objectsByFrame().keySet());
        for (int f : frames) {
            Collection<G> gL = groundTruth.objectsByFrame().get(f);
            Collection<P> pL = result.objectsByFrame().get(f);
            for (ObjectMatcher.Match<G, P> m : matcher.match(gL, pL, groundTruth::region, result::region)) {
                res.g2p.put(m.groundTruth, m.result);
                res.p2g.computeIfAbsent(m.result, k -> new ArrayList<>()).add(m.groundTruth);
                if (!Double.isNaN(m.overlap)) {
                    res.intersection += m.overlap;
                    res.union += groundTruth.region(m.groundTruth).size() + result.region(m.result).size() - m.overlap;
                }
            }
        }
        // 2) object errors
        groundTruth.objects().forEach(g -> {
            ++res.groundTruthObjects;
            if (!res.g2p.containsKey(g)) res.addError(ERROR.FN, g, null, 1);
        });
        result.objects().forEach(p -> {
            ++res.resultObjects;
            List<G> gL = res.p2g.get(p);
            if (gL == null) res.addError(ERROR.FP, null, p, 1);
            else if (gL.size() > 1) res.addError(ERROR.NS, null, p, gL.size() - 1);
        });
        // 3) link errors
        Set<List<Object>> coveredGTLinks = new HashSet<>();
        result.objects().forEach(p2 -> result.previous(p2).forEach(p1 -> {
            ++res.resultLinks;
            List<G> g1L = res.p2g.getOrDefault(p1, Collections.emptyList());
            List<G> g2L = res.p2g.getOrDefault(p2, Collections.emptyList());
            boolean found = false;
            LINK_TYPE pType = linkType(result, p1, p2);
            for (G g2 : g2L) {
                for (G g1 : (Iterable<G>) groundTruth.previous(g2)::iterator) {
                    if (g1L.contains(g1)) {
                        found = true;
                        coveredGTLinks.add(Arrays.asList(g1, g2));
                        if (!pType.equals(linkType(groundTruth, g1, g2))) res.addError(ERROR.EC, g2, p2, 1);
                    }
                }
            }
            if (!found) res.addError(ERROR.ED, null, p2, 1);
        }));
        groundTruth.objects().forEach(g2 -> groundTruth.previous(g2).forEach(g1 -> {
            ++res.groundTruthLinks;
            if (!coveredGTLinks.contains(Arrays.asList(g1, g2))) res.addError(ERROR.EA, g2, res.g2p.get(g2), 1);
        }));
        // 4) divisions
        compareDivisions(groundTruth, result, res);
        return res;
    }

    protected static <O> LINK_TYPE linkType(TrackGraphView<O> view, O source, O target) {
        if (view.next(source).limit(2).count() > 1) return LINK_TYPE.DIVISION;
        if (view.previous(target).limit(2).count() > 1) return LINK_TYPE.MERGE;
        return LINK_TYPE.CONTINUATION;
    }

    protected <G, P> void compareDivisions(TrackGraphView<G> groundTruth, TrackGraphView<P> result, Result<G, P> res) {
        List<G> gDiv = groundTruth.objects().filter(g -> groundTruth.next(g).limit(2).count() > 1).collect(Collectors.toList());
        List<P> pDiv = result.objects().filter(p -> result.next(p).limit(2).count() > 1).collect(Collectors.toList());
        res.groundTruthDivisions = gDiv.size();
        res.resultDivisions = pDiv.size();
        // candidate pairs: the dividing result object matches a ground-truth object of the lineage of the ground-truth dividing object, within the tolerance
        List<Object[]> candidates = new ArrayList<>();
        for (G g : gDiv) {
            Map<G, Integer> lineage = lineageWindow(groundTruth, g, divisionTolerance);
            for (P p : pDiv) {
                List<G> pG = res.p2g.get(p);
                if (pG == null) continue;
                int best = Integer.MAX_VALUE;
                for (G gg : pG) {
                    Integer d = lineage.get(gg);
                    if (d != null && d < best) best = d;
                }
                if (best != Integer.MAX_VALUE) candidates.add(new Object[]{g, p, best});
            }
        }
        candidates.sort(Comparator.comparingInt(c -> (Integer) c[2]));
        Set<Object> usedG = new HashSet<>(), usedP = new HashSet<>();
        for (Object[] c : candidates) {
            if (usedG.contains(c[0]) || usedP.contains(c[1])) continue;
            usedG.add(c[0]);
            usedP.add(c[1]);
            ++res.matchedDivisions;
        }
        gDiv.stream().filter(g -> !usedG.contains(g)).forEach(res.missedDivisions::add);
        pDiv.stream().filter(p -> !usedP.contains(p)).forEach(res.wrongDivisions::add);
    }

    /**
     * @return objects of the lineage of {@param g} within {@param tolerance} frames (ancestors along single links, descendants), mapped to their frame distance to {@param g}
     */
    protected static <G> Map<G, Integer> lineageWindow(TrackGraphView<G> view, G g, int tolerance) {
        Map<G, Integer> res = new HashMap<>();
        int f = view.frame(g);
        res.put(g, 0);
        G cur = g;
        while (true) { // ancestors
            List<G> prev = view.previous(cur).collect(Collectors.toList());
            if (prev.size() != 1) break;
            cur = prev.get(0);
            int d = f - view.frame(cur);
            if (d > tolerance) break;
            res.put(cur, d);
        }
        Deque<G> queue = new ArrayDeque<>(); // descendants
        queue.add(g);
        while (!queue.isEmpty()) {
            G c = queue.poll();
            view.next(c).forEach(n -> {
                int d = view.frame(n) - f;
                if (d <= tolerance && !res.containsKey(n)) {
                    res.put(n, d);
                    queue.add(n);
                }
            });
        }
        return res;
    }

    public static class Result<G, P> {
        final Weights weights;
        final Map<G, P> g2p = new HashMap<>();
        final Map<P, List<G>> p2g = new HashMap<>();
        final EnumMap<ERROR, Integer> counts = new EnumMap<>(ERROR.class);
        final Map<G, EnumMap<ERROR, Integer>> groundTruthErrors = new HashMap<>();
        final Map<P, EnumMap<ERROR, Integer>> resultErrors = new HashMap<>();
        int groundTruthObjects, resultObjects, groundTruthLinks, resultLinks;
        int groundTruthDivisions, resultDivisions, matchedDivisions;
        final List<G> missedDivisions = new ArrayList<>();
        final List<P> wrongDivisions = new ArrayList<>();
        double intersection, union;

        Result(Weights weights) {
            this.weights = weights;
            for (ERROR e : ERROR.values()) counts.put(e, 0);
        }

        /**
         * Records an error. It is attributed to the result object if not null, otherwise to the ground-truth object
         */
        void addError(ERROR e, G g, P p, int count) {
            counts.merge(e, count, Integer::sum);
            if (p != null) resultErrors.computeIfAbsent(p, k -> new EnumMap<>(ERROR.class)).merge(e, count, Integer::sum);
            else if (g != null) groundTruthErrors.computeIfAbsent(g, k -> new EnumMap<>(ERROR.class)).merge(e, count, Integer::sum);
        }

        public int count(ERROR e) {
            return counts.get(e);
        }

        public double aogm() {
            double s = 0;
            for (ERROR e : ERROR.values()) s += weights.get(e) * counts.get(e);
            return s;
        }

        /**
         * @return cost of building the ground truth from an empty graph
         */
        public double aogm0() {
            return weights.get(ERROR.FN) * groundTruthObjects + weights.get(ERROR.EA) * groundTruthLinks;
        }

        /**
         * @return TRA score in [0, 1] (1 = perfect). NaN if the ground truth is empty
         */
        public double tra() {
            double a0 = aogm0();
            if (a0 == 0) return Double.NaN;
            return 1 - Math.min(aogm(), a0) / a0;
        }

        /**
         * @return pixel-wise Jaccard index of matched objects (overlap matching only), NaN otherwise
         */
        public double jaccard() {
            return union == 0 ? Double.NaN : intersection / union;
        }

        public double divisionPrecision() {
            return resultDivisions == 0 ? Double.NaN : (double) matchedDivisions / resultDivisions;
        }

        public double divisionRecall() {
            return groundTruthDivisions == 0 ? Double.NaN : (double) matchedDivisions / groundTruthDivisions;
        }

        public double divisionF1() {
            int denom = resultDivisions + groundTruthDivisions;
            return denom == 0 ? Double.NaN : 2. * matchedDivisions / denom;
        }

        public P getMatch(G groundTruth) {
            return g2p.get(groundTruth);
        }

        public List<G> getMatches(P result) {
            return p2g.getOrDefault(result, Collections.emptyList());
        }

        /**
         * @return errors attributed to result objects (FP, NS, ED, EC, and EA / FN when the ground-truth object has a match)
         */
        public Map<P, EnumMap<ERROR, Integer>> getResultErrors() {
            return Collections.unmodifiableMap(resultErrors);
        }

        /**
         * @return errors attributed to ground-truth objects (FN, and EA / EC when the ground-truth object has no match)
         */
        public Map<G, EnumMap<ERROR, Integer>> getGroundTruthErrors() {
            return Collections.unmodifiableMap(groundTruthErrors);
        }

        public List<G> getMissedDivisions() {
            return Collections.unmodifiableList(missedDivisions);
        }

        public List<P> getWrongDivisions() {
            return Collections.unmodifiableList(wrongDivisions);
        }

        public int getGroundTruthObjects() {return groundTruthObjects;}
        public int getResultObjects() {return resultObjects;}
        public int getGroundTruthLinks() {return groundTruthLinks;}
        public int getResultLinks() {return resultLinks;}
        public int getGroundTruthDivisions() {return groundTruthDivisions;}
        public int getResultDivisions() {return resultDivisions;}
        public int getMatchedDivisions() {return matchedDivisions;}

        @Override
        public String toString() {
            return String.format("TRA=%.4f AOGM=%.1f (AOGM0=%.1f) %s | objects GT=%d result=%d | links GT=%d result=%d | divisions GT=%d result=%d matched=%d", tra(), aogm(), aogm0(), counts, groundTruthObjects, resultObjects, groundTruthLinks, resultLinks, groundTruthDivisions, resultDivisions, matchedDivisions);
        }
    }
}
