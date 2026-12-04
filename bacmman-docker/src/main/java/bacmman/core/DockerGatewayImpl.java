package bacmman.core;

import bacmman.docker.ExecResultCallback;
import bacmman.docker.LogContainerResultCallback;
import bacmman.docker.PullImageResultCallback;
import bacmman.data_structure.DiskBackedImageManagerProvider;
import bacmman.data_structure.DiskBackedImageManagerProvider.OwnedDirectory;
import bacmman.plugins.DLEngine;
import bacmman.ui.PropertyUtils;
import bacmman.utils.UnaryPair;
import bacmman.utils.Utils;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.*;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.*;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.transport.DockerHttpClient;
import com.github.dockerjava.zerodep.ZerodepDockerHttpClient;
//import com.github.dockerjava.httpclient5.ApacheDockerHttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import static bacmman.core.DockerGateway.*;
import static bacmman.core.DockerGateway.filterOutANSIEscapeSequences;


public class DockerGatewayImpl implements DockerGateway {
    private static final Logger logger = LoggerFactory.getLogger(DockerGatewayImpl.class);
    static String defaultHostUnix = "unix:///var/run/docker.sock";
    static String defaultHostWindows = "docker.for.unix.localhost";
    DockerClient dockerClient;
    URI dockerHost;
    /** docker daemon endpoint set explicitly (e.g. remote daemon socket forwarded over ssh), null: default endpoint */
    final String dockerHostOverride;
    DockerGatewayImpl() {
        this(null);
    }

    /**
     * @param dockerHost docker daemon endpoint (e.g. unix:///tmp/bacmman-docker-host.sock), null: default endpoint (environment / docker configuration)
     */
    public DockerGatewayImpl(String dockerHost) {
        this.dockerHostOverride = dockerHost;
        initClient(null, null);
    }

    @Override
    public DockerGateway connect(String dockerHost) {
        return new DockerGatewayImpl(dockerHost);
    }
    public void authenticate(String user, String token) {
        initClient(user, token);
    }
    protected void initClient(String user, String token) {
        //String dockerHost = PropertyUtils.get("docker_host", Utils.isUnix() ? defaultHostUnix : defaultHostWindows);
        DefaultDockerClientConfig.Builder configBuilder = DefaultDockerClientConfig.createDefaultConfigBuilder()
                .withDockerTlsVerify(false);
        if (dockerHostOverride != null) configBuilder = configBuilder.withDockerHost(dockerHostOverride);
        if (user!=null && token !=null) {
            configBuilder = configBuilder.withRegistryUsername(user).withRegistryPassword(token);
        }
        DockerClientConfig config = configBuilder.build();
        dockerHost = config.getDockerHost();
        //DockerHttpClient httpClient = new ApacheDockerHttpClient.Builder()
        DockerHttpClient httpClient = new ZerodepDockerHttpClient.Builder()
                .dockerHost(config.getDockerHost())
                .sslConfig(config.getSSLConfig())
                .maxConnections(100)
                .connectionTimeout(Duration.ofSeconds(30))
                .responseTimeout(Duration.ofSeconds(45))
                .build();
        dockerClient = DockerClientImpl.getInstance(config, httpClient);
    }

    /**
     * Fast check that the docker daemon endpoint exists, to avoid connection attempts that are slow to fail: on Windows, connecting to a named pipe that does not exist is retried until timeout (at least 10s).
     * @return false if the endpoint is a named pipe or unix socket that does not exist. true otherwise (other endpoints, or if the check could not be performed)
     */
    protected boolean endpointExists() {
        if (dockerHost == null || dockerHost.getScheme() == null) return true;
        try {
            switch (dockerHost.getScheme()) {
                case "npipe": { // e.g. npipe:////./pipe/docker_engine
                    String path = dockerHost.getPath();
                    if (path == null) return true;
                    String pipeName = path.substring(path.lastIndexOf('/') + 1);
                    return namedPipeExists(pipeName);
                }
                case "unix": {
                    String path = dockerHost.getPath();
                    return path == null || new File(path).exists();
                }
                default:
                    return true;
            }
        } catch (RuntimeException e) {
            logger.debug("could not check docker endpoint: {}", dockerHost, e);
            return true;
        }
    }

