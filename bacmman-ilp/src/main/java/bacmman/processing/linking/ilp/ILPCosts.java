package bacmman.processing.linking.ilp;

/**
 * Weights of the cost terms of the linking model. Costs are expressed in units of the cost of a link at the maximal distance (successive frames).
 * The solver minimizes the sum of the costs of the selected objects, links and events.
 */
public class ILPCosts {
    /** cost of a link between successive frames at the maximal distance; a link at distance d costs distanceWeight × d² / maxDistance² */
    public double distanceWeight = 1;
    /** additional cost per missing frame of a link across a gap */
    public double gapCost = 0.1;
    /** cost of a track that starts with no previous object (not applied at start borders) */
    public double startCost = 0.55;
    /** cost of a track that ends with no next object (not applied at end borders) */
    public double endCost = 0.55;
    /** cost of a split (object with several next objects) */
    public double splitCost = 1;
    /** cost of a merge (object with several previous objects) */
    public double mergeCost = 1;
    /** maximal number of next objects of a split (resp. previous objects of a merge) */
    public int maxChildren = 2;
    /** cost of each child beyond 2 (only if {@link #maxChildren} &gt; 2) */
    public double extraChildCost = 1;
    /** whether objects can be discarded. If false, all objects whose quality is above the minimal quality are kept */
    public boolean selectObjects = true;
    /** reward for keeping an object whose quality equals the quality threshold of the problem */
    public double selectionReward = 1.2;
    /** additional reward per unit of quality above the quality threshold (penalty below) */
    public double qualityWeight = 1;
    /** weight of the cost -log(p) of link events, when the problem provides probabilities */
    public double probabilityWeight = 1;
    /** probabilities are clipped to this minimal value before taking the logarithm */
    public double minProbability = 1e-4;

    public ILPCosts duplicate() {
        ILPCosts c = new ILPCosts();
        c.distanceWeight = distanceWeight;
        c.gapCost = gapCost;
        c.startCost = startCost;
        c.endCost = endCost;
        c.splitCost = splitCost;
        c.mergeCost = mergeCost;
        c.maxChildren = maxChildren;
        c.extraChildCost = extraChildCost;
        c.selectObjects = selectObjects;
        c.selectionReward = selectionReward;
        c.qualityWeight = qualityWeight;
        c.probabilityWeight = probabilityWeight;
        c.minProbability = minProbability;
        return c;
    }
}
