package bacmman.processing.linking.ilp;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.parameters.*;
import bacmman.core.Core;
import bacmman.data_structure.MasterDAOFactory;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.plugins.Linker;
import bacmman.plugins.ProcessingPipeline;
import bacmman.plugins.plugins.linkers.ILPLinker;
import bacmman.plugins.plugins.optimization.AOGMObjective;
import bacmman.plugins.plugins.trackers.NestedSpotTracker;
import bacmman.plugins.plugins.trackers.nested_spot_tracker.NestedSpot;
import bacmman.processing.linking.LinkingProblem;
import bacmman.processing.optimization.*;
import bacmman.processing.tracking_evaluation.ObjectMatcher;
import bacmman.utils.UnaryPair;
import org.junit.Assume;
import org.junit.Test;

import java.nio.file.Paths;
import java.util.*;

import static bacmman.processing.linking.ilp.ProcessingOptimizationBenchmark.*;

/**
 * Structured learning of the ILP costs (see {@link StructuredCostLearner}) on curated spot datasets, compared by STM errors on the test half.
 * Setting of the PKZ benchmark variant: spot probability model and link probability model (DISTANCE_PROBABILITY) fitted on the training half, log-odds link cost, generous fixed distances (1.0 / 1.8 µm, gap distance penalty 0, maximal gap 3); no track-length term.
 * The weights (object log-odds weight and bias, link log-odds weight and bias, gap cost, distance weight, start and end costs) are learned on the training half in one run instead of the compass search.
 * Run with -Dilp.datasets=DIR1,DIR2 -Dilp.segmentation.DBNAME=... [-Dilp.slIterations=30 -Dilp.slLambda=1e-3 -Dilp.slStep=1]
 */
