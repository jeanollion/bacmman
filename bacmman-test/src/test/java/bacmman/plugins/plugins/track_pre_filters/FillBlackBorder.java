package bacmman.plugins.plugins.track_pre_filters;

import bacmman.configuration.parameters.Parameter;
import bacmman.data_structure.SegmentedObjectImageMap;
import bacmman.image.Image;
import bacmman.plugins.ProcessingPipeline;
import bacmman.plugins.TrackPreFilter;

/**
 * Test only (benchmarks): acquisition artefact of some curated images (a black line along an image edge, e.g. the first column of New-04_sub10_00), absent from future data. Border columns / rows (at most {@link #MAX_WIDTH} deep) whose pixels are all 0 are replaced by the nearest column / row that is not, so that the image edge is the real edge of the field of view.
 */
public class FillBlackBorder implements TrackPreFilter {
    public static final int MAX_WIDTH = 3;
    public static final java.util.concurrent.atomic.AtomicInteger APPLIED = new java.util.concurrent.atomic.AtomicInteger(); // number of modified frames

    @Override
    public ProcessingPipeline.PARENT_TRACK_MODE parentTrackMode() {
        return ProcessingPipeline.PARENT_TRACK_MODE.MULTIPLE_INTERVALS;
    }

    static boolean isBlack(Image im, boolean column, int k, int z) {
        int n = column ? im.sizeY() : im.sizeX();
        for (int i = 0; i < n; ++i) if ((column ? im.getPixel(k, i, z) : im.getPixel(i, k, z)) != 0) return false;
        return true;
    }

    @Override
    public void filter(int structureIdx, SegmentedObjectImageMap preFilteredImages) {
        preFilteredImages.streamKeys().forEach(o -> {
            Image source = preFilteredImages.getImage(o);
            Image im = null;
            for (int z = 0; z < source.sizeZ(); ++z) {
                for (int side = 0; side < 4; ++side) {
                    boolean column = side < 2;
                    int size = column ? source.sizeX() : source.sizeY();
                    int w = 0;
                    while (w < MAX_WIDTH && w < size - 1 && isBlack(source, column, side % 2 == 0 ? w : size - 1 - w, z)) ++w;
                    if (w == 0) continue;
                    if (im == null) im = preFilteredImages.allowInplaceModification() ? source : source.duplicate();
                    int ref = side % 2 == 0 ? w : size - 1 - w;
                    int n = column ? source.sizeY() : source.sizeX();
                    for (int k = 0; k < w; ++k) {
                        int dst = side % 2 == 0 ? k : size - 1 - k;
                        for (int i = 0; i < n; ++i) {
                            if (column) im.setPixel(dst, i, z, im.getPixel(ref, i, z));
                            else im.setPixel(i, dst, z, im.getPixel(i, ref, z));
                        }
                    }
                }
            }
            if (im != null) {
                preFilteredImages.set(o, im);
                APPLIED.incrementAndGet();
            }
        });
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[0];
    }
}
