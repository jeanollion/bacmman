package bacmman.processing.tracking_evaluation;

import bacmman.data_structure.GraphObject;
import bacmman.data_structure.Region;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.SegmentedObjectEditor;
import bacmman.processing.matching.ObjectGraph;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Read-only view of a graph of objects (with or without links), used to compare a result with a ground truth.
 * Only objects of the view are considered: links to objects outside the view are ignored.
 * @param <O> object type
 */
public interface TrackGraphView<O> {
    /**
     * @return objects of the view, by frame
     */
    Map<Integer, ? extends Collection<O>> objectsByFrame();

    /**
     * @return objects linked to {@param object} at earlier frames (links across gaps included)
     */
    Stream<O> previous(O object);

    /**
     * @return objects linked to {@param object} at later frames (links across gaps included)
     */
    Stream<O> next(O object);

    int frame(O object);

    Region region(O object);

    default Stream<O> objects() {
        return objectsByFrame().values().stream().flatMap(Collection::stream);
    }

    /**
     * View on segmented objects, with links as stored in the objects ({@link SegmentedObjectEditor#getPrevious} / {@link SegmentedObjectEditor#getNext})
     * @param objectsByFrame objects of the view
     * @param withLinks false: links are ignored (segmentation only)
     */
    static TrackGraphView<SegmentedObject> ofSegmentedObjects(Map<Integer, ? extends Collection<SegmentedObject>> objectsByFrame, boolean withLinks) {
        Set<SegmentedObject> all = objectsByFrame.values().stream().flatMap(Collection::stream).collect(Collectors.toSet());
        return new TrackGraphView<SegmentedObject>() {
            @Override public Map<Integer, ? extends Collection<SegmentedObject>> objectsByFrame() {return objectsByFrame;}
            @Override public Stream<SegmentedObject> previous(SegmentedObject o) {
                if (!withLinks) return Stream.empty();
                return SegmentedObjectEditor.getPrevious(o).filter(all::contains);
            }
            @Override public Stream<SegmentedObject> next(SegmentedObject o) {
                if (!withLinks) return Stream.empty();
                return SegmentedObjectEditor.getNext(o).filter(all::contains);
            }
            @Override public int frame(SegmentedObject o) {return o.getFrame();}
            @Override public Region region(SegmentedObject o) {return o.getRegion();}
        };
    }

    /**
     * View on the result of a linker (before links are written into segmented objects)
     * @param graph result of the linker
     * @param objects objects of the view (e.g. objects selected by the linker)
     */
    static <S extends GraphObject<S>> TrackGraphView<S> ofObjectGraph(ObjectGraph<S> graph, Collection<S> objects) {
        Map<Integer, List<S>> byFrame = objects.stream().collect(Collectors.groupingBy(GraphObject::getFrame));
        Set<S> all = new HashSet<>(objects);
        Function<S, Region> getRegion = graph.graphObjectMapper::getRegion;
        return new TrackGraphView<S>() {
            @Override public Map<Integer, ? extends Collection<S>> objectsByFrame() {return byFrame;}
            @Override public Stream<S> previous(S o) {return graph.getAllPreviousAsStream(o).filter(all::contains);}
            @Override public Stream<S> next(S o) {return graph.getAllNextsAsStream(o).filter(all::contains);}
            @Override public int frame(S o) {return o.getFrame();}
            @Override public Region region(S o) {return getRegion.apply(o);}
        };
    }
}
