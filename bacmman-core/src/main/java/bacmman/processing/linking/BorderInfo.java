package bacmman.processing.linking;

import bacmman.data_structure.SegmentedObject;

import java.util.function.Function;

/**
 * Defines which objects are at a temporal border: objects may exist before a start-border object (resp. after an end-border object) that are not part of the problem.
 * Track-length constraints are asymmetric at borders: a track starting at a start border (or ending at an end border) is not penalized for being too short, but it is penalized for being too long.
 * @param <S> graph object type
 */
public interface BorderInfo<S> {
    boolean isStartBorder(S object);
    boolean isEndBorder(S object);

    /**
     * Border defined by the first and last frames of the problem
     */
    static <S extends bacmman.data_structure.GraphObject<S>> BorderInfo<S> frameRange(int minFrame, int maxFrame) {
        return new BorderInfo<S>() {
            @Override public boolean isStartBorder(S object) {return object.getFrame() <= minFrame;}
            @Override public boolean isEndBorder(S object) {return object.getFrame() >= maxFrame;}
        };
    }

    /**
     * Border relative to a parent object class, as in bacmman: an object is a start border if its parent of class {@param borderObjectClassIdx} has no previous object, an end border if it has no next object.
     * @param toSegmentedObject maps a graph object to its segmented object
     * @param borderObjectClassIdx object class of the reference parent (must be a parent of the object class of the objects)
     */
    static <S> BorderInfo<S> parentObjectClass(Function<S, SegmentedObject> toSegmentedObject, int borderObjectClassIdx) {
        Function<S, SegmentedObject> getParent = s -> {
            SegmentedObject o = toSegmentedObject.apply(s);
            if (o == null) return null;
            return o.getParent(borderObjectClassIdx);
        };
        return new BorderInfo<S>() {
            @Override public boolean isStartBorder(S object) {
                SegmentedObject p = getParent.apply(object);
                return p == null || p.getPrevious() == null;
            }
            @Override public boolean isEndBorder(S object) {
                SegmentedObject p = getParent.apply(object);
                return p == null || p.getNext() == null;
            }
        };
    }
}