    /**
     * Windows named pipe. File.list() returns null for the pipe directory, but NIO can list it (without connecting).
     * If listing fails, a single connection attempt is made: unlike docker-java, it does not retry when the pipe is missing.
     */
    static boolean namedPipeExists(String pipeName) {
        try (DirectoryStream<Path> pipes = Files.newDirectoryStream(Paths.get("\\\\.\\pipe\\"))) {
            for (Path p : pipes) {
                Path name = p.getFileName();
                if (pipeName.equalsIgnoreCase(name != null ? name.toString() : p.toString())) return true;
            }
            return false;
        } catch (IOException | RuntimeException e) {
            logger.debug("could not list named pipes: {}", e.toString());
        }
        try (RandomAccessFile pipe = new RandomAccessFile("\\\\.\\pipe\\" + pipeName, "rw")) {
            return true;
        } catch (FileNotFoundException e) {
            logger.debug("named pipe {} not found: {}", pipeName, e.toString());
            return false;
        } catch (IOException | RuntimeException e) {
            return true;
        }
    }

    protected void ensureEndpointExists() {
        if (!endpointExists()) throw new RuntimeException("Could not connect with Docker (" + dockerHost + " not found). " + (Utils.isWindows() ? "Is Docker started ?" : "Is Docker installed and started ?"));
    }

    @Override
    public boolean dockerStarted() {
        if (!endpointExists()) return false;
        try {
            dockerClient.listImagesCmd().exec().stream().filter(i -> i.getRepoTags().length > 0).map(i -> new String[]{i.getRepoTags()[0], i.getId()});
            return true;
        } catch (RuntimeException e ) {
            return false;
        }
    }

    @Override
    public Stream<String[]> listImages() {
        if (!endpointExists()) {
            logger.error("Could not connect with Docker ({} not found). {}", dockerHost, Utils.isWindows() ? "Is Docker started ?" : "Is Docker installed and started ?");
            return Stream.empty();
        }
        try {
            return dockerClient.listImagesCmd().exec().stream().filter(i -> i.getRepoTags().length > 0).map(i -> new String[]{i.getRepoTags()[0], i.getId()});
        } catch (RuntimeException e ) {
            if (e.getMessage().startsWith("java.nio.file.NoSuchFileException")) {
                logger.error("Could not connect with Docker. "+(Utils.isWindows()?" Is Docker started ? " : "Is Docker installed ?"));
                logger.debug("Error connecting with Docker", e);
            }
            return Stream.empty();
        }
    }

    @Override
    public String buildImage(String tag, File dockerFile, Consumer<String> stdOut, Consumer<String> stdErr, BiConsumer<Integer, Integer> stepProgress) {
        ensureEndpointExists();
        bacmman.docker.BuildImageResultCallback buildCb = dockerClient.buildImageCmd(dockerFile)
                .withTags(Collections.singleton(tag)).withPull(true)
                .exec(new bacmman.docker.BuildImageResultCallback(filterOutANSIEscapeSequences(applyToSplit(stdOut)), stdErr, stepProgress));
        return buildCb.awaitImageId();
    }

