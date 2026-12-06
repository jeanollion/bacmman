package bacmman.dl.training;

import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.TextParameter;
import bacmman.core.training.DockerfileEnvironment;
import bacmman.core.training.TrainingContainer;
import org.json.simple.JSONObject;
import bacmman.core.training.Run;
import bacmman.core.training.AbstractRun;
import bacmman.core.remote.RemoteHost;
import bacmman.core.remote.RemoteDockerExecution;
import bacmman.dl.unix.UnixInstallation;
import bacmman.dl.wsl.WSLInstallation;
import bacmman.dl.wsl.WSLPredictionServer;
import bacmman.plugins.plugins.dl_engines.WSLEngine;
import bacmman.ui.PropertyUtils;
import bacmman.utils.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Jobs run in a python environment, without docker: on Linux / macOS in a virtual environment of this computer, on Windows
 * in the WSL distribution of the WSLEngine. Environments are installed by the installer of the python prediction engines
 * (install-bacmman-unixengine.sh, see {@link UnixInstallation} and {@link WSLInstallation}), with the packages, scripts and
 * environment variables of the dockerfile of the docker image of the same environment (see {@link DockerfileEnvironment}):
 * one environment per image and TensorFlow version, in the folder training/ of the installation folder of the engines.
 * <br>Jobs see the real paths (Windows paths are translated to paths of the WSL distribution). A job runs in its own
 * process group, so that stopping it also stops the processes it started (e.g. data-loading workers).
 */
public class PythonTrainingContainer implements TrainingContainer {
    private static final Logger logger = LoggerFactory.getLogger(PythonTrainingContainer.class);
    public static final String NAME = "Python Environment";
    public static final String GPU_LIST_PROPERTY = "python_training_gpu_list", WSL_DISTRIBUTION_PROPERTY = "python_training_wsl_distribution";
    static final String PID_PREFIX = Run.PID_PREFIX;
    /** runs a command in a new process group (its id is printed on stderr), with the binaries of the environment first on the PATH; "python" is the python of the environment */
    static final String LAUNCH_SCRIPT = "import os, sys\n" +
            "os.setpgid(0, 0)\n" +
            "sys.stderr.write('" + PID_PREFIX + "%d\\n' % os.getpid())\n" +
            "sys.stderr.flush()\n" +
            "a = sys.argv[1:]\n" +
            "if a[0] in ('python', 'python3'): a[0] = sys.executable\n" +
            "os.environ['PATH'] = os.path.dirname(sys.executable) + os.pathsep + os.environ.get('PATH', '')\n" +
            "os.execvp(a[0], a)\n";
    protected final TextParameter gpuList = new TextParameter("Visible GPU List", "0", true, true).setHint("GPUs used for training: comma-separated list of GPU numbers, as listed by the command nvidia-smi (e.g. 0 or 0,1). Leave empty to run on the CPU only.<br>Technical: sets CUDA_VISIBLE_DEVICES");
    protected final TextParameter wslDistribution = new TextParameter("WSL Distribution", WSLEngine.DEFAULT_DISTRIBUTION, true, false).setHint("Name of the small Linux system (WSL distribution) in which training runs on Windows. The default one is the distribution of the WSLEngine prediction engine: it is created at first use if needed.<br>Technical: environments are installed in " + WSLPredictionServer.BASE + "/training of the distribution");

    public PythonTrainingContainer() {
        PropertyUtils.setPersistent(gpuList, GPU_LIST_PROPERTY);
        PropertyUtils.setPersistent(wslDistribution, WSL_DISTRIBUTION_PROPERTY);
    }

    @Override
    public String getName() {
        return NAME;
    }

    @Override
    public Parameter[] getParameters() {
        if (Utils.isWindows()) return new Parameter[]{gpuList, wslDistribution};
        else return new Parameter[]{gpuList};
    }

    @Override
    public boolean mapsPaths() {
        return false;
    }

    @Override
    public String translatePath(String localPath) {
        return getPlatform().path(localPath);
    }

