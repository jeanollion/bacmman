package bacmman.configuration.parameters;

import bacmman.configuration.experiment.Structure;
import org.junit.Test;

import static org.junit.Assert.*;

public class ListAlignmentTest {
    static SimpleListParameter<TextParameter> list(String... values) {
        SimpleListParameter<TextParameter> l = new SimpleListParameter<>("list", TextParameter.class);
        for (String v : values) l.insert(new TextParameter("item", v, true));
        return l;
    }
    static SimpleListParameter<TextParameter> unordered(String... values) {
        return list(values).setOrderMatters(false);
    }
    static void assertAlignment(SimpleListParameter<TextParameter> a, SimpleListParameter<TextParameter> b, int[] aToB) {
        boolean ordered = ListAlignment.ordered(a, b);
        int[][] al = ListAlignment.match(a.getChildren(), b.getChildren(), ordered);
        assertArrayEquals(aToB, al[0]);
        int[][] rev = ListAlignment.match(b.getChildren(), a.getChildren(), ordered); // symmetric
        assertArrayEquals(al[0], rev[1]);
        assertArrayEquals(al[1], rev[0]);
    }

    @Test
    public void deletionInsertionModification() {
        // deleted item: following items still matched
        assertAlignment(list("a", "b", "c", "d"), list("a", "c", "d"), new int[]{0, -1, 1, 2});
        // inserted item
        assertAlignment(list("a", "c", "d"), list("a", "b", "c", "d"), new int[]{0, 2, 3});
        // modified item: matched with its counterpart
        assertAlignment(list("a", "b", "c"), list("a", "x", "c"), new int[]{0, 1, 2});
        // moved item: no swap, the moved item has no counterpart
        int[] moved = ListAlignment.align(list("a", "b", "c").getChildren(), list("b", "a", "c").getChildren())[0];
        assertTrue(java.util.Arrays.equals(new int[]{-1, 0, 2}, moved) || java.util.Arrays.equals(new int[]{1, -1, 2}, moved));
    }

    @Test
    public void severalDeletions() {
        assertAlignment(list("a", "b", "c", "d", "e", "f"), list("a", "d", "e", "f"), new int[]{0, -1, -1, 1, 2, 3});
        assertAlignment(unordered("a", "b", "c", "d", "e", "f"), unordered("a", "d", "e", "f"), new int[]{0, -1, -1, 1, 2, 3});
    }

    @Test
    public void unorderedSwap() {
        // order does not matter: swapped items are matched
        assertAlignment(unordered("a", "b", "c"), unordered("b", "a", "c"), new int[]{1, 0, 2});
        assertAlignment(unordered("a", "b", "c", "d"), unordered("d", "x", "a"), new int[]{2, 1, -1, 0}); // modified item matched with the closest remaining item
    }

    @Test
    public void correspondingParameter() {
        SimpleListParameter<TextParameter> a = list("a", "b", "c", "d"), b = list("a", "c", "d");
        ListAlignment.Cache cache = new ListAlignment.Cache();
        ListAlignment.Correspondence c = ListAlignment.getCorrespondingParameter(a, b, a.getChildAt(2), cache);
        assertSame(b.getChildAt(1), c.counterpart);
        assertTrue(a.getChildAt(2).sameContent(c.counterpart));
        c = ListAlignment.getCorrespondingParameter(a, b, a.getChildAt(1), cache);
        assertNull(c.counterpart);
        assertTrue(c.absentFromList);
        // other direction from the same cache
        c = ListAlignment.getCorrespondingParameter(b, a, b.getChildAt(2), cache);
        assertSame(a.getChildAt(3), c.counterpart);
    }

    @Test
    public void markers() {
        assertTrue(new SimpleListParameter<>("Object Classes", Structure.class).orderMatters());
        assertFalse(new bacmman.configuration.experiment.Experiment("xp").getMeasurements().orderMatters());
        assertFalse(new bacmman.configuration.experiment.Experiment("xp").getMeasurements().duplicate().orderMatters());
    }

    @Test
    public void sameIndexPrevailsOnTie() {
        SimpleListParameter<bacmman.configuration.experiment.ChannelImage> a = new SimpleListParameter<>("Detection Channels", bacmman.configuration.experiment.ChannelImage.class), b = new SimpleListParameter<>("Detection Channels", bacmman.configuration.experiment.ChannelImage.class);
        a.insert(new bacmman.configuration.experiment.ChannelImage("c1"), new bacmman.configuration.experiment.ChannelImage("c2"));
        b.insert(new bacmman.configuration.experiment.ChannelImage("x"));
        assertArrayEquals(new int[]{0, -1}, ListAlignment.align(a.getChildren(), b.getChildren())[0]);
        assertArrayEquals(new int[]{0}, ListAlignment.align(b.getChildren(), a.getChildren())[0]);
        assertArrayEquals(new int[]{0, 1, -1}, ListAlignment.align(list("x", "y", "z").getChildren(), list("u", "v").getChildren())[0]);
    }

    @Test
    public void forcedMatches() {
        SimpleListParameter<TextParameter> a = list("a", "b", "c"), b = list("x", "y", "c");
        java.util.Map<Integer, Integer> forced = new java.util.HashMap<>();
        forced.put(0, 1); // given by the user: crosses the order
        forced.put(1, 0);
        assertArrayEquals(new int[]{1, 0, 2}, ListAlignment.match(a.getChildren(), b.getChildren(), true, forced)[0]);
        forced.clear();
        forced.put(0, -1); // a has no equivalent: b is aligned with the remaining items
        assertArrayEquals(new int[]{-1, 0, 2}, ListAlignment.match(a.getChildren(), b.getChildren(), true, forced)[0]);
        // cache: same result whatever the order of the arguments
        java.util.Map<Integer, Integer> ab = new java.util.HashMap<>(), ba = new java.util.HashMap<>();
        ab.put(0, 1); ab.put(1, 0);
        ba.put(1, 0); ba.put(0, 1);
        ListAlignment.Cache cache = new ListAlignment.Cache();
        cache.setForcedMatches((x, y) -> x == a ? ab : ba);
        assertArrayEquals(new int[]{1, 0, 2}, cache.get(a, b));
        assertArrayEquals(new int[]{1, 0, 2}, cache.get(b, a));
        ListAlignment.Correspondence c = ListAlignment.getCorrespondingParameter(a, b, a.getChildAt(0), cache);
        assertSame(b.getChildAt(1), c.counterpart);
    }

