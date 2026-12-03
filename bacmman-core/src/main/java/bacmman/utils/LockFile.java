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
package bacmman.utils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Exclusive lock of a dataset (configuration) or position, held through an operating-system lock on a lock file.
 * <ul>
 *     <li>The lock is the operating-system lock, not the existence of the file: a lock file left by a process that was killed is not locked, and is re-used</li>
 *     <li>The lock file is deleted only by the holder of the lock</li>
 *     <li>The holder (process, computer) is written in the lock file, see {@link #getHolder(Path)}</li>
 *     <li>Locks still held when the JVM exits are released (and their files deleted) by a shutdown hook</li>
 * </ul>
 */
public class LockFile {
    static final Logger logger = LoggerFactory.getLogger(LockFile.class);
    static final Map<Path, LockFile> HELD = new ConcurrentHashMap<>(); // by absolute path. Locks held by this process are checked without opening the file: closing any channel on a file may release all the locks of the process on it (POSIX)
    static final AtomicLong COUNTER = new AtomicLong();
    static final List<FileChannel> KEPT_OPEN = new ArrayList<>(); // channels that must not be closed (see tryAcquire)
    /**
     * Locked region: a single byte far beyond the end of the file, so that the content of the file (holder) can be read by other processes on Windows, where locks are mandatory.
     * It is inside the region locked by previous versions (whole file): previous and current versions exclude each other
     */
    static final long LOCK_POSITION = Long.MAX_VALUE - 2, LOCK_SIZE = 1;
    static {
        try {
            Runtime.getRuntime().addShutdownHook(new Thread(LockFile::releaseAll, "BACMMAN lock files release"));
        } catch (IllegalStateException | SecurityException e) {
            logger.debug("could not register shutdown hook", e);
        }
    }
    public final Path path;
    final String token;
    FileChannel channel;
    FileLock lock;

    private LockFile(Path path, FileChannel channel, FileLock lock, String token) {
        this.path = path;
        this.channel = channel;
        this.lock = lock;
        this.token = token;
    }

    /**
     * @return the lock of {@param path} (the file is created if necessary), null if it is held by another process, or by another lock of this process
     */
    public static LockFile tryAcquire(Path path) {
        path = key(path);
        synchronized (HELD) {
            if (HELD.containsKey(path)) return null; // held by this process
            LockFile res = acquire(path);
            if (res != null) HELD.put(path, res);
            return res;
        }
    }

    private static LockFile acquire(Path path) {
        FileChannel ch = null;
        try {
            if (path.getParent() != null && !Files.isDirectory(path.getParent())) return null;
            try {
                Files.createFile(path);
            } catch (java.nio.file.FileAlreadyExistsException e) {
                // re-used
            }
            Object key = fileKey(path); // identity of the file (POSIX: inode), read without opening it
            ch = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
            FileLock l;
            try {
                l = ch.tryLock(LOCK_POSITION, LOCK_SIZE, false);
            } catch (OverlappingFileLockException e) { // locked by this JVM through another path (e.g. not created through LockFile): closing this channel would release that lock (POSIX)
                synchronized (KEPT_OPEN) {
                    KEPT_OPEN.add(ch);
                }
                logger.debug("already locked by this process: {}", path);
                return null;
            }
            if (l == null) {
                ch.close();
                return null;
            }
            // the file may have been deleted by its previous holder (after this process opened it, before it was unlocked) and created again by another process: the lock would be on a deleted file.
            // Checked by comparing the identity of the file before and after locking, without opening it: on POSIX systems closing any handle of the file releases all the locks of the process on it.
            // Windows (no file key): a file being deleted cannot be opened
            if (key != null && !key.equals(fileKey(path))) {
                l.release();
                ch.close();
                return null;
            }
            String token = describeThisProcess() + " #" + COUNTER.incrementAndGet();
            ch.truncate(0);
            ch.write(ByteBuffer.wrap(token.getBytes(StandardCharsets.UTF_8)), 0);
            ch.force(false);
            return new LockFile(path, ch, l, token);
        } catch (IOException | OverlappingFileLockException e) {
            logger.debug("could not lock: {}", path, e);
            if (ch != null) {
                try {
                    ch.close();
                } catch (IOException e2) {
                    // ignored
                }
            }
            return null;
        }
    }

    /**
     * @return true if {@param path} is locked by this process
     */
    public static boolean isHeldByThisProcess(Path path) {
        return HELD.containsKey(key(path));
    }

    /**
     * @return a unique path for the file: the same file reached through links (e.g. /tmp and /private/tmp on macOS) or with a different case (Windows) has the same key
     */
    static Path key(Path path) {
        Path p = path.toAbsolutePath().normalize();
        Path parent = p.getParent();
        if (parent == null || p.getFileName() == null) return p;
        try {
            Path rp = parent.toRealPath();
            if (Files.exists(p)) return p.toRealPath();
            return rp.resolve(p.getFileName().toString());
        } catch (IOException e) {
            return p;
        }
    }

    public synchronized boolean isHeld() {
        return lock != null && lock.isValid();
    }

    /**
     * Releases the lock and deletes the lock file. Does nothing if the lock is not held
     */
    public synchronized void release() {
        if (lock == null) return;
        boolean deleted = false;
        try { // deleted while locked so that no other process can lock it meanwhile (POSIX). other processes that opened it before detect that it was deleted (see tryAcquire)
            deleted = Files.deleteIfExists(path);
        } catch (IOException e) {
            // e.g. Windows: deleted after it is closed
        }
        try {
            if (lock.isValid()) lock.release();
        } catch (IOException e) {
            logger.debug("error releasing lock: {}", path, e);
        }
        try {
            channel.close();
        } catch (IOException e) {
            logger.debug("error closing lock file: {}", path, e);
        }
        lock = null;
        channel = null;
        HELD.remove(path, this);
        if (!deleted) {
            try {
                if (token.equals(read(path))) Files.deleteIfExists(path); // not if another process has locked it meanwhile
            } catch (IOException e) {
                logger.debug("could not delete lock file: {}", path, e);
            }
        }
    }

    /**
     * @return description of the process holding {@param lockFile} as written in the file (null if none). The file may be a leftover of a process that no longer exists
     */
    public static String getHolder(Path lockFile) {
        if (isHeldByThisProcess(lockFile)) return "this process"; // must not be opened: closing it would release the lock (POSIX)
        try {
            String s = read(lockFile);
            if (s == null || s.trim().isEmpty()) return null;
            int i = s.lastIndexOf(" #");
            return i > 0 ? s.substring(0, i) : s;
        } catch (IOException e) {
            return null;
        }
    }

    static Object fileKey(Path p) {
        try {
            return Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes.class).fileKey();
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Must not be called on a file locked by this process (see {@link #getHolder(Path)})
     */
    static String read(Path p) throws IOException {
        if (!Files.exists(p)) return null;
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }

    static String describeThisProcess() {
        String jvm = ManagementFactory.getRuntimeMXBean().getName(); // pid@host
        String user = System.getProperty("user.name");
        return "BACMMAN process " + jvm + (user == null ? "" : " (user " + user + ")");
    }

    /**
     * Releases all locks held by this process
     */
    public static void releaseAll() {
        List<LockFile> held = new ArrayList<>(HELD.values());
        for (LockFile l : held) l.release();
    }

    @Override
    public String toString() {
        return "LockFile[" + path + (isHeld() ? ", held" : "") + "]";
    }
}
