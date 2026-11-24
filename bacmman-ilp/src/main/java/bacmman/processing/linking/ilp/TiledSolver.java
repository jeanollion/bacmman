package bacmman.processing.linking.ilp;

import bacmman.data_structure.GraphObject;
import bacmman.processing.linking.BorderInfo;
import bacmman.processing.linking.CandidateGraph;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ForkJoinPool;
import java.util.function.Function;

/**
 * Decomposition of a large connected component of the candidate graph into spatio-temporal tiles (not globally optimal), see {@link Tiling}.
 * <ul>
 *     <li>Axes: the coordinates of the positions of the problem ({@link bacmman.processing.linking.LinkingProblem#getPositionFunction()}), if any, and time. The bounding box of the component is cut into a regular grid of cores; each object belongs to the core of exactly one tile, each link to the tile of its source (earlier object). The region of a tile is its core enlarged by the margin on each cut axis: all candidate links of a core object are inside the region (margin ≥ reach).</li>
 *     <li>Tiles are coloured by the parity of their grid indices on each cut axis (2^axes colours); colours are solved one after the other, tiles of the same colour in parallel (cores are at least twice the reach of a link, so tiles of the same colour never decide links that touch the same object).</li>
 *     <li>Model of a tile: objects of its region; decisions of the tiles already solved are pinned: discarded objects and absent links are removed, kept objects are fixed, present links are pinned. Present links between a region object and an object outside the region are included with that object (halo), so that the constraints of region objects are complete. Objects whose candidate links leave the model are borders (no start / end cost, only the too-long part of the length cost). An object whose decided track started outside of the model inherits its track state (age, start-border flag, high-quality count, quality sum).</li>
 *     <li>Only the decisions of the core are kept: core objects and their outgoing links.</li>
 * </ul>
 * Automatic dimensions: the spatial margin is {@link Tiling#marginFactor} × the longest candidate link, the temporal margin {@link Tiling#marginFactor} × the longest frame difference of a link (at least the typical track length with track-level terms). The axis with the lowest overhead (L + 2·margin) / L is cut until the largest tile region has fewer links than the target.
 */
public class TiledSolver<S extends GraphObject<S>> {
    public final static Logger logger = LoggerFactory.getLogger(TiledSolver.class);
    final AbstractLinkingSolver<S> parent;
    final CandidateGraph<S> graph;
    final int[] comp;
    final Tiling tiling;
    final int D; // spatial dimensions (0: no positions)
    final int A; // axes: D spatial + time
    final double[][] coords; // [comp local index][axis]
    final Map<Integer, Integer> localIdx;
    final double[] lo, hi, reach;
    double[] margin, minCore, coreLen;
    int[] n; // number of tiles per axis
    final int[] decidedRound; // per comp local index: round in which the object was decided (MAX: undecided)
    final int[] outDeg;
    final long totalLinks;
    // statistics
    int nTiles, nRounds;
    long sumRegionLinks, maxRegionLinks;

