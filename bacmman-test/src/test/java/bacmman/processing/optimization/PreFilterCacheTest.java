package bacmman.processing.optimization;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class PreFilterCacheTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void directoryDeletedOnClose() throws Exception {
        Path opt = folder.newFolder("Optimization").toPath();
        PreFilterCache c = new PreFilterCache(opt);
        Path dir = c.getDirectory();
        assertTrue(Files.isDirectory(dir));
        assertTrue(Files.exists(dir.resolve(PreFilterCache.LOCK_FILE)));
        Files.write(dir.resolve("x.bmimage"), new byte[10]);
        // an open cache of this JVM is not removed by another cache
        PreFilterCache c2 = new PreFilterCache(opt);
        assertTrue(Files.isDirectory(dir));
        c.close();
        assertFalse(Files.exists(dir));
        c.close(); // idempotent
        c2.close();
        assertFalse(Files.exists(c2.getDirectory()));
    }

    @Test
    public void staleDirectoriesRemoved() throws Exception {
        Path opt = folder.newFolder("Optimization").toPath();
        Path cache = opt.resolve(PreFilterCache.CACHE_DIR);
        Path noLock = Files.createDirectories(cache.resolve("jobA"));
        Files.write(noLock.resolve("a.bmimage"), new byte[10]);
        Path dead = Files.createDirectories(cache.resolve("jobB"));
        Files.write(dead.resolve(PreFilterCache.LOCK_FILE), "2147483646\n0".getBytes(StandardCharsets.UTF_8));
        Path alive = Files.createDirectories(cache.resolve("jobC"));
        long otherPid = ProcessHandle.current().parent().map(ProcessHandle::pid).orElse(1L);
        Files.write(alive.resolve(PreFilterCache.LOCK_FILE), (otherPid + "\n0").getBytes(StandardCharsets.UTF_8));
        assertEquals(2, PreFilterCache.cleanStale(opt));
        assertFalse(Files.exists(noLock));
        assertFalse(Files.exists(dead));
        assertTrue("directory of a running process is kept", Files.exists(alive));
    }
}
