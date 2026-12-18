/* 
 * Copyright (C) 2018 Jean Ollion
 *
 * This File is part of BACMMAN
 *
 * BACMMAN is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * BACMMAN is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with BACMMAN.  If not, see <http://www.gnu.org/licenses/>.
 */
package bacmman.configuration.parameters;

/**
 *
 * @author Jean Ollion
 */
public interface ChoosableParameter<P extends Parameter<P>> extends Parameter<P> {
    /**
     * Set {@param item} as selected
     * Should also fire listeners
     * @param item 
     */
    void setSelectedItem(String item);
    String[] getChoiceList();
    int getSelectedIndex();
    boolean isAllowNoSelection();
    String getNoSelectionString();
    /**
     * @param item one of the items of {@link #getChoiceList()}
     * @return a hint (tool tip) describing this item, or null if none
     */
    default String getChoiceHint(String item) {return null;}

    /**
     * Overview of the choices, appended to the tool tip of the parameter
     * @param p a choice parameter
     * @return an HTML list of the items of {@code p} that have a hint ({@link #getChoiceHint(String)}), as
     * "<b>item</b>: hint" ("(selected)" appended to the selected item), or null if no item has a hint
     */
    static String getChoiceHintList(ChoosableParameter<?> p) {
        String[] choices = p.getChoiceList();
        if (choices == null) return null;
        int sel = p.getSelectedIndex();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < choices.length; ++i) {
            String hint = p.getChoiceHint(choices[i]);
            if (hint == null || hint.isEmpty()) continue;
            sb.append("<li><b>").append(escapeHtml(choices[i])).append("</b>");
            if (i == sel) sb.append(" (selected)");
            sb.append(": ").append(hint).append("</li>");
        }
        return sb.length() == 0 ? null : "<ul>" + sb + "</ul>";
    }

    static String escapeHtml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
