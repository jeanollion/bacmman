package bacmman.utils;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class LockFileTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /**
     * Another process: locks the file given as first argument, prints "LOCKED", then waits (argument "wait"), or exits without releasing the lock (argument "exit"), or releases it, then exits (argument "release")
     */
    public static class Holder {
        public static void main(String[] args) throws Exception {
            LockFile l = LockFile.tryAcquire(Paths.get(args[0]));
            System.out.println(l == null ? "NOT_LOCKED" : "LOCKED");
            System.out.flush();
            switch (args[1]) {
                case "wait":
                    Thread.sleep(60000);
                    break;
                case "release":
                    if (l != null) l.release();
                    break;
                default:
            }
            System.exit(0);
        }
    }

    public static Process startHolder(Path lockFile, String mode) throws IOException {
        String java = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        return new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), Holder.class.getName(), lockFile.toString(), mode).redirectErrorStream(true).start();
    }

    public static String firstLine(Process p) throws IOException {
        BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
        String l;
        while ((l = r.readLine()) != null) if (l.equals("LOCKED") || l.equals("NOT_LOCKED")) return l;
        return null;
    }

    @Test
    public void sameProcess() throws IOException {
        Path f = tmp.getRoot().toPath().resolve("config.json.lock");
        LockFile l = LockFile.tryAcquire(f);
        assertNotNull(l);
        assertTrue(Files.exists(f));
        assertTrue(LockFile.isHeldByThisProcess(f));
        assertNull("already held by this process", LockFile.tryAcquire(f));
        assertTrue("a failed attempt does not release the lock", l.isHeld());
        l.release();
        assertFalse("the holder deletes the lock file", Files.exists(f));
        assertFalse(LockFile.isHeldByThisProcess(f));
        l.release(); // no effect
        LockFile l2 = LockFile.tryAcquire(f);
        assertNotNull(l2);
        l2.release();
        assertNull("folder does not exist", LockFile.tryAcquire(tmp.getRoot().toPath().resolve("missing/.lock")));
    }

    @Test
    public void otherProcess() throws Exception {
        Path f = tmp.getRoot().toPath().resolve(".lock");
        Process p = startHolder(f, "wait");
        try {
            assertEquals("LOCKED", firstLine(p));
            assertNull("held by another process", LockFile.tryAcquire(f));
            assertNotNull("lock file kept: it is not deleted by a process that does not hold the lock", LockFile.getHolder(f));
            assertTrue(LockFile.getHolder(f), LockFile.getHolder(f).contains("BACMMAN process"));
        } finally {
            p.destroyForcibly().waitFor(10, TimeUnit.SECONDS); // killed: the lock file is left
        }
        assertTrue(Files.exists(f));
        LockFile l = LockFile.tryAcquire(f);
        assertNotNull("a lock file left by a killed process is not locked", l);
        l.release();
        assertFalse(Files.exists(f));
    }

    @Test
    public void releasedAtExit() throws Exception {
        Path f = tmp.getRoot().toPath().resolve(".lock");
        Process p = startHolder(f, "exit");
        assertEquals("LOCKED", firstLine(p));
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertFalse("locks not released by the process are released (and their file deleted) at exit", Files.exists(f));
        // released explicitly
        p = startHolder(f, "release");
        assertEquals("LOCKED", firstLine(p));
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertFalse(Files.exists(f));
    }

    @Test
    public void notHeldByThisProcess() throws Exception {
        Path f = tmp.getRoot().toPath().resolve(".lock");
        LockFile l = LockFile.tryAcquire(f);
        Process p = startHolder(f, "release");
        try {
            assertEquals("the other process cannot lock", "NOT_LOCKED", firstLine(p));
            assertTrue(p.waitFor(30, TimeUnit.SECONDS));
            assertTrue("the other process does not delete the lock file", Files.exists(f));
            assertTrue(l.isHeld());
        } finally {
            l.release();
        }
    }

    @Test
    public void samePathAnotherSpelling() throws Exception {
        Path real = tmp.newFolder("real").toPath(), link = tmp.getRoot().toPath().resolve("link");
        try {
            Files.createSymbolicLink(link, real);
        } catch (IOException | UnsupportedOperationException | SecurityException e) { // e.g. Windows without the privilege to create links
            org.junit.Assume.assumeNoException(e);
        }
        LockFile l = LockFile.tryAcquire(real.resolve(".lock"));
        assertNotNull(l);
        try {
            assertNull("same file through a link", LockFile.tryAcquire(link.resolve(".lock")));
            assertNull(LockFile.tryAcquire(real.resolve("..").resolve("real").resolve(".lock")));
            assertTrue(LockFile.isHeldByThisProcess(link.resolve(".lock")));
            assertTrue(l.isHeld());
            Process p = startHolder(link.resolve(".lock"), "release");
            assertEquals("still locked for other processes", "NOT_LOCKED", firstLine(p));
            assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        } finally {
            l.release();
        }
        assertFalse(Files.exists(real.resolve(".lock")));
    }
}
