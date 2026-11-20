package bacmman.processing.linking.ilp;

import bacmman.configuration.experiment.Experiment;
import bacmman.core.Core;
import bacmman.data_structure.*;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.data_structure.dao.ObjectDAO;
import bacmman.plugins.ProcessingPipelineWithTracking;
import bacmman.plugins.plugins.linkers.LAPLinkerPlugin;
import bacmman.plugins.plugins.trackers.NestedSpotTracker;
import bacmman.plugins.plugins.trackers.nested_spot_tracker.NestedSpot;
import bacmman.processing.linking.LinkingProblem;
import bacmman.processing.linking.TrackLengthDistribution;
import bacmman.processing.optimization.CompassSearch;
import bacmman.processing.optimization.TunableParameter;
import bacmman.utils.UnaryPair;
import org.junit.Assume;
import org.junit.Test;

import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Learns the linking costs on curated spots (NestedSpotTracker distance) and evaluates them on held-out parent tracks. Read-only. Run with:
 * -Dilp.datasets=DIR1,DIR2 -Dilp.selection=NAME (or empty for all spots) [-Dilp.objectClass=Spots] [-Dilp.threads=8] [-Dilp.maxEvaluations=60] [-Dilp.methods=COMPACT,COLUMN_GENERATION]
 */
public class SpotLearningBenchmark {
    static final List<MasterDAO> openDBs = new ArrayList<>();

