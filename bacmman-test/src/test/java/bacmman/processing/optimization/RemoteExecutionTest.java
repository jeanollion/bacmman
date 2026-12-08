package bacmman.processing.optimization;

import bacmman.core.remote.RemoteHost;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class RemoteExecutionTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void controlFile() throws Exception {
        Path dir = folder.newFolder("run").toPath();
        JobControl.sendCommand(dir, JobControl.COMMAND.pause); // before the job starts: ignored
        JobControl c = new JobControl(dir).ignoreExistingCommands();
        assertNull(c.poll());
        Thread.sleep(20);
        JobControl.sendCommand(dir, JobControl.COMMAND.cancel);
        assertEquals(JobControl.COMMAND.cancel, c.poll());
        assertNull("a command is applied once", c.poll());
        c.writeStatus("running", Collections.singletonMap("evaluation", 3));
        assertEquals("running", JobControl.readStatus(dir).get("state"));
        assertEquals(1L, JobControl.readStatus(dir).get("protocol"));
    }

    @Test
    public void historyAndRunFile() {
        ProcessingOptimizer.Progress p = SshOptimizationExecutor.parseHistory("12;segmentation stage;5;0.25;0.2;{\"Seed Threshold\":1.5,\"Quality\":\"G\"};{\"sensitivity\":0.9,\"x\":NaN}");
        assertNotNull(p);
        assertEquals(12, p.evaluation);
        assertEquals(5, p.stageEvaluation);
        assertEquals(0.25, p.score.value, 1e-12);
        assertEquals(0.2, p.bestScore, 1e-12);
        assertEquals("G", p.values.get("Quality"));
        assertNull("values keyed by name (earlier version): no paths", p.pathValues);
        ProcessingOptimizer.Progress pp = SshOptimizationExecutor.parseHistory("3;segmentation stage;3;0.25;0.2;{\"Segmenter › Seed Threshold › Value\":1.5,\"Segmenter › Radial Symmetry Threshold › Value\":2.5};{}");
        assertEquals("same name, distinct paths", 2, pp.pathValues.size());
        assertEquals(2.5, ((Number) pp.pathValues.get(java.util.Arrays.asList("Segmenter", "Radial Symmetry Threshold", "Value"))).doubleValue(), 0);
        assertNull("incomplete line", SshOptimizationExecutor.parseHistory("12;segmentation stage;5;0.2"));
        OptimizationRun r = new OptimizationRun();
        r.name = "r";
        r.remoteHost = "a6";
        r.remoteRunDir = "w/datasets/d/Optimization/oc/r";
        r.remotePid = 1234;
        OptimizationRun r2 = OptimizationRun.fromJSONEntry(r.toJSONEntry());
        assertEquals("a6", r2.remoteHost);
        assertEquals(r.remoteRunDir, r2.remoteRunDir);
        assertEquals(1234, r2.remotePid);
    }

    @Test
    public void optimizationTaskJSON() throws Exception {
        java.nio.file.Path dir = folder.newFolder("ds").toPath();
        OptimizationRun req = new OptimizationRun();
        req.objectClass = "Spots";
        req.curatedSets.add(CuratedSetReference.ofSelection("curated", CuratedSetReference.ROLE.SPLIT));
        req.stages.add(OptimizationHint.STAGE.TRACKING);
        OptimizationTask t = new OptimizationTask().setDir(dir.toString()).setRequest(req, "a6", false);
        java.util.List<bacmman.core.Task> tasks = bacmman.core.Task.createTasksFromJSONEntry(t.toJSONEntry());
        assertEquals(1, tasks.size());
        assertTrue(tasks.get(0) instanceof OptimizationTask);
        OptimizationTask t2 = (OptimizationTask) tasks.get(0);
        assertEquals(t.toJSONEntry().toJSONString(), t2.toJSONEntry().toJSONString());
        assertEquals("a6", t2.host);
        assertEquals(java.util.Collections.singletonList(OptimizationHint.STAGE.TRACKING), t2.request.stages);
    }

    /**
     * Monitoring of a remote run (pull, merge of the run file, progress events, cancel command) with a fake remote job. Runs only with -Dremote.host=&lt;ssh destination&gt;
     */
    @Test
    public void remoteMonitoring() throws Exception {
        String dest = System.getProperty("remote.host");
        Assume.assumeTrue("set -Dremote.host to run", dest != null && !dest.isEmpty());
        RemoteHost host = new RemoteHost("test", dest).setWorkDir("bacmman-remote-test-" + ProcessHandle.current().pid());
        try {
            OptimizationLibrary lib = new OptimizationLibrary(folder.newFolder("dataset").toPath());
            OptimizationRun run = new OptimizationRun();
            run.name = "run1";
            run.objectClass = "Spots";
            run.remoteHost = host.getName();
            run.remoteRunDir = host.getRemotePath("datasets", "d", "Optimization", "Spots", "run1");
            run.status = OptimizationRun.STATUS.RUNNING;
            lib.writeRun(run);
            // fake job: writes history lines, waits for a cancel command, then writes a final run file
            OptimizationRun remote = OptimizationRun.fromJSONEntry(run.toJSONEntry());
            remote.remoteHost = null;
            remote.status = OptimizationRun.STATUS.CANCELLED;
            remote.optimizedValues.put(Arrays.asList("Tracker", "Seed Threshold"), 1.25);
            remote.evaluations = 2;
            Path tmp = folder.newFolder("push").toPath();
            remote.write(tmp.resolve("final.json"));
            String script = "printf 'evaluation;stage;stageEvaluation;score;bestScore;values;metrics\\n1;segmentation stage;1;0.5;0.5;{\"Seed Threshold\":1.0};{}\\n2;segmentation stage;2;0.4;0.4;{\"Seed Threshold\":1.25};{}\\n' > history.csv; "
                    + "while ! grep -q cancel control.json 2>/dev/null; do sleep 0.5; done; cp final.json run.json; echo done";
            host.push(tmp, run.remoteRunDir, new RemoteHost.Sync());
            run.remotePid = host.startDetached(run.remoteRunDir, "runner.log", "sh", "-c", script);
            List<ProcessingOptimizer.Progress> events = Collections.synchronizedList(new ArrayList<>());
            List<String> log = Collections.synchronizedList(new ArrayList<>());
            SshOptimizationExecutor.RemoteRun rr = new SshOptimizationExecutor.RemoteRun(host, run, lib, events::add, log::add, 1);
            Thread t = new Thread(() -> {
                try {
                    rr.monitor();
                } catch (Exception e) {
                    rr.fail(e);
                }
            });
            t.start();
            long end = System.currentTimeMillis() + 30000;
            while (events.size() < 2 && System.currentTimeMillis() < end) Thread.sleep(200);
            assertEquals("progress events from the remote history: " + log, 2, events.size());
            assertEquals(0.4, events.get(1).bestScore, 1e-12);
            assertTrue(rr.cancel(true));
            OptimizationRun res = rr.get(60, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(OptimizationRun.STATUS.CANCELLED, res.status);
            assertEquals(1.25, (Double) res.optimizedValues.get(Arrays.asList("Tracker", "Seed Threshold")), 1e-12);
            OptimizationRun local = lib.readRun("Spots", "run1");
            assertEquals("local run file keeps the remote fields", host.getName(), local.remoteHost);
            assertEquals(OptimizationRun.STATUS.CANCELLED, local.status);
            assertTrue(new String(Files.readAllBytes(lib.getRunDirectory("Spots", "run1").resolve("runner.log")), StandardCharsets.UTF_8).contains("done"));
        } finally {
            host.exec("rm", "-rf", host.getWorkDir());
        }
    }
}