    @Test
    public void mappingMemoryChoices() {
        bacmman.configuration.experiment.ConfigurationMapping.MappingMemory m = new bacmman.configuration.experiment.ConfigurationMapping.MappingMemory();
        String t = bacmman.configuration.experiment.ConfigurationMapping.OBJECT_CLASSES;
        m.setChoice(t, 0, 2);
        m.setChoice(t, 1, null);
        assertEquals(Integer.valueOf(2), m.getChoices(t).get(0));
        assertTrue(m.getChoices(t).containsKey(1));
        assertNull(m.getChoices(t).get(1));
        m.removeTarget(t, 2);
        assertFalse(m.getChoices(t).containsKey(0));
        m.removeChoice(t, 1);
        assertTrue(m.getChoices(t).isEmpty());
    }

    @Test
    public void objectClassSelectionsComparedThroughCorrespondence() {
        bacmman.configuration.experiment.Experiment a = new bacmman.configuration.experiment.Experiment("A", new Structure("a", -1, 0), new Structure("b", -1, 0), new Structure("c", -1, 0));
        bacmman.configuration.experiment.Experiment b = new bacmman.configuration.experiment.Experiment("B", new Structure("a", -1, 0), new Structure("c", -1, 0));
        a.addMeasurement(new bacmman.plugins.plugins.measurements.ObjectInclusionCount(0, 2, 50)); // counts c in a
        b.addMeasurement(new bacmman.plugins.plugins.measurements.ObjectInclusionCount(0, 1, 50)); // counts c in a
        Parameter ma = a.getMeasurements().getChildAt(0), mb = b.getMeasurements().getChildAt(0);
        assertFalse(ma.sameContent(mb)); // indices differ
        ListAlignment.Cache cache = new ListAlignment.Cache();
        IndexCorrespondence c = IndexCorrespondence.fromAlignment(a, b, cache);
        assertNotNull(c);
        assertArrayEquals(new int[]{0, -1, 1}, c.objectClassesAtoB);
        assertTrue(IndexCorrespondence.compare(c, () -> ma.sameContent(mb)));
        assertTrue(IndexCorrespondence.compare(c, () -> mb.sameContent(ma))); // both directions
        assertFalse(ma.sameContent(mb)); // no correspondence outside of the comparison
        // a measurement selecting b (no equivalent in B) differs
        a.addMeasurement(new bacmman.plugins.plugins.measurements.ObjectInclusionCount(0, 1, 50));
        b.addMeasurement(new bacmman.plugins.plugins.measurements.ObjectInclusionCount(0, 1, 50));
        Parameter ma2 = a.getMeasurements().getChildAt(1), mb2 = b.getMeasurements().getChildAt(1);
        assertTrue(ma2.sameContent(mb2));
        assertFalse(IndexCorrespondence.compare(c, () -> ma2.sameContent(mb2)));
        // forced matches (given by the user) are used
        java.util.Map<Integer, Integer> forced = new java.util.HashMap<>();
        forced.put(1, 1); // b of A corresponds to c of B
        ListAlignment.Cache forcedCache = new ListAlignment.Cache();
        forcedCache.setForcedMatches((x, y) -> x == a.getStructures() ? forced : (y == a.getStructures() ? java.util.Collections.singletonMap(1, 1) : null));
        IndexCorrespondence cf = IndexCorrespondence.fromAlignment(a, b, forcedCache);
        assertEquals(1, cf.objectClassesAtoB[1]);
        assertTrue(IndexCorrespondence.compare(cf, () -> ma2.sameContent(mb2)));
    }

    @Test
    public void namesCompared() {
        assertFalse(new Structure("A").sameContent(new Structure("B")));
        assertTrue(new Structure("A").sameContent(new Structure("A")));
        assertFalse(new bacmman.configuration.experiment.ChannelImage("A").sameContent(new bacmman.configuration.experiment.ChannelImage("B")));
        assertFalse(new bacmman.configuration.experiment.ChannelImageDuplicated("A").sameContent(new bacmman.configuration.experiment.ChannelImageDuplicated("B")));
    }

    @Test
    public void objectClassesAlignedInOrder() {
        SimpleListParameter<Structure> a = new SimpleListParameter<>("Object Classes", Structure.class), b = new SimpleListParameter<>("Object Classes", Structure.class);
        a.insert(new Structure("A"), new Structure("B"), new Structure("C"));
        b.insert(new Structure("A"), new Structure("C"));
        ListAlignment.Cache cache = new ListAlignment.Cache();
        assertArrayEquals(new int[]{0, -1, 1}, cache.get(a, b));
        assertArrayEquals(new int[]{0, 2}, cache.get(b, a));
        ListAlignment.Correspondence c = ListAlignment.getCorrespondingParameter(a, b, a.getChildAt(1), cache);
        assertNull(c.counterpart);
        assertTrue(c.absentFromList);
        c = ListAlignment.getCorrespondingParameter(a, b, a.getChildAt(2), cache);
        assertSame(b.getChildAt(1), c.counterpart);
    }
}
