package bacmman.configuration.experiment;

import bacmman.configuration.parameters.ChannelImageParameter;
import bacmman.configuration.parameters.ObjectClassParameter;
import bacmman.configuration.parameters.PluginParameter;
import bacmman.github.gist.GistConfiguration;
import bacmman.plugins.Measurement;
import bacmman.plugins.plugins.measurements.ObjectInclusionCount;
import bacmman.ui.gui.MappingPanel;
import bacmman.utils.IndexMapping;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.*;

import static org.junit.Assert.*;

/**
 * Mapping of object classes and channels when measurements are copied between configurations
 */
public class ConfigurationMappingTest {
    @BeforeClass
    public static void plugins() {
        bacmman.plugins.PluginFactory.findPlugins("bacmman.plugins.plugins");
    }

    static Experiment xp(String[] classes, int[] parents, String... channels) {
        Experiment xp = new Experiment("xp");
        for (String c : channels) xp.getChannelImages().insert(new ChannelImage(c));
        for (int i = 0; i < classes.length; ++i) xp.getStructures().insert(new Structure(classes[i], parents[i], 0));
        return xp;
    }

    static void count(Experiment xp, int container, int toCount) {
        PluginParameter<Measurement> pp = xp.getMeasurements().createChildInstance();
        xp.getMeasurements().insert(pp);
        pp.setPlugin(new ObjectInclusionCount());
        ((ObjectClassParameter) pp.getParameters().get(0)).setSelectedClassIdx(container);
        ((ObjectClassParameter) pp.getParameters().get(1)).setSelectedClassIdx(toCount);
    }

    static int[] selected(Experiment xp) {
        PluginParameter<Measurement> pp = xp.getMeasurements().getChildAt(0);
        return new int[]{((ObjectClassParameter) pp.getParameters().get(0)).getSelectedClassIdx(), ((ObjectClassParameter) pp.getParameters().get(1)).getSelectedClassIdx()};
    }

    @Test
    public void byName() {
        List<String> keys = Arrays.asList("Cells", "spots", "Object Class #2", "Other");
        Map<Integer, Integer> m = IndexMapping.byName(keys, Arrays.asList(0, 1, 2, 3), Arrays.asList("Channel", "Cells", "Spots"), r -> keys.get(r).equals("Object Class #" + r));
        assertEquals(Integer.valueOf(1), m.get(0)); // exact
        assertEquals(Integer.valueOf(2), m.get(1)); // ignoring case
        assertNull("index 2 already matched", m.get(2));
        assertNull("no name match and named: no index fallback", m.get(3));
        Map<Integer, Integer> m2 = IndexMapping.byName(keys, Collections.singletonList(2), Arrays.asList("A", "B", "C"), r -> keys.get(r).equals("Object Class #" + r));
        assertEquals("placeholder: by index", Integer.valueOf(2), m2.get(2));
    }

