package bacmman.data_structure.review;

import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.SegmentedObjectUtils;
import bacmman.measurement.BasicMeasurements;
import bacmman.plugins.AnnotationReviewProvider;
import bacmman.plugins.plugins.segmenters.SimpleThresholder;
import bacmman.processing.optimization.LogisticModel;

import java.util.*;

/**
 * Test segmenter (threshold 10) that gives review probabilities: objects from their mean intensity (true above 50), links (consecutive frames) from the distance between their centers (true below 5)
 */
public class ReviewTestSegmenter extends SimpleThresholder implements AnnotationReviewProvider {
    public ReviewTestSegmenter() {
        super(10);
    }

    @Override
    public Map<SegmentedObject, double[]> objectFeatures(int objectClassIdx, List<SegmentedObject> parentTrack) {
        Map<SegmentedObject, double[]> res = new HashMap<>();
        SegmentedObjectUtils.getAllChildrenAsStream(parentTrack.stream(), objectClassIdx).forEach(o -> res.put(o, new double[]{BasicMeasurements.getMeanValue(o.getRegion(), o.getParent().getRawImage(objectClassIdx))}));
        return res;
    }

    @Override
    public Model objectModel() {
        return x -> 1 / (1 + Math.exp(-(x[0] - 50) / 5));
    }

    @Override
    public Model fitObjectModel(List<double[]> X, List<Boolean> y) {
        return LogisticModel.fit(new String[]{"intensity"}, X, y, 1)::probability;
    }

    @Override
    public List<Object[]> linkFeatures(int objectClassIdx, List<SegmentedObject> parentTrack) {
        List<Object[]> res = new ArrayList<>();
        for (int i = 0; i + 1 < parentTrack.size(); ++i) {
            List<SegmentedObject> a = parentTrack.get(i).getChildren(objectClassIdx).collect(java.util.stream.Collectors.toList()), b = parentTrack.get(i + 1).getChildren(objectClassIdx).collect(java.util.stream.Collectors.toList());
            for (SegmentedObject oa : a) for (SegmentedObject ob : b) res.add(new Object[]{oa, ob, new double[]{oa.getRegion().getGeomCenter(false).dist(ob.getRegion().getGeomCenter(false))}});
        }
        return res;
    }

    @Override
    public Model linkModel() {
        return x -> 1 / (1 + Math.exp(x[0] - 5));
    }

    @Override
    public Model fitLinkModel(List<double[]> X, List<Boolean> y) {
        return LogisticModel.fit(new String[]{"distance"}, X, y, 1)::probability;
    }
}
