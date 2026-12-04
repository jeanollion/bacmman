package bacmman.processing.optimization;

import bacmman.data_structure.AnnotationReviewTest;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.data_structure.review.CacheTestSegmenter;
import bacmman.plugins.plugins.processing_pipeline.SegmentThenTrack;
import bacmman.plugins.plugins.trackers.ObjectOrderTracker;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class OptimizationJobTest {
    static {
        bacmman.plugins.PluginFactory.findPlugins("bacmman.data_structure.review");
    }
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    OptimizationRun run(CacheTestSegmenter segmenter, boolean joint, boolean cache) throws Exception {
        CacheTestSegmenter.CACHE_DIRECTORIES.clear();
        MasterDAO<?, ?> db = AnnotationReviewTest.dataset(folder.newFolder().toPath(), new SegmentThenTrack(segmenter, new ObjectOrderTracker()));
        try {
            db.getExperiment().getStructure(0).getProcessingPipelineParameter().getOptimizationSettings()
                    .setMaxEvaluations(OptimizationHint.STAGE.SEGMENTATION, 6).setMaxEvaluations(OptimizationHint.STAGE.TRACKING, 6);
            OptimizationJob job = new OptimizationJob(db, 0, Collections.singletonList(CuratedSetReference.ofPositions(Collections.singletonList(AnnotationReviewTest.POS), CuratedSetReference.ROLE.TRAIN)), null);
            job.getRun().joint = joint;
            job.setCachePreFilteredImages(cache);
            job.run();
            OptimizationRun r = job.getRun();
            assertEquals(r.message, OptimizationRun.STATUS.DONE, r.status);
            List<String> history = Files.readAllLines(job.getLibrary().getRunDirectory(r.objectClass, r.name).resolve(OptimizationLibrary.HISTORY_FILE));
            String stages = String.join("\n", history.subList(1, history.size()));
            assertEquals("stage of the evaluations", joint, stages.contains("joint"));
            assertTrue(r.optimizedValues.keySet().stream().anyMatch(p -> p.get(p.size() - 1).equals("Threshold")));
            assertTrue("run file keeps the joint flag", joint == OptimizationRun.fromJSONEntry(r.toJSONEntry()).joint);
            return r;
        } finally {
            db.clearCache(true, true, true);
        }
    }

    @Test
    public void jointStageOfSeparableSteps() throws Exception {
        run(new CacheTestSegmenter(), true, true);
        // plugins get a directory of the run for their intermediate results (one folder per dataset), deleted at the end
        assertEquals(1, CacheTestSegmenter.CACHE_DIRECTORIES.size());
        for (java.nio.file.Path d : CacheTestSegmenter.CACHE_DIRECTORIES) {
            assertEquals("CacheTest", d.getParent().getFileName().toString());
            assertEquals("plugins", d.getParent().getParent().getFileName().toString());
            assertFalse("deleted at the end of the run: " + d, Files.exists(d.getParent().getParent()));
        }
    }

    @Test
    public void separateStagesWithoutCache() throws Exception {
        run(new CacheTestSegmenter(), false, false);
        assertTrue("no cache: no directory for the plugins", CacheTestSegmenter.CACHE_DIRECTORIES.isEmpty());
    }
}