    public TiledSolver(AbstractLinkingSolver<S> parent, int[] comp) {
        this.parent = parent;
        this.graph = parent.graph;
        this.comp = comp;
        this.tiling = parent.tiling;
        Function<S, double[]> pos = graph.problem.getPositionFunction();
        D = pos == null ? 0 : pos.apply(graph.nodes.get(comp[0])).length;
        A = D + 1;
        coords = new double[comp.length][];
        localIdx = new HashMap<>(comp.length * 2);
        lo = new double[A];
        hi = new double[A];
        Arrays.fill(lo, Double.POSITIVE_INFINITY);
        Arrays.fill(hi, Double.NEGATIVE_INFINITY);
        outDeg = new int[comp.length];
        long links = 0;
        for (int i = 0; i < comp.length; ++i) {
            S o = graph.nodes.get(comp[i]);
            localIdx.put(comp[i], i);
            double[] c = new double[A];
            if (D > 0) System.arraycopy(pos.apply(o), 0, c, 0, D);
            c[D] = o.getFrame();
            coords[i] = c;
            for (int a = 0; a < A; ++a) {
                lo[a] = Math.min(lo[a], c[a]);
                hi[a] = Math.max(hi[a], c[a]);
            }
            outDeg[i] = graph.outgoing(comp[i]).length;
            links += outDeg[i];
        }
        totalLinks = links;
        hi[D] += 1; // frames: [min, max + 1)
        for (int a = 0; a < D; ++a) hi[a] += 1e-6 * Math.max(1, hi[a] - lo[a]);
        // reach of a link on each axis
        reach = new double[A];
        for (int i = 0; i < comp.length; ++i) {
            for (int e : graph.outgoing(comp[i])) {
                CandidateGraph.Edge ed = graph.edges.get(e);
                double[] ct = coords[localIdx.get(ed.target)];
                for (int a = 0; a < D; ++a) reach[a] = Math.max(reach[a], Math.abs(ct[a] - coords[i][a]));
                reach[D] = Math.max(reach[D], ed.frameDiff);
            }
        }
        if (D > 0) { // isotropic spatial reach: longest link
            double r = 0;
            for (int i = 0; i < comp.length; ++i) for (int e : graph.outgoing(comp[i])) {
                double[] ct = coords[localIdx.get(graph.edges.get(e).target)];
                double d2 = 0;
                for (int a = 0; a < D; ++a) d2 += Math.pow(ct[a] - coords[i][a], 2);
                r = Math.max(r, Math.sqrt(d2));
            }
            for (int a = 0; a < D; ++a) reach[a] = r;
        }
        decidedRound = new int[comp.length];
        Arrays.fill(decidedRound, Integer.MAX_VALUE);
    }

    /**
     * @return maximal number of frames of a decided downstream chain included in a tile model: beyond, track-level terms do not change (hard maximal length, saturation of the length cost, minimal length)
     */
    int chainCap() {
        ILPCosts c = parent.costs;
        int cap = Math.max(c.minTrackLength, c.maxTrackLength);
        if (c.trackLength != null && c.trackLengthWeight != 0) cap = Math.max(cap, c.trackLength.getMaxLength());
        if (cap <= 0 || c.minHighQualityObjects > 0 || !Double.isNaN(c.minMeanQuality)) cap = Math.max(cap, (int) Math.ceil(extent(D))); // quality rules: whole track
        return cap;
    }

    /**
     * Typical track length used for the temporal margin with track-level terms (0 if none)
     */
    int trackScale() {
        ILPCosts c = parent.costs;
        if (!c.hasTrackLevelTerms()) return 0;
        int s = 0;
        if (c.trackLength != null && c.trackLengthWeight != 0) s = Math.max(s, c.trackLength.getMode());
        else if (c.maxTrackLength > 0) s = Math.max(s, c.maxTrackLength);
        if (c.minTrackLength > 1) s = Math.max(s, c.minTrackLength);
        return s;
    }

    void setMargins(double factor) {
        margin = new double[A];
        minCore = new double[A];
        boolean manual = Tiling.MODE.MANUAL.equals(tiling.mode);
        for (int a = 0; a < D; ++a) {
            margin[a] = manual && !Double.isNaN(tiling.spatialMargin) ? tiling.spatialMargin : factor * reach[a];
            margin[a] = Math.max(margin[a], reach[a]);
            minCore[a] = Math.max(margin[a], 2 * reach[a]);
        }
        int scale = trackScale();
        margin[D] = manual && tiling.temporalMargin >= 0 ? tiling.temporalMargin : Math.max(Math.ceil(factor * reach[D]), scale);
        margin[D] = Math.max(margin[D], reach[D]);
        minCore[D] = Math.max(margin[D], 2 * reach[D]);
    }

    double extent(int a) {
        return hi[a] - lo[a];
    }

