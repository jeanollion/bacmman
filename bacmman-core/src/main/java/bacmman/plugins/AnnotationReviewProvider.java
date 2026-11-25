package bacmman.plugins;

import bacmman.data_structure.SegmentedObject;

import java.util.List;
import java.util.Map;

/**
 * Plugin of a processing pipeline (e.g. a tracker that segments) that gives probabilities used to review curated data: curated objects or links that the model of the plugin finds unlikely may be wrongly annotated, and objects or links it finds very likely but that are not annotated may be missing (see {@link bacmman.processing.optimization.AnnotationReview}).
 * <ul>
 *     <li>Segmentation: probability that a candidate object (result of the segmentation, with all candidates kept, see {@link #configureForReview()}) is a true object</li>
 *     <li>Tracking: probability that a candidate link between two candidate objects is a true link</li>
 * </ul>
 * Each probability is given by a model of features of the candidates: the current model of the plugin, or models fitted on parts of the curated data ({@link #fitObjectModel} / {@link #fitLinkModel}), so that each curated object is scored by a model that was not trained on it (cross-validation).
 */
public interface AnnotationReviewProvider {
    interface Model {
        /** @return probability (between 0 and 1) given the features {@param features} */
        double probability(double[] features);
    }

    /**
     * Called on the plugin of a copy of the pipeline before the candidates are segmented: the segmentation should keep all candidate objects (e.g. no minimal quality), so that curated objects can be matched to candidates, and very likely candidates that are not curated can be found
     */
    default void configureForReview() {}

    /**
     * @param parentTrack track of parents whose children of class {@param objectClassIdx} are the candidate objects
     * @return features of each candidate object for the segmentation model; null if this plugin does not review the segmentation
     */
    Map<SegmentedObject, double[]> objectFeatures(int objectClassIdx, List<SegmentedObject> parentTrack);

    /** @return current segmentation model of the plugin; null: no model (a model is then fitted on all curated data) */
    Model objectModel();

    /**
     * @param y whether each candidate (features {@param X}) is a curated object
     * @return model fitted on these data, null if the model cannot be fitted
     */
    Model fitObjectModel(List<double[]> X, List<Boolean> y);

    /**
     * @param parentTrack track of parents whose children of class {@param objectClassIdx} are the candidate objects
     * @return candidate links between candidate objects: {source object, target object, features} (the target object is at a later frame); null if this plugin does not review the tracking
     */
    List<Object[]> linkFeatures(int objectClassIdx, List<SegmentedObject> parentTrack);

    /** @return current link model of the plugin; null: no model (a model is then fitted on all curated data) */
    Model linkModel();

    /**
     * @param y whether each candidate link (features {@param X}) is a curated link
     * @return model fitted on these data, null if the model cannot be fitted
     */
    Model fitLinkModel(List<double[]> X, List<Boolean> y);

    /**
     * @return names of the reviewed tasks with the model used (for messages), e.g. "segmentation: spot probability model"
     */
    default String describeReview() {
        return getClass().getSimpleName();
    }

    // ---------- fitting of stored models (see bacmman.processing.optimization.ModelFitting) ----------

    /**
     * @return name of the parameter group of this plugin (see {@link bacmman.processing.optimization.LogisticModelParameter}) that stores the logistic model of the object features ({@link #objectFeatures}), null if the object model is not a stored logistic model. The group is searched among the active parameters of this plugin
     */
    default String objectModelParameterName() {
        return null;
    }

    /** @return name of the parameter group of this plugin that stores the logistic model of the link features ({@link #linkFeatures}), null if none */
    default String linkModelParameterName() {
        return null;
    }

    /** @return names of the object features (see {@link #objectFeatures}) of the stored object model */
    default String[] objectModelFeatureNames() {
        return null;
    }

    /** @return names of the link features (see {@link #linkFeatures}) of the stored link model */
    default String[] linkModelFeatureNames() {
        return null;
    }

    /** @return settings of the computation of the object features that are not given by their names (stored with the fitted model, see {@link bacmman.processing.optimization.LogisticModelParameter#getSettings()}), null: none */
    default String objectFeatureSettings() {
        return null;
    }
}
