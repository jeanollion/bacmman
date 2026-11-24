package bacmman.processing.optimization;

/**
 * Thrown by the evaluation of a parameter optimization when it is cancelled: the optimizer keeps the best values evaluated so far
 */
public class OptimizationCancelledException extends RuntimeException {
    public OptimizationCancelledException() {
        super("Optimization cancelled");
    }
}
