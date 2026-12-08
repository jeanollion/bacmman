package bacmman.github.gist;

import bacmman.configuration.experiment.ConfigIDAware;
import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.MeasurementList;
import org.json.simple.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * Copy of a library configuration to a dataset: without link (default), linked, linked with auto-update, update of a linked block (keeps its auto-update)
 */
public class CopyLinkModeTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    static Map<String, String> files(String name, String content) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put(name, content);
        return m;
    }

    @Test
    public void copyModes() throws Exception {
        bacmman.plugins.PluginFactory.findPlugins("bacmman.plugins.plugins");
        LocalRepository local = new LocalRepository(tmp.newFolder("lib"));
        MeasurementList ml = new Experiment("").getMeasurements();
        ml.setConfigID("tmp"); // serialized as an object, as stored measurement configurations
        JSONObject measContent = (JSONObject) ml.toJSONEntry();
        measContent.remove(ConfigIDAware.key);
        String measId = local.create("meas", true, files("bacmman-config-meas_folder_meas.json", measContent.toJSONString())).getID();
        GistConfiguration meas = new GistConfiguration(local, measId);
        String url = local.toURL(measId);
        for (GistConfiguration.LINK_MODE mode : GistConfiguration.LINK_MODE.values()) {
            Experiment dataset = new Experiment("dataset");
            if (GistConfiguration.LINK_MODE.UPDATE.equals(mode)) { // block linked with auto-update: kept after the update (the library configuration has auto-update off)
                dataset.getMeasurements().setConfigID(url);
                dataset.getMeasurements().getAutoUpdate().setSelected(true);
            }
            GistConfiguration.copyRemoteToLocal(dataset, 0, GistConfiguration.TYPE.MEASUREMENTS, GistConfiguration.getParameter(meas, -1, GistConfiguration.TYPE.MEASUREMENTS, null), measId, -1, local, null, true, mode);
            MeasurementList res = dataset.getMeasurements();
            switch (mode) {
                case NONE:
                    assertNull("plain copy: not linked", res.getConfigID());
                    assertFalse(res.getAutoUpdate().getSelected());
                    break;
                case LINK:
                    assertEquals(url, res.getConfigID());
                    assertFalse(res.getAutoUpdate().getSelected());
                    break;
                case LINK_AUTO_UPDATE:
                case UPDATE:
                    assertEquals(mode.toString(), url, res.getConfigID());
                    assertTrue(mode.toString(), res.getAutoUpdate().getSelected());
                    break;
            }
        }
        // auto-update when the configuration is loaded: the block keeps its auto-update
        Experiment dataset = new Experiment("dataset");
        dataset.getMeasurements().setConfigID(url);
        dataset.getMeasurements().getAutoUpdate().setSelected(true);
        GistConfiguration.updateConfigIdAwareParameter(dataset, dataset.getMeasurements(), local, null);
        assertEquals(url, dataset.getMeasurements().getConfigID());
        assertTrue("auto-update kept after an update", dataset.getMeasurements().getAutoUpdate().getSelected());
        assertFalse("auto-update is off by default", new Experiment("x").getMeasurements().getAutoUpdate().getSelected());
    }
}
