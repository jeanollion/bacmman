package bacmman.processing.spot_dnn;

import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.SegmentedObjectUtils;
import bacmman.image.Image;
import bacmman.image.ImageFloat;
import bacmman.plugins.DatasetWriter;
import bacmman.plugins.FeatureExtractor;
import bacmman.plugins.FeatureExtractorConfigurable;
import bacmman.processing.optimization.CuratedSample;
import bacmman.processing.optimization.CuratedTracks;
import bacmman.processing.tracking_evaluation.ObjectMatcher;
import bacmman.utils.geom.Point;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;
import java.util.stream.Collectors;

/**
 * Export of the training dataset of the spot classifier DNN (python module spot_class): for each curated parent track, the candidate spots (objects given to the linking stage, e.g. by {@link bacmman.processing.optimization.ProcessingOptimizer#candidateSamples}), their crops ({@link SpotCropExtractor}) and their label (matched to a curated spot), and the links of the curated spots (existing PreviousLinks feature).
 * <br>Entries of a track, under {@code <group>/<dataset>/<position>/<track>/}:
 * <ul>
 *     <li>{@value #CROPS}: float32 (N, Y, X) or (N, C, Y, X) crops of the N candidates (frames in increasing order)</li>
 *     <li>{@value #TABLE}: float32 (N, 1, K), columns {@link #TABLE_COLUMNS}</li>
 *     <li>{@value #LINKS}: (F, L, 3) links of the curated spots of each frame (PreviousLinks: label at current frame, label at previous frame, gap), {@value #LINK_FRAMES}: (F, 1, 1) frame of each entry of {@value #LINKS}</li>
 * </ul>
 * Labels of curated spots: index of the curated spot in its parent + 1 (0: none).
 */
public class SpotCandidateExporter {
    public static final Logger logger = LoggerFactory.getLogger(SpotCandidateExporter.class);
    public static final String CROPS = "spotCrops", TABLE = "spotTable", LINKS = "linksPrev", LINK_FRAMES = "linksPrevFrames";
    /** columns of the table: frame, index of the candidate in its parent, label of the matched curated spot (0: false candidate), center (x, y, z, absolute landmark, pixels), segmenter quality, log-odds of the logistic spot model (NaN if none), index of the compartment + 1 (0: none), secondary (1 if the quality is below the minimal quality) */
    public static final String[] TABLE_COLUMNS = {"frame", "index", "curated_label", "x", "y", "z", "segmenter_quality", "logistic_log_odds", "compartment", "secondary"};

    final SpotCropExtractorFactory cropFactory;
    final ObjectMatcher matcher;
    final boolean exportLinks;
    final int compression;
    ToDoubleFunction<SegmentedObject> logisticLogOdds, segmenterQuality = o -> o.getRegion().getQuality();
    Function<SegmentedObject, SegmentedObject> compartment;
    double minQuality = Double.NEGATIVE_INFINITY;
    final Map<String, Object> metadata = new HashMap<>();

    @FunctionalInterface
    public interface SpotCropExtractorFactory {
        SpotCropExtractor create(int spotObjectClass, List<SegmentedObject> parentTrack);
    }

    /**
     * @param cropFactory crop extractor for a parent track (crop size of the export: model input size + 2 x margin)
     * @param matcher matching between curated and candidate spots (same as the processing optimization)
     */
    public SpotCandidateExporter(SpotCropExtractorFactory cropFactory, ObjectMatcher matcher, boolean exportLinks, int compression) {
        this.cropFactory = cropFactory;
        this.matcher = matcher;
        this.exportLinks = exportLinks;
        this.compression = compression;
    }

    /** log-odds of the logistic spot model, written in the table for the side-by-side evaluation */
    public SpotCandidateExporter setLogisticLogOdds(ToDoubleFunction<SegmentedObject> logOdds) {
        this.logisticLogOdds = logOdds;
        return this;
    }

    /** quality given by the segmenter (default: region quality) */
    public SpotCandidateExporter setSegmenterQuality(ToDoubleFunction<SegmentedObject> quality) {
        this.segmenterQuality = quality;
        return this;
    }

    public SpotCandidateExporter setCompartment(Function<SegmentedObject, SegmentedObject> compartment) {
        this.compartment = compartment;
        return this;
    }

    /** candidates whose segmenter quality is below this value are flagged as secondary */
    public SpotCandidateExporter setMinQuality(double minQuality) {
        this.minQuality = minQuality;
        return this;
    }

    /** metadata written as attributes of the crop arrays (e.g. crop size, margin, normalization) */
    public SpotCandidateExporter addMetadata(String key, Object value) {
        metadata.put(key, value);
        return this;
    }

    public static String trackPath(String group, String dbName, CuratedTracks.Track t) {
        return (group == null || group.isEmpty() ? "" : group + "/") + dbName + "/" + t.position + "/" + t.parentTrack.get(0).getTrackHead().toStringShort();
    }