    @Test
    public void copyMeasurementsByName() {
        Experiment source = xp(new String[]{"Cells", "Spots"}, new int[]{-1, 0}, "phase", "fluo");
        count(source, 0, 1);
        Experiment target = xp(new String[]{"Channel", "Cells", "Spots"}, new int[]{-1, 0, 1}, "fluo", "phase");
        // no dialog: all classes match by name
        assertTrue(GistConfiguration.copyRemoteToLocal(target, 0, GistConfiguration.TYPE.MEASUREMENTS, source.getMeasurements(), "id", -1, null, null, false, GistConfiguration.LINK_MODE.NONE));
        assertArrayEquals(new int[]{1, 2}, selected(target));
        // a class without name mapping: indices are kept without dialog
        Experiment target2 = xp(new String[]{"Channel", "Bacteria", "Spots"}, new int[]{-1, 0, 1}, "fluo");
        GistConfiguration.copyRemoteToLocal(target2, 0, GistConfiguration.TYPE.MEASUREMENTS, source.getMeasurements(), "id", -1, null, null, false, GistConfiguration.LINK_MODE.NONE);
        assertArrayEquals(new int[]{0, 1}, selected(target2));
        // same with an explicit mapping
        assertTrue(MappingPanel.forCopy(null, Collections.singletonList(source.getMeasurements()), target2, "measurements").isEmpty());
        List<IndexMapping> c = ConfigurationMapping.forCopy(Collections.singletonList(source.getMeasurements()), target2).mappings;
        IndexMapping oc = ConfigurationMapping.get(c, ConfigurationMapping.OBJECT_CLASSES);
        assertEquals(Arrays.asList(0, 1), oc.getRows());
        assertNull(oc.get(0));
        assertEquals(Integer.valueOf(2), oc.get(1));
        oc.set(0, 1);
        ConfigurationMapping.remap(Collections.singletonList(source.getMeasurements()), Collections.singletonList(target2.getMeasurements()), oc, null);
        assertArrayEquals(new int[]{1, 2}, selected(target2));
        // without mapping: no selection
        oc.set(0, null);
        ConfigurationMapping.remap(Collections.singletonList(source.getMeasurements()), Collections.singletonList(target2.getMeasurements()), oc, null);
        assertEquals(-1, selected(target2)[0]);
        // measurement block: measurements without mapping removed on request
        count(source, 1, 1); // second measurement: Spots only (mapped)
        target2.getMeasurements().initFromJSONEntry(source.getMeasurements().toJSONEntry());
        ConfigurationMapping.CopyMapping cm = new ConfigurationMapping.CopyMapping(c);
        assertTrue(cm.unmapped(Collections.singletonList(source.getMeasurements().getChildAt(0))));
        assertFalse(cm.unmapped(Collections.singletonList(source.getMeasurements().getChildAt(1))));
        List<String> removed = cm.setRemoveUnmapped(true).apply(Collections.singletonList(source.getMeasurements()), Collections.singletonList(target2.getMeasurements()));
        assertEquals(1, removed.size());
        assertEquals(1, target2.getMeasurements().getChildCount());
        assertArrayEquals(new int[]{2, 2}, selected(target2));
    }

    @Test
    public void unnamedSource() { // measurement block of the library: placeholders, indices kept
        Experiment source = xp(new String[]{ConfigurationMapping.OBJECT_CLASS_PLACEHOLDER + 0, ConfigurationMapping.OBJECT_CLASS_PLACEHOLDER + 1}, new int[]{-1, -1});
        count(source, 0, 1);
        Experiment target = xp(new String[]{"Channel", "Cells", "Spots"}, new int[]{-1, 0, 1}, "fluo");
        List<IndexMapping> c = ConfigurationMapping.forCopy(Collections.singletonList(source.getMeasurements()), target).mappings;
        assertFalse(ConfigurationMapping.isIdentity(c));
        assertTrue(ConfigurationMapping.matchedByName(c));
        GistConfiguration.copyRemoteToLocal(target, 0, GistConfiguration.TYPE.MEASUREMENTS, source.getMeasurements(), "id", -1, null, null, false, GistConfiguration.LINK_MODE.NONE);
        assertArrayEquals(new int[]{0, 1}, selected(target));
        // unnamed target: by index
        List<IndexMapping> c2 = ConfigurationMapping.forCopy(Collections.singletonList(target.getMeasurements()), source).mappings;
        IndexMapping oc2 = ConfigurationMapping.get(c2, ConfigurationMapping.OBJECT_CLASSES);
        assertEquals(Integer.valueOf(0), oc2.get(0));
        assertEquals(Integer.valueOf(1), oc2.get(1));
        assertTrue(ConfigurationMapping.matchedByName(c2));
    }

