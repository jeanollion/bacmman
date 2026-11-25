package bacmman.plugins;

import bacmman.data_structure.GraphObject;
import bacmman.processing.linking.LinkingProblem;
import bacmman.processing.matching.ObjectGraph;

import java.util.EnumSet;

/**
 * Solver of a {@link LinkingProblem}: selects links (and possibly objects) among the candidates.
 * The result is an {@link ObjectGraph} that shares the mapper of the problem, so that links can be written with {@link ObjectGraph#setTrackLinks}.
 * Solvers that select objects may discard some of them: use {@link LinkingResult#isSelected} to know which objects were kept.
 */
public interface Linker extends Plugin {
    enum FEATURE {
        /** links across frame gaps */
        GAPS,
        /** splits and merges */
        SPLIT_MERGE,
        /** selection of objects (objects can be discarded by the solver) */
        OBJECT_SELECTION,
        /** soft and hard track-length constraints */
        TRACK_LENGTH,
        /** costs from link-event probabilities */
        EVENT_PROBABILITIES,
        /** track-level quality rules */
        TRACK_QUALITY_RULES,
        /** pinned links */
        PINNED_LINKS,
        /** secondary objects of the problem (see {@link bacmman.processing.linking.LinkingProblem#setSecondaryMinQuality}): the solver decides which ones are kept (others are discarded) */
        SECONDARY_OBJECTS
    }

    /**
     * @return the object selection of this linker (which objects are kept, from which score), null if it does not select objects. The tracker computes the scores (and the link probabilities, with a link model) accordingly
     */
    default bacmman.processing.linking.ObjectSelection getObjectSelection() {
        return null;
    }

    /**
     * @return features of a {@link LinkingProblem} that this solver takes into account. Other features are ignored
     */
    EnumSet<FEATURE> supportedFeatures();

    /**
     * Applies the linking parameters of this plugin (maximal distances, maximal gap, splits / merges, quality threshold...) to the problem. Distances of the plugin parameters are multiplied by {@link LinkingProblem#getDistanceUnit()}.
     * Called by trackers that use this plugin; problems built programmatically can be fully specified instead
     */
    default <S extends GraphObject<S>> void configure(LinkingProblem<S> problem) {}

    /**
     * Solves the problem as specified (see {@link #configure})
     */
    <S extends GraphObject<S>> LinkingResult<S> link(LinkingProblem<S> problem);

    class LinkingResult<S extends GraphObject<S>> {
        public final ObjectGraph<S> graph;
        final java.util.function.Predicate<S> selected;

        public LinkingResult(ObjectGraph<S> graph, java.util.function.Predicate<S> selected) {
            this.graph = graph;
            this.selected = selected;
        }

        /**
         * @return whether {@param object} is kept in the solution (a solver without object selection keeps all objects)
         */
        public boolean isSelected(S object) {
            return selected == null || selected.test(object);
        }
    }
}
