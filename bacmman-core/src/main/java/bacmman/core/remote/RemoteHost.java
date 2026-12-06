package bacmman.core.remote;


import org.json.simple.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * A remote computer reached over ssh, on which background jobs run (parameter optimization runner, docker containers for DNN training / human-in-the-loop).
 * <p>Uses the system {@code ssh} and {@code rsync} binaries (the user's {@code ~/.ssh/config} applies): authentication must not be interactive (key / agent; {@code BatchMode=yes}). Passwords are never handled by bacmman.</p>
 * Operations:
 * <ul>
 *     <li>{@link #exec}: runs a command and returns its output; {@link #startDetached}: starts a job that survives the ssh connection and the GUI (pid returned), {@link #isAlive}, {@link #kill}</li>
 *     <li>{@link #push} / {@link #pull}: incremental synchronization of directories (rsync); ordering constraints (data first, index file last) are handled by the caller with separate calls</li>
 *     <li>{@link #forwardSocket} (e.g. the docker daemon socket, see {@link #DOCKER_SOCKET}) and {@link #forwardPort}: ssh tunnels, closed with the returned {@link Tunnel}</li>
 *     <li>{@link #getRemotePath}: path of a local item (e.g. a dataset) in the work directory of the host</li>
 * </ul>
 */
public class RemoteHost {
    static final Logger logger = LoggerFactory.getLogger(RemoteHost.class);
    public static final String DOCKER_SOCKET = "/var/run/docker.sock";
    /** name of the host configuration (unique) */
    String name;
    /** ssh destination: alias of ~/.ssh/config or [user@]hostname */
    String destination;
    int port = 0;
    String identityFile;
    /** work directory on the host: datasets, runs and training directories are copied there */
    String workDir = "bacmman-remote";
    /** folder of python environments, in the work directory of the host by default (see {@link #getPythonEnvDir()}) */
    public static final String DEFAULT_PYTHON_ENV_SUBDIR = "dl-env";
    String pythonEnvDir; // null: default

    /**
     * @return folder of the host where python environments (training without docker) are installed: by default, {@link #DEFAULT_PYTHON_ENV_SUBDIR} in the work directory of the host, so that all files of BACMMAN on the host are in one folder
     */
    public String getPythonEnvDir() {
        return pythonEnvDir != null ? pythonEnvDir : getDefaultPythonEnvDir();
    }

    /** @return default folder of python environments: in the work directory of the host */
    public String getDefaultPythonEnvDir() {
        String wd = workDir == null || workDir.trim().isEmpty() ? "bacmman-remote" : workDir.trim();
        while (wd.length() > 1 && wd.endsWith("/")) wd = wd.substring(0, wd.length() - 1);
        return wd + "/" + DEFAULT_PYTHON_ENV_SUBDIR;
    }

    /** @param pythonEnvDir folder of python environments, null or empty: default (see {@link #getDefaultPythonEnvDir()}) */
    public RemoteHost setPythonEnvDir(String pythonEnvDir) {
        this.pythonEnvDir = pythonEnvDir == null || pythonEnvDir.trim().isEmpty() ? null : pythonEnvDir.trim();
        return this;
    }
    /** java command and options used to run bacmman jobs on the host */
    String javaCommand = "java", javaOptions = "-Xmx16g";
    /** classpath of bacmman on the host (e.g. ~/bacmman/lib/*) */
    String classpath;
    int connectTimeoutSeconds = 10;

    public RemoteHost(String name, String destination) {
        this.name = Objects.requireNonNull(name);
        this.destination = Objects.requireNonNull(destination);
    }

    // ---------- configuration ----------

    public String getName() {
        return name;
    }

    public String getDestination() {
        return destination;
    }

    public RemoteHost setPort(int port) {
        this.port = port;
        return this;
    }

    public RemoteHost setIdentityFile(String identityFile) {
        this.identityFile = identityFile;
        return this;
    }

    public String getWorkDir() {
        return workDir;
    }

    public RemoteHost setWorkDir(String workDir) {
        this.workDir = workDir;
        return this;
    }

    public RemoteHost setJava(String javaCommand, String javaOptions, String classpath) {
        if (javaCommand != null) this.javaCommand = javaCommand;
        this.javaOptions = javaOptions;
        this.classpath = classpath;
        return this;
    }

    public String getJavaCommand() {
        return javaCommand;
    }

    public String getJavaOptions() {
        return javaOptions;
    }

    public String getClasspath() {
        return classpath;
    }

    /**
     * @param relative path relative to the work directory (elements joined with '/')
     * @return path on the host
     */
    public String getRemotePath(String... relative) {
        StringBuilder sb = new StringBuilder(workDir);
        for (String r : relative) {
            if (r == null || r.isEmpty()) continue;
            if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '/') sb.append('/');
            sb.append(r.replace('\\', '/'));
        }
        return sb.toString();
    }

    // ---------- commands ----------

    /**
     * @return ssh command (without the remote command)
     */
    List<String> ssh(String... extraOptions) {
        List<String> res = new ArrayList<>(Arrays.asList("ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=" + connectTimeoutSeconds, "-o", "ServerAliveInterval=30", "-o", "ServerAliveCountMax=4"));
        if (port > 0) res.addAll(Arrays.asList("-p", Integer.toString(port)));
        if (identityFile != null) res.addAll(Arrays.asList("-i", identityFile));
        // tunnels (-N) have their own connection: through a shared connection, the ssh process would exit at once and the tunnel would look closed
        if (!Arrays.asList(extraOptions).contains("-N")) res.addAll(connectionSharing());
        res.addAll(Arrays.asList(extraOptions));
        res.add(destination);
        return res;
    }

    /**
     * @return ssh options that share one connection between successive commands (much faster than a new connection per command), not available on Windows
     */
    static List<String> connectionSharing() {
        if (System.getProperty("os.name").toLowerCase().startsWith("windows")) return Collections.emptyList();
        String dir = System.getProperty("java.io.tmpdir");
        return Arrays.asList("-o", "ControlMaster=auto", "-o", "ControlPath=" + Paths.get(dir, "bacmman-ssh-%C").toString(), "-o", "ControlPersist=120");
    }

    /**
     * @return the ssh command line used by rsync ({@code -e})
     */
    String rsyncShell() {
        StringBuilder sb = new StringBuilder("ssh -o BatchMode=yes -o ConnectTimeout=" + connectTimeoutSeconds);
        if (port > 0) sb.append(" -p ").append(port);
        if (identityFile != null) sb.append(" -i ").append(quote(identityFile));
        for (String o : connectionSharing()) sb.append(' ').append(o.startsWith("-") ? o : quote(o));
        return sb.toString();
    }

    /**
     * Quotes an argument for the remote POSIX shell. A leading "~/" is kept unquoted so that it is expanded
     */
    public static String quote(String arg) {
        if (arg.isEmpty()) return "''";
        if (arg.matches("[A-Za-z0-9_@%+=:,./-]+")) return arg;
        if (arg.startsWith("~/")) return "~/" + quote(arg.substring(2));
        return "'" + arg.replace("'", "'\"'\"'") + "'";
    }

    /**
     * @param command arguments quoted individually
     * @return remote command line
     */
    public static String commandLine(String... command) {
        StringJoiner sj = new StringJoiner(" ");
        for (String c : command) sj.add(quote(c));
        return sj.toString();
    }

    public static class Result {
        public final int exitCode;
        public final String stdout, stderr;

        Result(int exitCode, String stdout, String stderr) {
            this.exitCode = exitCode;
            this.stdout = stdout;
            this.stderr = stderr;
        }

        public boolean ok() {
            return exitCode == 0;
        }

        @Override
        public String toString() {
            return "exit " + exitCode + (stdout.isEmpty() ? "" : " out: " + stdout.trim()) + (stderr.isEmpty() ? "" : " err: " + stderr.trim());
        }
    }

    /**
     * Runs {@param command} on the host (arguments are quoted)
     */
    public Result exec(String... command) throws IOException {
        return execShell(120, null, null, commandLine(command));
    }

    /**
     * Runs a shell command line on the host (not quoted: may contain pipes, redirections…)
     * @param timeoutSeconds the process is killed after this time (0: no timeout)
     * @param stdout / stderr receive lines as they are produced (may be null)
     */
    public Result execShell(int timeoutSeconds, Consumer<String> stdout, Consumer<String> stderr, String commandLine) throws IOException {
        List<String> cmd = ssh();
        cmd.add(commandLine);
        return run(cmd, timeoutSeconds, stdout, stderr);
    }

    static Result run(List<String> cmd, int timeoutSeconds, Consumer<String> stdout, Consumer<String> stderr) throws IOException {
        logger.debug("run: {}", cmd);
        Process p = new ProcessBuilder(cmd).redirectInput(ProcessBuilder.Redirect.from(nullFile())).start();
        StringBuilder out = new StringBuilder(), err = new StringBuilder();
        Thread to = pump(p.getInputStream(), out, stdout), te = pump(p.getErrorStream(), err, stderr);
        try {
            boolean done = timeoutSeconds > 0 ? p.waitFor(timeoutSeconds, TimeUnit.SECONDS) : p.waitFor() >= Integer.MIN_VALUE;
            if (!done) {
                p.destroyForcibly();
                throw new IOException("Timeout (" + timeoutSeconds + "s): " + String.join(" ", cmd));
            }
            to.join(5000);
            te.join(5000);
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted: " + String.join(" ", cmd));
        }
        synchronized (out) {
            synchronized (err) {
                return new Result(p.exitValue(), out.toString(), err.toString());
            }
        }
    }

    static File nullFile() {
        return new File(System.getProperty("os.name").toLowerCase().startsWith("windows") ? "NUL" : "/dev/null");
    }

    static Thread pump(InputStream in, StringBuilder sb, Consumer<String> lines) {
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String l;
                while ((l = r.readLine()) != null) {
                    synchronized (sb) {
                        sb.append(l).append('\n');
                    }
                    if (lines != null) lines.accept(l);
                }
            } catch (IOException e) {
                logger.debug("stream closed", e);
            }
        }, "RemoteHostOutput");
        t.setDaemon(true);
        t.start();
        return t;
    }

    // ---------- detached jobs ----------

    /**
     * Starts {@param command} on the host in the background, detached from the ssh session (survives a disconnection or the end of the GUI). Output is written to {@param logFile}
     * @param directory working directory of the job on the host (created if needed)
     * @param logFile file on the host receiving stdout and stderr (relative to {@param directory} if not absolute)
     * @return pid of the job on the host (also written to {@code <logFile>.pid})
     */
    public long startDetached(String directory, String logFile, String... command) throws IOException {
        String dir = quote(directory);
        String log = quote(logFile);
        String line = "mkdir -p " + dir + " && cd " + dir + " && (setsid nohup " + commandLine(command) + " > " + log + " 2>&1 < /dev/null & echo $! > " + log + ".pid; cat " + log + ".pid)";
        Result r = execShell(60, null, null, line);
        if (!r.ok()) throw new IOException("Could not start job on " + name + ": " + r);
        try {
            return Long.parseLong(r.stdout.trim());
        } catch (NumberFormatException e) {
            throw new IOException("Could not read pid of job on " + name + ": " + r);
        }
    }

    public boolean isAlive(long pid) throws IOException {
        return execShell(30, null, null, "kill -0 " + pid + " 2>/dev/null").ok();
    }

    /**
     * Stops a job started by {@link #startDetached} (its process group: setsid makes the job a group leader)
     * @param force SIGKILL instead of SIGTERM
     * @return whether a signal was sent
     */
    public boolean kill(long pid, boolean force) throws IOException {
        String sig = force ? "-KILL" : "-TERM";
        return execShell(30, null, null, "kill " + sig + " -- -" + pid + " 2>/dev/null || kill " + sig + " " + pid + " 2>/dev/null").ok();
    }

    // ---------- file synchronization ----------

    /**
     * Options of a synchronization (rsync)
     */
    public static class Sync {
        boolean delete;
        final List<String> excludes = new ArrayList<>(), includes = new ArrayList<>();
        boolean tolerateOwnership = true;
        boolean checksum, copyLinks, update;
        boolean compress = true;

        /** compression of transferred data: useless for files that are already compressed (e.g. HDF5 datasets) */
        public Sync compress(boolean compress) {
            this.compress = compress;
            return this;
        }

        /** files absent from the source are deleted from the destination */
        public Sync delete(boolean delete) {
            this.delete = delete;
            return this;
        }

        /** rsync patterns, e.g. "crops.json", "cache/" */
        public Sync exclude(String... patterns) {
            excludes.addAll(Arrays.asList(patterns));
            return this;
        }

        /** rsync include patterns (applied before excludes), e.g. to transfer a single file of a directory: include("manifest.json").exclude("*") */
        public Sync include(String... patterns) {
            includes.addAll(Arrays.asList(patterns));
            return this;
        }

        /** symbolic links of the source are copied as the files they point to */
        public Sync copyLinks(boolean copyLinks) {
            this.copyLinks = copyLinks;
            return this;
        }

        /** files that are newer in the destination are not replaced (e.g. pulling results without overwriting local modifications) */
        public Sync update(boolean update) {
            this.update = update;
            return this;
        }

        /** compare files by checksum instead of size and modification time */
        public Sync checksum(boolean checksum) {
            this.checksum = checksum;
            return this;
        }

        /**
         * @param tolerate files are not given the owner / group of the source and are made user read-writable (e.g. files written by a container user on the host)
         */
        public Sync tolerateOwnership(boolean tolerate) {
            this.tolerateOwnership = tolerate;
            return this;
        }

        List<String> options() {
            List<String> res = new ArrayList<>(Arrays.asList(compress ? "-rlptz" : "-rlpt"));
            if (tolerateOwnership) res.addAll(Arrays.asList("--no-owner", "--no-group", "--chmod=u+rw"));
            if (delete) res.add("--delete");
            if (checksum) res.add("--checksum");
            if (copyLinks) res.add("--copy-links");
            if (update) res.add("--update");
            for (String i : includes) res.add("--include=" + i);
            for (String e : excludes) res.add("--exclude=" + e);
            return res;
        }
    }

    /**
     * Copies the content of the local directory {@param localDir} into {@param remoteDir} (created if needed). Incremental: only modified files are transferred
     */
    public Result push(Path localDir, String remoteDir, Sync options) throws IOException {
        Result mk = exec("mkdir", "-p", remoteDir);
        if (!mk.ok()) throw new IOException("Could not create " + remoteDir + " on " + name + ": " + mk);
        List<String> cmd = rsync(options);
        cmd.add(localDir.toAbsolutePath() + "/");
        cmd.add(destination + ":" + rsyncPath(remoteDir) + "/");
        return checked(run(cmd, 0, null, null), "push " + localDir);
    }

    /**
     * Copies one local file into {@param remoteDir} (e.g. an index file pushed after the data it lists)
     */
    public Result pushFile(Path localFile, String remoteDir) throws IOException {
        return pushFile(localFile, remoteDir, new Sync());
    }

    /**
     * Copies one local file into {@param remoteDir} (created if needed). Incremental: only modified parts are sent
     */
    public Result pushFile(Path localFile, String remoteDir, Sync options) throws IOException {
        Result mk = exec("mkdir", "-p", remoteDir);
        if (!mk.ok()) throw new IOException("Could not create " + remoteDir + " on " + name + ": " + mk);
        List<String> cmd = rsync(options);
        cmd.add(localFile.toAbsolutePath().toString());
        cmd.add(destination + ":" + rsyncPath(remoteDir) + "/");
        return checked(run(cmd, 0, null, null), "push " + localFile);
    }

    /**
     * Copies one local file to a file of the host (directory created if needed; incremental)
     */
    public Result pushFileTo(Path localFile, String remoteFile, Sync options) throws IOException {
        int i = remoteFile.lastIndexOf('/');
        if (i > 0) {
            Result mk = exec("mkdir", "-p", remoteFile.substring(0, i));
            if (!mk.ok()) throw new IOException("Could not create " + remoteFile.substring(0, i) + " on " + name + ": " + mk);
        }
        List<String> cmd = rsync(options);
        cmd.add(localFile.toAbsolutePath().toString());
        cmd.add(destination + ":" + rsyncPath(remoteFile));
        return checked(run(cmd, 0, null, null), "push " + localFile);
    }

    /**
     * Copies one file of the host to a local file (incremental: only modified parts are transferred)
     * @return false if the file does not exist on the host
     */
    public boolean pullFile(String remoteFile, Path localFile, Sync options) throws IOException {
        Files.createDirectories(localFile.toAbsolutePath().getParent());
        List<String> cmd = rsync(options);
        cmd.add(destination + ":" + rsyncPath(remoteFile));
        cmd.add(localFile.toAbsolutePath().toString());
        Result r = run(cmd, 0, null, null);
        if (r.exitCode == 23 && (r.stderr.contains("No such file") || r.stderr.contains("does not exist"))) return false; // partial transfer: missing source
        checked(r, "pull " + remoteFile);
        return true;
    }

    /**
     * Copies the content of {@param remoteDir} into the local directory {@param localDir} (created if needed)
     */
    public Result pull(String remoteDir, Path localDir, Sync options) throws IOException {
        Files.createDirectories(localDir);
        List<String> cmd = rsync(options);
        cmd.add(destination + ":" + rsyncPath(remoteDir) + "/");
        cmd.add(localDir.toAbsolutePath() + "/");
        return checked(run(cmd, 0, null, null), "pull " + remoteDir);
    }

    /**
     * Remote path for rsync: arguments are protected from the remote shell ({@code --protect-args}), so they are not quoted, and paths relative to the home directory are given without "~/" (rsync resolves relative remote paths from the home directory)
     */
    static String rsyncPath(String remote) {
        if (remote.equals("~")) return ".";
        return remote.startsWith("~/") ? remote.substring(2) : remote;
    }

    List<String> rsync(Sync options) {
        List<String> cmd = new ArrayList<>(Arrays.asList("rsync", "--protect-args", "-e", rsyncShell()));
        cmd.addAll((options == null ? new Sync() : options).options());
        return cmd;
    }

    Result checked(Result r, String what) throws IOException {
        if (!r.ok()) throw new IOException("rsync failed (" + what + ", host " + name + "): " + r);
        return r;
    }

    /**
     * Pipes the output of a local command into a command run on the host, e.g. {@code docker save <image>} into {@code docker load}
     * @param localCommand local command (no shell)
     * @param remoteCommandLine command line run by the shell of the host
     * @param timeoutSeconds 0: no timeout
     * @return result of the remote command (the local command's error output is appended to stderr if it failed)
     */
    public Result pipeFromLocal(List<String> localCommand, String remoteCommandLine, int timeoutSeconds, Consumer<String> stdout) throws IOException {
        List<String> remote = ssh();
        remote.add(remoteCommandLine);
        logger.debug("pipe: {} | {}", localCommand, remote);
        Process local = new ProcessBuilder(localCommand).redirectInput(ProcessBuilder.Redirect.from(nullFile())).start();
        Process rp = new ProcessBuilder(remote).start();
        StringBuilder out = new StringBuilder(), err = new StringBuilder(), localErr = new StringBuilder();
        Thread to = pump(rp.getInputStream(), out, stdout), te = pump(rp.getErrorStream(), err, null), tle = pump(local.getErrorStream(), localErr, null);
        Thread copy = new Thread(() -> {
            try (InputStream in = local.getInputStream(); OutputStream os = rp.getOutputStream()) {
                in.transferTo(os);
            } catch (IOException e) {
                logger.debug("pipe interrupted", e);
            }
        }, "RemoteHostPipe");
        copy.setDaemon(true);
        copy.start();
        try {
            boolean done = timeoutSeconds > 0 ? rp.waitFor(timeoutSeconds, TimeUnit.SECONDS) : rp.waitFor() >= Integer.MIN_VALUE;
            if (!done) {
                local.destroyForcibly();
                rp.destroyForcibly();
                throw new IOException("Timeout (" + timeoutSeconds + "s): " + localCommand + " | " + remoteCommandLine);
            }
            local.waitFor(30, TimeUnit.SECONDS);
            to.join(5000);
            te.join(5000);
            tle.join(5000);
        } catch (InterruptedException e) {
            local.destroyForcibly();
            rp.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted: " + localCommand + " | " + remoteCommandLine);
        }
        int localExit = local.isAlive() ? -1 : local.exitValue();
        synchronized (out) {
            synchronized (err) {
                String e = err.toString();
                if (localExit != 0) synchronized (localErr) { e = e + "\nlocal command (" + localExit + "): " + localErr; }
                return new Result(localExit != 0 ? (rp.exitValue() != 0 ? rp.exitValue() : 1) : rp.exitValue(), out.toString(), e);
            }
        }
    }

    // ---------- tunnels ----------

    /**
     * An ssh tunnel (forwarded socket or port), open while its ssh process runs
     */
    public static class Tunnel implements AutoCloseable {
        final Process process;
        /** local end: unix socket path, or "localhost:port" */
        public final String local;
        final Path localSocket;

        Tunnel(Process process, String local, Path localSocket) {
            this.process = process;
            this.local = local;
            this.localSocket = localSocket;
        }

        public boolean isOpen() {
            return process.isAlive();
        }

        @Override
        public void close() {
            process.destroy();
            try {
                if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly();
            } catch (InterruptedException e) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
            }
            if (localSocket != null) try {
                Files.deleteIfExists(localSocket);
            } catch (IOException e) { }
        }

        @Override
        public String toString() {
            return local;
        }
    }

    /**
     * Forwards a unix socket of the host to a local unix socket, e.g. the docker daemon ({@link #DOCKER_SOCKET}): a docker client can then use {@code unix://<local socket>}
     * @param localSocket local socket path (deleted first if it exists), e.g. /tmp/bacmman-docker-&lt;host&gt;.sock
     */
    public Tunnel forwardSocket(String remoteSocket, Path localSocket) throws IOException {
        Files.deleteIfExists(localSocket);
        Process p = startTunnel("-L", localSocket.toAbsolutePath() + ":" + remoteSocket, "-o", "StreamLocalBindUnlink=yes");
        Tunnel t = new Tunnel(p, localSocket.toAbsolutePath().toString(), localSocket);
        long end = System.currentTimeMillis() + 1000L * (connectTimeoutSeconds + 5);
        while (!Files.exists(localSocket)) {
            if (!p.isAlive() || System.currentTimeMillis() > end) {
                t.close();
                throw new IOException("Could not forward socket " + remoteSocket + " of " + name + (p.isAlive() ? " (timeout)" : ": " + readAll(p.getErrorStream())));
            }
            sleep(100);
        }
        return t;
    }

    /** default local socket path for the docker daemon of this host */
    public Path defaultDockerSocket() {
        return Path.of(System.getProperty("java.io.tmpdir"), "bacmman-docker-" + name.replaceAll("[^A-Za-z0-9_.-]", "_") + ".sock");
    }

    /**
     * Forwards a port of the host ({@param remoteHost}:{@param remotePort}, as seen from the host) to a local port
     * @param localPort 0: a free port is chosen
     */
    public Tunnel forwardPort(int localPort, String remoteHost, int remotePort) throws IOException {
        if (localPort <= 0) localPort = freePort();
        Process p = startTunnel("-L", "127.0.0.1:" + localPort + ":" + remoteHost + ":" + remotePort);
        Tunnel t = new Tunnel(p, "localhost:" + localPort, null);
        long end = System.currentTimeMillis() + 1000L * (connectTimeoutSeconds + 5);
        while (!portOpen(localPort)) {
            if (!p.isAlive() || System.currentTimeMillis() > end) {
                t.close();
                throw new IOException("Could not forward port " + remotePort + " of " + name + (p.isAlive() ? " (timeout)" : ": " + readAll(p.getErrorStream())));
            }
            sleep(100);
        }
        return t;
    }

    Process startTunnel(String... forward) throws IOException {
        List<String> opts = new ArrayList<>(Arrays.asList("-N", "-o", "ExitOnForwardFailure=yes"));
        opts.addAll(Arrays.asList(forward));
        List<String> cmd = ssh(opts.toArray(new String[0]));
        logger.debug("tunnel: {}", cmd);
        return new ProcessBuilder(cmd).redirectInput(ProcessBuilder.Redirect.from(nullFile())).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
    }

    static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    static boolean portOpen(int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 200);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    static String readAll(InputStream in) {
        try {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return "";
        }
    }

    /**
     * Sleeps, restoring the interrupt flag if interrupted
     */
    public static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static void sleep(long ms) throws InterruptedIOException {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        }
    }

    // ---------- health check ----------

    /**
     * Checks the host: ssh connection, work directory, rsync, java, docker (each item: null if OK, otherwise an error message)
     */
    public Map<String, String> check() {
        Map<String, String> res = new LinkedHashMap<>();
        try {
            Result r = exec("echo", "ok");
            res.put("ssh", r.ok() && r.stdout.trim().equals("ok") ? null : r.toString());
        } catch (IOException e) {
            res.put("ssh", e.getMessage());
        }
        if (res.get("ssh") != null) return res;
        res.put("work directory", checkShell("mkdir -p " + quote(workDir) + " && test -w " + quote(workDir)));
        res.put("rsync", checkShell("command -v rsync"));
        res.put("java", checkShell(quote(javaCommand) + " -version"));
        res.put("docker", checkShell("command -v docker >/dev/null && docker info --format '{{.ServerVersion}}'"));
        res.put("docker socket", checkShell("test -S " + DOCKER_SOCKET + " && test -w " + DOCKER_SOCKET));
        res.put("/dev/shm", checkShell("test -d /dev/shm && test -w /dev/shm"));
        return res;
    }

    String checkShell(String line) {
        try {
            Result r = execShell(60, null, null, line);
            return r.ok() ? null : r.toString();
        } catch (IOException e) {
            return e.getMessage();
        }
    }

    // ---------- JSON ----------

    public JSONObject toJSONEntry() {
        JSONObject res = new JSONObject();
        res.put("name", name);
        res.put("destination", destination);
        if (port > 0) res.put("port", port);
        if (identityFile != null) res.put("identityFile", identityFile);
        res.put("workDir", workDir);
        if (pythonEnvDir != null) res.put("pythonEnvDir", pythonEnvDir);
        res.put("java", javaCommand);
        if (javaOptions != null) res.put("javaOptions", javaOptions);
        if (classpath != null) res.put("classpath", classpath);
        return res;
    }

    public static RemoteHost fromJSONEntry(JSONObject json) {
        RemoteHost h = new RemoteHost((String) json.get("name"), (String) json.get("destination"));
        if (json.containsKey("port")) h.port = ((Number) json.get("port")).intValue();
        h.identityFile = (String) json.get("identityFile");
        if (json.containsKey("workDir")) h.workDir = (String) json.get("workDir");
        if (json.containsKey("pythonEnvDir")) h.setPythonEnvDir((String) json.get("pythonEnvDir"));
        if (json.containsKey("java")) h.javaCommand = (String) json.get("java");
        h.javaOptions = (String) json.get("javaOptions");
        h.classpath = (String) json.get("classpath");
        return h;
    }

    @Override
    public String toString() {
        return name + " (" + destination + ")";
    }
}