    @Test
    public void channels() {
        Experiment source = xp(new String[]{"Cells"}, new int[]{-1}, "phase", "fluo");
        Experiment target = xp(new String[]{"Cells"}, new int[]{-1}, "fluo", "phase", "other");
        ChannelImageParameter s = new ChannelImageParameter("ch", new int[]{0, 1});
        s.setParent(source.getMeasurements());
        ChannelImageParameter d = s.duplicate();
        d.setParent(target.getMeasurements());
        List<IndexMapping> c = ConfigurationMapping.forCopy(Collections.singletonList(s), target).mappings;
        assertEquals(1, c.size());
        ConfigurationMapping.remap(Collections.singletonList(s), Collections.singletonList(d), null, ConfigurationMapping.get(c, ConfigurationMapping.CHANNELS));
        assertArrayEquals(new int[]{1, 0}, d.getSelectedIndices());
    }

    @Test
    public void memory() { // last choices proposed again
        Experiment source = xp(new String[]{"Cells", "Spots"}, new int[]{-1, 0});
        count(source, 0, 1);
        Experiment target = xp(new String[]{"Channel", "Bacteria", "Spots"}, new int[]{-1, 0, 1});
        ConfigurationMapping.MappingMemory memory = new ConfigurationMapping.MappingMemory();
        ConfigurationMapping.CopyMapping m = ConfigurationMapping.forCopy(Collections.singletonList(source.getMeasurements()), target);
        memory.restore(m);
        assertNull("default: no name match", m.objectClasses().get(0));
        m.objectClasses().set(0, 1);
        m.objectClasses().set(1, null);
        m.setRemoveUnmapped(true);
        memory.store(m);
        ConfigurationMapping.CopyMapping m2 = ConfigurationMapping.forCopy(Collections.singletonList(source.getMeasurements()), target);
        assertEquals(Integer.valueOf(2), m2.objectClasses().get(1));
        memory.restore(m2);
        assertEquals(Integer.valueOf(1), m2.objectClasses().get(0));
        assertNull("remembered: no mapping", m2.objectClasses().get(1));
        assertTrue(m2.isRemoveUnmapped());
    }

    @Test
    public void listenersDoNotModifyCopy() { // ContainerObject: the key name is set to the name of the container class when it is selected
        Experiment source = xp(new String[]{"Cells", "Spots"}, new int[]{-1, 0});
        PluginParameter<Measurement> pp = source.getMeasurements().createChildInstance();
        source.getMeasurements().insert(pp);
        pp.setPlugin(new bacmman.plugins.plugins.measurements.ContainerObject());
        ((ObjectClassParameter) pp.getParameters().get(0)).setSelectedClassIdx(1);
        ((ObjectClassParameter) pp.getParameters().get(1)).setSelectedClassIdx(0);
        ((bacmman.configuration.parameters.TextParameter) pp.getParameters().get(2)).setValue("MyKey");
        Experiment target = xp(new String[]{"Root", "Cells", "Spots"}, new int[]{-1, 0, 1});
        assertTrue(GistConfiguration.copyRemoteToLocal(target, 0, GistConfiguration.TYPE.MEASUREMENTS, source.getMeasurements(), "id", -1, null, null, false, GistConfiguration.LINK_MODE.NONE));
        PluginParameter<Measurement> copy = target.getMeasurements().getChildAt(0);
        assertEquals(2, ((ObjectClassParameter) copy.getParameters().get(0)).getSelectedClassIdx());
        assertEquals(1, ((ObjectClassParameter) copy.getParameters().get(1)).getSelectedClassIdx());
        assertEquals("MyKey", ((bacmman.configuration.parameters.TextParameter) copy.getParameters().get(2)).getValue());
    }

    @Test
    public void hierarchy() {
        Experiment target = xp(new String[]{"Cells", "Spots"}, new int[]{-1, 0});
        Experiment source = xp(new String[]{"Spots", "Cells"}, new int[]{-1, 0});
        Map<Integer, Integer> m = new HashMap<>();
        m.put(0, 1);
        m.put(1, 0);
        assertEquals(2, ConfigurationMapping.hierarchyErrors(target, source, m).size());
        Experiment source2 = xp(new String[]{"Root", "Cells", "Spots"}, new int[]{-1, -1, 1});
        m.put(0, 1);
        m.put(1, 2);
        assertTrue(ConfigurationMapping.hierarchyErrors(target, source2, m).isEmpty());
    }
}