    /**
     * Adds the parent tracks of a dataset to the training set (all spots of the parent tracks are candidates; spots in the selected bacteria are evaluated)
     * @param curatedLengths filled with the lengths of the curated tracks (in frames, between events)
     */
    static void load(String datasetDir, String objectClass, String selName, LinkingTrainingSet<NestedSpot> set, List<Integer> curatedLengths) throws Exception {
        MasterDAO db = MasterDAOFactory.getDAO(Paths.get(datasetDir));
        db.setConfigurationReadOnly(true);
        openDBs.add(db);
        Experiment xp = db.getExperiment();
        int oc = xp.getStructureIdx(objectClass);
        int parentOC = xp.experimentStructure.getParentObjectClassIdx(oc);
        NestedSpotTracker tracker = (NestedSpotTracker) ((ProcessingPipelineWithTracking<?, ?>) xp.getStructure(oc).getProcessingScheme()).getTracker();
        // in-memory overrides of the tracker parameters (never saved: the configuration is read-only)
        for (bacmman.configuration.parameters.Parameter p : tracker.getParameters()) {
            String override = null;
            if (p.getName().equals("Maximum Frame Gap")) override = System.getProperty("ilp.maxGapOverride");
            else if (p.getName().equals("Maximum Linking Distance (FTF)")) override = System.getProperty("ilp.maxDistOverride");
            else if (p.getName().equals("Maximum Linking Distance")) override = System.getProperty("ilp.maxDistGCOverride");
            if (override != null && p instanceof bacmman.configuration.parameters.NumberParameter) {
                ((bacmman.configuration.parameters.NumberParameter<?>) p).setValue(Double.parseDouble(override));
            }
            if (p instanceof bacmman.configuration.parameters.NumberParameter && (p.getName().startsWith("Maximum") || p.getName().equals("Gap Distance Penalty"))) System.out.println("LEARN tracker parameter " + p.getName() + " = " + ((bacmman.configuration.parameters.NumberParameter<?>) p).getDoubleValue());
        }
        Selection sel = selName == null || selName.isEmpty() ? null : db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals(selName)).findAny().orElseThrow(() -> new IllegalArgumentException("Selection not found: " + selName));
        List<String> positions = sel == null ? Arrays.asList(xp.getPositionsAsString()) : new ArrayList<>(sel.getAllPositions());
        int nPT = 0, nSpots = 0, missing = 0, gtLinks = 0;
        Diagnostic diag = new Diagnostic();
        for (String position : positions) {
            ObjectDAO dao = db.getDao(position);
            List<SegmentedObject> roots = dao.getRoots();
            Set<SegmentedObject> selected = sel == null ? null : new HashSet<>(sel.getElements(position));
            Map<SegmentedObject, List<SegmentedObject>> parentTracks = (parentOC < 0 ? roots.stream() : SegmentedObjectUtils.getAllChildrenAsStream(roots.stream(), parentOC)).collect(Collectors.groupingBy(SegmentedObject::getTrackHead));
            List<SegmentedObject> heads = new ArrayList<>(parentTracks.keySet());
            Collections.sort(heads);
            for (SegmentedObject head : heads) {
                List<SegmentedObject> pt = parentTracks.get(head);
                pt.sort(Comparator.comparingInt(SegmentedObject::getFrame));
                List<SegmentedObject> spots = SegmentedObjectUtils.getAllChildrenAsStream(pt.stream(), oc).collect(Collectors.toList());
                if (spots.isEmpty()) continue;
                LinkingProblem<NestedSpot> problem = tracker.getLinkingProblem(oc, pt, false, false, false);
                Map<SegmentedObject, NestedSpot> toSpot = new HashMap<>();
                for (SegmentedObject o : spots) {
                    NestedSpot s = problem.getMapper().getGraphObject(o.getRegion());
                    if (s != null) toSpot.put(o, s);
                }
                Set<NestedSpot> scope = toSpot.values().stream().filter(s -> selected == null || selected.contains(s.parent())).collect(Collectors.toSet());
                if (scope.isEmpty()) continue;
                Set<UnaryPair<NestedSpot>> links = new HashSet<>();
                for (Map.Entry<SegmentedObject, NestedSpot> en : toSpot.entrySet()) {
                    SegmentedObjectEditor.getPrevious(en.getKey()).forEach(p -> {
                        NestedSpot ps = toSpot.get(p);
                        if (ps != null) links.add(new UnaryPair<>(ps, en.getValue()));
                    });
                }
                LinkingTrainingSet.Instance<NestedSpot> inst = new LinkingTrainingSet.Instance<>(problem, scope, scope, links);
                set.add(inst);
                diagnose(inst, diag);
                missing += inst.missingCandidates();
                ++nPT;
                nSpots += scope.size();
                gtLinks += (int) links.stream().filter(l -> scope.contains(l.key) && scope.contains(l.value)).count();
                // curated track lengths (between events), within the scope
                Map<NestedSpot, List<NestedSpot>> next = new HashMap<>(), prev = new HashMap<>();
                for (UnaryPair<NestedSpot> l : links) {
                    next.computeIfAbsent(l.key, k -> new ArrayList<>()).add(l.value);
                    prev.computeIfAbsent(l.value, k -> new ArrayList<>()).add(l.key);
                }
                for (NestedSpot s : scope) {
                    List<NestedSpot> p = prev.getOrDefault(s, Collections.emptyList());
                    if (p.size() == 1 && next.getOrDefault(p.get(0), Collections.emptyList()).size() == 1) continue; // not a track start
                    NestedSpot cur = s;
                    while (true) {
                        List<NestedSpot> n = next.getOrDefault(cur, Collections.emptyList());
                        if (n.size() != 1 || prev.getOrDefault(n.get(0), Collections.emptyList()).size() != 1) break;
                        cur = n.get(0);
                    }
                    curatedLengths.add(cur.getFrame() - s.getFrame() + 1);
                }
            }
        }
        System.out.println(String.format("LEARN loaded %s: parent tracks=%d evaluated spots=%d curated links=%d (not candidates: %d)", db.getDBName(), nPT, nSpots, gtLinks, missing));
        diag.print(db.getDBName());
    }

    /**
     * Why curated links are not candidates, and distances of curated links by frame difference
     */
    static class Diagnostic {
        final Map<Integer, List<Double>> distByGap = new TreeMap<>();
        int beyondGap, noDistance, beyondDistance, candidates;
        final List<Double> missingRatio = new ArrayList<>();
        void print(String name) {
            System.out.println(String.format("LEARN diagnostic %s: curated links that are candidates=%d; not candidates: frame difference > max gap + 1: %d, no distance (lineage / spine): %d, beyond max distance: %d (distance / max distance: median=%.2f q90=%.2f)", name, candidates, beyondGap, noDistance, beyondDistance, q(missingRatio, 0.5), q(missingRatio, 0.9)));
            for (Map.Entry<Integer, List<Double>> e : distByGap.entrySet()) System.out.println(String.format("LEARN diagnostic %s: frame difference %d: %d curated links, distance median=%.3f q90=%.3f q99=%.3f max=%.3f", name, e.getKey(), e.getValue().size(), q(e.getValue(), 0.5), q(e.getValue(), 0.9), q(e.getValue(), 0.99), q(e.getValue(), 1)));
        }
        static double q(List<Double> l, double q) {
            if (l.isEmpty()) return Double.NaN;
            List<Double> s = new ArrayList<>(l);
            Collections.sort(s);
            return s.get(Math.min(s.size() - 1, (int) Math.floor(q * (s.size() - 1))));
        }
    }

    static void diagnose(LinkingTrainingSet.Instance<NestedSpot> inst, Diagnostic d) {
        LinkingProblem<NestedSpot> p = inst.problem;
        for (UnaryPair<NestedSpot> l : inst.gtLinks) {
            if (!inst.scope.contains(l.key) || !inst.scope.contains(l.value)) continue;
            int fd = l.value.getFrame() - l.key.getFrame();
            double d2 = p.squareDistance(l.key, l.value);
            if (Double.isFinite(d2)) d.distByGap.computeIfAbsent(fd, k -> new ArrayList<>()).add(Math.sqrt(d2));
            if (Double.isFinite(p.linkSquareDistance(l.key, l.value))) {
                ++d.candidates;
                continue;
            }
            if (fd > p.getMaxGap() + 1) ++d.beyondGap;
            else if (!Double.isFinite(d2)) ++d.noDistance;
            else {
                ++d.beyondDistance;
                d.missingRatio.add(Math.sqrt(d2) / (fd == 1 ? p.getMaxDistance() : p.getMaxDistanceGap()));
            }
        }
    }

    @Test
    public void run() throws Exception {
        String datasets = System.getProperty("ilp.datasets");
        Assume.assumeTrue(datasets != null);
        Core.getCore();
        int threads = Integer.getInteger("ilp.threads", 8);
        int maxEval = Integer.getInteger("ilp.maxEvaluations", 60);
        List<String> methods = Arrays.asList(System.getProperty("ilp.methods", "COMPACT,COLUMN_GENERATION").split(","));
        try {
            LinkingTrainingSet<NestedSpot> all = new LinkingTrainingSet<>();
            List<Integer> lengths = new ArrayList<>();
            for (String d : datasets.split(",")) load(d, System.getProperty("ilp.objectClass", "Spots"), System.getProperty("ilp.selection", ""), all, lengths);
            LinkingTrainingSet<NestedSpot> train = all.subset(2, 0), test = all.subset(2, 1);
            System.out.println(String.format("LEARN instances: train=%d test=%d", train.instances.size(), test.instances.size()));
            int maxL = lengths.stream().mapToInt(Integer::intValue).max().orElse(1);
            double[] counts = new double[maxL + 1];
            for (int l : lengths) counts[l] += 1;
            TrackLengthDistribution lengthDist = TrackLengthDistribution.fromHistogram(counts, 1);
            if (Boolean.getBoolean("ilp.diagnoseOnly")) return;
            System.out.println("LEARN test LAP: " + test.evaluate(new LAPLinkerPlugin()));
            for (String m : methods) {
                boolean cg = m.equals("COLUMN_GENERATION");
                ILPCosts costs = new ILPCosts();
                costs.selectObjects = false;
                if (cg) costs.trackLength = lengthDist;
                System.out.println("LEARN test " + m + " default costs: " + test.evaluate(costs, cg, threads));
                List<TunableParameter> params = ILPCostLearner.defaultParameters(costs, false, false);
                long t0 = System.currentTimeMillis();
                List<CompassSearch.Evaluation> hist = ILPCostLearner.learn(train, costs, params, cg, threads, maxEval, s -> System.out.println("LEARN " + m + " " + s));
                System.out.println(String.format("LEARN %s learned in %ds (%d evaluations): %s, train AOGM=%.1f", m, (System.currentTimeMillis() - t0) / 1000, hist.size() - 1, params, hist.get(hist.size() - 1).score));
                System.out.println("LEARN test " + m + " learned costs: " + test.evaluate(costs, cg, threads));
            }
        } finally {
            for (MasterDAO db : openDBs) {
                db.unlockConfiguration();
                db.clearCache(false, false, true);
            }
        }
    }
}
