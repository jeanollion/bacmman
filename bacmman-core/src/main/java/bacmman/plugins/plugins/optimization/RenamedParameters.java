package bacmman.plugins.plugins.optimization;

import bacmman.configuration.parameters.Parameter;
import bacmman.utils.JSONUtils;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;

import java.util.Map;

/**
 * Initialization of renamed parameters from configurations saved with their former names (see {@link bacmman.plugins.PluginWithLegacyInitialization})
 */
class RenamedParameters {
    /**
     * @param json parameters of the plugin, as saved (name → value)
     * @param formerNames former name → renamed parameter; a parameter is initialized from its former name only if its current name is absent
     */
    static void init(JSONArray json, Map<String, Parameter> formerNames) {
        if (json == null || !JSONUtils.isJSONArrayMap(json)) return; // saved by position: names do not matter
        java.util.Set<String> names = new java.util.HashSet<>();
        for (Object o : json) names.add((String) ((JSONObject) o).keySet().iterator().next());
        for (Object o : json) {
            JSONObject e = (JSONObject) o;
            String name = (String) e.keySet().iterator().next();
            Parameter p = formerNames.get(name);
            if (p != null && !names.contains(p.getName())) p.initFromJSONEntry(e.get(name));
        }
    }

    /**
     * @return saved value of the parameter named {@param name}, null if absent (or saved by position)
     */
    static Object get(JSONArray json, String name) {
        if (json == null || !JSONUtils.isJSONArrayMap(json)) return null;
        for (Object o : json) {
            JSONObject e = (JSONObject) o;
            if (e.containsKey(name)) return e.get(name);
        }
        return null;
    }
}
