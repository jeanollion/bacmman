package bacmman.processing.linking.ilp;

public class ILPSolverTestUtils {
    /**
     * @return soft track-length cost of a track of {@param length} frames, as used by the solver
     */
    static double cost(ILPCosts costs, int length, boolean border) {
        if (costs.trackLength == null) return 0;
        double c = border ? costs.trackLength.tooLongCost(length) : costs.trackLength.cost(length);
        return Math.min(costs.maxTrackLengthCost, costs.trackLengthWeight * c);
    }
}
