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
    /** maximal number of next objects of a split */
    public int maxChildren = 2;
    /** cost of each child beyond 2 (only if {@link #maxChildren} &gt; 2) */
    public double extraChildCost = 1;
    /** maximal number of previous objects of a merge */
    public int maxParents = 2;
    /** cost of each parent beyond 2 (only if {@link #maxParents} &gt; 2) */
    public double extraParentCost = 1;

    /** @return maximal number of links of a split ({@param forward}) or of a merge (at least 2) */
    public int maxLinks(boolean forward) {
        return Math.max(2, forward ? maxChildren : maxParents);
    }

    /** @return cost of each link beyond 2 of a split ({@param forward}) or of a merge (0 if at most 2 links) */
    public double extraLinkCost(boolean forward) {
        return maxLinks(forward) > 2 ? (forward ? extraChildCost : extraParentCost) : 0;
    }
    /** whether objects can be discarded. If false, all objects whose quality is above the minimal quality are kept */
    public boolean selectObjects = true;
    /** reward for keeping an object whose quality equals the quality threshold of the problem */
    public double selectionReward = 1.2;
    /** additional reward per unit of quality above the quality threshold (penalty below) */
    public double qualityWeight = 1;
    public enum ObjectReward {
        /** selectionReward + qualityWeight × (score - reliability threshold): linear in the score (quality or log-odds) */
        SCORE,
        /** objectProbabilityWeight × (log-odds that the object is true + log(missedObjectCostRatio)), clipped to ± objectProbabilityWeight × maxLogOdds */
        LOG_ODDS,
        /** objectProbabilityWeight × ((1 + missedObjectCostRatio) × P(true) - 1): the expected decrease of errors when the object is kept, with a cost of 1 for a false object and missedObjectCostRatio for a missed object */
        PROBABILITY,
        /** -(objectProbabilityWeight × log-odds + objectBias), log-odds clipped to ± maxLogOdds: linear in the weights, learned by structured learning (see {@link StructuredCostLearner}) */
        LEARNED
    }
    /** how the reward of an object depends on its quality. For LOG_ODDS and PROBABILITY, the probability that an object is true is logistic in its quality: log-odds = qualitySlope × (quality - quality threshold), the quality threshold being the quality at which an object is as likely true as false */
    public ObjectReward objectReward = ObjectReward.SCORE;
    /** cost of a missed true object relative to the cost of a kept false object (LOG_ODDS, PROBABILITY): objects are kept alone if P(true) &gt; 1 / (1 + ratio), before track costs */
    public double missedObjectCostRatio = 1;
    /** log-odds added to an object that can be linked (successive frames) to a high-quality object (quality ≥ quality threshold) both in the previous and in the next frame (LOG_ODDS, PROBABILITY): such objects are more likely true than isolated objects of the same quality */
    public double contextBonus = 0;
    /** log-odds per unit of quality (calibration) */
    public double qualitySlope = 1;
    /** quality of log-odds 0 (calibration); NaN: the quality threshold of the problem (reliability threshold). 0 for the log-odds of a probability model */
    public double qualityCenter = Double.NaN;
    /** cost of one unit of log-odds */
    public double objectProbabilityWeight = 1;
    /** reward of a kept object, independent of its log-odds (LINEAR object reward) */
    public double objectBias = 0;
    /** log-odds are clipped to ± this value */
    public double maxLogOdds = 5;
    /** weight of the cost -log(P(link)) of each link, when the problem provides link probabilities (0: not used) */
    public double linkProbabilityWeight = 0;
    /** form of the link probability cost: false: weight × (-log P), true: weight × (-log-odds of P) (clipped to ± maxLogOdds), on the scale of the log-odds object reward: a likely link has a negative cost. With log-odds, the link probability can replace the distance and gap costs */
    public boolean linkCostLogOdds = false;
    /** constant cost of each link (log-odds link cost) */
    public double linkBias = 0;
    /** weight of the cost -log(p) of link events, when the problem provides probabilities */
    public double probabilityWeight = 1;
    /** probabilities are clipped to this minimal value before taking the logarithm */
    public double minProbability = 1e-4;

    // track length (length in frames, gaps included). A track has no split or merge inside: it starts at an object with no previous continuation link (track start, split daughter, merge) and ends at an object with no next continuation link
    /** hard minimal track length (0 = none). Not applied to tracks that start at a start border or end at an end border */
    public int minTrackLength = 0;
    /** hard maximal track length (0 = none). Applied to all tracks */
    public int maxTrackLength = 0;
    /** expected track-length distribution (null = no soft cost) */
    public bacmman.processing.linking.TrackLengthDistribution trackLength;
    /** weight of the soft track-length cost */
    public double trackLengthWeight = 1;
    /** the soft track-length cost of a track is capped to this value */
    public double maxTrackLengthCost = 10;

    // secondary objects (see LinkingProblem#setSecondaryMinQuality): objects below the minimal quality that can only be used in a restricted way
    public enum SecondaryObjects {
        /** a secondary object can only be kept inside a track: linked to a previous and to a next object (fills a gap) */
        GAP_FILL,
        /** a secondary object can only be kept if it is linked to another object (fills a gap or extends a track), see also {@link #continuationBonus} */
        CONTINUATION
    }
    /** use of the secondary objects of the problem by the solver (null: not used, they are not nodes of the problem) */
    public SecondaryObjects secondaryObjects = null;
    /** reward for each link of an object whose quality is below the quality threshold of the problem (low-quality and secondary objects), per linked object: low-quality objects that continue a track are more likely true than isolated ones */
    public double continuationBonus = 0;

    // track-level quality rules
    /** minimal number of high-quality objects (quality ≥ threshold of the problem) per track (0 = no rule) */
    public int minHighQualityObjects = 0;
    /** minimal mean quality of the objects of a track (NaN = no rule) */
    public double minMeanQuality = Double.NaN;
    /** a track cannot start with a low-quality object followed by a gap, nor end with a gap followed by a low-quality object */
    public boolean forbidLowQualityGapExtremities = false;

    /**
     * Sets the weight and the cap of the soft track-length cost in units of the start + end costs, so that the cost applies to long tracks whatever the start / end costs:
     * the weight is scaled so that a track of twice the most likely length costs {@param relativeWeight} × (start cost + end cost) more than two tracks of the most likely length.
     * Thus with a relative weight larger than 1, such a track is split near its middle (splitting also removes a link, whose cost makes splitting easier). Requires {@link #trackLength}, start and end costs to be set
     * @param relativeWeight weight in units of the start + end costs
     * @param relativeMaxCost cap of the track-length cost of a track, in units of the start + end costs
     */
    public ILPCosts setTrackLengthWeightRelativeToStartEnd(double relativeWeight, double relativeMaxCost) {
        if (trackLength == null) return this;
        double unit = startCost + endCost;
        int mode = trackLength.getMode();
        double splitGain = trackLength.cost(2 * mode) - 2 * trackLength.cost(mode); // cost(mode) = 0
        trackLengthWeight = unit <= 0 || splitGain <= 0 ? 0 : relativeWeight * unit / splitGain;
        maxTrackLengthCost = relativeMaxCost * unit;
        return this;
    }

    public boolean hasTrackLevelTerms() {
        return minTrackLength > 1 || maxTrackLength > 0 || (trackLength != null && trackLengthWeight != 0) || minHighQualityObjects > 0 || !Double.isNaN(minMeanQuality) || forbidLowQualityGapExtremities;
    }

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
        c.maxParents = maxParents;
        c.extraParentCost = extraParentCost;
        c.selectObjects = selectObjects;
        c.selectionReward = selectionReward;
        c.qualityWeight = qualityWeight;
        c.objectReward = objectReward;
        c.missedObjectCostRatio = missedObjectCostRatio;
        c.contextBonus = contextBonus;
        c.qualitySlope = qualitySlope;
        c.qualityCenter = qualityCenter;
        c.objectProbabilityWeight = objectProbabilityWeight;
        c.maxLogOdds = maxLogOdds;
        c.probabilityWeight = probabilityWeight;
        c.minProbability = minProbability;
        c.minTrackLength = minTrackLength;
        c.maxTrackLength = maxTrackLength;
        c.trackLength = trackLength;
        c.trackLengthWeight = trackLengthWeight;
        c.maxTrackLengthCost = maxTrackLengthCost;
        c.minHighQualityObjects = minHighQualityObjects;
        c.minMeanQuality = minMeanQuality;
        c.forbidLowQualityGapExtremities = forbidLowQualityGapExtremities;
        c.secondaryObjects = secondaryObjects;
        c.linkProbabilityWeight = linkProbabilityWeight;
        c.linkCostLogOdds = linkCostLogOdds;
        c.linkBias = linkBias;
        c.objectBias = objectBias;
        c.continuationBonus = continuationBonus;
        return c;
    }

    /**
     * @param quality quality (score) of an object
     * @param qualityThreshold quality threshold of the problem (reliability threshold)
     * @return log-odds that the object is true: qualitySlope × (quality - center), the center being {@link #qualityCenter} or, if NaN, the quality threshold
     */
    public double logOdds(double quality, double qualityThreshold) {
        return qualitySlope * (quality - (Double.isNaN(qualityCenter) ? qualityThreshold : qualityCenter));
    }
}
