package bacmman.dl.wsl;

import bacmman.dl.PredictionServer;
import bacmman.dl.ProcessPredictionServer;
import bacmman.utils.Utils;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Python prediction server (see {@link PredictionServer}) running in a WSL distribution, started through wsl.exe.
 * Requests and results are exchanged through the process' stdin / stdout: no file is written, file sharing between
 * Windows and WSL being slow.
 * <p>
 * For development on another system, the system property {@value #COMMAND_PROPERTY} replaces the command that starts
 * python (space-separated, e.g. "docker run -i --rm --gpus all -v /path:/path image python"): paths are then not converted.
 */
public class WSLPredictionServer extends ProcessPredictionServer {
    /** folder of the environments in the distribution: one sub-folder tensorflow-&lt;version&gt; per TensorFlow version */
    public static final String BASE = "/opt/bacmman-dl";
    public static final String COMMAND_PROPERTY = "bacmman.wslengine.command";
    static final Set<WSLPredictionServer> RUNNING = Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

    public static int runningCount() {
        return RUNNING.size();
    }

    /**
     * Stops the servers running in a distribution (e.g. before updating it). Engines restart their server at next use.
     * @param tensorflowVersion only the servers of this TensorFlow version; null: all servers of the distribution
     */
    public static void closeAll(String distribution, String tensorflowVersion) {
        for (WSLPredictionServer s : new ArrayList<>(RUNNING)) {
            if (s.distribution.equalsIgnoreCase(distribution) && (tensorflowVersion == null || tensorflowVersion.equals(s.tensorflowVersion))) s.close();
        }
    }

    /**
     * @return launcher of the python of the environment of a TensorFlow version, in the distribution (sets the paths of the
     * CUDA libraries, see the installer of UnixEngine)
     */
    public static String launcher(String tensorflowVersion) {
        return BASE + "/tensorflow-" + tensorflowVersion + "/run-python.sh";
    }

    final String distribution, tensorflowVersion;

    /**
     * @param gpuList comma-separated GPU ids (nvidia-smi order); empty: CPU
     */
    public WSLPredictionServer(String distribution, String tensorflowVersion, String gpuList, boolean allowGrowth) throws IOException {
        this(distribution, tensorflowVersion, gpuList, allowGrowth, PredictionServer.extractScript(Paths.get(System.getProperty("java.io.tmpdir"), "bacmman-wsl"), true));
    }

    private WSLPredictionServer(String distribution, String tensorflowVersion, String gpuList, boolean allowGrowth, Path script) throws IOException {
        super("WSL prediction server", command(distribution, tensorflowVersion, gpuList, allowGrowth, script), script, Collections.singletonMap("WSL_UTF8", "1")); // wsl.exe messages in UTF-8 instead of UTF-16
        this.distribution = distribution;
        this.tensorflowVersion = tensorflowVersion;
        RUNNING.add(this);
    }

    static boolean overridden() {
        String override = System.getProperty(COMMAND_PROPERTY);
        return override != null && !override.trim().isEmpty();
    }

    static List<String> command(String distribution, String tensorflowVersion, String gpuList, boolean allowGrowth, Path script) throws IOException {
        if (!overridden() && !Utils.isWindows()) throw new IOException("WSL is only available on Windows");
        List<String> command = new ArrayList<>();
        if (overridden()) command.addAll(Arrays.asList(System.getProperty(COMMAND_PROPERTY).trim().split("\\s+")));
        else command.addAll(Arrays.asList("wsl.exe", "-d", distribution, "--cd", "/", "--exec", launcher(tensorflowVersion)));
        command.add(overridden() ? script.toString() : toWSLPath(script.toString(), distribution));
        command.add("--gpus=" + (gpuList == null ? "" : gpuList.replace(" ", "")));
        command.add("--label=WSL");
        if (allowGrowth) command.add("--allow-growth");
        return command;
    }

    /**
     * Converts a Windows path to the corresponding path inside WSL (C:\a\b -> /mnt/c/a/b).
     */
    @Override
    public String translatePath(String path) {
        if (overridden()) return path;
        return toWSLPath(path, distribution);
    }

    public static String toWSLPath(String path, String distribution) {
        String p = path.replace('\\', '/');
        if (p.matches("^[A-Za-z]:(/.*)?$")) return "/mnt/" + Character.toLowerCase(p.charAt(0)) + (p.length() > 2 ? p.substring(2) : "");
        Matcher m = Pattern.compile("^//(wsl\\.localhost|wsl\\$)/([^/]+)(/.*)?$", Pattern.CASE_INSENSITIVE).matcher(p);
        if (m.matches()) {
            if (m.group(2).equalsIgnoreCase(distribution)) return m.group(3) == null ? "/" : m.group(3);
            throw new IllegalArgumentException("Path " + path + " is in another WSL distribution (" + m.group(2) + "): copy it to a local drive");
        }
        if (p.startsWith("/")) return p; // already a linux path
        throw new IllegalArgumentException("Path " + path + " cannot be accessed from WSL (network path?): copy it to a local drive");
    }

    /**
     * @return explanation of why the server stopped, from its last error output
     */
    @Override
    public String diagnostic() {
        String lower = getLogTail(60).toLowerCase();
        if (lower.contains("there is no distribution with the supplied name") || lower.contains("wsl_e_distro_not_found"))
            return "The WSL distribution '" + distribution + "' is not installed: right-click on WSLEngine > Check / Install WSL Environment (see BACMMAN wiki, Installation page).";
        if (lower.contains("no such file or directory") && lower.contains(BASE))
            return "TensorFlow " + tensorflowVersion + " is not installed in the WSL distribution '" + distribution + "': right-click on WSLEngine > Check / Install WSL Environment.";
        if (lower.contains("wsl") && (lower.contains("not installed") || lower.contains("not enabled")))
            return "WSL is not installed or not enabled.";
        return super.diagnostic();
    }

    @Override
    public void close() {
        RUNNING.remove(this);
        super.close();
    }
}
