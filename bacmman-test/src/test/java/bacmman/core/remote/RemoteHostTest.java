package bacmman.core.remote;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * Unit tests of command construction. Integration tests run only with -Dremote.host=&lt;ssh destination&gt; (key authentication), e.g. -Dremote.host=jollionA6
 */
public class RemoteHostTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void quoting() {
        assertEquals("abc/def.txt", RemoteHost.quote("abc/def.txt"));
        assertEquals("'a b'", RemoteHost.quote("a b"));
        assertEquals("'it'\"'\"'s'", RemoteHost.quote("it's"));
        assertEquals("~/'my dir'", RemoteHost.quote("~/my dir"));
        assertEquals("''", RemoteHost.quote(""));
        assertEquals("echo 'a;b' '$HOME'", RemoteHost.commandLine("echo", "a;b", "$HOME"));
        assertEquals("work", RemoteHost.rsyncPath("~/work"));
        assertEquals("/abs/x", RemoteHost.rsyncPath("/abs/x"));
    }

    @Test
    public void commands() {
        RemoteHost h = new RemoteHost("a6", "user@host").setPort(2222).setIdentityFile("/k/id").setWorkDir("~/w");
        List<String> ssh = h.ssh("-N");
        assertTrue(ssh.containsAll(Arrays.asList("-o", "BatchMode=yes", "-p", "2222", "-i", "/k/id", "-N")));
        assertEquals("user@host", ssh.get(ssh.size() - 1));
        List<String> rsync = h.rsync(new RemoteHost.Sync().delete(true).exclude("crops.json").include("manifest.json"));
        assertTrue(rsync.containsAll(Arrays.asList("--protect-args", "--delete", "--exclude=crops.json", "--include=manifest.json", "--no-owner", "--no-group")));
        assertTrue(rsync.indexOf("--include=manifest.json") < rsync.indexOf("--exclude=crops.json"));
        assertTrue(h.rsyncShell().contains("-p 2222"));
        assertEquals("~/w/ds/Optimization", h.getRemotePath("ds", "Optimization"));
        RemoteHost h2 = RemoteHost.fromJSONEntry(h.setJava("java21", "-Xmx8g", "~/b/*").toJSONEntry());
        assertEquals(h.toJSONEntry(), h2.toJSONEntry());
    }

    @Test
    public void integration() throws Exception {
        String dest = System.getProperty("remote.host");
        Assume.assumeTrue("set -Dremote.host to run", dest != null && !dest.isEmpty());
        RemoteHost h = new RemoteHost("test", dest).setWorkDir("bacmman-remote-test-" + ProcessHandle.current().pid());
        try {
            Map<String, String> check = h.check();
            assertNull("ssh: " + check, check.get("ssh"));
            assertNull("rsync: " + check, check.get("rsync"));
            assertNull("work directory: " + check, check.get("work directory"));
            // exec with quoting
            RemoteHost.Result r = h.exec("echo", "a b", "c'd");
            assertTrue(r.toString(), r.ok());
            assertEquals("a b c'd", r.stdout.trim());
            // push / pull, ordering by separate calls, exclusion, deletion
            Path local = folder.newFolder("local").toPath();
            Files.write(local.resolve("sample.h5"), new byte[1000]);
            Files.write(local.resolve("crops.json"), "{}".getBytes(StandardCharsets.UTF_8));
            Files.createDirectories(local.resolve("sub dir"));
            Files.write(local.resolve("sub dir").resolve("x.txt"), "x".getBytes(StandardCharsets.UTF_8));
            String remote = h.getRemotePath("data");
            h.push(local, remote, new RemoteHost.Sync().exclude("crops.json", "manifest.json"));
            Files.write(local.resolve("manifest.json"), "{\"version\":1}".getBytes(StandardCharsets.UTF_8));
            h.pushFile(local.resolve("manifest.json"), remote); // index last
            assertEquals("crops.json excluded", "no", h.execShell(30, null, null, "test -e " + RemoteHost.quote(remote + "/crops.json") + " && echo yes || echo no").stdout.trim());
            h.exec("sh", "-c", "echo status > " + remote + "/status.json");
            Path back = folder.newFolder("back").toPath();
            h.pull(remote, back, new RemoteHost.Sync());
            assertEquals("status", new String(Files.readAllBytes(back.resolve("status.json")), StandardCharsets.UTF_8).trim());
            assertTrue(Files.exists(back.resolve("sub dir").resolve("x.txt")));
            assertTrue(Files.exists(back.resolve("manifest.json")));
            Files.delete(local.resolve("sample.h5"));
            h.push(local, remote, new RemoteHost.Sync().delete(true).exclude("crops.json"));
            assertEquals("deleted remotely", "no", h.execShell(30, null, null, "test -e " + RemoteHost.quote(remote + "/sample.h5") + " && echo yes || echo no").stdout.trim());
            // detached job
            long pid = h.startDetached(h.getRemotePath("job"), "job.log", "sh", "-c", "echo started; sleep 60");
            assertTrue(h.isAlive(pid));
            assertTrue(h.kill(pid, false));
            Thread.sleep(500);
            assertFalse(h.isAlive(pid));
            assertTrue(h.exec("cat", h.getRemotePath("job", "job.log")).stdout.contains("started"));
            // port tunnel (ssh daemon of the host)
            try (RemoteHost.Tunnel t = h.forwardPort(0, "localhost", 22)) {
                assertTrue(t.isOpen());
            }
            // docker socket tunnel, if the host has docker
            if (check.get("docker socket") == null) {
                Path sock = folder.getRoot().toPath().resolve("docker.sock");
                try (RemoteHost.Tunnel t = h.forwardSocket(RemoteHost.DOCKER_SOCKET, sock)) {
                    assertTrue(Files.exists(sock));
                }
                assertFalse("local socket removed", Files.exists(sock));
            }
        } finally {
            h.exec("rm", "-rf", h.getWorkDir());
        }
    }
}
