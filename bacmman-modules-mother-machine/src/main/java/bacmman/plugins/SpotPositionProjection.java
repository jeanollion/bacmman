package bacmman.plugins;

import bacmman.data_structure.SegmentedObject;
import bacmman.utils.geom.Point;

import java.util.List;

/**
 * Projection of the position of a spot into a neighbouring frame (e.g. along the spine of the bacterium that contains it), used to extract temporal crops of a spot (crops at t-1 and t+1 centred on the projected position)
 */
public interface SpotPositionProjection extends Plugin {
    /**
     * Called once per parent track before {@link #project}
     * @param spotObjectClass object class of the spots
     * @param parentTrack parent track of the spots (parent class of the spots)
     */
    void configure(int spotObjectClass, List<SegmentedObject> parentTrack);

    /**
     * @param spot spot (child of an element of the parent track given to {@link #configure})
     * @param center center of the spot (absolute landmark)
     * @param frameOffset frame offset of the target frame (e.g. -1 or 1)
     * @return projection, or null if the spot cannot be projected (e.g. no bacterium at the target frame)
     */
    Projection project(SegmentedObject spot, Point center, int frameOffset);

    class Projection {
        /** projected center (absolute landmark) */
        public final Point center;
        /** parent of the spot class at the target frame (whose image is cropped) */
        public final SegmentedObject parent;
        /** compartment (e.g. bacterium) containing the projected center at the target frame, used for intensity normalization (null: parent) */
        public final SegmentedObject compartment;

        public Projection(Point center, SegmentedObject parent, SegmentedObject compartment) {
            this.center = center;
            this.parent = parent;
            this.compartment = compartment;
        }
    }
}