public class StructuredLearningBenchmark {
    @Test
    public void run() throws Exception {
        String datasets = System.getProperty("ilp.datasets");
        Assume.assumeTrue(datasets != null);
        Core.getCore();
        int iterations = Integer.getInteger("ilp.slIterations", 30);
        double lambda = Double.parseDouble(System.getProperty("ilp.slLambda", "1e-3")), step = Double.parseDouble(System.getProperty("ilp.slStep", "1"));
        int threads = Integer.getInteger("ilp.slThreads", Runtime.getRuntime().availableProcessors());
        Map<String, Double> total = new LinkedHashMap<>(), totalInit = new LinkedHashMap<>();
        for (String dir : datasets.split(",")) {
            MasterDAO<?, ?> db = MasterDAOFactory.getDAO(Paths.get(dir));
            db.setConfigurationReadOnly(true);
            try {
                Experiment xp = db.getExperiment();
                String name = db.getDBName();
                int oc = xp.getStructureIdx("Spots");
                CuratedTracks curated = CuratedTracks.fromSelection(db, oc, db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals("curated_bacteria")).findAny().orElseThrow(IllegalArgumentException::new));
                curated.excludeFrames(f -> f == 0);
                List<List<CuratedTracks.Track>> split = curated.split();
                List<CuratedTracks.Track> train = split.get(0), test = split.get(1);
                PluginParameter<ProcessingPipeline> pp = xp.getStructure(oc).getProcessingPipelineParameter().duplicate();
                String fixedSeg = System.getProperty("ilp.segmentation." + name);
                if (fixedSeg != null) for (String kv : fixedSeg.split(";")) {
                    String[] e = kv.split("=");
                    Parameter p = findByName(pp, e[0].trim());
                    if (p instanceof AbstractChoiceParameter) ((AbstractChoiceParameter<?, ?>) p).setSelectedItem(e[1].trim());
                    else ((NumberParameter<?>) p).setValue(Double.parseDouble(e[1].trim()));
                }
                ((PostFilterSequence) findByName(pp, "Post-Filters")).removeAll();
                PluginParameter<Linker> linkerParam = (PluginParameter<Linker>) findByName(pp, "Linking Algorithm");
                linkerParam.setPlugin(new ILPLinker());
                set(pp, "Maximum Linking Distance (FTF)", 1.0);
                set(pp, "Maximum Linking Distance", 1.8);
                set(pp, "Maximum Frame Gap", 3);
                set(pp, "Gap Distance Penalty", 0);
                set(pp, "Min. Spot Quality", -8); // all spots given to the linker: the learned object bias selects them
                set(pp, "Quality Threshold", 0);
                ProcessingOptimizer opt = new ProcessingOptimizer(pp, oc, train);
                ObjectMatcher matcher = ((AOGMObjective) opt.getTrackingObjective()).getMatcher();
                long t0 = System.currentTimeMillis();
                fitProbabilityModel(name, pp, oc, opt, train, test, matcher);
                fitLinkModel(name, pp, oc, opt, train, test, matcher, "DISTANCE_PROBABILITY");
                long t1 = System.currentTimeMillis();
                // training problems
                LinkingTrainingSet<NestedSpot> training = new LinkingTrainingSet<>();
                NestedSpotTracker tracker = (NestedSpotTracker) ((bacmman.plugins.ProcessingPipelineWithTracking<?, ?>) pp.instantiatePlugin()).getTracker();
                int nGt = 0, nGtLinks = 0;
                for (CuratedTracks.Track t : train) {
                    synchronized (t) {
                        CuratedSample s = opt.candidateSamples(Collections.singletonList(t)).get(0);
                        Map<SegmentedObject, SegmentedObject> toGt = new HashMap<>();
                        s.groundTruth.forEach((fr, gt) -> {
                            List<SegmentedObject> r = s.result.get(fr);
                            if (r != null && !r.isEmpty()) for (ObjectMatcher.Match<SegmentedObject, SegmentedObject> m : matcher.match(gt, r, SegmentedObject::getRegion, SegmentedObject::getRegion)) toGt.put(m.result, m.groundTruth);
                        });
                        Set<SegmentedObject> gtAll = new HashSet<>();
                        s.groundTruth.values().forEach(gtAll::addAll);
                        Set<SegmentedObject> detected = new HashSet<>(toGt.values());
                        LinkingProblem<NestedSpot> problem = tracker.getLinkingProblem(oc, t.parentTrack, true, false, false);
                        Map<SegmentedObject, NestedSpot> spots = new HashMap<>();
                        for (List<SegmentedObject> l : s.result.values()) for (SegmentedObject o : l) {
                            NestedSpot sp = problem.getMapper().getGraphObject(o.getRegion());
                            if (sp != null) spots.put(o, sp);
                        }
                        if (spots.isEmpty()) continue;
                        Set<NestedSpot> scope = new HashSet<>(spots.values()), gtObjects = new HashSet<>();
                        spots.forEach((o, sp) -> {
                            if (toGt.containsKey(o)) gtObjects.add(sp);
                        });
                        Set<UnaryPair<NestedSpot>> gtLinks = new HashSet<>();
                        for (SegmentedObject a : spots.keySet()) for (SegmentedObject b : spots.keySet()) {
                            if (b.getFrame() <= a.getFrame() || b.getFrame() - a.getFrame() > 4) continue;
                            if (curatedPath(toGt.get(a), toGt.get(b), gtAll, detected)) gtLinks.add(new UnaryPair<>(spots.get(a), spots.get(b)));
                        }
                        training.add(new LinkingTrainingSet.Instance<>(problem, scope, gtObjects, gtLinks));
                        nGt += gtObjects.size();
                        nGtLinks += gtLinks.size();
                    }
                }
                long t2 = System.currentTimeMillis();
                log(name, String.format("structured learning: %d training problems, %d curated candidates, %d curated links; models fitted in %ds, problems built in %ds", training.instances.size(), nGt, nGtLinks, (t1 - t0) / 1000, (t2 - t1) / 1000));
                ILPCosts costs = ((ILPLinker) linkerParam.instantiatePlugin()).getCosts();
                costs.trackLength = null;
                costs.trackLengthWeight = 0;
                StructuredCostLearner.setWeights(costs, new double[]{1, 0, 0.3, 0, 0, 0, 0.17, 0.17}); // initial weights: close to the PKZ variant
                // initial weights on the test half
                setLinkerCosts(linkerParam, costs);
                ObjectiveScore init = evaluateWithMetrics(pp, oc, test);
                log(name, "test, initial weights: " + init);
                addAll(totalInit, init);
                StructuredCostLearner.Result res = StructuredCostLearner.learn(training, costs, iterations, lambda, step, threads, m -> log(name, "structured learning " + m));
                long t3 = System.currentTimeMillis();
                log(name, String.format("structured learning done in %ds: %s, training errors %.0f", (t3 - t2) / 1000, StructuredCostLearner.describe(res.weights), res.trainingErrors));
                setLinkerCosts(linkerParam, costs);
                ObjectiveScore fin = evaluateWithMetrics(pp, oc, test);
                log(name, "test, learned weights: " + fin);
                addAll(total, fin);
            } finally {
                db.unlockConfiguration();
                db.clearCache(false, false, true);
            }
        }
        log("ALL", "test, initial weights: STM_errors=" + totalInit.get("STM_errors") + " AOGM=" + totalInit.get("AOGM"));
        log("ALL", "test, learned weights: STM_errors=" + total.get("STM_errors") + " AOGM=" + total.get("AOGM") + " STM_FalsePositive=" + total.get("STM_FalsePositive") + " STM_FalseNegative=" + total.get("STM_FalseNegative"));
    }

    static void setLinkerCosts(PluginParameter<Linker> linkerParam, ILPCosts costs) {
        ILPLinker l = (ILPLinker) linkerParam.instantiatePlugin();
        l.setCosts(costs);
        linkerParam.setPlugin(l);
    }

    static void addAll(Map<String, Double> tot, ObjectiveScore s) {
        s.metrics.forEach((k, v) -> tot.merge(k, v, Double::sum));
    }
}
