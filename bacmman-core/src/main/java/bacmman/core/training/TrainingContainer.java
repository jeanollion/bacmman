package bacmman.core.training;

import bacmman.configuration.parameters.Parameter;
import bacmman.core.DockerGateway;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Where the python scripts of deep-learning training (and other python tools, e.g. jupyter) run: a docker container, a python
 * environment (Linux / macOS, or WSL on Windows)... An instance holds the parameters of its type (GPUs, memory...).
 * <br>The software installed in the environment is described by a dockerfile (see {@link Environment}): docker builds it,
 * python environments install the same packages and scripts.
 */
public interface TrainingContainer {
    /**
     * @return name of the type, as displayed in the choice of container
     */
    String getName();

    /**
     * @return parameters of this container type (displayed under the choice of container)
     */
    Parameter[] getParameters();

    /**
     * @return true if the local directories are seen at other paths by the jobs (docker: mounted at /data, /data0...): the
     * paths written in configuration files must then be translated with {@link Session#path(String)}
     */
    boolean mapsPaths();

    /**
     * @param localPath a local path
     * @return path seen by the jobs, for containers that do not map paths (see {@link #mapsPaths()}), e.g. path of a WSL distribution
     */
    default String translatePath(String localPath) {return localPath;}

    /**
     * @return true if this container can be used on this computer (e.g. docker reachable, operating system supported)
     */
    default String unavailableReason() {return null;}

    /**
     * Prepares the environment (builds or pulls the image, installs the python environment) and starts a session.
     * @param env software of the environment
     * @param workDir working directory: seen by the jobs at {@link Session#workDir()}
     * @param tempDir directory for temporary files (null: none): seen at {@link Session#tempDir()}
     * @param otherDirs other local directories that the jobs must see: local directory -> preferred path seen by the
     *                  jobs (only used if {@link #mapsPaths()})
     * @param log progress and messages
     * @return the session, null if it could not be started (the reason is sent to {@link Log#message(String)})
     */
    Session start(Environment env, Path workDir, Path tempDir, Map<String, String> otherDirs, Log log) throws IOException;

    /**
     * Software installed in an environment, described by a dockerfile embedded as a resource (/dockerfiles/&lt;name&gt;)
     */
    class Environment {
        /** class whose resources contain the dockerfile */
        public final Class<?> resourceClass;
        /** selected image: tag (e.g. pixmclass:tf-2.14.0) and dockerfile */
        public final DockerGateway.DockerImage image;
        /** re-install / re-build (e.g. to update the scripts) */
        public final boolean update;
        public Environment(Class<?> resourceClass, DockerGateway.DockerImage image, boolean update) {
            this.resourceClass = resourceClass;
            this.image = image;
            this.update = update;
        }
        public String getDockerfileResource() {
            return image == null || image.getFileName() == null ? null : "/dockerfiles/" + image.getFileName();
        }
    }

    /**
     * Messages and progress of the preparation and of the jobs
     */
    interface Log {
        /** status message (displayed to the user) */
        void message(String message);
        /** output of the preparation (build / installation), line by line */
        default void output(String line) {message(line);}
        /** error output of the preparation */
        default void error(String line) {message(line);}
        /** progress of the preparation (e.g. build step), -1 if unknown */
        default void progress(int step, int totalSteps) {}
        static Log of(Consumer<String> message) {
            return message::accept;
        }
    }

    /**
     * A started container: jobs run in it until {@link #stop()}
     */
    interface Session {
        /**
         * @param localPath a local path (in the working directory, the temporary directory or one of the other directories given at start)
         * @return path seen by the jobs
         */
        String path(String localPath);
        /** @return working directory as seen by the jobs */
        String workDir();
        /** @return temporary directory as seen by the jobs (null if none) */
        String tempDir();

        /**
         * Starts a command, detached (it keeps running if BACMMAN is closed, see {@link Run}). "python" as first element
         * runs the python of the environment, and a script name (e.g. train.py) as second element refers to the scripts
         * installed in the environment.
         * @param name name of the run: its log and exit files are {@link Run#RUN_DIR}/name.log / .exit in the working directory
         */
        Run start(String name, String... cmd) throws IOException;

        /**
         * Runs a command and waits for its end (output sent to {@code stdOut}, error output included).
         * @param stopAfter the session is stopped at the end of the command
         * @throws InterruptedException if interrupted: the command is stopped
         */
        default void exec(Consumer<String> stdOut, Consumer<String> stdErr, boolean stopAfter, String... cmd) throws InterruptedException {
            try {
                Run run;
                try {
                    run = start(runName(cmd), cmd);
                } catch (IOException e) {
                    stdErr.accept("Could not start " + String.join(" ", cmd) + ": " + e.getMessage());
                    return;
                }
                try {
                    Integer code = new RunFollower(run, stdOut).follow();
                    if (code != null && code != 0) stdErr.accept("Process exited with code " + code);
                } catch (InterruptedException e) {
                    run.stop();
                    throw e;
                }
            } finally {
                if (stopAfter) stop();
            }
        }

        /** stops the running command (if any) and releases the session */
        void stop();

        boolean isRunning();

        /** @return identifier of the session (e.g. docker container id), for logs */
        String getId();
    }

    /**
     * @return name of a run from its command: the first option (e.g. --train_only -> train_only), or the command name
     */
    static String runName(String... cmd) {
        for (String c : cmd) if (c.startsWith("--")) return c.substring(2).replaceAll("[^A-Za-z0-9_-]", "_");
        String n = cmd.length > 1 && cmd[0].startsWith("python") ? cmd[1] : cmd[0];
        n = n.substring(n.lastIndexOf('/') + 1).replaceAll("[^A-Za-z0-9_-]", "_");
        return n.isEmpty() ? "run" : n;
    }

    /**
     * Attaches to a run started by a container of this type (e.g. after BACMMAN was restarted)
     * @param run description of the run ({@link Run#toJSON()})
     * @param remote access to the files of the remote host if the run is remote (null: local run)
     * @return the run, null if it cannot be found
     */
    default Run attach(org.json.simple.JSONObject run, AbstractRun.RemoteFiles remote) throws IOException {
        return null;
    }

    /**
     * Translates a local path with a map local directory -> path seen by the jobs (longest matching directory)
     */
    static String mapPath(Map<String, String> localToJob, String localPath) {
        if (localPath == null) return null;
        String best = null;
        for (String dir : localToJob.keySet()) {
            if ((localPath.equals(dir) || localPath.startsWith(dir.endsWith("/") ? dir : dir + "/") || localPath.startsWith(dir + java.io.File.separator)) && (best == null || dir.length() > best.length())) best = dir;
        }
        if (best == null) return localPath;
        String rel = localPath.substring(best.length()).replace('\\', '/');
        String target = localToJob.get(best);
        if (rel.isEmpty()) return target;
        if (rel.startsWith("/")) rel = rel.substring(1);
        return target.endsWith("/") ? target + rel : target + "/" + rel;
    }
}
