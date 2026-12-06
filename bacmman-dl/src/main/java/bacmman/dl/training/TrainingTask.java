package bacmman.dl.training;

import bacmman.configuration.parameters.PluginParameter;
import bacmman.core.Core;
import bacmman.core.DockerGateway;
import bacmman.core.ProgressTracker;
import bacmman.core.Task;
import bacmman.core.remote.RemoteDockerExecution;
import bacmman.core.remote.RemoteHost;
import bacmman.core.remote.RemoteHosts;
import bacmman.core.training.*;
import bacmman.plugins.DLTrainer;
import bacmman.ui.logger.ProgressDisplay;
import bacmman.utils.JSONUtils;
import bacmman.utils.UnaryPair;
import org.json.simple.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Training of a deep-learning model, run from the task list: the configuration of the model, saved in the working directory
 * when the task was created (&lt;model name&gt;.training_jconfiguration.json), is trained in the container chosen when the task was created (docker container or python environment), on this computer
 * or on a remote host (ssh). With a remote host, the working directory and the files it uses outside it are copied to
 * the host (incremental), and the results are copied back at the end. A run file is written in the working directory, so
 * that the training tab can attach to the run (e.g. if BACMMAN is closed).
 * Several tasks can be queued for the same working directory if their model names differ: each one has its own configuration
 * file, and its results (weights, loss file, exported model) are named after the model.
 */
public class TrainingTask implements Task<TrainingTask> {
    private static final Logger logger = LoggerFactory.getLogger(TrainingTask.class);
    public static final String JAVA_CONFIG = "training_jconfiguration.json", PYTHON_CONFIG = "training_configuration.json";
    static final Pattern EPOCH = Pattern.compile("^Epoch (\\d+)/(\\d+)");
    String workDir, host, model; // model: name of the model (null: configuration of the working directory, tasks of former versions)
    Object container; // JSON of a TrainingContainerParameter
    final List<String> errors = new ArrayList<>();
    ProgressDisplay ui;
    ProgressTracker progress;
    volatile Run run;
    volatile boolean outdated; // the training script reported that it is out of date

    public TrainingTask() {}

    public TrainingTask setWorkDir(String workDir) {
        this.workDir = workDir;
        return this;
    }

    /** @param model name of the model: its configuration is read from {@link #modelConfigFile(String, String)} */
    public TrainingTask setModel(String model) {
        this.model = model == null || model.isEmpty() ? null : model;
        return this;
    }

    public String getModel() {
        return model;
    }

    public String getWorkDir() {
        return workDir;
    }

    /** @return configuration of the model {@code model}, saved by the training tab in the working directory */
    public static Path modelConfigFile(String workDir, String model) {
        return Paths.get(workDir, model + "." + JAVA_CONFIG);
    }

    Path configFile() {
        return model == null ? Paths.get(workDir, JAVA_CONFIG) : modelConfigFile(workDir, model);
    }

    /** @param host remote host (ssh, see {@link RemoteHosts}), null: this computer */
    public TrainingTask setHost(String host) {
        this.host = host;
        return this;
    }

    public TrainingTask setContainer(TrainingContainerParameter container) {
        this.container = container.toJSONEntry();
        return this;
    }

