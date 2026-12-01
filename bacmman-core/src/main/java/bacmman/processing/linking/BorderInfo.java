package bacmman.processing.linking;

import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.SegmentedObjectEditor;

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
     * Border relative to a parent object class, as in bacmman: an object is a start border if its parent of class {@param borderObjectClassIdx} has no previous object, an end border if it has no next object (divisions and merges included, see {@link #parentEdges}).
     * @param toSegmentedObject maps a graph object to its segmented object
     * @param borderObjectClassIdx object class of the reference parent (must be a parent of the object class of the objects)
     */
    static <S> BorderInfo<S> parentObjectClass(Function<S, SegmentedObject> toSegmentedObject, int borderObjectClassIdx) {
        return parentEdges(s -> {
            SegmentedObject o = toSegmentedObject.apply(s);
            return o == null ? null : o.getParent(borderObjectClassIdx);
        });
    }

    /**
     * Border defined by the objects of class {@param objectClassIdx} that contain the objects: an object is a start border if its container has no previous object, an end border if it has no next object (divisions and merges included, see {@link #parentEdges}). The container is the parent of this class if it is a parent class of the objects, otherwise the object of this class (child of the first common parent class) that overlaps the object the most, or the closest one (distance between centers) if none overlaps it
     * @param toSegmentedObject maps a graph object to its segmented object
     */
    static <S> BorderInfo<S> containerObjectClass(Function<S, SegmentedObject> toSegmentedObject, int objectClassIdx) {
        java.util.Map<SegmentedObject, SegmentedObject> cache = new java.util.concurrent.ConcurrentHashMap<>();
        return parentEdges(s -> {
            SegmentedObject o = toSegmentedObject.apply(s);
            if (o == null) return null;
            SegmentedObject c = cache.computeIfAbsent(o, oo -> {
                bacmman.data_structure.ExperimentStructure xs = oo.getExperimentStructure();
                if (xs == null) return oo;
                if (xs.isChildOf(objectClassIdx, oo.getStructureIdx())) return oo.getParent(objectClassIdx);
                int common = xs.getFirstCommonParentObjectClassIdx(oo.getStructureIdx(), objectClassIdx);
                SegmentedObject p = oo.getParent(common);
                if (p == null) return oo;
                java.util.List<SegmentedObject> candidates = p.getChildren(objectClassIdx).collect(java.util.stream.Collectors.toList());
                if (candidates.isEmpty()) return oo;
                SegmentedObject container = bacmman.data_structure.SegmentedObjectUtils.getContainer(oo.getRegion(), candidates.stream(), null);
                if (container != null) return container;
                bacmman.utils.geom.Point center = oo.getRegion().getCenterOrGeomCenter();
                return candidates.stream().min(java.util.Comparator.comparingDouble(b -> b.getRegion().getCenterOrGeomCenter().distSq(center))).get();
            });
            return c == o ? null : c; // no container: border
        });
    }

    /**
     * Border defined by edges of a reference parent object (e.g. the bacterium containing a spot): an object is a start border if its reference parent has no previous object, an end border if it has no next object (or if it has no reference parent). Previous / next objects include divisions and merges ({@link SegmentedObjectEditor#getPrevious}, {@link SegmentedObjectEditor#getNext}): a dividing bacterium is not an edge
     * @param getReferenceParent reference parent of a graph object
     */
    static <S> BorderInfo<S> parentEdges(Function<S, SegmentedObject> getReferenceParent) {
        return new BorderInfo<S>() {
            @Override public boolean isStartBorder(S object) {
                SegmentedObject p = getReferenceParent.apply(object);
                return p == null || !SegmentedObjectEditor.getPrevious(p).findAny().isPresent();
            }
            @Override public boolean isEndBorder(S object) {
                SegmentedObject p = getReferenceParent.apply(object);
                return p == null || !SegmentedObjectEditor.getNext(p).findAny().isPresent();
            }
        };
    }

    /**
     * @return border if the object is a border for at least one of {@param borders}
     */
    @SafeVarargs
    static <S> BorderInfo<S> or(BorderInfo<S>... borders) {
        return new BorderInfo<S>() {
            @Override public boolean isStartBorder(S object) {
                for (BorderInfo<S> b : borders) if (b.isStartBorder(object)) return true;
                return false;
            }
            @Override public boolean isEndBorder(S object) {
                for (BorderInfo<S> b : borders) if (b.isEndBorder(object)) return true;
                return false;
            }
        };
    }

    /**
     * No object is at a border
     */
    static <S> BorderInfo<S> none() {
        return new BorderInfo<S>() {
            @Override public boolean isStartBorder(S object) {return false;}
            @Override public boolean isEndBorder(S object) {return false;}
        };
    }
}
