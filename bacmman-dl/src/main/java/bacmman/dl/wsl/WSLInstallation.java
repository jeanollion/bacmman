package bacmman.dl.wsl;

import bacmman.data_structure.dao.UUID;
import bacmman.utils.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Status and installation of the WSL distribution used by WSLEngine. Several TensorFlow versions can be installed side by
 * side in the distribution, each in its own python environment (/opt/bacmman-dl/tensorflow-&lt;version&gt;), installed by the
 * Linux installer of UnixEngine run inside the distribution.
 * The installer (resource /wsl/install-bacmman-wslengine.ps1) is bundled with BACMMAN, so that its version always
 * matches the engine. It is opened in a new console window, where the user follows the installation.
 */
public class WSLInstallation {
    private static final Logger logger = LoggerFactory.getLogger(WSLInstallation.class);
    static final String INSTALLER_RESOURCE = "/wsl/install-bacmman-wslengine.ps1";
    static final String UNIX_INSTALLER_RESOURCE = "/unix/install-bacmman-unixengine.sh"; // run inside the distribution
    public static final int EXIT_OK = 0, EXIT_REBOOT = 3;

    public enum State {OK, NOT_INSTALLED, NO_WSL, ERROR}

    public static class Status {
        public final State state;
        /** TensorFlow versions installed in the distribution (one environment per version), in increasing order */
        public final List<String> tensorflowVersions;
        /** the distribution still has the environment of a previous installer (single environment, replaced at next installation) */
        public final boolean previousLayout;
        public final String message;
        Status(State state, List<String> tensorflowVersions, boolean previousLayout, String message) {
            this.state = state;
            this.tensorflowVersions = tensorflowVersions == null ? Collections.emptyList() : tensorflowVersions;
            this.previousLayout = previousLayout;
            this.message = message;
        }
        Status(State state, String message) {
            this(state, null, false, message);
        }
        public boolean isInstalled(String tensorflowVersion) {
            return state == State.OK && tensorflowVersions.contains(tensorflowVersion);
        }
        @Override
        public String toString() {
            return state + (tensorflowVersions.isEmpty() ? "" : " tensorflow=" + tensorflowVersions) + (previousLayout ? " previous-layout" : "") + (message != null ? " (" + message + ")" : "");
        }
    }