    @Override
    public boolean pullImage(String image, String version, Consumer<String> stdOut, Consumer<String> stdErr, BiConsumer<Integer, Integer> stepProgress) {
        ensureEndpointExists();
        try {
            if (image.contains("--")) {
                String[] split = image.split("--");
                image = split[0];
                if (version==null) version = formatDockerTag(split[1]);
            }
            PullImageCmd cmd = dockerClient.pullImageCmd(image);
            if (version!=null) cmd = cmd.withTag(version);
            cmd.exec(new PullImageResultCallback(filterOutANSIEscapeSequences(applyToSplit(stdOut)), stdErr, stepProgress)).awaitCompletion();
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
        List<Image> images = dockerClient.listImagesCmd().withImageNameFilter(image).exec();
        return !images.isEmpty();
    }

    @Override
    public boolean removeImage(String imageId) {
        return removeImage(imageId, true);
    }

    private boolean removeImage(String imageId, boolean allowReTry) {
        RemoveImageCmd cmd = dockerClient.removeImageCmd(imageId);
        try {
            cmd.exec();
            return true;
        } catch(ConflictException e) {
            if (false && allowReTry && e.getMessage().contains("Status 409")) {
                // Regex to match the last 12-character hex ID (container ID)
                Pattern pattern = Pattern.compile("container\\s+([a-f0-9]{12})");
                Matcher matcher = pattern.matcher(e.getMessage());
                if (matcher.find()) {
                    String containerId = matcher.group(1);
                    logger.debug("running container: {} extracted from error: {}", containerId,e.getMessage());
                    InspectContainerResponse containerInfo;
                    try {
                        containerInfo = dockerClient.inspectContainerCmd(containerId).exec();
                    } catch (NotFoundException | NoSuchFieldError ex) {
                        containerInfo = null;
                    }
                    logger.debug("container: {} state: {}", containerId, containerInfo!=null?containerInfo.getState() : null);
                    if (containerInfo == null || containerInfo.getState()==null || !containerInfo.getState().getRunning()) {
                        stopContainer(containerId);
                        return removeImage(imageId, false);
                    }
                }
            }
            return false;
        } catch (NotFoundException e) {
            return false;
        }
    }

    @Override
    public Stream<DockerContainer> listContainers() {
        ensureEndpointExists();
        return dockerClient.listContainersCmd().exec().stream()
            .map(c -> new DockerContainer(c.getId(), c.getImageId(), c.getImage(), c.getState(),
                    c.getMounts().stream().map(m -> new UnaryPair<>(m.getSource(), m.getDestination())).collect(Collectors.toList()),
                    c.getPorts()==null? Collections.emptyList() : Arrays.stream(c.getPorts()).map(p -> new UnaryPair<>(p.getPublicPort(), p.getPrivatePort())).collect(Collectors.toList())
            ));
    }

    @SafeVarargs
    @Override
    public final String createContainer(String image, double shmSizeGb, int[] gpuIds, List<UnaryPair<Integer>> portBindingHostToContainer, List<UnaryPair<String>> environmentVariables, UnaryPair<String>... mountDirs) {
        return createContainer(image, shmSizeGb, gpuIds, portBindingHostToContainer, false, environmentVariables, null, mountDirs);
    }

    @SafeVarargs
    @Override
    public final String createContainer(String image, double shmSizeGb, int[] gpuIds, List<UnaryPair<Integer>> portBindingHostToContainer, boolean portsOnLoopback, List<UnaryPair<String>> environmentVariables, String[] command, UnaryPair<String>... mountDirs) {
        ensureEndpointExists();
        HostConfig hostConfig = HostConfig.newHostConfig()
                .withAutoRemove(true)
                .withUlimits(new Ulimit[]{new Ulimit("nofile", 65535L, 65535L)});
                //.withRestartPolicy(RestartPolicy.noRestart())
                //.withDevices(Collections.EMPTY_LIST)
                //.withBlkioDeviceReadBps(Collections.emptyList()).withBlkioDeviceWriteBps(Collections.emptyList()).withBlkioDeviceWriteIOps(Collections.emptyList()).withBlkioDeviceReadIOps(Collections.emptyList()).withBlkioWeightDevice(Collections.emptyList());

        if (gpuIds != null && gpuIds.length==1 && gpuIds[0]==-1) gpuIds = DLEngine.parseGPUList(PropertyUtils.get(PropertyUtils.DOCKER_GPU_LIST, "")); // use default GPU
        if (gpuIds!=null && gpuIds.length>0) {
            DeviceRequest dr = new DeviceRequest().withDriver("nvidia")
                    .withCapabilities(Collections.singletonList(Collections.singletonList("gpu"))).withOptions(Collections.emptyMap())
                    .withDeviceIds(Arrays.stream(gpuIds).boxed().map(s->""+s).collect(Collectors.toList()));
            hostConfig = hostConfig.withDeviceRequests(Collections.singletonList(dr));//.withRuntime("nvidia"); // not working under windows ?
        }
        if (shmSizeGb == 0) shmSizeGb = PropertyUtils.get(PropertyUtils.DOCKER_SHM_GB, 8.);
        hostConfig = hostConfig.withShmSize(Math.round(shmSizeGb * Math.pow(2, 30))); //.withMemorySwappiness(0L); //.withBlkioWeight(1000);
        List<ExposedPort> exposedPorts = new ArrayList<>();
        if (portBindingHostToContainer != null && !portBindingHostToContainer.isEmpty()) {
            Ports portBindings = new Ports();
            for (UnaryPair<Integer> ports : portBindingHostToContainer) {
                ExposedPort exposedPort = ExposedPort.tcp(ports.value);
                portBindings.bind(exposedPort, portsOnLoopback ? Ports.Binding.bindIpAndPort("127.0.0.1", ports.key) : Ports.Binding.bindPort(ports.key));
                exposedPorts.add(exposedPort);
            }
            hostConfig = hostConfig.withPortBindings(portBindings);
        }

        if (mountDirs!=null && mountDirs.length>0) {
            //List<Mount> mounts = Arrays.stream(mountDirs).map(p -> new Mount().withSource(p.key).withTarget(p.value).withType(MountType.BIND)).collect(Collectors.toList());
            //hostConfig = hostConfig.withMounts(mounts);
            Bind[] binds = Arrays.stream(mountDirs).map(p -> new Bind(p.key, new Volume(p.value))).toArray(Bind[]::new);
            hostConfig = hostConfig.withBinds(binds);
        }
        CreateContainerCmd cmd = dockerClient.createContainerCmd(image)
           .withHostConfig(hostConfig)
           .withTty(true);
        if (command != null && command.length > 0) cmd = cmd.withCmd(command);
        if (!exposedPorts.isEmpty()) cmd = cmd.withExposedPorts(exposedPorts); // as docker run -p: a binding is only published if the port is exposed (not declared by all images)
        int defUID = -1;
        int defGID = -1;
        if (environmentVariables != null && !environmentVariables.isEmpty()) {
            defUID = environmentVariables.stream().filter(e -> e.key.contains("UID")).findFirst().map(e -> Integer.parseInt(e.value)).orElse(-1);
            defGID = environmentVariables.stream().filter(e -> e.key.contains("GID")).findFirst().map(e -> Integer.parseInt(e.value)).orElse(-1);
            String[] env = environmentVariables.stream().map(p -> p.key+"="+p.value).toArray(String[]::new);
            cmd = cmd.withEnv(env);
        }
        int uid = defUID < 0 ? Utils.getUID(false, 1000) : defUID;
        int gid = defGID < 0 ? Utils.getUID(true, 1000) : defGID;
        if (uid>=0 && gid>=0) cmd = cmd.withUser(uid+":"+gid);
        CreateContainerResponse container = cmd.exec();
        logger.debug("create container response: {}", container);
        try {
            dockerClient.startContainerCmd(container.getId()).exec();
        } catch (RuntimeException e) {
            if (e.getMessage().contains("nvml error: driver not loaded: unknown")) {
                throw new RuntimeException("GPU not found: ", e);
            } else throw e;
        }

        return container.getId();
    }

    @Override
    public boolean isContainerRunning(String containerId) {
        try {
            InspectContainerResponse response = dockerClient.inspectContainerCmd(containerId).exec();
            return response.getState() != null && Boolean.TRUE.equals(response.getState().getRunning());
        } catch (NotFoundException e) {
            return false;
        }
    }

    @Override
    public void exec(String containerId, Consumer<String> stdOut, Consumer<String> stdErr, boolean remove, String... cmds) throws InterruptedException {
        ExecCreateCmd cmd = dockerClient.execCreateCmd(containerId)
            .withCmd(cmds)
            .withAttachStdout(stdOut!=null)
            .withAttachStderr(stdErr!=null);
        ExecCreateCmdResponse createCmdResponse = cmd.exec();
        try {
            dockerClient.execStartCmd(createCmdResponse.getId()).exec(new ExecResultCallback(filterOutANSIEscapeSequences(applyToSplit(stdOut)), stdErr)).awaitCompletion();
        } finally {
            if (remove) stopContainer(containerId);
        }
    }

    @Override
    public java.io.Closeable followContainerLogs(String containerId, Consumer<String> lines) {
        return dockerClient.logContainerCmd(containerId).withStdOut(true).withStdErr(true).withFollowStream(true)
                .exec(new ResultCallback.Adapter<Frame>() {
                    @Override
                    public void onNext(Frame frame) {
                        try {
                            lines.accept(new String(frame.getPayload(), java.nio.charset.StandardCharsets.UTF_8));
                        } catch (RuntimeException e) {
                            logger.debug("error handling container log", e);
                        }
                    }
                });
    }

    public List<String> logContainer(String containerId, BiPredicate<List<String>, String> stopLogging, boolean stdOut, boolean stdErr) throws InterruptedException {
        LogContainerResultCallback cb = new LogContainerResultCallback(stopLogging);
        dockerClient.logContainerCmd(containerId)
                .withStdOut(stdOut)
                .withStdErr(stdErr)
                .exec(cb);
        cb.latch.await();
        return cb.getLogs();
    }

    @Override
    public void stopContainer(String containerId) {
        try {
            dockerClient.stopContainerCmd(containerId).exec();
        } catch (NotFoundException e) {

        }
        try {
            dockerClient.removeContainerCmd(containerId).withForce(true).exec();
        } catch (ConflictException e) {
            if (!e.getMessage().contains("is already in progress")) throw e;
        } catch (NotFoundException e) {}
    }


    @Override
    public void copyToContainer(String containerId, Path localFile, String containerDir, String targetName, int uid, int gid) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream((int)Math.min(Integer.MAX_VALUE - 1024, Files.size(localFile) + 1024));
        try (org.apache.commons.compress.archivers.tar.TarArchiveOutputStream tar = new org.apache.commons.compress.archivers.tar.TarArchiveOutputStream(bos)) {
            tar.setLongFileMode(org.apache.commons.compress.archivers.tar.TarArchiveOutputStream.LONGFILE_POSIX);
            tar.setBigNumberMode(org.apache.commons.compress.archivers.tar.TarArchiveOutputStream.BIGNUMBER_POSIX);
            org.apache.commons.compress.archivers.tar.TarArchiveEntry entry = new org.apache.commons.compress.archivers.tar.TarArchiveEntry(targetName);
            entry.setSize(Files.size(localFile));
            entry.setMode(0100666); // regular file, read / write for all: the container user may differ from the owner
            entry.setModTime(System.currentTimeMillis());
            if (uid >= 0) entry.setUserId(uid);
            if (gid >= 0) entry.setGroupId(gid);
            tar.putArchiveEntry(entry);
            Files.copy(localFile, tar);
            tar.closeArchiveEntry();
            tar.finish();
        }
        try {
            dockerClient.copyArchiveToContainerCmd(containerId).withRemotePath(containerDir).withTarInputStream(new java.io.ByteArrayInputStream(bos.toByteArray())).exec();
        } catch (RuntimeException e) {
            throw new IOException("Could not copy " + localFile + " to container: " + e.getMessage(), e);
        }
    }