    /**
     * Chooses the grid (number of tiles per axis)
     */
    void chooseGrid() {
        n = new int[A];
        Arrays.fill(n, 1);
        if (Tiling.MODE.MANUAL.equals(tiling.mode)) {
            for (int a = 0; a < A; ++a) {
                double size = a < D ? tiling.tileSize : tiling.tileFrames;
                if (size <= 0) continue;
                if (size < minCore[a]) logger.warn("tiling: core size {} on axis {} is smaller than the minimal core size {} (margin, twice the longest link): enlarged", size, a, minCore[a]);
                n[a] = Math.max(1, (int) Math.ceil(extent(a) / Math.max(size, minCore[a]) - 1e-9));
                while (n[a] > 1 && extent(a) / n[a] < minCore[a]) --n[a];
            }
            updateCoreLength();
            return;
        }
        long target = tiling.target(totalLinks / (double) comp.length);
        updateCoreLength();
        while (true) {
            long max = maxRegionLinks();
            if (max <= target) break;
            int best = -1;
            double bestOverhead = Double.POSITIVE_INFINITY;
            for (int a = 0; a < A; ++a) {
                double L = extent(a) / (n[a] + 1);
                if (L < minCore[a]) continue;
                double overhead = (L + 2 * margin[a]) / L;
                if (overhead < bestOverhead) {
                    bestOverhead = overhead;
                    best = a;
                }
            }
            if (best < 0) {
                logger.warn("tiling: tiles cannot be made smaller than the target ({} links): largest tile region has {} links (cores at their minimal size)", target, max);
                break;
            }
            ++n[best];
            updateCoreLength();
        }
    }

    void updateCoreLength() {
        coreLen = new double[A];
        for (int a = 0; a < A; ++a) coreLen[a] = extent(a) / n[a];
    }

    int coreIndex(double x, int a) {
        int i = (int) Math.floor((x - lo[a]) / coreLen[a]);
        return Math.max(0, Math.min(n[a] - 1, i));
    }

    /**
     * @return range of tile indices along axis {@param a} whose region (core ± margin × scale) contains {@param x}
     */
    int[] regionRange(double x, int a, double marginScale) {
        if (n[a] == 1) return new int[]{0, 0};
        double m = margin[a] * marginScale;
        int iMin = (int) Math.floor((x - m - lo[a]) / coreLen[a]);
        int iMax = (int) Math.floor((x + m - lo[a]) / coreLen[a]);
        return new int[]{Math.max(0, iMin), Math.min(n[a] - 1, iMax)};
    }

    int tileId(int[] idx) {
        int id = 0;
        for (int a = A - 1; a >= 0; --a) id = id * n[a] + idx[a];
        return id;
    }

    int[] tileIndices(int id) {
        int[] idx = new int[A];
        for (int a = 0; a < A; ++a) {
            idx[a] = id % n[a];
            id /= n[a];
        }
        return idx;
    }

    int numTiles() {
        int t = 1;
        for (int a = 0; a < A; ++a) t *= n[a];
        return t;
    }

    int coreTile(int i) {
        int[] idx = new int[A];
        for (int a = 0; a < A; ++a) idx[a] = coreIndex(coords[i][a], a);
        return tileId(idx);
    }

    /**
     * Calls {@param consumer} with the id of each tile whose region contains object {@param i}
     */
    void forEachRegionTile(int i, double marginScale, java.util.function.IntConsumer consumer) {
        int[][] ranges = new int[A][];
        for (int a = 0; a < A; ++a) ranges[a] = regionRange(coords[i][a], a, marginScale);
        int[] idx = new int[A];
        for (int a = 0; a < A; ++a) idx[a] = ranges[a][0];
        while (true) {
            consumer.accept(tileId(idx));
            int a = 0;
            while (a < A) {
                if (idx[a] < ranges[a][1]) {
                    ++idx[a];
                    break;
                }
                idx[a] = ranges[a][0];
                ++a;
            }
            if (a == A) break;
        }
    }

