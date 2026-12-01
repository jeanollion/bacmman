package bacmman.data_structure.review;

import bacmman.configuration.parameters.BoundedNumberParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.TextParameter;
import bacmman.data_structure.RegionPopulation;
import bacmman.data_structure.SegmentedObject;
import bacmman.image.Image;
import bacmman.plugins.OptimizationCacheUser;
import bacmman.plugins.Optimizable;
import bacmman.plugins.Segmenter;
import bacmman.plugins.plugins.segmenters.SimpleThresholder;
import bacmman.plugins.plugins.thresholders.ConstantValue;
import bacmman.processing.optimization.OptimizationHint;

import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Test segmenter: threshold (optimizable, segmentation stage) and a cache directory set by the optimization ({@link OptimizationCacheUser}); records the cache directories it was run with
 */
public class CacheTestSegmenter implements Segmenter, Optimizable, OptimizationCacheUser {
    public static final Set<String> CACHE_DIRECTORIES = ConcurrentHashMap.newKeySet();
    BoundedNumberParameter threshold = new BoundedNumberParameter("Threshold", 1, 10, 0, 200);
    TextParameter cache = new TextParameter("Cache", "", true, true);

    public CacheTestSegmenter() {}

    public CacheTestSegmenter(String cacheDirectory) {
        cache.setValue(cacheDirectory);
    }

    @Override
    public RegionPopulation runSegmenter(Image input, int objectClassIdx, SegmentedObject parent) {
        if (!cache.getValue().isEmpty()) CACHE_DIRECTORIES.add(cache.getValue());
        return SimpleThresholder.run(input, new ConstantValue(threshold.getDoubleValue()), parent, true, false);
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{threshold, cache};
    }

    @Override
    public List<OptimizationHint> getOptimizationHints() {
        return Collections.singletonList(OptimizationHint.of(threshold).range(5, 90).stage(OptimizationHint.STAGE.SEGMENTATION).selectedByDefault(true));
    }

    @Override
    public boolean setOptimizationCacheDirectory(Path directory) {
        if (!cache.getValue().isEmpty()) return false;
        cache.setValue(directory.toString());
        return true;
    }
}
