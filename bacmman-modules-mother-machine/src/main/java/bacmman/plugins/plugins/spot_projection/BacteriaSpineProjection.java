package bacmman.plugins.plugins.spot_projection;

import bacmman.configuration.parameters.EnumChoiceParameter;
import bacmman.configuration.parameters.ObjectClassParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.data_structure.Region;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.SegmentedObjectUtils;
import bacmman.plugins.Hint;
import bacmman.plugins.SpotPositionProjection;
import bacmman.processing.bacteria_spine.BacteriaSpineCoord;
import bacmman.processing.bacteria_spine.BacteriaSpineFactory;
import bacmman.processing.bacteria_spine.BacteriaSpineLocalizer;
import bacmman.utils.geom.Point;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Projection of a spot position along the spine of the bacterium that contains it into the bacterium of the previous / next frame of the same lineage (taking divisions into account), as done by NestedSpotTracker for distances
 */
public class BacteriaSpineProjection implements SpotPositionProjection, Hint {
    ObjectClassParameter compartment = new ObjectClassParameter("Bacteria", -1, false, false).setHint("Object class of the bacteria that contain the spots");
    EnumChoiceParameter<BacteriaSpineLocalizer.PROJECTION> projectionType = new EnumChoiceParameter<>(BacteriaSpineLocalizer.PROJECTION_NAME, BacteriaSpineLocalizer.PROJECTION.values(), BacteriaSpineLocalizer.PROJECTION.PROPORTIONAL).setHint(BacteriaSpineLocalizer.PROJECTION_HINT);
    EnumChoiceParameter<BacteriaSpineLocalizer.COORDINATES_3D> coordinates3D = BacteriaSpineLocalizer.getCoordinates3DParameter("3D Coordinate System", false);

    int spotOC = -1;
    final Map<SegmentedObject, BacteriaSpineLocalizer> localizers = new ConcurrentHashMap<>();
    final Map<SegmentedObject, Boolean> invalid = new ConcurrentHashMap<>();

    public BacteriaSpineProjection() {}

    public BacteriaSpineProjection(int compartmentObjectClass, BacteriaSpineLocalizer.PROJECTION projection, BacteriaSpineLocalizer.COORDINATES_3D coordinates3D) {
        this.compartment.setSelectedClassIdx(compartmentObjectClass);
        this.projectionType.setSelectedEnum(projection);
        this.coordinates3D.setSelectedEnum(coordinates3D);
    }

    @Override
    public void configure(int spotObjectClass, List<SegmentedObject> parentTrack) {
        this.spotOC = spotObjectClass;
        localizers.clear();
        invalid.clear();
    }

    BacteriaSpineLocalizer localizer(SegmentedObject b) {
        if (invalid.containsKey(b)) return null;
        BacteriaSpineLocalizer l = localizers.get(b);
        if (l != null) return l;
        try {
            l = new BacteriaSpineLocalizer(b.getRegion(), coordinates3D.getSelectedEnum());
            localizers.put(b, l);
            return l;
        } catch (BacteriaSpineFactory.InvalidObjectException | RuntimeException e) {
            invalid.put(b, true);
            return null;
        }
    }

    /** map view of the localizer cache (computed on demand), as required by {@link BacteriaSpineLocalizer} static methods */
    final Map<SegmentedObject, BacteriaSpineLocalizer> localizerMap = new java.util.AbstractMap<SegmentedObject, BacteriaSpineLocalizer>() {
        @Override
        public BacteriaSpineLocalizer get(Object key) {
            return key instanceof SegmentedObject ? localizer((SegmentedObject) key) : null;
        }
        @Override
        public java.util.Set<Entry<SegmentedObject, BacteriaSpineLocalizer>> entrySet() {
            return localizers.entrySet();
        }
    };

