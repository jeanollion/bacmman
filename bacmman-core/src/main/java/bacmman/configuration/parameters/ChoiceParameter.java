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

import java.util.Arrays;
import java.util.Objects;
import java.util.function.Function;

/**
 *
 * @author Jean Ollion
 */

public class ChoiceParameter extends AbstractChoiceParameterFixedChoiceList<String, ChoiceParameter>  {
    Function<String, String> choiceHints;

    public ChoiceParameter(String name, String[] listChoice, String selectedItem, boolean allowNoSelection) {
        super(name, listChoice, selectedItem, Function.identity(), Objects::toString, allowNoSelection);
    }
    @Override public ChoiceParameter duplicate() {
        ChoiceParameter res = new ChoiceParameter(name, Arrays.copyOf(listChoice, listChoice.length) ,this.selectedItem, this.allowNoSelection);
        res.setListeners(listeners);
        res.addValidationFunction(additionalValidation);
        res.setHint(toolTipText);
        res.setSimpleHint(toolTipTextSimple);
        res.setEmphasized(isEmphasized);
        res.setChoiceHints(choiceHints);
        return res;
    }

    /**
     * @param choiceHints function returning the hint (tool tip) of each item of the choice list (null for no hint)
     * @return this parameter
     */
    public ChoiceParameter setChoiceHints(Function<String, String> choiceHints) {
        this.choiceHints = choiceHints;
        return this;
    }

    @Override
    public String getChoiceHint(String item) {
        return choiceHints == null ? null : choiceHints.apply(item);
    }

    @Override
    public void setValue(String value) {
        this.setSelectedItem(value);
    }

}
