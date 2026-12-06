package bacmman.core.training;

import bacmman.configuration.parameters.FloatParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.TextParameter;
import bacmman.core.Core;
import bacmman.core.DockerGateway;
import bacmman.plugins.DLEngine;
import bacmman.ui.PropertyUtils;
import bacmman.utils.UnaryPair;
import bacmman.utils.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static bacmman.core.DockerGateway.formatDockerTag;

/**
 * Jobs run in a docker container: the working directory is mounted at /data, the temporary directory at /dataTemp, other
 * directories at /data0, /data1...
 */
public class DockerTrainingContainer implements TrainingContainer {
    private static final Logger logger = LoggerFactory.getLogger(DockerTrainingContainer.class);
    public static final String NAME = "Docker";
    public static final String DATA = "/data", DATA_TEMP = "/dataTemp";
    protected final TextParameter gpuList = new TextParameter("Visible GPU List", "0", true, true).setHint("GPUs used by the container: comma-separated list of GPU numbers, as listed by the command nvidia-smi (e.g. 0 or 0,1). Leave empty to run on the CPU only.<br>Technical: determines the <em>visible</em> to <em>virtual</em> mapping of GPU devices");
    protected final FloatParameter shmSizeGb = new FloatParameter("Shared Memory Size", 8).setLowerBound(1).setHint("Memory (GB) that the container can use to share data between processes (e.g. to load the training dataset once for all data-loading workers). Increase it if training fails with an out-of-memory error of /dev/shm, decrease it if the computer has little memory.<br>Technical: size of /dev/shm in the container");
    protected Supplier<DockerGateway> gatewaySupplier = () -> Core.getCore().getDockerGateway();

    public DockerTrainingContainer() {
        PropertyUtils.setPersistent(gpuList, PropertyUtils.DOCKER_GPU_LIST);
        PropertyUtils.setPersistent(shmSizeGb, PropertyUtils.DOCKER_SHM_GB);
    }

    public DockerTrainingContainer setGatewaySupplier(Supplier<DockerGateway> gatewaySupplier) {
        this.gatewaySupplier = gatewaySupplier;
        return this;
    }

    public DockerGateway getGateway() {
        return gatewaySupplier.get();
    }

    @Override
    public String getName() {
        return NAME;
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{gpuList, shmSizeGb};
    }

    public int[] getGPUs() {
        return DLEngine.parseGPUList(gpuList.getValue());
    }

    public double getShmSizeGb() {
        return shmSizeGb.getDoubleValue();
    }

    @Override
    public boolean mapsPaths() {
        return true;
    }

    @Override
    public String unavailableReason() {
        DockerGateway g = getGateway();
        if (g == null || !g.dockerStarted()) return "Docker is not reachable: is Docker installed and started?";
        return null;
    }

    /**
     * Builds the image of the environment if it is not installed (or removes and re-builds it if {@link Environment#update})
     * @return tag of the image, null if it could not be built
     */
    public static String ensureImage(DockerGateway gateway, Environment env, Log log) {
        DockerGateway.DockerImage currentImage = env.image;
        if (currentImage == null) {
            log.message("No docker image selected");
            return null;
        }
        boolean isInstalled = currentImage.isInstalled();
        if (env.update && isInstalled) { // remove existing image -> important to update the script, otherwise the old version is reused
            boolean rem = gateway.removeImage(currentImage.getId());
            if (!rem) {
                log.message("Need to update image " + currentImage.getTag() + " but it cannot be removed. Stop all containers and restart command");
                return null;
            }
            isInstalled = false;
            logger.debug("update image: {} id={} removed: {}", currentImage.getImageName(), currentImage.getId(), rem);
        }
        if (isInstalled) return currentImage.getTag();
        String dockerfileName = currentImage.getFileName();
        if (dockerfileName == null) {
            log.message("Image " + currentImage.getTag() + " is not installed and no dockerfile is available to build it");
            return null;
        }
        Path dir = null;
        try {
            dir = Files.createTempDirectory("bacmman-docker-build");
            String dockerFilePath = dir.resolve("Dockerfile").toString();
            String tag = formatDockerTag(dockerfileName);
            Utils.extractResourceFile(env.resourceClass, "/dockerfiles/" + dockerfileName, dockerFilePath);
            log.message("Building docker image: " + tag);
            Consumer<String> out = log::output;
            return gateway.buildImage(tag, new File(dockerFilePath), out, log::error, log::progress);
        } catch (IOException e) {
            log.message("Could not build docker image: " + e.getMessage());
            logger.error("Error while extracting resources", e);
            return null;
        } catch (RuntimeException e) {
            if (e.getMessage() != null && e.getMessage().toLowerCase().contains("permission denied")) {
                log.message("Could not build docker image: permission denied. On linux try to run : >sudo chmod 666 /var/run/docker.sock");
                logger.error("Error connecting with Docker: Permission denied. On linux try to run : >sudo chmod 666 /var/run/docker.sock", e);
            } else {
                log.message("Error Building image " + e.getMessage());
                logger.error("Error ensure image", e);
            }
            return null;
        } finally {
            if (dir != null) Utils.deleteDirectory(dir.toFile());
        }
    }

