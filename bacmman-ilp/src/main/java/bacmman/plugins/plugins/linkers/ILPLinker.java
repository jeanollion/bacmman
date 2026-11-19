package bacmman.plugins.plugins.linkers;

import bacmman.configuration.parameters.*;
import bacmman.data_structure.GraphObject;
import bacmman.plugins.Hint;
import bacmman.plugins.Linker;
import bacmman.plugins.MultiThreaded;
import bacmman.processing.linking.CandidateGraph;
import bacmman.processing.linking.LinkingProblem;
import bacmman.processing.linking.ilp.ILPCosts;
import bacmman.processing.linking.ilp.ILPSolver;
import bacmman.processing.matching.ObjectGraph;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.EnumSet;
import java.util.Set;

/**
 * {@link Linker} that selects links and objects of the whole graph at once, by minimizing a global cost with integer linear programming (OR-Tools CP-SAT).
 */
public class ILPLinker implements Linker, Hint, MultiThreaded {
    public final static Logger logger = LoggerFactory.getLogger(ILPLinker.class);
    static final String UNIT = "<br />Unit: cost of a link between successive frames at the maximal distance";

    BoundedNumberParameter distanceWeight = new BoundedNumberParameter("Distance Cost", 3, 1, 0, null).setEmphasized(true).setHint("Cost of a link between successive frames at the maximal linking distance. A link at distance d costs this value × (d / maximal distance)². It is the unit of all other costs");
    BoundedNumberParameter gapCost = new BoundedNumberParameter("Gap Cost", 3, 0.1, 0, null).setHint("Additional cost per missing frame of a link across a gap. Increase it to favor links between successive frames" + UNIT);
    BoundedNumberParameter startCost = new BoundedNumberParameter("Track Start Cost", 3, 0.55, 0, null).setEmphasized(true).setHint("Cost of a track that starts with no previous object (not applied to objects whose parent has no previous object, see the tracker). A link is preferred to a track end followed by a track start if its cost is lower than the sum of the start and end costs: with the default values (0.55 + 0.55), links up to the maximal distance are accepted" + UNIT);
    BoundedNumberParameter endCost = new BoundedNumberParameter("Track End Cost", 3, 0.55, 0, null).setEmphasized(true).setHint("Cost of a track that ends with no next object (not applied to objects whose parent has no next object)" + UNIT);
    BoundedNumberParameter splitCost = new BoundedNumberParameter("Split Cost", 3, 1, 0, null).setHint("Cost of a split (an object linked to several objects of the next frame). Only used if the tracker allows splits" + UNIT);
    BoundedNumberParameter mergeCost = new BoundedNumberParameter("Merge Cost", 3, 1, 0, null).setHint("Cost of a merge (an object linked to several objects of the previous frame). Only used if the tracker allows merges" + UNIT);
    BoundedNumberParameter maxChildren = new BoundedNumberParameter("Max. Children", 0, 2, 2, 10).setHint("Maximal number of objects linked to a split object (or to a merge object)");
    BoundedNumberParameter extraChildCost = new BoundedNumberParameter("Extra Child Cost", 3, 1, 0, null).setHint("Cost of each child beyond 2 (e.g. to penalize divisions of cells into 3 daughters)" + UNIT);
    BooleanParameter selectObjects = new BooleanParameter("Select Objects", true).setEmphasized(true).setHint("If set, objects can be discarded: an object is kept if it lowers the global cost. Combined with a permissive segmentation, this improves specificity: isolated low-quality objects are removed, while low-quality objects that connect tracks are kept.<br />If not set, all objects are kept");
    BoundedNumberParameter selectionReward = new BoundedNumberParameter("Selection Reward", 3, 1.2, 0, null).setHint("Reward for keeping an object whose quality equals the quality threshold of the tracker. An isolated object (track of one object) is kept if its reward is larger than the sum of the track start and end costs: with the default values, isolated objects are kept if their quality is at least the quality threshold" + UNIT);
    BoundedNumberParameter qualityWeight = new BoundedNumberParameter("Quality Weight", 3, 1, 0, null).setHint("Additional reward per unit of quality above the quality threshold (penalty below the threshold)" + UNIT + " per unit of quality");
    ConditionalParameter<Boolean> selectObjectsCond = new ConditionalParameter<>(selectObjects).setActionParameters(true, selectionReward, qualityWeight);
    BoundedNumberParameter probabilityWeight = new BoundedNumberParameter("Event Probability Weight", 3, 1, 0, null).setHint("Only used when the tracker provides probabilities of link events (e.g. predicted by a neural network): each event (no link, one link, several links, before and after each object) costs this value × -log(probability)" + UNIT);
    BoundedNumberParameter timeLimit = new BoundedNumberParameter("Time Limit", 1, 0, 0, null).setHint("Maximal solving time per connected group of objects, in seconds. 0: no limit. When reached, the best solution found so far is used");
    BoundedNumberParameter relativeGap = new BoundedNumberParameter("Relative Gap", 5, 0, 0, 1).setHint("The solver stops when the cost of the best solution found is within this fraction of the optimal cost (e.g. 0.001). 0: optimal solution");
    GroupParameter solverParameters = new GroupParameter("Solver", timeLimit, relativeGap).setHint("Parameters of the integer programming solver (OR-Tools CP-SAT)");
    int numThreads = 1;

