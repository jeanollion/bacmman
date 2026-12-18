package bacmman.configuration.parameters;

import org.junit.Test;

import static org.junit.Assert.*;

public class TestChoiceHintList {
    @Test
    public void testListOfChoiceHints() {
        ChoiceParameter p = new ChoiceParameter("Layout", new String[]{"A", "B <x>", "C"}, "C", false)
                .setChoiceHints(item -> item.equals("A") ? "hint of A" : (item.equals("C") ? "hint of C" : null));
        assertEquals("items without hint are omitted, the selected item is marked, item names are escaped",
                "<ul><li><b>A</b>: hint of A</li><li><b>C</b> (selected): hint of C</li></ul>",
                ChoosableParameter.getChoiceHintList(p));
        p.setSelectedItem("A");
        assertTrue(ChoosableParameter.getChoiceHintList(p).startsWith("<ul><li><b>A</b> (selected): hint of A</li>"));
        // a duplicated parameter keeps the choice hints
        assertEquals(ChoosableParameter.getChoiceHintList(p), ChoosableParameter.getChoiceHintList(p.duplicate()));
        p.setChoiceHints(item -> item.startsWith("B") ? "hint of B" : null);
        assertEquals("<ul><li><b>B &lt;x&gt;</b>: hint of B</li></ul>", ChoosableParameter.getChoiceHintList(p));
    }

    @Test
    public void testNoChoiceHints() {
        ChoiceParameter p = new ChoiceParameter("Layout", new String[]{"A", "B"}, "A", false);
        assertNull(ChoosableParameter.getChoiceHintList(p));
    }
}
