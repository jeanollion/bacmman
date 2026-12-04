package bacmman.core;

import bacmman.utils.MultipleException;
import bacmman.utils.ThreadRunner;
import org.junit.After;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.Assert.*;

public class StopRequestTest {
    @After
    public void tearDown() {
        Core.resetStopRequest();
    }

    @Test
    public void progressReportsAreStopPoints() {
        ProgressTracker tracker = new ProgressTracker(null);
        tracker.setTaskNumber(1);
        List<Integer> predicted = new ArrayList<>();
        try {
            ProgressContext.run(tracker, () -> {
                ProgressCallback.SubProgress progress = ProgressContext.subProgress(10);
                for (int batch = 0; batch < 10; ++batch) { // e.g. batches of predictions
                    predicted.add(batch);
                    if (batch == 3) Core.requestStop();
                    progress.increment();
                }
            });
            fail("should be stopped");
        } catch (Core.StopException e) {
            // expected
        }
        assertEquals("stopped after the current batch", 4, predicted.size());
    }

    @Test
    public void noStopPointWithoutTask() {
        Core.requestStop();
        ProgressCallback.SubProgress progress = ProgressContext.subProgress(10); // no progress callback: e.g. test mode
        progress.increment();
    }

    @Test
    public void stopIsNotCollectedAsAnError() {
        List<Integer> processed = Collections.synchronizedList(new ArrayList<>());
        try {
            ThreadRunner.executeAndThrowErrors(IntStream.range(0, 10).boxed(), i -> {
                if (i == 2) throw new RuntimeException("error of item 2"); // errors of other items are collected
                Core.checkStop();
                processed.add(i);
                if (i == 4) Core.requestStop();
            });
            fail("should be stopped");
        } catch (MultipleException e) {
            fail("stop must not be collected with errors: " + e.getMessage());
        } catch (Core.StopException e) {
            // expected
        }
        assertEquals("remaining items are not processed", 4, processed.size());
    }

    @Test
    public void reset() {
        Core.requestStop();
        assertTrue(Core.isStopRequested());
        Core.resetStopRequest();
        Core.checkStop();
    }
}
