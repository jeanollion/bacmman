package bacmman.processing.linking;

/**
 * Optional source of link-event probabilities for each object, e.g. the link multiplicity predicted by DiSTNet2D.
 * When a {@link LinkingProblem} has no provider, solvers must not add any term that depends on these probabilities.
 * @param <S> graph object type
 */
public interface EventProbabilityProvider<S> {
    enum EVENT {
        /** no link in this direction (track start when backward, track end when forward) */
        NONE,
        /** exactly one link in this direction, with a given frame gap */
        SINGLE,
        /** two links or more in this direction (merge when backward, split when forward) */
        MULTIPLE
    }

    /**
     * @param object object
     * @param forward true: links to next frames; false: links to previous frames
     * @param event event type
     * @param frameDiff only used for {@link EVENT#SINGLE}: frame difference of the link (1 = successive frames)
     * @return probability in [0, 1], or NaN if not available for this object / event
     */
    double probability(S object, boolean forward, EVENT event, int frameDiff);

    /**
     * @return largest frame difference for which {@link EVENT#SINGLE} probabilities are available
     */
    int maxFrameDiff();
}
