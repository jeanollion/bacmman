package bacmman.processing.linking.ilp;

/**
 * Parameters of the optional decomposition of large connected components of the candidate graph into spatio-temporal tiles (see {@link TiledSolver}).
 * <ul>
 *     <li>NONE: no tiling (exact: each connected component is solved as a whole)</li>
 *     <li>AUTOMATIC: components with more candidate links than a target are tiled; margins are derived from the longest candidate link (space), the longest frame difference and the track-level terms (time); the axis with the lowest overhead is cut until tiles are below the target</li>
 *     <li>MANUAL: tile core sizes and margins are given; components larger than one tile are tiled</li>
 * </ul>
 */
public class Tiling {
    public enum MODE {NONE, AUTOMATIC, MANUAL}
    public MODE mode = MODE.NONE;
    // automatic
    /** target number of candidate links per tile (core + margin) at one candidate link per object. 0: default ({@link #DEFAULT_TARGET_LINKS}). The target decreases with the number of candidate links per object: target / max(1, links per object) */
    public long targetLinks = 0;
    public static final long DEFAULT_TARGET_LINKS = 200_000;
    /** manual mode: smaller components are not tiled */
    static final int MIN_MANUAL_OBJECTS = 100;
    /** spatial margin = this factor × longest candidate link */
    public double marginFactor = 2;
    /** solve a sample tile with a doubled margin and compare its core decisions; if they differ, the margins are doubled (at most twice) */
    public boolean selfCheck = false;
    // manual
    /** spatial size of the core of a tile (position units). 0: no spatial cut */
    public double tileSize = 0;
    /** temporal size (frames) of the core of a tile. 0: no temporal cut */
    public int tileFrames = 0;
    /** spatial margin (position units). NaN: automatic */
    public double spatialMargin = Double.NaN;
    /** temporal margin (frames). Negative: automatic */
    public int temporalMargin = -1;
    // general
    /** log statistics of each tile */
    public boolean verbose = false;

    public static Tiling automatic() {
        Tiling t = new Tiling();
        t.mode = MODE.AUTOMATIC;
        return t;
    }

    public static Tiling manual(double tileSize, int tileFrames) {
        Tiling t = new Tiling();
        t.mode = MODE.MANUAL;
        t.tileSize = tileSize;
        t.tileFrames = tileFrames;
        return t;
    }

    public Tiling setTargetLinks(long targetLinks) {
        this.targetLinks = targetLinks;
        return this;
    }

    public Tiling setMarginFactor(double marginFactor) {
        this.marginFactor = marginFactor;
        return this;
    }

    public Tiling setSelfCheck(boolean selfCheck) {
        this.selfCheck = selfCheck;
        return this;
    }

    public Tiling setMargins(double spatialMargin, int temporalMargin) {
        this.spatialMargin = spatialMargin;
        this.temporalMargin = temporalMargin;
        return this;
    }

    public Tiling setVerbose(boolean verbose) {
        this.verbose = verbose;
        return this;
    }

    /**
     * @return target number of links per tile for a component with {@param linksPerObject} candidate links per object
     */
    public long target(double linksPerObject) {
        long t = targetLinks > 0 ? targetLinks : DEFAULT_TARGET_LINKS;
        return Math.max(1000, (long) (t / Math.max(1, linksPerObject)));
    }

    /**
     * @return whether the component {@param nodes} of the graph of {@param solver} is solved with tiles
     */
    <S extends bacmman.data_structure.GraphObject<S>> boolean isTiled(AbstractLinkingSolver<S> solver, int[] nodes) {
        if (mode == null || MODE.NONE.equals(mode) || nodes.length < 2) return false;
        long links = 0;
        for (int v : nodes) links += solver.graph.outgoing(v).length;
        switch (mode) {
            case AUTOMATIC: return links > target(links / (double) nodes.length);
            case MANUAL: return (tileSize > 0 || tileFrames > 0) && nodes.length >= MIN_MANUAL_OBJECTS; // the component is solved as a whole if it fits in one tile: see TiledSolver
            default: return false;
        }
    }

    @Override
    public String toString() {
        switch (mode) {
            case AUTOMATIC: return "Tiling{AUTOMATIC, target=" + (targetLinks > 0 ? targetLinks : DEFAULT_TARGET_LINKS) + ", marginFactor=" + marginFactor + ", selfCheck=" + selfCheck + "}";
            case MANUAL: return "Tiling{MANUAL, size=" + tileSize + ", frames=" + tileFrames + ", margins=" + spatialMargin + "/" + temporalMargin + "}";
            default: return "Tiling{NONE}";
        }
    }
}
