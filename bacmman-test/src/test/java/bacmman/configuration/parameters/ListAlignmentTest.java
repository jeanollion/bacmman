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
