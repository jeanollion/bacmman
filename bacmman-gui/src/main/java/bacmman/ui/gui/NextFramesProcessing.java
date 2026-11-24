package bacmman.ui.gui;

import bacmman.data_structure.FrameWindowProcessor;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.SelectionTracker;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.plugins.ProcessingPipeline;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Background segmentation and / or tracking of the frames that follow a start frame of a parent track, by frame windows ({@link FrameWindowProcessor}), until the end of the parent track or until stopped.
 * <ul>
 *     <li>Each window is computed in memory with the current configuration, then written (objects of the window replaced, links from the previous frame set). Frames that contain protected (curated) objects are skipped.</li>
 *     <li>{@link #configurationChanged()} (e.g. a new best configuration): the current window is discarded and processing restarts after the frame where the user edited objects last (or the start frame if no edit occurred).</li>
 *     <li>Objects stored or deleted by other threads in the parent track are considered edits of the user ({@link SelectionTracker.StoreListener})</li>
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
    final SegmentedObject parentTrackHead;
    final int startIdx;
    // state (guarded by this)
    int nextIdx, generation;
    /** last frame edited by the user (-1: none since start) */
    volatile int lastEditFrame = -1;
    volatile boolean stopped, finished;
    Thread thread;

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
        this.parentTrackHead = pt.get(0).getTrackHead();
        this.parentObjectClassIdx = pt.get(0).getStructureIdx();
        this.objectClassIdx = processor.getObjectClassIdx();
    }

    public synchronized void start() {
        if (thread != null) throw new IllegalStateException("already started");
        SelectionTracker.addStoreListener(this);
        thread = new Thread(this::run, "NextFramesProcessing");
        thread.setDaemon(true);
        thread.start();
    }

    public boolean isRunning() {
        return thread != null && thread.isAlive() && !stopped;
    }

    public boolean isProcessingThread() {
        return Thread.currentThread() == thread;
    }

    public void stop() {
        stopped = true;
        SelectionTracker.removeStoreListener(this);
        synchronized (this) {
            notifyAll();
        }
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
            thread = new Thread(this::run, "NextFramesProcessing");
            thread.setDaemon(true);
            thread.start();
        }
        log.accept("new configuration: frames from " + (idx < processor.getParentTrack().size() ? processor.getParentTrack().get(idx).getFrame() : "end") + " will be processed again");
    }

    public int getLastEditFrame() {
        return lastEditFrame;
    }

    @Override
    public void objectsChanged(Collection<SegmentedObject> objects, boolean deleted) {
        if (isProcessingThread() || stopped) return;
        int max = -1;
        for (SegmentedObject o : objects) {
            if (o == null || o.isRoot()) continue;
            SegmentedObject parent;
            if (o.getStructureIdx() == parentObjectClassIdx) parent = o;
            else if (o.getStructureIdx() == objectClassIdx || db.getExperiment().experimentStructure.isChildOf(parentObjectClassIdx, o.getStructureIdx())) parent = o.getParent(parentObjectClassIdx);
            else continue;
            if (parent == null || !parentTrackHead.equals(parent.getTrackHead())) continue;
            max = Math.max(max, o.getFrame());
        }
        if (max >= 0) lastEditFrame = max;
    }

    void run() {
        int size = processor.getParentTrack().size();
        while (!stopped) {
            int gen, from;
            synchronized (this) {
                gen = generation;
                from = nextIdx;
            }
            while (from < size && processor.isProtected(from)) ++from; // curated frames are not modified
            if (from >= size) {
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
            try {
                ProcessingPipeline p = pipeline.get();
                long t0 = System.currentTimeMillis();
                FrameWindowProcessor.Window w = processor.compute(from, to, p);
                synchronized (this) {
                    if (stopped) return;
                    if (gen != generation) continue; // discarded: the configuration changed
                    w.apply();
                    nextIdx = to + 1;
                }
                log.accept("frames " + w.fromFrame() + "-" + w.toFrame() + ": " + w.objectCount() + " objects (" + (System.currentTimeMillis() - t0) / 1000 + "s)");
                if (onWindowWritten != null) onWindowWritten.accept(w);
            } catch (Throwable e) {
                logger.error("Error while processing frames", e);
                log.accept("error at frames " + processor.getParentTrack().get(from).getFrame() + "-" + processor.getParentTrack().get(to).getFrame() + ": " + e.getMessage() + " (stopped)");
                stop();
                return;
            }
        }
    }
}
