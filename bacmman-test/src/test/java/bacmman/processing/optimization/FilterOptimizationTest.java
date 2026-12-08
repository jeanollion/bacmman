package bacmman.processing.optimization;

import bacmman.configuration.experiment.ProcessingChain;
import bacmman.data_structure.AnnotationReviewTest;
import bacmman.data_structure.ProcessingSteps;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.data_structure.review.CacheTestSegmenter;
import bacmman.plugins.ProcessingPipeline;
import bacmman.plugins.plugins.post_filters.BinaryOpen;
import bacmman.plugins.plugins.post_filters.RemoveCloseObjects;
import bacmman.plugins.plugins.processing_pipeline.SegmentThenTrack;
import bacmman.plugins.plugins.track_post_filter.PostFilter;
import bacmman.plugins.plugins.track_post_filter.TrackLengthFilter;
import bacmman.plugins.plugins.trackers.ObjectOrderTracker;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.*;

import static org.junit.Assert.*;

/**
 * Parameters of post-filters (segmentation stage) and track post-filters (tracking stage) can be optimized: they have hints, and track post-filters are applied in the tracking step of the evaluations
 */
public class FilterOptimizationTest {
    static {
        bacmman.plugins.PluginFactory.findPlugins("bacmman.plugins.plugins");
        bacmman.plugins.PluginFactory.findPlugins("bacmman.data_structure.review");
    }
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    static SegmentThenTrack pipeline(TrackLengthFilter lengthFilter) {
        SegmentThenTrack p = new SegmentThenTrack(new CacheTestSegmenter(), new ObjectOrderTracker());
        p.addPostFilters(new RemoveCloseObjects());
        p.addTrackPostFilters(lengthFilter, new PostFilter(new BinaryOpen()));
        return p;
    }

    @Test
    public void filterParametersAndStages() {
        ProcessingChain pc = new ProcessingChain("Processing Chain");
        pc.setPlugin(pipeline(new TrackLengthFilter().setMinSize(4)));
        Map<String, OptimizationHint.STAGE> stages = new HashMap<>();
        for (OptimizationSettings.Resolved r : pc.getOptimizationSettings().resolve(pc)) stages.put(r.spec.getName(), r.stage);
        assertEquals(stages.toString(), OptimizationHint.STAGE.SEGMENTATION, stages.get("Minimal distance"));
        assertEquals(stages.toString(), OptimizationHint.STAGE.TRACKING, stages.get("Minimum Length"));
        assertEquals("post-filter applied as track post-filter: after tracking", OptimizationHint.STAGE.TRACKING, stages.get("ScaleXY (pix)"));
        OptimizationSettings.Resolved length = pc.getOptimizationSettings().resolve(pc).stream().filter(r -> r.spec.getName().equals("Minimum Length")).findFirst().get();
        assertTrue("main parameter of the filter: shown in the simple view", OptimizationHints.isEmphasized(pc, length.spec.get(pc)));
        assertFalse("parameters of filters are not selected by default", length.spec.isOptimized());
        assertEquals(0, length.spec.min, 0);
        assertEquals(12, length.spec.max, 0);
    }

    static int count(List<SegmentedObject> parentTrack) {
        return parentTrack.stream().mapToInt(p -> (int) p.getChildren(0).count()).sum();
    }

    @Test
    public void trackPostFiltersAppliedAfterTracking() throws Exception {
        TrackLengthFilter lengthFilter = new TrackLengthFilter().setMinSize(1000); // removes all tracks
        MasterDAO<?, ?> db = AnnotationReviewTest.dataset(folder.newFolder().toPath(), pipeline(lengthFilter));
        try {
            List<SegmentedObject> parentTrack = db.getDao(AnnotationReviewTest.POS).getRoots();
            ProcessingPipeline pp = db.getExperiment().getStructure(0).getProcessingPipelineParameter().instantiatePlugin();
            ProcessingSteps.segment(pp, 0, parentTrack, true);
            int segmented = count(parentTrack);
            assertTrue("segmented: " + segmented, segmented > 0);
            ProcessingSteps.track(pp, 0, parentTrack);
            assertEquals("all tracks are shorter than the minimal length", 0, count(parentTrack));
        } finally {
            db.clearCache(true, true, true);
        }
    }
}
