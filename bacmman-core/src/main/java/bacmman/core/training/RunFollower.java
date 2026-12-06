package bacmman.core.training;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;

/**
 * Follows a {@link Run}: new lines of its log file are sent to a consumer until the run ends. For a remote run, the log
 * file is copied from the host about every 5 training steps (between 2 s and 30 s) and the result files (loss file) once
 * per epoch (between 10 s and 5 min), from the durations measured by the caller.
 */
public class RunFollower {
    private static final Logger logger = LoggerFactory.getLogger(RunFollower.class);
    static final long READ_MS = 200, LOCAL_ALIVE_MS = 2000;
    final Run run;
    final Consumer<String> lines;
    DoubleSupplier stepDurationMs = () -> Double.NaN, epochDurationMs = () -> Double.NaN;
    volatile boolean detached;
    long position;
    final StringBuilder partial = new StringBuilder();

    public RunFollower(Run run, Consumer<String> lines) {
        this.run = run;
        this.lines = lines;
    }

    /**
     * @param stepDurationMs measured duration of a training step (ms, NaN if unknown)
     * @param epochDurationMs measured duration of an epoch (ms, NaN if unknown)
     */
    public RunFollower setDurations(DoubleSupplier stepDurationMs, DoubleSupplier epochDurationMs) {
        this.stepDurationMs = stepDurationMs;
        this.epochDurationMs = epochDurationMs;
        return this;
    }

    /** {@link #follow()} returns null: the run continues without being followed */
    public void detach() {
        detached = true;
    }

    public boolean isDetached() {
        return detached;
    }

    static long clamp(double value, long min, long max, long def) {
        if (Double.isNaN(value) || value <= 0) return def;
        return Math.max(min, Math.min(max, (long) value));
    }

    long logInterval() {
        return clamp(5 * stepDurationMs.getAsDouble(), 2000, 30000, 5000);
    }

    long resultInterval() {
        return clamp(epochDurationMs.getAsDouble(), 10000, 300000, 60000);
    }

    /**
     * Sends the lines of the log until the run ends (whole log from the start, e.g. after attaching to a run)
     * @return exit code of the run (-1 if it stopped without exit code), or null if detached
     * @throws InterruptedException if the calling thread is interrupted (the run is not stopped)
     */
    public Integer follow() throws InterruptedException {
        long now = System.currentTimeMillis();
        long nextSync = now, nextResults = now, nextAlive = now + LOCAL_ALIVE_MS; // remote: everything copied at start (e.g. when attaching to a run), then at the pace of steps / epochs
        while (true) {
            if (detached) return null;
            now = System.currentTimeMillis();
            boolean checkAlive = false;
            if (run.isRemote() && now >= nextSync) {
                boolean results = now >= nextResults;
                sync(results);
                nextSync = now + logInterval();
                if (results) nextResults = now + resultInterval();
                checkAlive = true;
            } else if (!run.isRemote() && now >= nextAlive) {
                nextAlive = now + LOCAL_ALIVE_MS;
                checkAlive = true;
            }
            read();
            Integer code = run.exitCode();
            if (code == null && checkAlive && !run.isAlive()) {
                Thread.sleep(500); // exit file written just after the end of the command
                if (run.isRemote()) sync(true);
                code = run.exitCode();
                if (code == null) code = -1;
            }
            if (code != null) {
                if (run.isRemote()) sync(true);
                read();
                flush();
                return code;
            }
            Thread.sleep(READ_MS);
        }
    }

    void sync(boolean results) {
        try {
            run.sync(results);
        } catch (IOException e) {
            logger.debug("could not copy run files", e);
        }
    }

    /** reads the lines added to the log since the last call */
    void read() {
        Path log = run.localLog();
        if (log == null || !Files.exists(log)) return;
        try (RandomAccessFile f = new RandomAccessFile(log.toFile(), "r")) {
            long length = f.length();
            if (length < position) { // log replaced (new run)
                position = 0;
                partial.setLength(0);
            }
            if (length == position) return;
            f.seek(position);
            byte[] buffer = new byte[(int) Math.min(length - position, 16 * 1024 * 1024)];
            f.readFully(buffer);
            position += buffer.length;
            partial.append(new String(buffer, StandardCharsets.UTF_8));
            int start = 0;
            for (int i = 0; i < partial.length(); ++i) {
                char c = partial.charAt(i);
                if (c == '\n' || c == '\r') {
                    send(partial.substring(start, i));
                    start = i + 1;
                }
            }
            partial.delete(0, start);
        } catch (IOException e) {
            logger.debug("could not read log {}", log, e);
        }
    }

    void flush() {
        if (partial.length() > 0) send(partial.toString());
        partial.setLength(0);
    }

    void send(String line) {
        line = line.replace("\u0000", "");
        if (line.trim().isEmpty() || line.trim().startsWith(Run.PID_PREFIX)) return;
        try {
            lines.accept(line);
        } catch (Exception e) {
            logger.debug("error processing line {}", line, e);
        }
    }
}
