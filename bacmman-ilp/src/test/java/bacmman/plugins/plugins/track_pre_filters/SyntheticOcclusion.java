package bacmman.plugins.plugins.track_pre_filters;

import bacmman.configuration.parameters.Parameter;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.SegmentedObjectImageMap;
import bacmman.image.Image;
import bacmman.plugins.ProcessingPipeline;
import bacmman.plugins.TrackPreFilter;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Test only (benchmarks): synthetic occlusions. The pixels registered for a frame of a position ({@link #register}, absolute coordinates) are replaced by a background value (quantile {@link #BACKGROUND_QUANTILE} of the image), so that the network does not see the occluded objects.
 */
public class SyntheticOcclusion implements TrackPreFilter {
    public static final double BACKGROUND_QUANTILE = 0.2;
    static final Map<String, List<int[]>> PIXELS = new ConcurrentHashMap<>(); // position:frame -> (x, y) absolute
    public static final java.util.concurrent.atomic.AtomicInteger APPLIED = new java.util.concurrent.atomic.AtomicInteger(); // number of modified frames

    static String key(String position, int frame) {
        return position + ":" + frame;
    }

    /** registers the absolute (x, y) pixels to erase at {@param frame} of {@param position} */
    public static void register(String position, int frame, Collection<int[]> xy) {
        PIXELS.computeIfAbsent(key(position, frame), k -> Collections.synchronizedList(new ArrayList<>())).addAll(xy);
    }

    public static void clear() {
        PIXELS.clear();
    }

    @Override
    public ProcessingPipeline.PARENT_TRACK_MODE parentTrackMode() {
        return ProcessingPipeline.PARENT_TRACK_MODE.MULTIPLE_INTERVALS;
    }

    @Override
    public void filter(int structureIdx, SegmentedObjectImageMap preFilteredImages) {
        preFilteredImages.streamKeys().forEach(o -> {
            List<int[]> px = PIXELS.get(key(o.getPositionName(), o.getFrame()));
            if (px == null || px.isEmpty()) return;
            Image source = preFilteredImages.getImage(o);
            Image im = preFilteredImages.allowInplaceModification() ? source : source.duplicate();
            double[] values = im.stream().sorted().toArray();
            double bck = values[(int) Math.min(values.length - 1, BACKGROUND_QUANTILE * values.length)];
            synchronized (px) {
                for (int[] p : px) if (im.containsWithOffset(p[0], p[1], im.zMin())) im.setPixelWithOffset(p[0], p[1], im.zMin(), bck);
            }
            preFilteredImages.set(o, im);
            APPLIED.incrementAndGet();
        });
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[0];
    }
}
