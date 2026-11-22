package bacmman.processing.optimization;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.ProcessingChain;
import bacmman.configuration.parameters.Parameter;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Local library of parameter optimization runs of a dataset, in the {@code Optimization} folder of the dataset:
 * <pre>
 * Optimization/
 *   &lt;object class&gt;/&lt;run&gt;/
 *     run.json         request and result of the run ({@link OptimizationRun})
 *     initial.json     processing chain of the object class before the run (with its optimization settings)
 *     processing.json  optimized processing chain
 *     history.csv      all evaluations
 *   cache/             temporary pre-filtered images of running optimizations ({@link PreFilterCache})
 * </pre>
 * Runs of the legacy comparison of configurations ({@link bacmman.core.Optimization}: {@code Optimization/&lt;run&gt;/config_oc_&lt;i&gt;.json}) are not listed.
 */
public class OptimizationLibrary {
    static final Logger logger = LoggerFactory.getLogger(OptimizationLibrary.class);
    public static final String DIR = "Optimization", RUN_FILE = "run.json", INITIAL_FILE = "initial.json", PROCESSING_FILE = "processing.json", HISTORY_FILE = "history.csv";
    final Path dir;

    public OptimizationLibrary(Path datasetDir) {
        this.dir = datasetDir.resolve(DIR);
    }

    public OptimizationLibrary(Experiment xp) {
        this(xp.getPath());
    }

    public Path getDirectory() {
        return dir;
    }

    public Path getRunDirectory(String objectClass, String run) {
        return dir.resolve(safeName(objectClass)).resolve(safeName(run));
    }

    static String safeName(String name) {
        return name.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    /**
     * @return a run name that does not exist yet for the object class: date and time
     */
    public String newRunName(String objectClass) {
        String base = new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date());
        String name = base;
        int i = 1;
        while (Files.exists(getRunDirectory(objectClass, name))) name = base + "_" + (i++);
        return name;
    }

    /**
     * @return names of the runs of {@param objectClass}, oldest first
     */
    public List<String> listRuns(String objectClass) throws IOException {
        Path ocDir = dir.resolve(safeName(objectClass));
        if (!Files.isDirectory(ocDir)) return Collections.emptyList();
        try (Stream<Path> s = Files.list(ocDir)) {
            return s.filter(p -> Files.isRegularFile(p.resolve(RUN_FILE))).map(p -> p.getFileName().toString()).sorted().collect(Collectors.toList());
        }
    }

    /**
     * @return object classes that have runs
     */
    public List<String> listObjectClasses() throws IOException {
        if (!Files.isDirectory(dir)) return Collections.emptyList();
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(Files::isDirectory).filter(p -> !p.getFileName().toString().equals(PreFilterCache.CACHE_DIR)).filter(p -> {
                try (Stream<Path> runs = Files.list(p)) {
                    return runs.anyMatch(r -> Files.isRegularFile(r.resolve(RUN_FILE)));
                } catch (IOException e) {
                    return false;
                }
            }).map(p -> p.getFileName().toString()).sorted().collect(Collectors.toList());
        }
    }

    public OptimizationRun readRun(String objectClass, String run) throws IOException {
        return OptimizationRun.read(getRunDirectory(objectClass, run).resolve(RUN_FILE));
    }

    /**
     * Writes the run file (and creates the run directory)
     */
    public Path writeRun(OptimizationRun run) throws IOException {
        Path d = getRunDirectory(run.objectClass, run.name);
        Files.createDirectories(d);
        run.write(d.resolve(RUN_FILE));
        return d;
    }

    public void writeProcessingChain(OptimizationRun run, String file, Parameter chain) throws IOException {
        Path d = getRunDirectory(run.objectClass, run.name);
        Files.createDirectories(d);
        Files.write(d.resolve(file), ((JSONObject) chain.toJSONEntry()).toJSONString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * @param file {@link #INITIAL_FILE} or {@link #PROCESSING_FILE}
     * @return JSON of the processing chain stored with the run, or null
     */
    public JSONObject readProcessingChain(String objectClass, String run, String file) throws IOException {
        Path f = getRunDirectory(objectClass, run).resolve(file);
        if (!Files.exists(f)) return null;
        try {
            return (JSONObject) new JSONParser().parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8));
        } catch (org.json.simple.parser.ParseException e) {
            throw new IOException("Invalid processing chain file: " + f, e);
        }
    }

    public void deleteRun(String objectClass, String run) {
        PreFilterCache.deleteRecursively(getRunDirectory(objectClass, run));
    }

    // ---------- apply ----------

    /**
     * Applies the optimized values of {@param run} to {@param target}: only the optimized parameters are set (other modifications of the processing chain are kept), then the quality calibration of the run is set to plugins that use it ({@link bacmman.plugins.QualityCalibrated})
     * @return paths of optimized parameters that could not be set (e.g. the processing chain changed)
     */
    public static List<List<String>> apply(OptimizationRun run, Parameter target) {
        List<List<String>> unresolved = OptimizationRun.setValues(target, run.optimizedValues);
        if (run.calibrationQ50 != null) ProcessingOptimizer.setQualityCalibration(target, new QualityCalibration(run.calibrationQ50, run.calibrationSlope, 0, 0, Double.NaN), run.missedObjectCostRatio == null ? Double.NaN : run.missedObjectCostRatio);
        return unresolved;
    }

    /**
     * Restores the initial values of the optimized parameters of {@param run} in {@param target}
     * @return paths that could not be set
     */
    public static List<List<String>> revert(OptimizationRun run, Parameter target) {
        return OptimizationRun.setValues(target, run.initialValues);
    }

    /**
     * Replaces the whole processing chain {@param target} by the optimized processing chain stored with the run (optimization settings included)
     */
    public void applyProcessingChain(OptimizationRun run, ProcessingChain target, boolean initial) throws IOException {
        JSONObject json = readProcessingChain(run.objectClass, run.name, initial ? INITIAL_FILE : PROCESSING_FILE);
        if (json == null) throw new IOException("No processing chain stored with run " + run.name);
        ProcessingChain pc = new ProcessingChain(target.getName());
        pc.initFromJSONEntry(json);
        target.setContentFrom(pc);
    }
}
