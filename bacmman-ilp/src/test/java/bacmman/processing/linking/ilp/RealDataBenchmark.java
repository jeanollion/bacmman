package bacmman.processing.linking.ilp;

import bacmman.configuration.experiment.Experiment;
import bacmman.core.Core;
import bacmman.data_structure.Region;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.SegmentedObjectEditor;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.data_structure.dao.ObjectDAO;
import bacmman.data_structure.MasterDAOFactory;
import bacmman.plugins.Linker;
import bacmman.plugins.plugins.linkers.ILPLinker;
import bacmman.plugins.plugins.linkers.LAPLinker;
import bacmman.processing.linking.LinkingProblem;
import bacmman.processing.linking.TrackLengthDistribution;
import bacmman.processing.matching.GraphObjectMapper;
import bacmman.processing.tracking_evaluation.ObjectMatcher;
import bacmman.processing.tracking_evaluation.TrackGraphComparison;
import bacmman.processing.tracking_evaluation.TrackGraphView;
import bacmman.utils.geom.Point;
import org.junit.Assume;
import org.junit.Test;

import java.nio.file.Paths;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Linking of real segmented objects of a bacmman dataset (read-only), compared with the links stored in the dataset. Run with:
 * -Dilp.dataset=DIR -Dilp.objectClass=NAME [-Dilp.position=IDX|NAME (default: last)] [-Dilp.frames=FROM-TO] [-Dilp.maxDist=PIXELS (default: estimated from stored links)] [-Dilp.maxGap=0] [-Dilp.splitDist=PIXELS (default: estimated from stored divisions)] [-Dilp.split=true] [-Dilp.method=COMPACT|COLUMN_GENERATION|LAP] [-Dilp.threads=1] [-Dilp.timelimit=0] [-Dilp.lengthMean=0 -Dilp.lengthSD=0]
 * <p>Tiling: [-Dilp.tiling=AUTOMATIC|MANUAL] [-Dilp.tilingTarget=LINKS] [-Dilp.tileSize=PIXELS -Dilp.tileFrames=FRAMES] [-Dilp.marginFactor=2] [-Dilp.selfCheck=false] [-Dilp.untiled=true (also solve without tiles and compare decisions)]</p>
 */
public class RealDataBenchmark {
    static double[] center(SegmentedObject o) {
        Point c = o.getRegion().getCenterOrGeomCenter();
        return c.numDimensions() > 2 && !o.getRegion().is2D() ? new double[]{c.get(0), c.get(1), c.get(2) * o.getRegion().getScaleZ() / o.getRegion().getScaleXY()} : new double[]{c.get(0), c.get(1)};
    }

    static double dist2(double[] a, double[] b) {
        double s = 0;
        for (int i = 0; i < Math.min(a.length, b.length); ++i) s += (a[i] - b[i]) * (a[i] - b[i]);
        return s;
    }

    static double quantile(double[] sorted, double q) {
        if (sorted.length == 0) return Double.NaN;
        return sorted[Math.min(sorted.length - 1, (int) Math.floor(q * (sorted.length - 1)))];
    }

    static long usedMemoryMB() {
        Runtime r = Runtime.getRuntime();
        return (r.totalMemory() - r.freeMemory()) / (1024 * 1024);
    }

    static ILPCosts costs() {
        ILPCosts costs = new ILPCosts();
        double lengthMean = Double.parseDouble(System.getProperty("ilp.lengthMean", "0"));
        if (lengthMean > 0) costs.trackLength = TrackLengthDistribution.gaussian(lengthMean, Double.parseDouble(System.getProperty("ilp.lengthSD", String.valueOf(lengthMean / 4))), (int) (lengthMean * 4));
        return costs;
    }

