package bacmman.data_structure.review;

import bacmman.configuration.parameters.BoundedNumberParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.data_structure.RegionPopulation;
import bacmman.data_structure.SegmentedObject;
import bacmman.image.Image;
import bacmman.plugins.Optimizable;
import bacmman.plugins.Segmenter;
import bacmman.plugins.plugins.segmenters.SimpleThresholder;
import bacmman.plugins.plugins.thresholders.ConstantValue;
import bacmman.processing.optimization.OptimizationHint;
import bacmman.processing.optimization.PreFilterCache;

import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Test segmenter: threshold (optimizable, segmentation stage); records the directories of the optimization run where it could cache intermediate results ({@link PreFilterCache#pluginDirectory}), as DiSTNet2D does with its predictions
 */
public class CacheTestSegmenter implements Segmenter, Optimizable {
    public static final Set<Path> CACHE_DIRECTORIES = ConcurrentHashMap.newKeySet();
    BoundedNumberParameter threshold = new BoundedNumberParameter("Threshold", 1, 10, 0, 200).setEmphasized(true); // main parameter: selected by default

    @Override
    public RegionPopulation runSegmenter(Image input, int objectClassIdx, SegmentedObject parent) {
        Path dir = PreFilterCache.pluginDirectory(Collections.singletonList(parent.getTrackHead()), "CacheTest");
        if (dir != null) CACHE_DIRECTORIES.add(dir);
        return SimpleThresholder.run(input, new ConstantValue(threshold.getDoubleValue()), parent, true, false);
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{threshold};
    }

    @Override
    public List<OptimizationHint> getOptimizationHints() {
        return Collections.singletonList(OptimizationHint.of(threshold).range(5, 90).stage(OptimizationHint.STAGE.SEGMENTATION).selectedByDefault(true));
    }
}
