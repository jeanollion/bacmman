package bacmman.core.remote;

import bacmman.core.DockerGateway;
import bacmman.utils.UnaryPair;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.function.Consumer;

/**
 * A docker job of the training tab (training, human-in-the-loop training) run on a remote host (ssh), while the configuration and the results stay on this computer.
 * <ul>
 *     <li>docker: shared connection to the daemon of the host ({@link RemoteDocker}): images, containers and logs are handled as for a local daemon</li>
 *     <li>the training directory is copied to the work directory of the host (rsync, incremental), and mounted at the same container path as locally (/data); files outside it (e.g. datasets, model to load) are copied to directories of the host mounted at the same container paths as locally</li>
 *     <li>the container runs as the user of the host, so that files it writes belong to that user</li>
 *     <li>at the end, results are copied back to the local training directory, without replacing newer local files</li>
 * </ul>
 */
public class RemoteDockerExecution implements AutoCloseable, bacmman.core.training.AbstractRun.RemoteFiles {
    static final Logger logger = LoggerFactory.getLogger(RemoteDockerExecution.class);
    public static final String CONTAINER_DATA = "/data", MOUNTS_DIR = ".mounts";
    protected final RemoteHost host;
    protected final DockerGateway localGateway;
    protected final Path localWd;
    protected final Consumer<String> log;
    protected DockerGateway gateway;
    protected String remoteWd;
    protected int uid = -1, gid = -1;
    protected final Map<String, String> mounts = new LinkedHashMap<>(); // remote dir -> container dir

    /**
     * @param localGateway local docker gateway (used to connect to the daemon of the host, and to copy local images)
     * @param localWd local training directory (mounted at /data)
     */
    public RemoteDockerExecution(RemoteHost host, DockerGateway localGateway, Path localWd, Consumer<String> log) {
        this.host = Objects.requireNonNull(host);
        this.localGateway = localGateway; // may be null without docker
        this.localWd = localWd.toAbsolutePath().normalize();
        this.log = log == null ? s -> {} : log;
    }

    protected boolean useDocker = true;

    /**
     * @param useDocker false: training does not run in a docker container of the host (e.g. python environment): no connection to the docker daemon
     */
    public RemoteDockerExecution setUseDocker(boolean useDocker) {
        this.useDocker = useDocker;
        return this;
    }

    public RemoteHost getHost() {
        return host;
    }

    /**
     * Connects to the docker daemon of the host (shared connection) and creates the training directory on the host
     */
    public RemoteDockerExecution connect() throws IOException {
        log.accept("Connecting to " + host.getName() + "...");
        RemoteHost.Result id = host.execShell(60, null, null, "id -u && id -g");
        if (!id.ok()) throw new IOException("Could not connect to " + host.getName() + ": " + id);
        String[] ids = id.stdout.trim().split("\\s+");
        uid = Integer.parseInt(ids[0]);
        gid = Integer.parseInt(ids[1]);
        remoteWd = absolutePath(host.getRemotePath("dnn_training", remoteName(localWd)));
        if (useDocker) gateway = RemoteDocker.connect(host, localGateway).getGateway();
        logger.debug("remote docker execution: host {} wd {} uid {} gid {}", host.getName(), remoteWd, uid, gid);
        return this;
    }

    /**
     * @return name of the directory of the training directory on the host: unique per local directory
     */
    public static String remoteName(Path localWd) {
        String name = localWd.getFileName() == null ? "root" : localWd.getFileName().toString().replaceAll("[^A-Za-z0-9_.-]", "_");
        return name + "_" + Integer.toHexString(localWd.toString().hashCode());
    }

    protected String absolutePath(String remotePath) throws IOException {
        RemoteHost.Result r = host.execShell(60, null, null, "mkdir -p " + RemoteHost.quote(remotePath) + " && cd " + RemoteHost.quote(remotePath) + " && pwd");
        if (!r.ok()) throw new IOException("Could not create " + remotePath + " on " + host.getName() + ": " + r);
        return r.stdout.trim();
    }

    /**
     * @return gateway connected to the docker daemon of the host
     */
    public DockerGateway getGateway() {
        return gateway;
    }

    public String getRemoteWorkingDirectory() {
        return remoteWd;
    }

    public Path getLocalWorkingDirectory() {
        return localWd;
    }

    @Override
    public String getHostName() {
        return host.getName();
    }

    /**
     * Copies a file of the working directory of the host to the local working directory (incremental), nothing if it does not exist
     */
    @Override
    public void pull(String relativePath) throws IOException {
        host.pullFile(remoteWd + "/" + relativePath, localWd.resolve(relativePath), new RemoteHost.Sync().compress(!isUncompressed(Paths.get(relativePath))));
    }

