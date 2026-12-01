package bacmman.processing.linking.ilp;

import bacmman.configuration.experiment.Experiment;
import bacmman.core.Core;
import bacmman.data_structure.*;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.data_structure.dao.ObjectDAO;
import bacmman.plugins.Linker;
import bacmman.plugins.ProcessingPipeline;
import bacmman.plugins.ProcessingPipelineWithTracking;
import bacmman.plugins.plugins.linkers.ILPLinker;
import bacmman.plugins.plugins.linkers.LAPLinker;
import bacmman.plugins.plugins.trackers.DistanceTracker;
import bacmman.plugins.plugins.trackers.nested_spot_tracker.NestedSpot;
import bacmman.processing.linking.LinkingProblem;
import bacmman.processing.linking.TrackLengthDistribution;
import bacmman.processing.matching.ObjectGraph;
import bacmman.processing.tracking_evaluation.ObjectMatcher;
import bacmman.processing.tracking_evaluation.TrackGraphComparison;
import bacmman.processing.tracking_evaluation.TrackGraphView;
import org.junit.Assume;
import org.junit.Test;

import java.nio.file.Paths;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Linking of curated spots with the distance of the DistanceTracker configured in a dataset, compared with the curated links. Read-only. Run with:
 * -Dilp.dataset=DIR -Dilp.objectClass=Spots [-Dilp.selection=NAME (bacteria selection: only spots in these bacteria are evaluated)] [-Dilp.methods=LAP,COMPACT,COLUMN_GENERATION] [-Dilp.split=false -Dilp.merge=false] [-Dilp.lengthMean=0 -Dilp.lengthSD=0 -Dilp.minLength=0 -Dilp.maxLength=0] [-Dilp.threads=1] [-Dilp.maxParentTracks=0]
 */
public class SpotBenchmark {

    static class Totals {
        long time;
        final EnumMap<TrackGraphComparison.ERROR, Integer> errors = new EnumMap<>(TrackGraphComparison.ERROR.class);
        double aogm, aogm0;
        int gtLinks, resLinks, gtDiv, resDiv, matchedDiv;
        void add(TrackGraphComparison.Result<SegmentedObject, SegmentedObject> r, long t) {
            time += t;
            for (TrackGraphComparison.ERROR e : TrackGraphComparison.ERROR.values()) errors.merge(e, r.count(e), Integer::sum);
            aogm += r.aogm();
            aogm0 += r.aogm0();
            gtLinks += r.getGroundTruthLinks();
            resLinks += r.getResultLinks();
            gtDiv += r.getGroundTruthDivisions();
            resDiv += r.getResultDivisions();
            matchedDiv += r.getMatchedDivisions();
        }
        @Override public String toString() {
            return String.format("time=%dms TRA=%.4f AOGM=%.1f %s links GT=%d result=%d splits GT=%d result=%d matched=%d", time, 1 - Math.min(aogm, aogm0) / aogm0, aogm, errors, gtLinks, resLinks, gtDiv, resDiv, matchedDiv);
        }
    }

    static final ObjectMatcher IDENTITY = new ObjectMatcher(ObjectMatcher.MODE.CENTER_TO_CENTER) {
        @Override
        public <G, P> List<Match<G, P>> match(Collection<G> groundTruth, Collection<P> result, Function<G, Region> gRegion, Function<P, Region> pRegion) {
            if (groundTruth == null || result == null) return Collections.emptyList();
            Set<P> r = new HashSet<>(result);
            List<Match<G, P>> m = new ArrayList<>();
            for (G g : groundTruth) if (r.contains(g)) m.add(new Match<>(g, (P) g, Double.NaN, 0));
            return m;
        }
    };