    DLTrainer loadTrainer() throws IOException {
        Path wd = Paths.get(workDir);
        Path file = configFile();
        PluginParameter<DLTrainer> p = new PluginParameter<>("Method", DLTrainer.class, false);
        try {
            p.initFromJSONEntry(JSONUtils.parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IOException("Could not read the configuration " + file + ": " + e.getMessage(), e);
        }
        DLTrainer trainer = p.instantiatePlugin();
        if (trainer == null) throw new IOException("No training method in " + file);
        trainer.getConfiguration().setReferencePathFunction(() -> wd);
        return trainer;
    }

    TrainingContainerParameter containerParameter() {
        TrainingContainerParameter res = new TrainingContainerParameter(null);
        if (container != null) res.initFromJSONEntry(container);
        return res;
    }

    @Override
    public boolean isValid() {
        errors.clear();
        if (workDir == null || !Files.isDirectory(Paths.get(workDir))) errors.add("Working directory not found: " + workDir);
        else try {
            DLTrainer trainer = loadTrainer();
            if (!trainer.getConfiguration().isValid()) errors.add("Invalid training configuration in " + workDir);
        } catch (IOException e) {
            errors.add(e.getMessage());
        }
        if (host != null && RemoteHosts.get(host) == null) errors.add("Remote host " + host + " is not configured (Hosts…)");
        if (host == null) {
            String reason = containerParameter().getContainer().unavailableReason();
            if (reason != null) errors.add(reason);
        }
        return errors.isEmpty();
    }

    @Override
    public void printErrorsTo(ProgressDisplay ui) {
        if (ui == null) return;
        if (!errors.isEmpty()) ui.setMessage("Errors for task: " + this);
        for (String e : errors) ui.setMessage(e);
    }

    @Override
    public void setUI(ProgressDisplay ui) {
        this.ui = ui;
    }

    @Override
    public int countSubtasks() {
        try {
            return Math.max(1, TrainingSupport.epochNumber(loadTrainer()));
        } catch (IOException e) {
            return 1;
        }
    }

    @Override
    public void setProgressTracker(ProgressTracker progress) {
        this.progress = progress;
    }

    @Override
    public void initDB() {}

    @Override
    public void clearDB() {}

    @Override
    public String getDir() {
        return workDir;
    }

    void message(String m) {
        logger.info("training task: {}", m);
        if (ui != null) ui.setMessage(m);
    }

    TrainingContainer.Log log() {
        return new TrainingContainer.Log() {
            public void message(String m) {
                TrainingTask.this.message(m);
            }
            public void output(String l) {
                logger.debug("preparation: {}", l);
            }
            public void error(String l) {
                TrainingTask.this.message(l);
            }
        };
    }

    /** @return content written */
    byte[] writePythonConfig(DLTrainer trainer) throws IOException {
        byte[] content = JSONUtils.toJSONString(trainer.getConfiguration().getPythonConfiguration()).getBytes(StandardCharsets.UTF_8);
        Files.write(Paths.get(workDir, PYTHON_CONFIG), content);
        return content;
    }

    static byte[] read(Path file) {
        try {
            return Files.isRegularFile(file) ? Files.readAllBytes(file) : null;
        } catch (IOException e) {
            return null;
        }
    }

    @Override
    public void runTask() {
        Path wd = Paths.get(workDir);
        TrainingContainerParameter cp = containerParameter();
        TrainingContainer container = cp.getContainer();
        RemoteDockerExecution remote = null;
        TrainingContainer.Session session = null;
        boolean ended = false;
        Path pythonConfig = wd.resolve(PYTHON_CONFIG);
        byte[] previousPythonConfig = read(pythonConfig); // configuration of the training tab, restored at the end (the scripts read the python configuration of the working directory)
        byte[][] written = new byte[1][];
        try {
            DLTrainer trainer = loadTrainer();
            boolean docker = container instanceof DockerTrainingContainer;
            if (host != null) {
                RemoteHost h = RemoteHosts.get(host);
                remote = new RemoteDockerExecution(h, Core.getCore().getDockerGateway(), wd, this::message).setUseDocker(docker);
                remote.connect();
            }
            for (int attempt = 0; attempt < 2; ++attempt) { // scripts out of date: environment updated (docker image re-built), then training is started again
            boolean update = attempt > 0;
            outdated = false;
            String[] cmds;
            if (host == null) {
                DLTrainer t = loadTrainer();
                Map<String, String> dirs = TrainingSupport.fixDirectories(t, wd, container.mapsPaths(), container::translatePath);
                written[0] = writePythonConfig(t);
                DockerGateway gateway = docker ? ((DockerTrainingContainer) container).getGateway() : null;
                TrainingContainer.Environment env = new TrainingContainer.Environment(trainer.getClass(), docker ? trainer.getConfiguration().getSelectedDockerImage(false, gateway) : trainer.getConfiguration().getPythonEnvironmentImage(false), update);
                session = container.start(env, wd, null, dirs, log());
                if (session == null) {
                    errors.add("Could not start " + container.getName());
                    return;
                }
                boolean export = trainer.getConfiguration().exportWithTrainingVersion();
                cmds = TrainingSupport.trainCommand(trainer, session.workDir(), export);
            } else {
                Map<String, List<Path>> outside = TrainingSupport.filesOutside(trainer, wd, true);
                if (docker) {
                    DLTrainer t = loadTrainer();
                    Map<String, String> mounts = TrainingSupport.fixDirectories(t, wd, true, p -> p);
                    written[0] = writePythonConfig(t);
                    remote.pushWorkingDirectory(Collections.emptyList());
                    for (Map.Entry<String, String> e : mounts.entrySet()) remote.addMount(e.getValue(), Paths.get(e.getKey()), outside.getOrDefault(e.getKey(), Collections.emptyList()));
                    DockerGateway.DockerImage image = trainer.getConfiguration().getSelectedDockerImage(false, remote.getGateway());
                    String tag = image != null && image.isInstalled() && !update ? image.getTag() : null;
                    if (tag == null) { // local image copied, or built on the host
                        DockerGateway.DockerImage local = Core.getCore().getDockerGateway() == null || update ? null : trainer.getConfiguration().getSelectedDockerImage(false, Core.getCore().getDockerGateway());
                        if (local != null && local.isInstalled() && remote.ensureImage(local.getTag())) tag = local.getTag();
                        else tag = DockerTrainingContainer.ensureImage(remote.getGateway(), new TrainingContainer.Environment(trainer.getClass(), image, update), log());
                    }
                    if (tag == null) {
                        errors.add("Docker image not available on " + host);
                        return;
                    }
                    DockerTrainingContainer dc = (DockerTrainingContainer) container;
                    String id = remote.getGateway().createContainer(tag, dc.getShmSizeGb(), dc.getGPUs(), null, remote.getContainerUser(), remote.getMounts().toArray(new UnaryPair[0]));
                    session = new DockerTrainingContainer.DockerSession(remote.getGateway(), id, wd, new HashMap<>(), RemoteDockerExecution.CONTAINER_DATA, null).setRemote(remote);
                    boolean export = image != null && image.equals(trainer.getConfiguration().getSelectedDockerImage(true, remote.getGateway()));
                    cmds = TrainingSupport.trainCommand(trainer, RemoteDockerExecution.CONTAINER_DATA, export);
                } else {
                    PythonTrainingContainer.RemotePlatform platform = new PythonTrainingContainer.RemotePlatform(remote);
                    for (Map.Entry<String, List<Path>> e : outside.entrySet()) platform.addDirectory(e.getKey(), remote.pushFiles(Paths.get(e.getKey()), e.getValue()));
                    DLTrainer t = loadTrainer();
                    TrainingSupport.fixDirectories(t, wd, false, platform::path);
                    written[0] = writePythonConfig(t);
                    remote.pushWorkingDirectory(Collections.emptyList());
                    TrainingContainer.Environment env = new TrainingContainer.Environment(trainer.getClass(), trainer.getConfiguration().getPythonEnvironmentImage(false), update);
                    session = ((PythonTrainingContainer) container).start(platform, env, wd, null, log());
                    if (session == null) {
                        errors.add("Could not prepare the python environment on " + host);
                        return;
                    }
                    boolean export = trainer.getConfiguration().exportWithTrainingVersion();
                    cmds = TrainingSupport.trainCommand(trainer, session.workDir(), export);
                }
            }
            message("Training started" + (host != null ? " on " + host : "") + " (" + container.getName() + ")");
            run = session.start("train", cmds);
            if (run instanceof AbstractRun) ((AbstractRun) run).setResultFiles(TrainingSupport.resultFiles(trainer.getConfiguration().getTrainingParameters()));
            new RunFile(container.getName(), host, "train", run.toJSON(), System.currentTimeMillis()).write(wd);
            Integer code = follow(run, trainer.getConfiguration().getTrainingParameters().getStepNumber());
            ended = true;
            if (code != null && code != 0 && outdated && attempt == 0 && !Core.isStopRequested()) {
                message("The scripts of the environment are out of date: updating the environment");
                session.stop();
                session = null;
                ended = false;
                continue;
            }
            if (Core.isStopRequested()) message("Training stopped" + (host != null ? " on " + host : ""));
            else if (code != null && code != 0) errors.add("Training ended with exit code " + code + " (see " + run.localLog() + ")");
            else message("Training ended" + (host != null ? " on " + host : ""));
            break;
            }
        } catch (Exception e) {
            logger.error("Error during training task", e);
            errors.add("Error during training: " + e.getMessage());
        } finally {
            if (ended || run == null) RunFile.delete(wd);
            if (session != null) {
                try {
                    session.stop();
                } catch (Exception e) {
                    logger.debug("error stopping container", e);
                }
            }
            if (remote != null) {
                try {
                    if (remote.getRemoteWorkingDirectory() != null) remote.pullResults();
                } catch (Exception e) {
                    errors.add("Could not copy training results from " + host + ": " + e.getMessage());
                }
                remote.close();
            }
            // python configuration of the training tab restored, unless it was written in the meantime
            try {
                if (written[0] != null && Arrays.equals(written[0], read(pythonConfig))) {
                    if (previousPythonConfig != null) Files.write(pythonConfig, previousPythonConfig);
                    else { // local configuration (paths of this computer)
                        DLTrainer t = loadTrainer();
                        TrainingSupport.fixDirectories(t, wd, container.mapsPaths(), container::translatePath);
                        writePythonConfig(t);
                    }
                }
            } catch (Exception e) {
                logger.debug("could not restore python configuration", e);
            }
            run = null;
        }
    }

    /**
     * Follows the run until its end: epochs counted in the progress of the task list, a stop request of the task list stops the run
     */
    Integer follow(Run run, int stepNumber) throws InterruptedException {
        int[] lastEpoch = new int[1];
        long[] lastEpochTime = {0};
        double[] epochMs = {Double.NaN};
        Consumer<String> out = line -> {
            Matcher m = EPOCH.matcher(line.trim());
            if (m.find()) {
                int epoch = Integer.parseInt(m.group(1));
                if (epoch > lastEpoch[0]) { // one sub-task per epoch: counted when the next epoch starts (or at the end)
                    long now = System.currentTimeMillis();
                    if (lastEpochTime[0] > 0) epochMs[0] = (double) (now - lastEpochTime[0]) / (epoch - lastEpoch[0]); // pace of copies from a remote host
                    lastEpochTime[0] = now;
                    if (progress != null) for (int i = Math.max(1, lastEpoch[0]); i < epoch; ++i) progress.incrementProgress();
                    lastEpoch[0] = epoch;
                    message(line.trim());
                }
            } else if (!line.contains("ETA") && !line.contains("step -")) logger.info("training: {}", line);
            if (line.contains("Error") || line.contains("Traceback") || line.contains("out-of-date")) message(line);
            if (line.contains("script version is out-of-date")) outdated = true;
        };
        RunFollower follower = new RunFollower(run, out).setDurations(() -> stepNumber > 0 ? epochMs[0] / stepNumber : Double.NaN, () -> epochMs[0]);
        Thread stopWatcher = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                if (Core.isStopRequested()) {
                    message("Stopping training");
                    run.stop();
                    return;
                }
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "training-task-stop");
        stopWatcher.setDaemon(true);
        stopWatcher.start();
        try {
            Integer code = follower.follow();
            if (progress != null && lastEpoch[0] > 0) progress.incrementProgress();
            return code;
        } finally {
            stopWatcher.interrupt();
        }
    }

    @Override
    public void publishErrors() {
        if (ui == null) return;
        for (String e : errors) ui.setMessage("Training task " + workDir + ": " + e);
    }

    @Override
    public JSONObject toJSONEntry() {
        JSONObject res = new JSONObject();
        res.put("class", TrainingTask.class.getName());
        res.put("workDir", workDir);
        if (host != null) res.put("host", host);
        if (model != null) res.put("model", model);
        if (container != null) res.put("container", container);
        return res;
    }

    @Override
    public void initFromJSONEntry(JSONObject data) {
        workDir = (String) data.get("workDir");
        host = (String) data.get("host");
        model = (String) data.get("model");
        container = data.get("container");
    }

    @Override
    public TrainingTask duplicate() {
        TrainingTask res = new TrainingTask();
        res.initFromJSONEntry(toJSONEntry());
        return res;
    }

    @Override
    public String toString() {
        String c = container instanceof JSONObject && ((JSONObject) container).get("action") != null ? String.valueOf(((JSONObject) container).get("action")) : "";
        return "Training" + (model != null ? " " + model : "") + ": " + workDir + (c.isEmpty() ? "" : " [" + c + "]") + (host != null ? " on " + host : "");
    }
}
