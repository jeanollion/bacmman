package bacmman.processing.optimization;

import bacmman.data_structure.Region;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.SegmentedObjectEditor;
import bacmman.processing.tracking_evaluation.ObjectMatcher;
import bacmman.processing.tracking_evaluation.TrackGraphView;

import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Curated objects and result objects of the same scope (e.g. a curated parent track), by frame, given to an optimization objective. Links are those stored in the objects.
 * Optionally, the candidate objects proposed by the segmentation step (before the selection of objects by the tracker) are given: they allow to evaluate the tracking step alone, see {@link #detectedReference}
 */
public class CuratedSample {
    public final Map<Integer, List<SegmentedObject>> groundTruth, result;
    /** candidate objects given to the tracking step, by frame (null if unknown) */
    Map<Integer, List<SegmentedObject>> candidates;

    public CuratedSample(Map<Integer, List<SegmentedObject>> groundTruth, Map<Integer, List<SegmentedObject>> result) {
        this.groundTruth = groundTruth;
        this.result = result;
    }

    public CuratedSample setCandidates(Map<Integer, List<SegmentedObject>> candidates) {
        this.candidates = candidates;
        return this;
    }

    /**
     * @return candidate objects given to the tracking step (segmentation output, before the selection of objects by the tracker), by frame; null if unknown
     */
    public Map<Integer, List<SegmentedObject>> getCandidates() {
        return candidates;
    }

    public TrackGraphView<SegmentedObject> groundTruthView(boolean withLinks) {
        return TrackGraphView.ofSegmentedObjects(groundTruth, withLinks);
    }

    public TrackGraphView<SegmentedObject> resultView(boolean withLinks) {
        return TrackGraphView.ofSegmentedObjects(result, withLinks);
    }

    public int groundTruthCount() {
        return groundTruth.values().stream().mapToInt(Collection::size).sum();
    }

    /**
     * @return curated objects that are matched by a candidate object (see {@link #getCandidates()}), i.e. detected by the segmentation step
     */
    public Set<SegmentedObject> detectedGroundTruth(ObjectMatcher matcher) {
        if (candidates == null) throw new IllegalStateException("candidates are not set");
        Set<SegmentedObject> detected = new HashSet<>();
        for (Map.Entry<Integer, List<SegmentedObject>> e : groundTruth.entrySet()) {
            List<SegmentedObject> c = candidates.get(e.getKey());
            if (c == null || c.isEmpty()) continue;
            for (ObjectMatcher.Match<SegmentedObject, SegmentedObject> m : matcher.match(e.getValue(), c, SegmentedObject::getRegion, SegmentedObject::getRegion)) detected.add(m.groundTruth);
        }
        return detected;
    }

    /**
     * Reference to evaluate the tracking step alone, independently of the errors of the segmentation step: the curated objects detected by the segmentation (matched by a candidate object, see {@link #detectedGroundTruth}).
     * A curated object that was not detected is removed and its curated links are bridged: its previous and next curated objects are linked across the gap, if at most {@param maxGap} frames are missing (e.g. the maximal gap of the linker).
     * Thus linking across a missed object is correct (not penalized), and not linking across it is an error; missed curated objects are not counted.
     * @param detected curated objects detected by the segmentation (see {@link #detectedGroundTruth})
     * @return sample with the same result and candidates, whose curated objects and links are the reference
     */
    public CuratedSample detectedReference(Set<SegmentedObject> detected, int maxGap) {
        Set<SegmentedObject> all = groundTruth.values().stream().flatMap(Collection::stream).collect(Collectors.toSet());
        Map<Integer, List<SegmentedObject>> kept = new HashMap<>();
        groundTruth.forEach((f, l) -> {
            List<SegmentedObject> k = l.stream().filter(detected::contains).collect(Collectors.toList());
            if (!k.isEmpty()) kept.put(f, k);
        });
        CuratedSample res = new CuratedSample(kept, result) {
            @Override
            public TrackGraphView<SegmentedObject> groundTruthView(boolean withLinks) {
                return new TrackGraphView<SegmentedObject>() {
                    @Override public Map<Integer, ? extends Collection<SegmentedObject>> objectsByFrame() {return kept;}
                    @Override public Stream<SegmentedObject> previous(SegmentedObject o) {
                        return withLinks ? bridged(o, false, all, detected, maxGap).stream() : Stream.empty();
                    }
                    @Override public Stream<SegmentedObject> next(SegmentedObject o) {
                        return withLinks ? bridged(o, true, all, detected, maxGap).stream() : Stream.empty();
                    }
                    @Override public int frame(SegmentedObject o) {return o.getFrame();}
                    @Override public Region region(SegmentedObject o) {return o.getRegion();}
                };
            }
        };
        return res.setCandidates(candidates);
    }

    /**
     * @return detected curated objects linked to {@param o} (next if {@param next}, previous otherwise), possibly through curated objects that were not detected, with at most {@param maxGap} missing frames
     */
    static List<SegmentedObject> bridged(SegmentedObject o, boolean next, Set<SegmentedObject> all, Set<SegmentedObject> detected, int maxGap) {
        List<SegmentedObject> res = new ArrayList<>();
        Deque<SegmentedObject> queue = new ArrayDeque<>();
        Set<SegmentedObject> visited = new HashSet<>();
        queue.add(o);
        while (!queue.isEmpty()) {
            SegmentedObject cur = queue.poll();
            Stream<SegmentedObject> nexts = next ? SegmentedObjectEditor.getNext(cur) : SegmentedObjectEditor.getPrevious(cur);
            for (SegmentedObject n : (Iterable<SegmentedObject>) nexts::iterator) {
                if (!all.contains(n) || !visited.add(n)) continue;
                if (detected.contains(n)) {
                    if (cur == o || Math.abs(n.getFrame() - o.getFrame()) - 1 <= maxGap) res.add(n); // direct curated links are kept whatever their gap
                } else if (Math.abs(n.getFrame() - o.getFrame()) - 1 < maxGap) queue.add(n); // missed object: continue if a detected object can still be reached within the maximal gap
            }
        }
        return res;
    }
}
