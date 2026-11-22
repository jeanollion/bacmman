package bacmman.processing.spot_dnn;

import bacmman.configuration.parameters.NumberParameter;
import bacmman.configuration.parameters.PluginParameter;
import bacmman.core.AbstractDatasetExportTask;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.Selection;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.plugins.DatasetWriter;
import bacmman.plugins.ProcessingPipeline;
import bacmman.plugins.plugins.docker_dl_trainers.SpotClassTraining;
import bacmman.plugins.plugins.spot_projection.BacteriaSpineProjection;
import bacmman.processing.optimization.CuratedSample;
import bacmman.processing.optimization.CuratedTracks;
import bacmman.processing.optimization.ParameterSpec;
import bacmman.processing.optimization.ProcessingOptimizer;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.json.simple.parser.ParseException;

import java.nio.file.Paths;
import java.util.*;
import java.util.function.Function;

/**
 * Export of the training dataset of the spot classifier DNN (see {@link SpotClassTraining}, {@link SpotCandidateExporter})
 */
public class SpotCandidateExportTask extends AbstractDatasetExportTask<SpotCandidateExportTask> {
    JSONArray extractionParameters;

    public SpotCandidateExportTask() {
        super();
    }

    public SpotCandidateExportTask(MasterDAO db) {
        super(db);
    }

    public SpotCandidateExportTask(String dbName, String dir) {
        super(dbName, dir);
    }

    /**
     * @param extractionParameters JSON entry of the extraction parameters of {@link SpotClassTraining} (see {@link SpotClassTraining#getExtractionParameterGroup()})
     */
    public SpotCandidateExportTask setParameters(String outputFile, Object extractionParameters, int compression) {
        setOutputFile(outputFile);
        this.extractionParameters = (JSONArray) extractionParameters;
        setCompression(compression);
        return this;
    }

    SpotClassTraining trainer() {
        SpotClassTraining t = new SpotClassTraining();
        if (extractionParameters != null) t.getExtractionParameterGroup().initFromJSONEntry(extractionParameters);
        return t;
    }

    @Override
    protected String getExportName() {
        return "Spot candidate export";
    }

    @Override
    protected Collection<String> getExportedPositions() {
        MasterDAO db = getDB();
        if (db == null) return Collections.emptyList();
        Set<String> res = new HashSet<>();
        for (Selection s : selections(db, trainer())) res.addAll(s.getAllPositions());
        return res;
    }

    static List<Selection> selections(MasterDAO db, SpotClassTraining t) {
        List<String> names = Arrays.asList(t.getSelections());
        List<Selection> res = new ArrayList<>();
        for (Object s : db.getSelectionDAO().getSelections()) if (names.contains(((Selection) s).getName())) res.add((Selection) s);
        return res;
    }

    @Override
    protected void checkParameters() { } // checked at export

    @Override
    protected void export() {
        MasterDAO db = getDB();
        SpotClassTraining t = trainer();
        int oc = t.getSpotClass();
        if (oc < 0) throw new IllegalArgumentException("No spot class selected");
        List<Selection> sels = selections(db, t);
        if (sels.isEmpty()) throw new IllegalArgumentException("No curated selection found");
        PluginParameter<ProcessingPipeline> pipeline = db.getExperiment().getStructure(oc).getProcessingPipelineParameter();
        double minQ = t.getMinQualityOverride();
        try (DatasetWriter writer = DatasetWriter.create(Paths.get(getOutputFile()), false)) {
            setProgressMessage("Export spot candidates");
            for (Selection sel : sels) {
                CuratedTracks curated = CuratedTracks.fromSelection(db, oc, sel);
                Map<String, List<CuratedTracks.Track>> groups = new LinkedHashMap<>();
                if (SpotClassTraining.SPLIT_MODE.ALTERNATE_TRACKS.equals(t.getSplitMode())) {
                    List<List<CuratedTracks.Track>> split = curated.split();
                    groups.put("train", split.get(0));
                    groups.put("test", split.get(1));
                } else groups.put(sel.getName(), curated.getTracks());
                for (Map.Entry<String, List<CuratedTracks.Track>> g : groups.entrySet()) {
                    int n = export(writer, g.getKey(), db.getDBName(), g.getValue(), pipeline, oc, t, minQ, getCompression());
                    publish("Spot candidates: selection " + sel.getName() + ", group " + g.getKey() + ": " + g.getValue().size() + " tracks, " + n + " candidates");
                }
            }
        }
    }

