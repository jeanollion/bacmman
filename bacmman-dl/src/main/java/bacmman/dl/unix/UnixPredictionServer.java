package bacmman.dl.unix;

import bacmman.dl.PredictionServer;
import bacmman.dl.ProcessPredictionServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Python prediction server (see {@link PredictionServer}) running in a local python environment (see {@link UnixInstallation}).
 * Requests and results are exchanged through the process' stdin / stdout.
 * <p>
 * The server runs in its own session / process group (created by the python script at start), so that the whole process tree
 * (python and the processes it may start, e.g. ptxas) is terminated when the server is closed, when it does not answer,
 * or when BACMMAN exits, which releases the GPU memory.
 */
public class UnixPredictionServer extends ProcessPredictionServer {
    private static final Logger logger = LoggerFactory.getLogger(UnixPredictionServer.class);
    static final String PID_PREFIX = "BACMMAN_PID=";
    static final Set<UnixPredictionServer> RUNNING = Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
    volatile int processGroup; // not initialized explicitly: set by the stderr reader, possibly before this class' field initializers run

    /**
     * Stops all running servers (engines restart their server at next use)
     * @return number of servers stopped
     */
    public static int closeAll() {
        List<UnixPredictionServer> servers = new ArrayList<>(RUNNING);
        for (UnixPredictionServer s : servers) s.close();
        return servers.size();
    }

    public static int runningCount() {
        return RUNNING.size();
    }

    /**
     * @param gpuList comma-separated GPU ids (nvidia-smi order); empty: CPU
     */
    public UnixPredictionServer(Path pythonLauncher, String gpuList, boolean allowGrowth) throws IOException {
        this(pythonLauncher, gpuList, allowGrowth, PredictionServer.extractScript(Paths.get(System.getProperty("java.io.tmpdir"), "bacmman-unix-engine"), true));
    }

    private UnixPredictionServer(Path pythonLauncher, String gpuList, boolean allowGrowth, Path script) throws IOException {
        super("python prediction server", command(pythonLauncher, gpuList, allowGrowth, script), script, null);
        RUNNING.add(this);
    }

    static List<String> command(Path pythonLauncher, String gpuList, boolean allowGrowth, Path script) {
        List<String> command = new ArrayList<>();
        command.add(pythonLauncher.toString());
        command.add(script.toString());
        command.add("--gpus=" + (gpuList == null ? "" : gpuList.replace(" ", "")));
        command.add("--new-process-group"); // python creates its own process group and prints its id (see logLine)
        if (allowGrowth) command.add("--allow-growth");
        return command;
    }

    @Override
    protected void logLine(String line) {
        String l = line.trim();
        if (l.startsWith(PID_PREFIX)) {
            try {
                processGroup = Integer.parseInt(l.substring(PID_PREFIX.length()).trim());
                logger.debug("python prediction server process group: {}", processGroup);
            } catch (NumberFormatException e) {
                logger.debug("invalid pid: {}", l);
            }
            return;
        }
        super.logLine(line);
    }

    @Override
    public String diagnostic() {
        String lower = getLogTail(60).toLowerCase();
        if (lower.contains("run-python.sh") && lower.contains("no such file")) return "The python environment was not found: right-click on UnixEngine > Check / Install Python Environment.";
        return super.diagnostic();
    }

    @Override
    protected void killForcibly() {
        signalGroup("KILL");
        super.killForcibly();
    }

    @Override
    protected void stop() {
        RUNNING.remove(this);
        super.stop(); // waits for python to exit after the exit command, otherwise kills it
        // terminate remaining processes of the group (e.g. started by python)
        if (processGroup > 0 && groupAlive()) {
            logger.debug("terminating remaining processes of group {}", processGroup);
            signalGroup("TERM");
            long deadline = System.currentTimeMillis() + 3000;
            while (groupAlive() && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (groupAlive()) signalGroup("KILL");
        }
    }

    boolean groupAlive() {
        return signalGroup("0");
    }

    /**
     * Sends a signal to all processes of the server's process group
     * @return true if the signal was delivered
     */
    boolean signalGroup(String signal) {
        if (processGroup <= 0) return false;
        try {
            // shell builtin: same syntax on Linux and macOS (the kill binary of macOS differs from the one of Linux)
            Process p = new ProcessBuilder("/bin/sh", "-c", "kill -s \"$0\" -- \"-$1\"", signal, String.valueOf(processGroup)).redirectErrorStream(true).start();
            p.getInputStream().close();
            if (!p.waitFor(5, TimeUnit.SECONDS)) {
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
}