    @Override
    public String unavailableReason() {
        if (Utils.isWindows() || Utils.isUnix() || Utils.isMac()) return null;
        return "Python environments are not supported on this system";
    }

    public Platform getPlatform() {
        if (Utils.isWindows()) return new WSLPlatform(wslDistribution.getValue());
        else return new LocalPlatform(UnixInstallation.getInstallationFolder());
    }

    /**
     * @return name of the environment: image name and TensorFlow version, e.g. pixmclass-tf-2.14.0
     */
    public static String environmentName(Environment env, DockerfileEnvironment content) { // e.g. pixmclass-tf-2.14.0, data_analysis-amd_py-4.6.6
        String version = env.image.getVersion() == null || env.image.getVersion().isEmpty() ? "tf-" + content.tensorflowVersion : env.image.getVersion();
        return (env.image.getImageName() + "-" + version).replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    /**
     * Installs the environment if needed (not installed, different content, or update requested)
     * @return directory of the environment on the platform, null if the installation failed
     */
    public static String ensureEnvironment(Platform platform, Environment env, Log log) throws IOException, InterruptedException {
        String resource = env.getDockerfileResource();
        if (resource == null) {
            if (env.image == null) log.message("No version selected (Version, in the Training section of the configuration)");
            else log.message("Version " + env.image.getTag() + " cannot be used with a Python Environment: it is not a version shipped with BACMMAN (e.g. a docker image built on a host), and the content of the environment is defined by the versions shipped with BACMMAN. Choose another Version (versions are listed when Python Environment is selected), or use a Docker container");
            return null;
        }
        DockerfileEnvironment content = DockerfileEnvironment.parse(env.resourceClass, resource);
        String name = environmentName(env, content);
        String envDir = platform.environmentDirectory(name);
        String id = content.getId();
        if (!env.update && id.equals(platform.installedContentId(envDir))) return envDir;
        log.message("Installing the python environment " + name + " (can take several minutes the first time)...");
        logger.info("installing training environment {} in {}: {} (not reproduced: {})", name, envDir, content, content.ignored);
        Path tmp = Files.createTempDirectory("bacmman-training-env");
        try {
            Map<String, Path> files = new HashMap<>();
            files.put("BACMMAN_REQUIREMENTS", write(tmp.resolve("requirements.txt"), content.requirementsFile()));
            files.put("BACMMAN_DOWNLOADS", write(tmp.resolve("downloads.txt"), content.downloadsFile()));
            files.put("BACMMAN_ENV_VARS", write(tmp.resolve("env.txt"), content.environmentVariablesFile()));
            Map<String, String> vars = new HashMap<>();
            vars.put("BACMMAN_ENV_DIR", envDir);
            vars.put("BACMMAN_ENV_ID", id);
            if (env.update) vars.put("BACMMAN_UPGRADE", "1"); // packages upgraded and scripts downloaded again, without re-creating the environment
            int[] step = new int[1];
            int exit = platform.install(content.tensorflowVersion, false, vars, files, line -> {
                if (line.startsWith("--- ")) {
                    log.message(line.substring(4));
                    log.progress(++step[0], -1);
                } else if (line.startsWith("ERROR")) log.error(line);
                else log.output(line);
            });
            if (exit != 0 || !id.equals(platform.installedContentId(envDir))) {
                log.message("Installation of the python environment " + name + " failed (exit code " + exit + "): see the messages above");
                return null;
            }
            log.message("Python environment " + name + " installed");
            return envDir;
        } finally {
            Utils.deleteDirectory(tmp.toFile());
        }
    }

    static Path write(Path file, String content) throws IOException {
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    @Override
    public Session start(Environment env, Path workDir, Path tempDir, Map<String, String> otherDirs, Log log) throws IOException {
        String reason = unavailableReason();
        if (reason != null) {
            log.message(reason);
            return null;
        }
        return start(getPlatform(), env, workDir, tempDir, log);
    }

    /**
     * Installs the environment on a platform if needed and starts a session
     * @param platform e.g. {@link RemotePlatform}
     */
    public Session start(Platform platform, Environment env, Path workDir, Path tempDir, Log log) throws IOException {
        String r = platform.check(log);
        if (r != null) {
            log.message(r);
            return null;
        }
        try {
            String envDir = ensureEnvironment(platform, env, log);
            if (envDir == null) return null;
            return new PythonSession(platform, envDir, workDir, tempDir, gpuList.getValue());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.message("Installation interrupted");
            return null;
        }
    }

    @Override
    public Run attach(JSONObject json, AbstractRun.RemoteFiles remote) {
        Object pf = json.get("platform");
        if (!(pf instanceof JSONObject)) return null;
        JSONObject pj = (JSONObject) pf;
        Platform platform;
        switch (String.valueOf(pj.get("type"))) {
            case "local":
                platform = new LocalPlatform((String) pj.get("root"));
                break;
            case "wsl":
                platform = new WSLPlatform((String) pj.get("distribution"));
                break;
            case "remote":
                if (!(remote instanceof RemoteDockerExecution)) return null;
                platform = new RemotePlatform((RemoteDockerExecution) remote);
                break;
            default:
                return null;
        }
        PythonSession session = new PythonSession(platform, (String) json.get("envDir"), AbstractRun.workDir(json), null, gpuList.getValue());
        PythonSession.PythonRun run = session.new PythonRun((String) json.get("name"));
        run.initFromJSON(json);
        if (json.get("processGroup") instanceof Number) run.processGroup = ((Number) json.get("processGroup")).intValue();
        return run;
    }

    /**
     * Where environments are installed and jobs run
     */
    public interface Platform {
        /** @return null if the platform can be used, otherwise the reason (the platform may be installed by this method) */
        default String check(Log log) {return null;}
        String environmentDirectory(String name);
        /** @return content identifier of the installed environment (marker file written at the end of the installation), null if not installed */
        String installedContentId(String envDir);
        int install(String tensorflowVersion, boolean update, Map<String, String> environment, Map<String, Path> fileEnvironment, Consumer<String> log) throws IOException, InterruptedException;
        /** @return the local path as seen by jobs */
        String path(String localPath);
        /**
         * Starts a command detached (it survives BACMMAN), in the directory of the environment, with its output in {@code log} and its exit code in {@code exit} (paths seen by jobs). The command runs in its own process group, whose id is printed first in the log ({@link Run#PID_PREFIX})
         */
        void startDetached(String envDir, Map<String, String> environment, String log, String exit, List<String> command) throws IOException;
        /** sends a signal (TERM, KILL, 0) to a process group; @return true if delivered */
        boolean signalGroup(int processGroup, String signal);
        /** @return description of the platform, to attach to runs later */
        JSONObject toJSON();
    }

    /** @return command run by {@link Platform#startDetached}: environment variables, launcher of the environment (new process group), command; output and exit code redirected to files */
    static List<String> detachedCommand(String envDir, Map<String, String> environment, String log, String exit, List<String> command) {
        List<String> launcher = new ArrayList<>();
        launcher.add("env");
        environment.forEach((k, v) -> launcher.add(k + "=" + v));
        launcher.add(envDir + "/run-python.sh");
        launcher.add("-c");
        launcher.add(LAUNCH_SCRIPT);
        launcher.addAll(command);
        List<String> res = new ArrayList<>();
        res.add("nohup"); // not stopped when the terminal of BACMMAN is closed
        res.addAll(Run.wrap(envDir, log, exit, launcher));
        return res;
    }

    static String parseContentId(String marker) {
        if (marker == null) return null;
        Matcher m = Pattern.compile("\\bcontent=(\\S+)").matcher(marker);
        return m.find() ? m.group(1) : null;
    }

    /**
     * Virtual environments of this computer (Linux, macOS), in the installation folder of the UnixEngine
     */
    public static class LocalPlatform implements Platform {
        final String root;

        public LocalPlatform(String root) {
            this.root = root == null || root.isEmpty() ? UnixInstallation.DEFAULT_ROOT : root;
        }

        @Override
        public String environmentDirectory(String name) {
            return Paths.get(root, "training", name).toString();
        }

        @Override
        public String installedContentId(String envDir) {
            Path dir = Paths.get(envDir);
            if (!Files.isExecutable(dir.resolve("run-python.sh"))) return null;
            try {
                return parseContentId(new String(Files.readAllBytes(dir.resolve("VERSION")), StandardCharsets.UTF_8));
            } catch (IOException e) {
                return null;
            }
        }

        @Override
        public int install(String tensorflowVersion, boolean update, Map<String, String> environment, Map<String, Path> fileEnvironment, Consumer<String> log) throws IOException, InterruptedException {
            Map<String, String> env = new HashMap<>(environment);
            fileEnvironment.forEach((k, v) -> env.put(k, v.toString()));
            return UnixInstallation.runInstaller(root, tensorflowVersion, update, env, log);
        }

        @Override
        public String path(String localPath) {
            return localPath;
        }

        @Override
        public void startDetached(String envDir, Map<String, String> environment, String log, String exit, List<String> command) throws IOException {
            File devNull = new File("/dev/null");
            new ProcessBuilder(detachedCommand(envDir, environment, log, exit, command)).redirectInput(ProcessBuilder.Redirect.from(devNull))
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(devNull)).redirectError(ProcessBuilder.Redirect.appendTo(devNull)).start();
        }

        @Override
        public boolean signalGroup(int processGroup, String signal) {
            return run(5, "/bin/sh", "-c", "kill -s \"$0\" -- \"-$1\"", signal, String.valueOf(processGroup));
        }

        @Override
        public JSONObject toJSON() {
            JSONObject res = new JSONObject();
            res.put("type", "local");
            res.put("root", root);
            return res;
        }
    }

    /**
     * Python environments of a WSL distribution (Windows), installed in {@link WSLPredictionServer#BASE}/training
     */
    public static class WSLPlatform implements Platform {
        final String distribution;

        public WSLPlatform(String distribution) {
            this.distribution = distribution == null || distribution.isEmpty() ? WSLEngine.DEFAULT_DISTRIBUTION : distribution;
        }

        @Override
        public String check(Log log) {
            WSLInstallation.Status status = WSLInstallation.getStatus(distribution);
            if (status.state == WSLInstallation.State.OK) return null;
            if (status.state == WSLInstallation.State.ERROR) return "WSL distribution " + distribution + ": " + status;
            // distribution not created, or WSL not installed: installer of the WSLEngine (opens its own window)
            log.message("Installing WSL and the Linux distribution " + distribution + " (follow the installer window)...");
            try {
                int exit = WSLInstallation.runInstaller(distribution, UnixInstallation.LINUX_MIN_VERSION, false, true);
                if (exit == WSLInstallation.EXIT_REBOOT) return "WSL was installed: restart Windows, then start training again";
                if (exit != WSLInstallation.EXIT_OK) return "Installation of WSL failed (exit code " + exit + ")";
                return null;
            } catch (IOException e) {
                return "Could not run the WSL installer: " + e.getMessage();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "WSL installation interrupted";
            }
        }

        @Override
        public String environmentDirectory(String name) {
            return WSLPredictionServer.BASE + "/training/" + name;
        }

        @Override
        public String installedContentId(String envDir) {
            try {
                ProcessBuilder pb = new ProcessBuilder("wsl.exe", "-d", distribution, "--exec", "/bin/sh", "-c", "[ -x \"$0/run-python.sh\" ] && cat \"$0/VERSION\"", envDir).redirectErrorStream(true);
                pb.environment().put("WSL_UTF8", "1");
                Process p = pb.start();
                p.getOutputStream().close();
                String out = new String(readAll(p.getInputStream()), StandardCharsets.UTF_8).replace("\u0000", "");
                if (!p.waitFor(300, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                    return null;
                }
                return p.exitValue() == 0 ? parseContentId(out) : null;
            } catch (IOException e) {
                return null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }

        @Override
        public int install(String tensorflowVersion, boolean update, Map<String, String> environment, Map<String, Path> fileEnvironment, Consumer<String> log) throws IOException, InterruptedException {
            return WSLInstallation.runUnixInstaller(distribution, tensorflowVersion, update, environment, fileEnvironment, log);
        }

        @Override
        public String path(String localPath) {
            return WSLPredictionServer.toWSLPath(localPath, distribution);
        }

        @Override
        public void startDetached(String envDir, Map<String, String> environment, String log, String exit, List<String> command) throws IOException {
            List<String> cmd = new ArrayList<>(Arrays.asList("wsl.exe", "-d", distribution, "--exec"));
            cmd.addAll(detachedCommand(envDir, environment, log, exit, command));
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.environment().put("WSL_UTF8", "1");
            Process p = pb.start(); // wsl.exe runs until the end of the command (the distribution stays started)
            p.getOutputStream().close();
            reader(p.getInputStream());
            reader(p.getErrorStream());
        }

        static void reader(InputStream is) {
            Thread t = new Thread(() -> {
                try {
                    readAll(is);
                } catch (IOException e) { }
            });
            t.setDaemon(true);
            t.start();
        }

        @Override
        public boolean signalGroup(int processGroup, String signal) {
            return run(30, "wsl.exe", "-d", distribution, "--exec", "/bin/sh", "-c", "kill -s \"$0\" -- \"-$1\"", signal, String.valueOf(processGroup));
        }

        @Override
        public JSONObject toJSON() {
            JSONObject res = new JSONObject();
            res.put("type", "wsl");
            res.put("distribution", distribution);
            return res;
        }
    }

    /**
     * Python environments of a remote host (ssh), installed in its python environments folder ({@link RemoteHost#getPythonEnvDir()}).
     * The local working directory is seen at its copy on the host (see {@link RemoteDockerExecution}); local directories
     * outside it are seen at the directories where their files were copied ({@link #addDirectory}).
     */
    public static class RemotePlatform implements Platform {
        final RemoteDockerExecution remote;
        final RemoteHost host;
        final Map<String, String> localToRemote = new HashMap<>();
        String root;

        public RemotePlatform(RemoteDockerExecution remote) {
            this.remote = remote;
            this.host = remote.getHost();
            localToRemote.put(remote.getLocalWorkingDirectory().toString(), remote.getRemoteWorkingDirectory());
        }

        /** local directory (outside the working directory) whose files were copied to {@code remoteDir} */
        public RemotePlatform addDirectory(String localDir, String remoteDir) {
            localToRemote.put(localDir, remoteDir);
            return this;
        }

        String root() throws IOException {
            if (root == null) {
                RemoteHost.Result r = host.execShell(60, null, null, "mkdir -p " + RemoteHost.quote(host.getPythonEnvDir()) + " && cd " + RemoteHost.quote(host.getPythonEnvDir()) + " && pwd");
                if (!r.ok()) throw new IOException("Could not create the python environments folder " + host.getPythonEnvDir() + " on " + host.getName() + ": " + r);
                root = r.stdout.trim();
            }
            return root;
        }

        @Override
        public String check(Log log) {
            try {
                RemoteHost.Result r = host.execShell(60, null, null, "uname -s; command -v curl || command -v wget");
                if (!r.ok()) return "Python environment on " + host.getName() + ": curl or wget is required on the host (" + r.stdout.trim() + ")";
                root();
                return null;
            } catch (IOException e) {
                return "Could not connect to " + host.getName() + ": " + e.getMessage();
            }
        }

        @Override
        public String environmentDirectory(String name) {
            try {
                return root() + "/training/" + name;
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public String installedContentId(String envDir) {
            try {
                RemoteHost.Result r = host.execShell(60, null, null, "[ -x " + RemoteHost.quote(envDir + "/run-python.sh") + " ] && cat " + RemoteHost.quote(envDir + "/VERSION"));
                return r.ok() ? parseContentId(r.stdout) : null;
            } catch (IOException e) {
                return null;
            }
        }

        @Override
        public int install(String tensorflowVersion, boolean update, Map<String, String> environment, Map<String, Path> fileEnvironment, Consumer<String> log) throws IOException {
            String tmp = root() + "/install-" + Long.toHexString(System.nanoTime());
            Path local = Files.createTempDirectory("bacmman-remote-install");
            try {
                Path script = local.resolve("install-bacmman-unixengine.sh"), table = local.resolve("tensorflow-metal-versions.txt");
                Utils.extractResourceFile(UnixInstallation.class, "/unix/install-bacmman-unixengine.sh", script.toString());
                Utils.extractResourceFile(UnixInstallation.class, "/unix/tensorflow-metal-versions.txt", table.toString());
                host.pushFile(script, tmp);
                host.pushFile(table, tmp);
                StringBuilder cmd = new StringBuilder("env BACMMAN_METAL_TABLE=" + RemoteHost.quote(tmp + "/tensorflow-metal-versions.txt"));
                for (Map.Entry<String, String> e : environment.entrySet()) cmd.append(' ').append(e.getKey()).append('=').append(RemoteHost.quote(e.getValue()));
                for (Map.Entry<String, Path> e : fileEnvironment.entrySet()) {
                    host.pushFile(e.getValue(), tmp);
                    cmd.append(' ').append(e.getKey()).append('=').append(RemoteHost.quote(tmp + "/" + e.getValue().getFileName()));
                }
                cmd.append(" bash ").append(RemoteHost.quote(tmp + "/install-bacmman-unixengine.sh")).append(' ').append(RemoteHost.quote(root())).append(' ').append(RemoteHost.quote(tensorflowVersion));
                if (update) cmd.append(" --update");
                Consumer<String> l = line -> {
                    logger.info("installer on {}: {}", host.getName(), line);
                    if (log != null && !line.trim().isEmpty()) log.accept(line);
                };
                RemoteHost.Result r = host.execShell(0, l, l, cmd.toString());
                return r.exitCode;
            } finally {
                Utils.deleteDirectory(local.toFile());
                try {
                    host.exec("rm", "-rf", tmp);
                } catch (IOException e) { }
            }
        }

        @Override
        public String path(String localPath) {
            return TrainingContainer.mapPath(localToRemote, localPath);
        }

        @Override
        public void startDetached(String envDir, Map<String, String> environment, String log, String exit, List<String> command) throws IOException {
            String line = RemoteHost.commandLine(detachedCommand(envDir, environment, log, exit, command).toArray(new String[0])) + " > /dev/null 2>&1 < /dev/null &";
            RemoteHost.Result r = host.execShell(60, null, null, line);
            if (!r.ok()) throw new IOException("Could not start the command on " + host.getName() + ": " + r);
        }

        @Override
        public boolean signalGroup(int processGroup, String signal) {
            try {
                return host.execShell(30, null, null, "kill -s " + signal + " -- -" + processGroup + " 2>/dev/null").ok();
            } catch (IOException e) {
                return false;
            }
        }

        @Override
        public JSONObject toJSON() {
            JSONObject res = new JSONObject();
            res.put("type", "remote");
            res.put("host", host.getName());
            return res;
        }
    }

    static byte[] readAll(InputStream is) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int r;
        while ((r = is.read(buf)) > 0) bos.write(buf, 0, r);
        return bos.toByteArray();
    }

    static boolean run(int timeoutSeconds, String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            p.getInputStream().close();
            if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * A started python environment: each command is a detached process (see {@link Run})
     */
    public static class PythonSession implements Session {
        final Platform platform;
        final String envDir, workDir, tempDir, gpuList;
        final Path localWorkDir;
        final Map<String, String> environment = new LinkedHashMap<>();
        final Set<PythonRun> running = Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
        AbstractRun.RemoteFiles remote;
        volatile boolean stopped;

        public PythonSession(Platform platform, String envDir, Path workDir, Path tempDir, String gpuList) {
            this.platform = platform;
            this.envDir = envDir;
            this.localWorkDir = workDir;
            this.workDir = platform.path(workDir.toString());
            this.tempDir = tempDir == null ? null : platform.path(tempDir.toString());
            this.gpuList = gpuList == null ? "" : gpuList.replace(" ", "");
            if (platform instanceof RemotePlatform) remote = ((RemotePlatform) platform).remote;
        }

        /**
         * @param environment environment variables of the commands run afterwards
         */
        public PythonSession addEnvironment(Map<String, String> environment) {
            this.environment.putAll(environment);
            return this;
        }

        public String getEnvironmentDirectory() {
            return envDir;
        }

        public Platform getPlatform() {
            return platform;
        }

        @Override
        public String path(String localPath) {
            return platform.path(localPath);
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
        public String getId() {
            return envDir;
        }

        @Override
        public Run start(String name, String... cmd) throws IOException {
            if (stopped) throw new IOException("session stopped");
            Run.prepare(localWorkDir, name);
            Map<String, String> env = new LinkedHashMap<>();
            env.put("CUDA_DEVICE_ORDER", "PCI_BUS_ID"); // GPU numbers as listed by nvidia-smi and used by docker (default order of CUDA: fastest first)
            env.put("CUDA_VISIBLE_DEVICES", gpuList);
            env.put("PYTHONUNBUFFERED", "1");
            env.put("BACMMAN_TEMP_DIR", tempDir != null ? tempDir : workDir); // used by the training scripts instead of /dataTemp
            env.putAll(environment);
            PythonRun run = new PythonRun(name);
            String log = platform.path(run.localLog().toString()), exit = platform.path(run.localExit().toString());
            if (remote != null) { // files of a previous run on the host
                try {
                    ((RemotePlatform) platform).host.exec("sh", "-c", "mkdir -p \"$(dirname \"$0\")\"; rm -f \"$0\" \"$1\"", log, exit);
                } catch (IOException e) {
                    logger.debug("could not remove previous run files", e);
                }
            }
            logger.debug("python environment: starting {} in {}", Arrays.asList(cmd), envDir);
            platform.startDetached(envDir, env, log, exit, Arrays.asList(cmd));
            running.add(run);
            return run;
        }

        /**
         * A command running in the environment, in its own process group
         */
        public class PythonRun extends AbstractRun {
            volatile int processGroup;
            final long startTime = System.currentTimeMillis();

            PythonRun(String name) {
                super(PythonSession.this.localWorkDir, name);
                setRemote(PythonSession.this.remote);
            }

            int processGroup() {
                if (processGroup == 0) processGroup = Run.readProcessGroup(localLog());
                return processGroup;
            }

            @Override
            public boolean isAlive() {
                if (exitCode() != null) return false;
                int g = processGroup();
                if (g > 0) return platform.signalGroup(g, "0");
                return System.currentTimeMillis() - startTime < 120000; // process group not known yet
            }

            @Override
            public void stop() {
                running.remove(this);
                if (remote != null) { // process group read from the log of the host
                    try {
                        sync(false);
                    } catch (IOException e) { }
                }
                int g = processGroup();
                if (g <= 0) return;
                platform.signalGroup(g, "TERM");
                long deadline = System.currentTimeMillis() + 10000;
                while (platform.signalGroup(g, "0") && System.currentTimeMillis() < deadline) {
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
                if (platform.signalGroup(g, "0")) platform.signalGroup(g, "KILL");
            }

            @Override
            public JSONObject toJSON() {
                JSONObject res = super.toJSON();
                res.put("platform", platform.toJSON());
                res.put("envDir", envDir);
                if (processGroup() > 0) res.put("processGroup", processGroup);
                return res;
            }
        }

        @Override
        public void stop() {
            stopped = true;
            List<Thread> threads = new ArrayList<>();
            for (PythonRun r : new ArrayList<>(running)) {
                Thread t = new Thread(r::stop);
                t.start();
                threads.add(t);
            }
            for (Thread t : threads) {
                try {
                    t.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        @Override
        public boolean isRunning() {
            return !stopped && running.stream().anyMatch(PythonRun::isAlive);
        }
    }
}