    /**
     * View of a linker result on segmented objects
     */
    static TrackGraphView<SegmentedObject> resultView(ObjectGraph<NestedSpot> graph, Map<Region, SegmentedObject> regionToObject, Collection<SegmentedObject> objects) {
        Map<Integer, List<SegmentedObject>> byFrame = objects.stream().collect(Collectors.groupingBy(SegmentedObject::getFrame));
        Set<SegmentedObject> all = new HashSet<>(objects);
        Function<SegmentedObject, NestedSpot> spot = o -> graph.graphObjectMapper.getGraphObject(o.getRegion());
        Function<NestedSpot, SegmentedObject> so = s -> regionToObject.get(graph.graphObjectMapper.getRegion(s));
        return new TrackGraphView<SegmentedObject>() {
            @Override public Map<Integer, ? extends Collection<SegmentedObject>> objectsByFrame() {return byFrame;}
            @Override public Stream<SegmentedObject> previous(SegmentedObject o) {
                NestedSpot s = spot.apply(o);
                return s == null ? Stream.empty() : graph.getAllPreviousAsStream(s).map(so).filter(all::contains);
            }
            @Override public Stream<SegmentedObject> next(SegmentedObject o) {
                NestedSpot s = spot.apply(o);
                return s == null ? Stream.empty() : graph.getAllNextsAsStream(s).map(so).filter(all::contains);
            }
            @Override public int frame(SegmentedObject o) {return o.getFrame();}
            @Override public Region region(SegmentedObject o) {return o.getRegion();}
        };
    }

    @Test
    public void run() throws Exception {
        if (Boolean.getBoolean("ilp.lengthFromCurated")) {
            String methods = System.getProperty("ilp.methods");
            System.setProperty("ilp.methods", "NONE");
            List<Double> l = runOnce();
            System.setProperty("ilp.methods", methods == null ? "LAP,COMPACT,COLUMN_GENERATION" : methods);
            int max = (int) l.stream().mapToDouble(Double::doubleValue).max().orElse(1);
            double[] counts = new double[max + 1];
            for (double v : l) counts[(int) v] += 1;
            curatedLength = TrackLengthDistribution.fromHistogram(counts, 1);
            System.out.println("SPOT track-length distribution from " + l.size() + " curated tracks, mode " + curatedLength.getMode());
        }
        runOnce();
    }