    /**
     * Tiled versus untiled solution of the same candidate graph: time, memory, cost, constraint violations, agreement of decisions (objects and links selected in one of the solutions), near seams (less than one margin) and elsewhere
     */
    static <S extends bacmman.data_structure.GraphObject<S>> void compareTiling(LinkingProblem<S> problem, String method, int nObjects) {
        int threads = Integer.getInteger("ilp.threads", 1);
        Tiling tiling = new Tiling();
        tiling.mode = Tiling.MODE.valueOf(System.getProperty("ilp.tiling"));
        tiling.targetLinks = Long.parseLong(System.getProperty("ilp.tilingTarget", "0"));
        tiling.tileSize = Double.parseDouble(System.getProperty("ilp.tileSize", "0"));
        tiling.tileFrames = Integer.parseInt(System.getProperty("ilp.tileFrames", "0"));
        tiling.marginFactor = Double.parseDouble(System.getProperty("ilp.marginFactor", "2"));
        tiling.selfCheck = Boolean.parseBoolean(System.getProperty("ilp.selfCheck", "false"));
        tiling.verbose = Boolean.parseBoolean(System.getProperty("ilp.tilingVerbose", "false"));
        boolean untiled = Boolean.parseBoolean(System.getProperty("ilp.untiled", "true"));
        long t0 = System.currentTimeMillis();
        bacmman.processing.linking.CandidateGraph<S> g = new bacmman.processing.linking.CandidateGraph<>(problem, threads > 1);
        long t1 = System.currentTimeMillis();
        System.out.println(String.format("TILING candidate graph: %d objects, %d links (%.2f per object) in %dms, memory %dMB", g.nodes.size(), g.edges.size(), g.edges.size() / (double) g.nodes.size(), t1 - t0, usedMemoryMB()));
        java.util.function.Supplier<AbstractLinkingSolver<S>> factory = () -> {
            ILPCosts costs = costs();
            AbstractLinkingSolver<S> s = method.equals("COLUMN_GENERATION") ? new ColumnGenerationSolver<>(g, costs) : new ILPSolver<>(g, costs);
            s.setNumThreads(threads).setTimeLimit(Double.parseDouble(System.getProperty("ilp.timelimit", "0")));
            return s;
        };
        AbstractLinkingSolver<S> tiled = factory.get().setTiling(tiling);
        System.gc();
        long ta = System.currentTimeMillis();
        tiled.solve();
        long tb = System.currentTimeMillis();
        SolutionEvaluator<S> ev = new SolutionEvaluator<>(tiled);
        SolutionEvaluator.Result rt = ev.evaluate(null);
        System.out.println(String.format("TILING tiled (%s, %s): %dms, memory %dMB, tiles: %s; %s", method, tiling, tb - ta, usedMemoryMB(), tiled.tiledComponents.stream().map(ts -> Arrays.toString(ts.getGrid())).collect(Collectors.joining(" ")), rt));
        if (!untiled) return;
        AbstractLinkingSolver<S> whole = factory.get();
        System.gc();
        long tc = System.currentTimeMillis();
        whole.solve();
        long td = System.currentTimeMillis();
        SolutionEvaluator.Result rw = ev.evaluate(null, whole::isNodeSelected, whole::isEdgeSelected);
        System.out.println(String.format("TILING untiled (%s): %dms, memory %dMB; %s", method, td - tc, usedMemoryMB(), rw));
        long decisions = 0, agree = 0, near = 0, agreeNear = 0, nodeDiff = 0, edgeDiff = 0;
        for (int v = 0; v < g.nodes.size(); ++v) {
            double sd = Double.POSITIVE_INFINITY;
            for (TiledSolver<S> ts : tiled.tiledComponents) sd = Math.min(sd, ts.seamDistance(v));
            int d = 1, a = whole.isNodeSelected(v) == tiled.isNodeSelected(v) ? 1 : 0;
            if (a == 0) ++nodeDiff;
            for (int e : g.outgoing(v)) {
                if (!whole.isEdgeSelected(e) && !tiled.isEdgeSelected(e)) continue;
                ++d;
                if (whole.isEdgeSelected(e) == tiled.isEdgeSelected(e)) ++a;
                else ++edgeDiff;
            }
            decisions += d;
            agree += a;
            if (sd < 1) {
                near += d;
                agreeNear += a;
            }
        }
        System.out.println(String.format(Locale.ROOT, "TILING comparison: cost diff %.3f (%.4f%%), differing objects %d, differing links %d; agreement %.6f (%d / %d); near seams (< 1 margin): %.6f (%d decisions); elsewhere: %.6f; speed-up %.2f", rt.cost - rw.cost, 100 * (rt.cost - rw.cost) / Math.abs(rw.cost), nodeDiff, edgeDiff, agree / (double) decisions, agree, decisions, near == 0 ? 1 : agreeNear / (double) near, near, (agree - agreeNear) / (double) (decisions - near), (td - tc) / (double) (tb - ta)));
    }

