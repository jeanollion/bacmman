package bacmman.plugins;

import java.nio.file.Path;

/**
 * Plugin that can store intermediate results on disk (e.g. maps predicted by a neural network) so that, during a parameter optimization, they are computed once per parent track instead of once per evaluation
 */
public interface OptimizationCacheUser {
    /**
     * File created in the cache directory when the cache may contain parent tracks of several datasets (e.g. curated data from other datasets with the same position names): results are then stored in one sub-folder per dataset
     */
    String PER_DATASET_MARKER = ".per_dataset";

    /**
     * Sets {@param directory} as cache directory, for the duration of an optimization (the directory is deleted when it ends), unless the plugin already uses a cache directory set by the user
     * @return whether the directory is used
     */
    boolean setOptimizationCacheDirectory(Path directory);
}
