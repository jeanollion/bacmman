package bacmman.plugins;

import bacmman.processing.optimization.LogisticModel;
import bacmman.processing.optimization.ModelFitting;

/**
 * Plugin whose stored models (see {@link AnnotationReviewProvider#objectModelParameterName()}) can be fitted on default dataset distributed with the plugin (e.g. features of curated objects of reference datasets, computed with a superset of the feature settings), without curated data of the user. Available only if the default dataset contains the features of the current settings
 */
public interface DefaultDataset {
    /**
     * @return null if the model of {@param task} can be fitted on the default dataset with the current settings, otherwise the reason why it cannot (e.g. features of the settings missing from the default dataset)
     */
    String defaultDatasetStatus(ModelFitting.TASK task);

    /**
     * @return the model of {@param task} fitted on the default dataset, with the features of the current settings
     * @throws IllegalArgumentException if it cannot be fitted (see {@link #defaultDatasetStatus})
     */
    LogisticModel fitOnDefaultDataset(ModelFitting.TASK task);
}
