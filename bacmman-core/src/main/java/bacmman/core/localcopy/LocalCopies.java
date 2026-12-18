/*
 * Copyright (C) 2026 Jean Ollion
 *
 * This File is part of BACMMAN
 *
 * BACMMAN is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * BACMMAN is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with BACMMAN.  If not, see <http://www.gnu.org/licenses/>.
 */
package bacmman.core.localcopy;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.parameters.FileChooser;
import bacmman.configuration.parameters.MLModelFileParameter;
import bacmman.core.localcopy.DatasetSync.FileState;
import bacmman.core.localcopy.DatasetSync.Manifest;
import bacmman.core.localcopy.DatasetSync.Plan;
import bacmman.core.localcopy.DatasetSync.Root;
import bacmman.ui.PropertyUtils;
import bacmman.ui.logger.ProgressDisplay;
import bacmman.data_structure.dao.ZarrImageDAO;
import bacmman.utils.JSONUtils;
import bacmman.utils.LockFile;
import bacmman.data_structure.dao.PersistentMasterDAOImpl;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Local copies of datasets: a dataset (the original, e.g. on a network drive) is copied into a local working directory, processed there, and the changes are sent back to the original.
 * <ul>
 *     <li>Exclusive local copy: while it exists, a mark file ({@link #MARK_FILE}) in the original folder records which computer and user hold it: the original is opened read-only elsewhere</li>
 *     <li>Shared local copy: the original is not marked, it can be modified elsewhere meanwhile. Modifications of both sides are reconciled at synchronization (conflicts: one side is chosen)</li>
 *     <li>During a synchronization, the configuration and the positions of both sides are locked (same locks as datasets opened in BACMMAN): it fails if one of them is open elsewhere</li>
 *     <li>Local copies of this computer are listed in a registry ({@link #REGISTRY_FILE}) in the local working directory. Each local copy holds its description ({@link #INFO_FILE}) and the state of the files at the last synchronization ({@link DatasetSync#MANIFEST_FILE})</li>
 *     <li>The configuration of the local copy is relocated (see {@link ConfigRelocation}): input images stay at their original location by default, output folders are local. The configuration of the original keeps its own paths when changes are sent</li>
 * </ul>
 */
public class LocalCopies {
    static final Logger logger = LoggerFactory.getLogger(LocalCopies.class);
    public static final String MARK_FILE = ".bacmman_local_copy.json";
    public static final String INFO_FILE = ".bacmman_local_copy_info.json";
    public static final String REGISTRY_FILE = "local_copies.json";
    public static final String LOCAL_WORKING_DIRECTORY = "local_working_directory"; // property
    public static final String COMPUTER_ID = "computer_id"; // property
    static final String CONFIG_KEY = "#configuration"; // manifest entry of the configuration file
    static final String DATASET_ROOT = "dataset", OUTPUT_ROOT = "output", OUTPUT_IMAGE_ROOT = "outputImages";
    static final String EXTERNAL_OUTPUT = "ExternalOutput", EXTERNAL_OUTPUT_IMAGES = "ExternalOutputImages";

    // ------------------------------------------------------------------ settings

    public static Path getDefaultLocalWorkingDirectory() {
        return Paths.get(System.getProperty("user.home"), "bacmman_local");
    }

    /**
     * @return directory where local copies are created (setting {@link #LOCAL_WORKING_DIRECTORY}, default: {@link #getDefaultLocalWorkingDirectory()})
     */
    public static Path getLocalWorkingDirectory() {
        String p = System.getProperty("bacmman." + LOCAL_WORKING_DIRECTORY, PropertyUtils.get(LOCAL_WORKING_DIRECTORY)); // system property: e.g. tests
        if (p == null || p.isEmpty()) return getDefaultLocalWorkingDirectory();
        return Paths.get(p).toAbsolutePath().normalize();
    }

    public static void setLocalWorkingDirectory(String dir) {
        if (System.getProperty("bacmman." + LOCAL_WORKING_DIRECTORY) != null) { // overridden (e.g. tests): the settings of the user are not modified
            if (dir == null || dir.isEmpty()) System.clearProperty("bacmman." + LOCAL_WORKING_DIRECTORY);
            else System.setProperty("bacmman." + LOCAL_WORKING_DIRECTORY, dir);
            return;
        }
        if (dir == null || dir.isEmpty()) PropertyUtils.remove(LOCAL_WORKING_DIRECTORY);
        else PropertyUtils.set(LOCAL_WORKING_DIRECTORY, dir);
    }

    public static final String COMPUTER_ID_FILE = ".bacmman_computer_id";
    static final Map<Path, String> COMPUTER_IDS = new HashMap<>(); // local working directory -> identifier

    /**
     * @return identifier of this computer: stored in the local working directory (a local disk), so that it identifies the machine where the local copies are, even if the settings are shared by several computers (e.g. home folder on a network drive).
     * Host names are not used: they can be shared by several computers
     */
    public static synchronized String getComputerId() {
        String sys = System.getProperty("bacmman." + COMPUTER_ID); // e.g. tests: simulates another computer
        if (sys != null) return sys;
        return getComputerId(getLocalWorkingDirectory());
    }

    /**
     * @return identifier stored in the local working directory {@param wd}, created if necessary: a new identifier, or for a local working directory that already contains local copies, the identifier of the settings (previous versions)
     */
    static synchronized String getComputerId(Path wd) {
        wd = norm(wd);
        String id = COMPUTER_IDS.get(wd);
        if (id != null) return id;
        Path f = wd.resolve(COMPUTER_ID_FILE);
        id = readComputerId(f);
        if (id == null) {
            String previous = PropertyUtils.get(COMPUTER_ID);
            id = previous != null && !previous.isEmpty() && !readRegistry(wd.resolve(REGISTRY_FILE)).isEmpty() ? previous : java.util.UUID.randomUUID().toString();
            try {
                Files.createDirectories(wd);
                Files.write(f, id.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            } catch (FileAlreadyExistsException e) { // created concurrently
                String other = readComputerId(f);
                if (other != null) id = other;
            } catch (IOException e) {
                logger.error("Could not store the identifier of this computer in the local working directory: {}", wd, e);
            }
        }
        COMPUTER_IDS.put(wd, id);
        return id;
    }

    static String readComputerId(Path f) {
        try {
            if (!Files.exists(f)) return null;
            String id = new String(Files.readAllBytes(f), StandardCharsets.UTF_8).trim();
            return id.isEmpty() ? null : id;
        } catch (IOException e) {
            logger.error("Could not read the identifier of this computer: {}", f, e);
            return null;
        }
    }

    /**
     * Sets the identifier of the local working directory {@param wd} if it has none
     */
    static synchronized void setComputerIdIfAbsent(Path wd, String id) throws IOException {
        Path f = norm(wd).resolve(COMPUTER_ID_FILE);
        if (Files.exists(f)) return;
        Files.createDirectories(f.getParent());
        try {
            Files.write(f, id.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (FileAlreadyExistsException e) {
            return;
        }
        COMPUTER_IDS.remove(norm(wd));
    }

    public static String getComputerName() {
        try {
            return java.net.InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            String n = System.getenv("COMPUTERNAME");
            if (n == null) n = System.getenv("HOSTNAME");
            return n == null ? "unknown computer" : n;
        }
    }

    public static String getUserName() {
        return System.getProperty("user.name", "unknown user");
    }

    static Path norm(Path p) {
        return p.toAbsolutePath().normalize();
    }

    // ------------------------------------------------------------------ mark (in the original folder)

    /**
     * Content of the mark file of an original: who holds the local copy
     */
    public static class Mark {
        public final String computerId, computerName, user, localDir;
        public final long created;
        Mark(String computerId, String computerName, String user, String localDir, long created) {
            this.computerId = computerId;
            this.computerName = computerName;
            this.user = user;
            this.localDir = localDir;
            this.created = created;
        }
        public boolean isThisComputer() {
            return getComputerId().equals(computerId);
        }
        JSONObject toJSON() {
            JSONObject o = new JSONObject();
            o.put("computerId", computerId);
            o.put("computerName", computerName);
            o.put("user", user);
            o.put("localDir", localDir);
            o.put("created", created);
            return o;
        }
        static Mark fromJSON(JSONObject o) {
            return new Mark((String) o.get("computerId"), (String) o.get("computerName"), (String) o.get("user"), (String) o.get("localDir"), o.get("created") instanceof Number ? ((Number) o.get("created")).longValue() : 0);
        }
        public String describe() {
            return "local copy on " + computerName + " by " + user + " since " + formatDate(created);
        }
    }

    public static String formatDate(long time) {
        if (time <= 0) return "never";
        return new java.text.SimpleDateFormat("dd/MM/yyyy HH:mm").format(new Date(time));
    }

    /**
     * @return mark of the original, null if it has none (or if it cannot be read)
     */
    public static Mark readMark(Path originalDir) {
        Path f = originalDir.resolve(MARK_FILE);
        if (!Files.exists(f)) return null;
        try {
            return Mark.fromJSON(JSONUtils.parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)));
        } catch (Exception e) {
            logger.warn("Could not read local copy mark: {}", f, e);
            return new Mark("?", "unknown computer", "unknown user", null, 0); // marked but unreadable: considered in use
        }
    }

    static void writeMark(Path originalDir, Mark mark) throws IOException {
        Path f = originalDir.resolve(MARK_FILE);
        try {
            Files.write(f, mark.toJSON().toJSONString().getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE); // fails if another computer has just created it
        } catch (FileAlreadyExistsException e) {
            Mark other = readMark(originalDir);
            throw new IOException("The dataset is already in use: " + (other == null ? "" : other.describe()));
        }
    }

    /**
     * Removes the mark of the original: the dataset is no longer considered in use by a local copy. The exclusive local copy that held it becomes a shared local copy (see {@link #checkReleased(LocalCopy, Mark)})
     */
    public static void forceRelease(Path originalDir) throws IOException {
        Files.deleteIfExists(originalDir.resolve(MARK_FILE));
    }

    // ------------------------------------------------------------------ local copy description

    public static class Options {
        public boolean copyInputImages = false;
        public boolean copyPreProcessedImages = true;
        public boolean shared = false; // the original is not marked as in use: it can be modified elsewhere
        public Options() {}
        public Options(boolean copyInputImages, boolean copyPreProcessedImages) {
            this.copyInputImages = copyInputImages;
            this.copyPreProcessedImages = copyPreProcessedImages;
        }
        public Options(boolean copyInputImages, boolean copyPreProcessedImages, boolean shared) {
            this(copyInputImages, copyPreProcessedImages);
            this.shared = shared;
        }
    }

    /**
     * Local copy of a dataset, described by a file in its folder
     */
    public static class LocalCopy {
        public final Path original, local;
        public final Options options;
        public long created, lastSent, lastUpdated;
        String computerId; // computer that holds the local copy (null: created by a previous version, considered as this computer)
        final Map<String, String> inputFolders = new LinkedHashMap<>(); // external input image folder (original location) -> copy in the local copy
        final Set<String> localPreProcessed = new TreeSet<>(); // pre-processed images not copied: positions pre-processed in the local copy (their images are stored locally and synchronized)
        String originalImageDirectory; // output folder of pre-processed images of the original (recorded at each synchronization)
        final List<Root> roots = new ArrayList<>(); // recorded at the last synchronization (used without access to the original)
        LocalCopy(Path original, Path local, Options options) {
            this.original = norm(original);
            this.local = norm(local);
            this.options = options;
        }
        public String getName() {
            return original.getFileName().toString();
        }
        public Path getInfoFile() {
            return local.resolve(INFO_FILE);
        }
        public Path getManifestFile() {
            return local.resolve(DatasetSync.MANIFEST_FILE);
        }
        /**
         * @return true if the local copy belongs to this computer (a local working directory may be visible from several computers, e.g. on a network drive)
         */
        public boolean isThisComputer() {
            return computerId == null || computerId.equals(getComputerId());
        }
        public boolean isShared() {
            return options.shared;
        }
        public boolean isOriginalAvailable() {
            return Files.isDirectory(original);
        }
        public long getLastSynchronization() {
            return Math.max(lastSent, lastUpdated);
        }
        JSONObject toJSON() {
            JSONObject o = new JSONObject();
            o.put("original", original.toString());
            o.put("local", local.toString());
            o.put("copyInputImages", options.copyInputImages);
            o.put("copyPreProcessedImages", options.copyPreProcessedImages);
            o.put("shared", options.shared);
            o.put("created", created);
            if (computerId != null) o.put("computerId", computerId);
            o.put("lastSent", lastSent);
            o.put("lastUpdated", lastUpdated);
            o.put("inputFolders", new JSONObject(inputFolders));
            JSONArray lpp = new JSONArray();
            lpp.addAll(localPreProcessed);
            o.put("localPreProcessed", lpp);
            if (originalImageDirectory != null) o.put("originalImageDirectory", originalImageDirectory);
            JSONArray r = new JSONArray();
            for (Root root : roots) {
                JSONObject ro = new JSONObject();
                ro.put("id", root.id);
                ro.put("original", root.original.toString());
                ro.put("local", root.local.toString());
                JSONArray ex = new JSONArray();
                ex.addAll(root.excludedPaths);
                for (String[] p : root.excludedPatterns) ex.add(String.join("/", p));
                ro.put("excluded", ex);
                r.add(ro);
            }
            o.put("roots", r);
            return o;
        }
        static LocalCopy fromJSON(JSONObject o) {
            LocalCopy res = new LocalCopy(Paths.get((String) o.get("original")), Paths.get((String) o.get("local")),
                    new Options(Boolean.TRUE.equals(o.get("copyInputImages")), !Boolean.FALSE.equals(o.get("copyPreProcessedImages")), Boolean.TRUE.equals(o.get("shared"))));
            res.created = getLong(o, "created");
            res.computerId = (String) o.get("computerId");
            res.lastSent = getLong(o, "lastSent");
            res.lastUpdated = getLong(o, "lastUpdated");
            if (o.get("inputFolders") instanceof Map) ((Map<?, ?>) o.get("inputFolders")).forEach((k, v) -> res.inputFolders.put((String) k, (String) v));
            if (o.get("localPreProcessed") instanceof List) for (Object p : (List) o.get("localPreProcessed")) res.localPreProcessed.add((String) p);
            res.originalImageDirectory = (String) o.get("originalImageDirectory");
            if (o.get("roots") instanceof List) {
                for (Object ro : (List) o.get("roots")) {
                    JSONObject r = (JSONObject) ro;
                    Root root = new Root((String) r.get("id"), Paths.get((String) r.get("original")), Paths.get((String) r.get("local")));
                    if (r.get("excluded") instanceof List) for (Object e : (List) r.get("excluded")) root.exclude((String) e);
                    res.roots.add(root);
                }
            }
            return res;
        }
        void save() throws IOException {
            DatasetSync.writeAtomically(getInfoFile(), toJSON().toJSONString());
        }
        @Override
        public String toString() {
            return original + " -> " + local;
        }
    }

    static long getLong(JSONObject o, String key) {
        return o.get(key) instanceof Number ? ((Number) o.get(key)).longValue() : 0;
    }

    public static LocalCopy readLocalCopy(Path localDir) {
        Path f = localDir.resolve(INFO_FILE);
        if (!Files.exists(f)) return null;
        try {
            return LocalCopy.fromJSON(JSONUtils.parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)));
        } catch (Exception e) {
            logger.error("Could not read local copy description: {}", f, e);
            return null;
        }
    }

    // ------------------------------------------------------------------ registry (in the local working directory)

    static Path getRegistryFile() {
        return getLocalWorkingDirectory().resolve(REGISTRY_FILE);
    }

    static synchronized List<String[]> readRegistry() {
        return readRegistry(getRegistryFile());
    }

    static synchronized List<String[]> readRegistry(Path f) {
        List<String[]> res = new ArrayList<>();
        if (!Files.exists(f)) return res;
        try {
            JSONObject o = JSONUtils.parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8));
            if (o.get("copies") instanceof List) {
                for (Object e : (List) o.get("copies")) {
                    JSONObject eo = (JSONObject) e;
                    res.add(new String[]{(String) eo.get("original"), (String) eo.get("local")});
                }
            }
        } catch (Exception e) {
            logger.error("Could not read registry of local copies: {}", f, e);
        }
        return res;
    }

    static synchronized void writeRegistry(List<String[]> entries) throws IOException {
        writeRegistry(entries, getRegistryFile());
    }

    static synchronized void writeRegistry(List<String[]> entries, Path registryFile) throws IOException {
        JSONArray a = new JSONArray();
        for (String[] e : entries) {
            JSONObject eo = new JSONObject();
            eo.put("original", e[0]);
            eo.put("local", e[1]);
            a.add(eo);
        }
        JSONObject o = new JSONObject();
        o.put("copies", a);
        Files.createDirectories(registryFile.getParent());
        DatasetSync.writeAtomically(registryFile, o.toJSONString());
    }

    static synchronized void register(LocalCopy copy) throws IOException {
        List<String[]> entries = readRegistry();
        entries.removeIf(e -> norm(Paths.get(e[0])).equals(copy.original));
        entries.add(new String[]{copy.original.toString(), copy.local.toString()});
        writeRegistry(entries);
    }

    static synchronized void unregister(LocalCopy copy) throws IOException {
        List<String[]> entries = readRegistry();
        entries.removeIf(e -> norm(Paths.get(e[0])).equals(copy.original) && norm(Paths.get(e[1])).equals(copy.local));
        writeRegistry(entries);
    }

    /**
     * @return local copies of this computer (registered and whose description exists)
     */
    public static List<LocalCopy> list() {
        List<LocalCopy> res = new ArrayList<>();
        for (String[] e : readRegistry()) {
            LocalCopy c = readLocalCopy(Paths.get(e[1]));
            if (c != null) res.add(c);
        }
        return res;
    }

    /**
     * @return local copy of this computer for the dataset {@param originalDir}, null if there is none
     */
    public static LocalCopy getLocalCopy(Path originalDir) {
        Path o = norm(originalDir);
        for (String[] e : readRegistry()) {
            if (norm(Paths.get(e[0])).equals(o)) return readLocalCopy(Paths.get(e[1]));
        }
        return null;
    }

    /**
     * @return local copy whose local folder is {@param localDir}, null if it is not a local copy
     */
    public static LocalCopy getLocalCopyByLocalDir(Path localDir) {
        Path l = norm(localDir);
        for (String[] e : readRegistry()) {
            if (norm(Paths.get(e[1])).equals(l)) return readLocalCopy(l);
        }
        return null;
    }

    // ------------------------------------------------------------------ status

    public enum State {
        NONE, // no local copy
        HERE, // local copy on this computer (shared local copy: the mark, if any, is the one of an exclusive local copy of another computer)
        ELSEWHERE // in use by a local copy on another computer (or by another local copy of this computer)
    }

    public static class Status {
        public final State state;
        public final Mark mark;
        public final LocalCopy copy;
        Status(State state, Mark mark, LocalCopy copy) {
            this.state = state;
            this.mark = mark;
            this.copy = copy;
        }
    }

    public static Status getStatus(Path originalDir) {
        Mark mark = readMark(originalDir);
        LocalCopy copy = getLocalCopy(originalDir);
        if (copy != null && !copy.isThisComputer()) copy = null; // registry visible from several computers
        if (copy == null) copy = getMarkedLocalCopy(originalDir, mark);
        if (copy != null) checkReleased(copy, mark);
        return getStatus(mark, copy);
    }

    /**
     * @return true if {@param copy} is exclusive and the original is marked for it (by this computer, at its location)
     */
    static boolean isMarkedFor(LocalCopy copy, Mark mark) {
        return mark != null && mark.isThisComputer() && mark.localDir != null && (norm(Paths.get(mark.localDir)).equals(copy.local) || isMoved(mark));
    }

    /**
     * An exclusive local copy whose original is no longer marked for it (released from another computer with Force Release, possibly held since by another exclusive local copy) becomes a shared local copy:
     * the original may have been modified elsewhere, its changes are merged at synchronization. Nothing is done if the original is not available
     * @return true if the local copy was converted
     */
    static boolean checkReleased(LocalCopy copy, Mark mark) {
        if (copy.isShared() || !copy.isThisComputer() || !copy.isOriginalAvailable() || isMarkedFor(copy, mark)) return false;
        copy.options.shared = true;
        try {
            copy.save();
        } catch (IOException e) {
            logger.error("Could not save local copy: {}", copy.local, e);
        }
        logger.warn("Local copy of {} ({}) was released from another computer: it is now a shared local copy. Changes of both sides are merged at synchronization{}", copy.getName(), copy.local,
                mark == null ? "" : ". The original is held by an exclusive local copy (" + mark.describe() + "): changes cannot be sent until it is returned");
        return true;
    }

    /**
     * @return the local copy of this computer designated by the mark of the original, if it exists, even if it is not registered in the current local working directory (e.g. the local working directory was changed). null otherwise
     */
    static LocalCopy getMarkedLocalCopy(Path originalDir, Mark mark) {
        if (mark == null || !mark.isThisComputer() || mark.localDir == null) return null;
        LocalCopy c = readLocalCopy(Paths.get(mark.localDir));
        if (c == null || !c.original.equals(norm(originalDir))) return null;
        logger.info("Local copy of {} found at {}: not registered in the local working directory {}", originalDir, c.local, getLocalWorkingDirectory());
        return c;
    }

    /**
     * Switches the local copy between shared and exclusive modes (see {@link Options#shared}).
     * Exclusive -> shared: the mark of the original is removed. Shared -> exclusive: the original is marked; refused if it is held by another local copy, or if it has changes that were not retrieved (they would be conflicts when sending)
     */
    public static synchronized void setShared(LocalCopy copy, boolean shared) throws IOException {
        if (copy.isShared() == shared) return;
        if (!copy.isOriginalAvailable()) throw new IOException("The original is not available: " + copy.original);
        Mark m = readMark(copy.original);
        if (shared) {
            if (checkReleased(copy, m)) return; // released from another computer: already shared
            if (isMarkedFor(copy, m)) forceRelease(copy.original);
        } else {
            if (m != null) throw new IOException("The original is already held by an exclusive local copy: " + m.describe());
            if (!getChanges(copy, true).isEmpty()) throw new IOException("The original has changes that are not in the local copy: use Update from Original first");
            writeMark(copy.original, new Mark(getComputerId(), getComputerName(), getUserName(), copy.local.toString(), System.currentTimeMillis()));
        }
        copy.options.shared = shared;
        try {
            copy.save();
        } catch (IOException | RuntimeException e) { // restores the mark
            copy.options.shared = !shared;
            if (shared && isMarkedFor(copy, m)) replaceMark(copy.original, m);
            else if (!shared) forceRelease(copy.original);
            throw e;
        }
    }

    static Status getStatus(Mark mark, LocalCopy copy) {
        if (copy != null && copy.isShared()) return new Status(State.HERE, mark, copy);
        if (copy != null) return new Status(State.HERE, mark, copy); // exclusive: marked for it (otherwise converted to shared, see checkReleased), or original not available
        if (mark != null) return new Status(State.ELSEWHERE, mark, null);
        return new Status(State.NONE, null, null);
    }

    // ------------------------------------------------------------------ conflicts

    /**
     * Thrown when files were modified at the destination since the last synchronization: they would be overwritten (or deleted)
     */
    /**
     * @return true if the local copy designated by the mark of this computer no longer exists at this location (e.g. moved to another local working directory while the original was not available)
     */
    /**
     * Updates the folder recorded in the mark of the original if the local copy was moved while the original was not available
     */
    static void refreshMark(LocalCopy copy) throws IOException {
        if (copy.isShared() || !copy.isOriginalAvailable()) return;
        Mark m = readMark(copy.original);
        if (m == null || !m.isThisComputer() || m.localDir == null || norm(Paths.get(m.localDir)).equals(copy.local)) return;
        if (!isMoved(m)) return; // another local copy of this computer
        replaceMark(copy.original, new Mark(m.computerId, m.computerName, m.user, copy.local.toString(), m.created));
    }

    static void replaceMark(Path originalDir, Mark mark) throws IOException {
        DatasetSync.writeAtomically(originalDir.resolve(MARK_FILE), mark.toJSON().toJSONString());
    }

    static boolean isMoved(Mark mark) {
        return !Files.exists(Paths.get(mark.localDir).resolve(INFO_FILE));
    }

    /**
     * Thrown when a dataset cannot be synchronized because it is open elsewhere (its configuration or a position is locked)
     */
    public static class LockedException extends IOException {
        public final String holder;
        LockedException(String what, String holder) {
            super("The " + what + " is in use" + (holder == null ? " (open in BACMMAN or being processed)" : " by: " + holder) + ". Close it and retry");
            this.holder = holder;
        }
    }

    /**
     * Locks of datasets held during a synchronization: same locks as datasets opened in BACMMAN (configuration and positions, see {@link PersistentMasterDAOImpl#getConfigLockFile(Path)} and {@link PersistentMasterDAOImpl#getPositionLockFile(Path, String)})
     */
    static class DatasetLocks implements AutoCloseable {
        final List<LockFile> locks = new ArrayList<>();
        void lock(Path lockFile, String what) throws LockedException {
            LockFile l = LockFile.tryAcquire(lockFile);
            if (l == null) {
                String holder = LockFile.isHeldByThisProcess(lockFile) ? "this BACMMAN (dataset open or task running)" : LockFile.getHolder(lockFile);
                close();
                throw new LockedException(what, holder);
            }
            locks.add(l);
        }
        void lockConfiguration(Path datasetDir, String what) throws LockedException {
            if (!Files.isDirectory(datasetDir)) return;
            lock(PersistentMasterDAOImpl.getConfigLockFile(datasetDir), what);
        }
        /**
         * Locks the positions of {@param xp} whose folder exists
         */
        void lockPositions(Experiment xp, String what) throws LockedException {
            Path out = ConfigRelocation.getOutputDirectory(xp, false);
            for (String p : xp.getPositionsAsString()) {
                if (Files.isDirectory(out.resolve(p))) lock(PersistentMasterDAOImpl.getPositionLockFile(out, p), what + " (position " + p + ")");
            }
        }
        @Override
        public void close() {
            for (int i = locks.size() - 1; i >= 0; --i) locks.get(i).release();
            locks.clear();
        }
    }

    public static class ConflictException extends IOException {
        public final List<String> conflicts;
        public final boolean toLocal;
        ConflictException(List<String> conflicts, boolean toLocal) {
            super(conflicts.size() + " file(s) modified " + (toLocal ? "in the local copy" : "in the original") + " since the last synchronization would be overwritten");
            this.conflicts = conflicts;
            this.toLocal = toLocal;
        }
    }

    // ------------------------------------------------------------------ operations

    /**
     * @return folder of the local copy of {@param originalDir}: a folder specific to the original (so that datasets with the same name never collide), containing a folder with the name of the dataset (so that the name of the dataset is unchanged)
     */
    public static Path getLocalDir(Path originalDir) {
        return getLocalDir(originalDir, getLocalWorkingDirectory());
    }

    static Path getLocalDir(Path originalDir, Path workingDirectory) {
        Path o = norm(originalDir);
        String hash = String.format("%08x", o.toString().hashCode());
        return norm(workingDirectory).resolve(hash).resolve(o.getFileName().toString());
    }

    // ------------------------------------------------------------------ configuration of the original

    /**
     * Configuration of the original of a local copy, with the paths of the local copy (see {@link #readOriginalConfiguration(LocalCopy)})
     */
    public static class OriginalConfiguration {
        public final LocalCopy copy;
        public final JSONObject stored; // as stored in the original
        public final JSONObject relocated; // with the paths of the local copy
        OriginalConfiguration(LocalCopy copy, JSONObject stored, JSONObject relocated) {
            this.copy = copy;
            this.stored = stored;
            this.relocated = relocated;
        }
        /**
         * @return the configuration of the original with the paths of the local copy, located in the local copy so that paths are resolved in the local copy
         */
        public Experiment getExperiment() {
            return ConfigRelocation.load(relocated, copy.local);
        }
    }

    /**
     * Reads the configuration of the original of {@param copy}, with paths re-written as in the local copy (as an update of the local copy would write it), so that it can be compared with the configuration of the local copy and that parts of it can be copied to it
     */
    public static OriginalConfiguration readOriginalConfiguration(LocalCopy copy) throws IOException {
        if (!copy.isOriginalAvailable()) throw new IOException("The original is not available: " + copy.original);
        Path f = ConfigRelocation.getConfigFile(copy.original);
        if (f == null) throw new IOException("No configuration found in the original: " + copy.original);
        JSONObject stored = ConfigRelocation.readConfig(f);
        List<Root> roots = computeRoots(copy, ConfigRelocation.load(stored, copy.original));
        return new OriginalConfiguration(copy, stored, relocateToLocal(copy, stored, roots));
    }

    /**
     * Writes a configuration with the paths of the local copy (e.g. obtained from {@link #readOriginalConfiguration(LocalCopy)} and modified) to the original of {@param copy}. Paths are re-written for the original, as when the local copy is sent.
     * The configuration of the original is locked while it is written. It is then modified at the original since the last synchronization: it will be synchronized (or be a conflict if the configuration of the local copy was also modified)
     * @param read configuration of the original that was read (see {@link OriginalConfiguration#stored}): if the original was modified since, nothing is written and an IOException is thrown. null: not checked
     * @throws LockedException if the configuration of the original is in use
     */
    public static synchronized void writeOriginalConfiguration(LocalCopy copy, JSONObject relocated, JSONObject read, ProgressDisplay pd) throws IOException {
        if (!copy.isOriginalAvailable()) throw new IOException("The original is not available: " + copy.original);
        try (DatasetLocks locks = new DatasetLocks()) {
            locks.lockConfiguration(copy.original, "original");
            Path f = ConfigRelocation.getConfigFile(copy.original);
            if (f == null) throw new IOException("No configuration found in the original: " + copy.original);
            JSONObject current = ConfigRelocation.readConfig(f);
            if (read != null && !read.equals(current)) throw new IOException("The configuration of the original was modified since it was read: reload it");
            List<Root> roots = computeRoots(copy, ConfigRelocation.load(current, copy.original));
            ConfigRelocation.writeConfig(f, relocateToOriginal(copy, relocated, current, roots, pd, null));
        }
    }

    // ------------------------------------------------------------------ change of local working directory

    /**
     * Moves the local copies of this computer to the local working directory {@param newWorkingDirectory}, then sets it as the local working directory.
     * Local copies that cannot be moved stay in the current local working directory (they are no longer listed)
     * @return errors: one line per local copy that could not be moved
     */
    public static synchronized List<String> moveLocalCopies(Path newWorkingDirectory, ProgressDisplay pd, BooleanSupplier cancel) throws IOException {
        Path oldWD = getLocalWorkingDirectory(), newWD = norm(newWorkingDirectory);
        List<String> errors = new ArrayList<>();
        if (oldWD.equals(newWD)) return errors;
        if (newWD.startsWith(oldWD) || oldWD.startsWith(newWD)) throw new IOException("The new local working directory must not contain the current one or be inside it");
        Files.createDirectories(newWD);
        String oldId = getComputerId(), newId;
        if (System.getProperty("bacmman." + COMPUTER_ID) != null) newId = oldId; // tests
        else {
            setComputerIdIfAbsent(newWD, oldId); // the identifier follows the local copies
            newId = getComputerId(newWD); // differs if the new local working directory already has an identifier
        }
        List<String[]> oldEntries = readRegistry(oldWD.resolve(REGISTRY_FILE));
        List<String[]> newEntries = readRegistry(newWD.resolve(REGISTRY_FILE));
        List<String[]> remaining = new ArrayList<>(oldEntries);
        try {
            for (String[] e : oldEntries) {
                LocalCopy c = readLocalCopy(Paths.get(e[1]));
                if (c == null) { // description not found: entry dropped
                    remaining.remove(e);
                    continue;
                }
                DatasetSync.checkCancel(cancel);
                try {
                    LocalCopy moved = move(c, getLocalDir(c.original, newWD), oldWD, oldId, newId, pd, cancel);
                    newEntries.removeIf(n -> norm(Paths.get(n[0])).equals(moved.original));
                    newEntries.add(new String[]{moved.original.toString(), moved.local.toString()});
                    remaining.remove(e);
                } catch (IOException ex) {
                    logger.error("Could not move local copy {}", c, ex);
                    errors.add(c.getName() + " (" + c.local + "): " + ex.getMessage());
                }
            }
        } finally { // also when stopped: copies already moved are listed in the new directory
            writeRegistry(newEntries, newWD.resolve(REGISTRY_FILE));
            writeRegistry(remaining, oldWD.resolve(REGISTRY_FILE));
            setLocalWorkingDirectory(newWD.toString());
        }
        return errors;
    }

    /**
     * Moves a local copy to {@param newLocal}: on the same disk the folder is renamed, otherwise it is copied then deleted. Paths of the configuration and of the description of the local copy are updated, as well as the mark of the original if it is available (otherwise at the next synchronization)
     */
    /**
     * @param oldId identifier of this computer in the current local working directory, {@param newId} in the new one (see {@link #getComputerId(Path)}): the local copy and the mark of its original are updated
     */
    static LocalCopy move(LocalCopy c, Path newLocal, Path oldWD, String oldId, String newId, ProgressDisplay pd, BooleanSupplier cancel) throws IOException {
        Path oldLocal = c.local;
        newLocal = norm(newLocal);
        if (Files.exists(newLocal)) {
            try (Stream<Path> st = Files.list(newLocal)) {
                if (st.findAny().isPresent()) throw new IOException("Destination is not empty: " + newLocal);
            }
            Files.delete(newLocal);
        }
        Files.createDirectories(newLocal.getParent());
        DatasetSync.message(pd, "Moving local copy of " + c.getName() + " to " + newLocal);
        Manifest manifest = Manifest.read(c.getManifestFile());
        FileState oldConfigState = FileState.ofOrNull(oldLocal.resolve("config.json"));
        boolean renamed;
        try {
            if (COPY_ON_MOVE) throw new IOException("copy forced (tests)");
            Files.move(oldLocal, newLocal, StandardCopyOption.ATOMIC_MOVE);
            renamed = true;
        } catch (IOException e) { // e.g. other disk
            renamed = false;
        }
        Map<Path, FileState[]> copied = new HashMap<>(); // old file -> {old state, new state}
        if (!renamed) {
            Path staging = newLocal.resolveSibling(newLocal.getFileName() + DatasetSync.SYNCING_SUFFIX);
            try {
                if (Files.exists(staging)) DatasetSync.deleteRecursively(staging);
                copyTree(oldLocal, staging, copied, pd, cancel);
                Files.move(staging, newLocal);
            } catch (IOException | RuntimeException e) {
                try {
                    DatasetSync.deleteRecursively(staging);
                } catch (IOException e2) {
                    logger.error("Could not delete partial copy: {}", staging, e2);
                }
                throw e;
            }
        }
        Path nl = newLocal;
        UnaryOperator<Path> map = p -> {
            Path pp = norm(p);
            return pp.startsWith(oldLocal) ? nl.resolve(oldLocal.relativize(pp)) : pp;
        };
        LocalCopy res = new LocalCopy(c.original, newLocal, c.options);
        res.created = c.created;
        res.computerId = newId;
        res.lastSent = c.lastSent;
        res.lastUpdated = c.lastUpdated;
        res.originalImageDirectory = c.originalImageDirectory;
        res.localPreProcessed.addAll(c.localPreProcessed);
        c.inputFolders.forEach((o, l) -> res.inputFolders.put(o, map.apply(Paths.get(l)).toString()));
        for (Root r : c.roots) {
            Root nr = new Root(r.id, r.original, map.apply(r.local));
            for (String e : r.excludedPaths) nr.exclude(e);
            for (String[] e : r.excludedPatterns) nr.exclude(String.join("/", e));
            res.roots.add(nr);
            if (!renamed) { // modification times may differ on the new disk: recorded states of the local files are updated
                for (Map.Entry<String, FileState[]> e : manifest.get(r.id).entrySet()) {
                    FileState[] oldNew = copied.get(r.local.resolve(e.getKey()));
                    if (oldNew != null && e.getValue()[1].equals(oldNew[0])) e.getValue()[1] = oldNew[1];
                }
            }
        }
        // configuration: paths inside the local copy are re-written
        Path cf = newLocal.resolve("config.json");
        if (Files.exists(cf)) {
            JSONObject conf = ConfigRelocation.readConfig(cf);
            JSONObject relocated = ConfigRelocation.relocate(conf, oldLocal, newLocal,
                    (fc, p) -> {
                        Path pp = norm(Paths.get(p));
                        return pp.startsWith(oldLocal) ? map.apply(pp).toString() : null;
                    },
                    f -> {
                        Path pp = norm(Paths.get(f));
                        return pp.startsWith(oldLocal) ? map.apply(pp).toString() : null;
                    });
            ConfigRelocation.writeConfig(cf, relocated);
            FileState[] cs = manifest.get(DATASET_ROOT, CONFIG_KEY);
            if (cs != null && cs[1].equals(oldConfigState)) manifest.set(DATASET_ROOT, CONFIG_KEY, cs[0], FileState.of(cf)); // not modified since the last synchronization: still synchronized
        }
        manifest.write(res.getManifestFile());
        res.save();
        // mark of the original
        if (res.isOriginalAvailable()) {
            Mark m = readMark(res.original);
            if (m != null && oldId.equals(m.computerId) && m.localDir != null && norm(Paths.get(m.localDir)).equals(oldLocal)) replaceMark(res.original, new Mark(newId, m.computerName, m.user, newLocal.toString(), m.created));
        }
        if (!renamed) DatasetSync.deleteRecursively(oldLocal);
        DatasetSync.deleteEmptyParents(oldLocal.getParent(), oldWD);
        return res;
    }

    /**
     * @param path file outside of the synchronized folders, selected in the local copy
     * @param original files selected by the same parameter in the original (null: no such parameter)
     * @return path for the original: file of the original with the same name, otherwise copy of the file next to the first file of the original. null: same path
     */
    static String mapExternalFile(String path, String[] original, ProgressDisplay pd, BooleanSupplier cancel) throws IOException {
        if (original == null) return null;
        Path p = norm(Paths.get(path));
        Path ref = null;
        for (String o : original) {
            if (o == null) continue;
            Path op = norm(Paths.get(o));
            if (op.getFileName() != null && op.getFileName().equals(p.getFileName())) return op.toString(); // same model: location of the original kept
            if (ref == null) ref = op;
        }
        if (ref == null || ref.getParent() == null) return null; // no file in the original: same path
        Path dest = ref.getParent().resolve(p.getFileName());
        if (dest.equals(p) || Files.exists(dest)) return dest.toString();
        if (!Files.exists(p)) {
            logger.warn("File selected in the local copy not found: {}: not copied to the original", p);
            return null;
        }
        DatasetSync.message(pd, "Copying " + p.getFileName() + " to " + dest.getParent());
        Path staging = dest.resolveSibling(dest.getFileName() + DatasetSync.SYNCING_SUFFIX);
        try {
            if (Files.exists(staging)) DatasetSync.deleteRecursively(staging);
            Files.createDirectories(dest.getParent());
            if (Files.isDirectory(p)) copyTree(p, staging, new HashMap<>(), pd, cancel);
            else {
                DatasetSync.checkCancel(cancel);
                DatasetSync.Progress progress = new DatasetSync.Progress(pd, Files.size(p));
                DatasetSync.copyFile(p, staging, progress, "Copying " + p.getFileName(), cancel);
                progress.clearText();
            }
            Files.move(staging, dest);
        } catch (IOException | RuntimeException e) {
            try {
                DatasetSync.deleteRecursively(staging);
            } catch (IOException e2) {
                logger.error("Could not delete partial copy: {}", staging, e2);
            }
            throw e;
        }
        return dest.toString();
    }

    static boolean COPY_ON_MOVE = false; // tests: simulates a move to another disk

    static void copyTree(Path src, Path dst, Map<Path, FileState[]> copied, ProgressDisplay pd, BooleanSupplier cancel) throws IOException {
        List<Path> files;
        try (Stream<Path> st = Files.walk(src)) {
            files = st.filter(Files::isRegularFile).collect(Collectors.toList());
        }
        long total = 0;
        for (Path f : files) total += Files.size(f) + DatasetSync.FILE_WORK;
        DatasetSync.Progress progress = new DatasetSync.Progress(pd, total);
        Files.createDirectories(dst);
        try {
            for (Path f : files) {
                DatasetSync.checkCancel(cancel);
                Path r = src.relativize(f), d = dst.resolve(r);
                Files.createDirectories(d.getParent());
                FileState before = FileState.of(f);
                String text = "Copying " + r.toString().replace('\\', '/');
                progress.text(text, false);
                long c = DatasetSync.copyFile(f, d, progress, text, cancel);
                progress.add(DatasetSync.FILE_WORK + before.size - c);
                copied.put(f, new FileState[]{before, FileState.of(d)}); // the staging folder is renamed afterwards: modification times are kept
            }
        } finally {
            progress.clearText();
        }
    }

    // ------------------------------------------------------------------ pre-processed images of positions (when they are not copied)

    /**
     * When pre-processed images are not copied to the local copy, they are read from the original, except for positions pre-processed in the local copy: their images are written to (and read from) the local copy, and synchronized with the other files
     * @param datasetDir folder of a dataset
     * @return folder from which the pre-processed images of {@param position} are read if it is not the output image folder of the configuration (local copy: original output image folder), null otherwise
     */
    public static String getPreProcessedImageDirectory(Path datasetDir, String position) {
        if (datasetDir == null || !Files.exists(datasetDir.resolve(INFO_FILE))) return null;
        LocalCopy copy = readLocalCopy(datasetDir);
        if (copy == null || copy.options.copyPreProcessedImages || copy.originalImageDirectory == null || copy.localPreProcessed.contains(position)) return null;
        return copy.originalImageDirectory;
    }

    /**
     * Called before {@param position} is pre-processed: if the dataset is a local copy whose pre-processed images are read from the original, the images of the position are from now on stored in the local copy
     * @return true if the folder of the pre-processed images of the position has changed (image access of the position must be re-created)
     */
    public static synchronized boolean setPreProcessedLocally(Path datasetDir, String position) throws IOException {
        if (datasetDir == null || !Files.exists(datasetDir.resolve(INFO_FILE))) return false;
        LocalCopy copy = readLocalCopy(datasetDir);
        if (copy == null || copy.options.copyPreProcessedImages || copy.localPreProcessed.contains(position)) return false;
        copy.localPreProcessed.add(position);
        copy.save();
        logger.info("local copy {}: pre-processed images of position {} are now stored in the local copy", copy.getName(), position);
        return copy.originalImageDirectory != null;
    }

    /**
     * Location of pre-processed images: root and path of the output image folder within the root
     */
    static class ImageLocation {
        Root root;
        String prefix;
        String preProcessed(String position) {
            return (prefix.isEmpty() ? "" : prefix + "/") + position + "/pre_processed";
        }
        /** paths of the pre-processed images of a position: the TIFF folder and the Zarr store ({@link ZarrImageDAO#STORE_DIR_NAME}) */
        List<String> preProcessedAll(String position) {
            String base = prefix.isEmpty() ? "" : prefix + "/";
            return Arrays.asList(base + position + "/pre_processed", base + position + "/" + ZarrImageDAO.STORE_DIR_NAME);
        }
    }

    /**
     * Records the state of the pre-processed images of the original for positions pre-processed in the local copy, that are not yet synchronized: the next synchronization replaces them (or reports a conflict when updating the local copy) instead of reporting all of them as conflicts
     */
    static void recordOriginalPreProcessedImages(LocalCopy copy, ImageLocation loc, Manifest manifest) throws IOException {
        if (copy.options.copyPreProcessedImages || loc == null) return;
        Map<String, FileState[]> m = manifest.get(loc.root.id);
        for (String p : copy.localPreProcessed) {
            for (String prefix : loc.preProcessedAll(p)) { // TIFF folder and Zarr store, recorded independently
                if (m.keySet().stream().anyMatch(k -> k.startsWith(prefix + "/"))) continue; // already synchronized
                Path dir = loc.root.original.resolve(prefix);
                if (!Files.isDirectory(dir)) continue;
                try (Stream<Path> files = Files.walk(dir)) {
                    for (Path f : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                        String rel = rel(loc.root.original, f);
                        if (loc.root.isExcluded(rel, false)) continue;
                        m.put(rel, new FileState[]{DatasetSync.FileState.of(f), FileState.ABSENT});
                    }
                }
            }
        }
    }

    /**
     * Creates the local copy of the dataset {@param originalDir}: the original is marked as in use (exclusive local copy, see {@link Options#shared}), then the files are copied.
     * If the copy fails or is cancelled, the local copy exists (it can be updated from the original again, or discarded)
     */
    public static LocalCopy create(Path originalDir, Options options, ProgressDisplay pd, BooleanSupplier cancel) throws IOException {
        Path orig = norm(originalDir);
        Status s = getStatus(orig);
        if (s.state == State.HERE) throw new IOException("A local copy of this dataset already exists on this computer: " + s.copy.local);
        if (s.state == State.ELSEWHERE && !options.shared) throw new IOException("The dataset is already in use: " + s.mark.describe());
        if (ConfigRelocation.getConfigFile(orig) == null) throw new IOException("No dataset configuration found in: " + orig);
        Path local = getLocalDir(orig);
        if (Files.exists(local)) {
            try (Stream<Path> st = Files.list(local)) {
                if (st.findAny().isPresent()) throw new IOException("Folder of the local copy is not empty: " + local);
            }
        }
        Files.createDirectories(local);
        LocalCopy copy = new LocalCopy(orig, local, options);
        copy.created = System.currentTimeMillis();
        copy.computerId = getComputerId();
        if (!options.shared) writeMark(orig, new Mark(getComputerId(), getComputerName(), getUserName(), local.toString(), copy.created));
        try {
            copy.save();
            register(copy);
        } catch (IOException | RuntimeException e) {
            if (!options.shared) forceRelease(orig);
            throw e;
        }
        update(copy, true, pd, cancel);
        return copy;
    }

    /**
     * Copies the changes of the original into the local copy (the local copy becomes identical to the original)
     * @param force if false and files of the local copy were modified since the last synchronization, a {@link ConflictException} is thrown and nothing is done
     */
    public static void update(LocalCopy copy, boolean force, ProgressDisplay pd, BooleanSupplier cancel) throws IOException {
        update(copy, force, null, pd, cancel);
    }

    /**
     * @param selection changes to apply (see {@link #getChanges(LocalCopy, boolean)}), null: all changes
     */
    public static void update(LocalCopy copy, boolean force, Selection selection, ProgressDisplay pd, BooleanSupplier cancel) throws IOException {
        checkOwnership(copy, false);
        sync(copy, true, force, selection, pd, cancel);
    }

    /**
     * Sends the changes of the local copy to the original (the original becomes identical to the local copy; its configuration keeps its own paths)
     * @param force if false and files of the original were modified since the last synchronization, a {@link ConflictException} is thrown and nothing is done
     */
    public static void send(LocalCopy copy, boolean force, ProgressDisplay pd, BooleanSupplier cancel) throws IOException {
        send(copy, force, null, pd, cancel);
    }

    /**
     * @param selection changes to send (see {@link #getChanges(LocalCopy, boolean)}), null: all changes
     */
    public static void send(LocalCopy copy, boolean force, Selection selection, ProgressDisplay pd, BooleanSupplier cancel) throws IOException {
        checkOwnership(copy);
        sync(copy, false, force, selection, pd, cancel);
    }

    // ------------------------------------------------------------------ changes

    /**
     * A file to be copied or deleted by a synchronization
     */
    public static class Change implements Comparable<Change> {
        public enum Kind {NEW, MODIFIED, DELETED, MIXED}
        public final String root, path; // path relative to the root ({@link #CONFIG_KEY} for the configuration; folder for a group of files)
        public final Kind kind;
        public final long size; // bytes to copy
        public final boolean conflict; // modified at the destination since the last synchronization: overwritten (or deleted). Group: at least one file
        public final List<Change> files; // group of files (pre-processed images of a position), selected together. Empty for a single file
        Change(String root, String path, Kind kind, long size, boolean conflict) {
            this.root = root;
            this.path = path;
            this.kind = kind;
            this.size = size;
            this.conflict = conflict;
            this.files = Collections.emptyList();
        }
        Change(String root, String folder, List<Change> files) { // group
            this.root = root;
            this.path = folder;
            this.files = Collections.unmodifiableList(new ArrayList<>(files));
            Set<Kind> kinds = files.stream().map(c -> c.kind).collect(Collectors.toSet());
            this.kind = kinds.size() == 1 ? kinds.iterator().next() : Kind.MIXED;
            this.size = files.stream().mapToLong(c -> c.size).sum();
            this.conflict = files.stream().anyMatch(c -> c.conflict);
        }
        public boolean isGroup() {
            return !files.isEmpty();
        }
        public String getKey() {
            return root + "|" + path;
        }
        /**
         * @return position of a group of pre-processed images, null otherwise
         */
        public String getPosition() {
            if (!isGroup()) return null;
            String[] seg = path.split("/");
            return seg.length >= 2 ? seg[seg.length - 2] : path;
        }
        public boolean isConfiguration() {
            return DATASET_ROOT.equals(root) && CONFIG_KEY.equals(path);
        }
        /**
         * @return path for display: relative to the dataset folder, or to the external output folder
         */
        public String getDisplayPath() {
            if (isConfiguration()) return "Configuration (config.json)";
            if (isGroup()) return "Pre-processed images of position " + getPosition() + " (" + files.size() + " file" + (files.size() > 1 ? "s" : "") + ")";
            switch (root) {
                case DATASET_ROOT: return path;
                case OUTPUT_ROOT: return "[output folder]/" + path;
                case OUTPUT_IMAGE_ROOT: return "[output image folder]/" + path;
                default: return root + "/" + path;
            }
        }
        @Override
        public int compareTo(Change o) {
            if (isConfiguration() != o.isConfiguration()) return isConfiguration() ? -1 : 1;
            int c = root.compareTo(o.root);
            return c != 0 ? c : path.compareTo(o.path);
        }
        @Override
        public String toString() {
            return kind + " " + getDisplayPath() + (conflict ? " (conflict)" : "");
        }
    }

    /**
     * @return folder of pre-processed images containing the file {@param path} ({@code ...<position>/pre_processed} or
     * {@code ...<position>/pre_processed.zarr}), null if it is not a pre-processed image
     */
    static String getPreProcessedFolder(String path) {
        String[] seg = path.split("/");
        for (int i = seg.length - 2; i >= 1; --i) {
            if (seg[i].equals("pre_processed") || seg[i].equals(ZarrImageDAO.STORE_DIR_NAME)) return String.join("/", Arrays.copyOfRange(seg, 0, i + 1));
        }
        return null;
    }

    /**
     * Changes to apply by a synchronization: selected files, and conflicts the user accepted to overwrite
     */
    public static class Selection {
        final Set<String> files = new HashSet<>(), acceptedConflicts = new HashSet<>();
        public static Selection of(Collection<Change> selected) {
            Selection s = new Selection();
            for (Change c : selected) {
                for (Change f : c.isGroup() ? c.files : Collections.singletonList(c)) {
                    s.files.add(f.getKey());
                    if (f.conflict) s.acceptedConflicts.add(f.getKey());
                }
            }
            return s;
        }
        boolean contains(String root, String path) {
            return files.contains(root + "|" + path);
        }
    }

    /**
     * @param toLocal true: changes of the original to copy to the local copy, false: changes of the local copy to send to the original
     * @return files that a synchronization would copy or delete, sorted (configuration first)
     */
    public static List<Change> getChanges(LocalCopy copy, boolean toLocal) throws IOException {
        return getChanges(copy, toLocal, null);
    }

    /**
     * @param pd displays the progress of the listing of files (can be null)
     */
    public static List<Change> getChanges(LocalCopy copy, boolean toLocal, ProgressDisplay pd) throws IOException {
        checkOwnership(copy, !toLocal);
        DatasetSync.Progress progress = new DatasetSync.Progress(pd, 0);
        try {
            return prepare(copy, toLocal, progress).getChanges();
        } finally {
            progress.clearText();
        }
    }

    /**
     * Sends the changes, then releases the original and removes the local copy
     */
    public static void returnToOriginal(LocalCopy copy, boolean force, ProgressDisplay pd, BooleanSupplier cancel) throws IOException {
        send(copy, force, pd, cancel);
        release(copy, true);
    }

    /**
     * Removes the local copy without sending its changes, and releases the original if it is marked for this local copy
     */
    public static void discard(LocalCopy copy) throws IOException {
        release(copy, true);
    }

    static Mark readMarkIfAvailable(LocalCopy copy) {
        return copy.isOriginalAvailable() ? readMark(copy.original) : null;
    }

    /**
     * @param releaseMark if true, the mark of the original is removed if it is the one of this local copy (never the mark of another local copy)
     */
    static void release(LocalCopy copy, boolean releaseMark) throws IOException {
        if (releaseMark && !copy.isShared() && isMarkedFor(copy, readMarkIfAvailable(copy))) forceRelease(copy.original);
        unregister(copy);
        DatasetSync.deleteRecursively(copy.local);
        DatasetSync.deleteEmptyParents(copy.local.getParent(), getLocalWorkingDirectory());
    }

    static void checkOwnership(LocalCopy copy) throws IOException {
        checkOwnership(copy, true);
    }

    /**
     * @param sending true if the original is to be modified. A shared local copy cannot modify an original held by an exclusive local copy
     */
    static void checkOwnership(LocalCopy copy, boolean sending) throws IOException {
        if (!copy.isOriginalAvailable()) throw new IOException("The original is not available: " + copy.original);
        if (!copy.isThisComputer()) throw new IOException("This local copy belongs to another computer: " + copy.local);
        Mark m = readMark(copy.original);
        checkReleased(copy, m); // exclusive local copy released from another computer: becomes shared
        if (copy.isShared()) {
            if (sending && m != null) throw new IOException("The original is held by an exclusive local copy (" + m.describe() + "): changes cannot be sent until it is returned");
        } else if (!isMarkedFor(copy, m)) throw new IOException("The original is in use by another local copy" + (m == null ? "" : ": " + m.describe()));
    }

    /**
     * @return true if files of the local copy (or its configuration) were modified since the last synchronization. The original is not accessed
     */
    public static boolean hasUnsentChanges(LocalCopy copy) {
        Manifest m = Manifest.read(copy.getManifestFile());
        if (copy.roots.isEmpty()) return true; // never synchronized
        try {
            for (Root r : copy.roots) {
                Map<String, FileState> local = DatasetSync.scan(r, false);
                Map<String, FileState[]> base = m.get(r.id);
                for (Map.Entry<String, FileState> e : local.entrySet()) {
                    FileState[] b = base.get(e.getKey());
                    if (b == null || !b[1].equals(e.getValue())) {
                        logger.debug("unsent change in local copy: {} (root: {})", e.getKey(), r.id);
                        return true;
                    }
                }
                for (String f : base.keySet()) {
                    if (!f.equals(CONFIG_KEY) && !local.containsKey(f)) {
                        logger.debug("file deleted in local copy: {} (root: {})", f, r.id);
                        return true;
                    }
                }
            }
            FileState[] c = m.get(DATASET_ROOT, CONFIG_KEY);
            Path cf = ConfigRelocation.getConfigFile(copy.local);
            boolean configChanged = c == null || cf == null || !c[1].equals(FileState.ofOrNull(cf));
            if (configChanged) logger.debug("configuration of local copy modified");
            return configChanged;
        } catch (IOException e) {
            logger.debug("Error checking changes of local copy: {}", copy, e);
            return true;
        }
    }

    // ------------------------------------------------------------------ synchronization

    static boolean isInside(Path p, Path dir) {
        return norm(p).startsWith(norm(dir));
    }

    static String rel(Path dir, Path p) {
        return norm(dir).relativize(norm(p)).toString().replace('\\', '/');
    }

    /**
     * Folders synchronized for the configuration {@param xp} of the original, and their exclusions
     */
    static List<Root> computeRoots(LocalCopy copy, Experiment xp) {
        return computeRoots(copy, xp, null);
    }

    /**
     * @param imageLocation if not null: set to the location of pre-processed images
     */
    static List<Root> computeRoots(LocalCopy copy, Experiment xp, ImageLocation imageLocation) {
        Path orig = copy.original;
        Path out = ConfigRelocation.getOutputDirectory(xp, false), images = ConfigRelocation.getOutputDirectory(xp, true);
        Root dataset = new Root(DATASET_ROOT, orig, copy.local);
        Path config = ConfigRelocation.getConfigFile(orig);
        if (config != null) dataset.exclude(rel(orig, config)); // re-written, not copied
        dataset.exclude("config.json"); // configuration of the local copy
        List<Root> roots = new ArrayList<>();
        roots.add(dataset);
        if (!copy.options.copyInputImages) { // input images located in the dataset folder stay at the original
            for (String p : ConfigRelocation.getInputPaths(xp)) {
                if (isInside(Paths.get(p), orig)) dataset.exclude(rel(orig, Paths.get(p)));
            }
        }
        for (String localFolder : copy.inputFolders.values()) { // copies of external input images: only in the local copy
            if (isInside(Paths.get(localFolder), copy.local)) dataset.exclude(rel(copy.local, Paths.get(localFolder)));
        }
        Root outRoot = dataset;
        if (!isInside(out, orig)) {
            outRoot = new Root(OUTPUT_ROOT, out, copy.local.resolve(EXTERNAL_OUTPUT));
            roots.add(outRoot);
        }
        String outPrefix = outRoot == dataset ? rel(orig, out) : "";
        ImageLocation loc = imageLocation == null ? new ImageLocation() : imageLocation;
        if (images.equals(out)) {
            loc.root = outRoot;
            loc.prefix = outPrefix;
        } else if (isInside(images, orig)) {
            loc.root = dataset;
            loc.prefix = rel(orig, images);
        } else {
            loc.root = new Root(OUTPUT_IMAGE_ROOT, images, copy.local.resolve(EXTERNAL_OUTPUT_IMAGES));
            loc.prefix = "";
            roots.add(loc.root);
        }
        if (!copy.options.copyPreProcessedImages) { // pre-processed images are read from the original, except for positions pre-processed in the local copy
            for (String p : xp.getPositionsAsString()) {
                if (!copy.localPreProcessed.contains(p)) for (String pp : loc.preProcessedAll(p)) loc.root.exclude(pp);
            }
        }
        if (isInside(images, orig) && !images.equals(out) && isInside(out, images)) logger.warn("Output folder inside the image output folder: not supported by local copies");
        return roots;
    }

    /**
     * @return path in the other location if {@param path} is in a synchronized folder (and not excluded), null otherwise
     */
    static String mapPath(List<Root> roots, String path, boolean toLocal) {
        Path p;
        try {
            p = norm(Paths.get(path));
        } catch (InvalidPathException e) {
            return null;
        }
        Root best = null;
        for (Root r : roots) { // deepest root first (e.g. external output inside... ): longest matching root
            Path from = r.get(toLocal); // to local: from the original
            if (p.startsWith(from) && (best == null || from.getNameCount() > best.get(toLocal).getNameCount())) best = r;
        }
        if (best == null) return null;
        Path from = best.get(toLocal), to = best.get(!toLocal);
        String r = rel(from, p);
        if (!r.isEmpty()) {
            String[] seg = r.split("/");
            for (int i = 1; i <= seg.length; ++i) { // excluded parent: not copied
                if (best.isExcluded(String.join("/", Arrays.copyOfRange(seg, 0, i)), i < seg.length)) return null;
            }
        }
        return r.isEmpty() ? to.toString() : to.resolve(r).toString();
    }

    /**
     * State of a synchronization before files are copied
     */
    static class SyncContext {
        final LocalCopy copy;
        final boolean toLocal;
        Path origConfigFile, localConfigFile;
        JSONObject origConfig, localConfig;
        Experiment origXP;
        List<Root> roots;
        Manifest manifest;
        final List<Plan> plans = new ArrayList<>();
        boolean configChanged, configModified; // configuration modified at the source / at the destination since the last synchronization
        SyncContext(LocalCopy copy, boolean toLocal) {
            this.copy = copy;
            this.toLocal = toLocal;
        }
        /**
         * Pre-processed images of a position ({@code <position>/pre_processed/...} or {@code <position>/pre_processed.zarr/...})
         * are grouped in a single change (one group per folder)
         */
        static List<Change> groupPreProcessedImages(List<Change> changes) {
            List<Change> res = new ArrayList<>();
            Map<String, List<Change>> groups = new LinkedHashMap<>(); // root|folder -> images
            for (Change c : changes) {
                String folder = c.isConfiguration() ? null : getPreProcessedFolder(c.path);
                if (folder == null) res.add(c);
                else groups.computeIfAbsent(c.root + "|" + folder, k -> new ArrayList<>()).add(c);
            }
            for (Map.Entry<String, List<Change>> e : groups.entrySet()) {
                int i = e.getKey().indexOf('|');
                res.add(new Change(e.getKey().substring(0, i), e.getKey().substring(i + 1), e.getValue()));
            }
            return res;
        }

        List<Change> getChanges() {
            List<Change> res = new ArrayList<>();
            if (configChanged || configModified) res.add(new Change(DATASET_ROOT, CONFIG_KEY, Change.Kind.MODIFIED, 0, configModified));
            for (Plan p : plans) {
                Set<String> conflicts = new HashSet<>(p.conflicts);
                for (String f : p.copies) res.add(new Change(p.root.id, f, p.destination.containsKey(f) ? Change.Kind.MODIFIED : Change.Kind.NEW, p.source.get(f).size, conflicts.contains(f)));
                for (String f : p.deletions) res.add(new Change(p.root.id, f, Change.Kind.DELETED, 0, conflicts.contains(f)));
            }
            res = groupPreProcessedImages(res);
            Collections.sort(res);
            return res;
        }
    }

    static SyncContext prepare(LocalCopy copy, boolean toLocal) throws IOException {
        return prepare(copy, toLocal, null);
    }

    static SyncContext prepare(LocalCopy copy, boolean toLocal, DatasetSync.Progress progress) throws IOException {
        SyncContext ctx = new SyncContext(copy, toLocal);
        ctx.origConfigFile = ConfigRelocation.getConfigFile(copy.original);
        if (ctx.origConfigFile == null) throw new IOException("No configuration found in the original: " + copy.original);
        ctx.origConfig = ConfigRelocation.readConfig(ctx.origConfigFile);
        ctx.origXP = ConfigRelocation.load(ctx.origConfig, copy.original);
        ctx.localConfigFile = copy.local.resolve("config.json");
        if (!toLocal) {
            if (!Files.exists(ctx.localConfigFile)) throw new IOException("No configuration in the local copy: " + ctx.localConfigFile);
            ctx.localConfig = ConfigRelocation.readConfig(ctx.localConfigFile);
        }
        LocalCopy current = readLocalCopy(copy.local); // positions pre-processed locally may have been added since the copy object was read
        if (current != null) {
            copy.localPreProcessed.clear();
            copy.localPreProcessed.addAll(current.localPreProcessed);
        }
        ImageLocation loc = new ImageLocation();
        ctx.roots = computeRoots(copy, ctx.origXP, loc);
        copy.originalImageDirectory = ConfigRelocation.getOutputDirectory(ctx.origXP, true).toString();
        for (Root r : ctx.roots) { // restore consistency after an interrupted synchronization
            DatasetSync.recover(r.original);
            DatasetSync.recover(r.local);
        }
        ctx.manifest = Manifest.read(copy.getManifestFile());
        recordOriginalPreProcessedImages(copy, loc, ctx.manifest);
        for (Root r : ctx.roots) ctx.plans.add(DatasetSync.plan(r, toLocal, ctx.manifest, progress, copy.isShared())); // shared: changes of both sides are merged
        // configuration
        FileState[] configBase = ctx.manifest.get(DATASET_ROOT, CONFIG_KEY);
        FileState srcConfig = FileState.ofOrNull(toLocal ? ctx.origConfigFile : ctx.localConfigFile);
        FileState destConfig = FileState.ofOrNull(toLocal ? ctx.localConfigFile : ctx.origConfigFile);
        ctx.configModified = configBase == null ? (toLocal && destConfig != null) : !configBase[toLocal ? 1 : 0].equals(destConfig);
        ctx.configChanged = configBase == null || !configBase[toLocal ? 0 : 1].equals(srcConfig);
        if (copy.isShared() && !ctx.configChanged) ctx.configModified = false; // modified only at the destination: kept (it is synchronized in the other direction)
        return ctx;
    }

    /**
     * @param selection changes to apply, null: all changes. Unselected files are left as they are, and remain to be synchronized
     * @param force if false and files to overwrite were modified at the destination since the last synchronization (except conflicts accepted in {@param selection}), a {@link ConflictException} is thrown and nothing is done
     */
    static synchronized void sync(LocalCopy copy, boolean toLocal, boolean force, Selection selection, ProgressDisplay pd, BooleanSupplier cancel) throws IOException {
        DatasetSync.message(pd, (toLocal ? "Updating local copy of " : "Sending local copy to original: ") + copy.getName());
        refreshMark(copy);
        DatasetSync.Progress progress = new DatasetSync.Progress(pd, 0);
        try (DatasetLocks locks = new DatasetLocks()) {
            progress.text("Locking datasets", true);
            locks.lockConfiguration(copy.original, "original");
            locks.lockConfiguration(copy.local, "local copy");
            doSync(copy, toLocal, force, selection, progress, cancel, locks);
        } finally {
            progress.clearText();
        }
        if (pd != null) pd.setProgress(100);
        DatasetSync.message(pd, (toLocal ? "Local copy updated: " : "Local copy sent to original: ") + copy.getName());
    }

    private static void doSync(LocalCopy copy, boolean toLocal, boolean force, Selection selection, DatasetSync.Progress progress, BooleanSupplier cancel, DatasetLocks locks) throws IOException {
        ProgressDisplay pd = progress.pd;
        // positions of both sides are locked before files are listed
        Path origConfFile = ConfigRelocation.getConfigFile(copy.original);
        if (origConfFile == null) throw new IOException("No configuration found in the original: " + copy.original);
        locks.lockPositions(ConfigRelocation.load(ConfigRelocation.readConfig(origConfFile), copy.original), "original");
        Path localConf = copy.local.resolve("config.json");
        if (Files.exists(localConf)) locks.lockPositions(ConfigRelocation.load(ConfigRelocation.readConfig(localConf), copy.local), "local copy");
        SyncContext ctx = prepare(copy, toLocal, progress);
        Path origConfigFile = ctx.origConfigFile, localConfigFile = ctx.localConfigFile;
        JSONObject origConfig = ctx.origConfig, localConfig = ctx.localConfig;
        Experiment origXP = ctx.origXP;
        List<Root> roots = ctx.roots;
        Manifest manifest = ctx.manifest;
        List<Plan> plans = ctx.plans;
        boolean configModified = ctx.configModified;
        // configuration is written unless it has changes that were not selected
        boolean writeConfig = selection == null || selection.contains(DATASET_ROOT, CONFIG_KEY) || !(ctx.configChanged || configModified);
        if (copy.isShared() && !ctx.configChanged) writeConfig = false; // shared: configuration not modified at the source, the destination keeps its own
        if (selection != null) {
            for (Plan p : plans) p.retain(f -> selection.contains(p.root.id, f));
            if (!selection.contains(DATASET_ROOT, CONFIG_KEY)) configModified = false;
        }
        List<String> conflicts = new ArrayList<>();
        for (Plan p : plans) {
            for (String c : p.conflicts) {
                if (selection != null && selection.acceptedConflicts.contains(p.root.id + "|" + c)) continue;
                conflicts.add(p.root.id.equals(DATASET_ROOT) ? c : p.root.id + ": " + c);
            }
        }
        if (configModified && (selection == null || !selection.acceptedConflicts.contains(DATASET_ROOT + "|" + CONFIG_KEY))) conflicts.add(0, "configuration");
        if (!conflicts.isEmpty() && !force) throw new ConflictException(conflicts, toLocal);
        DatasetSync.checkFreeSpace(plans);
        progress.addTotal(plans.stream().mapToLong(Plan::getWork).sum());
        try {
            // input images copied into the local copy (option)
            if (toLocal && copy.options.copyInputImages) copyExternalInputImages(copy, origXP, roots, progress, cancel);
            for (Plan p : plans) DatasetSync.execute(p, manifest, progress, cancel);
            // configuration
            if (writeConfig) {
                if (toLocal) ConfigRelocation.writeConfig(localConfigFile, relocateToLocal(copy, origConfig, roots));
                else ConfigRelocation.writeConfig(origConfigFile, relocateToOriginal(copy, localConfig, origConfig, roots, pd, cancel));
                manifest.set(DATASET_ROOT, CONFIG_KEY, FileState.ofOrNull(origConfigFile), FileState.ofOrNull(localConfigFile));
            }
            if (toLocal) copy.lastUpdated = System.currentTimeMillis();
            else copy.lastSent = System.currentTimeMillis();
        } finally {
            manifest.write(copy.getManifestFile());
            copy.roots.clear();
            copy.roots.addAll(roots);
            copy.save();
        }
    }

    static JSONObject relocateToLocal(LocalCopy copy, JSONObject origConfig, List<Root> roots) {
        BiFunction<FileChooser, String, String> fileMapping = (fc, path) -> {
            return mapPath(roots, path, true);
        };
        UnaryOperator<String> folderMapping = f -> {
            String folder = norm(Paths.get(f)).toString(); // paths of input images may be not normalized
            String copied = copy.inputFolders.get(folder);
            if (copied != null) return copied;
            if (!copy.options.copyInputImages) return null;
            return mapPath(roots, folder, true);
        };
        JSONObject res = ConfigRelocation.relocate(origConfig, copy.original, copy.local, fileMapping, folderMapping);
        return res;
    }

    static JSONObject relocateToOriginal(LocalCopy copy, JSONObject localConfig, JSONObject origConfig, List<Root> roots) throws IOException {
        return relocateToOriginal(copy, localConfig, origConfig, roots, null, null);
    }

    /**
     * Files located outside of the synchronized folders (e.g. deep-learning models) are matched with the same parameter of the configuration of the original:
     * if the file (or folder) has the same name, the path of the original is kept (same model at another location, e.g. a folder of models of this computer).
     * Otherwise, the file is copied next to the file of the original (unless a file with this name already exists there), and the configuration of the original designates the copy.
     */
    static JSONObject relocateToOriginal(LocalCopy copy, JSONObject localConfig, JSONObject origConfig, List<Root> roots, ProgressDisplay pd, BooleanSupplier cancel) throws IOException {
        Map<String, String> inverseFolders = new HashMap<>();
        copy.inputFolders.forEach((o, l) -> inverseFolders.put(norm(Paths.get(l)).toString(), o));
        // files and model links of the original, by parameter
        Experiment origXP = ConfigRelocation.load(origConfig, copy.original);
        Map<String, String[]> origFiles = new HashMap<>();
        for (FileChooser fc : ConfigRelocation.getFileParameters(origXP)) origFiles.put(ConfigRelocation.getKey(fc), fc.getSelectedFilePath());
        Map<String, String[]> origModels = new HashMap<>(); // key -> {model file, link}
        for (MLModelFileParameter m : ConfigRelocation.getModelParameters(origXP)) origModels.put(ConfigRelocation.getKey(m), new String[]{m.getModelFilePath(), m.getID()});
        BiFunction<FileChooser, String, String> fileMapping = (fc, path) -> {
            String m = mapPath(roots, path, false);
            if (m != null || ConfigRelocation.isOutputParameter(fc, false) || ConfigRelocation.isOutputParameter(fc, true)) return m;
            if (isInside(Paths.get(path), copy.local)) return null; // excluded file of the local copy
            try {
                return mapExternalFile(path, origFiles.get(ConfigRelocation.getKey(fc)), pd, cancel);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
        UnaryOperator<String> folderMapping = folder -> {
            String o = inverseFolders.get(norm(Paths.get(folder)).toString());
            if (o != null) return o;
            return mapPath(roots, folder, false);
        };
        BiFunction<MLModelFileParameter, String, String> linkMapping = (model, link) -> { // same model file as the original: same link
            String[] o = origModels.get(ConfigRelocation.getKey(model));
            if (o == null || o[0] == null || model.getModelFilePath() == null) return null;
            return norm(Paths.get(o[0])).equals(norm(Paths.get(model.getModelFilePath()))) ? o[1] : null;
        };
        JSONObject res;
        try {
            res = ConfigRelocation.relocate(localConfig, copy.local, copy.original, fileMapping, folderMapping, linkMapping);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        for (String key : new String[]{"outputPath", "imagePath"}) { // the original keeps its own output folders
            if (origConfig.get(key) == null) res.remove(key);
            else res.put(key, origConfig.get(key));
        }
        return res;
    }

    /**
     * Copies input images located outside of the original folder into the local copy (folder {@link bacmman.core.DatasetFiles#IMAGE_FOLDER}). Folders already copied are skipped
     */
    static void copyExternalInputImages(LocalCopy copy, Experiment origXP, List<Root> roots, DatasetSync.Progress progress, BooleanSupplier cancel) throws IOException {
        Set<String> folders = new LinkedHashSet<>();
        Map<String, List<String>> folderImages = new HashMap<>(); // images that are folders (e.g. zarr)
        for (String p : ConfigRelocation.getInputPaths(origXP)) {
            Path pp = Paths.get(p);
            if (isInside(pp, copy.original) || pp.getParent() == null) continue;
            String folder = norm(pp.getParent()).toString();
            if (copy.inputFolders.containsKey(folder)) continue;
            folders.add(folder);
            if (Files.isDirectory(pp)) folderImages.computeIfAbsent(folder, f -> new ArrayList<>()).add(norm(pp).toString());
        }
        if (folders.isEmpty()) return;
        // files to copy, listed first so that they are counted in the progress
        Map<String, List<Path>> folderFiles = new LinkedHashMap<>();
        long work = 0;
        for (String folder : folders) {
            DatasetSync.checkCancel(cancel);
            progress.text("Listing input images of " + folder, true);
            List<String> dirImages = folderImages.getOrDefault(folder, Collections.emptyList());
            List<Path> files = new ArrayList<>();
            try (Stream<Path> s = Files.list(Paths.get(folder))) {
                for (Path p : s.collect(Collectors.toList())) {
                    if (Files.isRegularFile(p)) files.add(p);
                    else if (dirImages.contains(norm(p).toString())) {
                        try (Stream<Path> w = Files.walk(p)) {
                            w.filter(Files::isRegularFile).forEach(files::add);
                        }
                    }
                }
            }
            for (Path p : files) work += Files.size(p) + DatasetSync.FILE_WORK;
            folderFiles.put(folder, files);
        }
        progress.addTotal(work);
        Path imagesDir = copy.local.resolve(bacmman.core.DatasetFiles.IMAGE_FOLDER);
        for (Map.Entry<String, List<Path>> e : folderFiles.entrySet()) {
            String folder = e.getKey();
            Path src = Paths.get(folder);
            DatasetSync.checkCancel(cancel);
            DatasetSync.message(progress.pd, "Copying input images of " + folder);
            Path dest = imagesDir.resolve(src.getFileName().toString());
            int n = 2;
            while (Files.exists(dest) || Files.exists(copy.original.resolve(rel(copy.local, dest)))) dest = imagesDir.resolve(src.getFileName() + "_" + (n++)); // must not collide with a folder of the original
            Path tmp = dest.resolveSibling(dest.getFileName() + DatasetSync.SYNCING_SUFFIX);
            Files.createDirectories(tmp);
            for (Path p : e.getValue()) {
                DatasetSync.checkCancel(cancel);
                Path r = src.relativize(p), d = tmp.resolve(r.toString());
                if (d.getParent() != null) Files.createDirectories(d.getParent());
                String text = "Copying input image: " + r.toString().replace('\\', '/');
                progress.text(text, false);
                long size = Files.size(p);
                long c = DatasetSync.copyFile(p, d, progress, text, cancel);
                progress.add(DatasetSync.FILE_WORK + size - c);
            }
            Files.move(tmp, dest);
            copy.inputFolders.put(folder, dest.toString());
            for (Root r : roots) if (r.id.equals(DATASET_ROOT)) r.exclude(rel(copy.local, dest));
            copy.save();
        }
    }
}
