package bacmman.hitl;

import bacmman.core.DockerGateway;
import bacmman.core.remote.RemoteDockerExecution;
import bacmman.core.remote.RemoteHost;
import bacmman.utils.UnaryPair;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Human-in-the-loop training in a docker container of a remote host (ssh), while annotation and predictions (manual segmenter) stay on this computer.
 * <ul>
 *     <li>docker: the docker socket of the host is forwarded over ssh ({@link #getGateway()}): images, containers and logs are handled as for a local daemon</li>
 *     <li>training directory: copied to the work directory of the host (rsync), with mounts at the same container paths as locally (/data, /hitl_exchange, /dataN)</li>
 *     <li>during the session ({@link ExchangeRelay}): samples / manifest (manifest last) and control file are pushed when written (rsync); status file and model specs are pulled periodically; prediction requests are copied in and out of the container through the docker connection (low latency)</li>
 *     <li>at the end: results (weights, exported model, status) are pulled back to the local training directory, without replacing newer local files</li>
 * </ul>
 * The container runs as the user of the host, so that files it writes in the work directory belong to that user.
 */
public class RemoteHITLExecution extends RemoteDockerExecution implements ExchangeRelay {
    static final Logger logger = LoggerFactory.getLogger(RemoteHITLExecution.class);
    public static final String CONTAINER_EXCHANGE = "/hitl_exchange";

    /**
     * @return exchange directory as seen by the training process: in the container (docker) or on the host (python environment)
     */
    public String getRemoteExchange() {
        return remoteExchange;
    }

    public String getExchangeDirectory() {
        return useDocker ? CONTAINER_EXCHANGE : remoteExchange;
    }

    /**
     * @param remoteExchange exchange directory of the host of a session started earlier (to attach to it), null: a new one is created at connection
     */
    public RemoteHITLExecution setRemoteExchange(String remoteExchange) {
        this.presetExchange = remoteExchange;
        return this;
    }
    String presetExchange;
    static final long POLL_MS = 100, SPECS_MS = 1000, STATUS_MS = 2000;
    // files of the local training directory that are not sent: written by the training process, local state of the session, or sent separately (manifest)
    static final String[] HITL_DIR_EXCLUDES = new String[]{"/" + HITLSession.SAMPLES_DIR + "/" + HITLSession.MANIFEST, "/" + HITLSession.STATUS, "/hitl_weights*", "/exchange/", "*.tmp", "*.part", "/" + HITLSession.CROPS, "/" + HITLSession.EXPORTED};

    final Path localHitlDir;
    String remoteExchange;
    boolean exchangeInShm;
    volatile String containerId;
    volatile Path localExchange;
    ScheduledExecutorService poller;
    ExecutorService pushExecutor, requestExecutor;
    final AtomicBoolean pushPending = new AtomicBoolean(false);
    volatile boolean closed;
    long specsModTime = -1;

    /**
     * @param localGateway local docker gateway, used to connect to the daemon of the host
     * @param localWd local training directory (mounted at /data)
     */
    public RemoteHITLExecution(RemoteHost host, DockerGateway localGateway, Path localWd, Consumer<String> log) {
        super(host, localGateway, localWd, log);
        this.localHitlDir = this.localWd.resolve(HITLSession.HITL_DIR);
    }

    /**
     * Connects to the docker daemon of the host and creates the directories of the session on the host (exchange directory in shared memory if available)
     */
    @Override
    public RemoteHITLExecution connect() throws IOException {
        super.connect();
        String sessionId = Long.toHexString(System.currentTimeMillis()) + Integer.toHexString(new Random().nextInt(1 << 16));
        RemoteHost.Result ex = presetExchange != null ? host.execShell(60, null, null, "mkdir -p " + RemoteHost.quote(presetExchange) + " && echo " + RemoteHost.quote(presetExchange))
                : host.execShell(60, null, null, "if [ -d /dev/shm ] && [ -w /dev/shm ]; then d=/dev/shm/bacmman_hitl_" + sessionId + "; else d=" + RemoteHost.quote(remoteWd + "/" + HITLSession.HITL_DIR + "/exchange") + "; fi; mkdir -p \"$d\" && echo \"$d\"");
        if (!ex.ok()) throw new IOException("Could not create the exchange directory on " + host.getName() + ": " + ex);
        remoteExchange = ex.stdout.trim();
        exchangeInShm = remoteExchange.startsWith("/dev/shm/");
        logger.debug("remote HITL: host {} wd {} exchange {}", host.getName(), remoteWd, remoteExchange);
        return this;
    }

    /**
     * Copies the local training directory to the host (incremental). The manifest of samples is copied last.
     * @param excludes paths relative to the training directory that are not copied (e.g. extracted datasets, not used in human-in-the-loop mode)
     */
    @Override
    public void pushWorkingDirectory(Collection<String> excludes) throws IOException {
        List<String> ex = new ArrayList<>();
        ex.add("/" + HITLSession.HITL_DIR + "/exchange/");
        ex.add("/" + HITLSession.HITL_DIR + "/" + HITLSession.SAMPLES_DIR + "/" + HITLSession.MANIFEST);
        for (String e : excludes) ex.add(e.startsWith("/") || e.startsWith("*") ? e : "/" + e.replace('\\', '/'));
        super.pushWorkingDirectory(ex);
        pushManifest();
    }

    void pushManifest() throws IOException {
        Path manifest = localHitlDir.resolve(HITLSession.SAMPLES_DIR).resolve(HITLSession.MANIFEST);
        if (Files.exists(manifest)) host.pushFile(manifest, remoteWd + "/" + HITLSession.HITL_DIR + "/" + HITLSession.SAMPLES_DIR);
    }

    /**
     * @return mounts of the container: training directory, exchange directory and added mounts
     */
    @Override
    public List<UnaryPair<String>> getMounts() {
        List<UnaryPair<String>> res = super.getMounts();
        res.add(1, new UnaryPair<>(remoteExchange, CONTAINER_EXCHANGE));
        return res;
    }

    // -------- relay --------

    /**
     * Starts relaying the files of the session with the container
     * @param localExchange local exchange directory of the session (prediction requests, model specs)
     */
    public void startRelay(String containerId, Path localExchange) {
        this.containerId = containerId;
        this.localExchange = localExchange;
        poller = Executors.newScheduledThreadPool(1, daemon("RemoteHITLPoller"));
        pushExecutor = Executors.newSingleThreadExecutor(daemon("RemoteHITLPush"));
        requestExecutor = Executors.newFixedThreadPool(2, daemon("RemoteHITLRequest"));
        poller.scheduleWithFixedDelay(this::pollSpecs, 0, SPECS_MS, TimeUnit.MILLISECONDS);
        poller.scheduleWithFixedDelay(this::pollStatus, STATUS_MS, STATUS_MS, TimeUnit.MILLISECONDS);
        hitlDirChanged(); // annotations exported during startup
    }

    static ThreadFactory daemon(String name) {
        return r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        };
    }

    @Override
    public void hitlDirChanged() {
        if (closed || pushExecutor == null) return;
        if (!pushPending.compareAndSet(false, true)) return; // a push is already scheduled: it will include this change
        pushExecutor.submit(() -> {
            pushPending.set(false); // modifications made during the push trigger a new push
            try {
                String remoteHitl = remoteWd + "/" + HITLSession.HITL_DIR;
                // samples first (removed samples are deleted on the host), then other files (control), manifest last. Files written by the training process in the training directory are never deleted
                Path samples = localHitlDir.resolve(HITLSession.SAMPLES_DIR);
                if (Files.isDirectory(samples)) host.push(samples, remoteHitl + "/" + HITLSession.SAMPLES_DIR, new RemoteHost.Sync().delete(true).exclude("/" + HITLSession.MANIFEST, "*.tmp", "*.part"));
                host.push(localHitlDir, remoteHitl, new RemoteHost.Sync().exclude(HITL_DIR_EXCLUDES).exclude("/" + HITLSession.SAMPLES_DIR + "/"));
                pushManifest();
            } catch (IOException e) {
                if (!closed) {
                    logger.error("Error sending annotations to {}", host.getName(), e);
                    log.accept("Human-in-the-loop: could not send annotations to " + host.getName() + ": " + e.getMessage());
                }
            }
        });
    }

    @Override
    public void requestWritten(Path inputFile, long timeoutMs) {
        if (closed || requestExecutor == null) return;
        requestExecutor.submit(() -> relayRequest(inputFile, timeoutMs));
    }

    protected void relayRequest(Path inputFile, long timeoutMs) {
        if (useDocker) relayRequestDocker(inputFile, timeoutMs);
        else relayRequestSsh(inputFile, timeoutMs);
    }

    /**
     * Training process in a python environment of the host (no container): the request is copied to the exchange directory of the host, the host waits for the result (one ssh command), which is copied back. ssh connections are shared, so each step is fast.
     */
    protected void relayRequestSsh(Path inputFile, long timeoutMs) {
        String name = inputFile.getFileName().toString();
        String upload = remoteExchange + "/" + name.replace(".h5", ".upload"), in = remoteExchange + "/" + name;
        String out = name.replace("inputs", "outputs"), err = name.replace(".h5", ".error");
        Path dir = inputFile.getParent();
        try {
            host.pushFileTo(inputFile, upload, new RemoteHost.Sync().compress(false));
            Files.deleteIfExists(inputFile);
            int n = (int) Math.max(1, timeoutMs / POLL_MS);
            String wait = "mv " + RemoteHost.quote(upload) + " " + RemoteHost.quote(in) + " && for i in $(seq " + n + "); do if [ -f " + RemoteHost.quote(remoteExchange + "/" + out) + " ]; then echo OUT; exit 0; fi; if [ -f " + RemoteHost.quote(remoteExchange + "/" + err) + " ]; then echo ERR; exit 0; fi; sleep 0." + POLL_MS / 100 + "; done; echo TIMEOUT";
            RemoteHost.Result res = host.execShell((int) (timeoutMs / 1000) + 60, null, null, wait);
            String status = res.stdout.trim();
            String file = status.endsWith("OUT") ? out : (status.endsWith("ERR") ? err : null);
            if (file != null && !closed) {
                Path tmp = dir.resolve(file + ".relay");
                host.pullFile(remoteExchange + "/" + file, tmp, new RemoteHost.Sync().compress(false));
                Files.move(tmp, dir.resolve(file), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                host.exec("rm", "-f", remoteExchange + "/" + file);
            } else host.exec("rm", "-f", in, remoteExchange + "/" + out);
        } catch (Exception e) {
            if (closed) return;
            logger.error("Error relaying prediction request {} to {}", name, host.getName(), e);
            try { // the engine reports the error
                Files.write(dir.resolve(err), Collections.singletonList("Error while sending the prediction request to " + host.getName() + ": " + e.getMessage()));
            } catch (IOException ex) {
                logger.debug("could not write error file", ex);
            }
        }
    }

    protected void relayRequestDocker(Path inputFile, long timeoutMs) {
        String container = containerId;
        String name = inputFile.getFileName().toString();
        String uploadName = name.replace(".h5", ".upload"); // not processed by the training process until renamed
        String out = name.replace("inputs", "outputs"), err = name.replace(".h5", ".error");
        Path dir = inputFile.getParent();
        long deadline = System.currentTimeMillis() + timeoutMs;
        try {
            gateway.copyToContainer(container, inputFile, CONTAINER_EXCHANGE, uploadName, uid, gid);
            execInContainer(container, "mv", CONTAINER_EXCHANGE + "/" + uploadName, CONTAINER_EXCHANGE + "/" + name);
            Files.deleteIfExists(inputFile);
            int count = 0;
            while (!closed && System.currentTimeMillis() < deadline) {
                if (gateway.copyFromContainer(container, CONTAINER_EXCHANGE + "/" + out, dir.resolve(out)) >= 0) {
                    execInContainer(container, "rm", "-f", CONTAINER_EXCHANGE + "/" + out);
                    return;
                }
                if (++count % 5 == 0 && gateway.copyFromContainer(container, CONTAINER_EXCHANGE + "/" + err, dir.resolve(err)) >= 0) {
                    execInContainer(container, "rm", "-f", CONTAINER_EXCHANGE + "/" + err);
                    return;
                }
                Thread.sleep(POLL_MS);
            }
            execInContainer(container, "rm", "-f", CONTAINER_EXCHANGE + "/" + name, CONTAINER_EXCHANGE + "/" + out);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            if (closed) return;
            logger.error("Error relaying prediction request {}", name, e);
            try { // the engine reports the error
                Files.write(dir.resolve(err), Collections.singletonList("Error while sending the prediction request to " + host.getName() + ": " + e.getMessage()));
            } catch (IOException ex) {
                logger.debug("could not write error file", ex);
            }
        }
    }

    void execInContainer(String container, String... cmd) throws InterruptedException {
        gateway.exec(container, s -> {}, s -> logger.debug("container: {}", s), false, cmd);
    }

    /**
     * Model specs are mirrored in the local exchange directory (the local file is replaced when they are re-written, e.g. after a new export, and deleted when they are removed)
     */
    protected void pollSpecs() {
        if (closed) return;
        if (!useDocker) {
            pollSpecsSsh();
            return;
        }
        String container = containerId;
        Path ex = localExchange;
        Path local = ex.resolve(HITLSession.MODEL_SPECS);
        Path tmp = ex.resolve(HITLSession.MODEL_SPECS + ".relay");
        try {
            if (gateway.copyFromContainer(container, CONTAINER_EXCHANGE + "/model_specs.lock", tmp) >= 0) { // being written
                Files.deleteIfExists(tmp);
                return;
            }
            long mod = gateway.copyFromContainer(container, CONTAINER_EXCHANGE + "/" + HITLSession.MODEL_SPECS, tmp);
            if (mod < 0) {
                specsModTime = -1;
                Files.deleteIfExists(local);
            } else if (mod != specsModTime || !Files.exists(local)) {
                specsModTime = mod;
                Files.move(tmp, local, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } else Files.deleteIfExists(tmp);
        } catch (Exception e) {
            if (!closed) logger.debug("could not poll model specs", e);
        }
    }

    /**
     * python environment of the host: modification time of the model specs read on the host, the file is copied when it changed
     */
    protected void pollSpecsSsh() {
        Path ex = localExchange;
        Path local = ex.resolve(HITLSession.MODEL_SPECS);
        String specs = remoteExchange + "/" + HITLSession.MODEL_SPECS;
        try {
            // date -r: modification time on Linux and macOS
            RemoteHost.Result r = host.execShell(30, null, null, "if [ -f " + RemoteHost.quote(remoteExchange + "/model_specs.lock") + " ]; then echo LOCK; elif [ -f " + RemoteHost.quote(specs) + " ]; then date -r " + RemoteHost.quote(specs) + " +%s; else echo NONE; fi");
            String o = r.stdout.trim();
            if (o.equals("LOCK") || o.isEmpty()) return;
            if (o.equals("NONE")) {
                specsModTime = -1;
                Files.deleteIfExists(local);
                return;
            }
            long mod = Long.parseLong(o);
            if (mod != specsModTime || !Files.exists(local)) {
                Path tmp = ex.resolve(HITLSession.MODEL_SPECS + ".relay");
                if (host.pullFile(specs, tmp, new RemoteHost.Sync())) {
                    specsModTime = mod;
                    Files.move(tmp, local, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                }
            }
        } catch (Exception e) {
            if (!closed) logger.debug("could not poll model specs", e);
        }
    }

    protected void pollStatus() {
        if (closed) return;
        if (!useDocker) {
            try {
                host.pullFile(remoteWd + "/" + HITLSession.HITL_DIR + "/" + HITLSession.STATUS, localHitlDir.resolve(HITLSession.STATUS), new RemoteHost.Sync());
            } catch (Exception e) {
                if (!closed) logger.debug("could not poll status", e);
            }
            return;
        }
        try {
            gateway.copyFromContainer(containerId, CONTAINER_DATA + "/" + HITLSession.HITL_DIR + "/" + HITLSession.STATUS, localHitlDir.resolve(HITLSession.STATUS));
        } catch (Exception e) {
            if (!closed) logger.debug("could not poll status", e);
        }
    }

    /**
     * Stops relaying files (the container must be stopped before {@link #close()}, which closes the connection to the docker daemon)
     */
    public void stopRelay() {
        closed = true;
        for (ExecutorService e : new ExecutorService[]{poller, pushExecutor, requestExecutor}) if (e != null) e.shutdownNow();
    }

    /**
     * Copies the results of the training (weights, exported model, status) to the local training directory, without replacing newer local files
     */
    public void pullResults() throws IOException {
        pullResults("/" + HITLSession.HITL_DIR + "/" + HITLSession.SAMPLES_DIR + "/", "/" + HITLSession.HITL_DIR + "/exchange/");
    }

    @Override
    public void close() {
        stopRelay();
        if (host != null && remoteExchange != null && exchangeInShm) {
            try {
                host.exec("rm", "-rf", remoteExchange);
            } catch (IOException e) {
                logger.debug("could not remove remote exchange directory", e);
            }
        }
        super.close(); // the connection to the docker daemon is shared and stays open
    }
}
