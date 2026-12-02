package bacmman.dl;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Prediction server started as a local process (e.g. through wsl.exe, or python of a virtual environment): requests and
 * results are exchanged through the process' stdin / stdout, stderr carries log messages.
 */
public class ProcessPredictionServer extends PredictionServer {
    private static final Logger logger = LoggerFactory.getLogger(ProcessPredictionServer.class);
    protected final Process process;
    protected final Path script;
    protected final Thread shutdownHook;

    /**
     * @param command command that starts python followed by the script path (as seen by python) and its arguments
     * @param script extracted script, deleted when the server is closed (can be null)
     * @param environment environment variables added to the process' environment (can be null)
     */
    public ProcessPredictionServer(String serverName, List<String> command, Path script, Map<String, String> environment) throws IOException {
        super(serverName);
        this.script = script;
        logger.debug("starting {}: {}", serverName, command);
        ProcessBuilder pb = new ProcessBuilder(command);
        if (environment != null) pb.environment().putAll(environment);
        try {
            process = pb.start();
        } catch (IOException e) {
            deleteScript();
            throw e;
        }
        out = new BufferedOutputStream(process.getOutputStream(), 1 << 16);
        // if BACMMAN exits without closing the engine, stop the server so that it releases the GPU
        shutdownHook = new Thread(this::killForcibly, "PredictionServer-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdownHook);
        startReading(process.getInputStream());
        Thread errReader = new Thread(() -> readLogLines(process.getErrorStream()), "PredictionServer-stderr");
        errReader.setDaemon(true);
        errReader.start();
    }

    @Override
    public boolean isAlive() {
        return process.isAlive();
    }

    @Override
    protected void stop() {
        try {
            if (!process.waitFor(10, TimeUnit.SECONDS)) killForcibly();
        } catch (InterruptedException e) {
            killForcibly();
            Thread.currentThread().interrupt();
        }
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        } catch (IllegalStateException e) {
            // JVM already shutting down
        }
        deleteScript();
    }

    /**
     * Kills the server immediately (e.g. when BACMMAN exits)
     */
    protected void killForcibly() {
        process.destroyForcibly();
    }

    protected void deleteScript() {
        try {
            if (script != null) Files.deleteIfExists(script);
        } catch (IOException e) {
        }
    }
}
