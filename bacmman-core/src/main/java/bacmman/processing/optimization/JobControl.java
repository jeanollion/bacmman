package bacmman.processing.optimization;

import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.Map;

/**
 * Control and status files of a background job, shared conventions with the DNN human-in-the-loop exchange directory:
 * <ul>
 *     <li>{@code control.json} (GUI → job): {@code {"protocol": 1, "command": "cancel"|"pause"|"resume", "time": ms, "seq": n}}. Single slot: a command is new when its sequence number is greater than the last one seen; commands issued before the job started are ignored</li>
 *     <li>{@code status.json} (job → GUI): {@code {"protocol": 1, "state": ..., "time": ms, "progress": {...}}}: job-specific fields are nested under {@code progress}</li>
 * </ul>
 * Files are written atomically (temporary file + move), so that they can be synchronized with a remote host at any time.
 */
public class JobControl {
    public static final String CONTROL_FILE = "control.json", STATUS_FILE = "status.json";
    public static final int PROTOCOL = 1;
    public enum COMMAND {cancel, pause, resume}

    final Path dir;
    long lastSeq = Long.MIN_VALUE;
    FileTime lastModified;

    /**
     * @param dir directory of the control and status files (e.g. the run directory)
     */
    public JobControl(Path dir) {
        this.dir = dir;
    }

    /**
     * Ignores commands written before this call (e.g. a command left by a previous run)
     */
    public JobControl ignoreExistingCommands() {
        JSONObject c = read(dir.resolve(CONTROL_FILE));
        lastSeq = c != null && c.get("seq") instanceof Number ? ((Number) c.get("seq")).longValue() : Long.MIN_VALUE;
        return this;
    }

    /**
     * @return the new command written since the last call, or null
     */
    public COMMAND poll() {
        Path f = dir.resolve(CONTROL_FILE);
        try {
            if (!Files.exists(f)) return null;
            FileTime t = Files.getLastModifiedTime(f);
            if (t.equals(lastModified)) return null;
            lastModified = t;
        } catch (IOException e) {
            return null;
        }
        JSONObject c = read(f);
        if (c == null || !(c.get("seq") instanceof Number)) return null;
        long seq = ((Number) c.get("seq")).longValue();
        if (seq <= lastSeq) return null;
        lastSeq = seq;
        try {
            return COMMAND.valueOf((String) c.get("command"));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Writes a command (GUI side)
     * @return the file written
     */
    public static Path sendCommand(Path dir, COMMAND command) throws IOException {
        Path f = dir.resolve(CONTROL_FILE);
        JSONObject prev = read(f);
        long seq = prev != null && prev.get("seq") instanceof Number ? ((Number) prev.get("seq")).longValue() + 1 : 1;
        JSONObject c = new JSONObject();
        c.put("protocol", PROTOCOL);
        c.put("command", command.name());
        c.put("time", System.currentTimeMillis());
        c.put("seq", Math.max(seq, System.currentTimeMillis())); // monotonic across GUI restarts, compared only to itself (no clock skew issue between hosts)
        write(f, c);
        return f;
    }

    /**
     * Writes the status of the job (job side)
     */
    public void writeStatus(String state, Map<String, Object> progress) throws IOException {
        JSONObject s = new JSONObject();
        s.put("protocol", PROTOCOL);
        s.put("state", state);
        s.put("time", System.currentTimeMillis());
        if (progress != null) s.put("progress", new JSONObject(progress));
        write(dir.resolve(STATUS_FILE), s);
    }

    public static JSONObject readStatus(Path dir) {
        return read(dir.resolve(STATUS_FILE));
    }

    static JSONObject read(Path f) {
        if (!Files.exists(f)) return null;
        try {
            return (JSONObject) new JSONParser().parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    static void write(Path f, JSONObject json) throws IOException {
        Files.createDirectories(f.getParent());
        Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
        Files.write(tmp, json.toJSONString().getBytes(StandardCharsets.UTF_8));
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
