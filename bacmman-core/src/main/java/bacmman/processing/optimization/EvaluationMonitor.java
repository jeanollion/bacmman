package bacmman.processing.optimization;

import bacmman.data_structure.SegmentedObject;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Control of the evaluations of a parameter optimization from within the processing: plugins call {@link #check}, {@link #frameDone} or {@link #step} at intermediate points of the processing of a parent object (e.g. after each frame, between expensive computations).
 * When the optimization is cancelled, these calls throw {@link OptimizationCancelledException}, so that it stops within an evaluation (not only between two evaluations); they also report the progress of the current evaluation.
 * Only the parent objects of the curated tracks of an optimization (copies) are registered: the processing of the dataset is never affected
 */
public class EvaluationMonitor {
    static final Map<SegmentedObject, EvaluationMonitor> REGISTERED = Collections.synchronizedMap(new WeakHashMap<>());
    final BooleanSupplier cancelled;
    volatile Consumer<String> listener;
    /** phase → parent objects (frames of the registered parent tracks) processed in the current evaluation */
    final Map<String, Set<SegmentedObject>> frames = new ConcurrentHashMap<>();
    final List<String> phases = Collections.synchronizedList(new ArrayList<>());
    volatile int totalFrames;
    volatile String lastStep;
    volatile long lastReport;
    static final long REPORT_INTERVAL = 300;

    /**
     * @param cancelled whether the evaluations must stop
     */
    public EvaluationMonitor(BooleanSupplier cancelled) {
        this.cancelled = cancelled;
    }

    /** @param listener receives the progress of the current evaluation (e.g. "segmentation 120/400 frames · tracking: linking") */
    public EvaluationMonitor setListener(Consumer<String> listener) {
        this.listener = listener;
        return this;
    }

    /** the evaluations of the processing of {@param parentTrack} are controlled by this monitor */
    public EvaluationMonitor register(Collection<SegmentedObject> parentTrack) {
        for (SegmentedObject p : parentTrack) REGISTERED.put(p, this);
        return this;
    }

    /** start of an evaluation processing {@param totalFrames} parent objects */
    public void startEvaluation(int totalFrames) {
        this.totalFrames = totalFrames;
        frames.clear();
        phases.clear();
        lastStep = null;
    }

    public boolean isCancelled() {
        return cancelled.getAsBoolean();
    }

    /** @return the monitor of the processing of {@param o}: registered for it or one of its parents; null if none */
    public static EvaluationMonitor get(SegmentedObject o) {
        SegmentedObject r = registered(o);
        return r == null ? null : REGISTERED.get(r);
    }

    /** @return {@param o} or its parent that is registered (frame of a registered parent track), null if none */
    static SegmentedObject registered(SegmentedObject o) {
        if (REGISTERED.isEmpty()) return null;
        for (SegmentedObject cur = o; cur != null; cur = cur.isRoot() ? null : cur.getParent()) if (REGISTERED.containsKey(cur)) return cur;
        return null;
    }

    /** throws {@link OptimizationCancelledException} if the optimization that processes {@param o} was cancelled */
    public static void check(SegmentedObject o) {
        EvaluationMonitor m = get(o);
        if (m != null && m.isCancelled()) throw new OptimizationCancelledException();
    }

    /** @return whether the processing of {@param o} must stop (e.g. to stop a solver); null if it is not part of an optimization */
    public static BooleanSupplier cancellation(SegmentedObject o) {
        EvaluationMonitor m = get(o);
        return m == null ? null : m.cancelled;
    }

    /** {@param phase} (e.g. segmentation) was processed for parent object {@param parent} (or a sub-parent): progress counted in frames of the registered parent tracks, and cancellation check */
    public static void frameDone(SegmentedObject parent, String phase) {
        SegmentedObject r = registered(parent);
        EvaluationMonitor m = r == null ? null : REGISTERED.get(r);
        if (m == null) return;
        if (m.isCancelled()) throw new OptimizationCancelledException();
        Set<SegmentedObject> done = m.frames.computeIfAbsent(phase, k -> {
            m.phases.add(phase);
            return ConcurrentHashMap.newKeySet();
        });
        done.add(r);
        m.report();
    }

    /** step {@param description} of the processing of {@param parent} (e.g. "tracking: linking"): progress, and cancellation check */
    public static void step(SegmentedObject parent, String description) {
        EvaluationMonitor m = get(parent);
        if (m == null) return;
        if (m.isCancelled()) throw new OptimizationCancelledException();
        m.lastStep = description;
        m.lastReport = 0; // reported now
        m.report();
    }

    void report() {
        Consumer<String> l = listener;
        if (l == null) return;
        long t = System.currentTimeMillis();
        if (t - lastReport < REPORT_INTERVAL) return;
        lastReport = t;
        StringBuilder sb = new StringBuilder();
        synchronized (phases) {
            for (String p : phases) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append(p).append(' ').append(frames.get(p).size());
                if (totalFrames > 0) sb.append('/').append(totalFrames);
            }
        }
        String s = lastStep;
        if (s != null) sb.append(sb.length() > 0 ? " · " : "").append(s);
        l.accept(sb.toString());
    }

    /** @return {@link OptimizationCancelledException} if {@param t} was caused by the cancellation of an optimization (e.g. wrapped by a parallel execution), null otherwise */
    public static OptimizationCancelledException cancellationCause(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause() == c ? null : c.getCause()) {
            if (c instanceof OptimizationCancelledException) return (OptimizationCancelledException) c;
            if (c instanceof bacmman.utils.MultipleException) for (bacmman.utils.Pair<String, Throwable> e : ((bacmman.utils.MultipleException) c).getExceptions()) {
                OptimizationCancelledException r = cancellationCause(e.value);
                if (r != null) return r;
            }
        }
        return null;
    }
}
