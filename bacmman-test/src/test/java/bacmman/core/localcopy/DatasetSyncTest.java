package bacmman.core.localcopy;

import bacmman.core.localcopy.DatasetSync.Manifest;
import bacmman.core.localcopy.DatasetSync.Plan;
import bacmman.core.localcopy.DatasetSync.Root;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class DatasetSyncTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    static void write(Path p, String content) throws IOException {
        Files.createDirectories(p.getParent());
        Files.write(p, content.getBytes(StandardCharsets.UTF_8));
    }

    static void write(Path p, String content, long mtime) throws IOException {
        write(p, content);
        Files.setLastModifiedTime(p, FileTime.fromMillis(mtime));
    }

    static String read(Path p) throws IOException {
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }

    Root makeRoot() throws IOException {
        Path orig = tmp.newFolder("orig").toPath(), local = tmp.getRoot().toPath().resolve("local");
        write(orig.resolve("config.json"), "{}");
        write(orig.resolve("Output/xy01/objectbox/data.mdb"), "db-v1");
        write(orig.resolve("Output/xy01/objectbox/lock.mdb"), "lock"); // never copied
        write(orig.resolve("Output/xy01/pre_processed/t00000_c00.tif"), "image");
        write(orig.resolve("Output/xy01/.lock"), ""); // never copied
        write(orig.resolve("Output/xy01/tmp/a.bmimage"), "temp"); // never copied
        write(orig.resolve("Output/Selections/sel.json"), "selection");
        return new Root("dataset", orig, local).exclude("config.json");
    }

    Manifest sync(Root r, boolean toLocal, Manifest m, boolean expectConflicts) throws IOException {
        Plan p = DatasetSync.plan(r, toLocal, m);
        assertEquals(p.toString(), expectConflicts, !p.conflicts.isEmpty());
        DatasetSync.execute(p, m, null, new long[1], p.bytes, null);
        return m;
    }

    @Test
    public void copyAndSendChanges() throws IOException {
        Root r = makeRoot();
        Manifest m = sync(r, true, new Manifest(), false);
        assertEquals("db-v1", read(r.local.resolve("Output/xy01/objectbox/data.mdb")));
        assertTrue(Files.exists(r.local.resolve("Output/xy01/pre_processed/t00000_c00.tif")));
        assertFalse("lock files are not copied", Files.exists(r.local.resolve("Output/xy01/objectbox/lock.mdb")));
        assertFalse(Files.exists(r.local.resolve("Output/xy01/.lock")));
        assertFalse("temporary files are not copied", Files.exists(r.local.resolve("Output/xy01/tmp")));
        assertFalse("excluded file", Files.exists(r.local.resolve("config.json")));
        assertTrue("nothing to do after a synchronization", DatasetSync.plan(r, false, m).isEmpty());
        assertTrue(DatasetSync.plan(r, true, m).isEmpty());

        // modifications in the local copy are sent; deleted files are deleted
        write(r.local.resolve("Output/xy01/objectbox/data.mdb"), "db-v2-longer");
        Files.delete(r.local.resolve("Output/Selections/sel.json"));
        write(r.local.resolve("Output/xy02/objectbox/data.mdb"), "new position");
        Plan p = DatasetSync.plan(r, false, m);
        assertTrue(p.conflicts.isEmpty());
        assertEquals(2, p.copies.size());
        assertEquals(1, p.deletions.size());
        DatasetSync.execute(p, m, null, new long[1], p.bytes, null);
        assertEquals("db-v2-longer", read(r.original.resolve("Output/xy01/objectbox/data.mdb")));
        assertEquals("lock files of the original are not touched", "lock", read(r.original.resolve("Output/xy01/objectbox/lock.mdb")));
        assertTrue(Files.exists(r.original.resolve("Output/xy02/objectbox/data.mdb")));
        assertFalse(Files.exists(r.original.resolve("Output/Selections/sel.json")));
        assertFalse("empty folders are removed", Files.exists(r.original.resolve("Output/Selections")));
        assertTrue(DatasetSync.plan(r, false, m).isEmpty());
        assertTrue(DatasetSync.plan(r, true, m).isEmpty());
        // manifest round trip
        Path mf = tmp.getRoot().toPath().resolve("manifest.json");
        m.write(mf);
        assertTrue(DatasetSync.plan(r, false, Manifest.read(mf)).isEmpty());
    }

    @Test
    public void conflicts() throws IOException {
        Root r = makeRoot();
        Manifest m = sync(r, true, new Manifest(), false);
        write(r.original.resolve("Output/Selections/sel.json"), "modified at the original", System.currentTimeMillis() + 5000);
        write(r.original.resolve("Output/new.txt"), "created at the original");
        write(r.local.resolve("Output/xy01/objectbox/data.mdb"), "db-v2");
        Plan p = DatasetSync.plan(r, false, m);
        assertTrue(p.conflicts.toString(), p.conflicts.contains("Output/Selections/sel.json"));
        assertTrue(p.conflicts.toString(), p.conflicts.contains("Output/new.txt"));
        assertEquals(2, p.conflicts.size());
        // updating the local copy instead: no conflict, the modification of the local copy would be lost -> reported
        Plan u = DatasetSync.plan(r, true, m);
        assertEquals(u.conflicts.toString(), 1, u.conflicts.size());
        assertTrue(u.conflicts.contains("Output/xy01/objectbox/data.mdb"));
    }

    @Test
    public void exclusionPatterns() throws IOException {
        Root r = makeRoot().exclude("Output/*/pre_processed");
        sync(r, true, new Manifest(), false);
        assertFalse(Files.exists(r.local.resolve("Output/xy01/pre_processed")));
        assertTrue(Files.exists(r.local.resolve("Output/xy01/objectbox/data.mdb")));
    }

    @Test
    public void interruptedSynchronization() throws IOException {
        Root r = makeRoot();
        for (int i = 0; i < 20; ++i) write(r.original.resolve("Output/xy01/f" + i + ".db"), "content" + i); // database files directly in the position folder (e.g. MapDB)
        Manifest m = sync(r, true, new Manifest(), false);
        // database modified in the local copy, sending is cancelled in the middle of the copy
        write(r.local.resolve("Output/xy01/objectbox/data.mdb"), "db-v2");
        for (int i = 0; i < 20; ++i) write(r.local.resolve("Output/xy01/f" + i + ".db"), "modified" + i);
        Plan p = DatasetSync.plan(r, false, m);
        AtomicInteger calls = new AtomicInteger();
        try {
            DatasetSync.execute(p, m, null, new long[1], p.bytes, () -> calls.incrementAndGet() > 8);
            fail("should be cancelled");
        } catch (CancellationException e) {
            // expected
        }
        // the original is intact: all files in their old version, no partial copy left
        assertEquals("db-v1", read(r.original.resolve("Output/xy01/objectbox/data.mdb")));
        for (int i = 0; i < 20; ++i) assertEquals("content" + i, read(r.original.resolve("Output/xy01/f" + i + ".db")));
        try (java.util.stream.Stream<Path> s = Files.walk(r.original)) {
            assertFalse("no partial copy left", s.anyMatch(f -> f.toString().endsWith(DatasetSync.SYNCING_SUFFIX)));
        }
        // next synchronization: complete
        Plan p2 = DatasetSync.plan(r, false, m);
        assertTrue("files of the original were not modified: no conflict " + p2.conflicts, p2.conflicts.isEmpty());
        DatasetSync.execute(p2, m, null, new long[1], p2.bytes, null);
        assertEquals("db-v2", read(r.original.resolve("Output/xy01/objectbox/data.mdb")));
        for (int i = 0; i < 20; ++i) assertEquals("modified" + i, read(r.original.resolve("Output/xy01/f" + i + ".db")));
        assertTrue(DatasetSync.plan(r, false, m).isEmpty());
    }

    @Test
    public void interruptedCommit() throws IOException {
        // crash while files were being replaced (journal written): the synchronization is completed
        Path dir = tmp.newFolder("commit").toPath();
        write(dir.resolve("xy01/a.db"), "new a"); // already replaced
        write(dir.resolve("xy01/b.db"), "old b");
        write(dir.resolve("xy01/b.db" + DatasetSync.SYNCING_SUFFIX), "new b");
        write(dir.resolve("xy01/c.db"), "deleted at the source");
        write(dir.resolve(DatasetSync.JOURNAL_FILE), "{\"copies\":[\"xy01/a.db\",\"xy01/b.db\"],\"deletions\":[\"xy01/c.db\"]}");
        // crash while copying (no journal): copies removed, nothing replaced
        Path dir2 = tmp.newFolder("copy").toPath();
        write(dir2.resolve("xy01/b.db"), "old b");
        write(dir2.resolve("xy01/b.db" + DatasetSync.SYNCING_SUFFIX), "partial");
        DatasetSync.recover(dir);
        DatasetSync.recover(dir2);
        assertEquals("new a", read(dir.resolve("xy01/a.db")));
        assertEquals("new b", read(dir.resolve("xy01/b.db")));
        assertFalse(Files.exists(dir.resolve("xy01/c.db")));
        assertFalse(Files.exists(dir.resolve(DatasetSync.JOURNAL_FILE)));
        assertFalse(Files.exists(dir.resolve("xy01/b.db" + DatasetSync.SYNCING_SUFFIX)));
        assertEquals("old b", read(dir2.resolve("xy01/b.db")));
        assertFalse(Files.exists(dir2.resolve("xy01/b.db" + DatasetSync.SYNCING_SUFFIX)));
    }

    static class RecordingDisplay implements bacmman.ui.logger.ProgressDisplay {
        final java.util.List<Integer> progress = new java.util.ArrayList<>();
        final java.util.List<String> texts = new java.util.ArrayList<>();
        @Override public void setProgress(int i) { progress.add(i); }
        @Override public void setMessage(String message) { }
        @Override public void setRunning(boolean running) { }
        @Override public boolean isGUI() { return false; }
        @Override public void setProgressMessage(String text) { texts.add(text); }
    }

    @Test
    public void largeFileProgressAndCancel() throws IOException {
        Root r = makeRoot();
        Path big = r.original.resolve("Output/xy01/pre_processed/big.tif");
        byte[] content = new byte[(int) (5 * DatasetSync.CHUNK + 12345)];
        new java.util.Random(1).nextBytes(content);
        Files.write(big, content);
        Files.setLastModifiedTime(big, FileTime.fromMillis(1_500_000_000_000L));
        // cancelled in the middle of the large file: nothing is modified, no partial copy left
        Manifest m = new Manifest();
        Plan p = DatasetSync.plan(r, true, m);
        RecordingDisplay d = new RecordingDisplay();
        DatasetSync.Progress pr = new DatasetSync.Progress(d, p.getWork());
        AtomicInteger calls = new AtomicInteger();
        try {
            DatasetSync.execute(p, m, pr, () -> {
                if (d.texts.stream().anyMatch(t -> t != null && t.contains("big.tif ("))) return calls.incrementAndGet() > 2; // stops after 2 chunks of the large file
                return false;
            });
            fail("should be cancelled");
        } catch (CancellationException e) {
            // expected
        }
        assertFalse(Files.exists(r.local.resolve("Output/xy01/pre_processed/big.tif")));
        try (java.util.stream.Stream<Path> s = Files.walk(r.local)) {
            assertFalse("no partial copy left", s.anyMatch(f -> f.toString().endsWith(DatasetSync.SYNCING_SUFFIX)));
        }
        // complete synchronization: progress is reported within the large file, content and modification time are kept
        d.progress.clear();
        d.texts.clear();
        p = DatasetSync.plan(r, true, m);
        pr = new DatasetSync.Progress(d, p.getWork());
        DatasetSync.execute(p, m, pr, null);
        Path copied = r.local.resolve("Output/xy01/pre_processed/big.tif");
        assertArrayEquals(content, Files.readAllBytes(copied));
        assertEquals(1_500_000_000_000L, Files.getLastModifiedTime(copied).toMillis());
        assertEquals(100, (int) d.progress.get(d.progress.size() - 1));
        assertTrue("progress within the large file: " + d.progress, d.progress.size() >= 5);
        for (int i = 1; i < d.progress.size(); ++i) assertTrue("progress increases: " + d.progress, d.progress.get(i) >= d.progress.get(i - 1));
        assertTrue(DatasetSync.plan(r, true, m).isEmpty());
    }
}
