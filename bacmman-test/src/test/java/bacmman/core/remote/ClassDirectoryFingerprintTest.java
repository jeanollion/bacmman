package bacmman.core.remote;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import static org.junit.Assert.*;

/**
 * Class directories of a development build are copied to a remote host only when their content changed since the last installation (before: always, so that a confirmation was asked at each remote run)
 */
public class ClassDirectoryFingerprintTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void fingerprintChangesOnlyWithContent() throws Exception {
        Path dir = folder.newFolder("classes").toPath();
        Files.createDirectories(dir.resolve("bacmman/a"));
        Path c = Files.write(dir.resolve("bacmman/a/A.class"), new byte[]{1, 2, 3});
        Files.write(dir.resolve("bacmman/B.class"), new byte[]{4});
        long f0 = RemoteInstaller.fingerprint(dir);
        assertEquals("unchanged directory: same fingerprint", f0, RemoteInstaller.fingerprint(dir));
        Files.setLastModifiedTime(c, FileTime.fromMillis(Files.getLastModifiedTime(c).toMillis() + 2000));
        long f1 = RemoteInstaller.fingerprint(dir);
        assertNotEquals("class compiled again", f0, f1);
        Files.write(dir.resolve("bacmman/C.class"), new byte[]{5});
        assertNotEquals("class added", f1, RemoteInstaller.fingerprint(dir));
        assertNotEquals("manifest entries differ by directory", RemoteInstaller.directoryKey(0, dir), RemoteInstaller.directoryKey(1, dir));
        assertTrue(RemoteInstaller.directoryKey(0, dir).startsWith(RemoteInstaller.DIRECTORY_ENTRY));
        // message of the synchronization: names the class directories that changed (not "0 missing, 0 changed jar(s)")
        Path module = folder.newFolder("bacmman-gui", "target", "classes").toPath();
        assertEquals("bacmman-gui", RemoteInstaller.directoryName(module));
        RemoteInstaller.Diff diff = new RemoteInstaller.Diff();
        assertEquals("up to date", diff.toString());
        diff.changedDirectories.add(module);
        assertFalse(diff.upToDate());
        assertEquals("compiled classes changed since the last synchronization: bacmman-gui", diff.toString());
    }
}
