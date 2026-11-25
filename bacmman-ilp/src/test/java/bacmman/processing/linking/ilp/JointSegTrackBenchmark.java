package bacmman.processing.linking.ilp;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.parameters.ContainerParameter;
import bacmman.configuration.parameters.NumberParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.core.Core;
import bacmman.data_structure.*;
import bacmman.data_structure.dao.*;
import bacmman.configuration.parameters.PostFilterSequence;
import bacmman.plugins.ProcessingPipelineWithTracking;
import bacmman.configuration.parameters.TrackPreFilterSequence;
import bacmman.plugins.plugins.trackers.DistanceTracker;
import bacmman.plugins.plugins.trackers.nested_spot_tracker.NestedSpot;
import bacmman.processing.linking.LinkingProblem;
import bacmman.processing.optimization.CompassSearch;
import bacmman.processing.optimization.TunableParameter;
import bacmman.processing.tracking_evaluation.ObjectMatcher;
import bacmman.utils.UnaryPair;
import org.junit.Assume;
import org.junit.Test;

import java.lang.reflect.Constructor;
import java.nio.file.Paths;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Real use case: permissive segmentation + linking with object selection, compared with the curated spots and links. Segmentation parameters, quality thresholds and linking costs are optimized together on half of the curated parent tracks and evaluated on the other half, against the current pipeline (DistanceTracker with its configured parameters: LAP + low-quality spot logic).
 * Parent tracks are duplicated in memory (as in test mode): the dataset is never modified. Run with:
 * -Dilp.datasets=DIR1,DIR2 -Dilp.selection=curated_bacteria [-Dilp.matchDist=3 (pixels)] [-Dilp.maxEvaluations=80] [-Dilp.threads=8] [-Dilp.maxGapOverride=3 -Dilp.maxDistOverride=0.7 -Dilp.maxDistGCOverride=1.1]
 */
public class JointSegTrackBenchmark {

    /** curated spots and links of a parent track (snapshot of the original objects) */
    static class GroundTruth {
        final Map<Integer, List<Region>> spotsByFrame = new HashMap<>();
        final Map<Region, String> bacteria = new HashMap<>(); // indices of the containing bacteria
        final List<UnaryPair<Region>> links = new ArrayList<>();
    }

    /** a curated parent track: duplicated parent track and ground truth */
    static class Track {
        final List<SegmentedObject> parentTrackDup;
        final GroundTruth gt;
        final Set<String> selectedBacteria;
        Track(List<SegmentedObject> parentTrackDup, GroundTruth gt, Set<String> selectedBacteria) {
            this.parentTrackDup = parentTrackDup;
            this.gt = gt;
            this.selectedBacteria = selectedBacteria;
        }
    }

    /** a dataset: its tracker, pre / post filters, and curated parent tracks */
    static class Dataset {
        String name;
        int oc;
        DistanceTracker tracker;
        bacmman.plugins.Segmenter segmenter;
        TrackPreFilterSequence tpf;
        PostFilterSequence pf;
        final List<Track> tracks = new ArrayList<>();
        MasterDAO db;
    }

    static NumberParameter<?> findNumber(List<? extends Parameter> params, String name) {
        for (Parameter p : params) {
            if (p instanceof NumberParameter && p.getName().equals(name)) return (NumberParameter<?>) p;
            if (p instanceof ContainerParameter) {
                NumberParameter<?> r = findNumber(((ContainerParameter<?, ?>) p).getChildren(), name);
                if (r != null) return r;
            }
        }
        return null;
    }