    public ILPLinker() {}

    public ILPLinker(ILPCosts costs) {
        setCosts(costs);
    }

    public ILPLinker setCosts(ILPCosts c) {
        distanceWeight.setValue(c.distanceWeight);
        gapCost.setValue(c.gapCost);
        startCost.setValue(c.startCost);
        endCost.setValue(c.endCost);
        splitCost.setValue(c.splitCost);
        mergeCost.setValue(c.mergeCost);
        maxChildren.setValue(c.maxChildren);
        extraChildCost.setValue(c.extraChildCost);
        selectObjects.setSelected(c.selectObjects);
        selectionReward.setValue(c.selectionReward);
        qualityWeight.setValue(c.qualityWeight);
        probabilityWeight.setValue(c.probabilityWeight);
        return this;
    }

    public ILPCosts getCosts() {
        ILPCosts c = new ILPCosts();
        c.distanceWeight = distanceWeight.getDoubleValue();
        c.gapCost = gapCost.getDoubleValue();
        c.startCost = startCost.getDoubleValue();
        c.endCost = endCost.getDoubleValue();
        c.splitCost = splitCost.getDoubleValue();
        c.mergeCost = mergeCost.getDoubleValue();
        c.maxChildren = maxChildren.getIntValue();
        c.extraChildCost = extraChildCost.getDoubleValue();
        c.selectObjects = selectObjects.getSelected();
        c.selectionReward = selectionReward.getDoubleValue();
        c.qualityWeight = qualityWeight.getDoubleValue();
        c.probabilityWeight = probabilityWeight.getDoubleValue();
        return c;
    }

    @Override
    public EnumSet<FEATURE> supportedFeatures() {
        return EnumSet.of(FEATURE.GAPS, FEATURE.SPLIT_MERGE, FEATURE.OBJECT_SELECTION, FEATURE.EVENT_PROBABILITIES, FEATURE.PINNED_LINKS);
    }

    @Override
    public <S extends GraphObject<S>> LinkingResult<S> link(LinkingProblem<S> problem) {
        CandidateGraph<S> graph = new CandidateGraph<>(problem, false);
        ILPSolver<S> solver = new ILPSolver<>(graph, getCosts())
                .setNumThreads(numThreads)
                .setTimeLimit(timeLimit.getDoubleValue())
                .setRelativeGapLimit(relativeGap.getDoubleValue());
        solver.solve();
        ObjectGraph<S> result = new ObjectGraph<>(problem.getMapper(), true);
        for (int e = 0; e < graph.edges.size(); ++e) {
            if (!solver.isEdgeSelected(e)) continue;
            CandidateGraph.Edge ed = graph.edges.get(e);
            result.addEdge(graph.nodes.get(ed.source), graph.nodes.get(ed.target), solver.getEdgeCost(e));
        }
        Set<S> selected = solver.getSelectedObjects();
        return new LinkingResult<>(result, selected::contains);
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{distanceWeight, startCost, endCost, gapCost, selectObjectsCond, splitCost, mergeCost, maxChildren, extraChildCost, probabilityWeight, solverParameters};
    }

    @Override
    public void setMultiThread(boolean parallel) {
        numThreads = parallel ? Runtime.getRuntime().availableProcessors() : 1;
    }

    @Override
    public String getHintText() {
        return "Links objects by minimizing a global cost over the whole graph of candidate links at once (integer linear programming, solved with OR-Tools CP-SAT), instead of deciding frame by frame as the LAP algorithm. The global cost is the sum of the costs of the selected links (distance, gaps), of the track starts and ends, of the splits and merges, minus the rewards of the kept objects (quality).<br />Groups of objects that are not connected by any candidate link are solved independently." +
                "<br /><br />Reference: Malin-Mayor, Lambert et al., motile: Multi-Object Tracker using Integer Linear Equations";
    }
}