    /**
     * Lists the TensorFlow versions installed in the distribution, from the marker files written at the end of successful
     * installations (tensorflow is not imported: this takes about a second once WSL is started).
     */
    public static Status getStatus(String distribution) {
        String base = WSLPredictionServer.BASE;
        String script = "for f in " + base + "/tensorflow-*/VERSION; do [ -f \"$f\" ] && echo \"ENV $(cat \"$f\")\"; done; " +
                "[ -x " + base + "/venv/bin/python ] && echo PREVIOUS_LAYOUT; echo STATUS_OK";
        List<String> cmd = Arrays.asList("wsl.exe", "-d", distribution, "-u", "root", "--exec", "/bin/sh", "-c", script);
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().put("WSL_UTF8", "1");
        String output;
        int exit;
        try {
            Process p = pb.start();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                try (InputStream is = p.getInputStream()) {
                    byte[] buf = new byte[4096];
                    int r;
                    while ((r = is.read(buf)) > 0) bos.write(buf, 0, r);
                } catch (IOException e) { }
            });
            reader.setDaemon(true);
            reader.start();
            if (!p.waitFor(300, TimeUnit.SECONDS)) { // first start of WSL can be slow
                p.destroyForcibly();
                return new Status(State.ERROR, "WSL did not answer within 5 minutes");
            }
            reader.join(5000);
            exit = p.exitValue();
            output = new String(bos.toByteArray(), StandardCharsets.UTF_8).replace("\u0000", "");
        } catch (IOException e) {
            return new Status(State.NO_WSL, "wsl.exe not found: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Status(State.ERROR, "interrupted");
        }
        logger.debug("WSL status of {}: exit {} output: {}", distribution, exit, output);
        return parseStatus(exit, output);
    }

    static Status parseStatus(int exit, String output) {
        if (exit == 0 && output.contains("STATUS_OK")) {
            List<String> versions = new ArrayList<>();
            Matcher m = Pattern.compile("^ENV .*\\btensorflow=(\\S+)", Pattern.MULTILINE).matcher(output);
            while (m.find()) versions.add(m.group(1));
            versions.sort(WSLInstallation::compareVersions);
            return new Status(State.OK, versions, output.contains("PREVIOUS_LAYOUT"), null);
        }
        String lower = output.toLowerCase();
        if (lower.contains("wsl_e_distro_not_found") || lower.contains("there is no distribution"))
            return new Status(State.NOT_INSTALLED, null);
        if (lower.contains("not installed") || lower.contains("not enabled") || lower.contains("wsl --install"))
            return new Status(State.NO_WSL, output.trim());
        return new Status(State.ERROR, output.trim());
    }

    static int compareVersions(String v1, String v2) {
        String[] a = v1.split("\\."), b = v2.split("\\.");
        for (int i = 0; i < Math.max(a.length, b.length); ++i) {
            try {
                int x = i < a.length ? Integer.parseInt(a[i]) : 0, y = i < b.length ? Integer.parseInt(b[i]) : 0;
                if (x != y) return Integer.compare(x, y);
            } catch (NumberFormatException e) {
                return v1.compareTo(v2);
            }
        }
        return 0;
    }

    /**
     * Opens the installer in a new console window and waits until it is closed.
     * @param update also update Ubuntu and python packages
     * @param automatic no question in the installer window (WSL is updated if needed), and the window closes at the end unless the installation failed
     * @return exit code of the installer: {@link #EXIT_OK}, {@link #EXIT_REBOOT} (WSL was installed: restart Windows), other: error or canceled
     */
    public static int runInstaller(String distribution, String tensorflowVersion, boolean update, boolean automatic) throws IOException, InterruptedException {
        if (!Utils.isWindows()) throw new IOException("The WSL installer only runs on Windows");
        Path dir = Paths.get(System.getProperty("java.io.tmpdir"), "bacmman-wsl");
        Files.createDirectories(dir);
        String id = UUID.get().toHexString();
        Path script = dir.resolve("install-bacmman-wslengine_" + id + ".ps1");
        Path unixScript = dir.resolve("install-bacmman-unixengine_" + id + ".sh");
        try (InputStream is = WSLInstallation.class.getResourceAsStream(INSTALLER_RESOURCE)) {
            if (is == null) throw new IOException("resource not found: " + INSTALLER_RESOURCE);
            Files.copy(is, script, StandardCopyOption.REPLACE_EXISTING);
        }
        try (InputStream is = WSLInstallation.class.getResourceAsStream(UNIX_INSTALLER_RESOURCE)) {
            if (is == null) throw new IOException("resource not found: " + UNIX_INSTALLER_RESOURCE);
            Files.copy(is, unixScript, StandardCopyOption.REPLACE_EXISTING);
        }
        try {
            // java starts processes without console window: "start /wait" opens one, in which the user follows the installation
            List<String> cmd = new ArrayList<>(Arrays.asList("cmd.exe", "/c", "start", "BACMMAN TensorFlow GPU (WSL) installer", "/wait",
                    "powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", script.toString(),
                    "-DistroName", distribution, "-TensorflowVersion", tensorflowVersion, "-UnixInstaller", unixScript.toString()));
            if (automatic) cmd.addAll(Arrays.asList("-Quiet", "-PauseOnError"));
            else cmd.add("-PauseAtEnd");
            if (update) cmd.add("-Update");
            logger.debug("running WSL installer: {}", cmd);
            Process p = new ProcessBuilder(cmd).start();
            p.getInputStream().close();
            return p.waitFor();
        } finally {
            try {
                Files.deleteIfExists(script);
                Files.deleteIfExists(unixScript);
            } catch (IOException e) { }
        }
    }

    /**
     * Runs the Linux installer (install-bacmman-unixengine.sh) inside an existing distribution (created by {@link #runInstaller}),
     * as root, in the directory {@link WSLPredictionServer#BASE}. Used for training environments: the variables of
     * {@code environment} are passed to the installer, local files given as values of {@code fileEnvironment} are
     * converted to paths of the distribution. The output is sent to {@code log} line by line.
     * @return exit code of the installer (0: success)
     */
    public static int runUnixInstaller(String distribution, String tensorflowVersion, boolean update, Map<String, String> environment, Map<String, Path> fileEnvironment, Consumer<String> log) throws IOException, InterruptedException {
        Path dir = Paths.get(System.getProperty("java.io.tmpdir"), "bacmman-wsl");
        Files.createDirectories(dir);
        String id = UUID.get().toHexString();
        Path unixScript = dir.resolve("install-bacmman-unixengine_" + id + ".sh");
        Path table = dir.resolve("tensorflow-metal-versions_" + id + ".txt");
        try (InputStream is = WSLInstallation.class.getResourceAsStream(UNIX_INSTALLER_RESOURCE)) {
            if (is == null) throw new IOException("resource not found: " + UNIX_INSTALLER_RESOURCE);
            // windows line endings would break bash
            String content = new String(readAll(is), StandardCharsets.UTF_8).replace("\r\n", "\n");
            Files.write(unixScript, content.getBytes(StandardCharsets.UTF_8));
        }
        try (InputStream is = WSLInstallation.class.getResourceAsStream("/unix/tensorflow-metal-versions.txt")) {
            if (is != null) Files.copy(is, table, StandardCopyOption.REPLACE_EXISTING);
        }
        try {
            List<String> cmd = new ArrayList<>(Arrays.asList("wsl.exe", "-d", distribution, "-u", "root", "--cd", "/", "--exec", "env"));
            if (Files.exists(table)) cmd.add("BACMMAN_METAL_TABLE=" + WSLPredictionServer.toWSLPath(table.toString(), distribution));
            if (environment != null) environment.forEach((k, v) -> cmd.add(k + "=" + v));
            if (fileEnvironment != null) fileEnvironment.forEach((k, v) -> cmd.add(k + "=" + WSLPredictionServer.toWSLPath(v.toString(), distribution)));
            cmd.addAll(Arrays.asList("bash", WSLPredictionServer.toWSLPath(unixScript.toString(), distribution), WSLPredictionServer.BASE, tensorflowVersion));
            if (update) cmd.add("--update");
            logger.debug("running Unix installer in WSL: {}", cmd);
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
            pb.environment().put("WSL_UTF8", "1");
            Process p = pb.start();
            p.getOutputStream().close();
            try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    line = line.replace("\u0000", "");
                    logger.info("WSL installer: {}", line);
                    if (log != null && !line.trim().isEmpty()) log.accept(line);
                }
            } catch (java.io.InterruptedIOException e) {
                p.destroy();
                throw new InterruptedException("installation interrupted");
            }
            return p.waitFor();
        } finally {
            try {
                Files.deleteIfExists(unixScript);
                Files.deleteIfExists(table);
            } catch (IOException e) { }
        }
    }

    static byte[] readAll(InputStream is) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int r;
        while ((r = is.read(buf)) > 0) bos.write(buf, 0, r);
        return bos.toByteArray();
    }
}