    @Test
    public void run() throws Exception {
        String datasetDir = System.getProperty("ilp.dataset");
        Assume.assumeTrue(datasetDir != null);
        Core.getCore();
        MasterDAO db = MasterDAOFactory.getDAO(Paths.get(datasetDir));
        db.setConfigurationReadOnly(true);
        try {
            Experiment xp = db.getExperiment();
            String[] positions = xp.getPositionsAsString();
            String posP = System.getProperty("ilp.position", String.valueOf(positions.length - 1));
            String position = posP.matches("\\d+") ? positions[Integer.parseInt(posP)] : posP;
            int oc = xp.getStructureIdx(System.getProperty("ilp.objectClass"));
            ObjectDAO dao = db.getDao(position);
            List<SegmentedObject> roots = dao.getRoots();
            String frames = System.getProperty("ilp.frames");
            int fMin = roots.get(0).getFrame(), fMax = roots.get(roots.size() - 1).getFrame();
            if (frames != null) {
                String[] fr = frames.split("-");
                fMin = Integer.parseInt(fr[0]);
                fMax = Integer.parseInt(fr[1]);
            }
            final int fMinF = fMin, fMaxF = fMax;
            List<SegmentedObject> parents = roots.stream().filter(r -> r.getFrame() >= fMinF && r.getFrame() <= fMaxF).collect(Collectors.toList());
            long t0 = System.currentTimeMillis();
            Map<Integer, List<SegmentedObject>> byFrame = new TreeMap<>();
            for (SegmentedObject p : parents) byFrame.put(p.getFrame(), p.getChildren(oc).collect(Collectors.toList()));
            List<SegmentedObject> objects = byFrame.values().stream().flatMap(Collection::stream).collect(Collectors.toList());
            Map<SegmentedObject, double[]> centers = new HashMap<>(objects.size() * 2);
            for (SegmentedObject o : objects) centers.put(o, center(o));
            Set<SegmentedObject> all = new HashSet<>(objects);
            long t1 = System.currentTimeMillis();
            System.out.println(String.format("REAL dataset=%s position=%s class=%s frames=[%d;%d] objects=%d (%.0f per frame) loaded in %dms, memory %dMB", db.getDBName(), position, xp.getStructure(oc).getName(), fMin, fMax, objects.size(), objects.size() / (double) byFrame.size(), t1 - t0, usedMemoryMB()));
            // stored links
            List<Double> dist = new ArrayList<>();
            int linked = 0, divisions = 0, merges = 0, gapLinks = 0;
            for (SegmentedObject o : objects) {
                List<SegmentedObject> prev = SegmentedObjectEditor.getPrevious(o).filter(all::contains).collect(Collectors.toList());
                if (!prev.isEmpty()) ++linked;
                if (prev.size() > 1) ++merges;
                for (SegmentedObject p : prev) {
                    dist.add(Math.sqrt(dist2(centers.get(p), centers.get(o))));
                    if (o.getFrame() - p.getFrame() > 1) ++gapLinks;
                }
                if (SegmentedObjectEditor.getNext(o).filter(all::contains).count() > 1) ++divisions;
            }
            double[] d = dist.stream().mapToDouble(Double::doubleValue).sorted().toArray();
            double[] dDiv = objects.stream().filter(o -> SegmentedObjectEditor.getNext(o).filter(all::contains).count() > 1)
                    .flatMap(o -> SegmentedObjectEditor.getNext(o).filter(all::contains).map(n -> Math.sqrt(dist2(centers.get(o), centers.get(n))))).mapToDouble(Double::doubleValue).sorted().toArray();
            System.out.println(String.format("REAL stored division links: %d, mother-daughter distance (pixels) median=%.2f q90=%.2f max=%.2f", dDiv.length, quantile(dDiv, 0.5), quantile(dDiv, 0.9), quantile(dDiv, 1)));
            System.out.println(String.format("REAL stored links: %d (objects with previous: %.1f%%), across gaps: %d, divisions: %d, merges: %d. Distance (pixels) median=%.2f q90=%.2f q99=%.2f q99.9=%.2f max=%.2f", d.length, 100. * linked / objects.size(), gapLinks, divisions, merges, quantile(d, 0.5), quantile(d, 0.9), quantile(d, 0.99), quantile(d, 0.999), quantile(d, 1)));
            double maxDist = Double.parseDouble(System.getProperty("ilp.maxDist", String.valueOf(1.2 * quantile(d, 0.999))));
            int maxGap = Integer.getInteger("ilp.maxGap", 0);
            double splitDist = Double.parseDouble(System.getProperty("ilp.splitDist", String.valueOf(dDiv.length > 0 ? 1.2 * quantile(dDiv, 1) : maxDist)));
            // problem
            GraphObjectMapper.SegmentedObjectMapper mapper = new GraphObjectMapper.SegmentedObjectMapper();
            for (SegmentedObject o : objects) mapper.add(o.getRegion(), o);
            Function<SegmentedObject, double[]> pos = centers::get;
            double gapPenalty = Double.parseDouble(System.getProperty("ilp.gapPenalty", "0"));
            LinkingProblem<SegmentedObject> problem = new LinkingProblem<SegmentedObject>(mapper, (a, b) -> {
                        double dd = Math.sqrt(dist2(centers.get(a), centers.get(b))) + gapPenalty * (b.getFrame() - a.getFrame() - 1);
                        return dd * dd;
                    })
                    .setMaxDistance(maxDist)
                    .setGaps(maxGap, maxDist + gapPenalty * maxGap)
                    .setSplitAndMerge(Boolean.parseBoolean(System.getProperty("ilp.split", "true")), false)
                    .setSplitMergeDistance(splitDist)
                    .setCandidateSearch(pos, Math.max(splitDist, maxDist + gapPenalty * maxGap));
            String method = System.getProperty("ilp.method", "COMPACT");
            if (System.getProperty("ilp.tiling") != null) {
                compareTiling(problem, method, objects.size());
                return;
            }
            Linker linker;
            if (method.equals("LAP")) linker = new LAPLinker().setDistances(0.2, 2, 1, 3.75, 0);
            else {
                ILPCosts costs = new ILPCosts();
                double lengthMean = Double.parseDouble(System.getProperty("ilp.lengthMean", "0"));
                if (lengthMean > 0) costs.trackLength = TrackLengthDistribution.gaussian(lengthMean, Double.parseDouble(System.getProperty("ilp.lengthSD", String.valueOf(lengthMean / 4))), (int) (lengthMean * 4));
                ILPLinker ilp = new ILPLinker(costs).setMethod(ILPLinker.METHOD.valueOf(method));
                ilp.setNumThreads(Integer.getInteger("ilp.threads", 1));
                ilp.setTimeLimit(Double.parseDouble(System.getProperty("ilp.timelimit", "0")));
                linker = ilp;
            }
            System.gc();
            long t2 = System.currentTimeMillis();
            Linker.LinkingResult<SegmentedObject> res = linker.link(problem);
            long t3 = System.currentTimeMillis();
            List<SegmentedObject> selected = objects.stream().filter(res::isSelected).collect(Collectors.toList());
            System.out.println(String.format("REAL method=%s maxDist=%.2f splitDist=%.2f maxGap=%d: links=%d selected objects=%d/%d time=%dms memory=%dMB", method, maxDist, splitDist, maxGap, res.graph.edgeCount(), selected.size(), objects.size(), t3 - t2, usedMemoryMB()));
            // comparison with stored links (same objects: identity matching)
            ObjectMatcher identity = new ObjectMatcher(ObjectMatcher.MODE.CENTER_TO_CENTER) {
                @Override
                public <G, P> List<Match<G, P>> match(Collection<G> groundTruth, Collection<P> result, Function<G, Region> gRegion, Function<P, Region> pRegion) {
                    if (groundTruth == null || result == null) return Collections.emptyList();
                    Set<P> r = new HashSet<>(result);
                    List<Match<G, P>> m = new ArrayList<>();
                    for (G g : groundTruth) if (r.contains(g)) m.add(new Match<>(g, (P) g, Double.NaN, 0));
                    return m;
                }
            };
            TrackGraphComparison.Result<SegmentedObject, SegmentedObject> cmp = new TrackGraphComparison(identity).setDivisionTolerance(1).compare(TrackGraphView.ofSegmentedObjects(byFrame, true), TrackGraphView.ofObjectGraph(res.graph, selected));
            System.out.println("REAL vs stored links: " + cmp);
        } finally {
            db.unlockConfiguration();
            db.clearCache(false, false, true);
        }
    }
}
