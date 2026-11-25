/* 
 * Copyright (C) 2018 Jean Ollion
 *
 * This File is part of BACMMAN
 *
 * BACMMAN is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * BACMMAN is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with BACMMAN.  If not, see <http://www.gnu.org/licenses/>.
 */
package bacmman.plugins.plugins.trackers.nested_spot_tracker;

import bacmman.data_structure.Region;
import bacmman.data_structure.SegmentedObject;
import bacmman.processing.bacteria_spine.BacteriaSpineCoord;
import bacmman.processing.bacteria_spine.BacteriaSpineLocalizer;
import bacmman.processing.matching.trackmate.Spot;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 *
 * @author Jean Ollion
 */
public class NestedSpot extends SpotWithQuality<NestedSpot> {
    private final static Logger logger = LoggerFactory.getLogger(NestedSpot.class);
    final protected SegmentedObject parent;
    final protected Region region;
    final protected DistanceComputationParameters distanceParameters;
    final protected Map<SegmentedObject, BacteriaSpineLocalizer> localizerMap;
    final BacteriaSpineCoord spineCoord;
    public NestedSpot(Region region, SegmentedObject parent, Map<SegmentedObject, BacteriaSpineLocalizer> localizerMap, DistanceComputationParameters distanceParameters) {
        this(region, parent, localizerMap, distanceParameters, distanceParameters.euclidean ? null : localizerMap.get(parent).getSpineCoord(region.getCenter())); // euclidean distance: no spine (the parent can be any object, e.g. a microchannel)
    }
    private NestedSpot(Region region, SegmentedObject parent, Map<SegmentedObject, BacteriaSpineLocalizer> localizerMap, DistanceComputationParameters distanceParameters, BacteriaSpineCoord spineCoord) {
        super(region.getCenter().duplicate().multiplyDim(region.getScaleXY(), 0).multiplyDim(region.getScaleXY(), 1).multiplyDim(region.getScaleZ(), 2), 1, 1);
        this.localizerMap = localizerMap;
        this.region = region;
        this.parent = parent;
        this.spineCoord = spineCoord;
        getFeatures().put(Spot.FRAME, (double)parent.getFrame());
        getFeatures().put(Spot.QUALITY, region.getQuality());
        this.distanceParameters=distanceParameters;
    }
    public NestedSpot duplicate() {
        return new NestedSpot(region, parent, localizerMap, distanceParameters, spineCoord);
    }
    @Override
    public boolean isLowQuality() {
        return getFeatures().get(Spot.QUALITY)<distanceParameters.qualityThreshold;
    }
    /** @return square distance between the centers of the two spots (calibrated) */
    double euclideanSquareDistance(NestedSpot s) {
        bacmman.utils.geom.Point a = region.getCenter(), b = s.region.getCenter();
        double sxy = region.getScaleXY(), sz = region.getScaleZ();
        double d2 = 0;
        for (int i = 0; i < Math.min(a.numDimensions(), b.numDimensions()); ++i) {
            double d = (a.get(i) - b.get(i)) * (i < 2 ? sxy : sz);
            d2 += d * d;
        }
        return d2;
    }
    @Override 
    public SegmentedObject parent() {
        return this.parent;
    }
    public Region getRegion() {
        return region;
    }
    @Override
    public double squareDistanceTo( final NestedSpot s ) {
        if (s != null) {
            if (this.getFrame()>s.getFrame()) return s.squareDistanceTo(this);
            if (!distanceParameters.includeLQ && (isLowQuality() || s.isLowQuality())) return Double.POSITIVE_INFINITY;
            if (s.getFrame()- getFrame()>distanceParameters.maxFrameDiff) return Double.POSITIVE_INFINITY;
            if (s.getFrame()==getFrame() && parent!=s.parent && !distanceParameters.euclidean) return Double.POSITIVE_INFINITY; // two different bacteria at same frame: not in same lineage
            if (distanceParameters.euclidean) { // distance between the centers, within the parent track (no bacteria needed)
                double d2 = euclideanSquareDistance(s);
                d2 += distanceParameters.getSquareDistancePenalty(d2, this, s);
                return Double.isNaN(d2) ? Double.POSITIVE_INFINITY : d2;
            }
            //logger.debug("get distance: F{}->{}", frame(), ss.frame());
            double distSq = BacteriaSpineLocalizer.distanceSq(region.getCenter(), spineCoord, s.region.getCenter(), s.spineCoord, parent, s.parent, distanceParameters.distanceMode, distanceParameters.projectionType, distanceParameters.projectOnSameSides, localizerMap, false);
            //logger.debug("dist F{}-{}->F{}-{} = {} penalty = {}, spine coords: {} & {} centers: {} & {}", frame(), region.getLabel()-1, s.frame(), s.region.getLabel()-1, Math.sqrt(distSq), Math.sqrt(distanceParameters.getSquareDistancePenalty(distSq, this, s)), spineCoord.coords, s.spineCoord.coords, getRegion().getCenter(), s.getRegion().getCenter());
            if (Double.isNaN(distSq) || Double.isInfinite(distSq)) return Double.POSITIVE_INFINITY; // not in the same lineage
            distSq+=distanceParameters.getSquareDistancePenalty(distSq, this, s);
            return Double.isNaN(distSq) ? Double.POSITIVE_INFINITY : distSq; // NaN would pass the linking cost threshold
        } else return super.squareDistanceTo(s);
    }
}
