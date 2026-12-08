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
            // best configuration saved in the library during the run, then updated by the final result: one item for the run (and one for the processing chain at start)
            List<String> names = new java.util.ArrayList<>();
            for (bacmman.github.gist.GistItem item : job.getLibrary().getLibraryRepository(r.objectClass).list()) names.add(new bacmman.github.gist.GistConfiguration(item).name());
            assertEquals("library items: " + names, 1, names.stream().filter(n -> n.equals(r.name.replace("_", "-"))).count());
            assertNotNull("saved during the run", job.libraryItemId);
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

    /** cancellation within an evaluation: the run stops within the processing of a parent object, not after the evaluation (about 10 s here) */
    @Test
    public void cancelledWithinAnEvaluation() throws Exception {
        MasterDAO<?, ?> db = AnnotationReviewTest.dataset(folder.newFolder().toPath(), new SegmentThenTrack(new bacmman.data_structure.review.SlowTestSegmenter(), new ObjectOrderTracker()));
        try {
            OptimizationJob job = new OptimizationJob(db, 0, Collections.singletonList(CuratedSetReference.ofPositions(Collections.singletonList(AnnotationReviewTest.POS), CuratedSetReference.ROLE.TRAIN)), null);
            job.getRun().stages.add(OptimizationHint.STAGE.SEGMENTATION);
            List<String> details = Collections.synchronizedList(new java.util.ArrayList<>());
            job.setDetailListener(details::add);
            Thread t = new Thread(job);
            t.start();
            for (long w = System.currentTimeMillis(); details.isEmpty() && System.currentTimeMillis() - w < 20000; ) Thread.sleep(50); // within the first evaluation: progress reported (curated data loaded, about 1 s per frame)
            long t0 = System.currentTimeMillis();
            job.cancel();
            t.join(10000);
            long latency = System.currentTimeMillis() - t0;
            System.out.println("cancellation latency: " + latency + " ms; progress: " + details);
            assertFalse("job ended", t.isAlive());
            assertTrue("stopped within the evaluation: " + latency + " ms", latency < 2000);
            assertEquals(OptimizationRun.STATUS.CANCELLED, job.getRun().status);
            assertTrue("progress within the evaluation", details.stream().anyMatch(d -> d.startsWith("segmentation ")));
        } finally {
            db.clearCache(true, true, true);
        }
    }
}
