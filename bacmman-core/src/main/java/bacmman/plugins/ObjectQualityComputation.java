package bacmman.plugins;

import bacmman.data_structure.SegmentedObject;

import java.util.List;
import java.util.function.Function;

/**
 * Computes the quality of objects (stored as the quality of their region), e.g. used by an object selection (see {@link bacmman.processing.linking.ObjectSelection}) instead of the quality given by the segmenter
 */
public interface ObjectQualityComputation extends Plugin {
    /**
     * @param parentTrack parent track of the objects
     * @param objectClassIdx object class of the objects
     * @param normalizationObject object used to normalize the intensity of each object (e.g. the bacterium that contains a spot), null if none
     * @return number of objects whose quality was computed
     */
    int computeQuality(List<SegmentedObject> parentTrack, int objectClassIdx, Function<SegmentedObject, SegmentedObject> normalizationObject);
}
