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
}