    long maxRegionLinks() {
        long[] count = new long[numTiles()];
        for (int i = 0; i < comp.length; ++i) {
            final int deg = outDeg[i];
            forEachRegionTile(i, 1, t -> count[t] += deg);
        }
        long max = 0;
        for (long c : count) max = Math.max(max, c);
        return max;
    }

    int colour(int tile) {
        int[] idx = tileIndices(tile);
        int c = 0, bit = 0;
        for (int a = 0; a < A; ++a) {
            if (n[a] == 1) continue;
            if (idx[a] % 2 == 1) c |= 1 << bit;
            ++bit;
        }
        return c;
    }

    int numColours() {
        int c = 1;
        for (int a = 0; a < A; ++a) if (n[a] > 1) c *= 2;
        return c;
    }

    static class IntList {
        int[] data = new int[16];
        int size;
        void add(int v) {
            if (size == data.length) data = Arrays.copyOf(data, size * 2);
            data[size++] = v;
        }
        int[] toArray() {return Arrays.copyOf(data, size);}
    }

    /**
     * Chooses margins and grid
     * @return whether the component is cut into several tiles
     */
    public boolean prepare() {
        setMargins(tiling.marginFactor);
        chooseGrid();
        prepared = true;
        return numTiles() > 1;
    }
    boolean prepared;

    public void solve() {
        long t0 = System.currentTimeMillis();
        if (!prepared) prepare();
        if (tiling.selfCheck && Tiling.MODE.AUTOMATIC.equals(tiling.mode) && numTiles() > 1) {
            for (int iter = 0; iter < 2; ++iter) {
                double agreement = selfCheck();
                if (agreement >= 1) break;
                double f = (iter + 2) * tiling.marginFactor;
                logger.info("tiling self-check: core decisions differ with a doubled margin (agreement {}): margins enlarged (factor {})", agreement, f);
                setMargins(f);
                chooseGrid();
                if (numTiles() == 1) break;
            }
        }
        nTiles = numTiles();
        if (nTiles == 1) {
            logger.debug("tiling: component of {} objects / {} links: one tile, solved as a whole", comp.length, totalLinks);
            parent.solveComponent(comp, comp.length > AbstractLinkingSolver.LARGE_COMPONENT ? parent.numThreads : 1); // as without tiling
            return;
        }
        // assignment
        IntList[] region = new IntList[nTiles];
        int[] core = new int[comp.length];
        int[] coreCount = new int[nTiles];
        for (int i = 0; i < comp.length; ++i) {
            core[i] = coreTile(i);
            ++coreCount[core[i]];
            final int ii = i;
            forEachRegionTile(i, 1, t -> {
                if (region[t] == null) region[t] = new IntList();
                region[t].add(ii);
            });
        }
        int nColours = numColours();
        long tSolve = 0;
        int solvedTiles = 0;
        for (int c = 0; c < nColours; ++c) {
            List<Integer> tiles = new ArrayList<>();
            for (int t = 0; t < nTiles; ++t) if (coreCount[t] > 0 && colour(t) == c) tiles.add(t);
            if (tiles.isEmpty()) continue;
            final int round = nRounds++;
            long ta = System.currentTimeMillis();
            int workers = Math.max(1, parent.numThreads / Math.min(parent.numThreads, tiles.size()));
            tiles.sort(Comparator.comparingInt((Integer t) -> region[t].size).reversed());
            if (parent.numThreads > 1 && tiles.size() > 1) {
                ForkJoinPool pool = new ForkJoinPool(Math.min(parent.numThreads, tiles.size()));
                try {
                    pool.submit(() -> tiles.parallelStream().forEach(t -> solveAndCommit(t, region[t].toArray(), core, round, workers))).get();
                } catch (InterruptedException | ExecutionException ex) {
                    throw new RuntimeException(ex.getCause() == null ? ex : ex.getCause());
                } finally {
                    pool.shutdown();
                }
            } else for (int t : tiles) solveAndCommit(t, region[t].toArray(), core, round, workers);
            solvedTiles += tiles.size();
            long tb = System.currentTimeMillis();
            tSolve += tb - ta;
            if (tiling.verbose || parent.verbose) logger.info("tiling: colour {}/{}: {} tiles in {}ms", c + 1, nColours, tiles.size(), tb - ta);
        }
        for (int i = 0; i < comp.length; ++i) if (decidedRound[i] == Integer.MAX_VALUE) throw new IllegalStateException("tiling: object not decided");
        SolutionEvaluator.Result res = new SolutionEvaluator<>(parent).evaluate(comp);
        parent.addObjective(res.cost);
        lastResult = res;
        logger.info("tiling: component of {} objects / {} links: grid {} (core {}, margin {}), {} tiles ({} non-empty), {} rounds, region links: max {} sum {} (overhead {}), time {}ms (solve {}ms); solution: {}", comp.length, totalLinks, Arrays.toString(n), format(coreLen), format(margin), nTiles, solvedTiles, nRounds, maxRegionLinks, sumRegionLinks, String.format("%.2f", sumRegionLinks / (double) totalLinks), System.currentTimeMillis() - t0, tSolve, res);
    }
    SolutionEvaluator.Result lastResult;

