package bacmman.core.localcopy;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.Position;
import bacmman.configuration.parameters.FileChooser;
import bacmman.core.localcopy.LocalCopies.LocalCopy;
import bacmman.core.localcopy.LocalCopies.Options;
import bacmman.core.localcopy.LocalCopies.State;
import bacmman.data_structure.image_container.MultipleImageContainerSingleFile;
import bacmman.plugins.plugins.transformations.BackgroundAndShadingCorrection;
import org.json.simple.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class LocalCopiesTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();
    Path root, original, raw, flat, workingDir;

    @Before
    public void setUp() throws Exception {
        bacmman.plugins.PluginFactory.findPlugins("bacmman.plugins.plugins");
        root = tmp.getRoot().getCanonicalFile().toPath();
        workingDir = root.resolve("localWorkingDir");
        System.setProperty("bacmman." + LocalCopies.LOCAL_WORKING_DIRECTORY, workingDir.toString());
        System.setProperty("bacmman." + LocalCopies.COMPUTER_ID, "computer-A");
        original = root.resolve("share/datasets/dataset1");
        raw = root.resolve("share/microscope/run1");
        Files.createDirectories(raw);
        Files.write(raw.resolve("img.tif"), new byte[300]);
        flat = root.resolve("share/calibration/flat.tif");
        Files.createDirectories(flat.getParent());
        Files.write(flat, new byte[100]);
        Files.createDirectories(original);
        Experiment xp = new Experiment("dataset1").setPath(original);
        xp.getChannelImages().insert(xp.getChannelImages().createChildInstance("phase"));
        BackgroundAndShadingCorrection corr = new BackgroundAndShadingCorrection();
        setBoolean(corr, "correctFlatField", true);
        setFile(corr, "flatField", flat.toString());
        xp.getPreProcessingTemplate().addTransformation(0, 0, null, corr);
        Position p = xp.getPositionParameter().createChildInstance("xy01");
        xp.getPositionParameter().insert(p);
        p.setImages(new MultipleImageContainerSingleFile("xy01", raw.resolve("img.tif").toString(), 0, 1, 1, 1, 1, 1, false));
        xp.setOutputDirectory(original.resolve("Output").toString());
        JSONObject config = xp.toJSONEntry();
        ConfigRelocation.writeConfig(original.resolve("config.json"), config);
        // outputs of processing
        write(original.resolve("Output/xy01/objectbox/data.mdb"), "db-v1");
        write(original.resolve("Output/xy01/pre_processed/t00000_c00.tif"), "pre-processed");
        write(original.resolve("Output/xy01/tmp/x.bmimage"), "temporary");
    }

    @After
    public void tearDown() {
        System.clearProperty("bacmman." + LocalCopies.LOCAL_WORKING_DIRECTORY);
        System.clearProperty("bacmman." + LocalCopies.COMPUTER_ID);
    }

    static void write(Path p, String content) throws IOException {
        Files.createDirectories(p.getParent());
        Files.write(p, content.getBytes(StandardCharsets.UTF_8));
    }

    static String read(Path p) throws IOException {
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }

    static Field field(Object o, String name) throws Exception {
        Field f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    static void setFile(Object plugin, String field, String path) throws Exception {
        ((FileChooser) field(plugin, field).get(plugin)).setSelectedFilePath(path);
    }

    static void setBoolean(Object plugin, String field, boolean value) throws Exception {
        ((bacmman.configuration.parameters.BooleanParameter) field(plugin, field).get(plugin)).setSelected(value);
    }

    static String getFile(Object plugin, String field) throws Exception {
        return ((FileChooser) field(plugin, field).get(plugin)).getFirstSelectedFilePath();
    }

    static Experiment loadConfig(Path dir) throws IOException {
        return ConfigRelocation.load(ConfigRelocation.readConfig(dir.resolve("config.json")), dir);
    }

    static String inputPath(Experiment xp) {
        return java.nio.file.Paths.get(xp.getPosition(0).getSourceImages().getInputPaths().get(0)).normalize().toString();
    }

    static String flatField(Experiment xp) throws Exception {
        BackgroundAndShadingCorrection corr = (BackgroundAndShadingCorrection) xp.getPreProcessingTemplate().getTransformations(false).get(0).instantiatePlugin();
        return java.nio.file.Paths.get(getFile(corr, "flatField")).normalize().toString();
    }

    @Test
    public void localCopyLifeCycle() throws Exception {
        String originalConfig = read(original.resolve("config.json"));
        LocalCopy copy = LocalCopies.create(original, new Options(), null, null);
        Path local = copy.local;
        assertTrue(local.startsWith(workingDir));
        assertEquals("the folder of the local copy has the name of the dataset", "dataset1", local.getFileName().toString());
        assertEquals(State.HERE, LocalCopies.getStatus(original).state);
        assertTrue(Files.exists(original.resolve(LocalCopies.MARK_FILE)));
        // files
        assertEquals("db-v1", read(local.resolve("Output/xy01/objectbox/data.mdb")));
        assertTrue("pre-processed images are copied by default", Files.exists(local.resolve("Output/xy01/pre_processed/t00000_c00.tif")));
        assertFalse(Files.exists(local.resolve("Output/xy01/tmp")));
        // configuration of the local copy: output folder is local, input images and external files are at their original location
        Experiment lxp = loadConfig(local);
        assertEquals(local.resolve("Output").toString(), ConfigRelocation.getOutputDirectory(lxp, false).toString());
        assertEquals(local.resolve("Output").toString(), ConfigRelocation.getOutputDirectory(lxp, true).toString());
        assertEquals(raw.resolve("img.tif").toString(), inputPath(lxp));
        assertEquals(flat.toString(), flatField(lxp));
        assertFalse(LocalCopies.hasUnsentChanges(copy));
        // another computer: in use
        System.setProperty("bacmman." + LocalCopies.COMPUTER_ID, "computer-B");
        assertEquals(State.ELSEWHERE, LocalCopies.getStatus(original).state);
        try {
            LocalCopies.send(copy, true, null, null);
            fail("another computer cannot send");
        } catch (IOException e) {
            // expected
        }
        System.setProperty("bacmman." + LocalCopies.COMPUTER_ID, "computer-A");

        // processing in the local copy, then sending
        write(local.resolve("Output/xy01/objectbox/data.mdb"), "db-v2");
        write(local.resolve("Output/xy01/measurements.csv"), "m");
        Experiment lxp2 = loadConfig(local);
        lxp2.setNote("modified in the local copy");
        ConfigRelocation.writeConfig(local.resolve("config.json"), lxp2.toJSONEntry());
        assertTrue(LocalCopies.hasUnsentChanges(copy));
        LocalCopies.send(copy, false, null, null);
        assertFalse(LocalCopies.hasUnsentChanges(copy));
        assertEquals("db-v2", read(original.resolve("Output/xy01/objectbox/data.mdb")));
        assertTrue(Files.exists(original.resolve("Output/xy01/measurements.csv")));
        assertEquals("temporary files of the original are not touched", "temporary", read(original.resolve("Output/xy01/tmp/x.bmimage")));
        // configuration of the original: modifications received, paths unchanged
        Experiment oxp = loadConfig(original);
        assertEquals("modified in the local copy", oxp.getNote());
        assertEquals(original.resolve("Output").toString(), ConfigRelocation.getOutputDirectory(oxp, false).toString());
        assertEquals(raw.resolve("img.tif").toString(), inputPath(oxp));
        assertEquals(flat.toString(), flatField(oxp));
        JSONObject oc = ConfigRelocation.readConfig(original.resolve("config.json"));
        assertEquals(ConfigRelocation.readConfig(original.resolve("config.json")).get("outputPath"), org.json.simple.JSONValue.parse(originalConfig) instanceof JSONObject ? ((JSONObject) org.json.simple.JSONValue.parse(originalConfig)).get("outputPath") : null);
        assertFalse("no path of the local copy in the original: " + oc.toJSONString(), oc.toJSONString().replace("\\/", "/").contains(workingDir.toString()));

        // modification of the original (e.g. by force release and another user) -> conflict reported
        write(original.resolve("Output/xy01/measurements.csv"), "modified at the original");
        Files.setLastModifiedTime(original.resolve("Output/xy01/measurements.csv"), java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 10000));
        write(local.resolve("Output/xy01/objectbox/data.mdb"), "db-v3");
        try {
            LocalCopies.send(copy, false, null, null);
            fail("conflict expected");
        } catch (LocalCopies.ConflictException e) {
            assertEquals(e.conflicts.toString(), 1, e.conflicts.size());
            assertTrue(e.conflicts.get(0).endsWith("measurements.csv"));
        }
        assertEquals("nothing sent when there is a conflict", "db-v2", read(original.resolve("Output/xy01/objectbox/data.mdb")));
        // update from the original: local modification lost, after confirmation
        try {
            LocalCopies.update(copy, false, null, null);
            fail("conflict expected");
        } catch (LocalCopies.ConflictException e) {
            assertTrue(e.conflicts.toString(), e.conflicts.get(0).endsWith("data.mdb"));
        }
        LocalCopies.update(copy, true, null, null);
        assertEquals("db-v2", read(local.resolve("Output/xy01/objectbox/data.mdb")));
        assertEquals("modified at the original", read(local.resolve("Output/xy01/measurements.csv")));

        // return to original: released and removed
        LocalCopies.returnToOriginal(copy, false, null, null);
        assertFalse(Files.exists(local));
        assertFalse(Files.exists(original.resolve(LocalCopies.MARK_FILE)));
        assertEquals(State.NONE, LocalCopies.getStatus(original).state);
        assertTrue(LocalCopies.list().isEmpty());
    }

    @Test
    public void selectedChanges() throws Exception {
        LocalCopy copy = LocalCopies.create(original, new Options(), null, null);
        assertTrue("nothing to send after creation", LocalCopies.getChanges(copy, false).isEmpty());
        write(copy.local.resolve("Output/xy01/objectbox/data.mdb"), "db-v2");
        write(copy.local.resolve("Output/xy02/objectbox/data.mdb"), "new position");
        Files.delete(copy.local.resolve("Output/xy01/pre_processed/t00000_c00.tif"));
        java.util.List<LocalCopies.Change> changes = LocalCopies.getChanges(copy, false);
        assertEquals(changes.toString(), 3, changes.size());
        LocalCopies.Change modified = changes.stream().filter(c -> c.path.equals("Output/xy01/objectbox/data.mdb")).findFirst().get();
        assertEquals(LocalCopies.Change.Kind.MODIFIED, modified.kind);
        assertEquals(LocalCopies.Change.Kind.NEW, changes.stream().filter(c -> c.path.equals("Output/xy02/objectbox/data.mdb")).findFirst().get().kind);
        assertEquals(LocalCopies.Change.Kind.DELETED, changes.stream().filter(c -> c.path.endsWith("t00000_c00.tif")).findFirst().get().kind);
        // only the modified file is sent
        LocalCopies.send(copy, false, LocalCopies.Selection.of(java.util.Collections.singletonList(modified)), null, null);
        assertEquals("db-v2", read(original.resolve("Output/xy01/objectbox/data.mdb")));
        assertFalse(Files.exists(original.resolve("Output/xy02")));
        assertTrue(Files.exists(original.resolve("Output/xy01/pre_processed/t00000_c00.tif")));
        assertTrue("unselected changes remain to be sent", LocalCopies.hasUnsentChanges(copy));
        assertEquals(2, LocalCopies.getChanges(copy, false).size());
        // conflict: modified at the original. Accepted when selected in the list of changes, without force
        write(original.resolve("Output/xy01/objectbox/data.mdb"), "modified at the original");
        Files.setLastModifiedTime(original.resolve("Output/xy01/objectbox/data.mdb"), java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5000));
        write(copy.local.resolve("Output/xy01/objectbox/data.mdb"), "db-v3");
        changes = LocalCopies.getChanges(copy, false);
        LocalCopies.Change conflict = changes.stream().filter(c -> c.path.equals("Output/xy01/objectbox/data.mdb")).findFirst().get();
        assertTrue(conflict.conflict);
        try {
            LocalCopies.send(copy, false, null, null);
            fail("conflict");
        } catch (LocalCopies.ConflictException e) {
            // expected
        }
        LocalCopies.send(copy, false, LocalCopies.Selection.of(changes), null, null);
        assertEquals("db-v3", read(original.resolve("Output/xy01/objectbox/data.mdb")));
        assertEquals("new position", read(original.resolve("Output/xy02/objectbox/data.mdb")));
        assertFalse(Files.exists(original.resolve("Output/xy01/pre_processed/t00000_c00.tif")));
        assertTrue(LocalCopies.getChanges(copy, false).isEmpty());
        assertFalse(LocalCopies.hasUnsentChanges(copy));
        // update from original: configuration modified at the original, not selected: local configuration unchanged
        String localConfig = read(copy.local.resolve("config.json"));
        JSONObject oc = ConfigRelocation.readConfig(original.resolve("config.json"));
        oc.put("note", "modified at the original");
        ConfigRelocation.writeConfig(original.resolve("config.json"), oc);
        Files.setLastModifiedTime(original.resolve("config.json"), java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 10000));
        write(original.resolve("Output/xy03/objectbox/data.mdb"), "created at the original");
        changes = LocalCopies.getChanges(copy, true);
        assertEquals(changes.toString(), 2, changes.size());
        assertTrue("configuration is listed first", changes.get(0).isConfiguration());
        LocalCopies.update(copy, false, LocalCopies.Selection.of(changes.subList(1, 2)), null, null);
        assertEquals(localConfig, read(copy.local.resolve("config.json")));
        assertTrue(Files.exists(copy.local.resolve("Output/xy03/objectbox/data.mdb")));
        changes = LocalCopies.getChanges(copy, true);
        assertEquals(1, changes.size());
        LocalCopies.update(copy, false, LocalCopies.Selection.of(changes), null, null);
        assertTrue(read(copy.local.resolve("config.json")).contains("modified at the original"));
        assertTrue(LocalCopies.getChanges(copy, true).isEmpty());
        LocalCopies.discard(copy);
    }

    @Test
    public void preProcessedImagesAtOriginal() throws Exception {
        LocalCopy copy = LocalCopies.create(original, new Options(false, false), null, null);
        assertFalse(Files.exists(copy.local.resolve("Output/xy01/pre_processed")));
        assertTrue(Files.exists(copy.local.resolve("Output/xy01/objectbox/data.mdb")));
        Experiment lxp = loadConfig(copy.local);
        assertEquals(copy.local.resolve("Output").toString(), ConfigRelocation.getOutputDirectory(lxp, false).toString());
        assertEquals("output image folder of the local copy is local", copy.local.resolve("Output").toString(), ConfigRelocation.getOutputDirectory(lxp, true).toString());
        // images of positions are read from the original
        assertEquals(original.resolve("Output").toString(), LocalCopies.getPreProcessedImageDirectory(copy.local, "xy01"));
        assertNull("not a local copy", LocalCopies.getPreProcessedImageDirectory(original, "xy01"));
        lxp.getPosition("xy01").getImageDAO();
        Object dao = field(lxp.getPosition("xy01"), "originalImageDAO").get(lxp.getPosition("xy01"));
        assertEquals(original.resolve("Output").toString(), field(dao, "directory").get(dao));
        // position pre-processed in the local copy: images stored locally
        assertTrue(LocalCopies.setPreProcessedLocally(copy.local, "xy01"));
        assertFalse("already local", LocalCopies.setPreProcessedLocally(copy.local, "xy01"));
        assertNull(LocalCopies.getPreProcessedImageDirectory(copy.local, "xy01"));
        lxp.getPosition("xy01").freeMemoryImages(true, true);
        lxp.getPosition("xy01").getImageDAO();
        dao = field(lxp.getPosition("xy01"), "originalImageDAO").get(lxp.getPosition("xy01"));
        assertEquals(copy.local.resolve("Output").toString(), field(dao, "directory").get(dao));
        write(copy.local.resolve("Output/xy01/pre_processed/t00000_c00.tif"), "re-pre-processed");
        write(copy.local.resolve("Output/xy01/pre_processed/t00001_c00.tif"), "new frame");
        write(copy.local.resolve("Output/xy01/objectbox/data.mdb"), "db-v2");
        // sent with the other changes, without conflict: the images of the original are replaced
        java.util.List<LocalCopies.Change> changes = LocalCopies.getChanges(copy, false);
        assertEquals(changes.toString(), 3, changes.size());
        assertTrue(changes.toString(), changes.stream().noneMatch(c -> c.conflict));
        LocalCopies.send(copy, false, null, null);
        assertEquals("re-pre-processed", read(original.resolve("Output/xy01/pre_processed/t00000_c00.tif")));
        assertEquals("new frame", read(original.resolve("Output/xy01/pre_processed/t00001_c00.tif")));
        assertEquals("db-v2", read(original.resolve("Output/xy01/objectbox/data.mdb")));
        assertTrue(LocalCopies.getChanges(copy, false).isEmpty());
        assertTrue(LocalCopies.getChanges(copy, true).isEmpty());
        assertFalse(LocalCopies.hasUnsentChanges(copy));
        LocalCopies.discard(copy);
        assertEquals(State.NONE, LocalCopies.getStatus(original).state);
        assertFalse(Files.exists(copy.local));
    }

    static void selectFileInLocalCopy(LocalCopy copy, String parameterName, String newPath) throws Exception { // as if selected in the configuration of the local copy
        Path cf = copy.local.resolve("config.json");
        JSONObject c = ConfigRelocation.relocate(ConfigRelocation.readConfig(cf), copy.local, copy.local, (fc, path) -> fc.getName().equals(parameterName) ? newPath : null, f -> null);
        ConfigRelocation.writeConfig(cf, c);
    }

    @Test
    public void externalFiles() throws Exception {
        LocalCopy copy = LocalCopies.create(original, new Options(), null, null);
        // same file name at another location (e.g. models of this computer): the original keeps its path
        Path localModels = root.resolve("localModels");
        write(localModels.resolve("flat.tif"), "same model, local");
        selectFileInLocalCopy(copy, "Flat-field image", localModels.resolve("flat.tif").toString());
        assertEquals(localModels.resolve("flat.tif").toString(), flatField(loadConfig(copy.local)));
        LocalCopies.send(copy, false, null, null);
        assertTrue("path of the original unchanged (stored relative to the dataset folder): " + flatFieldParameterJSON(original), flatFieldParameterJSON(original).startsWith("Flat-field image\":[\"..\\/..\\/calibration\\/flat.tif\"]"));
        assertEquals(flat.toString(), flatField(loadConfig(original)));
        // another file: copied next to the file of the original
        write(localModels.resolve("flat2.tif"), "other model");
        selectFileInLocalCopy(copy, "Flat-field image", localModels.resolve("flat2.tif").toString());
        LocalCopies.send(copy, false, null, null);
        assertEquals(flat.resolveSibling("flat2.tif").toString(), flatField(loadConfig(original)));
        assertEquals("other model", read(flat.resolveSibling("flat2.tif")));
        assertEquals("local copy unchanged", localModels.resolve("flat2.tif").toString(), flatField(loadConfig(copy.local)));
        // already present next to the file of the original: not copied again
        write(localModels.resolve("flat2.tif"), "other model, modified");
        write(localModels.resolve("flat3.tif"), "x");
        selectFileInLocalCopy(copy, "Flat-field image", localModels.resolve("flat3.tif").toString());
        selectFileInLocalCopy(copy, "Flat-field image", localModels.resolve("flat2.tif").toString());
        LocalCopies.send(copy, false, null, null);
        assertEquals("other model", read(flat.resolveSibling("flat2.tif")));
        // folders (e.g. tensorflow models)
        Path model2 = localModels.resolve("model2");
        write(model2.resolve("saved_model.pb"), "pb");
        write(model2.resolve("variables/variables.index"), "index");
        Path model1 = root.resolve("share/DLModels/model1");
        write(model1.resolve("saved_model.pb"), "pb1");
        String mapped = LocalCopies.mapExternalFile(model2.toString(), new String[]{model1.toString()}, null, null);
        assertEquals(root.resolve("share/DLModels/model2").toString(), mapped);
        assertEquals("index", read(root.resolve("share/DLModels/model2/variables/variables.index")));
        assertEquals(model1.toString(), LocalCopies.mapExternalFile(localModels.resolve("model1").toString(), new String[]{model1.toString()}, null, null));
        LocalCopies.discard(copy);
    }

    static String flatFieldParameterJSON(Path datasetDir) throws Exception { // stored form of the parameter (relative path)
        String c = read(datasetDir.resolve("config.json"));
        int i = c.indexOf("Flat-field");
        return i < 0 ? c : c.substring(i, Math.min(c.length(), i + 200));
    }

    @Test
    public void preProcessedLocallyThenUpdated() throws Exception {
        // position pre-processed locally but not sent: updating the local copy reports the local images as conflicts
        LocalCopy copy = LocalCopies.create(original, new Options(false, false), null, null);
        LocalCopies.setPreProcessedLocally(copy.local, "xy01");
        write(copy.local.resolve("Output/xy01/pre_processed/t00000_c00.tif"), "re-pre-processed");
        java.util.List<LocalCopies.Change> changes = LocalCopies.getChanges(copy, true);
        assertEquals(changes.toString(), 1, changes.size());
        assertTrue(changes.get(0).conflict);
        assertTrue(LocalCopies.getChanges(copy, false).stream().noneMatch(c -> c.conflict));
        LocalCopies.discard(copy);
    }

    @Test
    public void moveLocalCopiesToAnotherDisk() throws Exception {
        LocalCopies.COPY_ON_MOVE = true;
        try {
            moveLocalCopies();
        } finally {
            LocalCopies.COPY_ON_MOVE = false;
        }
    }

    @Test
    public void moveLocalCopies() throws Exception {
        LocalCopy copy = LocalCopies.create(original, new Options(), null, null);
        write(copy.local.resolve("Output/xy01/objectbox/data.mdb"), "db-v2"); // not sent
        Path newWD = root.resolve("newLocalWorkingDir");
        java.util.List<String> errors = LocalCopies.moveLocalCopies(newWD, null, null);
        System.setProperty("bacmman." + LocalCopies.LOCAL_WORKING_DIRECTORY, newWD.toString()); // the setting is overridden in tests
        assertTrue(errors.toString(), errors.isEmpty());
        assertFalse("previous folder removed", Files.exists(copy.local));
        LocalCopies.Status s = LocalCopies.getStatus(original);
        assertEquals(State.HERE, s.state);
        assertTrue(s.copy.local.startsWith(newWD));
        assertEquals(s.copy.local.toString(), LocalCopies.readMark(original).localDir);
        assertEquals("db-v2", read(s.copy.local.resolve("Output/xy01/objectbox/data.mdb")));
        Experiment lxp = loadConfig(s.copy.local);
        assertEquals(s.copy.local.resolve("Output").toString(), ConfigRelocation.getOutputDirectory(lxp, false).toString());
        assertEquals("input images at their original location", raw.resolve("img.tif").toString(), inputPath(lxp));
        assertEquals(flat.toString(), flatField(lxp));
        java.util.List<LocalCopies.Change> changes = LocalCopies.getChanges(s.copy, false);
        assertEquals("only the modification made before the move: " + changes, 1, changes.size());
        LocalCopies.send(s.copy, false, null, null);
        assertEquals("db-v2", read(original.resolve("Output/xy01/objectbox/data.mdb")));
        LocalCopies.returnToOriginal(s.copy, false, null, null);
        assertEquals(State.NONE, LocalCopies.getStatus(original).state);
    }

    @Test
    public void inputImagesCopied() throws Exception {
        LocalCopy copy = LocalCopies.create(original, new Options(true, true), null, null);
        Path copiedImage = copy.local.resolve("InputImages/run1/img.tif");
        assertTrue(Files.exists(copiedImage));
        Experiment lxp = loadConfig(copy.local);
        assertEquals(copiedImage.toString(), inputPath(lxp));
        // sending: input images are not sent, the original keeps its input images
        write(copy.local.resolve("Output/xy01/objectbox/data.mdb"), "db-v2");
        LocalCopies.send(copy, false, null, null);
        assertFalse(Files.exists(original.resolve("InputImages")));
        Experiment oxp = loadConfig(original);
        assertEquals(raw.resolve("img.tif").toString(), inputPath(oxp));
        // updating: copied input images are kept
        LocalCopies.update(copy, false, null, null);
        assertTrue(Files.exists(copiedImage));
        assertEquals(copiedImage.toString(), inputPath(loadConfig(copy.local)));
    }

    @Test
    public void forceRelease() throws Exception {
        LocalCopy copy = LocalCopies.create(original, new Options(), null, null);
        System.setProperty("bacmman." + LocalCopies.COMPUTER_ID, "computer-B");
        try {
            LocalCopies.create(original, new Options(), null, null);
            fail("already in use");
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("in use") || e.getMessage().contains("already exists"));
        }
        LocalCopies.forceRelease(original);
        System.setProperty("bacmman." + LocalCopies.COMPUTER_ID, "computer-A");
        assertEquals("the local copy is no longer marked in the original", State.ORPHAN, LocalCopies.getStatus(original).state);
        try {
            LocalCopies.send(copy, false, null, null);
            fail("orphan local copy cannot be sent");
        } catch (IOException e) {
            // expected
        }
        LocalCopies.discard(copy);
        assertFalse(Files.exists(copy.local));
        assertEquals(State.NONE, LocalCopies.getStatus(original).state);
    }
}