    /**
     * Copies the local training directory to the host (incremental)
     * @param excludes rsync patterns of files not copied (e.g. "/dataset.h5")
     */
    public void pushWorkingDirectory(Collection<String> excludes) throws IOException {
        log.accept("Copying the training directory to " + host.getName() + "...");
        // incremental: only modified files are sent, and only the modified parts of large files (rsync delta transfer).
        // datasets (HDF5, already compressed) are sent in a second pass without compression
        RemoteHost.Sync sync = new RemoteHost.Sync().exclude("/" + MOUNTS_DIR + "/", "/docker/", "*.part", "/" + bacmman.core.training.Run.RUN_DIR + "/").exclude(UNCOMPRESSED);
        for (String e : excludes) sync.exclude(e);
        host.push(localWd, remoteWd, sync);
        RemoteHost.Sync data = new RemoteHost.Sync().compress(false).exclude("/" + MOUNTS_DIR + "/", "/docker/", "*.part", "/" + bacmman.core.training.Run.RUN_DIR + "/");
        for (String e : excludes) data.exclude(e);
        data.include("*/").include(UNCOMPRESSED).exclude("*");
        host.push(localWd, remoteWd, data);
    }

    /** files sent without compression */
    static final String[] UNCOMPRESSED = new String[]{"*.h5", "*.hdf5", "*.keras", "*.zip", "*.gz", "*.npz", "*.tif", "*.tiff", "*.png"};
    public static final String DATASETS_DIR = ".datasets";

    /**
     * @return directory of the host where the files of a local directory outside the training directory are copied: the same for all trainings (a dataset used by several trainings is copied once), and fixed, so that copies are incremental
     */
    public String remoteDirectoryOf(Path localDir) throws IOException {
        return absolutePath(host.getRemotePath("dnn_training", DATASETS_DIR, remoteName(localDir.toAbsolutePath().normalize())));
    }

    /**
     * Copies local files of a directory outside the training directory to the host (incremental, see {@link #remoteDirectoryOf(Path)})
     * @return directory of the host
     */
    public String pushFiles(Path localDir, Collection<Path> localFiles) throws IOException {
        String remoteDir = remoteDirectoryOf(localDir);
        if (!localFiles.isEmpty()) log.accept("Copying " + localFiles.size() + " file(s) to " + host.getName() + "...");
        for (Path f : localFiles) host.pushFile(f, remoteDir, new RemoteHost.Sync().compress(!isUncompressed(f)));
        return remoteDir;
    }

    static boolean isUncompressed(Path f) {
        String n = f.getFileName().toString().toLowerCase();
        for (String p : UNCOMPRESSED) if (n.endsWith(p.substring(1))) return true;
        return false;
    }

    /**
     * Copies local files (e.g. a dataset or a model file outside the training directory) to a directory of the host mounted at {@param containerDir}
     */
    public void addMount(String containerDir, Path localDir, Collection<Path> localFiles) throws IOException {
        String remoteDir = pushFiles(localDir, localFiles);
        mounts.put(remoteDir, containerDir);
    }

    /**
     * @return mounts of the container: host directory -> container directory (training directory and directories added by {@link #addMount})
     */
    public List<UnaryPair<String>> getMounts() {
        List<UnaryPair<String>> res = new ArrayList<>();
        res.add(new UnaryPair<>(remoteWd, CONTAINER_DATA));
        mounts.forEach((r, c) -> res.add(new UnaryPair<>(r, c)));
        return res;
    }

    /**
     * @return environment variables setting the user of the container (user of the host)
     */
    public List<UnaryPair<String>> getContainerUser() {
        return Arrays.asList(new UnaryPair<>("BACMMAN_UID", Integer.toString(uid)), new UnaryPair<>("BACMMAN_GID", Integer.toString(gid)));
    }

    /**
     * Ensures that the image is available on the host: if it is missing there but present locally, it is copied (docker save | docker load)
     * @return whether the image is available on the host
     */
    public boolean ensureImage(String tag) throws IOException {
        if (hasImage(gateway, tag)) return true;
        if (!hasImage(localGateway, tag)) return false;
        log.accept("Copying docker image " + tag + " to " + host.getName() + " (can take several minutes)...");
        RemoteHost.Result r = host.pipeFromLocal(Arrays.asList("docker", "save", tag), "docker load", 0, null);
        if (!r.ok()) throw new IOException("Could not copy image " + tag + " to " + host.getName() + ": " + r);
        return hasImage(gateway, tag);
    }

    public static boolean hasImage(DockerGateway g, String tag) {
        String t = tag.contains(":") ? tag : tag + ":latest";
        return g.listImages().anyMatch(i -> i[0].equals(t) || i[1].equals(tag) || i[1].startsWith("sha256:" + tag)); // tag or (short) image id
    }

    /**
     * Copies the results (weights, exported model, logs…) to the local training directory, without replacing newer local files
     * @param excludes rsync patterns of files not copied back
     */
    public void pullResults(String... excludes) throws IOException {
        log.accept("Copying training results from " + host.getName() + "...");
        RemoteHost.Sync sync = new RemoteHost.Sync().update(true).exclude("/" + MOUNTS_DIR + "/", "*.tmp", "*.part");
        sync.exclude(excludes);
        host.pull(remoteWd, localWd, sync);
    }

    /**
     * The connection to the docker daemon is shared and stays open (see {@link RemoteDocker#closeAll()})
     */
    @Override
    public void close() {
    }
}
