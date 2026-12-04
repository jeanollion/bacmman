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

import bacmman.ui.logger.ProgressDisplay;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Incremental synchronization of folders between the original of a dataset and its local copy.
 * <ul>
 *     <li>Files are compared to their state (size and modification time) recorded on each side at the last synchronization ({@link Manifest}), so that each side is compared with itself: precision of modification times may differ between file systems</li>
 *     <li>The destination becomes a mirror of the source: changed and new files are copied, files deleted at the source are deleted</li>
 *     <li>Modifications at the destination since the last synchronization are reported as conflicts ({@link Plan#conflicts}) before anything is done</li>
 *     <li>A synchronization is a transaction (see {@link #execute(Plan, Manifest, ProgressDisplay, long[], long, BooleanSupplier)}): an interruption never leaves a mix of old and new files, whatever the database type: the destination keeps either the old or the new version of all files</li>
 *     <li>Temporary and lock files (named *.lock or lock.*) are never copied (see {@link #isExcludedName(String, boolean)})</li>
 * </ul>
 */
public class DatasetSync {
    static final Logger logger = LoggerFactory.getLogger(DatasetSync.class);
    public static final String SYNCING_SUFFIX = ".bacmman_syncing";
    public static final String JOURNAL_FILE = ".bacmman_sync_journal.json";
    public static final String MANIFEST_FILE = ".bacmman_sync_manifest.json";

    /**
     * State of a file: size and modification time
     */
    public static class FileState {
        public final long size, mtime;
        public FileState(long size, long mtime) {
            this.size = size;
            this.mtime = mtime;
        }
        /**
         * State of a file that does not exist on one side, recorded in the manifest (e.g. pre-processed images of the original that were not copied: replaced or deleted by the next synchronization without conflict)
         */
        public static final FileState ABSENT = new FileState(-1, -1);
        public boolean isAbsent() {
            return size < 0;
        }
        /**
         * @return true if the file is in the state {@param base} recorded in the manifest
         */
        static boolean same(FileState base, FileState current) {
            if (base.isAbsent()) return current == null;
            return base.equals(current);
        }
        static FileState of(Path p) throws IOException {
            BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class);
            return new FileState(a.size(), a.lastModifiedTime().toMillis());
        }
        static FileState ofOrNull(Path p) {
            try {
                return Files.isRegularFile(p) ? of(p) : null;
            } catch (IOException e) {
                return null;
            }
        }
        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof FileState)) return false;
            FileState that = (FileState) o;
            return size == that.size && mtime == that.mtime;
        }
        @Override
        public int hashCode() {
            return Objects.hash(size, mtime);
        }
        @Override
        public String toString() {
            return size + "B@" + mtime;
        }
        JSONArray toJSON() {
            JSONArray a = new JSONArray();
            a.add(size);
            a.add(mtime);
            return a;
        }
        static FileState fromJSON(Object o) {
            if (!(o instanceof List) || ((List) o).size() < 2) return null;
            return new FileState(((Number) ((List) o).get(0)).longValue(), ((Number) ((List) o).get(1)).longValue());
        }
    }

    /**
     * A folder of the original and the corresponding folder of the local copy
     */
    public static class Root {
        public final String id;
        public final Path original, local;
        final List<String[]> excludedPatterns = new ArrayList<>(); // relative paths (segments, "*" matches any segment): excluded with their content
        final Set<String> excludedPaths = new HashSet<>(); // exact relative paths: excluded with their content
        public Root(String id, Path original, Path local) {
            this.id = id;
            this.original = original.toAbsolutePath().normalize();
            this.local = local.toAbsolutePath().normalize();
        }
        /**
         * @param pattern path relative to the root, with '/' as separator. "*" matches any folder name, e.g. "Output/{@literal *}/pre_processed". The matching file or folder is excluded with its content
         */
        public Root exclude(String pattern) {
            if (pattern.contains("*")) excludedPatterns.add(pattern.split("/"));
            else excludedPaths.add(pattern);
            return this;
        }
        public Path get(boolean original) {
            return original ? this.original : this.local;
        }
        boolean isExcluded(String rel, boolean isDirectory) {
            if (rel.isEmpty()) return false;
            String[] seg = rel.split("/");
            if (isExcludedName(seg[seg.length - 1], isDirectory)) return true;
            if (excludedPaths.contains(rel)) return true;
            for (String[] p : excludedPatterns) {
                if (seg.length != p.length) continue; // parents are tested before their content
                boolean match = true;
                for (int i = 0; i < p.length && match; ++i) match = p[i].equals("*") || p[i].equals(seg[i]);
                if (match) return true;
            }
            return false;
        }
        @Override
        public String toString() {
            return id + ": " + original + " <-> " + local;
        }
    }

    /**
     * @return true for files and folders that are never synchronized: temporary files, lock files, leftovers of interrupted synchronizations, and files of the local copy system
     */
    public static boolean isExcludedName(String name, boolean isDirectory) {
        if (name.endsWith(SYNCING_SUFFIX)) return true;
        if (isDirectory) return name.equals("tmp") || name.equals("dockerData");
        return name.endsWith(".lock") || name.startsWith("lock.") || name.endsWith("config.json.tmp") || name.endsWith("config.json.bak") || name.equals(JOURNAL_FILE) || name.endsWith(".bmimage") || name.startsWith(".nfs") || name.startsWith(".smbdelete")
                || name.equals(MANIFEST_FILE) || name.equals(LocalCopies.MARK_FILE) || name.equals(LocalCopies.INFO_FILE);
    }

    /**
     * States of files at the last synchronization, per root: relative path -> {state at the original, state in the local copy}
     */
    public static class Manifest {
        final Map<String, Map<String, FileState[]>> roots = new HashMap<>();
        Map<String, FileState[]> get(String rootId) {
            return roots.computeIfAbsent(rootId, i -> new HashMap<>());
        }
        public FileState[] get(String rootId, String rel) {
            Map<String, FileState[]> m = roots.get(rootId);
            return m == null ? null : m.get(rel);
        }
        void set(String rootId, String rel, FileState original, FileState local) {
            if (original == null || local == null) get(rootId).remove(rel);
            else get(rootId).put(rel, new FileState[]{original, local});
        }
        public boolean isEmpty() {
            return roots.values().stream().allMatch(Map::isEmpty);
        }
        public JSONObject toJSON() {
            JSONObject res = new JSONObject();
            roots.forEach((id, files) -> {
                JSONObject f = new JSONObject();
                files.forEach((rel, s) -> {
                    JSONArray a = new JSONArray();
                    a.add(s[0].toJSON());
                    a.add(s[1].toJSON());
                    f.put(rel, a);
                });
                res.put(id, f);
            });
            return res;
        }
        public static Manifest fromJSON(JSONObject o) {
            Manifest res = new Manifest();
            if (o == null) return res;
            for (Object id : o.keySet()) {
                Map<String, FileState[]> m = res.get((String) id);
                JSONObject files = (JSONObject) o.get(id);
                for (Object rel : files.keySet()) {
                    List a = (List) files.get(rel);
                    FileState s0 = FileState.fromJSON(a.get(0)), s1 = FileState.fromJSON(a.get(1));
                    if (s0 != null && s1 != null) m.put((String) rel, new FileState[]{s0, s1});
                }
            }
            return res;
        }
        public static Manifest read(Path file) {
            if (!Files.exists(file)) return new Manifest();
            try {
                String s = new String(Files.readAllBytes(file), java.nio.charset.StandardCharsets.UTF_8);
                return fromJSON((JSONObject) bacmman.utils.JSONUtils.parse(s));
            } catch (Exception e) {
                logger.error("Could not read synchronization manifest: {}", file, e);
                return new Manifest();
            }
        }
        public void write(Path file) throws IOException {
            writeAtomically(file, toJSON().toJSONString());
        }
    }

    /**
     * What a synchronization of a root will do
     */
    public static class Plan {
        public final Root root;
        public final boolean toLocal;
        final Map<String, FileState> source, destination;
        final List<String> copies = new ArrayList<>(); // files to copy (relative paths)
        final List<String> deletions = new ArrayList<>(); // files to delete at the destination
        public final List<String> conflicts = new ArrayList<>(); // modified at the destination since the last synchronization (relative paths)
        public long bytes; // to copy
        Plan(Root root, boolean toLocal, Map<String, FileState> source, Map<String, FileState> destination) {
            this.root = root;
            this.toLocal = toLocal;
            this.source = source;
            this.destination = destination;
        }
        public boolean isEmpty() {
            return copies.isEmpty() && deletions.isEmpty();
        }
        /**
         * Restricts the plan to the files accepted by {@param keep} (relative paths): other files are left as they are (they remain to be synchronized)
         */
        public void retain(java.util.function.Predicate<String> keep) {
            copies.removeIf(f -> !keep.test(f));
            deletions.removeIf(f -> !keep.test(f));
            conflicts.removeIf(f -> !keep.test(f));
            bytes = copies.stream().mapToLong(f -> source.get(f).size).sum();
        }
        public int getFileNumber() {
            return copies.size() + deletions.size();
        }
        /**
         * @return amount of work of {@link #execute}, for progress: bytes to copy, plus a fixed amount per file to copy (staging and renaming) and to delete, so that progress is regular with many small files
         */
        public long getWork() {
            return bytes + FILE_WORK * (2L * copies.size() + deletions.size());
        }
        @Override
        public String toString() {
            return root.id + (toLocal ? " -> local" : " -> original") + ": copy: " + copies + " delete: " + deletions + " conflicts: " + conflicts + " bytes: " + bytes;
        }
    }

    /**
     * @return state of the files of {@param root} (original or local side), by path relative to the root with '/' as separator. Excluded files and folders are skipped. Empty if the folder does not exist
     */
    public static Map<String, FileState> scan(Root root, boolean original) throws IOException {
        return scan(root, original, null);
    }

    /**
     * @param progress if not null, displays the number of files listed (scanning a remote folder can be long)
     */
    public static Map<String, FileState> scan(Root root, boolean original, Progress progress) throws IOException {
        Path dir = root.get(original);
        String what = "Listing files of the " + (original ? "original" : "local copy") + (root.id.equals("dataset") ? "" : " (" + root.id + ")");
        if (progress != null) progress.text(what, true);
        Map<String, FileState> res = new HashMap<>();
        if (!Files.isDirectory(dir)) return res;
        Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes attrs) {
                if (d.equals(dir)) return FileVisitResult.CONTINUE;
                return root.isExcluded(rel(dir, d), true) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }
            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes attrs) {
                if (!attrs.isRegularFile()) return FileVisitResult.CONTINUE;
                String r = rel(dir, f);
                if (!root.isExcluded(r, false)) {
                    res.put(r, new FileState(attrs.size(), attrs.lastModifiedTime().toMillis()));
                    if (progress != null) progress.text(what + ": " + res.size() + " files", false);
                }
                return FileVisitResult.CONTINUE;
            }
            @Override
            public FileVisitResult visitFileFailed(Path f, IOException e) throws IOException {
                if (f.equals(dir)) throw e;
                throw new IOException("Cannot read: " + f + " (" + e.getMessage() + ")", e);
            }
        });
        return res;
    }

    static String rel(Path root, Path p) {
        return root.relativize(p).toString().replace('\\', '/');
    }

    /**
     * Computes what synchronizing {@param root} in one direction will do
     * @param toLocal true: original -> local copy, false: local copy -> original
     */
    public static Plan plan(Root root, boolean toLocal, Manifest manifest) throws IOException {
        return plan(root, toLocal, manifest, null);
    }

    public static Plan plan(Root root, boolean toLocal, Manifest manifest, Progress progress) throws IOException {
        return plan(root, toLocal, manifest, progress, false);
    }

    /**
     * @param merge false (mirror): the destination becomes identical to the source; files modified at the destination since the last synchronization are conflicts (overwritten or deleted if forced).
     *              true (shared local copies, whose original can be modified meanwhile): files modified only at the destination are left as they are (they are synchronized in the other direction); only files modified on both sides are conflicts (the source version is chosen if forced)
     */
    public static Plan plan(Root root, boolean toLocal, Manifest manifest, Progress progress, boolean merge) throws IOException {
        Map<String, FileState> src = scan(root, toLocal, progress), dst = scan(root, !toLocal, progress); // to local: the source is the original
        Plan plan = new Plan(root, toLocal, src, dst);
        int si = toLocal ? 0 : 1, di = toLocal ? 1 : 0; // index in manifest states
        Set<String> conflicts = new TreeSet<>();
        for (Map.Entry<String, FileState> e : src.entrySet()) {
            String rel = e.getKey();
            FileState[] base = manifest.get(root.id, rel);
            FileState d = dst.get(rel);
            boolean dstModified = base == null ? d != null : !FileState.same(base[di], d);
            boolean srcModified = base == null || !FileState.same(base[si], e.getValue());
            boolean copy = srcModified || dstModified;
            if (base == null && d != null && d.equals(e.getValue())) { // identical (e.g. copied before the manifest was recorded)
                copy = false;
                dstModified = false;
            }
            if (merge && !srcModified && dstModified) { // modified only at the destination: kept
                copy = false;
                dstModified = false;
            }
            if (dstModified) conflicts.add(rel);
            if (copy) plan.copies.add(rel);
        }
        for (Map.Entry<String, FileState> e : dst.entrySet()) {
            String rel = e.getKey();
            if (src.containsKey(rel)) continue;
            FileState[] base = manifest.get(root.id, rel);
            if (merge && (base == null || FileState.same(base[si], null))) continue; // created at the destination (and absent from the source at the last synchronization): kept
            if (base == null || !FileState.same(base[di], e.getValue())) conflicts.add(rel); // created or modified at the destination: lost
            plan.deletions.add(rel);
        }
        Collections.sort(plan.copies);
        Collections.sort(plan.deletions);
        plan.conflicts.addAll(conflicts);
        plan.bytes = plan.copies.stream().mapToLong(f -> src.get(f).size).sum();
        return plan;
    }

    /**
     * Restores a consistent state after an interrupted synchronization of the folder {@param dir}:
     * if the journal of a synchronization exists, the synchronization had started to replace files: it is completed. Otherwise files copied under a temporary name are removed (the folder was not modified)
     */
    public static void recover(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return;
        Path journal = dir.resolve(JOURNAL_FILE);
        if (Files.exists(journal)) {
            logger.info("completing interrupted synchronization of: {}", dir);
            JSONObject j;
            try {
                j = (JSONObject) bacmman.utils.JSONUtils.parse(new String(Files.readAllBytes(journal), java.nio.charset.StandardCharsets.UTF_8));
            } catch (Exception e) {
                throw new IOException("Invalid synchronization journal: " + journal, e);
            }
            apply(dir, (List<String>) j.get("copies"), (List<String>) j.get("deletions"));
            Files.delete(journal);
        }
        List<Path> leftovers;
        try (Stream<Path> s = Files.walk(dir)) {
            leftovers = s.filter(p -> p.getFileName().toString().endsWith(SYNCING_SUFFIX)).collect(Collectors.toList());
        }
        for (Path p : leftovers) {
            logger.debug("removing interrupted copy: {}", p);
            deleteRecursively(p);
        }
    }

    /**
     * Replaces the files by their copies (staged under a temporary name) and deletes files. Idempotent: can be repeated after an interruption
     */
    static void apply(Path dir, List<String> copies, List<String> deletions) throws IOException {
        apply(dir, copies, deletions, null);
    }

    static void apply(Path dir, List<String> copies, List<String> deletions, Progress progress) throws IOException {
        for (String rel : copies) {
            Path d = dir.resolve(rel), staged = d.resolveSibling(d.getFileName() + SYNCING_SUFFIX);
            if (progress != null) progress.text("Replacing: " + rel, false);
            if (Files.exists(staged)) moveReplacing(staged, d); // already moved otherwise
            if (progress != null) progress.add(FILE_WORK);
        }
        for (String rel : deletions) {
            Path d = dir.resolve(rel);
            if (progress != null) progress.text("Deleting: " + rel, false);
            Files.deleteIfExists(d);
            deleteEmptyParents(d.getParent(), dir);
            if (progress != null) progress.add(FILE_WORK);
        }
    }

    /**
     * Executes the plan as a transaction: files are first copied to the destination under a temporary name. Then a journal listing the replacements and deletions is written, files are replaced and deleted, and the journal is removed.
     * If interrupted (or cancelled) before the journal is written, the destination is not modified (copies under a temporary name are removed by {@link #recover(Path)}). If interrupted after, {@link #recover(Path)} completes the synchronization.
     * Thus the files of the destination always correspond either to the previous or to the new state of the source, whatever the database type.
     * {@param manifest} is updated once the transaction is complete.
     * @param cancel checked between files during the copy: if it returns true, a {@link CancellationException} is thrown and the destination is unchanged
     */
    public static void execute(Plan plan, Manifest manifest, ProgressDisplay pd, long[] doneBytes, long totalBytes, BooleanSupplier cancel) throws IOException {
        Progress progress = new Progress(pd, totalBytes);
        progress.done = doneBytes[0];
        try {
            execute(plan, manifest, progress, cancel);
        } finally {
            doneBytes[0] = progress.done;
        }
    }

    /**
     * @param progress progress of the whole synchronization, incremented by {@link Plan#getWork()}. Can be null
     */
    public static void execute(Plan plan, Manifest manifest, Progress progress, BooleanSupplier cancel) throws IOException {
        Root root = plan.root;
        Path src = root.get(plan.toLocal), dst = root.get(!plan.toLocal); // to local: the source is the original
        Files.createDirectories(dst);
        if (!plan.isEmpty()) {
            // stage
            try {
                String prefix = plan.toLocal ? "Copying to local copy: " : "Sending to original: ";
                for (String rel : plan.copies) {
                    checkCancel(cancel);
                    if (progress != null) progress.text(prefix + rel, false);
                    Path d = dst.resolve(rel);
                    if (d.getParent() != null) Files.createDirectories(d.getParent());
                    long expected = plan.source.get(rel).size;
                    long copied = copyFile(src.resolve(rel), d.resolveSibling(d.getFileName() + SYNCING_SUFFIX), progress, prefix + rel, cancel);
                    if (progress != null) progress.add(FILE_WORK + expected - copied); // the file may have changed since the scan
                }
            } catch (IOException | RuntimeException e) {
                try {
                    recover(dst); // removes staged copies: destination unchanged
                } catch (IOException e2) {
                    logger.error("Could not remove partial copies in: {}", dst, e2);
                }
                throw e;
            }
            // commit
            JSONObject journal = new JSONObject();
            JSONArray c = new JSONArray(), d = new JSONArray();
            c.addAll(plan.copies);
            d.addAll(plan.deletions);
            journal.put("copies", c);
            journal.put("deletions", d);
            writeAtomically(dst.resolve(JOURNAL_FILE), journal.toJSONString());
            apply(dst, plan.copies, plan.deletions, progress);
            Files.delete(dst.resolve(JOURNAL_FILE));
        }
        // manifest
        for (String rel : plan.copies) manifest.set(root.id, rel, FileState.ofOrNull(root.original.resolve(rel)), FileState.ofOrNull(root.local.resolve(rel)));
        for (String rel : plan.deletions) manifest.get(root.id).remove(rel);
        for (Map.Entry<String, FileState> e : plan.source.entrySet()) { // files that were already identical
            String rel = e.getKey();
            if (manifest.get(root.id, rel) != null) continue;
            FileState d = plan.destination.get(rel);
            if (d != null && d.equals(e.getValue())) manifest.set(root.id, rel, plan.toLocal ? e.getValue() : d, plan.toLocal ? d : e.getValue());
        }
    }

    static void checkCancel(BooleanSupplier cancel) {
        if (cancel != null && cancel.getAsBoolean()) throw new CancellationException("Synchronization cancelled");
    }

    static void message(ProgressDisplay pd, String m) {
        logger.debug(m);
        if (pd != null) pd.setMessage(m);
    }

    static final long FILE_WORK = 256 * 1024; // amount of work per file, in bytes: cost of opening / renaming / deleting a file
    static final long CHUNK = 4 * 1024 * 1024; // files larger than this are copied by chunks, with progress and cancellation within the file

    /**
     * Copies {@param src} to {@param dst} (replaced if it exists), with the modification time of the source (as {@link StandardCopyOption#COPY_ATTRIBUTES}, which the manifest relies on).
     * Large files are copied by chunks: {@param progress} is incremented after each chunk and {@param cancel} is checked between chunks (the partial copy is left: the caller removes it)
     * @param text message displayed while a large file is copied (with the percentage of the file), can be null
     * @return number of bytes added to {@param progress}
     */
    static long copyFile(Path src, Path dst, Progress progress, String text, BooleanSupplier cancel) throws IOException {
        long size = Files.size(src);
        if (size <= CHUNK) {
            Files.copy(src, dst, StandardCopyOption.COPY_ATTRIBUTES, StandardCopyOption.REPLACE_EXISTING);
            if (progress != null) progress.add(size);
            return size;
        }
        long pos = 0;
        try (java.nio.channels.FileChannel in = java.nio.channels.FileChannel.open(src, StandardOpenOption.READ);
             java.nio.channels.FileChannel out = java.nio.channels.FileChannel.open(dst, StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
            int stalled = 0;
            while (true) {
                checkCancel(cancel);
                long n = in.transferTo(pos, CHUNK, out);
                if (n <= 0) {
                    if (pos >= in.size()) break;
                    if (++stalled > 100) throw new IOException("Copy of " + src + " does not progress");
                    continue;
                }
                stalled = 0;
                pos += n;
                if (progress != null) {
                    progress.add(n);
                    if (text != null) progress.text(text + " (" + (int) (100 * Math.min(pos, size) / size) + "%)", true);
                }
            }
        }
        Files.setLastModifiedTime(dst, Files.getLastModifiedTime(src));
        try {
            Files.setPosixFilePermissions(dst, Files.getPosixFilePermissions(src));
        } catch (UnsupportedOperationException | IOException e) {
            // not a POSIX file system
        }
        return pos;
    }

    /**
     * Progress of a synchronization, in an amount of work (bytes copied, plus {@link #FILE_WORK} per file operation). Displays the percentage, and short messages (files being processed) next to the progress bar.
     * Updates of the display are limited: only when the percentage changes, and messages at most every {@link #MESSAGE_INTERVAL} ms (unless forced)
     */
    public static class Progress {
        static final long MESSAGE_INTERVAL = 100;
        final ProgressDisplay pd;
        long total, done;
        int lastPercent = -1;
        long lastText;
        public Progress(ProgressDisplay pd, long total) {
            this.pd = pd;
            this.total = total;
        }
        public void addTotal(long work) {
            total += work;
            show();
        }
        public void add(long work) {
            done += work;
            show();
        }
        void show() {
            if (pd == null || total <= 0) return;
            int p = (int) Math.max(0, Math.min(100, 100 * done / total));
            if (p != lastPercent) {
                lastPercent = p;
                pd.setProgress(p);
            }
        }
        public void text(String text, boolean force) {
            if (pd == null) return;
            long now = System.currentTimeMillis();
            if (!force && now - lastText < MESSAGE_INTERVAL) return;
            lastText = now;
            pd.setProgressMessage(text);
        }
        public void clearText() {
            if (pd != null) pd.setProgressMessage(null);
        }
    }

    static void progress(ProgressDisplay pd, long[] done, long bytes, long total) {
        done[0] += bytes;
        if (pd != null && total > 0) pd.setProgress((int) Math.min(100, 100 * done[0] / total));
    }

    static void moveReplacing(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Writes a text file under a temporary name then renames it, so that the file is never partially written
     */
    public static void writeAtomically(Path file, String content) throws IOException {
        if (file.getParent() != null) Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + SYNCING_SUFFIX);
        Files.write(tmp, content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        moveReplacing(tmp, file);
    }

    static void deleteEmptyParents(Path dir, Path root) {
        while (dir != null && !dir.equals(root) && dir.startsWith(root)) {
            try (Stream<Path> s = Files.list(dir)) {
                if (s.findAny().isPresent()) return;
            } catch (IOException e) {
                return;
            }
            try {
                Files.delete(dir);
            } catch (IOException e) {
                return;
            }
            dir = dir.getParent();
        }
    }

    public static void deleteRecursively(Path p) throws IOException {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        Files.walkFileTree(p, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }
            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                if (exc != null) throw exc;
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * @throws IOException if the destination of the plans has not enough free space for the files to copy
     */
    public static void checkFreeSpace(Collection<Plan> plans) throws IOException {
        Map<FileStore, Long> needed = new HashMap<>();
        for (Plan p : plans) {
            if (p.bytes == 0) continue;
            Path dst = p.root.get(!p.toLocal);
            Path existing = dst;
            while (existing != null && !Files.exists(existing)) existing = existing.getParent();
            if (existing == null) continue;
            needed.merge(Files.getFileStore(existing), p.bytes, Long::sum);
        }
        for (Map.Entry<FileStore, Long> e : needed.entrySet()) {
            long free = e.getKey().getUsableSpace();
            if (free < e.getValue()) throw new IOException("Not enough free space on " + e.getKey() + ": " + formatSize(e.getValue()) + " needed, " + formatSize(free) + " available");
        }
    }

    public static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        String[] u = {"KB", "MB", "GB", "TB"};
        double v = bytes;
        int i = -1;
        while (v >= 1024 && i < u.length - 1) {
            v /= 1024;
            ++i;
        }
        return String.format(Locale.ROOT, "%.1f %s", v, u[i]);
    }
}