    public static SegmentedObject containingCompartment(SegmentedObject parent, Point center, Region spotRegion, int compartmentIdx) {
        if (parent == null) return null;
        List<SegmentedObject> bacteria = parent.getChildren(compartmentIdx).collect(Collectors.toList());
        if (bacteria.isEmpty()) return null;
        if (spotRegion != null) {
            SegmentedObject c = SegmentedObjectUtils.getContainer(spotRegion, bacteria.stream(), null);
            if (c != null) return c;
        }
        for (SegmentedObject b : bacteria) if (b.getRegion().contains(center)) return b;
        return bacteria.stream().min(Comparator.comparingDouble(b -> b.getRegion().getGeomCenter(false).distSq(center))).get();
    }

    @Override
    public Projection project(SegmentedObject spot, Point center, int frameOffset) {
        int bIdx = compartment.getSelectedClassIdx();
        SegmentedObject parent = spot.getParent();
        SegmentedObject b = containingCompartment(parent, center, spot.getRegion(), bIdx);
        if (b == null || localizer(b) == null) return null;
        BacteriaSpineLocalizer.PROJECTION proj = projectionType.getSelectedEnum();
        int parentOC = parent.getStructureIdx();
        if (frameOffset > 0) {
            SegmentedObject nextParent = parent.getNext();
            if (nextParent == null) return null;
            int target = spot.getFrame() + frameOffset;
            // bacteria of the target frame in the lineage of b
            List<SegmentedObject> dest = nextParent.getChildren(bIdx).filter(d -> d.getFrame() == target && isDescendant(d, b)).collect(Collectors.toList());
            if (dest.isEmpty()) return null;
            BacteriaSpineCoord coord = localizer(b).getSpineCoord(center);
            if (coord == null) return null;
            SegmentedObject best = null;
            BacteriaSpineCoord bestCoord = null;
            double bestOut = Double.POSITIVE_INFINITY;
            for (SegmentedObject d : dest) {
                BacteriaSpineCoord dc = BacteriaSpineLocalizer.transport(coord, b, d, proj, localizerMap, false);
                if (dc == null) continue;
                double cc = dc.curvilinearCoord(false), l = dc.spineLength();
                double out = cc < 0 ? -cc : (cc > l ? cc - l : 0); // distance outside the spine
                if (out < bestOut) {
                    bestOut = out;
                    best = d;
                    bestCoord = dc;
                }
            }
            if (best == null) return null;
            Point p = localizer(best).project(bestCoord, BacteriaSpineLocalizer.PROJECTION.IDENTITY);
            if (p == null) return null;
            return new Projection(p, best.getParent(parentOC), best);
        } else if (frameOffset < 0) {
            SegmentedObject prev = b.getPrevious();
            if (prev == null || prev.getFrame() != spot.getFrame() + frameOffset || localizer(prev) == null) return null;
            BacteriaSpineCoord coord = localizer(b).getSpineCoord(center);
            if (coord == null) return null;
            BacteriaSpineCoord pc = BacteriaSpineLocalizer.transportBackward(coord, b, prev, proj, localizerMap, false);
            if (pc == null) return null;
            Point p = localizer(prev).project(pc, BacteriaSpineLocalizer.PROJECTION.IDENTITY);
            if (p == null) return null;
            return new Projection(p, prev.getParent(parentOC), prev);
        } else return new Projection(center, parent, b);
    }

    static boolean isDescendant(SegmentedObject d, SegmentedObject b) {
        SegmentedObject p = d.getPrevious();
        while (p != null && p.getFrame() > b.getFrame()) p = p.getPrevious();
        return p == b;
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{compartment, projectionType, coordinates3D};
    }

    @Override
    public String getHintText() {
        return "Projects the position of a spot into the previous / next frame along the spine of the bacterium that contains it (curvilinear coordinate carried along the lineage, see the <em>"+BacteriaSpineLocalizer.PROJECTION_NAME+"</em> of NestedSpotTracker). At a division, the daughter cell that contains the projected coordinate is chosen";
    }
}
