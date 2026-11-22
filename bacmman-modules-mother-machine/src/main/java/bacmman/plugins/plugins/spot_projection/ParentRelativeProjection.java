package bacmman.plugins.plugins.spot_projection;

import bacmman.configuration.parameters.Parameter;
import bacmman.data_structure.SegmentedObject;
import bacmman.plugins.Hint;
import bacmman.plugins.SpotPositionProjection;
import bacmman.utils.geom.Point;

import java.util.List;

/**
 * Projection of a spot position into the previous / next element of its parent track, at the same position relative to the parent (no compartment: the intensity normalization uses the parent)
 */
public class ParentRelativeProjection implements SpotPositionProjection, Hint {
    @Override
    public void configure(int spotObjectClass, List<SegmentedObject> parentTrack) { }

    @Override
    public Projection project(SegmentedObject spot, Point center, int frameOffset) {
        SegmentedObject parent = spot.getParent();
        SegmentedObject target = parent;
        int f = spot.getFrame() + frameOffset;
        while (target != null && target.getFrame() != f) target = frameOffset > 0 ? target.getNext() : target.getPrevious();
        if (target == null) return null;
        Point p = center.duplicate();
        p.translate(target.getBounds().xMin() - parent.getBounds().xMin(), target.getBounds().yMin() - parent.getBounds().yMin(), 0);
        return new Projection(p, target, null);
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[0];
    }

    @Override
    public String getHintText() {
        return "Same position relative to the parent object, in the previous / next element of the parent track";
    }
}
