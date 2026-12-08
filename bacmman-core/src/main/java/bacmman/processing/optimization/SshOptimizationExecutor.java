package bacmman.processing.optimization;

import bacmman.configuration.experiment.Experiment;
import bacmman.core.remote.RemoteHost;
import bacmman.core.remote.RemoteHosts;
import bacmman.data_structure.Selection;
import bacmman.data_structure.dao.MasterDAO;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Runs optimization jobs on a remote host over ssh ({@link RemoteHost}):
 * <ol>
 *     <li>a light copy of the dataset is pushed to the work directory of the host ({@code datasets/<dataset>}): configuration (as currently in memory), selections, and object stores and pre-processed images of the curated positions only. Datasets of other curated sets are pushed too. The original datasets are never modified; the copy is updated incrementally by later runs (rsync)</li>
 *     <li>the run file is pushed, and {@link OptimizationRunner} is started detached on the host (it survives the GUI): the job writes its results to the library of the remote copy</li>
 *     <li>the run directory (run file, history, status, optimized processing chain, log) is pulled periodically to the local library: progress is reported to the listener of the job, and the local run file records the host, remote directory and pid, so that a run can be re-attached after a restart ({@link #attach})</li>
 *     <li>cancel / pause / resume are commands of the control file ({@link JobControl}), pushed immediately</li>
 * </ol>
 * Requirements: bacmman installed on the host (classpath of the host configuration), output directories inside the dataset directory. Pre-processed images are copied; for positions without pre-processing (input images read directly), pre-processed images are written from the input images (input images are not copied).
 */
public class SshOptimizationExecutor implements OptimizationExecutor {
    static final Logger logger = LoggerFactory.getLogger(SshOptimizationExecutor.class);
    public static final String DATASETS_DIR = "datasets", RUNNER_LOG = "runner.log";
    final RemoteHost host;
    int pollSeconds = 3;
    final List<RemoteRun> runs = Collections.synchronizedList(new ArrayList<>());

    public SshOptimizationExecutor(RemoteHost host) {
        this.host = host;
    }

    java.util.function.Predicate<String> installConfirmation;

    /**
     * @param confirm asked before the libraries of this application are synchronized to the host when its installation differs (null: synchronized without asking)
     */
    public SshOptimizationExecutor setInstallConfirmation(java.util.function.Predicate<String> confirm) {
        this.installConfirmation = confirm;
        return this;
    }

    public SshOptimizationExecutor setPollInterval(int seconds) {
        this.pollSeconds = Math.max(1, seconds);
        return this;
    }

    public RemoteHost getHost() {
        return host;
    }

    @Override
    public RemoteRun submit(OptimizationJob job) {
        RemoteRun rr = new RemoteRun(host, job.run, job.library, job.progressListener, job.log, pollSeconds);
        runs.add(rr);
        Thread t = new Thread(() -> {
            try {
                prepareAndStart(job, rr);
                rr.monitor();
            } catch (Throwable e) {
                logger.error("Remote optimization failed", e);
                rr.fail(e);
            }
        }, "SshOptimization@" + host.getName());
        t.setDaemon(true);
        t.start();
        return rr;
    }

    /**
     * Resumes the monitoring of a remote run started before (e.g. by a previous session of the GUI)
     * @return null if the run is not a remote run, or its host is not configured anymore
     */
    public static RemoteRun attach(OptimizationRun run, OptimizationLibrary library, Consumer<ProcessingOptimizer.Progress> listener, Consumer<String> log, int pollSeconds) {
        if (run.remoteHost == null) return null;
        RemoteHost h = RemoteHosts.get(run.remoteHost);
        if (h == null) return null;
        RemoteRun rr = new RemoteRun(h, run, library, listener, log == null ? logger::info : log, pollSeconds);
        rr.historyLines = countHistory(library.getRunDirectory(run.objectClass, run.name));
        Thread t = new Thread(() -> {
            try {
                rr.monitor();
            } catch (Throwable e) {
                rr.fail(e);
            }
        }, "SshOptimization@" + h.getName());
        t.setDaemon(true);
        t.start();
        return rr;
    }

    @Override
    public void close() {
        // remote jobs keep running: they can be re-attached
        synchronized (runs) {
            runs.forEach(r -> r.stopMonitoring = true);
        }
    }

    // ---------- preparation ----------

    void prepareAndStart(OptimizationJob job, RemoteRun rr) throws Exception {
        OptimizationRun run = job.run;
        Consumer<String> log = job.log;
        // installation first: the dataset copy can take long
        log.accept("checking the installation of bacmman on " + host.getName());
        bacmman.core.remote.RemoteInstaller.ensureInstalled(host, job.db, log, installConfirmation);
        // datasets
        String remoteDataset = remoteDatasetPath(host, job.db.getDBName());
        Set<String> positions = curatedPositions(job.db, run.curatedSets.stream().filter(r -> r.dataset == null || samePath(r.dataset, job.db.getDatasetDir())).collect(Collectors.toList()));
        log.accept("pushing dataset " + job.db.getDBName() + " (positions " + positions + ") to " + host.getName() + ":" + remoteDataset);
        pushDataset(host, job.db, positions, remoteDataset);
        OptimizationRun remote = OptimizationRun.fromJSONEntry(run.toJSONEntry());
        remote.dataset = remoteDataset;
        Map<Path, String> otherDatasets = new HashMap<>();
        for (int i = 0; i < run.curatedSets.size(); ++i) {
            CuratedSetReference ref = run.curatedSets.get(i);
            if (ref.dataset == null || samePath(ref.dataset, job.db.getDatasetDir())) {
                remote.curatedSets.get(i).dataset = null;
                continue;
            }
            Path dir = Paths.get(ref.dataset).toAbsolutePath().normalize();
            String rd = otherDatasets.get(dir);
            if (rd == null) {
                MasterDAO<?, ?> other = bacmman.data_structure.MasterDAOFactory.getDAO(dir);
                if (other == null) throw new IOException("Could not open dataset " + dir);
                try {
                    rd = remoteDatasetPath(host, other.getDBName());
                    List<CuratedSetReference> refs = run.curatedSets.stream().filter(r -> r.dataset != null && samePath(r.dataset, dir)).collect(Collectors.toList());
                    Set<String> pos = curatedPositions(other, refs);
                    log.accept("pushing dataset " + other.getDBName() + " (positions " + pos + ") to " + host.getName() + ":" + rd);
                    pushDataset(host, other, pos, rd);
                } finally {
                    other.clearCache(true, true, true);
                }
                otherDatasets.put(dir, rd);
            }
            remote.curatedSets.get(i).dataset = rd;
        }
        // run file
        String remoteRunDir = remoteDataset + "/" + OptimizationLibrary.DIR + "/" + OptimizationLibrary.safeName(run.objectClass) + "/" + OptimizationLibrary.safeName(run.name);
        run.remoteHost = host.getName();
        run.remoteRunDir = remoteRunDir;
        run.status = OptimizationRun.STATUS.CREATED;
        Path localRunDir = job.library.writeRun(run);
        job.library.writeProcessingChain(run, OptimizationLibrary.INITIAL_FILE, job.chain);
        job.publishInitialChain();
        Path tmp = Files.createTempDirectory("bacmman-remote-run");
        try {
            remote.status = OptimizationRun.STATUS.CREATED;
            remote.remoteHost = null;
            remote.write(tmp.resolve(OptimizationLibrary.RUN_FILE));
            host.push(tmp, remoteRunDir, new RemoteHost.Sync());
        } finally {
            PreFilterCache.deleteRecursively(tmp);
        }
        // a command left from a previous run must not apply
        Files.deleteIfExists(localRunDir.resolve(JobControl.CONTROL_FILE));
        host.exec("rm", "-f", remoteRunDir + "/" + JobControl.CONTROL_FILE, remoteRunDir + "/" + JobControl.STATUS_FILE);
        // start
        List<String> cmd = new ArrayList<>();
        cmd.add(host.getJavaCommand());
        if (host.getJavaOptions() != null) for (String o : host.getJavaOptions().trim().split("\\s+")) if (!o.isEmpty()) cmd.add(o);
        cmd.addAll(Arrays.asList("-cp", host.getClasspath(), OptimizationRunner.class.getName(), OptimizationLibrary.RUN_FILE, remoteDataset));
        long pid = host.startDetached(remoteRunDir, RUNNER_LOG, cmd.toArray(new String[0]));
        run.remotePid = pid;
        run.status = OptimizationRun.STATUS.RUNNING;
        run.started = System.currentTimeMillis();
        job.library.writeRun(run);
        log.accept("optimization " + run.name + " started on " + host.getName() + " (pid " + pid + ")");
        rr.applyPendingCommands();
    }

    static boolean samePath(String a, Path b) {
        return Paths.get(a).toAbsolutePath().normalize().equals(b.toAbsolutePath().normalize());
    }

    public static String remoteDatasetPath(RemoteHost host, String dbName) {
        return host.getRemotePath(DATASETS_DIR, OptimizationLibrary.safeName(dbName));
    }

    /**
     * @return positions of the curated sets (all positions of the dataset if a set uses all positions)
     */
    static Set<String> curatedPositions(MasterDAO<?, ?> db, List<CuratedSetReference> refs) {
        Set<String> res = new TreeSet<>();
        for (CuratedSetReference r : refs) {
            if (r.selection != null) {
                Selection sel = db.getSelectionDAO() == null ? null : db.getSelectionDAO().getSelections().stream().filter(s -> s.getName().equals(r.selection)).findFirst().orElse(null);
                if (sel == null) throw new IllegalArgumentException("Selection " + r.selection + " not found in dataset " + db.getDBName());
                res.addAll(sel.getAllPositions());
            } else if (r.positions.isEmpty()) res.addAll(Arrays.asList(db.getExperiment().getPositionsAsString()));
            else res.addAll(r.positions);
        }
        return res;
    }

    /**
     * Pushes a light copy of a dataset: configuration (from memory, with output directories relative to the dataset directory), selections, object stores and pre-processed images of {@param positions}
     */
    static void pushDataset(RemoteHost host, MasterDAO<?, ?> db, Set<String> positions, String remoteDataset) throws IOException {
        Path dsDir = db.getDatasetDir().toAbsolutePath().normalize();
        Experiment xp = db.getExperiment();
        String relOut = relative(dsDir, xp.getOutputDirectory(), "output");
        String relImg = relative(dsDir, xp.getOutputImageDirectory(), "image");
        // images: pre-processed images are pushed. Positions without pre-processing read their input images directly (bypass): input images are not copied, pre-processed images are written from them instead
        List<String> bypass = new ArrayList<>();
        for (String p : positions) {
            Path pDir = dsDir.resolve(relImg).resolve(p).resolve("pre_processed");
            boolean images;
            try (java.util.stream.Stream<Path> s = Files.isDirectory(pDir) ? Files.list(pDir) : java.util.stream.Stream.empty()) {
                images = s.anyMatch(f -> f.getFileName().toString().toLowerCase().matches(".*\\.tiff?"));
            }
            if (images) continue;
            bacmman.configuration.experiment.Position pos = xp.getPosition(p);
            if (pos == null || !pos.getPreProcessingChain().isEmpty(true)) throw new IOException("No pre-processed images for position " + p + " of dataset " + db.getDBName() + ": run pre-processing before a remote optimization (pre-processing is configured for this position)");
            bypass.add(p);
        }
        if (!bypass.isEmpty()) {
            Path staging = Files.createTempDirectory("bacmman-remote-images");
            try {
                for (String p : bypass) {
                    bacmman.configuration.experiment.Position pos = xp.getPosition(p);
                    bacmman.data_structure.dao.LocalTIFImageDAO out = new bacmman.data_structure.dao.LocalTIFImageDAO(p, staging.resolve(relImg).toString(), c -> false);
                    int frames = pos.getFrameNumber(false), channels = xp.getChannelImageCount(true);
                    for (int c = 0; c < channels; ++c) {
                        for (int f = 0; f < frames; ++f) {
                            bacmman.image.Image im = pos.getImageDAO().openPreProcessedImage(c, f);
                            if (im == null) throw new IOException("Could not read the input image of position " + p + " channel " + c + " frame " + f);
                            out.writePreProcessedImage(im, c, f);
                        }
                    }
                }
                host.push(staging, remoteDataset, new RemoteHost.Sync());
            } finally {
                PreFilterCache.deleteRecursively(staging);
            }
        }
        RemoteHost.Sync sync = new RemoteHost.Sync().exclude("*.lock", "tmp/");
        Set<String> dirs = new LinkedHashSet<>();
        for (String rel : new LinkedHashSet<>(Arrays.asList(relOut, relImg))) {
            String[] parts = rel.split("/");
            StringBuilder cur = new StringBuilder();
            for (String part : parts) { // ancestors of nested output directories
                cur.append("/").append(part);
                sync.include(cur + "/");
            }
            dirs.add("/" + rel);
        }
        sync.include("/" + relOut + "/Selections/***");
        for (String d : dirs) for (String p : positions) sync.include(d + "/" + p + "/***");
        for (String d : dirs) {
            sync.exclude(d + "/*/"); // other positions
            sync.include(d + "/*"); // files (e.g. legacy selection database)
        }
        sync.exclude("/*");
        host.push(dsDir, remoteDataset, sync);
        // configuration from memory (current GUI state), with relative output directories
        JSONObject xpJSON = xp.toJSONEntry();
        JSONArray out = new JSONArray();
        out.add(relOut);
        JSONArray img = new JSONArray();
        img.add(relImg);
        xpJSON.put("outputPath", out);
        xpJSON.put("imagePath", img);
        Path tmp = Files.createTempDirectory("bacmman-remote-config");
        try {
            Files.write(tmp.resolve("config.json"), xpJSON.toJSONString().getBytes(StandardCharsets.UTF_8));
            host.pushFile(tmp.resolve("config.json"), remoteDataset);
        } finally {
            PreFilterCache.deleteRecursively(tmp);
        }
    }

    static String relative(Path dsDir, String dir, String what) throws IOException {
        if (dir == null) throw new IOException("No " + what + " directory");
        Path d = Paths.get(dir);
        if (!d.isAbsolute()) d = dsDir.resolve(d);
        d = d.toAbsolutePath().normalize();
        if (!d.startsWith(dsDir) || d.equals(dsDir)) throw new IOException("The " + what + " directory " + d + " must be a sub-directory of the dataset directory for a remote optimization");
        return dsDir.relativize(d).toString().replace('\\', '/');
    }

    /**
     * Deletes the copy of a dataset on the host (e.g. when no remote run will be re-attached or warm-started)
     */
    public void deleteRemoteDataset(String dbName) throws IOException {
        RemoteHost.Result r = host.exec("rm", "-rf", remoteDatasetPath(host, dbName));
        if (!r.ok()) throw new IOException("Could not delete remote dataset: " + r);
    }

    static int countHistory(Path runDir) {
        Path h = runDir.resolve(OptimizationLibrary.HISTORY_FILE);
        if (!Files.exists(h)) return 0;
        try {
            return (int) Math.max(0, Files.lines(h).count() - 1);
        } catch (IOException e) {
            return 0;
        }
    }

    // ---------- monitoring ----------

    /**
     * A run executed on a remote host: future of the final run, and control of the remote job
     */
    public static class RemoteRun extends CompletableFuture<OptimizationRun> {
        final RemoteHost host;
        final OptimizationRun run;
        final OptimizationLibrary library;
        final Consumer<ProcessingOptimizer.Progress> listener;
        final Consumer<String> log;
        final int pollSeconds;
        int historyLines = 0;
        volatile boolean stopMonitoring, started;
        final List<JobControl.COMMAND> pending = new ArrayList<>();

        RemoteRun(RemoteHost host, OptimizationRun run, OptimizationLibrary library, Consumer<ProcessingOptimizer.Progress> listener, Consumer<String> log, int pollSeconds) {
            this.host = host;
            this.run = run;
            this.library = library;
            this.listener = listener;
            this.log = log;
            this.pollSeconds = pollSeconds;
            this.started = run.remotePid > 0;
        }

        public OptimizationRun getRun() {
            return run;
        }

        /**
         * Stops following the remote job (it keeps running on the host and can be attached again, see {@link #attach})
         */
        public void detach() {
            stopMonitoring = true;
        }

        Path localRunDir() {
            return library.getRunDirectory(run.objectClass, run.name);
        }

        /**
         * Sends a command to the remote job (cancel: the best values evaluated so far are kept). Commands sent before the job started are sent when it starts
         */
        public synchronized void sendCommand(JobControl.COMMAND command) throws IOException {
            if (!started) {
                pending.add(command);
                return;
            }
            Path f = JobControl.sendCommand(localRunDir(), command);
            host.pushFile(f, run.remoteRunDir);
        }

        synchronized void applyPendingCommands() throws IOException {
            started = true;
            for (JobControl.COMMAND c : pending) sendCommand(c);
            pending.clear();
        }

        /**
         * Cancels the remote job (graceful: best values are kept and results are written). The future completes when the job has finished
         */
        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            try {
                sendCommand(JobControl.COMMAND.cancel);
                return true;
            } catch (IOException e) {
                logger.error("Could not send cancel command", e);
                return false;
            }
        }

        /**
         * Kills the remote job (no result is written)
         */
        public void kill() throws IOException {
            if (run.remotePid > 0) host.kill(run.remotePid, true);
        }

        void fail(Throwable e) {
            run.status = OptimizationRun.STATUS.FAILED;
            run.message = e.toString();
            run.finished = System.currentTimeMillis();
            try {
                library.writeRun(run);
            } catch (IOException ex) {
                logger.error("Could not write run file", ex);
            }
            log.accept("remote optimization failed: " + e);
            completeExceptionally(e);
        }

        void monitor() throws IOException {
            Path local = localRunDir();
            RemoteHost.Sync sync = new RemoteHost.Sync().exclude(OptimizationLibrary.RUN_FILE, OptimizationLibrary.INITIAL_FILE, JobControl.CONTROL_FILE, "*.tmp");
            int failures = 0;
            while (!stopMonitoring) {
                boolean alive;
                try {
                    alive = host.isAlive(run.remotePid);
                    pullOnce(local, sync);
                    failures = 0;
                } catch (IOException e) { // connection lost: retry
                    if (++failures % 10 == 1) log.accept("remote host " + host.getName() + " not reachable: " + e.getMessage());
                    RemoteHost.sleepQuietly(pollSeconds * 1000L);
                    continue;
                }
                if (!alive) {
                    pullOnce(local, sync); // last results
                    if (run.status == OptimizationRun.STATUS.RUNNING || run.status == OptimizationRun.STATUS.CREATED) {
                        run.status = OptimizationRun.STATUS.FAILED;
                        run.message = "remote job stopped without result: " + tail(local.resolve(RUNNER_LOG), 20);
                        run.finished = System.currentTimeMillis();
                    }
                    library.writeRun(run);
                    log.accept("remote optimization " + run.name + ": " + run.status + (run.message == null ? "" : " " + run.message));
                    if (library.publish(run)) log.accept("optimized processing chain added to the library of " + run.objectClass + " (" + run.name + ")");
                    complete(run);
                    return;
                }
                RemoteHost.sleepQuietly(pollSeconds * 1000L);
            }
        }

        void pullOnce(Path local, RemoteHost.Sync sync) throws IOException {
            host.pull(run.remoteRunDir, local, sync);
            // run file: results are merged into the local run file (local dataset paths and remote fields are kept)
            Path tmp = Files.createTempDirectory("bacmman-remote-pull");
            try {
                host.pull(run.remoteRunDir, tmp, new RemoteHost.Sync().include(OptimizationLibrary.RUN_FILE).exclude("*"));
                Path f = tmp.resolve(OptimizationLibrary.RUN_FILE);
                if (Files.exists(f)) merge(OptimizationRun.read(f));
            } finally {
                PreFilterCache.deleteRecursively(tmp);
            }
            library.writeRun(run);
            readHistory(local);
        }

        void merge(OptimizationRun r) {
            synchronized (run) {
                if (r.status != OptimizationRun.STATUS.CREATED) run.status = r.status;
                run.message = r.message;
                if (r.started > 0) run.started = r.started;
                run.finished = r.finished;
                run.evaluations = r.evaluations;
                run.initialValues.clear();
                run.initialValues.putAll(r.initialValues);
                run.optimizedValues.clear();
                run.optimizedValues.putAll(r.optimizedValues);
                run.calibrationQ50 = r.calibrationQ50;
                run.calibrationSlope = r.calibrationSlope;
                run.missedObjectCostRatio = r.missedObjectCostRatio;
                run.metrics.clear();
                run.metrics.putAll(r.metrics);
            }
        }

        void readHistory(Path local) {
            Path h = local.resolve(OptimizationLibrary.HISTORY_FILE);
            if (!Files.exists(h)) return;
            List<String> lines;
            try {
                lines = Files.readAllLines(h, StandardCharsets.UTF_8);
            } catch (IOException e) {
                return;
            }
            for (int i = historyLines + 1; i < lines.size(); ++i) { // first line: header
                ProcessingOptimizer.Progress p = parseHistory(lines.get(i));
                if (p == null && i == lines.size() - 1) return; // last line may be incomplete: read again next time
                historyLines = i;
                if (p != null && listener != null) listener.accept(p);
            }
        }

        static String tail(Path f, int n) {
            try {
                List<String> l = Files.readAllLines(f, StandardCharsets.UTF_8);
                return String.join("\n", l.subList(Math.max(0, l.size() - n), l.size()));
            } catch (IOException e) {
                return "(no log)";
            }
        }
    }

    /**
     * @param line line of {@code history.csv} (see {@link OptimizationJob})
     * @return the progress event, or null if the line is incomplete
     */
    static ProcessingOptimizer.Progress parseHistory(String line) {
        String[] f = line.split(";", 7);
        if (f.length < 7) return null;
        try {
            JSONParser parser = new JSONParser();
            Map<String, Object> values = new LinkedHashMap<>();
            ((JSONObject) parser.parse(f[5])).forEach((k, v) -> values.put((String) k, v));
            ObjectiveScore score = new ObjectiveScore(Double.parseDouble(f[3]));
            try {
                ((JSONObject) parser.parse(f[6])).forEach((k, v) -> {
                    if (v instanceof Number) score.put((String) k, ((Number) v).doubleValue());
                });
            } catch (Exception e) { } // metrics are optional (e.g. NaN values are not valid JSON)
            ProcessingOptimizer.Progress p = new ProcessingOptimizer.Progress(f[1], Integer.parseInt(f[0]), Integer.parseInt(f[2]), score, Double.parseDouble(f[4]), values);
            Map<List<String>, Object> pathValues = new LinkedHashMap<>();
            values.forEach((k, v) -> {
                List<String> path = ProcessingOptimizer.Progress.path(k);
                if (path != null) pathValues.put(path, v);
            });
            if (pathValues.size() == values.size()) p.pathValues = pathValues; // values keyed by path (not by name: history of an earlier version)
            return p;
        } catch (Exception e) {
            return null;
        }
    }
}