    List<Double> runOnce() throws Exception {
        String datasetDir = System.getProperty("ilp.dataset");
        Assume.assumeTrue(datasetDir != null);
        Core.getCore();
        MasterDAO db = MasterDAOFactory.getDAO(Paths.get(datasetDir));
        db.setConfigurationReadOnly(true);
        try {
            Experiment xp = db.getExperiment();
            int oc = xp.getStructureIdx(System.getProperty("ilp.objectClass", "Spots"));
            int parentOC = xp.experimentStructure.getParentObjectClassIdx(oc);
            ProcessingPipeline<?> pp = xp.getStructure(oc).getProcessingScheme();
            DistanceTracker tracker = (DistanceTracker) ((ProcessingPipelineWithTracking<?, ?>) pp).getTracker();
            String selName = System.getProperty("ilp.selection");
            Selection sel = selName == null ? null : db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals(selName)).findAny().orElseThrow(() -> new IllegalArgumentException("Selection not found: " + selName));
            int compartmentOC = -1;
            List<String> methods = Arrays.stream(System.getProperty("ilp.methods", "LAP,COMPACT,COLUMN_GENERATION").split(",")).filter(m -> !m.equals("NONE")).collect(Collectors.toList());
            // split / merge: tracker settings unless given
            boolean split = System.getProperty("ilp.split") != null ? Boolean.getBoolean("ilp.split") : tracker.getParameters() != null && (splitSetting(tracker, "Allow splitting") || splitSetting(tracker, "Allow Splits"));
            boolean merge = System.getProperty("ilp.merge") != null ? Boolean.getBoolean("ilp.merge") : tracker.getParameters() != null && (splitSetting(tracker, "Allow merging") || splitSetting(tracker, "Allow Merges"));
            int maxParentTracks = Integer.getInteger("ilp.maxParentTracks", 0);
            Map<String, Totals> totals = new LinkedHashMap<>();
            for (String m : methods) totals.put(m, new Totals());
            List<Double> trackLengths = new ArrayList<>();
            int nParentTracks = 0, nSpots = 0;
            List<String> positions = sel == null ? Arrays.asList(xp.getPositionsAsString()) : new ArrayList<>(sel.getAllPositions());
            System.out.println(String.format("SPOT dataset=%s class=%s parent class=%s selection=%s positions=%d methods=%s split=%b merge=%b", db.getDBName(), xp.getStructure(oc).getName(), parentOC < 0 ? "root" : xp.getStructure(parentOC).getName(), selName, positions.size(), methods, split, merge));
            outer:
            for (String position : positions) {
                ObjectDAO dao = db.getDao(position);
                List<SegmentedObject> roots = dao.getRoots();
                Set<SegmentedObject> selected = sel == null ? null : new HashSet<>(sel.getElements(position));
                Map<SegmentedObject, List<SegmentedObject>> parentTracks = (parentOC < 0 ? roots.stream() : SegmentedObjectUtils.getAllChildrenAsStream(roots.stream(), parentOC))
                        .collect(Collectors.groupingBy(SegmentedObject::getTrackHead));
                for (List<SegmentedObject> pt : parentTracks.values()) {
                    pt.sort(Comparator.comparingInt(SegmentedObject::getFrame));
                    List<SegmentedObject> spots = SegmentedObjectUtils.getAllChildrenAsStream(pt.stream(), oc).collect(Collectors.toList());
                    if (spots.isEmpty()) continue;
                    LinkingProblem<NestedSpot> base = tracker.getLinkingProblem(oc, pt, false, split, merge);
                    Map<Region, SegmentedObject> regionToObject = spots.stream().collect(Collectors.toMap(SegmentedObject::getRegion, o -> o));
                    // evaluated spots: in the selected bacteria
                    List<SegmentedObject> evaluated = spots.stream().filter(o -> {
                        NestedSpot s = base.getMapper().getGraphObject(o.getRegion());
                        return s != null && (selected == null || selected.contains(s.parent()));
                    }).collect(Collectors.toList());
                    if (evaluated.isEmpty()) continue;
                    ++nParentTracks;
                    nSpots += evaluated.size();
                    Map<Integer, List<SegmentedObject>> gtByFrame = evaluated.stream().collect(Collectors.groupingBy(SegmentedObject::getFrame));
                    TrackGraphView<SegmentedObject> gt = TrackGraphView.ofSegmentedObjects(gtByFrame, true);
                    // curated track lengths (between events)
                    for (SegmentedObject o : evaluated) {
                        List<SegmentedObject> prev = gt.previous(o).collect(Collectors.toList());
                        boolean start = prev.size() != 1 || gt.next(prev.get(0)).count() != 1;
                        if (!start) continue;
                        SegmentedObject cur = o;
                        while (true) {
                            List<SegmentedObject> next = gt.next(cur).collect(Collectors.toList());
                            if (next.size() != 1 || gt.previous(next.get(0)).count() != 1) break;
                            cur = next.get(0);
                        }
                        trackLengths.add((double) (cur.getFrame() - o.getFrame() + 1));
                    }
                    for (String m : methods) {
                        LinkingProblem<NestedSpot> p = tracker.getLinkingProblem(oc, pt, false, split, merge);
                        Map<Region, SegmentedObject> r2o = spots.stream().collect(Collectors.toMap(SegmentedObject::getRegion, o -> o));
                        Linker linker = linker(m);
                        long t0 = System.currentTimeMillis();
                        Linker.LinkingResult<NestedSpot> res = linker.link(p);
                        long t1 = System.currentTimeMillis();
                        List<SegmentedObject> kept = evaluated.stream().filter(o -> {
                            NestedSpot s = p.getMapper().getGraphObject(o.getRegion());
                            return s != null && res.isSelected(s);
                        }).collect(Collectors.toList());
                        TrackGraphComparison.Result<SegmentedObject, SegmentedObject> cmp = new TrackGraphComparison(IDENTITY).setDivisionTolerance(1).compare(gt, resultView(res.graph, r2o, kept));
                        totals.get(m).add(cmp, t1 - t0);
                    }
                    if (maxParentTracks > 0 && nParentTracks >= maxParentTracks) break outer;
                }
            }
            double[] tl = trackLengths.stream().mapToDouble(Double::doubleValue).sorted().toArray();
            double mean = Arrays.stream(tl).average().orElse(Double.NaN), sd = Math.sqrt(Arrays.stream(tl).map(x -> (x - mean) * (x - mean)).average().orElse(Double.NaN));
            System.out.println(String.format("SPOT parent tracks=%d evaluated spots=%d curated tracks=%d length mean=%.1f sd=%.1f median=%.0f q90=%.0f max=%.0f", nParentTracks, nSpots, tl.length, mean, sd, tl.length > 0 ? tl[tl.length / 2] : Double.NaN, tl.length > 0 ? tl[(int) (0.9 * (tl.length - 1))] : Double.NaN, tl.length > 0 ? tl[tl.length - 1] : Double.NaN));
            for (Map.Entry<String, Totals> e : totals.entrySet()) System.out.println("SPOT " + e.getKey() + ": " + e.getValue());
            return trackLengths;
        } finally {
            db.unlockConfiguration();
            db.clearCache(false, false, true);
        }
    }

    static boolean splitSetting(DistanceTracker tracker, String name) {
        return find(Arrays.asList(tracker.getParameters()), name);
    }

    static boolean find(List<? extends bacmman.configuration.parameters.Parameter> params, String name) {
        for (bacmman.configuration.parameters.Parameter p : params) {
            if (p.getName().equals(name) && p instanceof bacmman.configuration.parameters.BooleanParameter) return ((bacmman.configuration.parameters.BooleanParameter) p).getSelected();
            if (p.getName().equals(name) && p instanceof bacmman.configuration.parameters.ConditionalParameterAbstract && ((bacmman.configuration.parameters.ConditionalParameterAbstract<?, ?>) p).getActionableParameter() instanceof bacmman.configuration.parameters.BooleanParameter) return ((bacmman.configuration.parameters.BooleanParameter) ((bacmman.configuration.parameters.ConditionalParameterAbstract<?, ?>) p).getActionableParameter()).getSelected();
            if (p instanceof bacmman.configuration.parameters.ContainerParameter && find(((bacmman.configuration.parameters.ContainerParameter<?, ?>) p).getChildren(), name)) return true;
        }
        return false;
    }

    /** track-length distribution estimated from the curated tracks (-Dilp.lengthFromCurated=true) */
    static TrackLengthDistribution curatedLength;

    static Linker linker(String method) {
        if (method.equals("LAP")) return new LAPLinker().setDistances(0.2, 2, 1, 3.75, 0);
        ILPCosts costs = new ILPCosts();
        costs.selectObjects = Boolean.parseBoolean(System.getProperty("ilp.select", "true"));
        double lengthMean = Double.parseDouble(System.getProperty("ilp.lengthMean", "0"));
        if (curatedLength != null) costs.trackLength = curatedLength;
        else if (lengthMean > 0) costs.trackLength = TrackLengthDistribution.gaussian(lengthMean, Double.parseDouble(System.getProperty("ilp.lengthSD", String.valueOf(lengthMean / 3))), (int) (lengthMean * 5));
        costs.minTrackLength = Integer.getInteger("ilp.minLength", 0);
        costs.maxTrackLength = Integer.getInteger("ilp.maxLength", 0);
        ILPLinker l = new ILPLinker(costs).setMethod(ILPLinker.METHOD.valueOf(method));
        l.setNumThreads(Integer.getInteger("ilp.threads", 1));
        return l;
    }
}