    static <T> T construct(Class<T> clazz, Class<?>[] types, Object... args) {
        try {
            Constructor<T> c = clazz.getDeclaredConstructor(types);
            c.setAccessible(true);
            return c.newInstance(args);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    static Dataset load(String dir, String selName) throws Exception {
        Dataset ds = new Dataset();
        ds.db = MasterDAOFactory.getDAO(Paths.get(dir));
        ds.db.setConfigurationReadOnly(true);
        Experiment xp = ds.db.getExperiment();
        ds.name = ds.db.getDBName();
        ds.oc = xp.getStructureIdx("Spots");
        int parentOC = xp.experimentStructure.getParentObjectClassIdx(ds.oc);
        bacmman.configuration.parameters.PluginParameter<bacmman.plugins.ProcessingPipeline> pp = xp.getStructure(ds.oc).getProcessingPipelineParameter().duplicate();
        ProcessingOptimizationBenchmark.useDistanceTracker(pp); // SegmentThenTrack with DistanceTracker (LAP configuration of the dataset)
        ProcessingPipelineWithTracking<?, ?> psc = (ProcessingPipelineWithTracking<?, ?>) pp.instantiatePlugin();
        ds.tracker = (DistanceTracker) psc.getTracker();
        ds.segmenter = ((bacmman.plugins.plugins.processing_pipeline.SegmentThenTrack) psc).getSegmenter();
        ds.tpf = psc.getTrackPreFilters(true);
        ds.pf = psc.getPostFilters();
        // tracker limits estimated from curated distances (in memory)
        for (String[] o : new String[][]{{"Maximum Frame Gap", "ilp.maxGapOverride"}, {"Maximum Linking Distance (FTF)", "ilp.maxDistOverride"}, {"Maximum Linking Distance", "ilp.maxDistGCOverride"}}) {
            String v = System.getProperty(o[1]);
            if (v != null) ds.tracker.setLinkerParameter(o[0].equals("Maximum Frame Gap") ? o[0] : o[0].endsWith("(FTF)") ? "Max. Distance" : "Max. Gap Distance", o[0].equals("Maximum Frame Gap") ? Double.parseDouble(v) : Double.parseDouble(v) / 0.19); // distances: multiples of the distance scale (0.19 µm, see ProcessingOptimizationBenchmark#useDistanceTracker)
        }
        Selection sel = ds.db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals(selName)).findAny().orElseThrow(() -> new IllegalArgumentException("Selection not found: " + selName));
        for (String position : sel.getAllPositions()) {
            ObjectDAO dao = ds.db.getDao(position);
            Processor.ensureScalerConfiguration(dao, ds.oc);
            Set<String> selected = sel.getElements(position).stream().map(Selection::indicesString).collect(Collectors.toSet());
            List<SegmentedObject> roots = dao.getRoots();
            Map<SegmentedObject, List<SegmentedObject>> parentTracks = SegmentedObjectUtils.getAllChildrenAsStream(roots.stream(), parentOC).collect(Collectors.groupingBy(SegmentedObject::getTrackHead));
            List<SegmentedObject> heads = new ArrayList<>(parentTracks.keySet());
            Collections.sort(heads);
            for (SegmentedObject head : heads) {
                List<SegmentedObject> pt = parentTracks.get(head);
                pt.sort(Comparator.comparingInt(SegmentedObject::getFrame));
                // ground truth: curated spots in selected bacteria
                LinkingProblem<NestedSpot> orig = ds.tracker.getLinkingProblem(ds.oc, pt, false, false, false);
                GroundTruth gt = new GroundTruth();
                Map<SegmentedObject, Region> inScope = new HashMap<>();
                SegmentedObjectUtils.getAllChildrenAsStream(pt.stream(), ds.oc).forEach(o -> {
                    NestedSpot s = orig.getMapper().getGraphObject(o.getRegion());
                    if (s == null) return;
                    String b = Selection.indicesString(s.parent());
                    if (!selected.contains(b)) return;
                    gt.spotsByFrame.computeIfAbsent(o.getFrame(), k -> new ArrayList<>()).add(o.getRegion());
                    gt.bacteria.put(o.getRegion(), b);
                    inScope.put(o, o.getRegion());
                });
                if (inScope.isEmpty()) continue;
                for (SegmentedObject o : inScope.keySet()) SegmentedObjectEditor.getPrevious(o).filter(inScope::containsKey).forEach(p -> gt.links.add(new UnaryPair<>(p.getRegion(), o.getRegion())));
                // duplicate the parent track without spots
                DuplicateMasterDAO<?, String> mDup = new DuplicateMasterDAO<>(ds.db, bacmman.data_structure.dao.UUID.generator(), Collections.singleton(ds.oc));
                DuplicateObjectDAO<?, String> dupDAO = mDup.getDao(position);
                dupDAO.setFrameRange(pt.get(0).getFrame(), pt.get(pt.size() - 1).getFrame());
                List<SegmentedObject> ptDup = dupDAO.getDuplicated(pt).sorted().collect(Collectors.toList());
                ds.tracks.add(new Track(ptDup, gt, selected));
            }
        }
        System.out.println(String.format("JOINT loaded %s: curated parent tracks=%d curated spots=%d links=%d", ds.name, ds.tracks.size(), ds.tracks.stream().mapToInt(t -> t.gt.bacteria.size()).sum(), ds.tracks.stream().mapToInt(t -> t.gt.links.size()).sum()));
        return ds;
    }

    /**
     * Segments the duplicated parent track with the current parameters of the tracker (segmenter, minimal quality)
     */
    static void segment(Dataset ds, Track t) {
        SegmentedObjectFactory factory = construct(SegmentedObjectFactory.class, new Class[]{int.class}, ds.oc);
        TrackLinkEditor editor = construct(TrackLinkEditor.class, new Class[]{int.class, Set.class, boolean.class}, ds.oc, new HashSet<>(), true);
        new bacmman.plugins.plugins.processing_pipeline.SegmentOnly(ds.segmenter).setTrackPreFilters(ds.tpf).setPostFilters(ds.pf).segmentAndTrack(ds.oc, t.parentTrackDup, factory, editor);
        ds.tracker.filterSpots(ds.oc, t.parentTrackDup, factory); // quality and minimal quality of the object selection
    }

    /**
     * Instance: candidates = segmented spots of the duplicated track, matched to the curated spots (center distance, one-to-one)
     */
    static LinkingTrainingSet.Instance<NestedSpot> instance(Dataset ds, Track t, double matchDist) {
        LinkingProblem<NestedSpot> p = ds.tracker.getLinkingProblem(ds.oc, t.parentTrackDup, true, false, false);
        Map<Region, NestedSpot> cand = new HashMap<>();
        for (Region r : p.getMapper().regions()) cand.put(r, p.getMapper().getGraphObject(r));
        Set<NestedSpot> scope = cand.values().stream().filter(s -> t.selectedBacteria.contains(Selection.indicesString(s.parent()))).collect(Collectors.toSet());
        Map<Integer, List<Region>> candByFrame = scope.stream().map(s -> p.getMapper().getRegion(s)).collect(Collectors.groupingBy(r -> cand.get(r).getFrame()));
        ObjectMatcher matcher = ObjectMatcher.distance(ObjectMatcher.MODE.CENTER_TO_CENTER, matchDist, false);
        Map<Region, NestedSpot> gtToCand = new HashMap<>();
        for (Map.Entry<Integer, List<Region>> e : t.gt.spotsByFrame.entrySet()) {
            for (ObjectMatcher.Match<Region, Region> m : matcher.match(e.getValue(), candByFrame.get(e.getKey()), Function.identity(), Function.identity())) gtToCand.put(m.groundTruth, cand.get(m.result));
        }
        Set<NestedSpot> gtObjects = new HashSet<>(gtToCand.values());
        Set<UnaryPair<NestedSpot>> gtLinks = new HashSet<>();
        int unmatchedLinks = 0;
        for (UnaryPair<Region> l : t.gt.links) {
            NestedSpot a = gtToCand.get(l.key), b = gtToCand.get(l.value);
            if (a == null || b == null) ++unmatchedLinks;
            else gtLinks.add(new UnaryPair<>(a, b));
        }
        LinkingTrainingSet.Instance<NestedSpot> inst = new LinkingTrainingSet.Instance<>(p, scope, gtObjects, gtLinks);
        inst.unmatchedObjects = t.gt.bacteria.size() - gtToCand.size();
        inst.unmatchedLinks = unmatchedLinks;
        return inst;
    }

    /**
     * Current pipeline (DistanceTracker: segmentation, LAP + low-quality logic) on the duplicated tracks, evaluated against the curated spots
     */
    static LinkingTrainingSet.Errors currentPipeline(Dataset ds, List<Track> tracks, double matchDist) {
        LinkingTrainingSet.Errors total = new LinkingTrainingSet.Errors();
        for (Track t : tracks) {
            long t0 = System.currentTimeMillis();
            segment(ds, t);
            LinkingTrainingSet.Instance<NestedSpot> inst = instance(ds, t, matchDist); // candidates before linking
            SegmentedObjectFactory factory = construct(SegmentedObjectFactory.class, new Class[]{int.class}, ds.oc);
            TrackLinkEditor editor = construct(TrackLinkEditor.class, new Class[]{int.class, Set.class, boolean.class}, ds.oc, new HashSet<>(), true);
            ds.tracker.track(ds.oc, t.parentTrackDup, true, false, false, factory, editor);
            Map<Region, NestedSpot> r2s = new HashMap<>();
            for (Region r : inst.problem.getMapper().regions()) r2s.put(r, inst.problem.getMapper().getGraphObject(r));
            List<SegmentedObject> remaining = SegmentedObjectUtils.getAllChildrenAsStream(t.parentTrackDup.stream(), ds.oc).collect(Collectors.toList());
            List<NestedSpot> kept = remaining.stream().map(o -> r2s.get(o.getRegion())).filter(Objects::nonNull).collect(Collectors.toList());
            List<UnaryPair<NestedSpot>> links = new ArrayList<>();
            for (SegmentedObject o : remaining) SegmentedObjectEditor.getPrevious(o).forEach(p -> {
                NestedSpot a = r2s.get(p.getRegion()), b = r2s.get(o.getRegion());
                if (a != null && b != null) links.add(new UnaryPair<>(a, b));
            });
            LinkingTrainingSet.Errors e = LinkingTrainingSet.errors(inst, kept, links);
            e.timeMs = System.currentTimeMillis() - t0;
            total.add(e);
        }
        return total;
    }

    /**
     * Segmentation parameters that are tuned, as tunable parameters of the tracker's configuration
     */
    static List<TunableParameter> segmentationParameters(List<Dataset> datasets) {
        List<TunableParameter> res = new ArrayList<>();
        String[][] defs = {{"Seed Laplacian Threshold", "0.5", "6"}, {"Propagation Threshold", "0.3", "5"}, {"Seed Threshold", "0.3", "5"}};
        for (String[] d : defs) {
            List<NumberParameter<?>> ps = datasets.stream().map(ds -> findNumber(Arrays.asList(ds.tracker.getParameters()), d[0])).collect(Collectors.toList());
            if (ps.contains(null)) continue;
            // same value for all datasets (one configuration is learned)
            res.add(new TunableParameter(d[0], Double.parseDouble(d[1]), Double.parseDouble(d[2]), false, false, () -> ps.get(0).getDoubleValue(), v -> ps.forEach(p -> p.setValue(v))));
        }
        return res;
    }

    static List<TunableParameter> qualityParameters(List<Dataset> datasets) {
        List<TunableParameter> res = new ArrayList<>();
        for (String name : new String[]{"Spot Quality Threshold", "Min. Spot Quality"}) {
            List<NumberParameter<?>> ps = datasets.stream().map(ds -> findNumber(Arrays.asList(ds.tracker.getParameters()), name)).collect(Collectors.toList());
            if (ps.contains(null)) continue;
            double v0 = ps.get(0).getDoubleValue();
            double lo = v0 > 0 ? v0 / 5 : -5, hi = v0 > 0 ? v0 * 3 : 10;
            res.add(new TunableParameter(name, lo, hi, false, false, () -> ps.get(0).getDoubleValue(), v -> ps.forEach(p -> p.setValue(v))));
        }
        return res;
    }

    @Test
    public void run() throws Exception {
        String datasets = System.getProperty("ilp.datasets");
        Assume.assumeTrue(datasets != null);
        Core.getCore();
        double matchDist = Double.parseDouble(System.getProperty("ilp.matchDist", "3"));
        int threads = Integer.getInteger("ilp.threads", 8);
        int maxEval = Integer.getInteger("ilp.maxEvaluations", 80);
        List<Dataset> dss = new ArrayList<>();
        try {
            for (String d : datasets.split(",")) dss.add(load(d, System.getProperty("ilp.selection", "curated_bacteria")));
            // train / test: alternate curated parent tracks
            Map<Dataset, List<Track>> train = new LinkedHashMap<>(), test = new LinkedHashMap<>();
            for (Dataset ds : dss) {
                train.put(ds, new ArrayList<>());
                test.put(ds, new ArrayList<>());
                for (int i = 0; i < ds.tracks.size(); ++i) (i % 2 == 0 ? train : test).get(ds).add(ds.tracks.get(i));
            }
            List<TunableParameter> seg = segmentationParameters(dss), qual = qualityParameters(dss);
            System.out.println("JOINT initial segmentation / quality parameters: " + seg + " " + qual);
            // baseline: current pipeline with the configured parameters
            LinkingTrainingSet.Errors base = new LinkingTrainingSet.Errors();
            for (Dataset ds : dss) base.add(currentPipeline(ds, test.get(ds), matchDist));
            System.out.println("JOINT test current pipeline (configured parameters): " + base);
            // joint search on the training tracks
            ILPCosts costs = new ILPCosts();
            costs.selectObjects = true;
            List<TunableParameter> link = ILPCostLearner.defaultParameters(costs, false, false);
            List<TunableParameter> all = new ArrayList<>(seg);
            all.addAll(qual);
            all.addAll(link);
            Map<String, LinkingTrainingSet<NestedSpot>> segCache = new HashMap<>(); // training sets by segmentation (and quality) parameters
            Function<Map<Dataset, List<Track>>, LinkingTrainingSet<NestedSpot>> build = tracks -> {
                LinkingTrainingSet<NestedSpot> set = new LinkingTrainingSet<>();
                tracks.forEach((ds, ts) -> ts.parallelStream().map(t -> {
                    synchronized (t) {
                        segment(ds, t);
                        return instance(ds, t, matchDist);
                    }
                }).collect(Collectors.toList()).forEach(set::add));
                return set;
            };
            long t0 = System.currentTimeMillis();
            List<CompassSearch.Evaluation> hist = new CompassSearch(all).setMaxEvaluations(maxEval).setLogger(s -> System.out.println("JOINT " + s)).minimize(p -> {
                String key = seg.toString() + qual.toString();
                LinkingTrainingSet<NestedSpot> set = segCache.computeIfAbsent(key, k -> build.apply(train));
                if (segCache.size() > 20) segCache.clear(); // memory
                LinkingTrainingSet.Errors e = set.evaluate(costs, false, threads);
                System.out.println("JOINT   " + all + " -> " + e);
                return e.aogm();
            });
            System.out.println(String.format("JOINT learned in %ds (%d evaluations): %s, train AOGM=%.1f", (System.currentTimeMillis() - t0) / 1000, hist.size() - 1, all, hist.get(hist.size() - 1).score));
            LinkingTrainingSet<NestedSpot> testSet = build.apply(test);
            System.out.println("JOINT test learned segmentation + ILP (compact): " + testSet.evaluate(costs, false, threads));
            LinkingTrainingSet.Errors learnedPipeline = new LinkingTrainingSet.Errors();
            for (Dataset ds : dss) learnedPipeline.add(currentPipeline(ds, test.get(ds), matchDist));
            System.out.println("JOINT test current pipeline (LAP) with learned segmentation / quality parameters: " + learnedPipeline);
        } finally {
            for (Dataset ds : dss) {
                ds.db.unlockConfiguration();
                ds.db.clearCache(false, false, true);
            }
        }
    }
}