    @Override
    public Session start(Environment env, Path workDir, Path tempDir, Map<String, String> otherDirs, Log log) {
        DockerGateway gateway = getGateway();
        String reason = unavailableReason();
        if (reason != null) {
            log.message(reason);
            return null;
        }
        String image = ensureImage(gateway, env, log);
        if (image == null) return null;
        Map<String, String> mounts = new LinkedHashMap<>();
        mounts.put(workDir.toString(), DATA);
        if (tempDir != null) mounts.put(tempDir.toString(), DATA_TEMP);
        if (otherDirs != null) mounts.putAll(otherDirs);
        List<UnaryPair<String>> mountList = new ArrayList<>();
        mounts.forEach((l, c) -> mountList.add(new UnaryPair<>(l, c)));
        try {
            String id = gateway.createContainer(image, getShmSizeGb(), getGPUs(), null, null, mountList.toArray(new UnaryPair[0]));
            if (id == null) return null;
            return new DockerSession(gateway, id, workDir, mounts, DATA, tempDir == null ? null : DATA_TEMP);
        } catch (RuntimeException e) {
            if (e.getMessage() != null && e.getMessage().toLowerCase().contains("permission denied")) {
                log.message("Error trying to start container: permission denied. On linux try to run : >sudo chmod 666 /var/run/docker.sock");
            } else {
                log.message("Error trying to start container: " + e.getMessage());
            }
            logger.error("Error trying to start container", e);
            return null;
        }
    }

    @Override
    public Run attach(org.json.simple.JSONObject json, AbstractRun.RemoteFiles remote) {
        DockerGateway gateway = remote instanceof bacmman.core.remote.RemoteDockerExecution ? ((bacmman.core.remote.RemoteDockerExecution) remote).getGateway() : getGateway();
        if (gateway == null) return null;
        String id = (String) json.get("container");
        if (id == null || !gateway.isContainerRunning(id)) return null; // container stopped: the run cannot be followed (its results are in the working directory)
        DockerSession session = new DockerSession(gateway, id, AbstractRun.workDir(json), new HashMap<>(), DATA, null);
        return session.attachRun(json, remote);
    }

    /**
     * A docker container: commands run in it with {@link #start}
     */
    public static class DockerSession implements Session {
        DockerGateway gateway;
        final String containerId;
        final Path localWorkDir;
        final Map<String, String> mounts;
        final String workDir, tempDir;
        AbstractRun.RemoteFiles remote;
        volatile boolean stopped;

        /**
         * @param localWorkDir local working directory (for remote containers: its copy on the host is mounted at {@code workDir})
         */
        public DockerSession(DockerGateway gateway, String containerId, Path localWorkDir, Map<String, String> mounts, String workDir, String tempDir) {
            this.gateway = gateway;
            this.containerId = containerId;
            this.localWorkDir = localWorkDir;
            this.mounts = mounts;
            this.workDir = workDir;
            this.tempDir = tempDir;
        }

        /** the container runs on a remote host: run files are copied from its working directory */
        public DockerSession setRemote(AbstractRun.RemoteFiles remote) {
            this.remote = remote;
            return this;
        }

        public DockerGateway getGateway() {
            return gateway;
        }

        @Override
        public String path(String localPath) {
            return TrainingContainer.mapPath(mounts, localPath);
        }

        @Override
        public String workDir() {
            return workDir;
        }

        @Override
        public String tempDir() {
            return tempDir;
        }

        @Override
        public Run start(String name, String... cmd) throws IOException {
            Run.prepare(localWorkDir, name);
            String dir = workDir + "/" + Run.RUN_DIR, log = dir + "/" + name + ".log", exit = dir + "/" + name + ".exit";
            try { // previous files of the run removed before starting (remote host: not removed by the local preparation)
                gateway.exec(containerId, s -> {}, s -> {}, false, "sh", "-c", "mkdir -p \"$0\" && chmod a+rwx \"$0\"; rm -f \"$1\" \"$2\"", dir, log, exit);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted");
            }
            List<String> wrapped = Run.wrap("/", log, exit, Arrays.asList(cmd)); // scripts are in the root directory of the image
            DockerRun run = new DockerRun(name);
            Thread t = new Thread(() -> {
                try {
                    gateway.exec(containerId, s -> {}, s -> logger.debug("docker exec: {}", s), false, wrapped.toArray(new String[0]));
                } catch (Exception e) {
                    logger.debug("docker exec ended", e);
                }
            }, "docker-run-" + name);
            t.setDaemon(true);
            t.start();
            return run;
        }

        Run attachRun(org.json.simple.JSONObject json, AbstractRun.RemoteFiles remote) {
            this.remote = remote;
            DockerRun run = new DockerRun((String) json.get("name"));
            run.initFromJSON(json);
            return run;
        }

        class DockerRun extends AbstractRun {
            DockerRun(String name) {
                super(DockerSession.this.localWorkDir, name);
                setRemote(DockerSession.this.remote);
            }

            @Override
            public boolean isAlive() {
                try {
                    return gateway.isContainerRunning(containerId);
                } catch (Exception e) {
                    return false;
                }
            }

            @Override
            public void stop() {
                DockerSession.this.stop();
            }

            @Override
            public org.json.simple.JSONObject toJSON() {
                org.json.simple.JSONObject res = super.toJSON();
                res.put("container", containerId);
                return res;
            }
        }

        @Override
        public void stop() {
            stopped = true;
            try {
                gateway.stopContainer(containerId);
            } catch (Exception e) {
                logger.debug("could not stop container {}", containerId, e);
            }
        }

        @Override
        public boolean isRunning() {
            return !stopped && gateway.isContainerRunning(containerId);
        }

        @Override
        public String getId() {
            return containerId;
        }
    }
}
