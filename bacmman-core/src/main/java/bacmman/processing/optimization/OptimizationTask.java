package bacmman.processing.optimization;

import bacmman.core.AbstractTask;
import bacmman.core.remote.RemoteHost;
import bacmman.core.remote.RemoteHosts;
import bacmman.data_structure.dao.MasterDAO;
import org.json.simple.JSONObject;

/**
 * Parameter optimization as a task of the task list of bacmman, so that several optimizations (object classes, stages, curated data, hosts) are run one after the other.
 * The task holds a snapshot of the run request ({@link OptimizationRun}: object class, curated data, stages, optimization settings) taken when it was created, and the execution host (null: local). The processing chain optimized is the one of the dataset when the task runs.
 */
public class OptimizationTask extends AbstractTask<OptimizationTask> {
    OptimizationRun request = new OptimizationRun();
    String host;
    boolean cache = true;

    public OptimizationTask() {
        super();
    }

    public OptimizationTask(MasterDAO db) {
        super(db);
    }

    /**
     * @param request object class, curated data, stages and settings of the run (copied)
     * @param host name of a configured remote host ({@link RemoteHosts}), null: local
     */
    public OptimizationTask setRequest(OptimizationRun request, String host, boolean cachePreFilteredImages) {
        this.request = OptimizationRun.fromJSONEntry(request.toJSONEntry());
        this.request.name = null;
        this.host = host;
        this.cache = cachePreFilteredImages;
        return this;
    }

    @Override
    public boolean isValid() {
        boolean valid = request.objectClass != null && !request.curatedSets.isEmpty();
        if (!valid) publishError("Optimization task", new IllegalArgumentException("Object class and curated data are required"));
        if (host != null && RemoteHosts.get(host) == null) {
            publishError("Optimization task", new IllegalArgumentException("Unknown remote host: " + host));
            valid = false;
        }
        return valid;
    }

    @Override
    public int countSubtasks() {
        return 1;
    }

    @Override
    public void runTask() {
        MasterDAO<?, ?> db = getDB();
        if (db == null) {
            publishError("Optimization task", new IllegalArgumentException("Dataset not found: " + getDir()));
            return;
        }
        OptimizationRun run = OptimizationRun.fromJSONEntry(request.toJSONEntry());
        run.name = null;
        run.status = OptimizationRun.STATUS.CREATED;
        try {
            OptimizationJob job = new OptimizationJob(db, run).setCachePreFilteredImages(cache).setLogger(this::publish);
            setProgressMessage("Optimization of " + run.objectClass + (host == null ? "" : " on " + host));
            OptimizationRun res;
            if (host == null) {
                job.run();
                res = job.getRun();
            } else {
                RemoteHost h = RemoteHosts.get(host);
                res = new SshOptimizationExecutor(h).submit(job).get(); // waits for the remote job
            }
            publish("Optimization " + res.name + " of " + res.objectClass + ": " + res.status + (res.message == null ? "" : " " + res.message));
            if (res.status == OptimizationRun.STATUS.FAILED) publishError("Optimization of " + res.objectClass, new RuntimeException(res.message));
        } catch (Exception e) {
            publishError("Optimization of " + run.objectClass, e);
        } finally {
            incrementProgress();
        }
    }

    @Override
    public JSONObject toJSONEntry() {
        JSONObject res = initJSONEntry();
        res.put("request", request.toJSONEntry());
        if (host != null) res.put("host", host);
        if (!cache) res.put("cache", false);
        return res;
    }

    @Override
    public void initFromJSONEntry(JSONObject data) {
        if (data == null) return;
        initDirFromJSONEntry(data);
        if (data.containsKey("request")) request = OptimizationRun.fromJSONEntry((JSONObject) data.get("request"));
        host = (String) data.get("host");
        cache = !Boolean.FALSE.equals(data.get("cache"));
    }

    @Override
    public String toString() {
        String stages = request.stages.isEmpty() ? "all stages" : request.stages.toString().toLowerCase();
        return "Parameter optimization: " + request.objectClass + " (" + stages + ", " + request.curatedSets.size() + " curated set(s))" + (host == null ? "" : " on " + host) + "; db:" + getDBName();
    }
}