    /**
     * @return for each candidate, the matched curated spot (candidates without match are absent)
     */
    public static Map<SegmentedObject, SegmentedObject> match(CuratedSample s, ObjectMatcher matcher) {
        Map<SegmentedObject, SegmentedObject> res = new HashMap<>();
        s.groundTruth.forEach((fr, gt) -> {
            List<SegmentedObject> r = s.result.get(fr);
            if (r != null && !r.isEmpty() && gt != null && !gt.isEmpty()) for (ObjectMatcher.Match<SegmentedObject, SegmentedObject> m : matcher.match(gt, r, SegmentedObject::getRegion, SegmentedObject::getRegion)) res.put(m.result, m.groundTruth);
        });
        return res;
    }

    /**
     * Exports one curated track
     * @param s candidates (result) and curated spots (ground truth) of the track
     * @return number of exported candidates
     */
    public int exportTrack(DatasetWriter writer, String path, CuratedTracks.Track t, CuratedSample s, int spotObjectClass) {
        Map<SegmentedObject, SegmentedObject> toGT = match(s, matcher);
        List<SegmentedObject> candidates = s.result.entrySet().stream().sorted(Map.Entry.comparingByKey()).flatMap(e -> e.getValue().stream().sorted(Comparator.comparingInt(SegmentedObject::getIdx))).collect(Collectors.toList());
        if (candidates.isEmpty()) return 0;
        SpotCropExtractor ex = cropFactory.create(spotObjectClass, t.parentTrack);
        List<Image> crops = Arrays.asList(new Image[candidates.size()]);
        java.util.stream.IntStream.range(0, candidates.size()).parallel().forEach(i -> crops.set(i, toMultiChannel(ex.extract(candidates.get(i)), "c" + i)));
        List<Image> table = new ArrayList<>(candidates.size());
        for (SegmentedObject c : candidates) {
            ImageFloat row = new ImageFloat("t", TABLE_COLUMNS.length, 1, 1);
            Point p = SpotCropExtractor.center(c);
            SegmentedObject gt = toGT.get(c);
            SegmentedObject comp = compartment == null ? null : compartment.apply(c);
            double q = segmenterQuality.applyAsDouble(c);
            double[] v = {c.getFrame(), c.getIdx(), gt == null ? 0 : gt.getIdx() + 1, p.get(0), p.get(1), p.numDimensions() > 2 ? p.get(2) : 0, q, logisticLogOdds == null ? Double.NaN : logisticLogOdds.applyAsDouble(c), comp == null ? 0 : comp.getIdx() + 1, q < minQuality ? 1 : 0};
            for (int k = 0; k < v.length; ++k) row.setPixel(k, 0, 0, v[k]);
            table.add(row);
        }
        Map<String, Object> md = new HashMap<>(metadata);
        md.put("n_channels", ex.channelNumber());
        md.put("crop_size", ex.cropSize);
        writer.writeImages(path + "/" + CROPS, crops, compression, null, null, md);
        writer.writeImages(path + "/" + TABLE, table, compression, null, null, null);
        if (exportLinks) exportLinks(writer, path, s, spotObjectClass);
        return candidates.size();
    }

    static Image toMultiChannel(Image[] channels, String name) {
        int sx = channels[0].sizeX(), sy = channels[0].sizeY();
        ImageFloat res = new ImageFloat(name, sx, sy, channels.length);
        for (int c = 0; c < channels.length; ++c) System.arraycopy(((ImageFloat) channels[c]).getPixelArray()[0], 0, res.getPixelArray()[c], 0, sx * sy);
        return res;
    }

    /**
     * Links of the curated spots, with the existing PreviousLinks feature extractor, on the original (curated) parent track
     */
    static void exportLinks(DatasetWriter writer, String path, CuratedSample s, int spotObjectClass) {
        Set<SegmentedObject> curated = s.groundTruth.values().stream().flatMap(List::stream).collect(Collectors.toSet());
        if (curated.isEmpty()) return;
        SegmentedObject anyParent = curated.iterator().next().getParent();
        int minF = s.groundTruth.keySet().stream().mapToInt(i -> i).min().getAsInt(), maxF = s.groundTruth.keySet().stream().mapToInt(i -> i).max().getAsInt();
        List<SegmentedObject> parentTrack = SegmentedObjectUtils.getTrack(anyParent.getTrackHead()).stream().filter(p -> p.getFrame() >= minF && p.getFrame() <= maxF).collect(Collectors.toList());
        FeatureExtractor pl = previousLinks();
        java.util.function.Predicate<SegmentedObject> include = curated::contains;
        ((FeatureExtractorConfigurable) pl).configure(parentTrack.stream(), spotObjectClass, include);
        List<Image> links = new ArrayList<>(), frames = new ArrayList<>();
        for (SegmentedObject p : parentTrack) {
            Image l = pl.extractFeature(p, spotObjectClass, include, null, 1, null);
            l.setName("f" + p.getFrame());
            links.add(l);
            ImageFloat f = new ImageFloat("f", 1, 1, 1);
            f.setPixel(0, 0, 0, p.getFrame());
            frames.add(f);
        }
        writer.writeImages(path + "/" + LINKS, links, 0, null, null, null);
        writer.writeImages(path + "/" + LINK_FRAMES, frames, 0, null, null, null);
    }

    static FeatureExtractor previousLinks() {
        try {
            return (FeatureExtractor) Class.forName("bacmman.plugins.plugins.feature_extractor.PreviousLinks").getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("PreviousLinks feature extractor not found: module bacmman-dl is required", e);
        }
    }
}
