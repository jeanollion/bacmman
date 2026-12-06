package bacmman.dl.unix;

import bacmman.data_structure.dao.UUID;
import bacmman.plugins.DLEngine;
import bacmman.ui.PropertyUtils;
import bacmman.utils.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Python environments of UnixEngine (Linux and macOS): one virtual environment per TensorFlow version, in a root directory
 * (see the installer, resource {@value #INSTALLER_RESOURCE}, bundled with BACMMAN so that its version always matches the engine).
 * On macOS with Apple silicon, TensorFlow runs on the GPU through the tensorflow-metal plugin, which is only released for some
 * TensorFlow versions (see {@link #METAL_VERSIONS}; more recent versions are allowed as untested, and checked by the
 * installer). On Intel Macs, TensorFlow (<= 2.16) runs on the CPU.
 */
public class UnixInstallation {
    private static final Logger logger = LoggerFactory.getLogger(UnixInstallation.class);
    static final String INSTALLER_RESOURCE = "/unix/install-bacmman-unixengine.sh";
    public static final String DEFAULT_ROOT = Paths.get(System.getProperty("user.home"), ".bacmman", "dl-env").toString();

    /**
     * @return the installation folder chosen in the Option menu (BACMMAN settings), or the default one
     */
    public static String getInstallationFolder() {
        List<String> used = PropertyUtils.getStrings(PropertyUtils.UNIX_ENGINE_DIR);
        return used.isEmpty() ? DEFAULT_ROOT : used.get(0);
    }

    /**
     * @return installation folders chosen on this computer, most recent first (the first one is the current one),
     * followed by the default folder if it is not among them
     */
    public static List<String> getInstallationFolders() {
        List<String> res = new ArrayList<>(PropertyUtils.getStrings(PropertyUtils.UNIX_ENGINE_DIR));
        if (!res.contains(DEFAULT_ROOT)) res.add(DEFAULT_ROOT);
        return res;
    }

    /**
     * sets the installation folder (put first in the list of folders recorded in BACMMAN settings)
     */
    public static void setInstallationFolder(String folder) {
        PropertyUtils.addFirstStringToList(PropertyUtils.UNIX_ENGINE_DIR, folder);
    }

    /**
     * @return GPU list of python engines (UnixEngine, WSLEngine) chosen in the Option menu
     */
    public static String getGPUList() {
        return PropertyUtils.get(PropertyUtils.PYTHON_ENGINE_GPU_LIST, "0");
    }

    /**
     * List of tested TensorFlow / tensorflow-metal pairs (Apple silicon), shared with the installer. Apple publishes these
     * pairs only as a table on the PyPI page of tensorflow-metal (the package does not declare which TensorFlow versions it
     * supports), so they are listed in this resource: update it when Apple publishes a new release.
     */
    static final String METAL_TABLE_RESOURCE = "/unix/tensorflow-metal-versions.txt";
    /**
     * Tested TensorFlow versions on Apple silicon -> tensorflow-metal version (pip syntax), read from {@value #METAL_TABLE_RESOURCE}.
     */
    public static final Map<String, String> METAL_VERSIONS = Collections.unmodifiableMap(readMetalTable());

    static Map<String, String> readMetalTable() {
        Map<String, String> res = new LinkedHashMap<>();
        try (InputStream is = UnixInstallation.class.getResourceAsStream(METAL_TABLE_RESOURCE)) {
            if (is == null) throw new IOException("resource not found");
            BufferedReader r = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] parts = line.split("\\s+");
                if (parts.length >= 2) res.put(parts[0], parts[1]);
            }
        } catch (IOException e) {
            logger.error("could not read the list of TensorFlow versions for Apple silicon: {}", METAL_TABLE_RESOURCE, e);
        }
        return res;
    }

    /**
     * @return most recent tested TensorFlow version on Apple silicon
     */
    public static String latestTestedMetalVersion() {
        String latest = null;
        for (String v : METAL_VERSIONS.keySet()) if (latest == null || compareVersions(v, latest) > 0) latest = v;
        return latest;
    }

    /**
     * @return true on Apple silicon, if the version is more recent than all tested versions: it is installed with the most
     * recent tensorflow-metal, and kept only if the check of the installer passes (same results on the GPU as on the CPU)
     */
    public static boolean isUntestedVersion(String tensorflowVersion) {
        String v = tensorflowVersion.trim();
        return isAppleSilicon() && isValidVersionString(v) && !METAL_VERSIONS.containsKey(v) && latestTestedMetalVersion() != null && compareVersions(v, latestTestedMetalVersion()) > 0;
    }

    static boolean isValidVersionString(String v) {
        return v.matches("2\\.\\d+\\.\\d+");
    }

    public static int compareVersions(String v1, String v2) {
        String[] a = v1.split("\\."), b = v2.split("\\.");
        for (int i = 0; i < Math.max(a.length, b.length); ++i) {
            int x = i < a.length ? Integer.parseInt(a[i]) : 0, y = i < b.length ? Integer.parseInt(b[i]) : 0;
            if (x != y) return Integer.compare(x, y);
        }
        return 0;
    }

    /** most recent TensorFlow version available for Intel Macs */
    public static final String MAC_INTEL_MAX_VERSION = "2.16.2";
    /**
     * oldest TensorFlow version supported on Linux: from 2.14, the CUDA libraries are installed as python packages with
     * TensorFlow; older versions would need CUDA and cuDNN installed on the system, in the exact versions they were
     * built for (otherwise TensorFlow silently runs on the CPU)
     */
    public static final String LINUX_MIN_VERSION = "2.14.0";
    private static Boolean appleSilicon;

    /**
     * @return true on a Mac with Apple silicon, including when java runs under Rosetta
     */
    public static synchronized boolean isAppleSilicon() {
        if (appleSilicon == null) {
            appleSilicon = false;
            if (Utils.isMac()) {
                String arch = System.getProperty("os.arch", "");
                if (arch.equals("aarch64") || arch.equals("arm64")) appleSilicon = true;
                else { // java may run under Rosetta
                    try {
                        Process p = new ProcessBuilder("sysctl", "-n", "hw.optional.arm64").redirectErrorStream(true).start();
                        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                            String line = r.readLine();
                            appleSilicon = line != null && line.trim().equals("1");
                        }
                        p.waitFor();
                    } catch (IOException e) {
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }
        return appleSilicon;
    }

    /**
     * @return null if the TensorFlow version can be installed on this system, otherwise the reason why it cannot (for the user)
     */
    public static String checkVersion(String tensorflowVersion) {
        String v = tensorflowVersion.trim();
        if (!isValidVersionString(v)) return "invalid TensorFlow version: \"" + v + "\" (expected 2.x.y, e.g. 2.18.0)";
        if (isAppleSilicon()) {
            if (!METAL_VERSIONS.containsKey(v) && !isUntestedVersion(v)) return "TensorFlow " + v + " cannot run on the GPU of Apple processors (no compatible tensorflow-metal plugin). Choose one of: " + String.join(", ", METAL_VERSIONS.keySet()) + ", or a version more recent than " + latestTestedMetalVersion();
        } else if (Utils.isMac()) {
            if (compareVersions(v, MAC_INTEL_MAX_VERSION) > 0) return "TensorFlow " + v + " is not available for Macs with Intel processors (most recent version: " + MAC_INTEL_MAX_VERSION + ")";
        } else if (compareVersions(v, LINUX_MIN_VERSION) < 0) {
            return "TensorFlow " + v + " is not supported by this engine on Linux (oldest version: " + LINUX_MIN_VERSION + ", which installs the CUDA libraries needed to use the GPU). Use DockerEngine for older versions";
        }
        return null;
    }

    /**
     * @return default TensorFlow version for this system
     */
    public static String defaultVersion(String version) {
        if (Utils.isMac() && (checkVersion(version) != null || isUntestedVersion(version))) return isAppleSilicon() ? latestTestedMetalVersion() : MAC_INTEL_MAX_VERSION;
        return version;
    }

    public static Path getEnvironmentDirectory(String root, String tensorflowVersion) {
        return Paths.get(root.isEmpty() ? DEFAULT_ROOT : root).resolve("tensorflow-" + tensorflowVersion);
    }

    /**
     * @return launcher of the python of the environment (sets the CUDA library paths)
     */
    public static Path getPythonLauncher(String root, String tensorflowVersion) {
        return getEnvironmentDirectory(root, tensorflowVersion).resolve("run-python.sh");
    }

    /**
     * @return content of the marker file written at the end of a successful installation (key=value pairs, e.g.
     * tensorflow, python, platform, tensorflow-metal, tested), or null if the installation did not complete
     */
    public static Map<String, String> readMarker(Path environmentDirectory) {
        Path marker = environmentDirectory.resolve("VERSION");
        if (!Files.isRegularFile(marker)) return null;
        try {
            Map<String, String> res = new LinkedHashMap<>();
            for (String token : new String(Files.readAllBytes(marker), StandardCharsets.UTF_8).trim().split("\\s+")) {
                int i = token.indexOf('=');
                if (i > 0) res.put(token.substring(0, i), token.substring(i + 1));
            }
            return res;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * @return short status of a TensorFlow version, for a menu (e.g. "TensorFlow 2.18.0: installed")
     */
    public static String shortStatus(String root, String tensorflowVersion) {
        String v = tensorflowVersion.trim();
        if (isInstalled(root, v)) return "TensorFlow " + v + ": installed";
        if (Files.isDirectory(getEnvironmentDirectory(root, v))) return "TensorFlow " + v + ": incomplete installation";
        return "TensorFlow " + v + ": not installed";
    }

    /**
     * disk space needed to install one TensorFlow version, in GB. The python packages are stored once in the cache of the
     * installation folder (about 3.5 GB per version, measured on Linux with the CUDA libraries), and linked into the
     * environment of the version; python itself and temporary files need some more.
     */
    public static final double REQUIRED_SPACE_GB = 5;
    /**
     * below this free space (GB), installing is possible but leaves the disk almost full: the user is warned
     */
    public static final double LOW_SPACE_GB = 10;
    public static final String CHANGE_FOLDER_HINT = "Choose another folder in the menu Option > Python Engine Options > Installation Folder, or free space on the disk";

    /**
     * @return usable space (GB) of the disk of the folder (or of its closest existing parent folder), or -1 if unknown
     */
    public static double freeSpaceGB(String root) {
        Path p = Paths.get(root.isEmpty() ? DEFAULT_ROOT : root).toAbsolutePath();
        while (p != null && !Files.exists(p)) p = p.getParent();
        if (p == null) return -1;
        try {
            return Files.getFileStore(p).getUsableSpace() / 1e9;
        } catch (IOException e) {
            return -1;
        }
    }

    /**
     * @return TensorFlow versions completely installed in the folder
     */
    public static List<String> installedVersions(String root) {
        Path rootDir = Paths.get(root.isEmpty() ? DEFAULT_ROOT : root);
        List<String> res = new ArrayList<>();
        if (!Files.isDirectory(rootDir)) return res;
        try (java.util.stream.Stream<Path> dirs = Files.list(rootDir)) {
            dirs.map(d -> d.getFileName().toString()).filter(n -> n.startsWith("tensorflow-")).map(n -> n.substring("tensorflow-".length()))
                    .filter(v -> isInstalled(root, v)).sorted((a, b) -> isValidVersionString(a) && isValidVersionString(b) ? compareVersions(a, b) : a.compareTo(b)).forEach(res::add);
        } catch (IOException e) { }
        return res;
    }

    /**
     * Checks the free disk space needed to install a TensorFlow version in the installation folder.
     * @param version version to install, or null for any version that is not installed yet (e.g. when the folder is chosen)
     * @return null if there is enough space (or if the version is already installed, or if the space cannot be determined),
     * an error if there is not enough space, a warning if there is little space. The message does not say how to
     * change the folder (see {@link #CHANGE_FOLDER_HINT})
     */
    public static DLEngine.InstallationIssue checkSpace(String root, String version) {
        if (version != null && isInstalled(root, version)) return null;
        double free = freeSpaceGB(root);
        if (free < 0) return null;
        String what = version == null ? "a TensorFlow version" : "TensorFlow " + version;
        String freeS = String.format(Locale.ROOT, "%.1f", free);
        if (free < REQUIRED_SPACE_GB) {
            return new DLEngine.InstallationIssue(true, "Not enough disk space to install " + what + " for UnixEngine in the folder " + root + ": " + freeS + " GB free, about " + (int)REQUIRED_SPACE_GB + " GB needed.");
        } else if (free < LOW_SPACE_GB) {
            return new DLEngine.InstallationIssue(false, "Little disk space left to install " + what + " for UnixEngine in the folder " + root + ": " + freeS + " GB free, about " + (int)REQUIRED_SPACE_GB + " GB needed: the disk will be almost full after the installation.");
        }
        return null;
    }

    /**
     * @return description, for the user, of the environments installed in the root directory and of the selected version
     */
    public static String describeInstallations(String root, String selectedVersion) {
        Path rootDir = Paths.get(root.isEmpty() ? DEFAULT_ROOT : root);
        String selected = selectedVersion.trim();
        StringBuilder sb = new StringBuilder();
        sb.append("Python environments of the Unix engine, in ").append(rootDir).append(":");
        List<Path> envs = new ArrayList<>();
        if (Files.isDirectory(rootDir)) {
            try (java.util.stream.Stream<Path> dirs = Files.list(rootDir)) {
                dirs.filter(d -> Files.isDirectory(d) && d.getFileName().toString().startsWith("tensorflow-")).forEach(envs::add);
            } catch (IOException e) {
                sb.append("\n  (could not read the folder: ").append(e.getMessage()).append(")");
            }
        }
        envs.sort((a, b) -> {
            String va = a.getFileName().toString().substring("tensorflow-".length()), vb = b.getFileName().toString().substring("tensorflow-".length());
            if (isValidVersionString(va) && isValidVersionString(vb)) return compareVersions(va, vb);
            return va.compareTo(vb);
        });
        if (envs.isEmpty()) sb.append("\n  none");
        for (Path env : envs) {
            String v = env.getFileName().toString().substring("tensorflow-".length());
            sb.append("\n  - TensorFlow ").append(v);
            Map<String, String> marker = readMarker(env);
            if (marker == null || !isInstalled(root, v)) {
                sb.append(": incomplete installation (installation interrupted or failed: it is done again at next use)");
            } else {
                List<String> details = new ArrayList<>();
                if (marker.containsKey("python")) details.add("python " + marker.get("python"));
                if (marker.containsKey("tensorflow-metal")) {
                    details.add("tensorflow-metal " + marker.get("tensorflow-metal"));
                    details.add("no".equals(marker.get("tested")) ? "untested version, GPU check passed" : "GPU check passed");
                }
                if (!details.isEmpty()) sb.append(" (").append(String.join(", ", details)).append(")");
            }
            if (v.equals(selected)) sb.append("  <- selected");
        }
        boolean selectedListed = envs.stream().anyMatch(e -> e.getFileName().toString().equals("tensorflow-" + selected));
        if (!selectedListed) {
            String error = checkVersion(selected);
            if (error != null) sb.append("\nSelected version: ").append(error);
            else {
                sb.append("\nSelected version: TensorFlow ").append(selected).append(" is not installed: it will be installed automatically at next use");
                if (isUntestedVersion(selected)) sb.append(" (untested version on Apple processors: kept only if the GPU check passes)");
            }
        }
        int running = UnixPredictionServer.runningCount();
        sb.append("\nRunning prediction servers: ").append(running).append(running > 0 ? " (right-click > Stop Prediction Servers to release the GPU memory)" : "");
        return sb.toString();
    }

    /**
     * @return true if the installation of the environment completed (marker file written at the end of the installer)
     */
    public static boolean isInstalled(String root, String tensorflowVersion) {
        Path dir = getEnvironmentDirectory(root, tensorflowVersion);
        Path marker = dir.resolve("VERSION");
        if (!Files.isRegularFile(marker) || !Files.isExecutable(dir.resolve("run-python.sh")) || !Files.isExecutable(dir.resolve("venv").resolve("bin").resolve("python"))) return false;
        try {
            String content = new String(Files.readAllBytes(marker), StandardCharsets.UTF_8);
            Matcher m = Pattern.compile("tensorflow=(\\S+)").matcher(content);
            return m.find() && m.group(1).equals(tensorflowVersion);
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Runs the installer; its output is sent to {@code log} line by line
     * @param update the environment is re-created
     * @return exit code of the installer (0: success)
     */
    public static int runInstaller(String root, String tensorflowVersion, boolean update, Consumer<String> log) throws IOException, InterruptedException {
        return runInstaller(root, tensorflowVersion, update, null, log);
    }

    /**
     * Runs the installer; its output is sent to {@code log} line by line
     * @param update the environment is re-created
     * @param environment environment variables of the installer (e.g. BACMMAN_ENV_DIR, BACMMAN_REQUIREMENTS: training environments, see the installer)
     * @return exit code of the installer (0: success)
     */
    public static int runInstaller(String root, String tensorflowVersion, boolean update, Map<String, String> environment, Consumer<String> log) throws IOException, InterruptedException {
        Path dir = Paths.get(System.getProperty("java.io.tmpdir"), "bacmman-unix-engine");
        Files.createDirectories(dir);
        Path script = dir.resolve("install-bacmman-unixengine_" + UUID.get().toHexString() + ".sh");
        try (InputStream is = UnixInstallation.class.getResourceAsStream(INSTALLER_RESOURCE)) {
            if (is == null) throw new IOException("resource not found: " + INSTALLER_RESOURCE);
            Files.copy(is, script, StandardCopyOption.REPLACE_EXISTING);
        }
        Path table = dir.resolve("tensorflow-metal-versions_" + UUID.get().toHexString() + ".txt");
        try (InputStream is = UnixInstallation.class.getResourceAsStream(METAL_TABLE_RESOURCE)) {
            if (is == null) throw new IOException("resource not found: " + METAL_TABLE_RESOURCE);
            Files.copy(is, table, StandardCopyOption.REPLACE_EXISTING);
        }
        try {
            List<String> cmd = new ArrayList<>(Arrays.asList("bash", script.toString(), root.isEmpty() ? DEFAULT_ROOT : root, tensorflowVersion));
            if (update) cmd.add("--update");
            logger.debug("running Unix engine installer: {}", cmd);
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
            pb.environment().put("BACMMAN_METAL_TABLE", table.toString());
            if (environment != null) pb.environment().putAll(environment);
            Process p = pb.start();
            p.getOutputStream().close();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    logger.info("Unix engine installer: {}", line);
                    if (log != null && !line.trim().isEmpty()) log.accept(line);
                }
            } catch (InterruptedIOException e) {
                p.destroy();
                throw new InterruptedException("installation interrupted");
            }
            return p.waitFor();
        } finally {
            try {
                Files.deleteIfExists(script);
                Files.deleteIfExists(table);
            } catch (IOException e) { }
        }
    }
}
