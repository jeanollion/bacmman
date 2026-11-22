package bacmman.plugins;

/**
 * Plugin that can use a calibration of object qualities, estimated on curated data: the probability that an object is a true (curated) object is modelled as logistic in its quality, P = 1 / (1 + exp(-slope × (quality - q50))). See {@link bacmman.processing.optimization.QualityCalibration}
 */
public interface QualityCalibrated {
    /**
     * @param q50 quality at which an object is as likely true as false
     * @param slope log-odds per unit of quality
     */
    void setQualityCalibration(double q50, double slope);

    /**
     * @param ratio cost of a missed true object relative to the cost of a kept false object, given by the optimization objective (e.g. 10 with the Cell Tracking Challenge weights)
     */
    default void setMissedObjectCostRatio(double ratio) {}
}
