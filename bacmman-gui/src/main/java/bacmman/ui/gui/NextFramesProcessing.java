package bacmman.ui.gui;

import bacmman.data_structure.FrameWindowProcessor;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.SelectionTracker;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.plugins.ProcessingPipeline;
import bacmman.processing.optimization.OptimizationLibrary;
import bacmman.processing.optimization.PreFilterCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.*;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Background segmentation and / or tracking of the frames that follow a start frame of a parent track, by frame windows ({@link FrameWindowProcessor}), until the end of the parent track or until stopped.
 * <ul>
 *     <li>Each window is computed in memory with the current configuration, then written on the event dispatch thread (where manual edits run), unless objects of the frames it uses were edited during the computation: it is then computed again without the edited frames.</li>
 *     <li>Curated objects are kept unchanged: in their frames, segmented objects paired with them (matching of the objective) are replaced by them, and the other objects are linked to them ({@link FrameWindowProcessor}). Frames edited by the user since the start, and curated parents, are not modified.</li>
 *     <li>Track post-filters are applied with a lag of one window (when the next window is written, so that tracks continue), to the last window when the end of the parent track is reached or processing is stopped, and to all processed frames at the end when a filter requires the whole parent track.</li>
 *     <li>Pre-filtered images are cached on disk ({@link PreFilterCache}, deleted when stopped) and reused across windows and configurations with the same pre-filters.</li>
 *     <li>{@link #configurationChanged()} (e.g. a new best configuration): the current window is discarded and processing restarts after the frame where the user edited objects last (or the start frame if no edit occurred).</li>
 * </ul>
 */
public class NextFramesProcessing implements SelectionTracker.StoreListener {
    static final Logger logger = LoggerFactory.getLogger(NextFramesProcessing.class);
    final FrameWindowProcessor processor;
    final Supplier<ProcessingPipeline> pipeline;
    final int windowSize;
    final Consumer<String> log;
    final Consumer<FrameWindowProcessor.Window> onWindowWritten;
    final MasterDAO<?, ?> db;
    final int objectClassIdx, parentObjectClassIdx;
    final java.util.Set<SegmentedObject> parents;
    final int startIdx;
    // state (guarded by this)
    int nextIdx, generation;
    /** last frame edited by the user (-1: none since start) */
    volatile int lastEditFrame = -1;
    /** frames edited by the user since the start → sequence number of the last edit */
    final Map<Integer, Long> editedFrames = new ConcurrentHashMap<>();
    final AtomicLong editSeq = new AtomicLong();
    volatile boolean stopped, aborted, finished, applying;
    Thread thread;
    PreFilterCache cache;

    /**
     * @param startIdx index in the parent track of the processor of the first parent processed
     * @param pipeline supplies a copy of the current processing pipeline (called before each window)
     * @param onWindowWritten called after a window is written (from the background thread)
     */
    public NextFramesProcessing(MasterDAO<?, ?> db, FrameWindowProcessor processor, int startIdx, int windowSize, Supplier<ProcessingPipeline> pipeline, Consumer<String> log, Consumer<FrameWindowProcessor.Window> onWindowWritten) {
        this.db = db;
        this.processor = processor;
        this.pipeline = pipeline;
        this.windowSize = Math.max(1, windowSize);
        this.log = log;
        this.onWindowWritten = onWindowWritten;
        this.startIdx = startIdx;
        this.nextIdx = startIdx;
        List<SegmentedObject> pt = processor.getParentTrack();
        this.parents = new java.util.HashSet<>(pt);
        this.parentObjectClassIdx = pt.get(0).getStructureIdx();
        this.objectClassIdx = processor.getObjectClassIdx();
        processor.setProtectedFrames(editedFrames::containsKey);
    }

    public synchronized void start() {
        if (thread != null) throw new IllegalStateException("already started");
        if (db.getDatasetDir() != null) {
            try {
                cache = new PreFilterCache(db.getDatasetDir().resolve(OptimizationLibrary.DIR));
                processor.setPreFilterCache(cache);
            } catch (Exception e) {
                logger.warn("pre-filtered images will not be cached", e);
            }
        }
        SelectionTracker.addStoreListener(this);
        startThread();
    }

    void startThread() {
        thread = new Thread(this::run, "NextFramesProcessing");
        thread.setDaemon(true);
        thread.start();
    }

    public boolean isRunning() {
        return thread != null && thread.isAlive() && !stopped;
    }

    public boolean isFinished() {
        return finished;
    }

    /**
     * @return whether the current thread is writing objects for this processing (background thread, or event dispatch thread during a write)
     */
    public boolean isOwnWrite() {
        return Thread.currentThread() == thread || applying && SwingUtilities.isEventDispatchThread();
    }

    /**
     * Stops processing: the current window is discarded, track post-filters are applied to the last written window. Frames already written are kept.
     */
    public void stop() {
        stop(false);
    }

    /**
     * Stops processing without writing anything more (the track post-filters of the last written window are not applied): used when processing is started again from another frame, so that the new processing does not see writes of this one as edits
     */
    public void abort() {
        stop(true);
    }

    void stop(boolean abort) {
        if (abort) aborted = true;
        stopped = true;
        SelectionTracker.removeStoreListener(this);
        Thread t;
        synchronized (this) {
            notifyAll();
            t = thread;
        }
        if (t == null || !t.isAlive()) closeCache();
    }

    synchronized void closeCache() {
        if (cache != null) cache.close();
        cache = null;
        processor.setPreFilterCache(null);
    }

    /**
     * The configuration changed: the current window is discarded, and processing restarts after the last frame edited by the user (start frame if none). If processing had reached the end of the parent track, it starts again.
     */
    public synchronized void configurationChanged() {
        if (stopped) return;
        int edit = lastEditFrame;
        int idx = edit < 0 ? startIdx : Math.max(startIdx, processor.indexOfFrame(edit + 1));
        nextIdx = idx;
        ++generation;
        if (finished) {
            finished = false;
            startThread();
        }
        log.accept("new configuration: frames from " + (idx < processor.getParentTrack().size() ? processor.getParentTrack().get(idx).getFrame() : "end") + " will be processed again");
    }

    public int getLastEditFrame() {
        return lastEditFrame;
    }

    @Override
    public void objectsChanged(Collection<SegmentedObject> objects, boolean deleted) {
        if (isOwnWrite() || stopped) return;
        int max = -1;
        for (SegmentedObject o : objects) {
            if (o == null || o.isRoot()) continue;
            SegmentedObject parent;
            if (o.getStructureIdx() == parentObjectClassIdx) parent = o;
            else if (o.getStructureIdx() == objectClassIdx || db.getExperiment().experimentStructure.isChildOf(parentObjectClassIdx, o.getStructureIdx())) parent = o.getParent(parentObjectClassIdx);
            else continue;
            if (parent == null || !parents.contains(parent)) continue;
            editedFrames.put(o.getFrame(), editSeq.incrementAndGet());
            max = Math.max(max, o.getFrame());
        }
        if (max >= 0) lastEditFrame = max;
    }

    boolean editedSince(int firstFrame, int lastFrame, long seq) {
        for (Map.Entry<Integer, Long> e : editedFrames.entrySet()) if (e.getKey() >= firstFrame && e.getKey() <= lastFrame && e.getValue() > seq) return true;
        return false;
    }

    /**
     * Writes {@param w} on the event dispatch thread, unless the configuration changed or frames used by the computation were edited since {@param seq}
     * @param advance whether the next window starts after {@param w} (segmentation / tracking window)
     * @return whether the window was written
     */
    boolean write(FrameWindowProcessor.Window w, int gen, long seq, boolean advance) throws Exception {
        boolean[] written = new boolean[1];
        Exception[] error = new Exception[1];
        Runnable r = () -> {
            synchronized (this) {
                if (gen != generation || aborted || (stopped && advance)) return;
                if (editedSince(w.firstFrame(), w.lastFrame(), seq)) {
                    log.accept("frames " + w.fromFrame() + "-" + w.toFrame() + ": objects were edited during the computation: computed again");
                    return;
                }
                applying = true;
                try {
                    w.apply();
                    written[0] = true;
                    if (advance) nextIdx = w.toIdx + 1;
                } catch (java.util.ConcurrentModificationException e) {
                    log.accept("frames " + w.fromFrame() + "-" + w.toFrame() + ": curated objects changed during the computation: computed again");
                } catch (Exception e) {
                    error[0] = e;
                } finally {
                    applying = false;
                }
            }
        };
        if (SwingUtilities.isEventDispatchThread()) r.run();
        else SwingUtilities.invokeAndWait(r);
        if (error[0] != null) throw error[0];
        if (written[0] && onWindowWritten != null) onWindowWritten.accept(w);
        return written[0];
    }

    /**
     * Applies the track post-filters to the parents {@param from}-{@param to} (runs of frames that are not protected), seeing frames up to {@param last}
     */
    void postFilter(int from, int to, int last, int gen) throws Exception {
        if (from < 0 || from > to) return;
        ProcessingPipeline p = pipeline.get();
        if (FrameWindowProcessor.postFilterMode(p) == FrameWindowProcessor.POST_FILTER_MODE.NONE) return;
        int i = from;
        while (i <= to) {
            while (i <= to && processor.isProtected(i)) ++i;
            if (i > to) break;
            int j = i;
            while (j + 1 <= to && !processor.isProtected(j + 1)) ++j;
            long seq = editSeq.get();
            FrameWindowProcessor.Window w = processor.computePostFilters(i, j, Math.max(j, last), p);
            if (w != null && write(w, gen, seq, false)) log.accept("track post-filters applied to frames " + w.fromFrame() + "-" + w.toFrame());
            i = j + 1;
        }
    }

    void run() {
        try {
            loop();
        } catch (Throwable e) {
            logger.error("Error while processing frames", e);
            log.accept("error: " + e.getMessage() + " (stopped)");
            stopped = true;
            SelectionTracker.removeStoreListener(this);
        } finally {
            if (stopped) closeCache();
        }
    }

    void loop() throws Exception {
        int size = processor.getParentTrack().size();
        int[] previous = null; // last window written in the current generation, not post-filtered yet
        int firstWritten = -1, lastWritten = -1, currentGen = -1;
        while (true) {
            int gen, from;
            synchronized (this) {
                gen = generation;
                from = nextIdx;
            }
            if (gen != currentGen) { // new configuration
                currentGen = gen;
                previous = null;
                firstWritten = -1;
            }
            if (stopped) {
                if (previous != null && !aborted) postFilter(previous[0], previous[1], previous[1], gen);
                return;
            }
            while (from < size && processor.isProtected(from)) ++from; // edited frames and curated parents are not modified
            if (from >= size) {
                ProcessingPipeline p = pipeline.get();
                FrameWindowProcessor.POST_FILTER_MODE mode = FrameWindowProcessor.postFilterMode(p);
                if (mode == FrameWindowProcessor.POST_FILTER_MODE.LAG && previous != null) postFilter(previous[0], previous[1], previous[1], gen);
                else if (mode == FrameWindowProcessor.POST_FILTER_MODE.WHOLE_TRACK && firstWritten >= 0) postFilter(firstWritten, lastWritten, lastWritten, gen);
                synchronized (this) {
                    if (gen != generation) continue;
                    finished = true;
                }
                log.accept("reached the end of the parent track");
                return;
            }
            int to = Math.min(size - 1, from + windowSize - 1);
            for (int i = from + 1; i <= to; ++i) if (processor.isProtected(i)) {
                to = i - 1;
                break;
            }
            ProcessingPipeline p = pipeline.get();
            long t0 = System.currentTimeMillis();
            long seq = editSeq.get();
            FrameWindowProcessor.Window w;
            try {
                w = processor.compute(from, to, p);
            } catch (RuntimeException e) {
                throw new RuntimeException("frames " + processor.getParentTrack().get(from).getFrame() + "-" + processor.getParentTrack().get(to).getFrame() + ": " + e.getMessage(), e);
            }
            if (!write(w, gen, seq, true)) continue; // discarded (new configuration, edits or stopped)
            log.accept("frames " + w.fromFrame() + "-" + w.toFrame() + ": " + w.objectCount() + " objects (" + (System.currentTimeMillis() - t0) / 1000 + "s)");
            if (firstWritten < 0) firstWritten = from;
            lastWritten = to;
            if (previous != null && FrameWindowProcessor.postFilterMode(p) == FrameWindowProcessor.POST_FILTER_MODE.LAG) postFilter(previous[0], previous[1], to, gen);
            previous = new int[]{from, to};
        }
    }
}
