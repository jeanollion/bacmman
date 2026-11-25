package bacmman.processing.optimization;

import bacmman.configuration.experiment.ProcessingChain;
import bacmman.configuration.parameters.BoundedNumberParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.plugins.plugins.processing_pipeline.SegmentOnly;
import bacmman.plugins.plugins.segmenters.SimpleThresholder;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

public class OptimizationLibraryTest {
    static {
        bacmman.plugins.PluginFactory.findPlugins("bacmman.plugins.plugins");
    }
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    static ProcessingChain chain(double threshold) {
        ProcessingChain pc = new ProcessingChain("Processing Chain");
        SimpleThresholder t = new SimpleThresholder(threshold);
        pc.setPlugin(new SegmentOnly(t));
        return pc;
    }

    @Test
    public void initialChainIsStoredOnce() throws Exception {
        OptimizationLibrary lib = new OptimizationLibrary(folder.newFolder("ds").toPath());
        assertNull("added", lib.publishChainIfNew("Cells", "run1-initial", "start of run1", chain(10)));
        assertEquals("identical chain: not added again", "run1-initial", lib.publishChainIfNew("Cells", "run2-initial", "start of run2", chain(10)));
        assertNull("modified chain: added", lib.publishChainIfNew("Cells", "run3-initial", "start of run3", chain(12)));
        assertEquals(2, lib.getLibraryRepository("Cells").list().size());
    }
}