    @Override
    public long copyFromContainer(String containerId, String containerPath, Path localFile) throws IOException {
        java.io.InputStream in;
        try {
            in = dockerClient.copyArchiveFromContainerCmd(containerId, containerPath).exec();
        } catch (NotFoundException e) {
            return -1;
        } catch (RuntimeException e) {
            throw new IOException("Could not copy " + containerPath + " from container: " + e.getMessage(), e);
        }
        try (org.apache.commons.compress.archivers.tar.TarArchiveInputStream tar = new org.apache.commons.compress.archivers.tar.TarArchiveInputStream(in)) {
            org.apache.commons.compress.archivers.tar.TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) {
                if (!entry.isFile()) continue;
                Path tmp = localFile.resolveSibling(localFile.getFileName().toString() + ".part");
                Files.copy(tar, tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                long modTime = entry.getModTime().getTime();
                Files.move(tmp, localFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                return modTime;
            }
            return -1;
        }
    }

    // directories to exchange data with containers
    static final String DATA_DIR_PREFIX = "bacmman_docker_";
    static final String DATA_DIR_NAME = "dockerData";
    static final Path SHM = Paths.get("/dev/shm");
    static final long LEFTOVER_MIN_AGE_MS = 24 * 3600 * 1000L; // for directories without lock file

    /**
     * @return directory where docker containers exchange data when shared memory is not available
     */
    @Override
    public Path getDataDirectory(Path outputImageDir) {
        return DiskBackedImageManagerProvider.getTempParent(outputImageDir).resolve(DATA_DIR_NAME);
    }

    /**
     * Creates a data directory in use until the returned object is closed: in shared memory if available, otherwise in {@link #getDataDirectory(Path)}
     */
    @Override
    public OwnedDirectory createDataDirectory(Path outputImageDir) throws IOException {
        Path parent = DockerGateway.hasShm() ? SHM : getDataDirectory(outputImageDir);
        return DiskBackedImageManagerProvider.createOwnedDirectory(parent, DATA_DIR_PREFIX);
    }

    /**
     * Removes data directories left over (e.g. after a crash) in shared memory and in the data directory of the dataset. Directories in use (by any process) are kept.
     */
    @Override
    public void deleteDataLeftovers(Path outputImageDir) {
        if (outputImageDir != null) DiskBackedImageManagerProvider.deleteUnusedDirectories(getDataDirectory(outputImageDir), DockerGatewayImpl::isDataDirectory, DockerGatewayImpl::isLeftover);
        if (DockerGateway.hasShm()) DiskBackedImageManagerProvider.deleteUnusedDirectories(SHM, DockerGatewayImpl::isDataDirectory, DockerGatewayImpl::isLeftover);
        removeEmptyDataDirectory(outputImageDir);
    }

    @Override
    public void removeEmptyDataDirectory(Path outputImageDir) {
        if (outputImageDir != null) DiskBackedImageManagerProvider.deleteIfEmpty(getDataDirectory(outputImageDir));
    }

    static boolean isDataDirectory(Path dir) {
        String name = dir.getFileName().toString();
        return name.startsWith(DATA_DIR_PREFIX) || name.matches("[0-9a-f]{24}"); // directories of previous versions are named by a 24-character id
    }

    /**
     * Directory without lock: lock not supported by the file system, or created by a previous version. Removed when not modified for 24h, and for previous versions, only if it contains files of docker engines
     */
    static boolean isLeftover(Path dir) {
        if (DiskBackedImageManagerProvider.getTimeSinceModification(dir) < LEFTOVER_MIN_AGE_MS) return false;
        if (dir.getFileName().toString().startsWith(DATA_DIR_PREFIX)) return true;
        try (Stream<Path> s = Files.list(dir)) {
            return s.map(f -> f.getFileName().toString()).anyMatch(n -> n.equals("bacmman_dl_server.py") || n.equals("model_specs.json") || n.endsWith(".h5"));
        } catch (IOException e) {
            return false;
        }
    }
}
