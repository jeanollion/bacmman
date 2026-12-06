package bacmman.core.training;

import org.json.simple.JSONArray;
import org.json.simple.JSONObject;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * Run whose log and exit files are in the folder {@link Run#RUN_DIR} of the working directory: the local one, or that of
 * a remote host, copied by {@link #sync(boolean)}
 */
public abstract class AbstractRun implements Run {
    protected final Path localWorkDir;
    protected final String name;
    protected RemoteFiles remote;
    protected final List<String> resultFiles = new ArrayList<>();

    /**
     * Files of the working directory of a remote host
     */
    public interface RemoteFiles {
        /** copies a file of the remote working directory to the same relative path in the local working directory (incremental), nothing if it does not exist */
        void pull(String relativePath) throws IOException;
        String getHostName();
        String getRemoteWorkingDirectory();
    }

    protected AbstractRun(Path localWorkDir, String name) {
        this.localWorkDir = localWorkDir;
        this.name = name;
    }

    public String getName() {
        return name;
    }

    public AbstractRun setRemote(RemoteFiles remote) {
        this.remote = remote;
        return this;
    }

    /**
     * @param relativePaths files of the working directory copied from the host once per epoch during a remote run (e.g. the loss file), and at the end
     */
    public AbstractRun setResultFiles(List<String> relativePaths) {
        resultFiles.clear();
        if (relativePaths != null) resultFiles.addAll(relativePaths);
        return this;
    }

    @Override
    public Path localLog() {
        return Run.logFile(localWorkDir, name);
    }

    @Override
    public Path localExit() {
        return Run.exitFile(localWorkDir, name);
    }

    protected String relative(Path local) {
        return localWorkDir.relativize(local).toString().replace('\\', '/');
    }

    @Override
    public boolean isRemote() {
        return remote != null;
    }

    @Override
    public void sync(boolean results) throws IOException {
        if (remote == null) return;
        remote.pull(relative(localLog()));
        remote.pull(relative(localExit()));
        if (results) for (String f : resultFiles) remote.pull(f);
    }

    @Override
    public JSONObject toJSON() {
        JSONObject res = new JSONObject();
        res.put("name", name);
        res.put("workDir", localWorkDir.toString());
        JSONArray rf = new JSONArray();
        rf.addAll(resultFiles);
        res.put("resultFiles", rf);
        if (remote != null) res.put("host", remote.getHostName());
        return res;
    }

    public void initFromJSON(JSONObject json) {
        Object rf = json.get("resultFiles");
        if (rf instanceof List) for (Object o : (List) rf) resultFiles.add(o.toString());
    }

    public static Path workDir(JSONObject json) {
        return Paths.get(json.get("workDir").toString());
    }
}
