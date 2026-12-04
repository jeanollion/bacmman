package bacmman.data_structure;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.Structure;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.data_structure.dao.PersistentMasterDAOImpl;
import bacmman.utils.LockFile;
import bacmman.utils.LockFileTest;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * Locks of datasets (configuration) and positions, for all database types
 */
public class DatasetLockTest {
    @Rule
    public TemporaryFolder testFolder = new TemporaryFolder();
    static {MasterDAOFactory.findModules("bacmman.data_structure.dao");}
    static final String POSITION = "xy01";

    @Test
    public void objectBox() throws Exception {
        test("ObjectBox");
    }

    @Test
    public void mapDB() throws Exception {
        test("MapDB");
    }

    static boolean lockedByAnotherProcess(Path lockFile) throws Exception {
        Process p = LockFileTest.startHolder(lockFile, "release");
        String res = LockFileTest.firstLine(p);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        return "NOT_LOCKED".equals(res);
    }

    void test(String type) throws Exception {
        File dir = testFolder.newFolder();
        Path datasetDir = dir.toPath();
        MasterDAO db = MasterDAOFactory.getDAO(datasetDir, type);
        assertTrue(db.setConfigurationReadOnly(false));
        Experiment xp = new Experiment("");
        xp.setImportImageMethod(Experiment.IMPORT_METHOD.SINGLE_FILE);
        Path output = datasetDir.resolve("Output");
        Files.createDirectories(output);
        xp.setPath(datasetDir);
        xp.setOutputDirectory(output.toString());
        xp.getStructures().insert(new Structure("MicroChannel", -1, 0));
        xp.createPosition(POSITION);
        db.setExperiment(xp, true);
        assertTrue(db.lockPositions());
        assertFalse(db.getDao(POSITION).isReadOnly());
        // lock files: fixed locations, shared by all versions and database types (see PersistentMasterDAOImpl.getConfigLockFile / getPositionLockFile)
        Path configLock = datasetDir.resolve("config.json.lock"), positionLock = output.resolve(POSITION).resolve(".lock");
        assertEquals(configLock, PersistentMasterDAOImpl.getConfigLockFile(datasetDir));
        assertEquals(positionLock, PersistentMasterDAOImpl.getPositionLockFile(output, POSITION));
        assertTrue(Files.exists(configLock));
        assertTrue(Files.exists(positionLock));

        // same dataset opened again in this process: read-only, and the locks of the first opening are kept
        MasterDAO db2 = MasterDAOFactory.getDAO(datasetDir, type);
        assertFalse(db2.setConfigurationReadOnly(false));
        assertTrue(db2.isConfigurationReadOnly());
        assertFalse(db2.lockPositions(POSITION));
        assertTrue(db2.getDao(POSITION).isReadOnly());
        db2.unlockPositions();
        db2.unlockConfiguration();
        assertTrue("lock files not deleted by an opening that does not hold them", Files.exists(configLock) && Files.exists(positionLock));
        assertTrue(LockFile.isHeldByThisProcess(configLock) && LockFile.isHeldByThisProcess(positionLock));
        assertTrue("configuration still locked for other processes", lockedByAnotherProcess(configLock));
        assertTrue("position still locked for other processes", lockedByAnotherProcess(positionLock));
        assertTrue(Files.exists(configLock) && Files.exists(positionLock));

        // closed: locks released and lock files deleted
        db.unlockPositions();
        db.unlockConfiguration();
        assertFalse(Files.exists(configLock));
        assertFalse(Files.exists(positionLock));

        // lock files left by a process that was killed: not locked, re-used, then deleted
        Files.write(configLock, "BACMMAN process 1234@other #1".getBytes());
        Files.write(positionLock, new byte[0]);
        MasterDAO db3 = MasterDAOFactory.getDAO(datasetDir, type);
        assertTrue(db3.setConfigurationReadOnly(false));
        assertTrue(db3.lockPositions());
        assertFalse(db3.getDao(POSITION).isReadOnly());
        db3.unlockPositions();
        db3.unlockConfiguration();
        assertFalse(Files.exists(configLock));
        assertFalse(Files.exists(positionLock));
    }
}
