package bacmman.plugins;

import bacmman.data_structure.SegmentedObject;

import java.util.List;
import java.util.Map;

/**
 * Model that gives each spot candidate a calibrated log-odds of being a true spot and, optionally, a vector (embedding) used to compare two spots (e.g. by a light link model)
 */
public interface SpotProbabilityModel extends Plugin {
    /**
     * @param spotObjectClass object class of the spots
     * @param parentTrack parent track (parent class of the spots)
     * @param defaultProjection projection of spot positions into neighbouring frames used by models with temporal inputs when they do not define their own (e.g. the one of the tracker); can be null
     * @return prediction for each spot of the parent track
     */
    Map<SegmentedObject, Prediction> predict(int spotObjectClass, List<SegmentedObject> parentTrack, SpotPositionProjection defaultProjection);

    /**
     * @return dimension of the vectors returned by {@link #predict}, 0 if none
     */
    int vectorDimension();

    class Prediction {
        /** calibrated log-odds of being a true spot */
        public final double logOdds;
        /** vector of the spot (null if none) */
        public final double[] vector;

        public Prediction(double logOdds, double[] vector) {
            this.logOdds = logOdds;
            this.vector = vector;
        }
    }
}
