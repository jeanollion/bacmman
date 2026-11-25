package bacmman.processing.optimization;

import bacmman.configuration.parameters.ContainerParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.PluginParameter;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.SegmentedObjectEditor;
import bacmman.plugins.AnnotationReviewProvider;
import bacmman.plugins.ProcessingPipeline;
import bacmman.processing.tracking_evaluation.ObjectMatcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Review of curated data: finds curated objects and links that are likely wrongly annotated, using the probabilities given by a plugin of the processing pipeline ({@link AnnotationReviewProvider}, e.g. spot quality probability for the segmentation and link probability for the tracking).
 * <ul>
 *     <li>The candidates are segmented with the current pipeline (all candidates kept) in copies of the curated parent tracks, and matched to the curated objects</li>
 *     <li>Each candidate object / link is scored by the current model of the plugin ({@link MODE#CURRENT}), or by a model fitted on the curated data of the other segments of frames ({@link MODE#CROSS_VALIDATED}): the curated data is cut into contiguous segments of frames, and each segment is scored by a model fitted on the other segments, so that a model does not learn the annotation errors it scores</li>
 *     <li>Segmentation: curated objects whose matched candidate has a probability below the threshold, or that match no candidate. Optionally, candidates with a probability above 1 - threshold that match no curated object (possibly missed objects)</li>
 *     <li>Tracking: curated links whose candidate link has a probability below the threshold (or that are not candidate links), and candidate links between curated objects with a probability above 1 - threshold that are not curated (possibly missing links): both ends are returned</li>
 * </ul>
 */
public class AnnotationReview {
    static final Logger logger = LoggerFactory.getLogger(AnnotationReview.class);
    public enum MODE {CURRENT, CROSS_VALIDATED}

    final PluginParameter<ProcessingPipeline> pipeline;
    final int objectClassIdx;
    final ObjectMatcher matcher;
    MODE mode = MODE.CURRENT;
    int folds = 0;
    double threshold = 0.2;
    boolean missedObjects;
    Consumer<String> log = s -> {};

    /**
     * @param pipeline processing pipeline (copied)
     * @param matcher matching between curated and candidate objects
     */
    public AnnotationReview(PluginParameter<ProcessingPipeline> pipeline, int objectClassIdx, ObjectMatcher matcher) {
        this.pipeline = pipeline.duplicate();
        this.objectClassIdx = objectClassIdx;
        this.matcher = matcher;
        if (!configureProviders(this.pipeline)) throw new IllegalArgumentException("No plugin of the processing pipeline gives probabilities to review curated data");
    }

    public AnnotationReview setMode(MODE mode) {
        this.mode = mode;
        return this;
    }

    /** @param folds number of segments of the cross-validation, 0: automatic (see {@link #autoFolds}) */
    public AnnotationReview setFolds(int folds) {
        this.folds = Math.max(0, folds);
        return this;
    }

    /** @param threshold curated objects / links with a probability below are suspicious; non-curated candidates with a probability above 1 - threshold are possibly missing */
    public AnnotationReview setThreshold(double threshold) {
        this.threshold = threshold;
        return this;
    }

    /** @param missedObjects whether candidates that are very likely true but not curated are returned */
    public AnnotationReview setMissedObjects(boolean missedObjects) {
        this.missedObjects = missedObjects;
        return this;
    }

    public AnnotationReview setLogger(Consumer<String> log) {
        this.log = log == null ? s -> {} : log;
        return this;
    }

    /** @return whether a plugin of {@param pipeline} implements {@link AnnotationReviewProvider} */
    public static boolean isSupported(PluginParameter<ProcessingPipeline> pipeline) {
        return findProvider(pipeline) != null;
    }

    static PluginParameter<?> findProvider(Parameter p) {
        if (p instanceof PluginParameter && ((PluginParameter<?>) p).isOnePluginSet() && AnnotationReviewProvider.class.isAssignableFrom(((PluginParameter<?>) p).getSelectedPluginClass())) return (PluginParameter<?>) p;
        if (p instanceof ContainerParameter) for (Object child : ((ContainerParameter<?, ?>) p).getChildren()) {
            PluginParameter<?> r = findProvider((Parameter) child);
            if (r != null) return r;
        }
        return null;
    }

    static boolean configureProviders(PluginParameter<ProcessingPipeline> pipeline) {
        PluginParameter pp = findProvider(pipeline);
        if (pp == null) return false;
        AnnotationReviewProvider instance = (AnnotationReviewProvider) pp.instantiatePlugin();
        instance.configureForReview();
        pp.setPlugin((bacmman.plugins.Plugin) instance);
        return true;
    }

    AnnotationReviewProvider provider() {
        return (AnnotationReviewProvider) findProvider(pipeline).instantiatePlugin();
    }

    /**
     * @return number of segments of the cross-validation for {@param positives} curated items: with few curated data, models need most of it (10 segments: 90% for training); with more data, fewer segments are enough (faster)
     */
    public static int autoFolds(int positives) {
        if (positives < 200) return 10;
        if (positives < 1000) return 5;
        return 3;
    }

    // ---------- items ----------

    static class Unit { // frame of a curated track: unit of the segments of the cross-validation
        final int track, frame;
        Unit(int track, int frame) {
            this.track = track;
            this.frame = frame;
        }
        @Override public boolean equals(Object o) {
            return o instanceof Unit && ((Unit) o).track == track && ((Unit) o).frame == frame;
        }
        @Override public int hashCode() {
            return 31 * track + frame;
        }
    }

    static class Item {
        final Unit unit, unit2; // unit2: target of a link (null for objects)
        final double[] x;
        final boolean y;
        double p = Double.NaN;
        Item(Unit unit, Unit unit2, double[] x, boolean y) {
            this.unit = unit;
            this.unit2 = unit2;
            this.x = x;
            this.y = y;
        }
    }

    /** suspicious curated objects: object → lowest probability; missed objects: candidate (in a copy of the parent track) → probability */
    public static class Result {
        public final Map<SegmentedObject, Double> segmentation = new HashMap<>(), tracking = new HashMap<>();
        /** curated objects that match no candidate (included in {@link #segmentation} with probability 0) */
        public final Set<SegmentedObject> notDetected = new HashSet<>();
        /** curated links that are not candidate links (both ends included in {@link #tracking} with probability 0) */
        public int notCandidateLinks, suspiciousLinks, missingLinks, skippedTracks;
        public final Map<SegmentedObject, Double> missed = new HashMap<>();
        /** curated track of each missed object */
        public final Map<SegmentedObject, CuratedTracks.Track> missedTrack = new HashMap<>();
        public String summary;

        static void put(Map<SegmentedObject, Double> map, SegmentedObject o, double p) {
            map.merge(o, p, Math::min);
        }
    }

    /**
     * @param segmentationTracks curated tracks reviewed for the segmentation (copies of the parent tracks: their children are replaced by the candidates)
     * @param trackingTracks curated tracks reviewed for the tracking (may contain tracks of {@param segmentationTracks})
     */
    public Result run(List<CuratedTracks.Track> segmentationTracks, List<CuratedTracks.Track> trackingTracks) {
        List<CuratedTracks.Track> tracks = new ArrayList<>(new LinkedHashSet<>(segmentationTracks));
        for (CuratedTracks.Track t : trackingTracks) if (!tracks.contains(t)) tracks.add(t);
        Set<CuratedTracks.Track> segSet = new HashSet<>(segmentationTracks), trackSet = new HashSet<>(trackingTracks);
        Result res = new Result();
        if (tracks.isEmpty()) {
            res.summary = "no curated data";
            return res;
        }
        ProcessingOptimizer opt = new ProcessingOptimizer(pipeline, objectClassIdx, tracks);
        opt.setLogger(log);
        AnnotationReviewProvider provider = provider();
        log.accept("annotation review: " + provider.describeReview() + (mode == MODE.CROSS_VALIDATED ? ", cross-validated" : ", current model"));
        List<Item> objects = new ArrayList<>(), links = new ArrayList<>();
        Map<Item, SegmentedObject> objectGT = new HashMap<>(); // candidate item → curated object (null: not curated)
        Map<Item, SegmentedObject> objectCandidate = new HashMap<>();
        Map<Item, SegmentedObject[]> linkGT = new HashMap<>(); // link item → {curated source, curated target}
        Map<Item, SegmentedObject[]> curatedLinks = new HashMap<>(); // candidate link item → curated link (source, target)
        List<SegmentedObject[]> notCandidate = new ArrayList<>();
        boolean reviewSeg = false, reviewTrack = false;
        for (int ti = 0; ti < tracks.size(); ++ti) {
            CuratedTracks.Track t = tracks.get(ti);
            boolean seg = segSet.contains(t), trk = trackSet.contains(t);
            synchronized (t) {
                CuratedSample s;
                try {
                    s = opt.candidateSamples(Collections.singletonList(t)).get(0);
                } catch (RuntimeException e) { // e.g. missing images
                    log.accept("annotation review: " + t + " is skipped: the segmentation failed (" + e.getMessage() + ")");
                    logger.warn("annotation review: segmentation of " + t, e);
                    ++res.skippedTracks;
                    continue;
                }
                Map<SegmentedObject, SegmentedObject> toGt = new HashMap<>();
                s.groundTruth.forEach((fr, gt) -> {
                    List<SegmentedObject> r = s.result.get(fr);
                    if (r != null && !r.isEmpty()) for (ObjectMatcher.Match<SegmentedObject, SegmentedObject> m : matcher.match(gt, r, SegmentedObject::getRegion, SegmentedObject::getRegion)) toGt.put(m.result, m.groundTruth);
                });
                Map<SegmentedObject, SegmentedObject> toCandidate = new HashMap<>();
                toGt.forEach((c, g) -> toCandidate.put(g, c));
                Set<SegmentedObject> inScope = new HashSet<>();
                s.result.values().forEach(inScope::addAll);
                Set<SegmentedObject> gtAll = new HashSet<>();
                s.groundTruth.values().forEach(gtAll::addAll);
                if (seg) {
                    Map<SegmentedObject, double[]> f = provider.objectFeatures(objectClassIdx, t.parentTrack);
                    if (f != null) {
                        reviewSeg = true;
                        for (SegmentedObject c : inScope) {
                            double[] x = f.get(c);
                            if (x == null) continue;
                            Item it = new Item(new Unit(ti, c.getFrame()), null, x, toGt.containsKey(c));
                            objects.add(it);
                            objectGT.put(it, toGt.get(c));
                            objectCandidate.put(it, c);
                        }
                        for (SegmentedObject g : gtAll) if (!toCandidate.containsKey(g)) {
                            res.notDetected.add(g);
                            Result.put(res.segmentation, g, 0);
                        }
                    }
                }
                if (trk) {
                    List<Object[]> lf = provider.linkFeatures(objectClassIdx, t.parentTrack);
                    if (lf != null) {
                        reviewTrack = true;
                        Set<SegmentedObject> detected = new HashSet<>(toGt.values());
                        Map<List<SegmentedObject>, Item> byPair = new HashMap<>();
                        for (Object[] l : lf) {
                            SegmentedObject a = (SegmentedObject) l[0], b = (SegmentedObject) l[1];
                            if (!inScope.contains(a) || !inScope.contains(b)) continue;
                            SegmentedObject ga = toGt.get(a), gb = toGt.get(b);
                            Item it = new Item(new Unit(ti, a.getFrame()), new Unit(ti, b.getFrame()), (double[]) l[2], curatedPath(ga, gb, gtAll, detected));
                            links.add(it);
                            if (ga != null && gb != null) {
                                linkGT.put(it, new SegmentedObject[]{ga, gb});
                                byPair.put(Arrays.asList(ga, gb), it);
                            }
                        }
                        for (SegmentedObject g : gtAll) { // curated links between detected curated objects
                            if (!detected.contains(g)) continue;
                            SegmentedObjectEditor.getNext(g).filter(gtAll::contains).filter(detected::contains).forEach(n -> {
                                Item it = byPair.get(Arrays.asList(g, n));
                                if (it != null) curatedLinks.put(it, new SegmentedObject[]{g, n});
                                else notCandidate.add(new SegmentedObject[]{g, n});
                            });
                        }
                    }
                }
            }
        }
        if (!reviewSeg && !reviewTrack) {
            res.summary = "the plugin gives no probability for the curated data";
            return res;
        }
        if (reviewSeg) score(objects, provider::objectModel, provider::fitObjectModel, "segmentation");
        if (reviewTrack) score(links, provider::linkModel, provider::fitLinkModel, "tracking");
        double high = 1 - threshold;
        for (Item it : objects) {
            if (Double.isNaN(it.p)) continue;
            SegmentedObject g = objectGT.get(it);
            if (g != null) {
                if (it.p < threshold) Result.put(res.segmentation, g, it.p);
            } else if (missedObjects && it.p > high) {
                res.missed.put(objectCandidate.get(it), it.p);
                res.missedTrack.put(objectCandidate.get(it), tracks.get(it.unit.track));
            }
        }
        for (Map.Entry<Item, SegmentedObject[]> e : curatedLinks.entrySet()) {
            double p = e.getKey().p;
            if (Double.isNaN(p) || p >= threshold) continue;
            ++res.suspiciousLinks;
            for (SegmentedObject o : e.getValue()) Result.put(res.tracking, o, p);
        }
        for (SegmentedObject[] l : notCandidate) {
            ++res.notCandidateLinks;
            for (SegmentedObject o : l) Result.put(res.tracking, o, 0);
        }
        for (Map.Entry<Item, SegmentedObject[]> e : linkGT.entrySet()) {
            Item it = e.getKey();
            if (it.y || Double.isNaN(it.p) || it.p <= high) continue;
            ++res.missingLinks;
            for (SegmentedObject o : e.getValue()) Result.put(res.tracking, o, it.p);
        }
        res.summary = String.format("segmentation: %d suspicious curated objects (%d not detected)%s; tracking: %d suspicious curated links (%d not candidate links), %d possibly missing links (%d objects)",
                res.segmentation.size(), res.notDetected.size(), missedObjects ? ", " + res.missed.size() + " possibly missed objects" : "", res.suspiciousLinks, res.notCandidateLinks, res.missingLinks, res.tracking.size());
        if (!reviewSeg) res.summary = res.summary.replaceFirst("segmentation: [^;]*; ", "");
        if (!reviewTrack) res.summary = res.summary.replaceFirst("; tracking: .*", "");
        if (res.skippedTracks > 0) res.summary += String.format(" (%d of %d curated tracks skipped: segmentation failed)", res.skippedTracks, tracks.size());
        log.accept("annotation review: " + res.summary);
        return res;
    }

    /**
     * Sets the probability of each item: current model, or cross-validated models (segments of contiguous frames)
     */
    void score(List<Item> items, java.util.function.Supplier<AnnotationReviewProvider.Model> current, java.util.function.BiFunction<List<double[]>, List<Boolean>, AnnotationReviewProvider.Model> fit, String task) {
        if (items.isEmpty()) return;
        long pos = items.stream().filter(i -> i.y).count();
        if (mode == MODE.CURRENT) {
            AnnotationReviewProvider.Model m = current.get();
            if (m == null) {
                m = fit.apply(items.stream().map(i -> i.x).collect(Collectors.toList()), items.stream().map(i -> i.y).collect(Collectors.toList()));
                log.accept(task + ": no current model: model fitted on all curated data");
            }
            if (m == null) {
                log.accept(task + ": no model");
                return;
            }
            for (Item i : items) i.p = m.probability(i.x);
            return;
        }
        // segments: units ordered by track then frame, cut into contiguous segments with the same number of curated items
        TreeMap<Integer, TreeMap<Integer, Integer>> counts = new TreeMap<>();
        for (Item i : items) counts.computeIfAbsent(i.unit.track, k -> new TreeMap<>()).merge(i.unit.frame, i.y ? 1 : 0, Integer::sum);
        List<Unit> units = new ArrayList<>();
        List<Integer> weights = new ArrayList<>();
        counts.forEach((t, m) -> m.forEach((f, c) -> {
            units.add(new Unit(t, f));
            weights.add(c);
        }));
        int k = Math.min(folds > 0 ? folds : autoFolds((int) pos), units.size());
        if (k < 2) {
            log.accept(task + ": not enough frames for cross-validation: current model used");
            mode = MODE.CURRENT;
            score(items, current, fit, task);
            mode = MODE.CROSS_VALIDATED;
            return;
        }
        Map<Unit, Integer> fold = new HashMap<>();
        double total = weights.stream().mapToInt(Integer::intValue).sum(), cum = 0;
        for (int u = 0; u < units.size(); ++u) {
            int f = total > 0 ? (int) Math.min(k - 1, Math.floor(cum / total * k)) : (int) ((long) u * k / units.size());
            fold.put(units.get(u), f);
            cum += weights.get(u);
        }
        int segments = 0;
        Integer prev = null;
        for (Unit u : units) {
            int f = fold.get(u);
            if (prev == null || f != prev) ++segments;
            prev = f;
        }
        log.accept(String.format("%s: cross-validation on %d segments of frames (%d models, %d curated items, %d candidates)", task, segments, k, pos, items.size()));
        for (int f = 0; f < k; ++f) {
            int ff = f;
            List<double[]> X = new ArrayList<>();
            List<Boolean> y = new ArrayList<>();
            List<Item> test = new ArrayList<>();
            for (Item i : items) {
                boolean inFold = fold.get(i.unit) == ff;
                boolean touches = inFold || (i.unit2 != null && Objects.equals(fold.get(i.unit2), ff));
                if (inFold) test.add(i);
                else if (!touches) {
                    X.add(i.x);
                    y.add(i.y);
                }
            }
            if (test.isEmpty()) continue;
            AnnotationReviewProvider.Model m = y.contains(true) && y.contains(false) ? fit.apply(X, y) : null;
            if (m == null) {
                m = current.get();
                log.accept(task + ": model " + (f + 1) + " could not be fitted: current model used for its segment");
            }
            if (m == null) continue;
            for (Item i : test) i.p = m.probability(i.x);
        }
    }

    /**
     * @return whether the curated objects {@param ga} and {@param gb} are linked by a curated path (possibly across curated objects that are not detected)
     */
    public static boolean curatedPath(SegmentedObject ga, SegmentedObject gb, Set<SegmentedObject> gtAll, Set<SegmentedObject> detected) {
        if (ga == null || gb == null || gb.getFrame() <= ga.getFrame()) return false;
        Deque<SegmentedObject> queue = new ArrayDeque<>(Collections.singleton(ga));
        Set<SegmentedObject> seen = new HashSet<>();
        while (!queue.isEmpty()) {
            SegmentedObject c = queue.poll();
            for (SegmentedObject n : (Iterable<SegmentedObject>) SegmentedObjectEditor.getNext(c)::iterator) {
                if (!gtAll.contains(n) || !seen.add(n) || n.getFrame() > gb.getFrame()) continue;
                if (n == gb) return true;
                if (!detected.contains(n) && n.getFrame() < gb.getFrame()) queue.add(n);
            }
        }
        return false;
    }
}