    static String format(double[] v) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < v.length; ++i) sb.append(i > 0 ? ", " : "").append(String.format(Locale.ROOT, "%.1f", v[i]));
        return sb.append("]").toString();
    }

    /**
     * Solves a tile and records the decisions of its core
     */
    void solveAndCommit(int tile, int[] region, int[] core, int round, int workers) {
        TileModel m = new TileModel(tile, region, core, round);
        AbstractLinkingSolver<S> sub = m.solve(workers);
        m.commit(sub);
    }

    /**
     * Solves the largest tile of the first colour with its margin and with a doubled margin (nothing pinned)
     * @return fraction of core decisions (objects and their outgoing links) that agree
     */
    double selfCheck() {
        int nT = numTiles();
        if (nT == 1) return 1;
        long[] count = new long[nT];
        for (int i = 0; i < comp.length; ++i) {
            final int deg = outDeg[i];
            forEachRegionTile(i, 1, t -> count[t] += deg);
        }
        int best = -1;
        for (int t = 0; t < nT; ++t) if (colour(t) == 0 && (best < 0 || count[t] > count[best])) best = t;
        int[] core = new int[comp.length];
        IntList r1 = new IntList(), r2 = new IntList();
        final int tile = best;
        for (int i = 0; i < comp.length; ++i) {
            core[i] = coreTile(i);
            final int ii = i;
            forEachRegionTile(i, 1, t -> {if (t == tile) r1.add(ii);});
            forEachRegionTile(i, 2, t -> {if (t == tile) r2.add(ii);});
        }
        TileModel m1 = new TileModel(tile, r1.toArray(), core, 0), m2 = new TileModel(tile, r2.toArray(), core, 0);
        AbstractLinkingSolver<S> s1 = m1.solve(parent.numThreads), s2 = m2.solve(parent.numThreads);
        int total = 0, agree = 0;
        for (int i : r1.toArray()) {
            if (core[i] != tile) continue;
            int v = comp[i];
            ++total;
            if (m1.nodeSelected(s1, v) == m2.nodeSelected(s2, v)) ++agree;
            for (int e : graph.outgoing(v)) {
                ++total;
                if (m1.edgeSelected(s1, e) == m2.edgeSelected(s2, e)) ++agree;
            }
        }
        double res = total == 0 ? 1 : agree / (double) total;
        logger.info("tiling self-check: tile {} ({} / {} objects with margin / doubled margin): core agreement {} ({} / {} decisions)", Arrays.toString(tileIndices(tile)), r1.size, r2.size, res, agree, total);
        return res;
    }

    /**
     * Model of a tile: region objects (core + margin) and pinned decisions of the tiles already solved
     */
    class TileModel {
        final int tile, round;
        final int[] core;
        final int[] nodes; // graph indices, sorted by frame
        final Map<Integer, Integer> nodeLocal, edgeLocal = new HashMap<>();
        final int[] edges;
        final boolean[] pinned, fixed, startBorder, endBorder, lengthStartBorder, lengthEndBorder;
        final Map<Integer, AbstractLinkingSolver.TrackState> states = new HashMap<>();
        CandidateGraph<S> sub;

        boolean decided(int v) {
            return decidedRound[localIdx.get(v)] < round;
        }
        boolean discarded(int v) {
            return decided(v) && !parent.selectedNodes[v];
        }
        /** the link is decided: its source is decided (all outgoing links are decided with it), or an end is discarded */
        boolean edgeDecided(int e) {
            CandidateGraph.Edge ed = graph.edges.get(e);
            return decided(ed.source) || discarded(ed.target);
        }
        boolean edgePresent(int e) {
            CandidateGraph.Edge ed = graph.edges.get(e);
            return decided(ed.source) && parent.selectedEdges[e];
        }
        boolean decidedAbsent(int e) {
            return edgeDecided(e) && !edgePresent(e);
        }

        TileModel(int tile, int[] region, int[] core, int round) {
            this.tile = tile;
            this.round = round;
            this.core = core;
            Set<Integer> regionSet = new HashSet<>(region.length * 2);
            List<Integer> nodeList = new ArrayList<>(region.length + 16);
            for (int i : region) {
                int v = comp[i];
                if (discarded(v)) continue;
                regionSet.add(v);
                nodeList.add(v);
            }
            Set<Integer> halo = new LinkedHashSet<>();
            List<Integer> edgeList = new ArrayList<>();
            for (int v : nodeList) {
                for (int e : graph.outgoing(v)) {
                    if (decidedAbsent(e)) continue;
                    int w = graph.edges.get(e).target;
                    if (regionSet.contains(w)) edgeList.add(e);
                    else if (edgePresent(e)) {
                        halo.add(w);
                        edgeList.add(e);
                    }
                }
                for (int e : graph.incoming(v)) {
                    int w = graph.edges.get(e).source;
                    if (regionSet.contains(w)) continue; // added with its source
                    if (edgePresent(e)) {
                        halo.add(w);
                        edgeList.add(e);
                    }
                }
            }
            boolean trackTerms0 = parent.costs.hasTrackLevelTerms();
            if (trackTerms0) { // decided downstream continuation chains leaving the region are included (fixed), so that track-level rules see the decided rest of the track
                int cap = chainCap();
                List<Integer> starts = new ArrayList<>(nodeList);
                starts.addAll(halo);
                for (int v : starts) {
                    int f0 = graph.nodes.get(v).getFrame(), cur = v;
                    while (true) {
                        int e = decidedContinuationNext(cur);
                        if (e < 0) break;
                        int w = graph.edges.get(e).target;
                        if (regionSet.contains(w) || halo.contains(w)) break; // already in the model (its own chain is followed from it)
                        if (graph.nodes.get(w).getFrame() - f0 > cap) break;
                        halo.add(w);
                        edgeList.add(e);
                        cur = w;
                    }
                }
            }
            nodeList.addAll(halo);
            nodeList.sort(Comparator.comparingInt(v -> graph.nodes.get(v).getFrame()));
            nodes = nodeList.stream().mapToInt(Integer::intValue).toArray();
            nodeLocal = new HashMap<>(nodes.length * 2);
            for (int i = 0; i < nodes.length; ++i) nodeLocal.put(nodes[i], i);
            edges = edgeList.stream().mapToInt(Integer::intValue).toArray();
            pinned = new boolean[edges.length];
            for (int j = 0; j < edges.length; ++j) {
                edgeLocal.put(edges[j], j);
                pinned[j] = graph.edges.get(edges[j]).pinned || edgePresent(edges[j]);
            }
            fixed = new boolean[nodes.length];
            startBorder = new boolean[nodes.length];
            endBorder = new boolean[nodes.length];
            lengthStartBorder = new boolean[nodes.length];
            lengthEndBorder = new boolean[nodes.length];
            BorderInfo<S> border = parent.border(), lengthBorder = parent.lengthBorder();
            boolean trackTerms = parent.costs.hasTrackLevelTerms();
            for (int i = 0; i < nodes.length; ++i) {
                int v = nodes[i];
                S o = graph.nodes.get(v);
                fixed[i] = halo.contains(v) || (decided(v) && parent.selectedNodes[v]);
                // border: a candidate link leaves the model and is undecided, or is a decided continuation (the track goes on outside). A decided split / merge link leaving the model does not make a border (the track ends there)
                boolean truncIn = false, truncOut = false, decidedOutsideIn = false, inModelIn = false;
                for (int e : graph.incoming(v)) {
                    if (edgeLocal.containsKey(e)) inModelIn = true;
                    else if (!decidedAbsent(e)) {
                        if (!edgePresent(e)) truncIn = true;
                        else if (isDecidedContinuation(e)) {
                            truncIn = true;
                            decidedOutsideIn = true;
                        }
                    }
                }
                for (int e : graph.outgoing(v)) if (!edgeLocal.containsKey(e) && !decidedAbsent(e) && (!edgePresent(e) || isDecidedContinuation(e))) {
                    truncOut = true;
                    break;
                }
                startBorder[i] = border.isStartBorder(o) || truncIn;
                endBorder[i] = border.isEndBorder(o) || truncOut;
                lengthStartBorder[i] = lengthBorder.isStartBorder(o) || truncIn;
                lengthEndBorder[i] = lengthBorder.isEndBorder(o) || truncOut;
                if (trackTerms && decidedOutsideIn && !inModelIn) {
                    AbstractLinkingSolver.TrackState st = stateOf(v);
                    if (st != null) states.put(i, st);
                }
            }
        }

        /**
         * @return previous object along a decided continuation link, or -1
         */
        boolean isDecidedContinuation(int e) {
            if (!edgePresent(e)) return false;
            CandidateGraph.Edge ed = graph.edges.get(e);
            int out = 0, in = 0;
            for (int f : graph.outgoing(ed.source)) if (parent.selectedEdges[f]) ++out;
            for (int f : graph.incoming(ed.target)) if (edgePresent(f)) ++in;
            return out == 1 && in == 1;
        }

        /**
         * @return the decided continuation link leaving {@param v}, or -1
         */
        int decidedContinuationNext(int v) {
            if (!decided(v)) return -1;
            int next = -1;
            for (int e : graph.outgoing(v)) if (parent.selectedEdges[e]) {
                if (next >= 0) return -1; // split
                next = e;
            }
            return next >= 0 && isDecidedContinuation(next) ? next : -1;
        }

        int decidedContinuationPrev(int v) {
            int prev = -1, count = 0;
            for (int e : graph.incoming(v)) if (edgePresent(e)) {
                ++count;
                prev = graph.edges.get(e).source;
            }
            if (count != 1) return -1;
            int out = 0;
            for (int e : graph.outgoing(prev)) if (parent.selectedEdges[e]) ++out;
            return out == 1 ? prev : -1;
        }

        /**
         * Track state at {@param v} from the decided links that end at it
         */
        AbstractLinkingSolver.TrackState stateOf(int v) {
            int age = 0, hq = hq(v) ? 1 : 0;
            double q = qualityDelta(v);
            int cur = v, steps = 0;
            while (steps++ < 1_000_000) {
                int p = decidedContinuationPrev(cur);
                if (p < 0) break;
                age += graph.nodes.get(cur).getFrame() - graph.nodes.get(p).getFrame();
                if (hq(p)) ++hq;
                q += qualityDelta(p);
                cur = p;
            }
            if (age == 0) return null;
            boolean undecidedIn = false;
            for (int e : graph.incoming(cur)) if (!edgeDecided(e)) {
                undecidedIn = true;
                break;
            }
            boolean b = parent.lengthBorder().isStartBorder(graph.nodes.get(cur)) || undecidedIn;
            return new AbstractLinkingSolver.TrackState(age, b, hq, q);
        }

        boolean hq(int v) {
            return graph.problem.isHighQuality(graph.nodes.get(v));
        }

        double qualityDelta(int v) {
            return graph.problem.hasQuality() && !Double.isNaN(parent.costs.minMeanQuality) ? graph.problem.getQuality(graph.nodes.get(v)) - parent.costs.minMeanQuality : 0;
        }

        AbstractLinkingSolver<S> solve(int workers) {
            sub = graph.subGraph(nodes, edges, pinned);
            AbstractLinkingSolver<S> solver = parent.duplicate(sub);
            solver.setNumThreads(workers);
            solver.fixedNodes = fixed;
            final CandidateGraph<S> g = sub;
            solver.borderInfo = new BorderInfo<S>() {
                @Override public boolean isStartBorder(S object) {return startBorder[g.nodeIndex(object)];}
                @Override public boolean isEndBorder(S object) {return endBorder[g.nodeIndex(object)];}
            };
            solver.lengthBorderInfo = new BorderInfo<S>() {
                @Override public boolean isStartBorder(S object) {return lengthStartBorder[g.nodeIndex(object)];}
                @Override public boolean isEndBorder(S object) {return lengthEndBorder[g.nodeIndex(object)];}
            };
            solver.initialStates = states.isEmpty() ? null : states;
            long t0 = System.currentTimeMillis();
            solver.solve();
            parent.mergeStatistics(solver);
            long regionLinks = edges.length;
            synchronized (TiledSolver.this) {
                sumRegionLinks += regionLinks;
                maxRegionLinks = Math.max(maxRegionLinks, regionLinks);
            }
            if (tiling.verbose) logger.info("tile {}: {} objects ({} fixed), {} links ({} pinned), {} inherited track states: {}ms", Arrays.toString(tileIndices(tile)), nodes.length, count(fixed), edges.length, count(pinned), states.size(), System.currentTimeMillis() - t0);
            return solver;
        }

        boolean nodeSelected(AbstractLinkingSolver<S> solver, int v) {
            Integer i = nodeLocal.get(v);
            return i != null && solver.isNodeSelected(i);
        }

        boolean edgeSelected(AbstractLinkingSolver<S> solver, int e) {
            Integer j = edgeLocal.get(e);
            return j != null && solver.isEdgeSelected(j);
        }

        /**
         * Records the decisions of the core: core objects and their outgoing links
         */
        void commit(AbstractLinkingSolver<S> solver) {
            for (int i = 0; i < nodes.length; ++i) {
                int v = nodes[i];
                Integer li = localIdx.get(v);
                if (li == null || core[li] != tile) continue;
                parent.selectedNodes[v] = solver.isNodeSelected(i);
                for (int e : graph.outgoing(v)) parent.selectedEdges[e] = edgeSelected(solver, e);
                decidedRound[li] = round;
            }
        }
    }

    /**
     * @return distance of object {@param v} (graph index) to the nearest seam between tiles, in units of the margin of the axis (+∞ if the component is not cut or the object is not in it)
     */
    public double seamDistance(int v) {
        Integer i = localIdx.get(v);
        if (i == null || n == null) return Double.POSITIVE_INFINITY;
        double res = Double.POSITIVE_INFINITY;
        for (int a = 0; a < A; ++a) {
            if (n[a] == 1) continue;
            double x = coords[i][a];
            int idx = coreIndex(x, a);
            double start = lo[a] + idx * coreLen[a], end = start + coreLen[a];
            if (idx > 0) res = Math.min(res, (x - start) / margin[a]);
            if (idx < n[a] - 1) res = Math.min(res, (end - x) / margin[a]);
        }
        return res;
    }

    public int getNumTiles() {
        return nTiles;
    }

    public int[] getGrid() {
        return n;
    }

    public SolutionEvaluator.Result getResult() {
        return lastResult;
    }

    static int count(boolean[] b) {
        int c = 0;
        for (boolean x : b) if (x) ++c;
        return c;
    }
}
