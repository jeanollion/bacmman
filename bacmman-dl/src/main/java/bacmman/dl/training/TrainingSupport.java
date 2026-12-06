package bacmman.dl.training;

import bacmman.configuration.parameters.MLModelFileParameter;
import bacmman.configuration.parameters.SimpleListParameter;
import bacmman.configuration.parameters.TrainingConfigurationParameter;
import bacmman.plugins.DLTrainer;
import bacmman.utils.ArrayUtil;
import bacmman.utils.HashMapGetCreate;
import org.json.simple.JSONObject;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.function.Function;

/**
 * Operations shared by the training window and the training task (see {@link TrainingTask})
 */
public class TrainingSupport {

    /**
     * Datasets and model file outside the working directory: with docker ({@code mount}), their parent directories are
     * mounted in the container (/data0, /data1...) and their paths in the configuration of the trainer are replaced by the
     * paths in the container; otherwise their absolute paths as seen by the container ({@code translate}) are set.
     * @return local directory -> directory in the container (empty if not {@code mount})
     */
    public static Map<String, String> fixDirectories(DLTrainer trainer, Path workDir, boolean mount, Function<String, String> translate) {
        int[] counter = new int[1];
        Map<String, String> dirMapMountDir = HashMapGetCreate.getRedirectedMap(dir -> "/data" + counter[0]++, HashMapGetCreate.Syncronization.SYNC_ON_MAP);
        Function<Path, String> target = path -> mount ? dirMapMountDir.get(path.getParent().toString()) + "/" + path.getFileName().toString() : translate.apply(path.toString());
        SimpleListParameter<? extends TrainingConfigurationParameter.DatasetParameter> dsList = trainer.getConfiguration().getDatasetList();
        Path curPath = workDir.normalize().toAbsolutePath();
        dsList.getChildren().forEach(dsParam -> {
            String relPath = dsParam.getFilePath();
            if (relPath != null) {
                Path path = curPath.resolve(relPath).normalize().toAbsolutePath();
                if (!path.startsWith(curPath)) { // outside the working directory: mounted / absolute path. Inside: relative path, resolved by the scripts from the working directory (previous condition was inverted: every dataset was mounted separately, and its files were not copied to a remote host)
                    dsParam.setRefPathFun(() -> null); // absolute
                    dsParam.setFilePath(target.apply(path));
                }
            }
        });
        MLModelFileParameter loadModel = trainer.getConfiguration().getTrainingParameters().getLoadModelFile();
        String loadModelFile = loadModel.getSelectedPath();
        if (loadModelFile != null) {
            Path path = curPath.resolve(loadModelFile).normalize().toAbsolutePath();
            if (!path.startsWith(curPath)) {
                loadModel.setGetRefPathFunction(p -> null); // absolute
                loadModel.setSelectedFilePath(target.apply(path));
            }
        }
        return mount ? dirMapMountDir : new HashMap<>();
    }

    /**
     * @return files of the datasets and of the model to load that are outside the working directory, grouped by parent directory
     */
    public static Map<String, List<Path>> filesOutside(DLTrainer trainer, Path workDir, boolean datasets) {
        Path curPath = workDir.normalize().toAbsolutePath();
        List<Path> outside = new ArrayList<>();
        if (datasets) trainer.getConfiguration().getDatasetList().getActivatedChildren().forEach(ds -> {
            if (ds.getFilePath() == null) return;
            Path p = curPath.resolve(ds.getFilePath()).normalize().toAbsolutePath();
            if (!p.startsWith(curPath)) outside.add(p);
        });
        String loadModel = trainer.getConfiguration().getTrainingParameters().getLoadModelFile().getSelectedPath();
        if (loadModel != null) {
            Path p = curPath.resolve(loadModel).normalize().toAbsolutePath();
            if (!p.startsWith(curPath)) outside.add(p);
        }
        Map<String, List<Path>> res = new LinkedHashMap<>();
        for (Path p : outside) res.computeIfAbsent(p.getParent().toString(), d -> new ArrayList<>()).add(p);
        return res;
    }

    /**
     * @param exportModel the model is exported at the end of training (same version for training and export)
     * @return command of training
     */
    public static String[] trainCommand(DLTrainer trainer, String workDir, boolean exportModel) {
        String[] cmds = exportModel ? new String[]{"python", "train.py", workDir, "--min_script_version", trainer.minimalScriptVersion()} : new String[]{"python", "train.py", workDir, "--train_only", "--min_script_version", trainer.minimalScriptVersion()};
        if (trainer instanceof DLTrainer.MixedPrecision) {
            if (((DLTrainer.MixedPrecision) trainer).mixedPrecision()) cmds = ArrayUtil.append(cmds, "--mixed_precision");
            if (((DLTrainer.MixedPrecision) trainer).exportFP16()) cmds = ArrayUtil.append(cmds, "--export_fp16");
        }
        return cmds;
    }

    /**
     * @return files of the working directory copied from a remote host once per epoch during training: loss file (log dir / model name .csv)
     */
    public static List<String> resultFiles(TrainingConfigurationParameter.TrainingParameter tp) {
        if (tp == null) return Collections.emptyList();
        try {
            JSONObject pc = tp.getPythonConfiguration();
            String model = (String) pc.get("model_name");
            if (model == null || model.isEmpty()) return Collections.emptyList();
            Object logDir = pc.get("log_dir");
            String dir = logDir == null || logDir.toString().isEmpty() || Paths.get(logDir.toString()).isAbsolute() ? "" : logDir.toString().replace('\\', '/') + "/";
            return Collections.singletonList(dir + model + ".csv");
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    /** @return number of epochs of training */
    public static int epochNumber(DLTrainer trainer) {
        Object n = trainer.getConfiguration().getTrainingParameters().getPythonConfiguration().get("n_epochs");
        return n instanceof Number ? ((Number) n).intValue() : 0;
    }
}
