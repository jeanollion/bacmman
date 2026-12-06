package bacmman.core.training;

import org.json.simple.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * A command started in a training container, detached: it keeps running if BACMMAN is closed, and BACMMAN can attach to
 * it again (see {@link RunFile}). Its output (stdout and stderr) is written to a log file, its exit code to an exit file,
 * both in the folder {@link #RUN_DIR} of the working directory. For a remote host, the files are copied to the local
 * working directory by {@link #sync(boolean)}.
 */
public interface Run {
    String RUN_DIR = ".bacmman_runs";
    String PID_PREFIX = "BACMMAN_PID=";

    /** @return local copy of the log file (complete after {@link #sync(boolean)}) */
    Path localLog();

    /** @return local copy of the exit file */
    Path localExit();

    /**
     * Copies the log file (and the result files, e.g. the loss file, if {@code results}) of the host to the local working
     * directory; nothing for local runs
     */
    default void sync(boolean results) throws IOException {}

    /** @return true if the run is remote: {@link #sync(boolean)} must be called to update the local files */
    default boolean isRemote() {return false;}

    /**
     * @return true if the command is still running (checked on the system that runs it)
     */
    boolean isAlive();

    /**
     * @return exit code if the command has ended (read from the local exit file), null otherwise
     */
    default Integer exitCode() {
        Path exit = localExit();
        if (!Files.exists(exit)) return null;
        try {
            String s = new String(Files.readAllBytes(exit), StandardCharsets.UTF_8).trim();
            return s.isEmpty() ? null : Integer.parseInt(s);
        } catch (IOException | NumberFormatException e) {
            return null;
        }
    }

    /** stops the command (and the processes it started) */
    void stop();

    /**
     * @return description of the run, written in the run file to attach to it later
     */
    JSONObject toJSON();

    /** process group of the command, read from the log (python environments), 0 if unknown */
    static int readProcessGroup(Path log) {
        if (!Files.exists(log)) return 0;
        try (java.io.BufferedReader r = Files.newBufferedReader(log, StandardCharsets.UTF_8)) {
            for (int i = 0; i < 50; ++i) {
                String l = r.readLine();
                if (l == null) break;
                l = l.replace("\u0000", "").trim();
                if (l.startsWith(PID_PREFIX)) return Integer.parseInt(l.substring(PID_PREFIX.length()).trim());
            }
        } catch (IOException | NumberFormatException e) { }
        return 0;
    }

    static Path logFile(Path workDir, String name) {
        return workDir.resolve(RUN_DIR).resolve(name + ".log");
    }

    static Path exitFile(Path workDir, String name) {
        return workDir.resolve(RUN_DIR).resolve(name + ".exit");
    }

    /**
     * Prepares the local files of a new run: run folder created, previous log and exit files removed
     */
    static void prepare(Path workDir, String name) throws IOException {
        Files.createDirectories(workDir.resolve(RUN_DIR));
        Files.deleteIfExists(logFile(workDir, name));
        Files.deleteIfExists(exitFile(workDir, name));
    }

    /**
     * @return shell command (sh -c) that runs {@code command} with its output in {@code log} and its exit code in {@code exit}. Paths are given as arguments: no quoting needed
     */
    static List<String> wrap(String directory, String log, String exit, List<String> command) {
        List<String> res = new ArrayList<>();
        res.add("sh");
        res.add("-c");
        res.add("cd \"$1\" || exit 1; log=\"$2\"; ex=\"$3\"; shift 3; \"$@\" > \"$log\" 2>&1 < /dev/null; echo $? > \"$ex.tmp\"; mv \"$ex.tmp\" \"$ex\"");
        res.add("sh");
        res.add(directory);
        res.add(log);
        res.add(exit);
        res.addAll(command);
        return res;
    }

    static String path(JSONObject json, String key) {
        Object o = json.get(key);
        return o == null ? null : o.toString();
    }

    static Path localPath(JSONObject json, String key) {
        String p = path(json, key);
        return p == null ? null : Paths.get(p);
    }
}
