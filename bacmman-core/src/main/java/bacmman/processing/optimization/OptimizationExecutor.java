package bacmman.processing.optimization;

import java.util.concurrent.Future;

/**
 * Executes optimization jobs. {@link Local} runs them in a background thread of this JVM. A remote executor can transfer the run file and the curated data (e.g. an extracted training set) and run {@link OptimizationRunner} on another computer, then read the run file back: jobs only depend on their run file and dataset.
 */
public interface OptimizationExecutor extends AutoCloseable {
    Future<OptimizationRun> submit(OptimizationJob job);

    @Override
    void close();

    /**
     * Runs jobs one after the other in a background (daemon) thread
     */
    class Local implements OptimizationExecutor {
        final java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "OptimizationExecutor");
            t.setDaemon(true);
            return t;
        });

        @Override
        public Future<OptimizationRun> submit(OptimizationJob job) {
            return executor.submit(() -> {
                job.run();
                return job.getRun();
            });
        }

        @Override
        public void close() {
            executor.shutdownNow();
        }
    }
}