    /**
     * Exports the candidates of {@param tracks} (segmentation with {@param pipeline}, as the processing optimization)
     * @return number of exported candidates
     */
    public static int export(DatasetWriter writer, String group, String dbName, List<CuratedTracks.Track> tracks, PluginParameter<ProcessingPipeline> pipeline, int oc, SpotClassTraining t, double minQualityOverride, int compression) {
        if (tracks.isEmpty()) return 0;
        ProcessingOptimizer opt = new ProcessingOptimizer(pipeline, oc, tracks);
        if (!Double.isNaN(minQualityOverride)) {
            NumberParameter<?> p = ParameterSpec.find(opt.getPipeline(), "Min. Spot Quality");
            if (p != null) p.setValue(minQualityOverride);
        }
        return export(writer, group, dbName, tracks, opt, oc, t, null, compression);
    }

    /**
     * Exports the candidates given by {@param opt} for {@param tracks} (e.g. the processing optimization of the benchmark, so that the candidates are those of the linking stage)
     * @param logisticLogOdds log-odds of the logistic spot model of each candidate of a track (written in the table), can be null
     */
    public static int export(DatasetWriter writer, String group, String dbName, List<CuratedTracks.Track> tracks, ProcessingOptimizer opt, int oc, SpotClassTraining t, Function<CuratedTracks.Track, Map<SegmentedObject, Double>> logisticLogOdds, int compression) {
        return export(writer, group, dbName, tracks, opt, oc, t, null, logisticLogOdds, compression);
    }

    /**
     * @param matcher matching between curated and candidate spots (null: the one of {@param t})
     */
    public static int export(DatasetWriter writer, String group, String dbName, List<CuratedTracks.Track> tracks, ProcessingOptimizer opt, int oc, SpotClassTraining t, bacmman.processing.tracking_evaluation.ObjectMatcher matcher, Function<CuratedTracks.Track, Map<SegmentedObject, Double>> logisticLogOdds, int compression) {
        int compartment = t.getCompartment();
        SpotCandidateExporter ex = new SpotCandidateExporter((spotOC, pt) -> t.cropExtractor(spotOC, pt, true), matcher != null ? matcher : t.getMatcher(), t.exportLinks(), compression)
                .setCompartment(compartment < 0 ? null : s -> BacteriaSpineProjection.containingCompartment(s.getParent(), SpotCropExtractor.center(s), s.getRegion(), compartment))
                .setSegmenterQuality(o -> {
                    Object q = o.getAttribute("Segmenter Quality");
                    return q instanceof Number ? ((Number) q).doubleValue() : o.getRegion().getQuality();
                })
                .addMetadata("margin", t.getMargin())
                .addMetadata("availability_channels", t.getAvailabilityChannels())
                .addMetadata("model_crop_size", t.getCropSize())
                .addMetadata("pre_filtered", DLSpotModel_isPreFiltered(t))
                .addMetadata("background_mode_fit", t.getBackground().getMethod().equals(bacmman.plugins.plugins.segmenters.BackgroundEstimation.METHOD.MODE_FIT))
                .addMetadata("pre_filters_hash", preFilterHash(opt.getPipeline(), oc));
        int total = 0;
        for (CuratedTracks.Track track : tracks) {
            synchronized (track) {
                CuratedSample s = opt.candidateSamples(Collections.singletonList(track)).get(0);
                if (logisticLogOdds != null) {
                    Map<SegmentedObject, Double> lo = logisticLogOdds.apply(track);
                    ex.setLogisticLogOdds(o -> lo.getOrDefault(o, Double.NaN));
                } else ex.setLogisticLogOdds(null);
                total += ex.exportTrack(writer, SpotCandidateExporter.trackPath(group, dbName, track), track, s, oc);
            }
        }
        return total;
    }

    static boolean DLSpotModel_isPreFiltered(SpotClassTraining t) {
        return bacmman.plugins.plugins.spot_models.DLSpotModel.SOURCE.PRE_FILTERED.equals(t.getSource());
    }

    /**
     * @return hash of the JSON configuration of the track pre-filters of object class {@param oc} in {@param pipeline} (a model trained on pre-filtered images is only valid with the same pre-filters)
     */
    public static int preFilterHash(PluginParameter<ProcessingPipeline> pipeline, int oc) {
        try {
            ProcessingPipeline p = pipeline.instantiatePlugin();
            return p == null ? 0 : p.getTrackPreFilters(true).toJSONEntry().toString().hashCode();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    // JSON
    @Override
    public JSONObject toJSONEntry() {
        JSONObject res = initJSONEntry();
        if (extractionParameters != null) res.put("extractionParameters", extractionParameters);
        return res;
    }

    @Override
    public void initFromJSONEntry(JSONObject data) {
        if (data == null) return;
        initCommonFromJSONEntry(data, null);
        Object ep = data.get("extractionParameters");
        if (ep instanceof String) {
            try {
                ep = new JSONParser().parse((String) ep);
            } catch (ParseException e) {
                throw new IllegalArgumentException(e);
            }
        }
        extractionParameters = (JSONArray) ep;
    }

    @Override
    public String toString() {
        return "Spot candidate export: file:" + getOutputFile();
    }
}
