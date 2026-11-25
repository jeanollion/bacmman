package bacmman.processing.linking;

import bacmman.data_structure.GraphObject;
import bacmman.utils.UnaryPair;
import bacmman.utils.Utils;

import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Candidate links of a {@link LinkingProblem}: all pairs of objects whose frame difference is at most maxGap + 1 and whose distance is within the maximal distances, plus pinned links. An object with exclusive pinned links on one side has no other link on that side (see {@link LinkingProblem#addPinnedLink(GraphObject, GraphObject, boolean)}).
 * Nodes and edges are indexed so that solvers can use arrays.
 * @param <S> graph object type
 */
public class CandidateGraph<S extends GraphObject<S>> {
    static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(CandidateGraph.class);
    public static class Edge {
        public final int source, target, frameDiff;
        public final double squareDistance;
        public final boolean pinned;
        /** the link can only be a split or merge link (distance beyond the maximal distance, within the split / merge distance) */
        public final boolean eventOnly;
        Edge(int source, int target, int frameDiff, double squareDistance, boolean pinned) {
            this(source, target, frameDiff, squareDistance, pinned, false);
        }
        Edge(int source, int target, int frameDiff, double squareDistance, boolean pinned, boolean eventOnly) {
            this.source = source;
            this.target = target;
            this.frameDiff = frameDiff;
            this.squareDistance = squareDistance;
            this.pinned = pinned;
            this.eventOnly = eventOnly;
        }
    }
    public final LinkingProblem<S> problem;
    public final List<S> nodes;
    final Map<S, Integer> index;
    public final List<Edge> edges;
    final int[][] in, out; // edge indices by node
    /** node indices of the cover groups of the problem (see {@link LinkingProblem#addCoverGroup}) */
    public final List<int[]> coverGroups = new ArrayList<>();
    /** cover groups of each node */
    final Map<Integer, List<int[]>> coverGroupsByNode = new HashMap<>();

    /**
     * @param parallel compute distances in parallel (the distance function of the problem must be thread-safe)
     */
    public CandidateGraph(LinkingProblem<S> problem, boolean parallel) {
        this(problem, parallel, false);
    }

    /**
     * @param withSecondary whether secondary objects of the problem are nodes of the graph (see {@link LinkingProblem#setSecondaryMinQuality})
     */
    public CandidateGraph(LinkingProblem<S> problem, boolean parallel, boolean withSecondary) {
        this.problem = problem;
        SortedMap<Integer, List<S>> byFrame = problem.getObjectsByFrame(withSecondary);
        nodes = byFrame.values().stream().flatMap(Collection::stream).collect(Collectors.toList());
        index = new HashMap<>(nodes.size());
        for (int i = 0; i < nodes.size(); ++i) index.put(nodes.get(i), i);
        int maxDiff = problem.getMaxGap() + 1;
        List<Integer> frames = new ArrayList<>(byFrame.keySet());
        Set<UnaryPair<S>> pinned = problem.getPinnedLinks();
        List<String> warnings = problem.checkConsistency(index.keySet());
        if (!warnings.isEmpty()) logger.warn("linking problem: {} warning(s) on pinned links / required objects, first: {}", warnings.size(), warnings.get(0));
        // objects with exclusive pinned links: no other next (earlier object) / previous (later object) link
        Set<S> exclusiveOut = new HashSet<>(), exclusiveIn = new HashSet<>();
        for (UnaryPair<S> p : problem.getExclusivePinnedLinks()) {
            exclusiveOut.add(p.key);
            exclusiveIn.add(p.value);
        }
        Map<Integer, SpatialGrid<S>> grids = new HashMap<>();
        if (problem.hasCandidateSearch()) {
            Utils.parallel(frames.stream(), parallel).map(f -> new AbstractMap.SimpleEntry<>(f, new SpatialGrid<>(byFrame.get(f), problem.getPositionFunction(), problem.getSearchRadius()))).collect(Collectors.toList()).forEach(e -> grids.put(e.getKey(), e.getValue()));
        }
        List<List<Edge>> edgesByFrame = Utils.parallel(frames.stream(), parallel).map(f -> {
            List<Edge> res = new ArrayList<>();
            for (S s : byFrame.get(f)) {
                int si = index.get(s);
                double[] ps = problem.hasCandidateSearch() ? problem.getPositionFunction().apply(s) : null;
                for (int d = 1; d <= maxDiff; ++d) {
                    List<S> targets = byFrame.get(f + d);
                    if (targets == null) continue;
                    final int fd = d;
                    java.util.function.Consumer<S> test = t -> {
                        boolean pin = pinned.contains(new UnaryPair<>(s, t));
                        if (!pin && (exclusiveOut.contains(s) || exclusiveIn.contains(t))) return; // excluded by exclusive pinned links
                        double d2 = problem.linkSquareDistance(s, t);
                        if (Double.isFinite(d2)) res.add(new Edge(si, index.get(t), fd, d2, pin));
                        else if (!pin && Double.isFinite(d2 = problem.eventOnlyLinkSquareDistance(s, t))) res.add(new Edge(si, index.get(t), fd, d2, false, true));
                        else if (pin) {
                            double dd2 = problem.squareDistance(s, t);
                            res.add(new Edge(si, index.get(t), fd, Double.isFinite(dd2) ? dd2 : Math.pow(problem.getMaxDistanceGap(), 2), true));
                        }
                    };
                    if (ps != null) grids.get(f + d).forEachWithin(ps, problem.getSearchRadius(), test);
                    else targets.forEach(test);
                }
            }
            return res;
        }).collect(Collectors.toList());
        edges = edgesByFrame.stream().flatMap(Collection::stream).collect(Collectors.toList());
        // pinned links whose frame difference exceeds the max gap
        for (UnaryPair<S> p : pinned) {
            Integer si = index.get(p.key), ti = index.get(p.value);
            if (si == null || ti == null) continue;
            int d = p.value.getFrame() - p.key.getFrame();
            if (d > maxDiff) {
                double d2 = problem.squareDistance(p.key, p.value);
                edges.add(new Edge(si, ti, d, Double.isFinite(d2) ? d2 : Math.pow(problem.getMaxDistanceGap(), 2), true));
            }
        }
        int[][][] adj = adjacency(nodes.size(), edges);
        in = adj[0];
        out = adj[1];
        initCoverGroups();
    }

    /**
     * Sub-graph (see {@link #subGraph})
     */
    private CandidateGraph(LinkingProblem<S> problem, List<S> nodes, List<Edge> edges) {
        this.problem = problem;
        this.nodes = nodes;
        this.edges = edges;
        index = new HashMap<>(nodes.size() * 2);
        for (int i = 0; i < nodes.size(); ++i) index.put(nodes.get(i), i);
        int[][][] adj = adjacency(nodes.size(), edges);
        in = adj[0];
        out = adj[1];
        initCoverGroups();
    }

    /**
     * Sub-graph with a subset of the nodes and edges of this graph, e.g. a tile of a decomposition. Node {@code i} of the sub-graph is node {@code nodeIdx[i]} of this graph, edge {@code j} is edge {@code edgeIdx[j]}
     * @param nodeIdx node indices in this graph
     * @param edgeIdx edge indices in this graph; both ends must be in {@param nodeIdx}
     * @param pinned pinned flag of each edge of the sub-graph (indexed as {@param edgeIdx}); null: same as in this graph
     */
    public CandidateGraph<S> subGraph(int[] nodeIdx, int[] edgeIdx, boolean[] pinned) {
        Map<Integer, Integer> local = new HashMap<>(nodeIdx.length * 2);
        List<S> subNodes = new ArrayList<>(nodeIdx.length);
        for (int i = 0; i < nodeIdx.length; ++i) {
            local.put(nodeIdx[i], i);
            subNodes.add(nodes.get(nodeIdx[i]));
        }
        List<Edge> subEdges = new ArrayList<>(edgeIdx.length);
        for (int j = 0; j < edgeIdx.length; ++j) {
            Edge e = edges.get(edgeIdx[j]);
            Integer s = local.get(e.source), t = local.get(e.target);
            if (s == null || t == null) throw new IllegalArgumentException("Edge " + edgeIdx[j] + " has an end outside of the sub-graph");
            subEdges.add(new Edge(s, t, e.frameDiff, e.squareDistance, pinned == null ? e.pinned : pinned[j], e.eventOnly));
        }
        return new CandidateGraph<>(problem, subNodes, subEdges);
    }

    /** cover groups of the problem restricted to the nodes of this graph (groups with less than 2 nodes are ignored) */
    private void initCoverGroups() {
        for (List<S> g : problem.getCoverGroups()) {
            int[] idx = g.stream().map(index::get).filter(Objects::nonNull).mapToInt(Integer::intValue).toArray();
            if (idx.length < 2) continue;
            coverGroups.add(idx);
            for (int i : idx) coverGroupsByNode.computeIfAbsent(i, k -> new ArrayList<>()).add(idx);
        }
    }

    /**
     * @return {incoming, outgoing} edge indices by node
     */
    private static int[][][] adjacency(int nNodes, List<Edge> edges) {
        int[] inCount = new int[nNodes], outCount = new int[nNodes];
        for (Edge e : edges) {
            ++outCount[e.source];
            ++inCount[e.target];
        }
        int[][] in = new int[nNodes][], out = new int[nNodes][];
        for (int i = 0; i < nNodes; ++i) {
            in[i] = new int[inCount[i]];
            out[i] = new int[outCount[i]];
        }
        Arrays.fill(inCount, 0);
        Arrays.fill(outCount, 0);
        for (int e = 0; e < edges.size(); ++e) {
            Edge ed = edges.get(e);
            out[ed.source][outCount[ed.source]++] = e;
            in[ed.target][inCount[ed.target]++] = e;
        }
        return new int[][][]{in, out};
    }

    /**
     * @return cover groups containing node {@param node} (empty if none)
     */
    public List<int[]> coverGroups(int node) {
        return coverGroupsByNode.getOrDefault(node, Collections.emptyList());
    }

    public boolean inCoverGroup(int node) {
        return coverGroupsByNode.containsKey(node);
    }

    public int nodeIndex(S object) {
        Integer i = index.get(object);
        return i == null ? -1 : i;
    }

    /**
     * @return indices of edges ending at node {@param node}
     */
    public int[] incoming(int node) {
        return in[node];
    }

    /**
     * @return indices of edges starting at node {@param node}
     */
    public int[] outgoing(int node) {
        return out[node];
    }

    /**
     * @return node indices of each weakly connected component, sorted
     */
    public List<int[]> connectedComponents() {
        int[] parent = IntStream.range(0, nodes.size()).toArray();
        for (Edge e : edges) union(parent, e.source, e.target);
        for (int[] g : coverGroups) for (int i = 1; i < g.length; ++i) union(parent, g[0], g[i]); // exclusive objects are decided together
        Map<Integer, List<Integer>> comps = new HashMap<>();
        for (int i = 0; i < nodes.size(); ++i) comps.computeIfAbsent(find(parent, i), k -> new ArrayList<>()).add(i);
        return comps.values().stream().map(l -> l.stream().mapToInt(Integer::intValue).toArray()).collect(Collectors.toList());
    }

    private static int find(int[] parent, int i) {
        while (parent[i] != i) {
            parent[i] = parent[parent[i]];
            i = parent[i];
        }
        return i;
    }

    private static void union(int[] parent, int a, int b) {
        int ra = find(parent, a), rb = find(parent, b);
        if (ra != rb) parent[ra] = rb;
    }
}
