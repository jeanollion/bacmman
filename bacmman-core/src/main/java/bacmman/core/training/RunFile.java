package bacmman.core.training;

import bacmman.utils.JSONUtils;
import org.json.simple.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * File of the working directory that describes the run in progress (container type, host, kind of run, run), so that
 * BACMMAN can attach to it later. Written when a run starts, removed when it ends (unless BACMMAN detached from it).
 */
public class RunFile {
    public static final String NAME = "current_run.json";
    public final String container, host, kind;
    public final JSONObject run;
    public final long startTime;

    /**
     * @param container name of the container type
     * @param host remote host, null: this computer
     * @param kind kind of run (e.g. train, hitl, export)
     */
    public RunFile(String container, String host, String kind, JSONObject run, long startTime) {
        this.container = container;
        this.host = host;
        this.kind = kind;
        this.run = run;
        this.startTime = startTime;
    }

    public static Path path(Path workDir) {
        return workDir.resolve(Run.RUN_DIR).resolve(NAME);
    }

    public void write(Path workDir) throws IOException {
        JSONObject json = new JSONObject();
        json.put("container", container);
        if (host != null) json.put("host", host);
        json.put("kind", kind);
        json.put("run", run);
        json.put("start", startTime);
        Files.createDirectories(path(workDir).getParent());
        Files.write(path(workDir), json.toJSONString().getBytes(StandardCharsets.UTF_8));
    }

    /** @return the run file of the working directory, null if there is none */
    public static RunFile read(Path workDir) {
        Path p = path(workDir);
        if (!Files.exists(p)) return null;
        try {
            JSONObject json = JSONUtils.parse(new String(Files.readAllBytes(p), StandardCharsets.UTF_8));
            Object start = json.get("start");
            return new RunFile((String) json.get("container"), (String) json.get("host"), (String) json.get("kind"), (JSONObject) json.get("run"), start instanceof Number ? ((Number) start).longValue() : 0);
        } catch (Exception e) {
            return null;
        }
    }

    public static void delete(Path workDir) {
        try {
            Files.deleteIfExists(path(workDir));
        } catch (IOException e) { }
    }
}
