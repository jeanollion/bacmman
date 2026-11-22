package bacmman.processing.spot_dnn;

import bacmman.data_structure.SegmentedObject;
import bacmman.image.Image;
import bacmman.image.ImageFloat;
import bacmman.image.ImageMask;
import bacmman.image.ImageMask2D;
import bacmman.plugins.SpotPositionProjection;
import bacmman.plugins.plugins.segmenters.BackgroundEstimation;
import bacmman.utils.geom.Point;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Crops of spots used as input of a spot classifier DNN: the same code builds the crops of the training dataset (see SpotCandidateCrops) and the crops given to the model at inference (see DLSpotModel), so that both are identical.
 * <ul>
 *     <li>square crop of size {@link #cropSize} centred on the (sub-pixel) center of the spot, sampled by bilinear interpolation, mirror padding outside the image</li>
 *     <li>intensity normalization: (I - MEAN) / SD, MEAN and SD being the background estimation ({@link BackgroundEstimation}) inside the compartment (e.g. bacterium) that contains the spot (or the parent if none), for each source image</li>
 *     <li>optional temporal crops: crops at t-1 and t+1 centred on the position of the spot projected into these frames ({@link SpotPositionProjection}); 0 (background) when there is no projection; optionally one constant channel per neighbouring frame (1 if the projection exists, 0 otherwise)</li>
 * </ul>
 * Channel order: for each source, [t-1, t, t+1] (temporal) or [t]; then the availability channels [t-1, t+1] if enabled.
 * 2D crops: in 3D images, the plane of the center is used.
 */
public class SpotCropExtractor {
    public final int cropSize;
    final List<Function<SegmentedObject, Image>> sources;
    final BackgroundEstimation background;
    final Function<SegmentedObject, SegmentedObject> spotCompartment;
    final SpotPositionProjection projection;
    final boolean temporal, availabilityChannels;
    final Map<SegmentedObject, double[][]> meanSigma = new ConcurrentHashMap<>();

    /**
     * @param cropSize size (pixels) of the crops
     * @param sources source images (one function per source: parent of the spot class -> image of the parent, with its offset in the absolute landmark), e.g. pre-filtered image of the spot class
     * @param background background estimation for the normalization
     * @param spotCompartment compartment (e.g. bacterium) containing a spot (null: the parent of the spot)
     * @param projection projection into the neighbouring frames (null: no temporal crops)
     * @param availabilityChannels with temporal crops: adds one constant channel per neighbouring frame (1 if the projection exists)
     */
    public SpotCropExtractor(int cropSize, List<Function<SegmentedObject, Image>> sources, BackgroundEstimation background, Function<SegmentedObject, SegmentedObject> spotCompartment, SpotPositionProjection projection, boolean availabilityChannels) {
        if (cropSize < 1) throw new IllegalArgumentException("invalid crop size: " + cropSize);
        if (sources.isEmpty()) throw new IllegalArgumentException("no source image");
        this.cropSize = cropSize;
        this.sources = sources;
        this.background = background;
        this.spotCompartment = spotCompartment;
        this.projection = projection;
        this.temporal = projection != null;
        this.availabilityChannels = temporal && availabilityChannels;
    }

    public int channelNumber() {
        return channelNumber(sources.size(), temporal, availabilityChannels);
    }

    public static int channelNumber(int sourceNumber, boolean temporal, boolean availabilityChannels) {
        return sourceNumber * (temporal ? 3 : 1) + (temporal && availabilityChannels ? 2 : 0);
    }

    /**
     * @return center of the spot used for the crop: center set by the segmenter (sub-pixel), or geometrical center
     */
    public static Point center(SegmentedObject spot) {
        return spot.getRegion().getCenterOrGeomCenter();
    }

    /**
     * @return crops of {@param spot}: one image of size cropSize x cropSize per channel (see {@link #channelNumber()})
     */
    public Image[] extract(SegmentedObject spot) {
        Image[] res = new Image[channelNumber()];
        Point c = center(spot);
        SegmentedObject parent = spot.getParent();
        SegmentedObject comp = spotCompartment == null ? null : spotCompartment.apply(spot);
        if (comp == null) comp = parent;
        int nT = temporal ? 3 : 1;
        SpotPositionProjection.Projection[] proj = new SpotPositionProjection.Projection[nT];
        if (temporal) {
            proj[1] = new SpotPositionProjection.Projection(c, parent, comp);
            proj[0] = projection.project(spot, c, -1);
            proj[2] = projection.project(spot, c, 1);
        } else proj[0] = new SpotPositionProjection.Projection(c, parent, comp);
        for (int s = 0; s < sources.size(); ++s) {
            for (int t = 0; t < nT; ++t) {
                ImageFloat im = new ImageFloat("c" + (s * nT + t), cropSize, cropSize, 1);
                SpotPositionProjection.Projection p = proj[t];
                if (p != null && p.center != null && p.parent != null) {
                    Image source = sources.get(s).apply(p.parent);
                    SegmentedObject cp = p.compartment == null ? p.parent : p.compartment;
                    double[] ms = meanSigma(cp, s, source);
                    sample(source, p.center, ms[0], ms[1], im);
                }
                res[s * nT + t] = im;
            }
        }
        if (availabilityChannels) {
            int off = sources.size() * nT;
            for (int k = 0; k < 2; ++k) {
                ImageFloat im = new ImageFloat("available" + k, cropSize, cropSize, 1);
                SpotPositionProjection.Projection p = proj[k == 0 ? 0 : 2];
                if (p != null && p.center != null && p.parent != null) Arrays.fill(im.getPixelArray()[0], 1f);
                res[off + k] = im;
            }
        }
        return res;
    }

    /**
     * @return [MEAN, SD] of the background of the source {@param sourceIdx} inside {@param compartment} (cached)
     */
    double[] meanSigma(SegmentedObject compartment, int sourceIdx, Image source) {
        double[][] all = meanSigma.computeIfAbsent(compartment, k -> new double[sources.size()][]);
        synchronized (all) {
            if (all[sourceIdx] == null) {
                Image crop = source.getBoundingBox().sameBounds(compartment.getBounds()) ? source : source.cropWithOffset(compartment.getBounds());
                ImageMask mask = compartment.getMask().sizeZ() != crop.sizeZ() ? new ImageMask2D(compartment.getMask()) : compartment.getMask();
                double[] m = background.getMeanAndSigma(crop, mask);
                if (m == null || !Double.isFinite(m[0])) m = new double[]{0, 1};
                if (!(m[1] > 0) || !Double.isFinite(m[1])) m = new double[]{m[0], 1};
                all[sourceIdx] = m;
            }
            return all[sourceIdx];
        }
    }

    /**
     * Samples {@param source} on a grid of {@param dest} size centred on {@param center} (absolute landmark), bilinear interpolation, mirror padding, normalized: (I - mean) / sd
     */
    public static void sample(Image source, Point center, double mean, double sd, ImageFloat dest) {
        int sx = dest.sizeX(), sy = dest.sizeY();
        double cx = center.get(0) - source.xMin(), cy = center.get(1) - source.yMin();
        int z = center.numDimensions() > 2 && source.sizeZ() > 1 ? (int) Math.round(center.get(2) - source.zMin()) : 0;
        z = Math.max(0, Math.min(source.sizeZ() - 1, z));
        float[] pix = dest.getPixelArray()[0];
        double ox = cx - (sx - 1) / 2d, oy = cy - (sy - 1) / 2d;
        for (int j = 0; j < sy; ++j) {
            for (int i = 0; i < sx; ++i) {
                double v = bilinearMirror(source, ox + i, oy + j, z);
                pix[i + j * sx] = (float) ((v - mean) / sd);
            }
        }
    }

    static int mirror(int i, int size) {
        if (size == 1) return 0;
        int period = 2 * (size - 1);
        i = Math.floorMod(i, period);
        return i < size ? i : period - i;
    }

    static double bilinearMirror(Image im, double x, double y, int z) {
        int x0 = (int) Math.floor(x), y0 = (int) Math.floor(y);
        double dx = x - x0, dy = y - y0;
        int sx = im.sizeX(), sy = im.sizeY();
        int xa = mirror(x0, sx), xb = mirror(x0 + 1, sx), ya = mirror(y0, sy), yb = mirror(y0 + 1, sy);
        double v00 = im.getPixel(xa, ya, z), v10 = im.getPixel(xb, ya, z), v01 = im.getPixel(xa, yb, z), v11 = im.getPixel(xb, yb, z);
        return (v00 * (1 - dx) + v10 * dx) * (1 - dy) + (v01 * (1 - dx) + v11 * dx) * dy;
    }

    /**
     * Crops of several spots as a single array: [spot][channel][y * cropSize + x]
     */
    public float[][][] extractAsArray(List<SegmentedObject> spots) {
        float[][][] res = new float[spots.size()][][];
        java.util.stream.IntStream.range(0, spots.size()).parallel().forEach(i -> {
            Image[] crops = extract(spots.get(i));
            res[i] = new float[crops.length][];
            for (int c = 0; c < crops.length; ++c) res[i][c] = ((ImageFloat) crops[c]).getPixelArray()[0];
        });
        return res;
    }
}
